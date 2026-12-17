package aftercare.rag;

import java.io.UncheckedIOException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import static org.springframework.http.HttpStatus.CONFLICT;
import static org.springframework.http.HttpStatus.NOT_FOUND;

@Component
class ConversationStore {
    private final JdbcTemplate db;
    private final TransactionTemplate transactions;
    private final ObjectMapper json;

    ConversationStore(JdbcTemplate db, TransactionTemplate transactions, ObjectMapper json) {
        this.db = db;
        this.transactions = transactions;
        this.json = json;
    }

    record Summary(String id, String title, OffsetDateTime updatedAt, long revision) {}
    record Turn(String question, String product, AnswerService.Answer answer, String rating, String correction) {
        Turn(String question, String product, AnswerService.Answer answer) {
            this(question, product, answer, null, null);
        }
    }
    record Conversation(Summary summary, List<Turn> turns) {}
    record SavedTurn(Summary conversation, Turn turn) {}

    private static final String SUMMARY = "SELECT id, title, updated_at, revision FROM chat_conversation WHERE owner = ?";

    List<Summary> list(String owner) {
        return db.query(SUMMARY + " ORDER BY updated_at DESC, id", ConversationStore::readSummary, owner);
    }

    Conversation open(String owner, String id) {
        var summary = find(owner, id);
        return new Conversation(summary, turns(id, summary.revision(), 0));
    }

    List<Turn> recent(String owner, String id, long expectedRevision) {
        var summary = find(owner, id);
        if (summary.revision() != expectedRevision) {
            throw changed();
        }
        return turns(id, expectedRevision, Math.max(0, expectedRevision - 5));
    }

    SavedTurn save(String owner, String id, long revision, Turn turn) throws JsonProcessingException {
        String key = id == null ? UUID.randomUUID().toString() : id;
        String answer = json.writeValueAsString(turn.answer().withoutTrace());
        return transactions.execute(status -> {
            if (id == null) {
                String line = turn.question().replaceAll("\\s+", " ").strip();
                int end = line.offsetByCodePoints(0, Math.min(64, line.codePointCount(0, line.length())));
                String title = end == line.length() ? line : line.substring(0, end) + "…";
                db.update("INSERT INTO chat_conversation(id, owner, title, revision) VALUES (?, ?, ?, 1)",
                        key, owner, title);
            } else {
                int updated = db.update("""
                        UPDATE chat_conversation SET revision = revision + 1, updated_at = CURRENT_TIMESTAMP
                        WHERE id = ? AND owner = ? AND revision = ?
                        """, key, owner, revision);
                if (updated == 0) {
                    find(owner, key);
                    throw changed();
                }
            }
            db.update("""
                    INSERT INTO chat_turn(conversation_id, position, question, product, answer_json)
                    VALUES (?, ?, ?, ?, ?)
                    """, key, revision + 1, turn.question(), turn.product(), answer);
            return new SavedTurn(find(owner, key), turn);
        });
    }

    private Summary find(String owner, String id) {
        return db.query(SUMMARY + " AND id = ?", ConversationStore::readSummary, owner, id)
                .stream().findFirst()
                .orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "没有找到这段对话"));
    }

    private List<Turn> turns(String id, long lastPosition, long afterPosition) {
        return db.query("""
                SELECT question, product, answer_json, rating, correction FROM chat_turn
                WHERE conversation_id = ? AND position > ? AND position <= ? ORDER BY position
                """, (row, index) -> {
            try {
                return new Turn(row.getString("question"), row.getString("product"),
                        json.readValue(row.getString("answer_json"), AnswerService.Answer.class),
                        row.getString("rating"), row.getString("correction"));
            } catch (JsonProcessingException ex) {
                throw new UncheckedIOException(ex);
            }
        }, id, afterPosition, lastPosition);
    }

    private static Summary readSummary(java.sql.ResultSet row, int index) throws java.sql.SQLException {
        return new Summary(row.getString("id"), row.getString("title"), row.getObject("updated_at", OffsetDateTime.class),
                row.getLong("revision"));
    }

    private static ResponseStatusException changed() {
        return new ResponseStatusException(CONFLICT, "对话已在另一页面更新，请重试");
    }
}
