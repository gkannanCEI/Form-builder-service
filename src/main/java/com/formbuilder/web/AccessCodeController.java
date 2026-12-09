package com.formbuilder.web;

import com.formbuilder.forms.entity.AccessCode;
import com.formbuilder.forms.repo.AccessCodeRepository;
import com.formbuilder.grants.entity.Field;
import com.formbuilder.grants.entity.Form;
import com.formbuilder.grants.entity.Section;
import com.formbuilder.grants.repo.FormRepository;
import com.formbuilder.security.CurrentUser;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** Access codes: generation (form owner only) and public validation. */
@RestController
public class AccessCodeController {

    private static final SecureRandom RANDOM = new SecureRandom();

    private final AccessCodeRepository accessCodes;
    private final FormRepository forms;
    private final TransactionTemplate grantsTx;

    public AccessCodeController(AccessCodeRepository accessCodes, FormRepository forms,
                                @Qualifier("grantsTransactionManager") PlatformTransactionManager grantsTm) {
        this.accessCodes = accessCodes;
        this.forms = forms;
        TransactionTemplate tx = new TransactionTemplate(grantsTm);
        tx.setReadOnly(true);
        this.grantsTx = tx;
    }

    /** POST /api/access-codes (authenticated). */
    @PostMapping("/api/access-codes")
    public ResponseEntity<?> generate(CurrentUser user, @RequestBody(required = false) Map<String, Object> body) {
        return doGenerate(user, body);
    }

    /** POST /api/access-codes/ (trailing-slash form, as Express router.post('/') accepts both). */
    @PostMapping("/api/access-codes/")
    public ResponseEntity<?> generateTrailingSlash(CurrentUser user,
                                                   @RequestBody(required = false) Map<String, Object> body) {
        return doGenerate(user, body);
    }

    private ResponseEntity<?> doGenerate(CurrentUser user, Map<String, Object> body) {
        try {
            Object rawFormId = body == null ? null : body.get("formId");
            Object rawExpiresAt = body == null ? null : body.get("expiresAt");

            Optional<Form> form = rawFormId == null
                    ? Optional.empty()
                    : forms.findById(parseUuid(rawFormId.toString()));
            if (form.isEmpty()) {
                return message(HttpStatus.NOT_FOUND, "Form not found");
            }
            if (!user.owns(form.get().getCreatorId())) {
                return message(HttpStatus.FORBIDDEN, "Unauthorized");
            }

            byte[] bytes = new byte[4];
            RANDOM.nextBytes(bytes);
            String code = HexFormat.of().withUpperCase().formatHex(bytes);

            AccessCode accessCode = new AccessCode();
            accessCode.setCode(code);
            accessCode.setExpiresAt(parseInstant(rawExpiresAt));
            accessCode.setFormId(form.get().getId());
            return ResponseEntity.status(HttpStatus.CREATED).body(accessCodes.save(accessCode));
        } catch (Exception e) {
            return error(e);
        }
    }

    /** GET /api/access-codes/{code} (public). */
    @GetMapping("/api/access-codes/{code}")
    public ResponseEntity<?> validate(@PathVariable("code") String code) {
        try {
            Optional<AccessCode> found = accessCodes.findByCode(code);
            if (found.isEmpty()) {
                return message(HttpStatus.NOT_FOUND, "Invalid access code");
            }
            AccessCode accessCode = found.get();
            if (accessCode.getExpiresAt() != null && accessCode.getExpiresAt().isBefore(Instant.now())) {
                return message(HttpStatus.BAD_REQUEST, "Access code expired");
            }

            // AccessCode (forms_db) and Form/Section/Field (grants-dpp) live in different databases,
            // so the form is loaded with a separate lookup rather than a join.
            Map<String, Object> formJson = grantsTx.execute(status ->
                    forms.findById(accessCode.getFormId()).map(AccessCodeController::formWithSections).orElse(null));
            if (formJson == null) {
                return message(HttpStatus.NOT_FOUND, "Form associated with this access code no longer exists");
            }

            Map<String, Object> res = new LinkedHashMap<>();
            res.put("valid", true);
            res.put("form", formJson);
            return ResponseEntity.ok(res);
        } catch (Exception e) {
            return error(e);
        }
    }

    /** Form with nested "Sections" (ordered) each with nested "Fields" (ordered), as Sequelize serialises it. */
    private static Map<String, Object> formWithSections(Form form) {
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("id", form.getId());
        f.put("title", form.getTitle());
        f.put("description", form.getDescription());
        f.put("structure", form.getStructure());
        f.put("status", form.getStatus());
        f.put("validationRules", form.getValidationRules());
        f.put("overrideCodes", form.getOverrideCodes());
        f.put("fundingRoundId", form.getFundingRoundId());
        f.put("screenBuilderStatus", form.getScreenBuilderStatus());
        f.put("creatorId", form.getCreatorId());
        f.put("createdAt", form.getCreatedAt());
        f.put("updatedAt", form.getUpdatedAt());

        List<Map<String, Object>> sections = new ArrayList<>();
        for (Section section : form.getSections()) {
            Map<String, Object> s = new LinkedHashMap<>();
            s.put("id", section.getId());
            s.put("title", section.getTitle());
            s.put("order", section.getSortOrder());
            s.put("logic", section.getLogic());
            s.put("formId", form.getId());
            s.put("createdAt", section.getCreatedAt());
            s.put("updatedAt", section.getUpdatedAt());

            List<Map<String, Object>> fields = new ArrayList<>();
            for (Field field : section.getFields()) {
                Map<String, Object> fj = new LinkedHashMap<>();
                fj.put("id", field.getId());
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
            sections.add(s);
        }
        f.put("Sections", sections);
        return f;
    }

    private static UUID parseUuid(String value) {
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("invalid input syntax for type uuid: \"" + value + "\"");
        }
    }

    private static Instant parseInstant(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Number n) {
            return Instant.ofEpochMilli(n.longValue());
        }
        String s = value.toString().trim();
        if (s.isEmpty()) {
            return null;
        }
        try {
            return Instant.parse(s);
        } catch (DateTimeParseException ignored) {
            // try other ISO forms
        }
        try {
            return OffsetDateTime.parse(s).toInstant();
        } catch (DateTimeParseException ignored) {
            // try other ISO forms
        }
        try {
            return LocalDateTime.parse(s).toInstant(ZoneOffset.UTC);
        } catch (DateTimeParseException ignored) {
            // try date only
        }
        try {
            return LocalDate.parse(s).atStartOfDay().toInstant(ZoneOffset.UTC);
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("Invalid date");
        }
    }

    private static ResponseEntity<?> message(HttpStatus status, String message) {
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("message", message);
        return ResponseEntity.status(status).body(res);
    }

    private static ResponseEntity<?> error(Exception e) {
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("error", e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(res);
    }
}
