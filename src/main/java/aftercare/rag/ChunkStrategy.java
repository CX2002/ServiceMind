package aftercare.rag;

enum ChunkStrategy {
    STRUCTURED("structured"),
    FIXED("fixed"),
    RECURSIVE("recursive"),
    SEMANTIC("semantic"),
    PARENT_CHILD("parent-child");

    final String key;

    ChunkStrategy(String key) {
        this.key = key;
    }

    static ChunkStrategy from(String key) {
        for (ChunkStrategy strategy : values()) {
            if (strategy.key.equals(key)) {
                return strategy;
            }
        }
        throw new IllegalArgumentException("未知的分块策略");
    }
}
