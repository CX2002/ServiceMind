package aftercare.rag;

record KnowledgeChunk(String id, String documentId, String filename, String title, Integer page,
        int position, String product, String text, String strategy, boolean parent, String parentId) {
    KnowledgeChunk(String id, String documentId, String filename, String title, Integer page,
            int position, String product, String text) {
        this(id, documentId, filename, title, page, position, product, text, ChunkStrategy.STRUCTURED.key, false, null);
    }
}
