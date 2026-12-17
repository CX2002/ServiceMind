package aftercare.rag;

import java.io.IOException;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import static org.springframework.http.HttpStatus.BAD_GATEWAY;

@Component
class HybridSearch {
    private static final int TOP_K = 10;
    private static final int FUSED_LIMIT = 12;
    private static final int RRF_CONSTANT = 60;

    private final VectorStore vectors;
    private final KeywordIndex keywords;
    private final double threshold;

    HybridSearch(VectorStore vectors, KeywordIndex keywords,
            @Value("${rag.vector-threshold}") double threshold) {
        this.vectors = vectors;
        this.keywords = keywords;
        this.threshold = threshold;
    }

    String productScope(QueryPlan plan, String requestedProduct) throws IOException {
        return requestedProduct.isEmpty() ? keywords.knownProduct(plan.identifiers()) : requestedProduct;
    }

    ProductResolver.Decision resolve(QueryPlan plan, String product) throws IOException {
        return ProductResolver.resolve(plan, product, keywords);
    }

    ProductResolver.Decision resolve(QueryPlan plan, String product, java.util.Set<String> docs) throws IOException {
        return ProductResolver.resolve(plan, product, keywords, docs);
    }

    record Recall(List<KnowledgeChunk> vectors, List<KnowledgeChunk> keywords, List<KnowledgeChunk> fused) {}

    List<KnowledgeChunk> recall(QueryPlan plan, String product) throws IOException {
        return retrieve(plan, product).fused();
    }

    Recall retrieve(QueryPlan plan, String product) throws IOException {
        return retrieve(plan, product, null);
    }

    Recall retrieve(QueryPlan plan, String product, java.util.Set<String> docs) throws IOException {
        if (docs != null && docs.isEmpty()) return new Recall(List.of(), List.of(), List.of());
        var keywordRank = keywords.recall(plan, product, TOP_K, docs);
        var semanticHits = new LinkedHashMap<String, Document>();
        try {
            for (String query : plan.semanticQueries()) {
                var request = SearchRequest.builder().query(query).topK(TOP_K * 3).similarityThreshold(threshold);
                var filters = new FilterExpressionBuilder();
                var filter = product.isEmpty() ? null : filters.eq("product", product);
                if (docs != null) {
                    var membership = filters.in("document_id", docs.toArray());
                    filter = filter == null ? membership : filters.and(filter, membership);
                }
                if (filter != null) request.filterExpression(filter.build());
                for (var doc : vectors.similaritySearch(request.build())) {
                    semanticHits.merge(doc.getId(), doc, (left, right) ->
                            similarity(left) >= similarity(right) ? left : right);
                }
            }
        } catch (RuntimeException ex) {
            throw new ResponseStatusException(BAD_GATEWAY, "向量检索服务暂不可用", ex);
        }

        var candidateIds = new HashSet<>(semanticHits.keySet());
        keywordRank.forEach(chunk -> candidateIds.add(chunk.id()));
        var published = keywords.publishedChunks(candidateIds);
        var vectorRank = semanticHits.values().stream()
                .filter(doc -> published.containsKey(doc.getId()))
                .filter(doc -> docs == null || docs.contains(published.get(doc.getId()).documentId()))
                .filter(doc -> product.isEmpty() || product.equals(published.get(doc.getId()).product()))
                .sorted(Comparator.comparingDouble(HybridSearch::similarity).reversed())
                .limit(TOP_K).map(doc -> published.get(doc.getId())).toList();
        var validKeywords = keywordRank.stream().filter(chunk -> published.containsKey(chunk.id())).toList();
        return new Recall(vectorRank, validKeywords, fuse(vectorRank, validKeywords));
    }

    static double contribution(int rank) {
        return rank == 0 ? 0 : 1.0 / (RRF_CONSTANT + rank);
    }

    static List<KnowledgeChunk> fuse(List<KnowledgeChunk> vectorRank, List<KnowledgeChunk> keywordRank) {
        Map<String, Double> scores = new HashMap<>();
        Map<String, KnowledgeChunk> candidates = new HashMap<>();
        for (List<KnowledgeChunk> ranked : List.of(vectorRank, keywordRank)) {
            for (int index = 0; index < ranked.size(); index++) {
                var chunk = ranked.get(index);
                candidates.put(chunk.id(), chunk);
                scores.merge(chunk.id(), contribution(index + 1), Double::sum);
            }
        }
        return candidates.values().stream()
                .sorted(Comparator.<KnowledgeChunk>comparingDouble(chunk -> scores.get(chunk.id()))
                        .reversed().thenComparing(KnowledgeChunk::id))
                .limit(FUSED_LIMIT).toList();
    }

    List<KnowledgeChunk> contexts(List<KnowledgeChunk> ranked, int limit) throws IOException {
        var parentIds = ranked.stream().map(KnowledgeChunk::parentId).filter(java.util.Objects::nonNull)
                .collect(java.util.stream.Collectors.toSet());
        var parents = keywords.publishedChunks(parentIds);
        var unique = new LinkedHashMap<String, KnowledgeChunk>();
        for (var hit : ranked) {
            var parent = hit.parentId() == null ? null : parents.get(hit.parentId());
            var context = parent != null && parent.parent() && parent.documentId().equals(hit.documentId())
                    && parent.product().equals(hit.product()) ? parent : hit;
            unique.putIfAbsent(context.id(), context);
            if (unique.size() == limit) {
                break;
            }
        }
        return List.copyOf(unique.values());
    }

    private static double similarity(Document doc) {
        return doc.getScore() == null ? 0 : doc.getScore();
    }
}
