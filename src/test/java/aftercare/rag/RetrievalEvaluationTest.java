package aftercare.rag;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.VectorStore;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class RetrievalEvaluationTest {
    @TempDir Path temp;

    @Test
    void expandedCorpusHasUniqueTargetsAndScopedResults() throws Exception {
        Path root = Path.of(System.getProperty("evaluation.root", "."));
        var files = Files.readAllLines(root.resolve("evaluation/manuals.txt"));
        var cases = Files.readAllLines(root.resolve("evaluation/benchmark.tsv"));
        assertThat(files).hasSize(31).doesNotHaveDuplicates();
        assertThat(cases).hasSize(100).doesNotHaveDuplicates();
        try (var index = new KeywordIndex(temp.toString())) {
            var kb = new KnowledgeBase(new DocumentParser(), new Chunker(), mock(VectorStore.class),
                    index, mock(EmbeddingModel.class));
            var ids = new java.util.HashSet<String>();
            var all = new java.util.ArrayList<KnowledgeChunk>();
            for (var path : files) {
                String file = Path.of(path).getFileName().toString();
                String model = file.substring(0,4).toLowerCase(Locale.ROOT);
                var result = kb.ingest(file, model, Files.readAllBytes(root.resolve(path)), ChunkStrategy.STRUCTURED);
                ids.add(result.documentId());
                all.addAll(index.chunks(result.documentId(), 100));
            }
            assertThat(ids).hasSize(31);
            int first=0, hits=0;
            double reciprocal=0;
            for (String line : cases) {
                var fields = line.split("\t");
                var plan = QueryPlan.from(fields[0]);
                var decision = ProductResolver.resolve(plan, "", index, ids);
                assertThat(decision.message()).as(line).isNull();
                assertThat(decision.scope()).as(line).isEqualTo(fields[1]);
                assertThat(all.stream().filter(c -> c.product().equals(fields[1])
                        && c.title().endsWith(" / " + fields[2])).count()).as(line).isEqualTo(1);
                var list = index.recall(plan, decision.scope(), 10, ids);
                assertThat(list).allMatch(c -> c.product().equals(fields[1]) && ids.contains(c.documentId()));
                int rank = RetrievalBenchmark.rank(list, fields);
                if (rank == 1) first++;
                if (rank > 0 && rank <= 3) { hits++; reciprocal += 1.0 / rank; }
                System.out.printf("EXTENDED %d %s%n",rank,line);
            }
            System.out.printf(Locale.ROOT,"CORPUS docs=%d chunks=%d Hit1=%d Hit3=%d MRR3=%.4f%n",
                    ids.size(), all.size(), first, hits, reciprocal / cases.size());
            assertThat(hits).isGreaterThanOrEqualTo(80);
            for (String code : List.of("E03","E11","E21","E31")) {
                var result = ProductResolver.resolve(QueryPlan.from(code + " 怎么办？"), "", index, ids);
                assertThat(result.options()).as(code).hasSizeGreaterThanOrEqualTo(2);
            }
        }
    }

    @Test
    void evaluateKeywordRetrieval() throws Exception {
        Path root = Path.of(System.getProperty("evaluation.root", "."));
        var questions = Files.readAllLines(root.resolve("evaluation/cases.tsv"));
        try (var index = new KeywordIndex(temp.toString())) {
            var kb = new KnowledgeBase(new DocumentParser(), new Chunker(), mock(VectorStore.class),
                    index, mock(EmbeddingModel.class));
            for (var file : List.of("A100-安装与连接.md", "A100-故障与维护.md", "A200-安装与故障.md")) {
                kb.ingest(file, file.substring(0, 4).toLowerCase(Locale.ROOT),
                        Files.readAllBytes(root.resolve("sample-data").resolve(file)), ChunkStrategy.STRUCTURED);
            }
            for (String line : Files.readAllLines(root.resolve("evaluation/routing.tsv"))) {
                var item = line.split("\t");
                var result = ProductResolver.resolve(QueryPlan.from(item[0]), "", index);
                String action = result.message() == null ? result.scope()
                        : result.options().isEmpty() ? "NO_EVIDENCE" : "CLARIFY";
                assertThat(action).as(item[0]).isEqualTo(item[1]);
            }
            int hits = 0;
            int first = 0;
            double reciprocal = 0;
            for (var line : questions) {
                var query = line.split("\t");
                var plan = QueryPlan.from(query[0]);
                var product = ProductResolver.resolve(plan, "", index).scope();
                assertThat(product).isEqualTo(query[1]);
                var results = index.recall(plan, product, 3);
                assertThat(results).allMatch(chunk -> chunk.product().equals(product));
                int rank = 0;
                for (int i = 0; i < results.size(); i++) {
                    if (results.get(i).title().endsWith(query[2])) {
                        rank = i + 1;
                        break;
                    }
                }
                if (rank == 1) first++;
                if (rank > 0) {
                    hits++;
                    reciprocal += 1.0 / rank;
                }
                System.out.printf("LUCENE rank=%d  %s  %s%n", rank, query[0], query[2]);
            }
            System.out.printf(Locale.ROOT, "LUCENE Hit@3=%d/%d MRR@3=%.4f%n",
                    hits, questions.size(), reciprocal / questions.size());
            System.out.printf("LUCENE Hit@1=%d/%d%n", first, questions.size());
            assertThat(hits).isEqualTo(questions.size());
            assertThat(first).isGreaterThanOrEqualTo(15);
            if (Boolean.getBoolean("evaluation.benchmark")) measure(index, questions);
        }
    }

    // Single client, warmed Lucene only. No embedding, network, reranking or generation.
    private static void measure(KeywordIndex index, List<String> questions) throws Exception {
        int warmup = 3, rounds = 20;
        long[] nanos = new long[rounds * questions.size()];
        int samples = 0;
        for (int pass = -warmup; pass < rounds; pass++) {
            for (String line : questions) {
                String question = line.split("\t")[0];
                long start = System.nanoTime();
                var plan = QueryPlan.from(question);
                var product = ProductResolver.resolve(plan, "", index).scope();
                var result = index.recall(plan, product, 3);
                long elapsed = System.nanoTime() - start;
                if (result.isEmpty()) throw new AssertionError(question);
                if (pass >= 0) nanos[samples++] = elapsed;
            }
        }
        Arrays.sort(nanos);
        System.out.printf(Locale.ROOT, "LUCENE samples=%d p50=%.3fms p95=%.3fms max=%.3fms%n",
                samples, nanos[(samples-1)/2]/1e6, nanos[(int)Math.ceil(samples*.95)-1]/1e6, nanos[samples-1]/1e6);
    }
}
