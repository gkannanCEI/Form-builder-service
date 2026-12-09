package com.formbuilder.grants.repo;

import com.formbuilder.grants.entity.Section;
import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface SectionRepository extends JpaRepository<Section, UUID> {

    List<Section> findByFormIdOrderBySortOrderAsc(UUID formId);

    void deleteByFormId(UUID formId);
}
