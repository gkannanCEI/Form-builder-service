package com.formbuilder.service;

import com.formbuilder.grants.entity.Form;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Converts a published Form's JSON structure (sections/fields) into the relational GMS
 * admin-configuration tables (gms_page, gms_round_page, gms_question, gms_question_option,
 * gms_round_page_question) that live in the grants-dpp database.
 * Uses raw parameterized SQL via JdbcTemplate in a transaction.
 */
@Service
public class GmsSyncService {

    private static final Logger log = LoggerFactory.getLogger(GmsSyncService.class);

    public static final Long DRAFT_ANCHOR_PROGRAM_ROUND_ID = null;

    public static final Set<String> VALID_QUESTION_TYPES = Set.of(
            "TEXT_AREA",
            "WHOLE_NUMBER",
            "DECIMAL",
            "CURRENCY",
            "PHONE",
            "ZIP_CODE",
            "DATE",
            "SELECT_ONE",
            "SELECT_MULTI",
            "ADDRESS",
            "ATTACHMENT",
            "LABEL",
            "RADIO_YES_NO"
    );

    public static final String DEFAULT_QUESTION_TYPE = "TEXT";
    public static final String TARGET_TABLE = "gms_application_data";
    public static final String TARGET_COLUMN = "value_text";
    public static final int PLACEMENT_COLUMN_SPAN = 6;
    public static final String PLACEMENT_LABEL_POSITION = "ABOVE";

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;

    public GmsSyncService(@Qualifier("grantsDataSource") DataSource grantsDataSource,
                          @Qualifier("grantsTransactionManager") PlatformTransactionManager grantsTm) {
        this.jdbcTemplate = new JdbcTemplate(grantsDataSource);
        this.transactionTemplate = new TransactionTemplate(grantsTm);
    }

    public static String normalizePath(String rawPath, String fallback) {
        String trimmedRaw = rawPath != null ? rawPath.trim() : "";
        String value = !trimmedRaw.isEmpty() ? trimmedRaw : (fallback != null ? fallback.trim() : "");
        return value.replaceAll("^/+", "");
    }

    public static String normalizeQuestionType(String type) {
        String upper = type != null ? type.trim().toUpperCase() : "";
        return VALID_QUESTION_TYPES.contains(upper) ? upper : DEFAULT_QUESTION_TYPE;
    }

    public static String slugifyOptionValue(String label) {
        if (label == null) return "";
        return label.trim()
                .toLowerCase()
                .replaceAll("[^a-z0-9]+", "_")
                .replaceAll("^_+|_+$", "");
    }

    public static String toBoundString(Object value) {
        if (value == null || "".equals(value)) return null;
        return String.valueOf(value);
    }

    public record GmsSyncSummary(
            int pagesCreated,
            int pagesReused,
            int questionsCreated,
            int questionsReused,
            int placementsCreated,
            List<String> warnings
    ) {
        public Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("pagesCreated", pagesCreated);
            map.put("pagesReused", pagesReused);
            map.put("questionsCreated", questionsCreated);
            map.put("questionsReused", questionsReused);
            map.put("placementsCreated", placementsCreated);
            map.put("warnings", warnings != null ? warnings : List.of());
            return map;
        }
    }

    public GmsSyncSummary syncPublishedFormToGms(Form form) {
        return transactionTemplate.execute(status -> syncSectionsIntoRound(form, DRAFT_ANCHOR_PROGRAM_ROUND_ID));
    }

    public GmsSyncSummary assignFormToFundingRound(Form form, Long programRoundId) {
        if (programRoundId == null || programRoundId <= 0) {
            throw new IllegalArgumentException("programRoundId must be a positive integer.");
        }

        return transactionTemplate.execute(status -> {
            boolean exists = fundingRoundExists(programRoundId);
            if (!exists) {
                throw new FundingRoundNotFoundError(programRoundId);
            }
            return syncSectionsIntoRound(form, programRoundId);
        });
    }

    private boolean fundingRoundExists(Long programRoundId) {
        List<Long> rows = jdbcTemplate.query(
                "SELECT id FROM funding_rounds WHERE id = ? LIMIT 1",
                (rs, rowNum) -> rs.getLong("id"),
                programRoundId
        );
        return !rows.isEmpty();
    }

    private GmsSyncSummary syncSectionsIntoRound(Form form, Long programRoundId) {
        int pagesCreated = 0;
        int pagesReused = 0;
        int questionsCreated = 0;
        int questionsReused = 0;
        int placementsCreated = 0;
        List<String> warnings = new ArrayList<>();

        Map<String, Object> structure = form != null ? form.getStructure() : null;
        Object rawSections = structure != null ? structure.get("sections") : null;
        if (!(rawSections instanceof List<?> sections) || sections.isEmpty()) {
            warnings.add("Form has no sections; nothing was synced to GMS.");
            return new GmsSyncSummary(0, 0, 0, 0, 0, warnings);
        }

        for (int sIndex = 0; sIndex < sections.size(); sIndex++) {
            Object sObj = sections.get(sIndex);
            if (!(sObj instanceof Map<?, ?> sRaw)) continue;
            @SuppressWarnings("unchecked")
            Map<String, Object> section = (Map<String, Object>) sRaw;

            Object titleObj = section.get("title");
            Object nameObj = section.get("name");
            String sectionDisplayName = (titleObj != null && !titleObj.toString().isBlank()) ? titleObj.toString()
                    : ((nameObj != null && !nameObj.toString().isBlank()) ? nameObj.toString() : "Section " + (sIndex + 1));

            Object pathObj = section.get("path");
            String pagePath = normalizePath(pathObj != null ? pathObj.toString() : null, sectionDisplayName);
            if (pagePath.isEmpty()) {
                warnings.add("Skipped section \"" + sectionDisplayName + "\" — could not determine a page path.");
                continue;
            }

            PageResult pageRes = findOrCreatePage(pagePath, sectionDisplayName);
            if (pageRes.created()) {
                pagesCreated++;
            } else {
                pagesReused++;
            }

            long roundPageId = findOrCreateRoundPage(pageRes.pageId(), programRoundId);

            Object rawFields = section.get("fields");
            if (rawFields instanceof List<?> fields) {
                for (int i = 0; i < fields.size(); i++) {
                    Object fObj = fields.get(i);
                    if (!(fObj instanceof Map<?, ?> fRaw)) continue;
                    @SuppressWarnings("unchecked")
                    Map<String, Object> field = (Map<String, Object>) fRaw;

                    String questionType = normalizeQuestionType(field.get("type") != null ? field.get("type").toString() : null);

                    QuestionResult qRes = findOrCreateQuestion(field, questionType);
                    if (qRes.created()) {
                        questionsCreated++;
                        createOptionsForNewQuestion(qRes.questionId(), questionType, field);
                    } else {
                        questionsReused++;
                    }

                    Object valObj = field.get("validation");
                    Map<?, ?> validation = valObj instanceof Map<?, ?> valMap ? valMap : Map.of();
                    boolean isSupplement = Boolean.TRUE.equals(field.get("isSupplement"));

                    createPlacement(roundPageId, qRes.questionId(), (i + 1) * 10, validation, isSupplement);
                    placementsCreated++;
                }
            }
        }

        return new GmsSyncSummary(pagesCreated, pagesReused, questionsCreated, questionsReused, placementsCreated, warnings);
    }

    /** Executes an INSERT and returns the generated "id" key (portable across PostgreSQL and H2). */
    private Long insertReturningId(String sql, Object... args) {
        org.springframework.jdbc.support.GeneratedKeyHolder keyHolder = new org.springframework.jdbc.support.GeneratedKeyHolder();
        jdbcTemplate.update(con -> {
            java.sql.PreparedStatement ps = con.prepareStatement(sql, new String[] {"id"});
            new org.springframework.jdbc.core.ArgumentPreparedStatementSetter(args).setValues(ps);
            return ps;
        }, keyHolder);
        Map<String, Object> keys = keyHolder.getKeys();
        Object key = null;
        if (keys != null) {
            key = keys.get("id");
            if (key == null && keys.size() >= 1) {
                key = keys.values().iterator().next();
            }
        }
        return key instanceof Number n ? n.longValue() : null;
    }

    private record PageResult(long pageId, boolean created) {}

    private PageResult findOrCreatePage(String path, String pageName) {
        List<Long> rows = jdbcTemplate.query(
                "SELECT id FROM gms_page WHERE path = ? AND active = true LIMIT 1",
                (rs, rowNum) -> rs.getLong("id"),
                path
        );
        if (!rows.isEmpty()) {
            return new PageResult(rows.get(0), false);
        }

        Long insertedId = insertReturningId(
                "INSERT INTO gms_page (page_name, path, active, created_at, updated_at) " +
                        "VALUES (?, ?, true, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)",
                pageName, path
        );
        return new PageResult(insertedId != null ? insertedId : 0L, true);
    }

    private long findOrCreateRoundPage(long pageId, Long programRoundId) {
        String roundIdFilter = programRoundId == null ? "program_round_id IS NULL" : "program_round_id = ?";
        List<Long> rows;
        if (programRoundId == null) {
            rows = jdbcTemplate.query(
                    "SELECT id FROM gms_round_page WHERE program_round_id IS NULL AND page_id = ? LIMIT 1",
                    (rs, rowNum) -> rs.getLong("id"),
                    pageId
            );
        } else {
            rows = jdbcTemplate.query(
                    "SELECT id FROM gms_round_page WHERE program_round_id = ? AND page_id = ? LIMIT 1",
                    (rs, rowNum) -> rs.getLong("id"),
                    programRoundId, pageId
            );
        }

        if (!rows.isEmpty()) {
            return rows.get(0);
        }

        Long insertedId = insertReturningId(
                "INSERT INTO gms_round_page (program_round_id, round_id, page_id, display_order, active) " +
                        "VALUES (?, ?, ?, 0, true)",
                programRoundId, programRoundId, pageId
        );
        return insertedId != null ? insertedId : 0L;
    }

    private record QuestionResult(long questionId, boolean created) {}

    private QuestionResult findOrCreateQuestion(Map<String, Object> field, String questionType) {
        Object rawLabel = field.get("label");
        String label = rawLabel != null ? rawLabel.toString() : "Untitled Field";

        List<Map<String, Object>> rows = jdbcTemplate.query(
                "SELECT id, validation_regex FROM gms_question WHERE label = ? AND question_type = ? AND active = true LIMIT 1",
                (rs, rowNum) -> {
                    Map<String, Object> m = new HashMap<>();
                    m.put("id", rs.getLong("id"));
                    m.put("validation_regex", rs.getString("validation_regex"));
                    return m;
                },
                label, questionType
        );

        long questionId;
        String existingRegex = null;
        boolean created = false;

        if (!rows.isEmpty()) {
            questionId = (Long) rows.get(0).get("id");
            existingRegex = (String) rows.get(0).get("validation_regex");
        } else {
            boolean req = Boolean.TRUE.equals(field.get("required"));
            Object fId = field.get("id");
            String externalId = fId != null ? fId.toString() : null;

            Long inserted = insertReturningId(
                    "INSERT INTO gms_question (question_type, label, required, target_table, target_column, external_id, active, created_at, updated_at) " +
                            "VALUES (?, ?, ?, ?, ?, ?, true, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)",
                    questionType, label, req, TARGET_TABLE, TARGET_COLUMN, externalId
            );
            questionId = inserted != null ? inserted : 0L;
            created = true;
        }

        Object valObj = field.get("validation");
        String regex = null;
        if (valObj instanceof Map<?, ?> valMap && valMap.get("regex") != null) {
            regex = valMap.get("regex").toString();
        }

        if (regex != null && existingRegex == null) {
            jdbcTemplate.update(
                    "UPDATE gms_question SET validation_regex = ?, updated_at = NOW() WHERE id = ?",
                    regex, questionId
            );
        }

        return new QuestionResult(questionId, created);
    }

    private void createOptionsForNewQuestion(long questionId, String questionType, Map<String, Object> field) {
        if ("RADIO_YES_NO".equals(questionType)) {
            jdbcTemplate.update(
                    "INSERT INTO gms_question_option (question_id, option_label, option_value, display_order, active) " +
                            "VALUES (?, 'Yes', 'Yes', 1, true), (?, 'No', 'No', 2, true)",
                    questionId, questionId
            );
            return;
        }

        if ("SELECT_ONE".equals(questionType) || "SELECT_MULTI".equals(questionType)) {
            Object rawOpts = field.get("options");
            List<?> optionsList = null;
            if (rawOpts instanceof List<?> list) {
                optionsList = list;
            } else if (rawOpts instanceof Map<?, ?> map && map.get("choices") instanceof List<?> choices) {
                optionsList = choices;
            }

            if (optionsList != null) {
                for (int i = 0; i < optionsList.size(); i++) {
                    Object opt = optionsList.get(i);
                    String optionLabel = opt != null ? opt.toString().trim() : "";
                    if (optionLabel.isEmpty()) continue;
                    String optionValue = slugifyOptionValue(optionLabel);
                    jdbcTemplate.update(
                            "INSERT INTO gms_question_option (question_id, option_label, option_value, display_order, active) " +
                                    "VALUES (?, ?, ?, ?, true)",
                            questionId, optionLabel, optionValue, i + 1
                    );
                }
            }
        }
    }

    private void createPlacement(long roundPageId, long questionId, int displayOrder, Map<?, ?> validation, boolean isReviewerQuestion) {
        Object min = validation.get("min") != null ? validation.get("min") : validation.get("minLength");
        Object max = validation.get("max") != null ? validation.get("max") : validation.get("maxLength");
        String minValue = toBoundString(min);
        String maxValue = toBoundString(max);

        jdbcTemplate.update(
                "INSERT INTO gms_round_page_question " +
                        "(round_page_id, question_id, display_order, column_span, label_position, excluded, readonly, min_value, max_value, is_active, is_reviewer_question, created_at, updated_at) " +
                        "VALUES (?, ?, ?, ?, ?, false, false, ?, ?, true, ?, NOW(), NOW())",
                roundPageId, questionId, displayOrder, PLACEMENT_COLUMN_SPAN, PLACEMENT_LABEL_POSITION,
                minValue, maxValue, isReviewerQuestion
        );
    }
}
