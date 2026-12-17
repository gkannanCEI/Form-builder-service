package com.formbuilder.grants.entity;

import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.persistence.CascadeType;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.OneToMany;
import jakarta.persistence.OrderBy;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;

/**
 * Sequelize model <code>Form</code> (table "Forms") living in the <code>grants-dpp</code> database.
 * <code>creatorId</code> is an application-level reference to users.id (no foreign key).
 */
@Entity
@Table(name = "Forms")
@Getter
@Setter
@NoArgsConstructor
public class Form {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "id")
    private Long id;

    @Column(name = "title", nullable = false)
    private String title;

    @Column(name = "description", length = org.hibernate.Length.LONG32)
    private String description;

    /** JSONB, default <code>{ sections: [] }</code>. */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "structure")
    private Map<String, Object> structure = defaultStructure();

    /** ENUM('draft','published'), default 'draft'. */
    @Column(name = "status")
    private String status = "draft";

    /** JSONB array, default []. */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "validationRules")
    private List<Object> validationRules = new ArrayList<>();

    /** JSONB array, default [] — e.g. [{ code: 'MANAGER123', ruleId: 'rule1' }]. */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "overrideCodes")
    private List<Object> overrideCodes = new ArrayList<>();

    @Column(name = "fundingRoundId")
    private String fundingRoundId;

    @Column(name = "screenBuilderStatus", nullable = false, length = 30)
    private String screenBuilderStatus = "DISABLED";

    /** References users.id (BIGINT); application-level reference only. */
    @Column(name = "creatorId")
    private Long creatorId;

    @CreationTimestamp
    @Column(name = "createdAt", nullable = false, updatable = false)
    private Instant createdAt;

    @UpdateTimestamp
    @Column(name = "updatedAt", nullable = false)
    private Instant updatedAt;

    @JsonIgnore
    @OneToMany(mappedBy = "form", cascade = CascadeType.ALL)
    @OrderBy("sortOrder ASC")
    private List<Section> sections = new ArrayList<>();

    private static Map<String, Object> defaultStructure() {
        Map<String, Object> m = new HashMap<>();
        m.put("sections", new ArrayList<>());
        return m;
    }

    public void addSection(Section section) {
        section.setForm(this);
        sections.add(section);
    }

}
