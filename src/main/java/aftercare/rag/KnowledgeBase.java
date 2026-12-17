package aftercare.rag;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import static org.springframework.http.HttpStatus.BAD_GATEWAY;
import static org.springframework.http.HttpStatus.CONFLICT;
import static org.springframework.http.HttpStatus.NOT_FOUND;
import static org.springframework.http.HttpStatus.UNPROCESSABLE_ENTITY;

@Service
class KnowledgeBase {
    private static final Logger log = LoggerFactory.getLogger(KnowledgeBase.class);
    static final int MAX_CHUNKS = 10_000;
    private static final int MAX_SEMANTIC_UNITS = 4_096;
    private static final int VECTOR_BATCH = 64;
    private final DocumentParser parser;
    private final Chunker chunker;
    private final VectorStore vectors;
    private final KeywordIndex keywords;
    private final EmbeddingModel embeddings;

    KnowledgeBase(DocumentParser parser, Chunker chunker, VectorStore vectors, KeywordIndex keywords,
            EmbeddingModel embeddings) {
        this.parser = parser;
        this.chunker = chunker;
        this.vectors = vectors;
        this.keywords = keywords;
        this.embeddings = embeddings;
    }

    synchronized void delete(String documentId) throws IOException {
        if (!keywords.containsDocument(documentId)) {
            throw new ResponseStatusException(NOT_FOUND, "没有找到已入库的文档");
        }
        try {
            vectors.delete(new FilterExpressionBuilder().eq("document_id", documentId).build());
        } catch (RuntimeException ex) {
            throw new ResponseStatusException(BAD_GATEWAY, "向量索引删除失败，请重试", ex);
        }
        // Keep the document available by keyword and eligible for retry until vector deletion succeeds.
        keywords.removeDocument(documentId);
    }

    record ImportResult(String documentId, int chunkCount, boolean alreadyIndexed, String strategy, int parentCount) {}

    synchronized ImportResult ingest(String filename, String product, byte[] bytes, ChunkStrategy strategy)
            throws IOException {
        for (var previousStrategy : ChunkStrategy.values()) {
            String previousId = documentId(filename, product, bytes, previousStrategy);
            if (keywords.containsDocument(previousId)) {
                var published = keywords.chunks(previousId, MAX_CHUNKS);
                return importResult(previousId, published, ChunkStrategy.from(published.getFirst().strategy()), true);
            }
        }
        String id = documentId(filename, product, bytes, ChunkStrategy.STRUCTURED);
        return build(id, id, filename, product, bytes, strategy);
    }

    synchronized ImportResult changeStrategy(String id, ChunkStrategy strategy, byte[] submittedOriginal)
            throws IOException {
        var previous = keywords.chunks(id, MAX_CHUNKS);
        if (previous.isEmpty()) {
            throw new ResponseStatusException(NOT_FOUND, "没有找到已入库的文档");
        }
        var first = previous.getFirst();
        var current = ChunkStrategy.from(first.strategy());
        if (current == strategy) {
            return importResult(id, previous, current, true);
        }

        byte[] original = keywords.original(id);
        if (original == null) {
            if (submittedOriginal == null) {
                throw new ResponseStatusException(CONFLICT, "这份旧资料需要补传首次入库时的原文件");
            }
            if (!id.equals(documentId(first.filename(), first.product(), submittedOriginal, current))) {
                throw new IllegalArgumentException("所选文件内容与首次入库的原文件不一致");
            }
            original = submittedOriginal;
        }

        // Stage separate IDs while keeping them stable for retries of the same replacement.
        String nextRevision = first.id() + ":" + strategy.key;
        var result = build(id, nextRevision, first.filename(), first.product(), original, strategy);
        cleanVectors(previous.stream().filter(chunk -> !chunk.parent()).map(KnowledgeChunk::id).toList());
        return result;
    }

    private ImportResult build(String documentId, String chunkNamespace, String filename, String product, byte[] bytes,
            ChunkStrategy strategy) throws IOException {
        List<DocumentParser.Section> sections;
        try {
            sections = parser.parse(filename, bytes);
        } catch (IOException ex) {
            throw new ResponseStatusException(UNPROCESSABLE_ENTITY, "文档解析失败，请检查文件格式及内容", ex);
        }
        var chunks = new ArrayList<KnowledgeChunk>();
        List<List<String>> unitsBySection = strategy == ChunkStrategy.SEMANTIC
                ? sections.stream().map(section -> chunker.semanticUnits(section.text())).toList() : List.of();
        if (unitsBySection.stream().mapToInt(List::size).sum() > MAX_SEMANTIC_UNITS) {
            throw new IllegalArgumentException("文档需要计算的语义单元过多，请拆开上传或选择其他策略");
        }
        for (int index = 0; index < sections.size(); index++) {
            var section = sections.get(index);
            if (strategy == ChunkStrategy.PARENT_CHILD) {
                for (String parent : chunker.parents(section.text())) {
                    var context = addChunk(chunks, documentId, chunkNamespace, filename, product, section, parent,
                            strategy, true, null);
                    for (String child : chunker.children(parent)) {
                        addChunk(chunks, documentId, chunkNamespace, filename, product, section, child, strategy,
                                false, context.id());
                    }
                }
                continue;
            }
            List<String> parts = switch (strategy) {
                case STRUCTURED -> chunker.split(section.text());
                case FIXED -> chunker.fixed(section.text());
                case RECURSIVE -> chunker.recursive(section.text());
                case SEMANTIC -> splitSemantically(unitsBySection.get(index));
                case PARENT_CHILD -> throw new IllegalStateException("父子分块需要单独生成父块");
            };
            for (String part : parts) {
                addChunk(chunks, documentId, chunkNamespace, filename, product, section, part, strategy, false, null);
            }
        }

        var searchable = chunks.stream().filter(chunk -> !chunk.parent()).toList();
        var ids = searchable.stream().map(KnowledgeChunk::id).toList();
        try {
            for (int start = 0; start < searchable.size(); start += VECTOR_BATCH) {
                int end = Math.min(start + VECTOR_BATCH, searchable.size());
                // A previous attempt may have inserted these IDs before publication.
                vectors.delete(ids.subList(start, end));
                vectors.add(searchable.subList(start, end).stream().map(KnowledgeBase::vectorDocument).toList());
            }
        } catch (RuntimeException ex) {
            cleanVectors(ids);
            throw new ResponseStatusException(BAD_GATEWAY, "向量入库失败，请稍后重试", ex);
        }
        keywords.publish(documentId, chunks, bytes);
        return importResult(documentId, chunks, strategy, false);
    }

    private void cleanVectors(List<String> ids) {
        for (int start = 0; start < ids.size(); start += VECTOR_BATCH) {
            try {
                vectors.delete(ids.subList(start, Math.min(start + VECTOR_BATCH, ids.size())));
            } catch (RuntimeException ex) {
                // HybridSearch rejects vector IDs that are no longer published in Lucene.
                log.warn("Could not remove unpublished vectors", ex);
            }
        }
    }

    private List<String> splitSemantically(List<String> units) {
        try {
            return chunker.semantic(units, embeddings);
        } catch (RuntimeException ex) {
            throw new ResponseStatusException(BAD_GATEWAY, "语义分块的 Embedding 服务暂不可用", ex);
        }
    }

    private static KnowledgeChunk addChunk(List<KnowledgeChunk> chunks, String documentId, String chunkNamespace, String filename,
            String product, DocumentParser.Section section, String text, ChunkStrategy strategy, boolean parent,
            String parentId) {
        int position = chunks.size() + 1;
        if (position > MAX_CHUNKS) {
            throw new IllegalArgumentException("分块数量超出限制，请拆分文档后导入");
        }
        String id = UUID.nameUUIDFromBytes((chunkNamespace + ":" + position).getBytes(StandardCharsets.UTF_8)).toString();
        var chunk = new KnowledgeChunk(id, documentId, filename, section.title(), section.page(), position,
                product, text, strategy.key, parent, parentId);
        chunks.add(chunk);
        return chunk;
    }

    private static ImportResult importResult(String documentId, List<KnowledgeChunk> chunks, ChunkStrategy strategy,
            boolean duplicate) {
        int parents = (int) chunks.stream().filter(KnowledgeChunk::parent).count();
        return new ImportResult(documentId, chunks.size() - parents, duplicate, strategy.key, parents);
    }

    static String normalizeProduct(String product) {
        String normalized = product.strip().toLowerCase(Locale.ROOT);
        if (normalized.length() > 64
                || (!normalized.isEmpty() && !normalized.matches("[a-z0-9]+(?:[-_.][a-z0-9]+)*"))) {
            throw new IllegalArgumentException("产品型号只支持字母、数字和段间分隔符（-、_、.），最多 64 字符");
        }
        return normalized;
    }

    private static Document vectorDocument(KnowledgeChunk chunk) {
        Map<String, Object> metadata = new HashMap<>();
        metadata.put("document_id", chunk.documentId());
        metadata.put("source", chunk.filename());
        metadata.put("title", chunk.title());
        metadata.put("product", chunk.product());
        metadata.put("position", chunk.position());
        metadata.put("strategy", chunk.strategy());
        if (chunk.parentId() != null) {
            metadata.put("parent_id", chunk.parentId());
        }
        if (chunk.page() != null) {
            metadata.put("page", chunk.page());
        }
        return new Document(chunk.id(), chunk.text(), metadata);
    }

    private static String documentId(String filename, String product, byte[] bytes, ChunkStrategy strategy) {
        try {
            var hash = MessageDigest.getInstance("SHA-256");
            if (strategy != ChunkStrategy.STRUCTURED) {
                hash.update((byte) 0);
                hash.update(strategy.key.getBytes(StandardCharsets.UTF_8));
                hash.update((byte) 0);
            }
            hash.update(filename.getBytes(StandardCharsets.UTF_8));
            hash.update((byte) 0);
            hash.update(product.getBytes(StandardCharsets.UTF_8));
            hash.update((byte) 0);
            return HexFormat.of().formatHex(hash.digest(bytes));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
