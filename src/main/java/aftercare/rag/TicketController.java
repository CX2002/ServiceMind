package aftercare.rag;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Objects;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import static org.springframework.http.HttpStatus.*;

@RestController
@RequestMapping("/api/tickets")
class TicketController {
    private final JdbcTemplate db;
    private final WorkspaceStore workspace;
    private final ObjectMapper json;

    TicketController(JdbcTemplate db, WorkspaceStore workspace, ObjectMapper json) {
        this.json = json;
        this.db = db;
        this.workspace = workspace;
    }

    record Source(String conversationId, long position, String note) {}
    record Change(String action, int revision, String note) {}
    record Ticket(long id, String owner, String question, String product, String state,
                  String assignee, int revision, OffsetDateTime updatedAt) {}
    record Event(String actor, String action, String note, OffsetDateTime time) {}
    record Detail(Ticket ticket, String answer, List<Event> events, String documentId) {}

    private static final String SELECT = """
            SELECT t.id, c.owner, q.question, q.product, t.state, t.assignee, t.revision, t.updated_at
            FROM service_ticket t JOIN chat_conversation c ON c.id=t.conversation_id
            JOIN chat_turn q ON q.conversation_id=c.id AND q.position=t.turn_no
            WHERE (c.owner=? OR ?)
            """;

    private static boolean admin(Authentication user) {
        return user.getAuthorities().stream().anyMatch(a -> a.getAuthority().equals("ROLE_ADMIN"));
    }

    private List<Ticket> visible(Authentication user, Long id) {
        String sql = SELECT + (id == null ? " ORDER BY t.updated_at DESC, t.id DESC" : " AND t.id=?");
        Object[] args = id == null ? new Object[]{user.getName(), admin(user)}
                                   : new Object[]{user.getName(), admin(user), id};
        return db.query(sql, (r, i) -> new Ticket(r.getLong(1), r.getString(2), r.getString(3),
                r.getString(4), r.getString(5), r.getString(6), r.getInt(7),
                r.getObject(8, OffsetDateTime.class)), args);
    }

    private Ticket find(Authentication user, long id) {
        return visible(user, id).stream().findFirst()
                .orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "未找到工单"));
    }

    @GetMapping
    List<Ticket> list(Authentication user) {
        return visible(user, null);
    }

    @GetMapping("/{id}")
    @Transactional(readOnly = true)
    Detail detail(Authentication user, @PathVariable long id) throws com.fasterxml.jackson.core.JsonProcessingException {
        Ticket ticket = find(user, id);
        var answer = db.queryForObject("""
                SELECT q.answer_json FROM service_ticket t JOIN chat_turn q
                ON t.conversation_id=q.conversation_id AND t.turn_no=q.position WHERE t.id=?
                """, String.class, id);
        var events = db.query("""
                SELECT actor, action, note, occurred_at FROM ticket_event
                WHERE ticket_id=? AND revision<=? ORDER BY revision
                """, (r,i) -> new Event(r.getString(1), r.getString(2), r.getString(3),
                r.getObject(4, OffsetDateTime.class)), id, ticket.revision());
        String documentId = db.queryForObject("SELECT MAX(document_id) FROM ticket_article WHERE ticket_id=?",
                String.class, id);
        return new Detail(ticket, json.readTree(answer).path("answer").asText(), events, documentId);
    }

    @PostMapping
    @Transactional
    Ticket create(Authentication user, @RequestBody Source source) {
        String note = validate(source.note(), false);
        try {
            int rows = db.update("""
                    INSERT INTO service_ticket(conversation_id, turn_no, state)
                    SELECT c.id, q.position, 'OPEN' FROM chat_conversation c
                    JOIN chat_turn q ON q.conversation_id=c.id
                    WHERE c.owner=? AND c.id=? AND q.position=?
                    """, user.getName(), source.conversationId(), source.position());
            if (rows == 0) throw new ResponseStatusException(NOT_FOUND, "未找到该轮问答");
        } catch (DuplicateKeyException ex) {
            throw new ResponseStatusException(CONFLICT, "该问题已有工单，请到售后工单查看");
        }
        long id = db.queryForObject("SELECT id FROM service_ticket WHERE conversation_id=? AND turn_no=?",
                Long.class, source.conversationId(), source.position());
        log(id, 1, user.getName(), "CREATE", note);
        return find(user, id);
    }

    @PostMapping("/{id}/actions")
    @Transactional
    Ticket change(Authentication user, @PathVariable long id, @RequestBody Change change) {
        Ticket t = find(user, id);
        String actor = user.getName();
        String action = Objects.toString(change.action(), "");
        String handler = t.assignee();
        String next;
        if (t.revision() != change.revision()) throw conflict();
        switch (action) {
            case "CLAIM" -> {
                require(admin(user));
                if (!t.state().equals("OPEN")) throw conflict();
                handler = actor;
                next = "ACTIVE";
            }
            case "RESOLVE" -> {
                require(admin(user) && actor.equals(handler));
                if (!t.state().equals("ACTIVE")) throw conflict();
                next = "RESOLVED";
            }
            case "CLOSE", "REOPEN" -> {
                require(actor.equals(t.owner()));
                if (!t.state().equals("RESOLVED")) throw conflict();
                next = action.equals("CLOSE") ? "CLOSED" : "OPEN";
                if (next.equals("OPEN")) handler = null;
            }
            default -> throw new ResponseStatusException(BAD_REQUEST, "未知工单操作");
        }
        String note = validate(change.note(), action.equals("RESOLVE") || action.equals("REOPEN"));
        if (db.update("""
                UPDATE service_ticket SET state=?, assignee=?, revision=revision+1, updated_at=CURRENT_TIMESTAMP
                WHERE id=? AND revision=? AND state=?
                """, next, handler, id, t.revision(), t.state()) != 1) throw conflict();
        log(id, t.revision()+1, actor, action, note);
        return find(user, id);
    }

    private static void require(boolean allowed) {
        if (!allowed) throw new ResponseStatusException(FORBIDDEN, "无权执行该操作");
    }

    private static ResponseStatusException conflict() {
        return new ResponseStatusException(CONFLICT, "工单状态已变化，请刷新后重试");
    }

    private String validate(String value, boolean required) {
        String note = Objects.toString(value, "").strip();
        if (required && note.isEmpty()) throw new ResponseStatusException(BAD_REQUEST, "请填写处理方案或重开原因");
        if (note.length() > 1000 || workspace.blocked(note))
            throw new ResponseStatusException(BAD_REQUEST, "内容过长或包含敏感词，请修改");
        return note;
    }

    private void log(long id, int revision, String actor, String action, String note) {
        db.update("INSERT INTO ticket_event(ticket_id,revision,actor,action,note) VALUES (?,?,?,?,?)",
                id, revision, actor, action, note);
        workspace.audit(actor, "TICKET_" + action, Long.toString(id), true);
    }
}
