package com.formbuilder.service;

import com.formbuilder.grants.entity.Field;
import com.formbuilder.grants.entity.Section;
import com.formbuilder.grants.repo.FieldRepository;
import com.formbuilder.grants.repo.SectionRepository;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Rebuilds Sections and Fields from form structure transactionally on the grants-dpp database.
 */
@Service
public class FormStructureSyncService {

    private final SectionRepository sectionRepository;
    private final FieldRepository fieldRepository;

    public FormStructureSyncService(SectionRepository sectionRepository, FieldRepository fieldRepository) {
        this.sectionRepository = sectionRepository;
        this.fieldRepository = fieldRepository;
    }

    public record SyncedResult(Map<String, Object> structure, List<Object> validationRules) {}

    public static String generateSlug(String text) {
        if (text == null) return "";
        return text.toLowerCase()
                .replaceAll("[^a-z0-9]+", "_")
                .replaceAll("^_+|_+$", "");
    }

    @Transactional(transactionManager = "grantsTransactionManager", propagation = Propagation.REQUIRED)
    public SyncedResult syncFormStructure(UUID formId, Map<String, Object> structure, List<Object> validationRules, String formTitle) {
        if (structure == null || !structure.containsKey("sections")) {
            return new SyncedResult(structure, validationRules);
        }

        Object rawSections = structure.get("sections");
        if (!(rawSections instanceof List<?> sectionsList)) {
            return new SyncedResult(structure, validationRules);
        }

        Map<String, String> idMap = new HashMap<>();
        List<Map<String, Object>> updatedSections = new ArrayList<>();
        List<Object> updatedRules = deepCopyRules(validationRules);

        String formSlug = generateSlug(formTitle != null && !formTitle.isBlank() ? formTitle : "form");

        // Delete existing sections (and their fields) for this formId
        // In Section entity form is mapped, and cascade delete handles fields if loaded,
        // but to ensure clean deletion on DB level:
        List<Section> existingSections = sectionRepository.findByFormIdOrderBySortOrderAsc(formId);
        for (Section existingSec : existingSections) {
            fieldRepository.deleteBySectionId(existingSec.getId());
        }
        sectionRepository.deleteByFormId(formId);
        sectionRepository.flush();

        for (int sIndex = 0; sIndex < sectionsList.size(); sIndex++) {
            Object sObj = sectionsList.get(sIndex);
            if (!(sObj instanceof Map<?, ?> sRaw)) continue;
            @SuppressWarnings("unchecked")
            Map<String, Object> s = new HashMap<>((Map<String, Object>) sRaw);

            Object origId = s.get("id");
            String originalIdStr = origId != null ? origId.toString() : null;
            UUID sectionUuid;
            if (originalIdStr != null && originalIdStr.length() == 36) {
                try {
                    sectionUuid = UUID.fromString(originalIdStr);
                } catch (IllegalArgumentException e) {
                    sectionUuid = UUID.randomUUID();
                }
            } else {
                sectionUuid = UUID.randomUUID();
            }

            if (originalIdStr != null) {
                idMap.put(originalIdStr, sectionUuid.toString());
            }

            String title = s.get("title") != null ? s.get("title").toString() : null;
            String name = s.get("name") != null ? s.get("name").toString() : null;
            String sectionDisplayName = (title != null && !title.isBlank()) ? title
                    : ((name != null && !name.isBlank()) ? name : "Section " + (sIndex + 1));

            String sectionSlug = generateSlug(sectionDisplayName);
            Object rawPath = s.get("path");
            String pathStr = rawPath != null ? rawPath.toString().trim() : "";
            String sectionPath = !pathStr.isEmpty()
                    ? pathStr.replaceAll("^/+", "")
                    : formSlug + "/" + sectionSlug;

            Section section = new Section();
            section.setId(sectionUuid);
            section.setTitle(sectionDisplayName);
            section.setSortOrder(sIndex);
            if (s.get("logic") instanceof Map<?, ?> logicMap) {
                @SuppressWarnings("unchecked")
                Map<String, Object> lm = new HashMap<>((Map<String, Object>) logicMap);
                section.setLogic(lm);
            } else {
                section.setLogic(new HashMap<>());
            }

            // We must set the Form reference. Creating an unmanaged reference Form with just the id
            com.formbuilder.grants.entity.Form formRef = new com.formbuilder.grants.entity.Form();
            formRef.setId(formId);
            section.setForm(formRef);

            section = sectionRepository.save(section);
            if (section.getId() != null && !section.getId().equals(sectionUuid)) {
                sectionUuid = section.getId();
                if (originalIdStr != null) {
                    idMap.put(originalIdStr, sectionUuid.toString());
                }
            }

            List<Map<String, Object>> updatedFields = new ArrayList<>();
            Object rawFields = s.get("fields");
            if (rawFields instanceof List<?> fList) {
                for (int fIndex = 0; fIndex < fList.size(); fIndex++) {
                    Object fObj = fList.get(fIndex);
                    if (!(fObj instanceof Map<?, ?> fRaw)) continue;
                    @SuppressWarnings("unchecked")
                    Map<String, Object> f = new HashMap<>((Map<String, Object>) fRaw);

                    Object origFId = f.get("id");
                    String originalFieldId = origFId != null ? origFId.toString() : null;
                    UUID fieldUuid;
                    if (originalFieldId != null && originalFieldId.length() == 36) {
                        try {
                            fieldUuid = UUID.fromString(originalFieldId);
                        } catch (IllegalArgumentException e) {
                            fieldUuid = UUID.randomUUID();
                        }
                    } else {
                        fieldUuid = UUID.randomUUID();
                    }

                    if (originalFieldId != null) {
                        idMap.put(originalFieldId, fieldUuid.toString());
                    }

                    Field field = new Field();
                    field.setId(fieldUuid);
                    field.setLabel(f.get("label") != null ? f.get("label").toString() : "Untitled Field");
                    field.setType(f.get("type") != null ? f.get("type").toString() : "text");
                    field.setRequired(Boolean.TRUE.equals(f.get("required")));
                    if (f.get("options") instanceof Map<?, ?> opts) {
                        @SuppressWarnings("unchecked")
                        Map<String, Object> om = new HashMap<>((Map<String, Object>) opts);
                        field.setOptions(om);
                    } else {
                        field.setOptions(new HashMap<>());
                    }
                    if (f.get("validation") instanceof Map<?, ?> val) {
                        @SuppressWarnings("unchecked")
                        Map<String, Object> vm = new HashMap<>((Map<String, Object>) val);
                        field.setValidation(vm);
                    } else {
                        field.setValidation(new HashMap<>());
                    }
                    field.setSortOrder(fIndex);
                    field.setSection(section);
                    boolean isSupplement = Boolean.TRUE.equals(f.get("isSupplement"));
                    field.setIsSupplement(isSupplement);

                    Field savedField = fieldRepository.save(field);
                    // merge() may assign a different id than the pre-set one: keep the structure in sync with the DB row
                    if (savedField != null && savedField.getId() != null && !savedField.getId().equals(fieldUuid)) {
                        fieldUuid = savedField.getId();
                        if (originalFieldId != null) {
                            idMap.put(originalFieldId, fieldUuid.toString());
                        }
                    }

                    Map<String, Object> fUpdated = new HashMap<>(f);
                    fUpdated.put("id", fieldUuid.toString());
                    fUpdated.put("isSupplement", isSupplement);
                    updatedFields.add(fUpdated);
                }
            }

            Map<String, Object> sUpdated = new HashMap<>(s);
            sUpdated.put("id", sectionUuid.toString());
            sUpdated.put("title", sectionDisplayName);
            sUpdated.put("path", sectionPath);
            sUpdated.put("fields", updatedFields);
            updatedSections.add(sUpdated);
        }

        // Remap references
        for (Map<String, Object> s : updatedSections) {
            Object logicObj = s.get("logic");
            if (logicObj instanceof Map<?, ?> logicMap) {
                @SuppressWarnings("unchecked")
                Map<String, Object> lm = (Map<String, Object>) logicMap;
                Object dep = lm.get("dependsOnSection");
                if (dep != null && idMap.containsKey(dep.toString())) {
                    lm.put("dependsOnSection", idMap.get(dep.toString()));
                }
            }

            Object fieldsObj = s.get("fields");
            if (fieldsObj instanceof List<?> fList) {
                for (Object fObj : fList) {
                    if (fObj instanceof Map<?, ?> fMap) {
                        @SuppressWarnings("unchecked")
                        Map<String, Object> fm = (Map<String, Object>) fMap;
                        Object vis = fm.get("visibilityRules");
                        if (vis instanceof List<?> visList) {
                            for (Object ruleObj : visList) {
                                if (ruleObj instanceof Map<?, ?> ruleMap) {
                                    @SuppressWarnings("unchecked")
                                    Map<String, Object> rm = (Map<String, Object>) ruleMap;
                                    Object fieldRef = rm.get("field");
                                    if (fieldRef != null && idMap.containsKey(fieldRef.toString())) {
                                        rm.put("field", idMap.get(fieldRef.toString()));
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        for (Object ruleObj : updatedRules) {
            if (ruleObj instanceof Map<?, ?> ruleMap) {
                @SuppressWarnings("unchecked")
                Map<String, Object> rm = (Map<String, Object>) ruleMap;
                Object fieldRef = rm.get("field");
                if (fieldRef != null && idMap.containsKey(fieldRef.toString())) {
                    rm.put("field", idMap.get(fieldRef.toString()));
                }
            }
        }

        Map<String, Object> newStructure = new HashMap<>(structure);
        newStructure.put("sections", updatedSections);

        return new SyncedResult(newStructure, updatedRules);
    }

    @SuppressWarnings("unchecked")
    private List<Object> deepCopyRules(List<Object> rules) {
        if (rules == null) return new ArrayList<>();
        List<Object> copied = new ArrayList<>();
        for (Object r : rules) {
            if (r instanceof Map<?, ?> rm) {
                copied.add(new HashMap<>((Map<String, Object>) rm));
            } else {
                copied.add(r);
            }
        }
        return copied;
    }
}
