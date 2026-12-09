package com.formbuilder.web;

import com.fasterxml.jackson.core.util.DefaultIndenter;
import com.fasterxml.jackson.core.util.DefaultPrettyPrinter;
import com.fasterxml.jackson.core.util.Separators;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.formbuilder.security.CurrentUser;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.poi.xwpf.usermodel.IBodyElement;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFRun;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.apache.poi.xwpf.usermodel.XWPFTableCell;
import org.apache.poi.xwpf.usermodel.XWPFTableRow;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/** Form-submission file upload (authenticated). Files are stored under uploads/submissions. */
@RestController
@RequestMapping("/api/files")
public class FileUploadController {

    private static final Logger log = LoggerFactory.getLogger(FileUploadController.class);

    private static final long MAX_FILE_SIZE = 10L * 1024 * 1024;
    private static final Set<String> ALLOWED_TYPES = Set.of(".pdf", ".doc", ".docx", ".txt", ".jpg", ".jpeg",
            ".png", ".gif", ".bmp", ".html", ".htm", ".md", ".json");
    private static final Set<String> EXTRACTABLE_TYPES = Set.of(".pdf", ".docx", ".doc", ".txt", ".md",
            ".html", ".htm", ".json");
    private static final String INVALID_TYPE_MESSAGE =
            "Invalid file type. Allowed: PDF, DOC, DOCX, TXT, Images (JPG, PNG, GIF, BMP), HTML, MD, JSON";

    private final ObjectMapper objectMapper;
    private final Path submissionsDir;

    public FileUploadController(ObjectMapper objectMapper, @Value("${app.uploads-dir:uploads}") String uploadsDir) {
        this.objectMapper = objectMapper;
        this.submissionsDir = Paths.get(uploadsDir, "submissions").toAbsolutePath().normalize();
    }

    /** POST /api/files/upload (multipart field "file"; optional query params fieldId and userId). */
    @PostMapping("/upload")
    public ResponseEntity<Map<String, Object>> upload(
            CurrentUser user,
            @RequestParam(value = "file", required = false) MultipartFile file,
            @RequestParam(value = "fieldId", required = false) String fieldIdParam,
            @RequestParam(value = "userId", required = false) String userIdParam) {

        if (file == null || file.isEmpty() && file.getOriginalFilename() == null) {
            return message(HttpStatus.BAD_REQUEST, "No file uploaded");
        }

        String originalName = file.getOriginalFilename() == null ? "" : file.getOriginalFilename();
        String ext = extensionOf(originalName);
        if (!ALLOWED_TYPES.contains(ext)) {
            return message(HttpStatus.INTERNAL_SERVER_ERROR, INVALID_TYPE_MESSAGE);
        }
        if (file.getSize() > MAX_FILE_SIZE) {
            return message(HttpStatus.INTERNAL_SERVER_ERROR, "File too large");
        }

        Path stored = null;
        try {
            String fieldId = notEmpty(fieldIdParam) ? sanitizeForFilename(fieldIdParam) : "file";
            String userId = notEmpty(userIdParam) ? sanitizeForFilename(userIdParam) : "anonymous";
            String uniqueSuffix = System.currentTimeMillis() + "-" + ThreadLocalRandom.current().nextInt(10001);
            String cleanOrigName = originalName.replaceAll("[^a-zA-Z0-9_.\\-]", "_");
            String storedName = fieldId + "_" + userId + "_" + uniqueSuffix + "_" + cleanOrigName;

            Files.createDirectories(submissionsDir);
            stored = submissionsDir.resolve(storedName).normalize();
            if (!stored.startsWith(submissionsDir)) {
                return message(HttpStatus.INTERNAL_SERVER_ERROR, "Invalid file name");
            }
            file.transferTo(stored);

            String publicPath = "uploads/submissions/" + storedName;

            String extractedText = null;
            if (EXTRACTABLE_TYPES.contains(ext)) {
                try {
                    extractedText = extractTextFromFile(stored, ext);
                } catch (Exception extractError) {
                    log.error("Text extraction error: {}", extractError.getMessage());
                }
            }

            Map<String, Object> fileJson = new LinkedHashMap<>();
            fileJson.put("path", publicPath);
            fileJson.put("name", originalName);
            fileJson.put("size", file.getSize());
            fileJson.put("type", ext);
            fileJson.put("extractedText", extractedText);

            Map<String, Object> res = new LinkedHashMap<>();
            res.put("success", true);
            res.put("file", fileJson);
            return ResponseEntity.ok(res);
        } catch (Exception e) {
            log.error("Upload file error", e);
            if (stored != null) {
                try {
                    Files.deleteIfExists(stored);
                } catch (IOException unlinkError) {
                    log.error("Error deleting file", unlinkError);
                }
            }
            return message(HttpStatus.INTERNAL_SERVER_ERROR,
                    e.getMessage() != null ? e.getMessage() : "An error occurred while processing the file");
        }
    }

    // ---------------------------------------------------------------- helpers

    private static boolean notEmpty(String s) {
        return s != null && !s.isEmpty();
    }

    private static String sanitizeForFilename(String str) {
        String cleaned = str.replaceAll("[^a-zA-Z0-9_\\-]", "_");
        return cleaned.length() > 50 ? cleaned.substring(0, 50) : cleaned;
    }

    private static String extensionOf(String name) {
        int dot = name.lastIndexOf('.');
        // path.extname: a leading dot alone (".bashrc") is not an extension
        if (dot <= 0 || dot == name.length() - 1) {
            return "";
        }
        return name.substring(dot).toLowerCase(Locale.ROOT);
    }

    private String extractTextFromFile(Path path, String ext) throws IOException {
        try {
            switch (ext) {
                case ".pdf": {
                    byte[] data = Files.readAllBytes(path);
                    try (PDDocument document = Loader.loadPDF(data)) {
                        String text = new PDFTextStripper().getText(document);
                        if (text != null && !text.trim().isEmpty()) {
                            return text;
                        }
                    } catch (Exception pdfError) {
                        log.info("PDF text extraction failed: {}", pdfError.getMessage());
                    }
                    throw new IOException("Unable to extract text from PDF");
                }
                case ".docx":
                case ".doc":
                    return objectMapper.writeValueAsString(Map.of("type", "docx", "html", docxToHtml(path)));
                case ".txt":
                case ".md":
                    return Files.readString(path, StandardCharsets.UTF_8);
                case ".html":
                case ".htm": {
                    String html = Files.readString(path, StandardCharsets.UTF_8);
                    return html.replaceAll("<[^>]*>", " ").replaceAll("\\s+", " ").trim();
                }
                case ".json": {
                    String json = Files.readString(path, StandardCharsets.UTF_8);
                    return prettyJson(objectMapper.readTree(json));
                }
                default:
                    throw new IOException("Unsupported file type");
            }
        } catch (Exception e) {
            throw new IOException("Failed to extract text: " + e.getMessage(), e);
        }
    }

    /** JSON.stringify(parsed, null, 2) style output. */
    private String prettyJson(Object tree) throws IOException {
        DefaultPrettyPrinter printer = new DefaultPrettyPrinter()
                .withSeparators(Separators.createDefaultInstance()
                        .withObjectFieldValueSpacing(Separators.Spacing.AFTER));
        DefaultIndenter indenter = new DefaultIndenter("  ", "\n");
        printer.indentObjectsWith(indenter);
        printer.indentArraysWith(indenter);
        return objectMapper.writer(printer).writeValueAsString(tree);
    }

    private static final Pattern HEADING = Pattern.compile("(?i)heading\\s*([1-6])");

    private static String docxToHtml(Path path) throws IOException {
        try (InputStream in = Files.newInputStream(path); XWPFDocument doc = new XWPFDocument(in)) {
            StringBuilder html = new StringBuilder();
            for (IBodyElement element : doc.getBodyElements()) {
                if (element instanceof XWPFParagraph paragraph) {
                    appendParagraph(html, paragraph);
                } else if (element instanceof XWPFTable table) {
                    html.append("<table>");
                    for (XWPFTableRow row : table.getRows()) {
                        html.append("<tr>");
                        for (XWPFTableCell cell : row.getTableCells()) {
                            html.append("<td>");
                            for (XWPFParagraph p : cell.getParagraphs()) {
                                appendParagraph(html, p);
                            }
                            html.append("</td>");
                        }
                        html.append("</tr>");
                    }
                    html.append("</table>");
                }
            }
            return html.toString();
        }
    }

    private static void appendParagraph(StringBuilder html, XWPFParagraph paragraph) {
        StringBuilder inner = new StringBuilder();
        for (XWPFRun run : paragraph.getRuns()) {
            String text = run.text();
            if (text == null || text.isEmpty()) {
                continue;
            }
            String escaped = escapeHtml(text);
            if (run.isBold()) {
                escaped = "<strong>" + escaped + "</strong>";
            }
            if (run.isItalic()) {
                escaped = "<em>" + escaped + "</em>";
            }
            inner.append(escaped);
        }
        if (inner.length() == 0) {
            return;
        }
        String tag = "p";
        String style = paragraph.getStyle();
        if (style != null) {
            Matcher m = HEADING.matcher(style);
            if (m.find()) {
                tag = "h" + m.group(1);
            }
        }
        html.append('<').append(tag).append('>').append(inner).append("</").append(tag).append('>');
    }

    private static String escapeHtml(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private static ResponseEntity<Map<String, Object>> message(HttpStatus status, String message) {
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("message", message);
        return ResponseEntity.status(status).body(res);
    }
}
