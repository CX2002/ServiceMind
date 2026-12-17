package aftercare.rag;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.Principal;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;

import jakarta.annotation.PreDestroy;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.core.io.ClassPathResource;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import static org.springframework.http.HttpStatus.CONFLICT;

@RestController
@RequestMapping("/api/admin/benchmark")
class RetrievalBenchmark {
    private static final String NAME = "教学评测 · 31 份手册";
    private final WorkspaceStore workspace;
    private final KnowledgeBase kb;
    private final HybridSearch search;
    private final Reranker reranker;
    private final String engine;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private volatile Snapshot current = new Snapshot("IDLE", "", "", 0, List.of());

    RetrievalBenchmark(WorkspaceStore workspace, KnowledgeBase kb, HybridSearch search, Reranker reranker,
                       VectorStore vectors) {
        this.workspace = workspace;
        this.kb = kb;
        this.search = search;
        this.reranker = reranker;
        this.engine = vectors.getClass().getSimpleName() + " / " + reranker.getClass().getSimpleName();
    }

    record Row(int number, String question, String expected, int keyword, int vector, int fusion, int rerank,
               int vectors, int candidates, int wrongModel, long ms, String error) {}
    record Snapshot(String state, String message, String engine, int documents, List<Row> rows) {}

    @GetMapping
    Snapshot read() { return current; }

    @PostMapping
    synchronized Snapshot start(Principal actor) {
        if ("RUNNING".equals(current.state())) throw new ResponseStatusException(CONFLICT, "评测已在运行");
        String name = actor.getName();
        workspace.audit(name, "BENCH_START", "100", true);
        current = new Snapshot("RUNNING", "正在导入教学手册", engine, 0, List.of());
        executor.submit(() -> run(name));
        return current;
    }

    @PreDestroy
    void shutdown() { executor.shutdownNow(); }

    private static byte[] resource(String path) throws IOException {
        return new ClassPathResource("demo/" + path).getContentAsByteArray();
    }

    private static List<String> lines(String name) throws IOException {
        return new String(resource("evaluation/" + name), StandardCharsets.UTF_8)
                .lines().filter(s -> !s.isBlank()).toList();
    }

    private void run(String actor) {
        Set<String> ids = new LinkedHashSet<>();
        List<Row> rows = new ArrayList<>();
        try {
            var files = lines("manuals.txt");
            var questions = lines("benchmark.tsv");
            if (files.size() != 31 || questions.size() != 100) throw new IllegalStateException("评测文件数量异常");
            for (String file : files) {
                if (Thread.currentThread().isInterrupted()) return;
                String name = file.substring(file.lastIndexOf('/') + 1);
                var result = kb.ingest(name, name.substring(0,4).toLowerCase(Locale.ROOT), resource(file),
                        ChunkStrategy.STRUCTURED);
                ids.add(result.documentId());
                current = new Snapshot("RUNNING", "正在准备索引", engine, ids.size(), List.of());
            }
            if (ids.size() != files.size()) throw new IllegalStateException("存在重复资料");
            var existing = workspace.libraries().stream().filter(l -> NAME.equals(l.name())).findFirst();
            if (existing.isEmpty()) workspace.saveLibrary(null, NAME, List.copyOf(ids), actor);
            else if (!ids.equals(Set.copyOf(existing.get().documents())))
                throw new IllegalStateException("同名评测库的文件已变更，请先重命名该库");
            for (String line : questions) {
                if (Thread.currentThread().isInterrupted()) return;
                String[] parts = line.split("\t");
                int n = rows.size()+1;
                long start = System.nanoTime();
                try {
                    var plan = QueryPlan.from(parts[0]);
                    var decision = search.resolve(plan, "", ids);
                    if (decision.message() != null || !parts[1].equals(decision.scope()))
                        throw new IllegalStateException("型号路由未命中");
                    var recall = search.retrieve(plan, decision.scope(), ids);
                    if (recall.fused().isEmpty()) throw new IllegalStateException("没有候选分块");
                    var ranked = reranker.rank(plan.original(), recall.fused(), 4);
                    int wrong = (int) recall.fused().stream().filter(c ->
                            !parts[1].equals(c.product()) || !ids.contains(c.documentId())).count();
                    rows.add(new Row(n, parts[0], parts[2], rank(recall.keywords(), parts), rank(recall.vectors(), parts),
                            rank(recall.fused(), parts), rank(ranked, parts), recall.vectors().size(), recall.fused().size(),
                            wrong, elapsed(start), ""));
                } catch (Exception ex) {
                    rows.add(new Row(n, parts[0], parts[2], 0,0,0,0,0,0,0,elapsed(start), reason(ex)));
                }
                current = new Snapshot("RUNNING", "正在检索与重排", engine, ids.size(), List.copyOf(rows));
            }
            boolean ok = rows.stream().allMatch(r -> r.error().isEmpty() && r.wrongModel() == 0);
            workspace.audit(actor, "BENCH_FINISH", "100", ok);
            current = new Snapshot("DONE", ok ? "评测完成" : "评测完成，存在异常", engine, ids.size(), List.copyOf(rows));
        } catch (Exception ex) {
            current = new Snapshot("FAILED", reason(ex), engine, ids.size(), List.copyOf(rows));
            workspace.audit(actor, "BENCH_FINISH", Integer.toString(rows.size()), false);
        }
    }

    private static String reason(Exception e) {
        if (e instanceof ResponseStatusException s && s.getReason() != null) return s.getReason();
        if (e instanceof IllegalStateException && e.getMessage() != null && e.getMessage().matches("[\\p{IsHan}，]+"))
            return e.getMessage();
        return e.getClass().getSimpleName();
    }

    private static long elapsed(long start) { return (System.nanoTime()-start)/1_000_000; }

    static int rank(List<KnowledgeChunk> hits, String[] parts) {
        for (int i=0; i<hits.size(); i++) {
            var hit = hits.get(i);
            if (hit.product().equals(parts[1]) && hit.title().endsWith(" / " + parts[2])) return i+1;
        }
        return 0;
    }
}
