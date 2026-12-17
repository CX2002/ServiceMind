package aftercare.rag;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.Principal;
import java.util.List;
import java.util.Objects;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import static org.springframework.http.HttpStatus.*;

@RestController
@RequestMapping("/api")
class OperationsController {
    private final JdbcTemplate db;
    private final WorkspaceStore workspace;
    private final KnowledgeBase knowledge;
    private final TransactionTemplate transactions;
    private final OperationsReport report;

    OperationsController(JdbcTemplate db, WorkspaceStore workspace, KnowledgeBase knowledge,
                         TransactionTemplate transactions, OperationsReport report) {
        this.db = db;
        this.workspace = workspace;
        this.knowledge = knowledge;
        this.transactions = transactions;
        this.report = report;
    }

    record Feedback(String conversationId, long position, String rating, String correction) {}
    record Article(String title, String product, String solution, Long libraryId, boolean reviewed) {}

    @PostMapping("/feedback")
    @Transactional
    @ResponseStatus(NO_CONTENT)
    void feedback(@RequestBody Feedback input, Principal user) {
        String rating = Objects.toString(input.rating(), "");
        if (!List.of("UP", "DOWN", "CLEAR").contains(rating)) throw bad("无效的评价");
        String note = Objects.toString(input.correction(), "").strip();
        if (note.length() > 500 || workspace.blocked(note)) throw bad("请检查反馈长度及敏感词");
        if (!rating.equals("DOWN") && !note.isEmpty()) throw bad("仅负面评价可提交纠错说明");
        int changed = db.update("""
                UPDATE chat_turn SET rating=?, correction=? WHERE conversation_id=? AND position=?
                AND conversation_id IN (SELECT id FROM chat_conversation WHERE owner=?)
                """, rating.equals("CLEAR") ? null : rating, note.isEmpty() ? null : note,
                input.conversationId(), input.position(), user.getName());
        if (changed != 1) throw new ResponseStatusException(NOT_FOUND, "未找到该轮问答");
        workspace.audit(user.getName(), "FEEDBACK_" + rating, input.conversationId(), true);
    }

    @GetMapping("/admin/operations")
    OperationsReport.Summary summary() {
        return report.snapshot();
    }

    @PostMapping("/admin/tickets/{id}/article")
    KnowledgeBase.ImportResult publish(@PathVariable long id, @RequestBody Article input, Principal user)
            throws IOException {
        String title = Objects.toString(input.title(), "").strip();
        String solution = Objects.toString(input.solution(), "").strip();
        String product;
        try {
            product = KnowledgeBase.normalizeProduct(Objects.toString(input.product(), ""));
        } catch (IllegalArgumentException ex) {
            throw bad(ex.getMessage());
        }
        if (!input.reviewed() || product.isEmpty() || title.isEmpty() || title.length() > 100
                || title.lines().count() != 1 || solution.isEmpty() || solution.length() > 2000
                || workspace.blocked(title, product, solution)) throw bad("请检查型号、标题、处理方案及脱敏确认");
        if (input.libraryId() != null) workspace.library(input.libraryId());
        // Use the same monitor as document ingestion and deletion in this local, single-instance deployment.
        synchronized (knowledge) {
            var states = db.queryForList("SELECT state FROM service_ticket WHERE id=?", String.class, id);
            if (states.isEmpty()) throw new ResponseStatusException(NOT_FOUND, "未找到工单");
            if (!states.getFirst().equals("CLOSED")) throw new ResponseStatusException(CONFLICT, "仅已关闭工单可入库");
            if (db.queryForObject("SELECT COUNT(*) FROM ticket_article WHERE ticket_id=?", Integer.class, id) != 0)
                throw new ResponseStatusException(CONFLICT, "该工单已入库");
            String name = product + "-售后案例-" + id + ".md";
            byte[] content = ("# " + product + " " + title + "\n\n" + solution).getBytes(StandardCharsets.UTF_8);
            KnowledgeBase.ImportResult result = null;
            try {
                result = knowledge.ingest(name, product, content, ChunkStrategy.STRUCTURED);
                String doc = result.documentId();
                transactions.executeWithoutResult(tx -> {
                    db.update("INSERT INTO ticket_article(ticket_id, document_id) VALUES (?,?)", id, doc);
                    if (input.libraryId() != null) db.update("""
                            MERGE INTO library_document(library_id, document_id) KEY(library_id, document_id)
                            VALUES (?,?)
                            """, input.libraryId(), doc);
                    workspace.audit(user.getName(), "TICKET_PUBLISH", Long.toString(id), true);
                });
                return result;
            } catch (IOException | RuntimeException ex) {
                if (result != null && !result.alreadyIndexed()) {
                    try { knowledge.delete(result.documentId()); }
                    catch (Exception cleanup) { ex.addSuppressed(cleanup); }
                }
                workspace.audit(user.getName(), "TICKET_PUBLISH", Long.toString(id), false);
                throw ex;
            }
        }
    }

    private static ResponseStatusException bad(String message) {
        return new ResponseStatusException(BAD_REQUEST, message);
    }
}
