package com.formbuilder.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.formbuilder.forms.entity.Submission;
import com.formbuilder.forms.repo.SubmissionRepository;
import com.formbuilder.grants.entity.Field;
import com.formbuilder.grants.entity.Form;
import com.formbuilder.grants.entity.Section;
import com.formbuilder.grants.repo.FormRepository;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Submission handling: validated submit, owner-only listing and export. */
@Service
public class SubmissionService {

    /** Rejected submission: carries the JSON body returned with HTTP 400. */
    public static class ValidationFailedException extends RuntimeException {
        private static final long serialVersionUID = 1L;
        private final transient Map<String, Object> body;

        public ValidationFailedException(Map<String, Object> body) {
            super(String.valueOf(body.get("message")));
            this.body = body;
        }

        public Map<String, Object> getBody() {
            return body;
        }
    }

    private final SubmissionRepository submissionRepository;
    private final FormRepository formRepository;
    private final RuleEngine ruleEngine;
    private final SubmissionExportService exportService;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate grantsTx;

    public SubmissionService(SubmissionRepository submissionRepository,
                             FormRepository formRepository,
                             RuleEngine ruleEngine,
                             SubmissionExportService exportService,
                             ObjectMapper objectMapper,
                             @Qualifier("grantsTransactionManager") PlatformTransactionManager grantsTm) {
        this.submissionRepository = submissionRepository;
        this.formRepository = formRepository;
        this.ruleEngine = ruleEngine;
        this.exportService = exportService;
        this.objectMapper = objectMapper;
        this.grantsTx = new TransactionTemplate(grantsTm);
    }

    // ------------------------------------------------------------------ submit

    public Submission submit(JsonNode body, Long userId) {
        JsonNode formIdNode = body == null ? null : body.get("formId");
        if (formIdNode == null || formIdNode.isNull() || formIdNode.asText().isEmpty()) {
            throw new FormService.NotFoundException("Form not found");
        }
        UUID formId = parseFormId(formIdNode.asText());
        JsonNode data = body.get("data");
        JsonNode overrides = body.get("overrides");

        Form form = loadFormWithStructure(formId);
        if (form == null) throw new FormService.NotFoundException("Form not found");

        if (!"published".equals(form.getStatus())) {
            throw new FormService.BadRequestException(
                    "This form is not yet published and cannot accept submissions");
        }

        JsonNode ruleForm = toRuleForm(form);

        // 1. Field-level validation (structure.sections is the source of truth)
        Map<String, String> fieldErrors = ruleEngine.validateAllFields(ruleForm, data);
        if (!fieldErrors.isEmpty()) {
            Map<String, Object> res = new LinkedHashMap<>();
            res.put("message", "Validation failed");
            res.put("fieldErrors", fieldErrors);
            throw new ValidationFailedException(res);
        }

        // 2. Process-level validation (gatekeeper)
        JsonNode effectiveOverrides = overrides != null && overrides.isArray() ? overrides : objectMapper.createArrayNode();
        List<ObjectNode> processErrors = ruleEngine.evaluateProcessRules(ruleForm, data, effectiveOverrides);
        if (!processErrors.isEmpty()) {
            Map<String, Object> res = new LinkedHashMap<>();
            res.put("message", "Process validation failed");
            res.put("processErrors", processErrors);
            throw new ValidationFailedException(res);
        }

        if (data == null || data.isNull() || !data.isObject()) {
            throw new IllegalStateException("notNull Violation: Submission.data must be a JSON object");
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> dataMap = objectMapper.convertValue(data, LinkedHashMap.class);

        Submission submission = new Submission();
        submission.setFormId(formId);
        submission.setData(dataMap);
        submission.setUserId(userId);
        return submissionRepository.save(submission);
    }

    // -------------------------------------------------------------------- list

    public List<Submission> getSubmissions(UUID formId, Long userId) {
        Form form = formRepository.findById(formId)
                .orElseThrow(() -> new FormService.NotFoundException("Form not found"));
        if (!FormService.isOwner(form.getCreatorId(), userId)) {
            throw new FormService.ForbiddenException("Unauthorized");
        }
        return submissionRepository.findByFormIdOrderByCreatedAtDesc(formId);
    }

    // ------------------------------------------------------------------ export

    public SubmissionExportService.ExportResult exportSubmissions(UUID formId, Long userId) throws IOException {
        Form form = loadFormWithStructure(formId);
        if (form == null) throw new FormService.NotFoundException("Form not found");
        if (!FormService.isOwner(form.getCreatorId(), userId)) {
            throw new FormService.ForbiddenException("Unauthorized");
        }
        List<Submission> submissions = submissionRepository.findByFormIdOrderByCreatedAtDesc(formId);
        return exportService.export(form, submissions);
    }

    // ----------------------------------------------------------------- helpers

    private static UUID parseFormId(String raw) {
        try {
            return UUID.fromString(raw);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("invalid input syntax for type uuid: \"" + raw + "\"");
        }
    }

    private Form loadFormWithStructure(UUID formId) {
        return grantsTx.execute(status -> formRepository.findById(formId).map(f -> {
            for (Section s : f.getSections()) {
                s.getFields().size();
            }
            return f;
        }).orElse(null));
    }

    /** JSON view of the form as the rule engine expects it (structure, rules, Sections[].Fields[]). */
    private JsonNode toRuleForm(Form form) {
        ObjectNode root = objectMapper.createObjectNode();
        root.set("structure", objectMapper.valueToTree(form.getStructure()));
        root.set("validationRules", objectMapper.valueToTree(form.getValidationRules()));
        root.set("overrideCodes", objectMapper.valueToTree(form.getOverrideCodes()));
        ArrayNode sections = root.putArray("Sections");
        for (Section section : form.getSections()) {
            ObjectNode s = sections.addObject();
            s.put("id", String.valueOf(section.getId()));
            s.put("title", section.getTitle());
            ArrayNode fields = s.putArray("Fields");
            for (Field field : section.getFields()) {
                ObjectNode f = fields.addObject();
                f.put("id", String.valueOf(field.getId()));
                f.put("label", field.getLabel());
                f.put("type", field.getType());
                f.put("required", Boolean.TRUE.equals(field.getRequired()));
                f.set("options", objectMapper.valueToTree(field.getOptions()));
                f.set("validation", objectMapper.valueToTree(field.getValidation()));
            }
        }
        return root;
    }
}
