package com.formbuilder.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.formbuilder.forms.entity.Submission;
import com.formbuilder.security.CurrentUser;
import com.formbuilder.service.FormService;
import com.formbuilder.service.SubmissionExportService;
import com.formbuilder.service.SubmissionService;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * submissionController.js + submissionRoutes.js, mounted at /api/submissions.
 * POST / is optionally authenticated; the list and export endpoints require a JWT.
 */
@RestController
@RequestMapping("/api/submissions")
public class SubmissionController {

    private static final Logger log = LoggerFactory.getLogger(SubmissionController.class);

    private final SubmissionService submissionService;

    public SubmissionController(SubmissionService submissionService) {
        this.submissionService = submissionService;
    }

    /** POST /api/submissions (optional auth). */
    @PostMapping({"", "/"})
    public ResponseEntity<Submission> submit(Optional<CurrentUser> user,
                                             @RequestBody(required = false) JsonNode body) {
        Long userId = user.map(CurrentUser::id).orElse(null);
        Submission submission = submissionService.submit(body, userId);
        return ResponseEntity.status(HttpStatus.CREATED).body(submission);
    }

    /** GET /api/submissions/:formId (auth, form owner only). */
    @GetMapping("/{formId}")
    public ResponseEntity<List<Submission>> list(@PathVariable("formId") UUID formId, CurrentUser user) {
        return ResponseEntity.ok(submissionService.getSubmissions(formId, user.id()));
    }

    /** GET /api/submissions/export/:formId (auth, form owner only): ZIP with xlsx + uploaded files. */
    @GetMapping("/export/{formId}")
    public ResponseEntity<byte[]> export(@PathVariable("formId") UUID formId, CurrentUser user) throws Exception {
        SubmissionExportService.ExportResult result = submissionService.exportSubmissions(formId, user.id());
        return ResponseEntity.ok()
                .contentType(org.springframework.http.MediaType.parseMediaType("application/zip"))
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + result.fileName() + "\"")
                .body(result.bytes());
    }

    // ── Exception handlers ───────────────────────────────────────────────────

    private static ResponseEntity<Object> json(HttpStatus status, Map<String, Object> body) {
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON).body(body);
    }

    private static Map<String, Object> message(String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("message", message);
        return body;
    }

    @ExceptionHandler(SubmissionService.ValidationFailedException.class)
    public ResponseEntity<Object> handleValidation(SubmissionService.ValidationFailedException e) {
        return json(HttpStatus.BAD_REQUEST, e.getBody());
    }

    @ExceptionHandler(FormService.BadRequestException.class)
    public ResponseEntity<Object> handleBadRequest(FormService.BadRequestException e) {
        return json(HttpStatus.BAD_REQUEST, message(e.getMessage()));
    }

    @ExceptionHandler(FormService.NotFoundException.class)
    public ResponseEntity<Object> handleNotFound(FormService.NotFoundException e) {
        return json(HttpStatus.NOT_FOUND, message(e.getMessage()));
    }

    @ExceptionHandler(FormService.ForbiddenException.class)
    public ResponseEntity<Object> handleForbidden(FormService.ForbiddenException e) {
        return json(HttpStatus.FORBIDDEN, message(e.getMessage()));
    }

    @ExceptionHandler(CurrentUser.AuthException.class)
    public ResponseEntity<Object> handleAuth(CurrentUser.AuthException e) {
        return json(HttpStatus.valueOf(e.getStatus()), message(e.getMessage()));
    }

    /** Malformed JSON body (express.json rejects it with 400). */
    @ExceptionHandler(org.springframework.http.converter.HttpMessageNotReadableException.class)
    public ResponseEntity<Object> handleUnreadable(org.springframework.http.converter.HttpMessageNotReadableException e) {
        return json(HttpStatus.BAD_REQUEST, message("Invalid request body"));
    }

    /** Any other failure: <code>{ "error": message }</code> with status 500. */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<Object> handleAny(Exception e) {
        log.error("Submission error", e);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
        return json(HttpStatus.INTERNAL_SERVER_ERROR, body);
    }
}
