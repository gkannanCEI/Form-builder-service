package com.formbuilder.grants.repo;

import com.formbuilder.grants.entity.Form;
import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface FormRepository extends JpaRepository<Form, UUID> {

    List<Form> findByCreatorId(Long creatorId);

    List<Form> findByCreatorIdOrderByCreatedAtDesc(Long creatorId);

    java.util.Optional<Form> findByTitleAndCreatorId(String title, Long creatorId);

    List<Form> findByStatus(String status);

    List<Form> findByFundingRoundId(String fundingRoundId);
}
