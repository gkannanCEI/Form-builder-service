package com.formbuilder.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.formbuilder.forms.entity.Submission;
import com.formbuilder.grants.entity.Field;
import com.formbuilder.grants.entity.Form;
import com.formbuilder.grants.entity.Section;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.FillPatternType;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.xssf.usermodel.XSSFCellStyle;
import org.apache.poi.xssf.usermodel.XSSFColor;
import org.apache.poi.xssf.usermodel.XSSFFont;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * Builds the submissions export: a ZIP containing <code>Submissions_Report.xlsx</code> and every
 * uploaded file referenced by the submissions (under <code>uploaded_documents/</code>).
 */
@Service
public class SubmissionExportService {

    private static final Logger log = LoggerFactory.getLogger(SubmissionExportService.class);

    private static final DateTimeFormatter ISO_MILLIS =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);
    private static final int MAX_CELL_LENGTH = 32767;

    public record ExportResult(String fileName, byte[] bytes) {}

    private final ObjectMapper objectMapper;
    private final ObjectMapper strictMapper;
    private final Path submissionsDir;

    public SubmissionExportService(ObjectMapper objectMapper,
                                   @Value("${app.uploads-dir:uploads}") String uploadsDir) {
        this.objectMapper = objectMapper;
        this.strictMapper = objectMapper.copy().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        this.submissionsDir = Paths.get(uploadsDir, "submissions").toAbsolutePath().normalize();
    }

    /** The form must have its sections and fields initialised. Submissions are expected newest first. */
    public ExportResult export(Form form, List<Submission> submissions) throws IOException {
        List<Field> allFields = new ArrayList<>();
        List<String> headers = new ArrayList<>();
        headers.add("Submission ID");
        headers.add("Timestamp");
        for (Section section : form.getSections()) {
            for (Field field : section.getFields()) {
                allFields.add(field);
                String title = section.getTitle();
                headers.add((title != null && !title.isEmpty() ? title + " - " : "") + field.getLabel());
            }
        }

        byte[] excel = buildWorkbook(headers, allFields, submissions);

        ByteArrayOutputStream zipBytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(zipBytes)) {
            zip.putNextEntry(new ZipEntry("Submissions_Report.xlsx"));
            zip.write(excel);
            zip.closeEntry();

            Set<String> addedFiles = new HashSet<>();
            System.err.println("DIAGX fields=" + allFields.size() + " subs=" + submissions.size() + " dir=" + submissionsDir
                    + " data=" + (submissions.isEmpty() ? null : submissions.get(0).getData()) + " ids="
                    + allFields.stream().map(f -> f.getId().toString()).toList());
            for (Submission sub : submissions) {
                Map<String, Object> data = sub.getData() == null ? Map.of() : sub.getData();
                for (Field field : allFields) {
                    Object parsed = parseStructured(data.get(field.getId().toString()));
                    if (parsed instanceof List<?> list) {
                        for (Object item : list) {
                            addPhysicalFile(zip, item, addedFiles);
                        }
                    } else if (parsed != null) {
                        addPhysicalFile(zip, parsed, addedFiles);
                    }
                }
            }
        }

        String title = form.getTitle() == null ? "" : form.getTitle().replaceAll("\\s+", "_");
        String date = Instant.now().toString().substring(0, 10);
        return new ExportResult("export_" + title + "_" + date + ".zip", zipBytes.toByteArray());
    }

    private byte[] buildWorkbook(List<String> headers, List<Field> allFields, List<Submission> submissions)
            throws IOException {
        try (XSSFWorkbook workbook = new XSSFWorkbook()) {
            XSSFSheet sheet = workbook.createSheet("Submissions");

            XSSFFont bold = workbook.createFont();
            bold.setBold(true);
            XSSFCellStyle headerStyle = workbook.createCellStyle();
            headerStyle.setFont(bold);
            headerStyle.setFillForegroundColor(new XSSFColor(new byte[] {(byte) 0xE0, (byte) 0xE0, (byte) 0xE0}, null));
            headerStyle.setFillPattern(FillPatternType.SOLID_FOREGROUND);

            Row headerRow = sheet.createRow(0);
            for (int i = 0; i < headers.size(); i++) {
                Cell cell = headerRow.createCell(i);
                cell.setCellValue(limit(headers.get(i)));
                cell.setCellStyle(headerStyle);
                int width = i == 0 ? 36 : (i == 1 ? 25 : 30);
                sheet.setColumnWidth(i, width * 256);
            }

            int rowIndex = 1;
            for (Submission sub : submissions) {
                Row row = sheet.createRow(rowIndex++);
                row.createCell(0).setCellValue(sub.getId() == null ? "" : sub.getId().toString());
                Instant created = sub.getCreatedAt() != null ? sub.getCreatedAt() : Instant.now();
                row.createCell(1).setCellValue(ISO_MILLIS.format(created));

                Map<String, Object> data = sub.getData() == null ? Map.of() : sub.getData();
                for (int i = 0; i < allFields.size(); i++) {
                    Object value = cellValue(data.get(allFields.get(i).getId().toString()));
                    Cell cell = row.createCell(i + 2);
                    if (value instanceof Number n) {
                        cell.setCellValue(n.doubleValue());
                    } else if (value instanceof Boolean b) {
                        cell.setCellValue(b);
                    } else {
                        cell.setCellValue(limit(String.valueOf(value)));
                    }
                }
            }

            ByteArrayOutputStream out = new ByteArrayOutputStream();
            workbook.write(out);
            return out.toByteArray();
        }
    }

    private static String limit(String s) {
        return s.length() > MAX_CELL_LENGTH ? s.substring(0, MAX_CELL_LENGTH) : s;
    }

    // ------------------------------------------------------------ value handling

    private static boolean truthy(Object v) {
        if (v == null) return false;
        if (v instanceof Boolean b) return b;
        if (v instanceof Number n) return n.doubleValue() != 0 && !Double.isNaN(n.doubleValue());
        if (v instanceof String s) return !s.isEmpty();
        return true;
    }

    /** Object/array form of a stored value (parsing JSON strings); null when it is a plain scalar. */
    private Object parseStructured(Object raw) {
        if (!truthy(raw)) return null;
        if (raw instanceof String s) {
            try {
                JsonNode node = strictMapper.readTree(s);
                if (node != null && node.isContainerNode()) {
                    return strictMapper.treeToValue(node, Object.class);
                }
            } catch (JsonProcessingException e) {
                // keep as simple text
            }
            return null;
        }
        if (raw instanceof Map || raw instanceof List) return raw;
        return null;
    }

    /** Value written to the spreadsheet cell: scalar (String/Number/Boolean) or empty string. */
    private Object cellValue(Object raw) {
        if (!truthy(raw)) return "";
        Object parsed = parseStructured(raw);
        if (parsed == null) {
            return raw instanceof Map || raw instanceof List ? toJson(raw) : raw;
        }
        if (parsed instanceof List<?> list) {
            boolean isFileList = !list.isEmpty() && isFile(list.get(0));
            if (isFileList) {
                return list.stream().map(this::describeFile).collect(Collectors.joining(", "));
            }
            return toJson(parsed);
        }
        if (isFile(parsed)) {
            return describeFile(parsed);
        }
        return toJson(parsed);
    }

    private static boolean isFile(Object item) {
        return item instanceof Map<?, ?> m && truthy(m.get("name")) && truthy(m.get("path"));
    }

    private String describeFile(Object item) {
        if (item instanceof Map<?, ?> m) {
            return m.get("name") + " [Stored as: " + baseName(String.valueOf(m.get("path"))) + "]";
        }
        return String.valueOf(item);
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            return String.valueOf(value);
        }
    }

    /** Equivalent of path.basename. */
    static String baseName(String p) {
        String s = p;
        while (s.length() > 1 && (s.endsWith("/") || s.endsWith("\\"))) {
            s = s.substring(0, s.length() - 1);
        }
        int idx = Math.max(s.lastIndexOf('/'), s.lastIndexOf('\\'));
        return idx >= 0 ? s.substring(idx + 1) : s;
    }

    private void addPhysicalFile(ZipOutputStream zip, Object item, Set<String> addedFiles) throws IOException {
        if (!(item instanceof Map<?, ?> m) || !truthy(m.get("path"))) return;
        String diskName = baseName(String.valueOf(m.get("path")));
        if (diskName.isEmpty()) return;
        Path physical = submissionsDir.resolve(diskName).normalize();
        if (!physical.startsWith(submissionsDir) || !Files.isRegularFile(physical)) {
            log.warn("Physical file not found on server disk: {}", physical);
            return;
        }
        if (addedFiles.add(diskName)) {
            zip.putNextEntry(new ZipEntry("uploaded_documents/" + diskName));
            Files.copy(physical, zip);
            zip.closeEntry();
        }
    }
}
