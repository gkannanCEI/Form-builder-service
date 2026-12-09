package com.formbuilder.forms.repo;

import com.formbuilder.forms.entity.KnowledgeBase;
import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface KnowledgeBaseRepository extends JpaRepository<KnowledgeBase, UUID> {

    List<KnowledgeBase> findByUserId(Long userId);

    List<KnowledgeBase> findByUserIdOrderByCreatedAtDesc(Long userId);

    java.util.Optional<KnowledgeBase> findByIdAndUserId(UUID id, Long userId);
}
