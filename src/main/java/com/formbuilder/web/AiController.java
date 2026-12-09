package com.formbuilder.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.formbuilder.ai.AiService;
import com.formbuilder.security.CurrentUser;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/**
 * AI endpoints (routes/aiRoutes.js), all authenticated (<code>router.use(authMiddleware)</code>).
 * Errors are rendered as <code>{ "error": "..." }</code> like the Express controllers.
 */
@RestController
@RequestMapping(produces = "application/json;charset=UTF-8")
public class AiController {

    private static final Logger log = LoggerFactory.getLogger(AiController.class);

    private static final long MAX_FILE_SIZE = 10L * 1024 * 1024;
    private static final Set<String> ALLOWED_MIME_TYPES = Set.of(
            "application/pdf",
            "application/msword",
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            "text/markdown",
            "text/plain",
            "text/html",
            "image/png",
            "image/jpeg",
            "image/jpg",
            "image/gif",
            "image/bmp",
            "image/webp");
    static final String UNSUPPORTED_FILE_MESSAGE = "Only PDF, Word (.doc/.docx), Markdown (.md), HTML (.html/.htm), "
            + "and image files (PNG, JPEG, GIF, BMP, WebP) are supported";

    private final AiService aiService;

    public AiController(AiService aiService) {
        this.aiService = aiService;
    }

    /** POST /api/ai/start */
    @PostMapping("/api/ai/start")
    public ResponseEntity<Object> start(CurrentUser user, @RequestBody(required = false) JsonNode body) {
        return run("AI Ingestion Error", "An error occurred while starting the form creation",
                () -> aiService.startIngestion(user.id(), body));
    }

    /** POST /api/ai/clarify */
    @PostMapping("/api/ai/clarify")
    public ResponseEntity<Object> clarify(CurrentUser user, @RequestBody(required = false) JsonNode body) {
        return run("AI Clarify Error", "An error occurred during clarification",
                () -> aiService.clarify(user.id(), body));
    }

    /** POST /api/ai/outline */
    @PostMapping("/api/ai/outline")
    public ResponseEntity<Object> outline(CurrentUser user, @RequestBody(required = false) JsonNode body) {
        return run("AI Outline Error", "An error occurred while generating the outline",
                () -> aiService.generateOutline(user.id(), body));
    }

    /** POST /api/ai/generate */
    @PostMapping("/api/ai/generate")
    public ResponseEntity<Object> generate(CurrentUser user, @RequestBody(required = false) JsonNode body) {
        return run("AI Generation Error", "An error occurred", () -> aiService.generateForm(user.id(), body));
    }

    /** POST /api/ai/fill */
    @PostMapping("/api/ai/fill")
    public ResponseEntity<Object> fill(CurrentUser user, @RequestBody(required = false) JsonNode body) {
        return run("Auto-fill Error", "An error occurred", () -> aiService.autoFill(user.id(), body));
    }

    /** POST /api/ai/chat */
    @PostMapping("/api/ai/chat")
    public ResponseEntity<Object> chat(CurrentUser user, @RequestBody(required = false) JsonNode body) {
        return run("AI Chat Error", "An error occurred while processing your request",
                () -> aiService.chat(user.id(), body));
    }

    /** POST /api/ai/chat-with-doc (multipart field "document") */
    @PostMapping("/api/ai/chat-with-doc")
    public ResponseEntity<Object> chatWithDoc(CurrentUser user,
                                              @RequestParam Map<String, String> params,
                                              @RequestParam(value = "document", required = false) MultipartFile document) {
        ResponseEntity<Object> rejected = validateUpload(document);
        if (rejected != null) {
            return rejected;
        }
        return run("AI Chat With Document Error", "An error occurred while processing the document",
                () -> aiService.chatWithDocument(user.id(), params, toUpload(document)));
    }

    /** POST /api/ai/suggest-field */
    @PostMapping("/api/ai/suggest-field")
    public ResponseEntity<Object> suggestField(CurrentUser user, @RequestBody(required = false) JsonNode body) {
        return run("Field Suggestion Error", "An error occurred", () -> aiService.suggestField(body));
    }

    /** POST /api/ai/filler-chat */
    @PostMapping("/api/ai/filler-chat")
    public ResponseEntity<Object> fillerChat(CurrentUser user, @RequestBody(required = false) JsonNode body) {
        return run("Filler Chat Error", "An error occurred", () -> aiService.fillerChat(user.id(), body));
    }

    /** POST /api/ai/filler-chat-with-doc (multipart field "document") */
    @PostMapping("/api/ai/filler-chat-with-doc")
    public ResponseEntity<Object> fillerChatWithDoc(CurrentUser user,
                                                    @RequestParam Map<String, String> params,
                                                    @RequestParam(value = "document", required = false) MultipartFile document) {
        ResponseEntity<Object> rejected = validateUpload(document);
        if (rejected != null) {
            return rejected;
        }
        return run("Filler Chat With Document Error", "An error occurred",
                () -> aiService.fillerChatWithDocument(user.id(), params, toUpload(document)));
    }

    // ---------------------------------------------------------------- helpers

    /** multer fileFilter + size limit: a rejected file is an unhandled error (500). */
    private static ResponseEntity<Object> validateUpload(MultipartFile file) {
        if (file == null) {
            return null; // the handler answers 400 "No document uploaded"
        }
        String name = file.getOriginalFilename() == null ? "" : file.getOriginalFilename();
        String type = file.getContentType() == null ? "" : file.getContentType();
        boolean allowed = ALLOWED_MIME_TYPES.contains(type) || name.endsWith(".md") || name.endsWith(".html")
                || name.endsWith(".htm");
        if (!allowed) {
            return error(HttpStatus.INTERNAL_SERVER_ERROR, UNSUPPORTED_FILE_MESSAGE);
        }
        if (file.getSize() > MAX_FILE_SIZE) {
            return error(HttpStatus.INTERNAL_SERVER_ERROR, "File too large");
        }
        return null;
    }

    private static AiService.Upload toUpload(MultipartFile file) {
        if (file == null) {
            return null;
        }
        try {
            return new AiService.Upload(file.getBytes(), file.getContentType(), file.getOriginalFilename());
        } catch (IOException e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
    }

    private static ResponseEntity<Object> run(String logLabel, String fallbackMessage, Supplier<Object> action) {
        try {
            return ResponseEntity.ok(action.get());
        } catch (AiService.AiException e) {
            return error(HttpStatus.valueOf(e.getStatus()), e.getMessage());
        } catch (Exception e) {
            log.error("{}: {}", logLabel, e.getMessage(), e);
            return error(HttpStatus.INTERNAL_SERVER_ERROR,
                    e.getMessage() != null && !e.getMessage().isEmpty() ? e.getMessage() : fallbackMessage);
        }
    }

    private static ResponseEntity<Object> error(HttpStatus status, String message) {
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("error", message);
        return ResponseEntity.status(status).body(res);
    }
}
