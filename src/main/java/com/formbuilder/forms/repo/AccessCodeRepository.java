package com.formbuilder.forms.repo;

import com.formbuilder.forms.entity.AccessCode;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface AccessCodeRepository extends JpaRepository<AccessCode, UUID> {

    Optional<AccessCode> findByCode(String code);

    List<AccessCode> findByFormId(UUID formId);

    long deleteByFormId(UUID formId);
}
