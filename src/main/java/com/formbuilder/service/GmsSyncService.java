package com.formbuilder.service;

import com.formbuilder.grants.entity.Form;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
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
        long formId = form.getId();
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

        // round_page_id -> (question_id -> existing placement ids not yet matched to a field in this sync)
        Map<Long, Map<Long, Deque<Long>>> unclaimedPlacements = new HashMap<>();
        // (round_page_id, question_id) pairs already placed during this sync — a question may
        // appear at most once per round page even if the form structure repeats it.
        Map<Long, Set<Long>> questionsPlacedThisSync = new HashMap<>();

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

            long roundPageId = findOrCreateRoundPage(pageRes.pageId(), programRoundId, formId);
            Map<Long, Deque<Long>> existingPlacements =
                    unclaimedPlacements.computeIfAbsent(roundPageId, this::loadPlacementsByQuestion);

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

                    Set<Long> placedForRoundPage =
                            questionsPlacedThisSync.computeIfAbsent(roundPageId, k -> new HashSet<>());
                    if (!placedForRoundPage.add(qRes.questionId())) {
                        continue; // duplicate occurrence of the same question in this form
                    }

                    Object valObj = field.get("validation");
                    Map<?, ?> validation = valObj instanceof Map<?, ?> valMap ? valMap : Map.of();
                    boolean isSupplement = Boolean.TRUE.equals(field.get("isSupplement"));

                    Long existingId = pollExistingPlacement(existingPlacements, qRes.questionId());
                    if (existingId != null) {
                        updatePlacement(existingId, (i + 1) * 10, validation, isSupplement, requiredLevelOf(field));
                    } else {
                        createPlacement(roundPageId, qRes.questionId(), (i + 1) * 10, validation, isSupplement, requiredLevelOf(field));
                        placementsCreated++;
                    }
                }
            }
        }

        // Placements whose field is no longer in the form (or surplus duplicates from earlier
        // publishes) are hidden rather than deleted, so rules and layouts attached to them stay intact.
        for (Map<Long, Deque<Long>> leftovers : unclaimedPlacements.values()) {
            for (Deque<Long> ids : leftovers.values()) {
                for (Long id : ids) {
                    jdbcTemplate.update(
                            "UPDATE gms_round_page_question SET excluded = true, updated_at = NOW() WHERE id = ? AND (excluded IS NULL OR excluded = false)",
                            id
                    );
                }
            }
        }

        return new GmsSyncSummary(pagesCreated, pagesReused, questionsCreated, questionsReused, placementsCreated, warnings);
    }

    /**
     * Required level of a form field: 0 optional, 1 required to save the page, 2 custom validation
     * checked at submission. Falls back to the legacy boolean {@code required} flag.
     */
    public static int requiredLevelOf(Map<String, Object> field) {
        Object raw = field.get("requiredLevel");
        if (raw instanceof Number n && n.intValue() >= 0 && n.intValue() <= 2) {
            return n.intValue();
        }
        if (raw instanceof String s && s.trim().matches("[012]")) {
            return Integer.parseInt(s.trim());
        }
        return Boolean.TRUE.equals(field.get("required")) ? 1 : 0;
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

    /**
     * Finds or creates a gms_round_page mapping.
     *
     * For the template (programRoundId == null) the lookup is keyed by
     * (program_round_id IS NULL, form_id, page_id) so each form gets its own
     * mapping row even when two forms share the same page path.
     */
    private long findOrCreateRoundPage(long pageId, Long programRoundId, long formId) {
        List<Long> rows;
        if (programRoundId == null) {
            rows = jdbcTemplate.query(
                    "SELECT id FROM gms_round_page WHERE program_round_id IS NULL AND form_id = ? AND page_id = ? LIMIT 1",
                    (rs, rowNum) -> rs.getLong("id"),
                    formId, pageId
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

        if (programRoundId == null) {
            Long insertedId = insertReturningId(
                    "INSERT INTO gms_round_page (program_round_id, round_id, page_id, form_id, display_order, active) " +
                            "VALUES (NULL, NULL, ?, ?, 0, true)",
                    pageId, formId
            );
            return insertedId != null ? insertedId : 0L;
        } else {
            Long insertedId = insertReturningId(
                    "INSERT INTO gms_round_page (program_round_id, round_id, page_id, form_id, display_order, active) " +
                            "VALUES (?, ?, ?, ?, 0, true)",
                    programRoundId, programRoundId, pageId, formId
            );
            return insertedId != null ? insertedId : 0L;
        }
    }

    private record QuestionResult(long questionId, boolean created) {}

    private QuestionResult findOrCreateQuestion(Map<String, Object> field, String questionType) {
        Object rawLabel = field.get("label");
        String label = rawLabel != null ? rawLabel.toString() : "Untitled Field";
        Object fId = field.get("id");
        String externalId = fId != null ? fId.toString() : null;

        // Prefer the field's own id: repeated publishes of the same form must resolve to the
        // same gms_question row. Matching by (label, type) alone let two questions that merely
        // share a label collapse into separate rows (and let identical labels create duplicates).
        List<Map<String, Object>> rows = Collections.emptyList();
        if (externalId != null && !externalId.isBlank()) {
            rows = jdbcTemplate.query(
                    "SELECT id, validation_regex FROM gms_question WHERE external_id = ? AND active = true ORDER BY id ASC LIMIT 1",
                    (rs, rowNum) -> {
                        Map<String, Object> m = new HashMap<>();
                        m.put("id", rs.getLong("id"));
                        m.put("validation_regex", rs.getString("validation_regex"));
                        return m;
                    },
                    externalId
            );
        }
        if (rows.isEmpty()) {
            rows = jdbcTemplate.query(
                    "SELECT id, validation_regex FROM gms_question WHERE label = ? AND question_type = ? AND active = true ORDER BY id ASC LIMIT 1",
                    (rs, rowNum) -> {
                        Map<String, Object> m = new HashMap<>();
                        m.put("id", rs.getLong("id"));
                        m.put("validation_regex", rs.getString("validation_regex"));
                        return m;
                    },
                    label, questionType
            );
        }

        long questionId;
        String existingRegex = null;
        boolean created = false;

        if (!rows.isEmpty()) {
            questionId = (Long) rows.get(0).get("id");
            existingRegex = (String) rows.get(0).get("validation_regex");
            // Backfill the external id so later publishes match this row by id instead of label.
            if (externalId != null && !externalId.isBlank()) {
                jdbcTemplate.update(
                        "UPDATE gms_question SET external_id = ?, updated_at = NOW() WHERE id = ? AND external_id IS NULL",
                        externalId, questionId
                );
            }
        } else {
            Long inserted = insertReturningId(
                    "INSERT INTO gms_question (question_type, label, required, required_level, target_table, target_column, external_id, active, created_at, updated_at) " +
                            "VALUES (?, ?, ?, ?, ?, ?, ?, true, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)",
                    questionType, label, requiredLevelOf(field) == 1, requiredLevelOf(field) == 0 ? null : requiredLevelOf(field),
                    TARGET_TABLE, TARGET_COLUMN, externalId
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

    /** Every placement already on a round-page (hidden ones included), oldest first, grouped by question. */
    private Map<Long, Deque<Long>> loadPlacementsByQuestion(long roundPageId) {
        Map<Long, Deque<Long>> byQuestion = new HashMap<>();
        jdbcTemplate.query(
                "SELECT id, question_id FROM gms_round_page_question WHERE round_page_id = ? ORDER BY id ASC",
                (rs, rowNum) -> {
                    byQuestion.computeIfAbsent(rs.getLong("question_id"), k -> new ArrayDeque<>()).add(rs.getLong("id"));
                    return null;
                },
                roundPageId
        );
        return byQuestion;
    }

    private static Long pollExistingPlacement(Map<Long, Deque<Long>> existing, long questionId) {
        Deque<Long> ids = existing.get(questionId);
        return ids == null ? null : ids.pollFirst();
    }

    /** Refreshes only what a publish can change on an existing placement; layout and rule data are untouched. */
    private void updatePlacement(long placementId, int displayOrder, Map<?, ?> validation, boolean isReviewerQuestion, int requiredLevel) {
        Object min = validation.get("min") != null ? validation.get("min") : validation.get("minLength");
        Object max = validation.get("max") != null ? validation.get("max") : validation.get("maxLength");

        jdbcTemplate.update(
                "UPDATE gms_round_page_question SET display_order = ?, min_value = ?, max_value = ?, " +
                        "is_reviewer_question = ?, required_level_override = ?, excluded = false, is_active = true, updated_at = NOW() " +
                        "WHERE id = ? AND (display_order IS DISTINCT FROM ? OR min_value IS DISTINCT FROM ? " +
                        "OR max_value IS DISTINCT FROM ? OR is_reviewer_question IS DISTINCT FROM ? OR required_level_override IS DISTINCT FROM ? " +
                        "OR excluded IS DISTINCT FROM false OR is_active IS DISTINCT FROM true)",
                displayOrder, toBoundString(min), toBoundString(max), isReviewerQuestion, requiredLevel, placementId,
                displayOrder, toBoundString(min), toBoundString(max), isReviewerQuestion, requiredLevel
        );
    }

    private void createPlacement(long roundPageId, long questionId, int displayOrder, Map<?, ?> validation, boolean isReviewerQuestion, int requiredLevel) {
        Object min = validation.get("min") != null ? validation.get("min") : validation.get("minLength");
        Object max = validation.get("max") != null ? validation.get("max") : validation.get("maxLength");
        String minValue = toBoundString(min);
        String maxValue = toBoundString(max);

        jdbcTemplate.update(
                "INSERT INTO gms_round_page_question " +
                        "(round_page_id, question_id, display_order, column_span, label_position, excluded, readonly, min_value, max_value, is_active, is_reviewer_question, required_level_override, created_at, updated_at) " +
                        "VALUES (?, ?, ?, ?, ?, false, false, ?, ?, true, ?, ?, NOW(), NOW())",
                roundPageId, questionId, displayOrder, PLACEMENT_COLUMN_SPAN, PLACEMENT_LABEL_POSITION,
                minValue, maxValue, isReviewerQuestion, requiredLevel
        );
    }
}
