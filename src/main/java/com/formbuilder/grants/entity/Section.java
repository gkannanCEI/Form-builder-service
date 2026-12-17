package com.formbuilder.grants.entity;

import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.persistence.CascadeType;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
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
import org.hibernate.annotations.OnDelete;
import org.hibernate.annotations.OnDeleteAction;
import org.hibernate.annotations.UpdateTimestamp;

/** Sequelize model <code>Section</code> (table "Sections"), FK formId -> Forms.id ON DELETE CASCADE. */
@Entity
@Table(name = "Sections")
@Getter
@Setter
@NoArgsConstructor
public class Section {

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

    @Column(name = "title", nullable = false)
    private String title;

    /** Column "order" (default 0). */
    @JsonProperty("order")
    @Column(name = "order")
    private Integer sortOrder = 0;

    /** JSONB, default {} — e.g. { dependsOnSection: 'section_id', condition: 'all_valid' }. */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "logic")
    private Map<String, Object> logic = new HashMap<>();

    @JsonIgnore
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "formId")
    @OnDelete(action = OnDeleteAction.CASCADE)
    private Form form;

    @CreationTimestamp
    @Column(name = "createdAt", nullable = false, updatable = false)
    private Instant createdAt;

    @UpdateTimestamp
    @Column(name = "updatedAt", nullable = false)
    private Instant updatedAt;

    @JsonIgnore
    @OneToMany(mappedBy = "section", cascade = CascadeType.ALL)
    @OrderBy("sortOrder ASC")
    private List<Field> fields = new ArrayList<>();

    public void addField(Field field) {
        field.setSection(this);
        fields.add(field);
    }

}
