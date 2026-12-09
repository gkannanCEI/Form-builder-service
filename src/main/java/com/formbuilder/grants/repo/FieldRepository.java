package com.formbuilder.grants.repo;

import com.formbuilder.grants.entity.Field;
import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface FieldRepository extends JpaRepository<Field, UUID> {

    List<Field> findBySectionIdOrderBySortOrderAsc(UUID sectionId);

    void deleteBySectionId(UUID sectionId);
}
