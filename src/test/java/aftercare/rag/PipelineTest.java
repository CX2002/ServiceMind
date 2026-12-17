package aftercare.rag;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import org.springframework.web.server.ResponseStatusException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PipelineTest {
    @Test
    void onlyPreviewsAnAgreedSourceForTheSelectedModel() {
        var a = new KnowledgeChunk("a", "1", "a.md", "卡纸", null, 1, "a100", "原文");
        var b = new KnowledgeChunk("b", "2", "b.md", "连接", null, 1, "a100", "其他");
        var agreed = new HybridSearch.Recall(List.of(a), List.of(a), List.of(a));
        var preview = AnswerService.sourcePreview("a100", List.of(a), agreed);
        assertThat(preview.answer()).endsWith("原文");
        assertThat(preview.references()).containsExactly("S1");
        assertThat(AnswerService.sourcePreview("a200", List.of(a), agreed)).isNull();
        assertThat(AnswerService.sourcePreview("a100", List.of(b), agreed)).isNull();
        assertThat(AnswerService.sourcePreview("a100", List.of(a),
                new HybridSearch.Recall(List.of(b), List.of(a), List.of(a)))).isNull();
    }

    @Test
    void rejectsTruncatedOrTrailingModelOutput() {
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        String valid = """
                {"answer":"检查后盖","references":["S1"]}
                """;
        assertThat(AnswerService.decode(json, valid).references()).containsExactly("S1");
        assertThat(AnswerService.decode(json, valid + "{}")).isNull();
        assertThat(AnswerService.decode(json, valid.substring(0, 10))).isNull();
    }

    @TempDir Path temp;
    private final DocumentParser parser = new DocumentParser();
    private final Chunker chunker = new Chunker();

    @Test
    void listsPersistedDocumentsAndCountsOnlyPublishedChunks() throws Exception {
        try (var index = new KeywordIndex(temp.toString())) {
            var a = new KnowledgeChunk("a", "doc", "manual.md", "E03", null, 1, "a100", "检查后盖。");
            var b = new KnowledgeChunk("b", "doc", "manual.md", "维护", null, 2, "a100", "检查卡扣。");
            index.publish("doc", List.of(a, b));
            index.publish("doc", List.of(a));
        }
        try (var index = new KeywordIndex(temp.toString())) {
            assertThat(index.documents())
                    .containsExactly(new KeywordIndex.DocumentSummary("doc", "manual.md", "a100", 1, "structured", false));
        }
    }

    @Test
    void removesPublishedChunksAndParentsOnlyAfterVectorDeletionSucceeds() throws Exception {
        try (var index = new KeywordIndex(temp.toString())) {
            var vectors = mock(VectorStore.class);
            var kb = new KnowledgeBase(parser, chunker, vectors, index, mock(EmbeddingModel.class));
            byte[] bytes = utf8("# A100\n## E03\n关闭电源后检查后盖卡扣。");
            var saved = kb.ingest("manual.md", "a100", bytes, ChunkStrategy.PARENT_CHILD);
            var retained = kb.ingest("manual.md", "a200", bytes, ChunkStrategy.PARENT_CHILD);
            var chunks = index.chunks(saved.documentId(), 10);
            var filter = new FilterExpressionBuilder().eq("document_id", saved.documentId()).build();
            doThrow(new IllegalStateException("temporary failure")).doNothing().when(vectors).delete(eq(filter));
            assertThatThrownBy(() -> kb.delete(saved.documentId())).isInstanceOf(ResponseStatusException.class);
            assertThat(index.chunks(saved.documentId(), 10)).isEqualTo(chunks);

            kb.delete(saved.documentId());
            assertThat(index.documents()).extracting(KeywordIndex.DocumentSummary::documentId)
                    .containsExactly(retained.documentId());
            assertThat(index.chunks(saved.documentId(), 10)).isEmpty();
            assertThat(index.publishedChunks(chunks.stream().map(KnowledgeChunk::id)
                    .collect(java.util.stream.Collectors.toSet()))).isEmpty();
            var child = chunks.stream().filter(chunk -> !chunk.parent()).findFirst().orElseThrow();
            when(vectors.similaritySearch(any(SearchRequest.class)))
                    .thenReturn(List.of(Document.builder().id(child.id()).text(child.text()).score(1.0).build()));
            var search = new HybridSearch(vectors, index, 0.55);
            assertThat(search.recall(QueryPlan.from("A100 E03"), "a100")).isEmpty();
            assertThatThrownBy(() -> kb.delete(saved.documentId())).isInstanceOf(ResponseStatusException.class);
            assertThat(kb.ingest("manual.md", "a100", bytes, ChunkStrategy.PARENT_CHILD).alreadyIndexed()).isFalse();
        }
    }

    @Test
    void preservesMarkdownHeadingsHtmlTableAndPdfPageNumbers() throws Exception {
        var markdown = parser.parse("manual.md", utf8("# A100\n\n## E03\n故障排查\n"));
        assertThat(markdown).containsExactly(new DocumentParser.Section("A100 / E03", null, "故障排查"));

        var html = parser.parse("manual.html", utf8("""
                <html><head><meta charset="UTF-8"></head><body>
                <h1>产品参数</h1><table><tr><td>额定电压</td><td>220 V</td></tr></table>
                </body></html>
                """));
        assertThat(html).singleElement().satisfies(section -> {
            assertThat(section.title()).isEqualTo("产品参数");
            assertThat(section.text()).containsPattern("额定电压\\s*\\|\\s*220 V");
        });

        try (var pdf = new PDDocument(); var bytes = new ByteArrayOutputStream()) {
            var font = new PDType1Font(Standard14Fonts.FontName.HELVETICA);
            for (String content : List.of("Model A100", "Error E03")) {
                var page = new PDPage();
                pdf.addPage(page);
                try (var stream = new PDPageContentStream(pdf, page)) {
                    stream.beginText();
                    stream.setFont(font, 12);
                    stream.newLineAtOffset(30, 700);
                    stream.showText(content);
                    stream.endText();
                }
            }
            pdf.save(bytes);
            assertThat(parser.parse("manual.pdf", bytes.toByteArray()))
                    .extracting(DocumentParser.Section::page).containsExactly(1, 2);
        }
    }

    @Test
    void splitsChineseTextWithOverlapAndWithinTokenBudget() {
        String text = java.util.stream.IntStream.range(0, 110)
                .mapToObj(i -> "序号" + i + "，请检查盖板和电源指示灯。")
                .collect(java.util.stream.Collectors.joining());
        var chunks = chunker.split(text);
        assertThat(chunks.size()).isGreaterThan(1);
        assertThat(chunks).allSatisfy(part -> assertThat(chunker.count(part)).isLessThanOrEqualTo(Chunker.CAPACITY));
        String first = chunks.getFirst();
        String second = chunks.get(1);
        assertThat(second).startsWith("序号");
        int overlap = java.util.stream.IntStream.rangeClosed(1, Math.min(first.length(), second.length()))
                .filter(size -> second.startsWith(first.substring(first.length() - size)))
                .max().orElse(0);
        assertThat(overlap).isPositive();
        assertThat(chunker.count(second.substring(0, overlap))).isLessThanOrEqualTo(Chunker.OVERLAP);
        assertThat(chunks.getLast()).endsWith("序号109，请检查盖板和电源指示灯。");
    }

    @Test
    void retriesFailedImportAndDoesNotReembedAlreadyPublishedChunks() throws Exception {
        try (var index = new KeywordIndex(temp.toString())) {
            var vectors = mock(VectorStore.class);
            doThrow(new IllegalStateException("simulated vector error")).doNothing().when(vectors).add(any());
            var kb = new KnowledgeBase(parser, chunker, vectors, index, mock(EmbeddingModel.class));
            byte[] bytes = utf8("# A100\n## E03\n检查后盖两侧卡扣。");
            assertThatThrownBy(() -> kb.ingest("manual.md", "a100", bytes, ChunkStrategy.STRUCTURED))
                    .isInstanceOf(ResponseStatusException.class);
            assertThat(index.knownProduct(java.util.Set.of("a100"))).isEmpty();

            var saved = kb.ingest("manual.md", "a100", bytes, ChunkStrategy.STRUCTURED);
            assertThat(index.chunks(saved.documentId(), 10)).singleElement()
                    .satisfies(chunk -> assertThat(chunk.id()).hasSize(36));
            assertThat(kb.ingest("manual.md", "a100", bytes, ChunkStrategy.STRUCTURED).alreadyIndexed()).isTrue();
            verify(vectors, times(2)).add(any());
        }
    }

    @Test
    void distinguishesFixedRecursiveAndEmbeddingBasedSplits() {
        String firstParagraph = "甲".repeat(150) + "。";
        String longText = firstParagraph + "\n\n" + "乙".repeat(650);
        var fixed = chunker.fixed(longText);
        var recursive = chunker.recursive(longText);
        assertThat(fixed.getFirst()).isNotEqualTo(recursive.getFirst());
        assertThat(recursive.getFirst()).isEqualTo(firstParagraph);
        assertThat(fixed).allSatisfy(part -> assertThat(chunker.count(part)).isLessThanOrEqualTo(450));

        var model = mock(EmbeddingModel.class);
        String text = "打开后盖。   检查卡扣。设备支持网络连接。";
        var sentences = List.of("打开后盖。", "检查卡扣。", "设备支持网络连接。");
        when(model.embed(sentences)).thenReturn(List.of(new float[]{1, 0}, new float[]{1, 0}, new float[]{0, 1}));
        assertThat(chunker.semantic(chunker.semanticUnits(text), model))
                .containsExactly("打开后盖。   检查卡扣。", "设备支持网络连接。");
        verify(model).embed(sentences);
    }

    @Test
    void indexesOnlyChildrenAndExpandsToUniqueStoredParents() throws Exception {
        try (var index = new KeywordIndex(temp.toString())) {
            var vectors = mock(VectorStore.class);
            var kb = new KnowledgeBase(parser, chunker, vectors, index, mock(EmbeddingModel.class));
            byte[] bytes = utf8("A100 故障 E03：请检查后盖两侧卡扣。".repeat(25));
            var saved = kb.ingest("manual.txt", "a100", bytes, ChunkStrategy.PARENT_CHILD);
            var all = index.chunks(saved.documentId(), 100);
            var parents = all.stream().filter(KnowledgeChunk::parent).toList();
            var children = all.stream().filter(chunk -> !chunk.parent()).toList();
            assertThat(saved.parentCount()).isEqualTo(parents.size());
            assertThat(saved.chunkCount()).isEqualTo(children.size());
            assertThat(children.size()).isGreaterThan(parents.size());
            assertThat(children).allSatisfy(child -> {
                assertThat(chunker.count(child.text())).isLessThanOrEqualTo(Chunker.CHILD_CAPACITY);
                assertThat(parents).anySatisfy(parent -> {
                    assertThat(parent.id()).isEqualTo(child.parentId());
                    assertThat(parent.text()).contains(child.text());
                });
            });
            verify(vectors).add(argThat(written -> written.stream().map(Document::getId).toList()
                    .equals(children.stream().map(KnowledgeChunk::id).toList())));
            var hits = index.recall(QueryPlan.from("A100 E03 故障"), "a100", 100);
            assertThat(hits).isNotEmpty().allMatch(chunk -> !chunk.parent());
            var search = new HybridSearch(vectors, index, 0.55);
            assertThat(search.contexts(children, 4)).containsExactlyElementsOf(parents);
            assertThat(index.documents().getFirst().chunkCount()).isEqualTo(children.size());
            assertThat(kb.ingest("manual.txt", "a100", bytes, ChunkStrategy.PARENT_CHILD).alreadyIndexed()).isTrue();
            assertThat(kb.ingest("manual.txt", "a100", bytes, ChunkStrategy.STRUCTURED).documentId())
                    .isEqualTo(saved.documentId());
        }
    }

    @Test
    void rebuildsLegacyDocumentInPlaceAndCanReusePreservedOriginal() throws Exception {
        byte[] original = utf8("# A100\n## E03\n检查后盖。");
        var hash = MessageDigest.getInstance("SHA-256");
        hash.update(utf8("\0fixed\0manual.md\0a100\0"));
        String id = HexFormat.of().formatHex(hash.digest(original));
        var old = new KnowledgeChunk("previous-chunk", id, "manual.md", "A100 / E03", null, 1,
                "a100", "检查后盖。", "fixed", false, null);
        var vectors = mock(VectorStore.class);
        try (var index = new KeywordIndex(temp.toString())) {
            index.publish(id, List.of(old));
            var kb = new KnowledgeBase(parser, chunker, vectors, index, mock(EmbeddingModel.class));
            assertThatThrownBy(() -> kb.changeStrategy(id, ChunkStrategy.PARENT_CHILD, null))
                    .isInstanceOf(ResponseStatusException.class).hasMessageContaining("409");
            assertThatThrownBy(() -> kb.changeStrategy(id, ChunkStrategy.PARENT_CHILD, utf8("另一个文件")))
                    .isInstanceOf(IllegalArgumentException.class);
            doThrow(new IllegalStateException("temporary failure")).doNothing().when(vectors).add(any());
            assertThatThrownBy(() -> kb.changeStrategy(id, ChunkStrategy.PARENT_CHILD, original))
                    .isInstanceOf(ResponseStatusException.class).hasMessageContaining("502");
            assertThat(index.chunks(id, 10)).containsExactly(old);
            assertThat(index.original(id)).isNull();

            var result = kb.changeStrategy(id, ChunkStrategy.PARENT_CHILD, original);
            assertThat(result.documentId()).isEqualTo(id);
            assertThat(result.strategy()).isEqualTo("parent-child");
            assertThat(result.parentCount()).isEqualTo(1);
            var current = index.chunks(id, 10);
            assertThat(index.publishedChunks(java.util.Set.of(old.id()))).isEmpty();
            assertThat(current).hasSize(2).allMatch(chunk -> chunk.documentId().equals(id));
            assertThat(current.getLast().parentId()).isEqualTo(current.getFirst().id());
            assertThat(index.documents()).singleElement().satisfies(doc -> assertThat(doc.hasOriginal()).isTrue());
            verify(vectors).delete(List.of(old.id()));
        }
        try (var index = new KeywordIndex(temp.toString())) {
            var kb = new KnowledgeBase(parser, chunker, vectors, index, mock(EmbeddingModel.class));
            assertThat(index.original(id)).isEqualTo(original);
            assertThat(kb.changeStrategy(id, ChunkStrategy.STRUCTURED, null).strategy()).isEqualTo("structured");
            var upload = kb.ingest("manual.md", "a100", original, ChunkStrategy.FIXED);
            assertThat(upload.alreadyIndexed()).isTrue();
            assertThat(upload.documentId()).isEqualTo(id);
            assertThat(upload.strategy()).isEqualTo("structured");
            assertThat(index.documents()).hasSize(1);
        }
    }

    @Test
    void filtersOtherModelsAndRejectsUnpublishedVectorHits() throws Exception {
        var vectors = mock(VectorStore.class);
        try (var index = new KeywordIndex(temp.toString())) {
            var a100 = new KnowledgeChunk("chunk-a", "doc-a", "a.md", "E03", null, 1, "a100", "A100 E03 是后盖故障。");
            var a200 = new KnowledgeChunk("chunk-b", "doc-b", "b.md", "E03", null, 1, "a200", "A200 E03 是纸盒故障。");
            index.publish(a100.documentId(), List.of(a100));
            index.publish(a200.documentId(), List.of(a200));
            var orphan = Document.builder().id("orphan").text("未发布资料").score(0.99).build();
            when(vectors.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(orphan));

            var pipeline = new HybridSearch(vectors, index, 0.55);
            var query = QueryPlan.from("A100 的 E03 故障怎么处理？");
            assertThat(query.identifiers()).containsExactly("a100", "e03");
            assertThat(query.semanticQueries()).hasSize(2);
            String product = pipeline.productScope(query, "");
            assertThat(product).isEqualTo("a100");
            assertThat(pipeline.recall(query, product)).containsExactly(a100);
            assertThat(HybridSearch.fuse(List.of(a200, a100), List.of(a100))).containsExactly(a100, a200);
        }
    }

    @Test
    void resolvesOnlyMatchingProductsAndRejectsUnknownSampleModels() throws Exception {
        try (var index = new KeywordIndex(temp.toString())) {
            for (String product : List.of("a100", "a200")) {
                index.publish(product, List.of(new KnowledgeChunk(product, product, "demo.md",
                        "E03", null, 1, product, "模拟资料")));
            }
            var pipeline = new HybridSearch(mock(VectorStore.class), index, 0.55);
            assertThat(pipeline.resolve(QueryPlan.from("E03 怎么办"), "").options()).containsExactly("a100","a200");
            assertThat(pipeline.resolve(QueryPlan.from("A100 E03"), "").scope()).isEqualTo("a100");
            assertThat(pipeline.resolve(QueryPlan.from("A200 E03"), "a100").options()).hasSize(2);
            assertThat(pipeline.resolve(QueryPlan.from("A999 E03"), "").message()).contains("暂无");
            assertThat(pipeline.resolve(QueryPlan.from("怎么联网"), "").message()).isNull();
        }
    }

    @Test
    void tracesFusionAndReorderingWithoutInventingScores() {
        var a = new KnowledgeChunk("a", "doc", "a.md", "E03", null, 1, "a100", "后盖");
        var b = new KnowledgeChunk("b", "doc", "a.md", "卡纸", null, 2, "a100", "纸张");
        var recall = new HybridSearch.Recall(List.of(a,b), List.of(b), List.of(b,a));
        var trace = AnswerService.Trace.build(recall, List.of(a,b), List.of(a), List.of(), 10);
        assertThat(trace.rows().getFirst().rrf()).isEqualTo(1.0 / 62 + 1.0 / 61);
        assertThat(trace.rows().getLast().keyword()).isZero();
        assertThat(trace.rows().getLast().rerank()).isOne();
        assertThat(trace.rows().getLast().contextId()).isEqualTo("a");
    }

    @Test
    void scopesClarificationAndRejectsOutOfLibraryVectorHits() throws Exception {
        var vectors = mock(VectorStore.class);
        try (var index = new KeywordIndex(temp.toString())) {
            var a = new KnowledgeChunk("a", "docA", "a.md", "E03", null, 1, "a100", "后盖");
            var b = new KnowledgeChunk("b", "docB", "b.md", "E03", null, 1, "a200", "纸盒");
            index.publish("docA", List.of(a));
            index.publish("docB", List.of(b));
            var search = new HybridSearch(vectors, index, 0.55);
            var plan = QueryPlan.from("E03");
            var docs = java.util.Set.of("docA");
            assertThat(search.resolve(plan, "", docs).scope()).isEqualTo("a100");
            assertThat(search.resolve(plan, "", null).options()).hasSize(2);
            assertThat(search.retrieve(plan, "", java.util.Set.of()).fused()).isEmpty();
            org.mockito.Mockito.verifyNoInteractions(vectors);
            when(vectors.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(
                    Document.builder().id("b").text("other").score(0.99).build()));
            var result = search.retrieve(plan, "", docs);
            assertThat(result.vectors()).isEmpty();
            assertThat(result.fused()).containsExactly(a);
            verify(vectors, times(2)).similaritySearch(argThat((SearchRequest r) ->
                    r.getFilterExpression().toString().contains("document_id")));
        }
    }

    private byte[] utf8(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }
}
