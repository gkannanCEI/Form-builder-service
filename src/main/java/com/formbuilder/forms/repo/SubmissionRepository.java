package com.formbuilder.forms.repo;

import com.formbuilder.forms.entity.Submission;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface SubmissionRepository extends JpaRepository<Submission, UUID> {

    List<Submission> findByFormId(UUID formId);

    List<Submission> findByFormIdOrderByCreatedAtDesc(UUID formId);

    List<Submission> findByFormIdIn(Collection<UUID> formIds);

    List<Submission> findByUserId(Long userId);

    List<Submission> findByFormIdAndUserId(UUID formId, Long userId);

    long deleteByFormId(UUID formId);
}
