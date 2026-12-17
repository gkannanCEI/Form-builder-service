package com.formbuilder.forms.repo;

import com.formbuilder.forms.entity.Submission;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface SubmissionRepository extends JpaRepository<Submission, UUID> {

    List<Submission> findByFormId(Long formId);

    List<Submission> findByFormIdOrderByCreatedAtDesc(Long formId);

    List<Submission> findByFormIdIn(Collection<Long> formIds);

    List<Submission> findByUserId(Long userId);

    List<Submission> findByFormIdAndUserId(Long formId, Long userId);

    long deleteByFormId(Long formId);
}
