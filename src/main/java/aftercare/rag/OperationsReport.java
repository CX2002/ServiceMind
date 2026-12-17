package aftercare.rag;

import java.io.UncheckedIOException;
import java.util.*;
import java.util.regex.Pattern;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
class OperationsReport {
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private static final Pattern CODE = Pattern.compile("(?i)(?<![a-z0-9])E-?[0-9]{2,6}(?![a-z0-9])");

    OperationsReport(JdbcTemplate db, ObjectMapper json) {
        this.db = db;
        this.json = json;
    }

    record Range(String name, int turns, int cited) {}
    record Fault(String name, int count) {}
    record Review(String question, String answer, String correction, String state, Long ticket) {}
    record Summary(int turns, int cited, int up, int down, int pending, int tickets, int closed,
                   Long averageSeconds, int articles, List<Range> ranges, List<Fault> faults, List<Review> reviews) {}

    private static final Map<String, Pattern> SYMPTOMS = Map.of(
            "卡纸", Pattern.compile("卡纸|纸张卡住|夹纸"),
            "连接失败", Pattern.compile("连不上|连接失败|无法连接|配网失败|连接不上|离线"),
            "指示灯异常", Pattern.compile("指示灯.{0,8}(闪|常亮|不亮)|耗材灯.{0,8}(闪|常亮|不亮)"),
            "无法启动", Pattern.compile("无法启动|开不了机|不能开机|无法开机"),
            "打印异常", Pattern.compile("无法打印|打印不了|打印模糊|打印空白"));

    static Set<String> faultLabels(String question) {
        Set<String> labels = new HashSet<>();
        var matcher = CODE.matcher(question);
        while (matcher.find()) labels.add(matcher.group().toUpperCase(Locale.ROOT));
        if (labels.isEmpty()) SYMPTOMS.forEach((label, pattern) -> {
            if (pattern.matcher(question).find()) labels.add(label);
        });
        return labels;
    }

    static String faultModel(String product, String question) {
        if (!product.isBlank()) return product.toUpperCase(Locale.ROOT);
        // A refused answer can leave the resolved product empty even if the question names one model.
        var models = QueryPlan.identifiers(question).stream()
                .filter(id -> id.matches("[a-z]{1,4}[0-9]{3,5}") && !CODE.matcher(id).matches()).toList();
        return models.size() == 1 ? models.getFirst().toUpperCase(Locale.ROOT) : "未指定型号";
    }

    private static class Stats {
        int turns, cited, up, down, pending;
        final Map<Long, int[]> libraries = new TreeMap<>();
        final Map<String, Integer> faults = new HashMap<>();
        final List<Review> reviews = new ArrayList<>();
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    Summary snapshot() {
        Stats s = new Stats();
        Map<Long, String> names = new HashMap<>();
        names.put(0L, "全部资料");
        db.query("SELECT id,name FROM knowledge_library", (RowCallbackHandler) r -> {
            names.put(r.getLong(1), r.getString(2));
            s.libraries.put(r.getLong(1), new int[2]);
        });
        db.query("""
                SELECT q.question,q.product,q.answer_json,q.rating,q.correction,t.state,t.id
                FROM chat_turn q JOIN chat_conversation c ON c.id=q.conversation_id
                LEFT JOIN service_ticket t ON t.conversation_id=q.conversation_id AND t.turn_no=q.position
                ORDER BY c.updated_at DESC, q.position DESC
                """, (RowCallbackHandler) r -> {
            var question = r.getString(1);
            var product = r.getString(2);
            var rating = r.getString(4);
            var state = r.getString(6);
            try {
                var answer = json.readTree(r.getString(3));
                boolean cited = answer.path("citations").size() > 0;
                int[] range = s.libraries.computeIfAbsent(answer.path("libraryId").asLong(0), k -> new int[2]);
                range[0]++;
                s.turns++;
                if (cited) { s.cited++; range[1]++; }
                if ("UP".equals(rating)) s.up++;
                boolean down = "DOWN".equals(rating);
                if (down) s.down++;
                boolean pending = !"CLOSED".equals(state) && (down || state != null);
                if (pending) s.pending++;
                if (down && s.reviews.size() < 30) {
                    s.reviews.add(new Review(question, answer.path("answer").asText(), r.getString(5),
                            state, r.getObject(7, Long.class)));
                }
                var labels = faultLabels(question);
                if (!labels.isEmpty()) {
                    String model = faultModel(product, question);
                    for (String label : labels) s.faults.merge(model + " · " + label, 1, Integer::sum);
                }
            } catch (JsonProcessingException e) {
                throw new UncheckedIOException(e);
            }
        });
        var ranges = s.libraries.entrySet().stream().map(e -> new Range(names.getOrDefault(e.getKey(), "历史知识库"),
                e.getValue()[0], e.getValue()[1])).toList();
        var faults = s.faults.entrySet().stream().map(e -> new Fault(e.getKey(), e.getValue()))
                .sorted(Comparator.comparingInt(Fault::count).reversed().thenComparing(Fault::name)).limit(10).toList();
        return db.queryForObject("""
                SELECT COUNT(*), COUNT(CASE WHEN t.state='CLOSED' THEN 1 END),
                    AVG(CASE WHEN t.state='CLOSED' THEN DATEDIFF('SECOND', e.occurred_at, t.updated_at) END),
                    (SELECT COUNT(*) FROM ticket_article)
                FROM service_ticket t JOIN ticket_event e ON e.ticket_id=t.id AND e.revision=1
                """, (r, i) -> new Summary(s.turns, s.cited, s.up, s.down, s.pending,
                r.getInt(1), r.getInt(2), r.getObject(3) == null ? null : Math.round(r.getDouble(3)),
                r.getInt(4), ranges, faults, s.reviews));
    }
}
