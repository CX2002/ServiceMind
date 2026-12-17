package aftercare.rag;

import java.io.IOException;
import java.util.Arrays;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import jakarta.annotation.PreDestroy;
import org.apache.lucene.analysis.cjk.CJKAnalyzer;
import org.apache.lucene.analysis.tokenattributes.CharTermAttribute;
import org.apache.lucene.document.Document;
import org.apache.lucene.document.Field;
import org.apache.lucene.document.StoredField;
import org.apache.lucene.document.StringField;
import org.apache.lucene.document.TextField;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.index.Term;
import org.apache.lucene.search.BooleanClause;
import org.apache.lucene.search.BooleanQuery;
import org.apache.lucene.search.BoostQuery;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.Query;
import org.apache.lucene.search.TermInSetQuery;
import org.apache.lucene.search.TermQuery;
import org.apache.lucene.store.FSDirectory;
import org.apache.lucene.util.BytesRef;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
class KeywordIndex implements AutoCloseable {
    private static final Set<String> SUMMARY_FIELDS =
            Set.of("document_id", "filename", "product", "strategy", "kind", "has_original");
    private static final Set<String> CHUNK_FIELDS = Set.of("id", "document_id", "filename", "product", "strategy",
            "kind", "page", "position", "title", "body", "parent_title", "parent_body", "parent_id");
    private static final String ORIGINAL = "original_file";
    private final FSDirectory directory;
    private final CJKAnalyzer analyzer = new CJKAnalyzer();

    KeywordIndex(@Value("${rag.index-path}") String path) throws IOException {
        directory = FSDirectory.open(Files.createDirectories(Path.of(path)));
        if (!DirectoryReader.indexExists(directory)) {
            try (var writer = writer()) {
                writer.commit();
            }
        }
    }

    void publish(String documentId, List<KnowledgeChunk> chunks) throws IOException {
        publish(documentId, chunks, null);
    }

    void publish(String documentId, List<KnowledgeChunk> chunks, byte[] original) throws IOException {
        var entries = new ArrayList<Document>(chunks.size());
        for (var chunk : chunks) {
            var entry = luceneDocument(chunk);
            if (original != null && !chunk.parent()) {
                entry.add(new StringField("has_original", "true", Field.Store.YES));
                entry.add(new StoredField(ORIGINAL, original));
                original = null;
            }
            entries.add(entry);
        }
        try (var writer = writer()) {
            writer.updateDocuments(new Term("document_id", documentId), entries);
            writer.commit();
        }
    }

    byte[] original(String documentId) throws IOException {
        try (var reader = DirectoryReader.open(directory)) {
            var searcher = new IndexSearcher(reader);
            var query = new BooleanQuery.Builder()
                    .add(new TermQuery(new Term("document_id", documentId)), BooleanClause.Occur.FILTER)
                    .add(new TermQuery(new Term("has_original", "true")), BooleanClause.Occur.FILTER)
                    .build();
            var hits = searcher.search(query, 1).scoreDocs;
            if (hits.length == 0) {
                return null;
            }
            var bytes = reader.storedFields().document(hits[0].doc, Set.of(ORIGINAL)).getBinaryValue(ORIGINAL);
            return Arrays.copyOfRange(bytes.bytes, bytes.offset, bytes.offset + bytes.length);
        }
    }

    boolean containsDocument(String documentId) throws IOException {
        try (var reader = DirectoryReader.open(directory)) {
            return new IndexSearcher(reader).count(new TermQuery(new Term("document_id", documentId))) > 0;
        }
    }

    void removeDocument(String documentId) throws IOException {
        try (var writer = writer()) {
            writer.deleteDocuments(new Term("document_id", documentId));
            writer.commit();
        }
    }

    record DocumentSummary(String documentId, String filename, String product, int chunkCount, String strategy,
            boolean hasOriginal) {
        DocumentSummary withOneMoreChunk(boolean original) {
            return new DocumentSummary(documentId, filename, product, chunkCount + 1, strategy, hasOriginal || original);
        }
    }

    List<DocumentSummary> documents() throws IOException {
        try (var reader = DirectoryReader.open(directory)) {
            var summaries = new LinkedHashMap<String, DocumentSummary>();
            for (var segment : reader.leaves()) {
                var leaf = segment.reader();
                var live = leaf.getLiveDocs();
                var fields = leaf.storedFields();
                for (int id = 0; id < leaf.maxDoc(); id++) {
                    if (live != null && !live.get(id)) {
                        continue;
                    }
                    var doc = fields.document(id, SUMMARY_FIELDS);
                    if ("parent".equals(doc.get("kind"))) {
                        continue;
                    }
                    String documentId = doc.get("document_id");
                    boolean original = doc.get("has_original") != null;
                    summaries.compute(documentId, (key, summary) -> summary == null
                            ? new DocumentSummary(key, doc.get("filename"), doc.get("product"), 1, strategy(doc), original)
                            : summary.withOneMoreChunk(original));
                }
            }
            return List.copyOf(summaries.values()).reversed();
        }
    }

    List<KnowledgeChunk> chunks(String documentId, int limit) throws IOException {
        return search(new TermQuery(new Term("document_id", documentId)), limit).stream()
                .sorted(java.util.Comparator.comparingInt(KnowledgeChunk::position)).toList();
    }

    Map<String, KnowledgeChunk> publishedChunks(Set<String> candidates) throws IOException {
        if (candidates.isEmpty()) {
            return Map.of();
        }
        var ids = new TermInSetQuery("id", candidates.stream().map(BytesRef::new).toList());
        return search(ids, candidates.size()).stream()
                .collect(java.util.stream.Collectors.toMap(KnowledgeChunk::id, chunk -> chunk));
    }

    private static Query within(Query query, Set<String> docs) {
        if (docs == null) return query;
        return new BooleanQuery.Builder().add(query, BooleanClause.Occur.MUST)
                .add(new TermInSetQuery("document_id", docs.stream().map(BytesRef::new).toList()),
                        BooleanClause.Occur.FILTER).build();
    }

    boolean containsCode(String code, Set<String> docs) throws IOException {
        try (var reader = DirectoryReader.open(directory)) {
            return new IndexSearcher(reader).count(within(new TermQuery(new Term("identifier", code)), docs)) > 0;
        }
    }

    List<String> productsForCode(String code, Set<String> docs) throws IOException {
        var products = new java.util.TreeSet<String>();
        try (var reader = DirectoryReader.open(directory)) {
            var searcher = new IndexSearcher(reader);
            var query = within(new TermQuery(new Term("identifier", code)), docs);
            var fields = searcher.storedFields();
            org.apache.lucene.search.ScoreDoc after = null;
            while (true) {
                var page = searcher.searchAfter(after, query, 128).scoreDocs;
                for (var hit : page) {
                    var model = fields.document(hit.doc, Set.of("product")).get("product");
                    if (model != null && !model.isBlank()) products.add(model);
                }
                if (page.length < 128) break;
                after = page[page.length - 1];
            }
        }
        return List.copyOf(products);
    }

    String knownProduct(Set<String> identifiers) throws IOException {
        return knownProduct(identifiers, null);
    }

    String knownProduct(Set<String> identifiers, Set<String> docs) throws IOException {
        try (var reader = DirectoryReader.open(directory)) {
            var searcher = new IndexSearcher(reader);
            String product = "";
            for (String id : identifiers) {
                if (searcher.count(within(new TermQuery(new Term("product", id)), docs)) > 0) {
                    if (!product.isEmpty()) {
                        return "";
                    }
                    product = id;
                }
            }
            return product;
        }
    }

    List<KnowledgeChunk> recall(QueryPlan plan, String product, int limit) throws IOException {
        return recall(plan, product, limit, null);
    }

    List<KnowledgeChunk> recall(QueryPlan plan, String product, int limit, Set<String> docs) throws IOException {
        var matches = new BooleanQuery.Builder();
        for (String token : tokens(String.join(" ", plan.semanticQueries()))) {
            matches.add(new TermQuery(new Term("body", token)), BooleanClause.Occur.SHOULD);
            matches.add(new BoostQuery(new TermQuery(new Term("title", token)), 1.4f), BooleanClause.Occur.SHOULD);
        }
        for (String id : plan.identifiers()) {
            matches.add(new BoostQuery(new TermQuery(new Term("identifier", id)), 7), BooleanClause.Occur.SHOULD);
        }
        matches.setMinimumNumberShouldMatch(1);
        var query = new BooleanQuery.Builder().add(matches.build(), BooleanClause.Occur.MUST);
        query.add(new TermQuery(new Term("kind", "parent")), BooleanClause.Occur.MUST_NOT);
        if (!product.isEmpty()) {
            query.add(new TermQuery(new Term("product", product)), BooleanClause.Occur.FILTER);
        }
        return search(within(query.build(), docs), limit);
    }

    private Set<String> tokens(String text) throws IOException {
        var tokens = new java.util.LinkedHashSet<String>();
        try (var stream = analyzer.tokenStream("body", text)) {
            var term = stream.addAttribute(CharTermAttribute.class);
            stream.reset();
            while (stream.incrementToken()) {
                if (tokens.size() < 96) {
                    tokens.add(term.toString());
                }
            }
            stream.end();
        }
        return tokens;
    }

    private List<KnowledgeChunk> search(Query query, int size) throws IOException {
        try (var reader = DirectoryReader.open(directory)) {
            var searcher = new IndexSearcher(reader);
            var fields = searcher.storedFields();
            var chunks = new ArrayList<KnowledgeChunk>();
            for (var hit : searcher.search(query, size).scoreDocs) {
                Document doc = fields.document(hit.doc, CHUNK_FIELDS);
                var page = doc.getField("page");
                boolean parent = "parent".equals(doc.get("kind"));
                chunks.add(new KnowledgeChunk(doc.get("id"), doc.get("document_id"), doc.get("filename"),
                        doc.get(parent ? "parent_title" : "title"), page == null ? null : page.numericValue().intValue(),
                        doc.getField("position").numericValue().intValue(), doc.get("product"),
                        doc.get(parent ? "parent_body" : "body"), strategy(doc), parent, doc.get("parent_id")));
            }
            return chunks;
        }
    }

    private Document luceneDocument(KnowledgeChunk chunk) {
        var doc = new Document();
        doc.add(new StringField("id", chunk.id(), Field.Store.YES));
        doc.add(new StringField("document_id", chunk.documentId(), Field.Store.YES));
        doc.add(new StoredField("filename", chunk.filename()));
        doc.add(new StringField("product", chunk.product(), Field.Store.YES));
        doc.add(new StoredField("position", chunk.position()));
        doc.add(new StoredField("strategy", chunk.strategy()));
        if (chunk.page() != null) {
            doc.add(new StoredField("page", chunk.page()));
        }
        if (chunk.parent()) {
            doc.add(new StringField("kind", "parent", Field.Store.YES));
            doc.add(new StoredField("parent_title", chunk.title()));
            doc.add(new StoredField("parent_body", chunk.text()));
            return doc;
        }
        doc.add(new TextField("title", chunk.title(), Field.Store.YES));
        doc.add(new TextField("body", chunk.text(), Field.Store.YES));
        if (chunk.parentId() != null) {
            doc.add(new StoredField("parent_id", chunk.parentId()));
        }
        for (String id : QueryPlan.identifiers(chunk.title() + " " + chunk.text())) {
            doc.add(new StringField("identifier", id, Field.Store.NO));
        }
        return doc;
    }

    private static String strategy(Document doc) {
        String value = doc.get("strategy");
        return value == null ? ChunkStrategy.STRUCTURED.key : value;
    }

    private IndexWriter writer() throws IOException {
        return new IndexWriter(directory, new IndexWriterConfig(analyzer).setCommitOnClose(false));
    }

    @PreDestroy
    @Override
    public void close() throws IOException {
        analyzer.close();
        directory.close();
    }
}
