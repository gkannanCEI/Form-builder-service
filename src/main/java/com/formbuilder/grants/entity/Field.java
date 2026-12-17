package com.formbuilder.grants.entity;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.OnDelete;
import org.hibernate.annotations.OnDeleteAction;
import org.hibernate.annotations.UpdateTimestamp;

/** Sequelize model <code>Field</code> (table "Fields"), FK sectionId -> Sections.id ON DELETE CASCADE. */
@Entity
@Table(name = "Fields")
public class Field {

    /** Assigned id: the structure sync reuses the ids that are referenced from the form structure JSON. */
    @Id
    @Column(name = "id")
    private UUID id;

    @PrePersist
    void assignId() {
        if (id == null) {
            id = UUID.randomUUID();
        }
    }

    @Column(name = "label", nullable = false)
    private String label;

    @Column(name = "type", nullable = false)
    private String type;

    @Column(name = "required")
    private Boolean required = Boolean.FALSE;

    /** JSONB, default {}. */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "options")
    private Map<String, Object> options = new HashMap<>();

    /** Column "order" (default 0). */
    @JsonProperty("order")
    @Column(name = "order")
    private Integer sortOrder = 0;

    /** JSONB, default {} — { regex, message, min, max }. */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "validation")
    private Map<String, Object> validation = new HashMap<>();

    @Column(name = "isSupplement")
    private Boolean isSupplement = Boolean.FALSE;

    @JsonIgnore
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "sectionId")
    @OnDelete(action = OnDeleteAction.CASCADE)
    private Section section;

    @CreationTimestamp
    @Column(name = "createdAt", nullable = false, updatable = false)
    private Instant createdAt;

    @UpdateTimestamp
    @Column(name = "updatedAt", nullable = false)
    private Instant updatedAt;

    public Field() {
    }

    public UUID getId() { return id; }
    public void setId(UUID id) { this.id = id; }
    public String getLabel() { return label; }
    public void setLabel(String label) { this.label = label; }
    public String getType() { return type; }
    public void setType(String type) { this.type = type; }
    public Boolean getRequired() { return required; }
    public void setRequired(Boolean required) { this.required = required; }
    public Map<String, Object> getOptions() { return options; }
    public void setOptions(Map<String, Object> options) { this.options = options; }
    public Integer getSortOrder() { return sortOrder; }
    public void setSortOrder(Integer sortOrder) { this.sortOrder = sortOrder; }
    public Map<String, Object> getValidation() { return validation; }
    public void setValidation(Map<String, Object> validation) { this.validation = validation; }
    public Boolean getIsSupplement() { return isSupplement; }
    public void setIsSupplement(Boolean isSupplement) { this.isSupplement = isSupplement; }
    public Section getSection() { return section; }
    public void setSection(Section section) { this.section = section; }
    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(Instant updatedAt) { this.updatedAt = updatedAt; }
}
