package com.formbuilder.service;

import com.formbuilder.forms.entity.AccessCode;
import com.formbuilder.forms.entity.Submission;
import com.formbuilder.forms.repo.AccessCodeRepository;
import com.formbuilder.forms.repo.SubmissionRepository;
import com.formbuilder.grants.entity.Field;
import com.formbuilder.grants.entity.Form;
import com.formbuilder.grants.entity.Section;
import com.formbuilder.grants.repo.FieldRepository;
import com.formbuilder.grants.repo.FormRepository;
import com.formbuilder.grants.repo.SectionRepository;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class FormService {

    private static final Logger log = LoggerFactory.getLogger(FormService.class);
    private static final SecureRandom RANDOM = new SecureRandom();

    private final FormRepository formRepository;
    private final SectionRepository sectionRepository;
    private final FieldRepository fieldRepository;
    private final AccessCodeRepository accessCodeRepository;
    private final SubmissionRepository submissionRepository;
    private final FormStructureSyncService structureSyncService;
    private final GmsSyncService gmsSyncService;
    private final TransactionTemplate grantsTx;

    public FormService(FormRepository formRepository,
                       SectionRepository sectionRepository,
                       FieldRepository fieldRepository,
                       AccessCodeRepository accessCodeRepository,
                       SubmissionRepository submissionRepository,
                       FormStructureSyncService structureSyncService,
                       GmsSyncService gmsSyncService,
                       @Qualifier("grantsTransactionManager") PlatformTransactionManager grantsTm) {
        this.formRepository = formRepository;
        this.sectionRepository = sectionRepository;
        this.fieldRepository = fieldRepository;
        this.accessCodeRepository = accessCodeRepository;
        this.submissionRepository = submissionRepository;
        this.structureSyncService = structureSyncService;
        this.gmsSyncService = gmsSyncService;
        this.grantsTx = new TransactionTemplate(grantsTm);
    }

    public static boolean isOwner(Object ownerId, Object userId) {
        return String.valueOf(ownerId).equals(String.valueOf(userId));
    }

    public static class ConflictException extends RuntimeException {
        public ConflictException(String message) { super(message); }
    }

    public static class NotFoundException extends RuntimeException {
        public NotFoundException(String message) { super(message); }
    }

    public static class ForbiddenException extends RuntimeException {
        public ForbiddenException(String message) { super(message); }
    }

    public static class BadRequestException extends RuntimeException {
        public BadRequestException(String message) { super(message); }
    }

    public Form createForm(Long userId, Map<String, Object> body) {
        String title = (String) body.get("title");
        String description = (String) body.get("description");
        @SuppressWarnings("unchecked")
        Map<String, Object> structure = (Map<String, Object>) body.get("structure");
        @SuppressWarnings("unchecked")
        List<Object> validationRules = (List<Object>) body.get("validationRules");
        @SuppressWarnings("unchecked")
        List<Object> overrideCodes = (List<Object>) body.get("overrideCodes");

        // Duplicate title check for creator
        Optional<Form> existing = formRepository.findByTitleAndCreatorId(title, userId);
        if (existing.isPresent()) {
            throw new ConflictException("A form with the name \"" + title + "\" already exists.");
        }

        Form form = new Form();
        form.setTitle(title);
        form.setDescription(description);
        form.setStructure(structure != null ? structure : Map.of("sections", List.of()));
        form.setValidationRules(validationRules != null ? validationRules : List.of());
        form.setOverrideCodes(overrideCodes != null ? overrideCodes : List.of());
        form.setCreatorId(userId);

        Form saved = formRepository.save(form);

        if (structure != null) {
            FormStructureSyncService.SyncedResult synced = structureSyncService.syncFormStructure(
                    saved.getId(), structure, validationRules != null ? validationRules : List.of(), title);
            saved.setStructure(synced.structure());
            saved.setValidationRules(synced.validationRules());
            saved = formRepository.save(saved);
        }

        return saved;
    }

    public List<Map<String, Object>> getForms(Long userId) {
        // Return ALL forms regardless of creator so the Program Admin dashboard and
        // Copy Round Data template picker show every form in the system.
        List<Form> forms = formRepository.findAllByOrderByCreatedAtDesc();
        if (forms.isEmpty()) return List.of();

        List<Long> formIds = forms.stream().map(Form::getId).toList();

        // Cross-DB manual queries for AccessCodes and Submissions (forms_db)
        List<AccessCode> codes = accessCodeRepository.findAll();
        Map<Long, List<Map<String, Object>>> codesByForm = new LinkedHashMap<>();
        for (AccessCode ac : codes) {
            if (formIds.contains(ac.getFormId())) {
                codesByForm.computeIfAbsent(ac.getFormId(), k -> new ArrayList<>())
                        .add(Map.of("code", ac.getCode(), "expiresAt", ac.getExpiresAt() != null ? ac.getExpiresAt() : ""));
            }
        }

        List<Submission> subs = submissionRepository.findByFormIdIn(formIds);
        Map<Long, Long> countByForm = new LinkedHashMap<>();
        for (Submission sub : subs) {
            countByForm.merge(sub.getFormId(), 1L, Long::sum);
        }

        List<Map<String, Object>> result = new ArrayList<>();
        for (Form f : forms) {
            Map<String, Object> formMap = formToMap(f);
            formMap.put("AccessCodes", codesByForm.getOrDefault(f.getId(), List.of()));
            formMap.put("submissionCount", countByForm.getOrDefault(f.getId(), 0L));
            result.add(formMap);
        }
        return result;
    }

    public Map<String, Object> getFormById(Long formId, Long userId) {
        Form form = grantsTx.execute(status -> {
            Optional<Form> fOpt = formRepository.findById(formId);
            if (fOpt.isEmpty()) return null;
            Form f = fOpt.get();
            // initialize sections and fields
            for (Section s : f.getSections()) {
                s.getFields().size();
            }
            return f;
        });

        if (form == null) {
            throw new NotFoundException("Form not found");
        }

        // Allow any authenticated bridge user to read any form (creator-only restriction
        // is preserved for write operations; reads are intentionally open here so the
        // Form Builder can reload a form created by another bridge account).
        boolean isAuthenticated = userId != null;

        List<AccessCode> codes = accessCodeRepository.findByFormId(formId);
        List<Map<String, Object>> accessCodesList = new ArrayList<>();
        for (AccessCode ac : codes) {
            Map<String, Object> acMap = new LinkedHashMap<>();
            acMap.put("code", ac.getCode());
            acMap.put("expiresAt", ac.getExpiresAt());
            accessCodesList.add(acMap);
        }

        Map<String, Object> result = formWithSectionsToMap(form);
        result.put("AccessCodes", accessCodesList);
        return result;
    }

    public Form updateForm(Long formId, Long userId, Map<String, Object> body) {
        Form form = formRepository.findById(formId)
                .orElseThrow(() -> new NotFoundException("Form not found"));

        if (!isOwner(form.getCreatorId(), userId)) {
            throw new ForbiddenException("Unauthorized");
        }

        String title = (String) body.get("title");
        String description = (String) body.get("description");
        @SuppressWarnings("unchecked")
        Map<String, Object> structure = (Map<String, Object>) body.get("structure");
        @SuppressWarnings("unchecked")
        List<Object> validationRules = (List<Object>) body.get("validationRules");
        @SuppressWarnings("unchecked")
        List<Object> overrideCodes = (List<Object>) body.get("overrideCodes");

        if (title != null && !title.equals(form.getTitle())) {
            Optional<Form> existing = formRepository.findByTitleAndCreatorId(title, userId);
            if (existing.isPresent() && !existing.get().getId().equals(form.getId())) {
                throw new ConflictException("A form with the name \"" + title + "\" already exists.");
            }
        }

        if (title != null) form.setTitle(title);
        if (body.containsKey("description")) form.setDescription(description);
        if (overrideCodes != null) form.setOverrideCodes(overrideCodes);

        if (structure != null) {
            // Rebuilding Sections/Fields deletes and re-inserts every row for the form. When the
            // incoming questionnaire is identical to what is already persisted (the "Save &
            // Publish with no changes" case) skip the rebuild entirely so no rows are touched.
            String incomingFingerprint = FormStructureSyncService.structureFingerprint(structure);
            String storedFingerprint = FormStructureSyncService.structureFingerprint(form.getStructure());
            if (!incomingFingerprint.equals(storedFingerprint)) {
                List<Object> rulesToSync = validationRules != null ? validationRules : form.getValidationRules();
                FormStructureSyncService.SyncedResult synced = structureSyncService.syncFormStructure(
                        form.getId(), structure, rulesToSync, form.getTitle());
                form.setStructure(synced.structure());
                form.setValidationRules(synced.validationRules());
            } else if (validationRules != null) {
                // Structure unchanged, but rule payloads may still differ — persist them as-is.
                form.setValidationRules(validationRules);
            }
        } else if (validationRules != null) {

            form.setValidationRules(validationRules);
        }

        return formRepository.save(form);
    }

    @Transactional(transactionManager = "grantsTransactionManager")
    public void deleteForm(Long formId, Long userId) {
        Form form = formRepository.findById(formId)
                .orElseThrow(() -> new NotFoundException("Form not found"));

        if (!isOwner(form.getCreatorId(), userId)) {
            throw new ForbiddenException("Unauthorized");
        }

        // Section & field cascade
        List<Section> sections = sectionRepository.findByFormIdOrderBySortOrderAsc(formId);
        for (Section s : sections) {
            fieldRepository.deleteBySectionId(s.getId());
        }
        sectionRepository.deleteByFormId(formId);
        formRepository.delete(form);
    }

    public Map<String, Object> publishForm(Long formId, Long userId) {
        Form form = formRepository.findById(formId)
                .orElseThrow(() -> new NotFoundException("Form not found"));

        if (!isOwner(form.getCreatorId(), userId)) {
            throw new ForbiddenException("Unauthorized");
        }

        form.setStatus("published");
        form.setScreenBuilderStatus("ACTIVE");
        form = formRepository.save(form);

        List<AccessCode> codes = accessCodeRepository.findByFormId(formId);
        AccessCode accessCode;
        if (codes.isEmpty()) {
            byte[] bytes = new byte[4];
            RANDOM.nextBytes(bytes);
            String code = HexFormat.of().withUpperCase().formatHex(bytes);
            accessCode = new AccessCode();
            accessCode.setCode(code);
            accessCode.setFormId(form.getId());
            accessCode = accessCodeRepository.save(accessCode);
        } else {
            accessCode = codes.get(0);
        }

        Object gmsSyncResult;
        Map<String, Object> structure = form.getStructure() != null
                ? new LinkedHashMap<>(form.getStructure())
                : new LinkedHashMap<>();
        String currentFingerprint = FormStructureSyncService.structureFingerprint(structure);
        String lastSyncedFingerprint = readGmsSyncFingerprint(structure);

        if (currentFingerprint != null && currentFingerprint.equals(lastSyncedFingerprint)) {
            // Nothing changed since the last publish propagated this form to GMS. Re-running the
            // sync here used to append a fresh gms_round_page_question placement (and sometimes a
            // duplicate gms_question) on every publish, so an unchanged re-publish is now a no-op.
            gmsSyncResult = Map.of(
                    "skipped", true,
                    "reason", "Form structure is unchanged since the last publish; GMS configuration was left untouched.",
                    "pagesCreated", 0, "pagesReused", 0,
                    "questionsCreated", 0, "questionsReused", 0,
                    "placementsCreated", 0);
        } else {
            try {
                GmsSyncService.GmsSyncSummary summary = gmsSyncService.syncPublishedFormToGms(form);
                if (!summary.warnings().isEmpty()) {
                    log.warn("GMS sync warnings for form {}: {}", form.getId(), summary.warnings());
                }
                gmsSyncResult = summary.toMap();
            } catch (Exception syncError) {
                log.error("Failed to sync form {} to GMS", form.getId(), syncError);
                gmsSyncResult = Map.of("error", "GMS sync failed; form was published but questions were not propagated to GMS.");
            }

            // Record what was propagated so the next publish can tell "no change" from "changed".
            Map<String, Object> marker = new LinkedHashMap<>();
            marker.put("fingerprint", currentFingerprint);
            marker.put("syncedAt", Instant.now().toString());
            structure.put(FormStructureSyncService.GMS_SYNC_MARKER, marker);
            form.setStructure(structure);
            form = formRepository.save(form);
        }

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("form", form);
        response.put("accessCode", accessCode);
        response.put("gmsSync", gmsSyncResult);
        return response;
    }

    public Map<String, Object> assignFormToRound(Long formId, Long userId, Object rawProgramRoundId) {
        if (rawProgramRoundId == null || "".equals(rawProgramRoundId)) {
            throw new BadRequestException("programRoundId is required.");
        }
        long programRoundId;
        try {
            programRoundId = Long.parseLong(rawProgramRoundId.toString());
            if (programRoundId <= 0) {
                throw new BadRequestException("programRoundId must be a positive number.");
            }
        } catch (NumberFormatException e) {
            throw new BadRequestException("programRoundId must be a positive number.");
        }

        Form form = formRepository.findById(formId)
                .orElseThrow(() -> new NotFoundException("Form not found"));

        if (!isOwner(form.getCreatorId(), userId)) {
            throw new ForbiddenException("Unauthorized");
        }

        if (!"published".equals(form.getStatus())) {
            throw new ConflictException("Only published forms can be assigned to a funding round. Publish the form first.");
        }

        List<Form> existingWithRound = formRepository.findByFundingRoundId(String.valueOf(programRoundId));
        if (!existingWithRound.isEmpty() && !existingWithRound.get(0).getId().equals(form.getId())) {
            throw new ConflictException("This round is already assigned to \"" + existingWithRound.get(0).getTitle() + "\".");
        }

        GmsSyncService.GmsSyncSummary gmsSync = gmsSyncService.assignFormToFundingRound(form, programRoundId);
        if (!gmsSync.warnings().isEmpty()) {
            log.warn("GMS round-assignment warnings for form {} -> round {}: {}", form.getId(), programRoundId, gmsSync.warnings());
        }

        form.setFundingRoundId(String.valueOf(programRoundId));
        form = formRepository.save(form);

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("formId", form.getId());
        res.put("programRoundId", programRoundId);
        res.put("gmsSync", gmsSync.toMap());
        return res;
    }

    public Section addSection(Long formId, Long userId, Map<String, Object> body) {
        Form form = formRepository.findById(formId)
                .orElseThrow(() -> new NotFoundException("Form not found"));

        if (!isOwner(form.getCreatorId(), userId)) {
            throw new ForbiddenException("Unauthorized");
        }

        String title = (String) body.get("title");
        Number order = (Number) body.get("order");
        @SuppressWarnings("unchecked")
        Map<String, Object> logic = (Map<String, Object>) body.get("logic");

        Section section = new Section();
        section.setTitle(title != null ? title : "");
        section.setSortOrder(order != null ? order.intValue() : 0);
        section.setLogic(logic != null ? logic : new LinkedHashMap<>());
        section.setForm(form);

        return sectionRepository.save(section);
    }

    @Transactional(transactionManager = "grantsTransactionManager")
    public Field addField(UUID sectionId, Long userId, Map<String, Object> body) {
        Section section = sectionRepository.findById(sectionId)
                .orElseThrow(() -> new NotFoundException("Section not found"));

        if (section.getForm() == null || !isOwner(section.getForm().getCreatorId(), userId)) {
            throw new ForbiddenException("Unauthorized");
        }

        String label = (String) body.get("label");
        String type = (String) body.get("type");
        Boolean required = (Boolean) body.get("required");
        @SuppressWarnings("unchecked")
        Map<String, Object> options = (Map<String, Object>) body.get("options");
        @SuppressWarnings("unchecked")
        Map<String, Object> validation = (Map<String, Object>) body.get("validation");
        Number order = (Number) body.get("order");

        Field field = new Field();
        field.setLabel(label != null ? label : "Untitled Field");
        field.setType(type != null ? type : "text");
        field.setRequired(Boolean.TRUE.equals(required));
        field.setOptions(options != null ? options : new LinkedHashMap<>());
        field.setValidation(validation != null ? validation : new LinkedHashMap<>());
        field.setSortOrder(order != null ? order.intValue() : 0);
        field.setSection(section);

        return fieldRepository.save(field);
    }

    public boolean verifyAccess(Long formId, String code) {
        Optional<AccessCode> acOpt = accessCodeRepository.findByCode(code);
        if (acOpt.isEmpty() || !acOpt.get().getFormId().equals(formId)) {
            return false;
        }
        AccessCode accessCode = acOpt.get();
        if (accessCode.getExpiresAt() != null && accessCode.getExpiresAt().isBefore(Instant.now())) {
            return false;
        }
        return true;
    }

    public Form assignRound(Long formId, Object fundingRoundId) {
        Form form = formRepository.findById(formId)
                .orElseThrow(() -> new NotFoundException("Form not found"));

        form.setFundingRoundId(fundingRoundId != null ? fundingRoundId.toString() : null);
        return formRepository.save(form);
    }

    private static String readGmsSyncFingerprint(Map<String, Object> structure) {
        Object marker = structure.get(FormStructureSyncService.GMS_SYNC_MARKER);
        if (marker instanceof Map<?, ?> m && m.get("fingerprint") != null) {
            return m.get("fingerprint").toString();
        }
        return null;
    }

    private static Map<String, Object> formToMap(Form f) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", f.getId());
        map.put("title", f.getTitle());
        map.put("description", f.getDescription());
        map.put("structure", f.getStructure());
        map.put("status", f.getStatus());
        map.put("validationRules", f.getValidationRules());
        map.put("overrideCodes", f.getOverrideCodes());
        map.put("fundingRoundId", f.getFundingRoundId());
        map.put("screenBuilderStatus", f.getScreenBuilderStatus());
        map.put("creatorId", f.getCreatorId());
        map.put("createdAt", f.getCreatedAt());
        map.put("updatedAt", f.getUpdatedAt());
        return map;
    }

    private static Map<String, Object> formWithSectionsToMap(Form form) {
        Map<String, Object> f = formToMap(form);

        // Also expose the structure's sections directly on the top-level response so
        // the Form Builder can read section.name / section.path / section.clientKey
        // (stored in structure JSONB) alongside the relational Sections rows.
        Object structureSections = null;
        if (form.getStructure() != null && form.getStructure().containsKey("sections")) {
            structureSections = form.getStructure().get("sections");
        }

        List<Map<String, Object>> sections = new ArrayList<>();
        for (Section section : form.getSections()) {
            Map<String, Object> s = new LinkedHashMap<>();
            String sectionIdStr = section.getId() != null ? section.getId().toString() : null;
            s.put("id", section.getId());
            s.put("title", section.getTitle());
            // Mirror Node response: also expose as 'name' so the Form Builder's
            // applyFormPayload() finds either key when rebuilding the section tabs.
            s.put("name", section.getTitle());
            s.put("order", section.getSortOrder());
            s.put("logic", section.getLogic());
            s.put("formId", form.getId());
            s.put("createdAt", section.getCreatedAt());
            s.put("updatedAt", section.getUpdatedAt());

            // Restore path / clientKey from the structure JSONB if present
            if (structureSections instanceof List<?> ssList) {
                for (Object ssObj : ssList) {
                    if (ssObj instanceof Map<?, ?> ssMap) {
                        @SuppressWarnings("unchecked")
                        Map<String, Object> ss = (Map<String, Object>) ssMap;
                        Object ssId = ss.get("id");
                        if (ssId != null && ssId.toString().equals(sectionIdStr)) {
                            if (ss.containsKey("path"))  s.put("path",      ss.get("path"));
                            if (ss.containsKey("clientKey")) s.put("clientKey", ss.get("clientKey"));
                            break;
                        }
                    }
                }
            }

            List<Map<String, Object>> fields = new ArrayList<>();
            for (Field field : section.getFields()) {
                Map<String, Object> fj = new LinkedHashMap<>();
                fj.put("id", field.getId());
                // Also expose as 'questionId' for Form Builder compatibility
                fj.put("questionId", field.getId());
                fj.put("label", field.getLabel());
                fj.put("type", field.getType());
                fj.put("required", field.getRequired());
                fj.put("options", field.getOptions());
                fj.put("order", field.getSortOrder());
                fj.put("validation", field.getValidation());
                fj.put("isSupplement", field.getIsSupplement());
                fj.put("sectionId", section.getId());
                fj.put("createdAt", field.getCreatedAt());
                fj.put("updatedAt", field.getUpdatedAt());
                fields.add(fj);
            }
            s.put("Fields", fields);
            // Also expose as 'fields' (lowercase) so applyFormPayload finds both
            s.put("fields", fields);
            sections.add(s);
        }
        f.put("Sections", sections);
        // Also expose as lowercase 'sections' for the Form Builder
        f.put("sections", sections);
        return f;
    }
}
