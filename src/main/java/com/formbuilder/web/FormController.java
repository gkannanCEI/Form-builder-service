package com.formbuilder.web;

import com.formbuilder.grants.entity.Field;
import com.formbuilder.grants.entity.Form;
import com.formbuilder.grants.entity.Section;
import com.formbuilder.security.CurrentUser;
import com.formbuilder.service.FormService;
import com.formbuilder.service.FundingRoundNotFoundError;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * REST controller for forms CRUD, publish, round assignment and access verification.
 * Corresponds to formController.js and formRoutes.js mounted at /api/forms.
 */
@RestController
@RequestMapping("/api/forms")
public class FormController {

    private final FormService formService;

    public FormController(FormService formService) {
        this.formService = formService;
    }

    /**
     * POST /api/forms (R019 related CRUD)
     */
    @PostMapping
    public ResponseEntity<?> createForm(CurrentUser user, @RequestBody Map<String, Object> body) {
        Form form = formService.createForm(user.id(), body);
        return ResponseEntity.status(HttpStatus.CREATED).body(form);
    }

    /**
     * GET /api/forms
     */
    @GetMapping
    public ResponseEntity<?> getForms(CurrentUser user) {
        List<Map<String, Object>> forms = formService.getForms(user.id());
        return ResponseEntity.ok(forms);
    }

    /**
     * GET /api/forms/:id (Public / optional auth)
     */
    @GetMapping("/{id}")
    public ResponseEntity<?> getFormById(@PathVariable("id") UUID id, Optional<CurrentUser> user) {
        Long userId = user.map(CurrentUser::id).orElse(null);
        Map<String, Object> form = formService.getFormById(id, userId);
        return ResponseEntity.ok(form);
    }

    /**
     * PUT /api/forms/:id (R019)
     */
    @PutMapping("/{id}")
    public ResponseEntity<?> updateForm(@PathVariable("id") UUID id, CurrentUser user, @RequestBody Map<String, Object> body) {
        Form form = formService.updateForm(id, user.id(), body);
        return ResponseEntity.ok(form);
    }

    /**
     * DELETE /api/forms/:id (R020)
     */
    @DeleteMapping("/{id}")
    public ResponseEntity<?> deleteForm(@PathVariable("id") UUID id, CurrentUser user) {
        formService.deleteForm(id, user.id());
        return ResponseEntity.ok(Map.of("message", "Form deleted successfully"));
    }

    /**
     * POST /api/forms/:id/publish (R021)
     */
    @PostMapping("/{id}/publish")
    public ResponseEntity<?> publishForm(@PathVariable("id") UUID id, CurrentUser user) {
        Map<String, Object> response = formService.publishForm(id, user.id());
        return ResponseEntity.ok(response);
    }

    /**
     * POST /api/forms/:id/assign-round (R022)
     */
    @PostMapping("/{id}/assign-round")
    public ResponseEntity<?> assignFormToRound(@PathVariable("id") UUID id, CurrentUser user, @RequestBody Map<String, Object> body) {
        Object programRoundId = body != null ? body.get("programRoundId") : null;
        Map<String, Object> res = formService.assignFormToRound(id, user.id(), programRoundId);
        return ResponseEntity.ok(res);
    }

    /**
     * POST /api/forms/:id/verify-access (R018) - Public
     */
    @PostMapping("/{id}/verify-access")
    public ResponseEntity<?> verifyAccess(@PathVariable("id") UUID id, @RequestBody(required = false) Map<String, Object> body) {
        String code = body != null && body.get("code") != null ? body.get("code").toString() : null;
        if (code == null || !formService.verifyAccess(id, code)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("message", "Invalid access code"));
        }
        return ResponseEntity.ok(Map.of("valid", true));
    }

    /**
     * POST /api/forms/:formId/sections (R023)
     */
    @PostMapping("/{formId}/sections")
    public ResponseEntity<?> addSection(@PathVariable("formId") UUID formId, CurrentUser user, @RequestBody Map<String, Object> body) {
        Section section = formService.addSection(formId, user.id(), body);
        return ResponseEntity.status(HttpStatus.CREATED).body(section);
    }

    /**
     * POST /api/forms/sections/:sectionId/fields (R024)
     */
    @PostMapping("/sections/{sectionId}/fields")
    public ResponseEntity<?> addField(@PathVariable("sectionId") UUID sectionId, CurrentUser user, @RequestBody Map<String, Object> body) {
        Field field = formService.addField(sectionId, user.id(), body);
        return ResponseEntity.status(HttpStatus.CREATED).body(field);
    }

    /**
     * Legacy/dashboard assignRound endpoint if called
     */
    @PostMapping("/{id}/round")
    public ResponseEntity<?> assignRound(@PathVariable("id") UUID id, @RequestBody Map<String, Object> body) {
        Object fundingRoundId = body != null ? body.get("fundingRoundId") : null;
        Form form = formService.assignRound(id, fundingRoundId);
        return ResponseEntity.ok(Map.of("message", "Funding round assigned successfully", "form", form));
    }

    // ── Exception Handlers ───────────────────────────────────────────────────

    @ExceptionHandler(FormService.ConflictException.class)
    public ResponseEntity<?> handleConflict(FormService.ConflictException e) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("message", e.getMessage()));
    }

    @ExceptionHandler(FormService.NotFoundException.class)
    public ResponseEntity<?> handleNotFound(FormService.NotFoundException e) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("message", e.getMessage()));
    }

    @ExceptionHandler(FormService.ForbiddenException.class)
    public ResponseEntity<?> handleForbidden(FormService.ForbiddenException e) {
        return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("message", e.getMessage()));
    }

    @ExceptionHandler(FormService.BadRequestException.class)
    public ResponseEntity<?> handleBadRequest(FormService.BadRequestException e) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(Map.of("message", e.getMessage()));
    }

    @ExceptionHandler(FundingRoundNotFoundError.class)
    public ResponseEntity<?> handleFundingRoundNotFound(FundingRoundNotFoundError e) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("message", e.getMessage()));
    }
}
