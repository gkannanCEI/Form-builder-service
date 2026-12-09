package com.formbuilder.service;

import com.formbuilder.forms.entity.KnowledgeBase;
import com.formbuilder.forms.repo.KnowledgeBaseRepository;
import com.formbuilder.vector.VectorStore;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Knowledge base CRUD scoped to the owning user, kept in sync with the vector index.
 * Vector indexing failures (Milvus down, embedding error) never fail the database operation.
 */
@Service
public class KnowledgeBaseService {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeBaseService.class);

    private final KnowledgeBaseRepository repository;
    private final VectorStore vectorStore;

    public KnowledgeBaseService(KnowledgeBaseRepository repository, VectorStore vectorStore) {
        this.repository = repository;
        this.vectorStore = vectorStore;
    }

    public List<KnowledgeBase> getAll(Long userId) {
        return repository.findByUserIdOrderByCreatedAtDesc(userId);
    }

    public Optional<KnowledgeBase> find(UUID id, Long userId) {
        return repository.findByIdAndUserId(id, userId);
    }

    public KnowledgeBase create(Long userId, String key, String value) {
        KnowledgeBase item = new KnowledgeBase();
        item.setKey(key);
        item.setValue(value);
        item.setUserId(userId);
        item = repository.save(item);
        index(item, key + ": " + value, key);
        return item;
    }

    public Optional<KnowledgeBase> update(UUID id, Long userId, String key, String value) {
        Optional<KnowledgeBase> found = repository.findByIdAndUserId(id, userId);
        if (found.isEmpty()) {
            return Optional.empty();
        }
        KnowledgeBase item = found.get();
        item.setKey(key);
        item.setValue(value);
        item = repository.save(item);
        index(item, key + ": " + value, key);
        return Optional.of(item);
    }

    /** @return false when the item does not exist for this user. */
    public boolean delete(UUID id, Long userId) {
        Optional<KnowledgeBase> found = repository.findByIdAndUserId(id, userId);
        if (found.isEmpty()) {
            return false;
        }
        repository.delete(found.get());
        vectorStore.remove(id.toString());
        return true;
    }

    public KnowledgeBase createDocument(Long userId, String fileName, long fileSize, String extractedText) {
        KnowledgeBase item = new KnowledgeBase();
        item.setKey(fileName);
        item.setValue(extractedText);
        item.setUserId(userId);
        item.setType("document");
        item.setFileName(fileName);
        item.setFileSize((int) Math.min(fileSize, Integer.MAX_VALUE));
        item = repository.save(item);
        index(item, fileName + ": " + extractedText, fileName);
        return item;
    }

    private void index(KnowledgeBase item, String content, String key) {
        try {
            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("userId", item.getUserId());
            metadata.put("key", key);
            vectorStore.upsert(item.getId().toString(), content, metadata);
        } catch (Exception e) {
            log.error("Milvus indexing error for {}: {}", item.getId(), e.getMessage());
        }
    }
}
