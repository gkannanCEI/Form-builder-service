package com.formbuilder.web;

import com.formbuilder.forms.entity.KnowledgeBase;
import com.formbuilder.security.CurrentUser;
import com.formbuilder.service.DocumentTextExtractor;
import com.formbuilder.service.KnowledgeBaseService;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/** Knowledge base endpoints (routes/kbRoutes.js + controllers/kbController.js), all authenticated. */
@RestController
@RequestMapping("/api/kb")
public class KnowledgeBaseController {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeBaseController.class);

    private static final long MAX_FILE_SIZE = 10L * 1024 * 1024;
    private static final Set<String> ALLOWED_TYPES = Set.of(".pdf", ".doc", ".docx", ".txt", ".jpg", ".jpeg",
            ".png", ".gif", ".bmp", ".html", ".htm", ".md", ".json");
    private static final String INVALID_TYPE_MESSAGE =
            "Invalid file type. Allowed: PDF, DOC, DOCX, TXT, Images (JPG, PNG, GIF, BMP), HTML, MD, JSON";

    /** Request body of create / update. */
    public record KbRequest(String key, String value) {
    }

    private final KnowledgeBaseService service;
    private final DocumentTextExtractor extractor;
    private final Path uploadDir;

    public KnowledgeBaseController(KnowledgeBaseService service, DocumentTextExtractor extractor,
                                   @Value("${app.uploads-dir:uploads}") String uploadsDir) {
        this.service = service;
        this.extractor = extractor;
        this.uploadDir = Paths.get(uploadsDir).toAbsolutePath().normalize();
    }

    /** GET /api/kb */
    @GetMapping({"", "/"})
    public ResponseEntity<Object> getAll(CurrentUser user) {
        try {
            return ResponseEntity.ok(service.getAll(user.id()));
        } catch (Exception e) {
            return message(HttpStatus.INTERNAL_SERVER_ERROR, e);
        }
    }

    /** POST /api/kb */
    @PostMapping({"", "/"})
    public ResponseEntity<Object> create(CurrentUser user, @RequestBody(required = false) KbRequest body) {
        try {
            String missing = missingField(body);
            if (missing != null) {
                return message(HttpStatus.INTERNAL_SERVER_ERROR, notNull(missing));
            }
            KnowledgeBase item = service.create(user.id(), body.key(), body.value());
            return ResponseEntity.status(HttpStatus.CREATED).body(item);
        } catch (Exception e) {
            return message(HttpStatus.INTERNAL_SERVER_ERROR, e);
        }
    }

    /** PUT /api/kb/{id} */
    @PutMapping("/{id}")
    public ResponseEntity<Object> update(CurrentUser user, @PathVariable("id") String id,
                                         @RequestBody(required = false) KbRequest body) {
        try {
            UUID uuid = parseUuid(id);
            Optional<KnowledgeBase> existing = service.find(uuid, user.id());
            if (existing.isEmpty()) {
                return message(HttpStatus.NOT_FOUND, "Item not found");
            }
            String missing = missingField(body);
            if (missing != null) {
                return message(HttpStatus.INTERNAL_SERVER_ERROR, notNull(missing));
            }
            Optional<KnowledgeBase> updated = service.update(uuid, user.id(), body.key(), body.value());
            if (updated.isEmpty()) {
                return message(HttpStatus.NOT_FOUND, "Item not found");
            }
            return ResponseEntity.ok(updated.get());
        } catch (Exception e) {
            return message(HttpStatus.INTERNAL_SERVER_ERROR, e);
        }
    }

    /** DELETE /api/kb/{id} */
    @DeleteMapping("/{id}")
    public ResponseEntity<Object> delete(CurrentUser user, @PathVariable("id") String id) {
        try {
            UUID uuid = parseUuid(id);
            if (!service.delete(uuid, user.id())) {
                return message(HttpStatus.NOT_FOUND, "Item not found");
            }
            return message(HttpStatus.OK, "Item deleted");
        } catch (Exception e) {
            return message(HttpStatus.INTERNAL_SERVER_ERROR, e);
        }
    }

    /** POST /api/kb/upload (multipart field "document"). */
    @PostMapping("/upload")
    public ResponseEntity<Object> upload(CurrentUser user,
                                         @RequestParam(value = "document", required = false) MultipartFile file) {
        if (file == null || file.isEmpty() && file.getOriginalFilename() == null) {
            return message(HttpStatus.BAD_REQUEST, "No file uploaded");
        }
        String fileName = file.getOriginalFilename() == null ? "" : file.getOriginalFilename();
        String ext = DocumentTextExtractor.extensionOf(fileName);
        if (!ALLOWED_TYPES.contains(ext)) {
            return message(HttpStatus.INTERNAL_SERVER_ERROR, INVALID_TYPE_MESSAGE);
        }
        if (file.getSize() > MAX_FILE_SIZE) {
            return message(HttpStatus.INTERNAL_SERVER_ERROR, "File too large");
        }

        Path stored = null;
        try {
            log.info("Processing file upload: {} ({} bytes)", fileName, file.getSize());
            Files.createDirectories(uploadDir);
            String uniqueSuffix = System.currentTimeMillis() + "-" + ThreadLocalRandom.current().nextInt(1_000_000_000);
            String cleanName = fileName.replaceAll("[^a-zA-Z0-9_.\\-]", "_");
            stored = uploadDir.resolve(uniqueSuffix + "-" + cleanName).normalize();
            if (!stored.startsWith(uploadDir)) {
                return message(HttpStatus.INTERNAL_SERVER_ERROR, "Invalid file name");
            }
            file.transferTo(stored);

            String extractedText;
            try {
                extractedText = extractor.extractText(stored);
            } catch (DocumentTextExtractor.ExtractionException extractError) {
                log.error("Text extraction error: {}", extractError.getMessage());
                String msg = extractError.getMessage();
                return message(HttpStatus.BAD_REQUEST,
                        msg.contains("corrupted") || msg.contains("password-protected")
                                ? msg
                                : "Unable to extract text from this file. " + msg);
            }

            if (extractedText == null || extractedText.trim().isEmpty()) {
                return message(HttpStatus.BAD_REQUEST, "No text could be extracted from the document. "
                        + "The file may be empty, image-only, or in an unsupported format.");
            }
            log.info("Successfully extracted {} characters from {}", extractedText.length(), fileName);

            KnowledgeBase item = service.createDocument(user.id(), fileName, file.getSize(), extractedText);
            return ResponseEntity.status(HttpStatus.CREATED).body(item);
        } catch (Exception e) {
            log.error("Upload document error", e);
            return message(HttpStatus.INTERNAL_SERVER_ERROR,
                    e.getMessage() != null ? e.getMessage() : "An error occurred while processing the document");
        } finally {
            if (stored != null) {
                try {
                    Files.deleteIfExists(stored);
                } catch (IOException unlinkError) {
                    log.error("Error deleting file", unlinkError);
                }
            }
        }
    }

    // ---------------------------------------------------------------- helpers

    private static String missingField(KbRequest body) {
        if (body == null || body.key() == null) {
            return "key";
        }
        if (body.value() == null) {
            return "value";
        }
        return null;
    }

    private static String notNull(String field) {
        return "notNull Violation: KnowledgeBase." + field + " cannot be null";
    }

    private static UUID parseUuid(String id) {
        try {
            return UUID.fromString(id);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("invalid input syntax for type uuid: \"" + id + "\"");
        }
    }

    private static ResponseEntity<Object> message(HttpStatus status, Exception e) {
        return message(status, e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
    }

    private static ResponseEntity<Object> message(HttpStatus status, String message) {
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("message", message);
        return ResponseEntity.status(status).body(res);
    }
}
