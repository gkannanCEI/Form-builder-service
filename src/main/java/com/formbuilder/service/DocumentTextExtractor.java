package com.formbuilder.service;

import com.fasterxml.jackson.core.util.DefaultIndenter;
import com.fasterxml.jackson.core.util.DefaultPrettyPrinter;
import com.fasterxml.jackson.core.util.Separators;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.poi.xwpf.usermodel.IBodyElement;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFPictureData;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.apache.poi.xwpf.usermodel.XWPFTableCell;
import org.apache.poi.xwpf.usermodel.XWPFTableRow;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Shared text extraction (kbController.extractTextFromFile): PDF (PDFBox with a position-sorted fallback),
 * DOCX (POI, raw text like mammoth.extractRawText), DOC, TXT/MD, HTML, JSON and image placeholders.
 * Also exposes the building blocks (PDF text, DOCX text, DOCX images) for reuse by the AI services.
 */
@Component
public class DocumentTextExtractor {

    private static final Logger log = LoggerFactory.getLogger(DocumentTextExtractor.class);

    private static final Set<String> IMAGE_EXTENSIONS = Set.of(".jpg", ".jpeg", ".png", ".gif", ".bmp");

    public static final String PDF_FAILURE_MESSAGE = "Unable to extract text from PDF. The file may be corrupted, "
            + "password-protected, or contain only images. Please try converting it to TXT format.";

    /** An image embedded in a document. */
    public record ExtractedImage(String fileName, String contentType, byte[] data) {
    }

    /** Extraction failure; the message is safe to show to the user. */
    public static class ExtractionException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public ExtractionException(String message) {
            super(message);
        }

        public ExtractionException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private final ObjectMapper objectMapper;

    public DocumentTextExtractor(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /** Extracts text from the file, dispatching on its (lower-cased) extension. */
    public String extractText(Path file) {
        String ext = extensionOf(file.getFileName().toString());
        try {
            switch (ext) {
                case ".pdf":
                    return extractPdfText(Files.readAllBytes(file));
                case ".docx":
                    return extractDocxText(Files.readAllBytes(file));
                case ".txt":
                case ".md":
                    return readUtf8(file);
                case ".html":
                case ".htm":
                    return readUtf8(file).replaceAll("<[^>]*>", " ").replaceAll("\\s+", " ").trim();
                case ".json":
                    return prettyJson(objectMapper.readTree(readUtf8(file)));
                case ".doc":
                    return new String(Files.readAllBytes(file), StandardCharsets.UTF_8)
                            .replaceAll("[^\\x20-\\x7E\\n]", " ");
                default:
                    if (IMAGE_EXTENSIONS.contains(ext)) {
                        return "Image file: " + file.getFileName() + " (" + ext.substring(1).toUpperCase(Locale.ROOT)
                                + " format)";
                    }
                    throw new ExtractionException("Unsupported file type");
            }
        } catch (ExtractionException e) {
            String m = e.getMessage() == null ? "" : e.getMessage();
            if (m.contains("corrupted") || m.contains("password-protected") || m.contains("Unable to extract")) {
                throw e;
            }
            throw new ExtractionException("Failed to extract text: " + m, e);
        } catch (Exception e) {
            throw new ExtractionException("Failed to extract text: " + e.getMessage(), e);
        }
    }

    /**
     * PDF text: PDFBox in document order first, then a position-sorted page-by-page pass as fallback.
     * Throws {@link ExtractionException} when no text can be obtained.
     */
    public String extractPdfText(byte[] data) {
        try (PDDocument document = Loader.loadPDF(data)) {
            String text = new PDFTextStripper().getText(document);
            if (text != null && !text.trim().isEmpty()) {
                log.info("Successfully extracted text using PDFBox");
                return text;
            }
        } catch (Exception e) {
            log.info("PDFBox text extraction failed, trying fallback: {}", e.getMessage());
        }

        try (PDDocument document = Loader.loadPDF(data)) {
            StringBuilder sb = new StringBuilder();
            PDFTextStripper stripper = new PDFTextStripper();
            stripper.setSortByPosition(true);
            for (int page = 1; page <= document.getNumberOfPages(); page++) {
                stripper.setStartPage(page);
                stripper.setEndPage(page);
                String pageText = stripper.getText(document);
                if (pageText != null && !pageText.isBlank()) {
                    sb.append(pageText.trim()).append('\n');
                }
            }
            String text = sb.toString().trim();
            if (!text.isEmpty()) {
                log.info("Successfully extracted text using PDFBox fallback");
                return text;
            }
        } catch (Exception e) {
            log.info("PDF fallback also failed: {}", e.getMessage());
        }
        throw new ExtractionException(PDF_FAILURE_MESSAGE);
    }

    /** Raw DOCX text: body paragraphs and table cell paragraphs, separated by blank lines. */
    public String extractDocxText(byte[] data) {
        try (XWPFDocument doc = new XWPFDocument(new ByteArrayInputStream(data))) {
            List<String> blocks = new ArrayList<>();
            for (IBodyElement element : doc.getBodyElements()) {
                if (element instanceof XWPFParagraph paragraph) {
                    blocks.add(paragraph.getText());
                } else if (element instanceof XWPFTable table) {
                    for (XWPFTableRow row : table.getRows()) {
                        for (XWPFTableCell cell : row.getTableCells()) {
                            for (XWPFParagraph p : cell.getParagraphs()) {
                                blocks.add(p.getText());
                            }
                        }
                    }
                }
            }
            // like mammoth.extractRawText, empty paragraphs are ignored
            blocks.removeIf(b -> b == null || b.isEmpty());
            return String.join("\n\n", blocks);
        } catch (Exception e) {
            throw new ExtractionException("Unable to read DOCX document: " + e.getMessage(), e);
        }
    }

    /** All pictures embedded in a DOCX document. */
    public List<ExtractedImage> extractDocxImages(byte[] data) {
        try (XWPFDocument doc = new XWPFDocument(new ByteArrayInputStream(data))) {
            List<ExtractedImage> images = new ArrayList<>();
            for (XWPFPictureData picture : doc.getAllPictures()) {
                String ext = picture.suggestFileExtension();
                images.add(new ExtractedImage(picture.getFileName(), contentTypeFor(ext), picture.getData()));
            }
            return images;
        } catch (Exception e) {
            throw new ExtractionException("Unable to read DOCX document: " + e.getMessage(), e);
        }
    }

    public static String extensionOf(String name) {
        int dot = name.lastIndexOf('.');
        if (dot <= 0 || dot == name.length() - 1) {
            return "";
        }
        return name.substring(dot).toLowerCase(Locale.ROOT);
    }

    private static String contentTypeFor(String ext) {
        String e = ext == null ? "" : ext.toLowerCase(Locale.ROOT);
        switch (e) {
            case "png":
                return "image/png";
            case "jpg":
            case "jpeg":
                return "image/jpeg";
            case "gif":
                return "image/gif";
            case "bmp":
                return "image/bmp";
            case "tiff":
            case "tif":
                return "image/tiff";
            case "emf":
                return "image/emf";
            case "wmf":
                return "image/wmf";
            default:
                return "application/octet-stream";
        }
    }

    private static String readUtf8(Path file) throws IOException {
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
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
}
