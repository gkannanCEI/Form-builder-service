package com.formbuilder.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFRun;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DocumentTextExtractorTest {

    private final DocumentTextExtractor extractor = new DocumentTextExtractor(new ObjectMapper());

    @TempDir
    Path dir;

    private byte[] pdfWith(String text) throws Exception {
        try (PDDocument doc = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            PDPage page = new PDPage();
            doc.addPage(page);
            if (text != null) {
                try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                    cs.beginText();
                    cs.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                    cs.newLineAtOffset(50, 700);
                    cs.showText(text);
                    cs.endText();
                }
            }
            doc.save(out);
            return out.toByteArray();
        }
    }

    private byte[] docxWith(String... paragraphs) throws Exception {
        try (XWPFDocument doc = new XWPFDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            for (String p : paragraphs) {
                XWPFParagraph para = doc.createParagraph();
                XWPFRun run = para.createRun();
                run.setText(p);
            }
            doc.write(out);
            return out.toByteArray();
        }
    }

    @Test
    void extractsPdfText() throws Exception {
        Path f = dir.resolve("a.pdf");
        Files.write(f, pdfWith("Hello PDF world"));
        assertThat(extractor.extractText(f)).contains("Hello PDF world");
    }

    @Test
    void emptyPdfAndCorruptPdfFailWithFriendlyMessage() throws Exception {
        assertThatThrownBy(() -> extractor.extractPdfText(pdfWith(null)))
                .isInstanceOf(DocumentTextExtractor.ExtractionException.class)
                .hasMessageContaining("Unable to extract text from PDF");
        Path bad = dir.resolve("bad.pdf");
        Files.writeString(bad, "not a pdf");
        assertThatThrownBy(() -> extractor.extractText(bad))
                .isInstanceOf(DocumentTextExtractor.ExtractionException.class)
                .hasMessageContaining("corrupted");
    }

    @Test
    void extractsDocxTextAndImages() throws Exception {
        Path f = dir.resolve("a.docx");
        Files.write(f, docxWith("First paragraph", "Second paragraph"));
        String text = extractor.extractText(f);
        assertThat(text).contains("First paragraph").contains("Second paragraph");
        assertThat(extractor.extractDocxImages(Files.readAllBytes(f))).isEmpty();
    }

    @Test
    void extractsPlainFormats() throws Exception {
        Path txt = dir.resolve("a.txt");
        Files.writeString(txt, "plain text", StandardCharsets.UTF_8);
        assertThat(extractor.extractText(txt)).isEqualTo("plain text");

        Path html = dir.resolve("a.html");
        Files.writeString(html, "<p>Hello</p>  <b>there</b>");
        assertThat(extractor.extractText(html)).isEqualTo("Hello there");

        Path json = dir.resolve("a.json");
        Files.writeString(json, "{\"a\":1,\"b\":[1,2]}");
        assertThat(extractor.extractText(json)).isEqualTo("{\n  \"a\": 1,\n  \"b\": [\n    1,\n    2\n  ]\n}");

        Path img = dir.resolve("pic.png");
        Files.write(img, new byte[] {1, 2, 3});
        assertThat(extractor.extractText(img)).isEqualTo("Image file: pic.png (PNG format)");
    }

    @Test
    void invalidJsonAndUnknownTypesFail() throws Exception {
        Path json = dir.resolve("bad.json");
        Files.writeString(json, "{oops");
        assertThatThrownBy(() -> extractor.extractText(json))
                .hasMessageStartingWith("Failed to extract text:");
        Path other = dir.resolve("a.xyz");
        Files.writeString(other, "x");
        assertThatThrownBy(() -> extractor.extractText(other))
                .hasMessage("Failed to extract text: Unsupported file type");
    }
}
