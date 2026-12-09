package com.formbuilder.vector;

import java.util.List;
import java.util.Map;

/**
 * Vector index abstraction over the <code>forms_knowledge_base</code> collection (services/milvus.js).
 * Implementations must be replaceable by a fake in tests.
 */
public interface VectorStore {

    /** One search result (content, metadata JSON, kb_id and the L2 distance). */
    record SearchHit(String kbId, String content, String metadata, float distance) {
    }

    /**
     * Embeds <code>content</code> and (re)indexes it under <code>kbId</code>, replacing any existing entry.
     * Throws when indexing is not possible (Milvus down, embedding failure...).
     */
    void upsert(String kbId, String content, Map<String, Object> metadata);

    /** Removes the entry for <code>kbId</code>. Never throws: failures are only logged. */
    void remove(String kbId);

    /** Semantic search restricted to the entries of <code>userId</code>. Returns an empty list on failure. */
    List<SearchHit> search(String query, Long userId, int limit);
}
