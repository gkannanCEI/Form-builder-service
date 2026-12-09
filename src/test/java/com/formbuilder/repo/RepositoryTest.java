package com.formbuilder.repo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.formbuilder.forms.entity.AccessCode;
import com.formbuilder.forms.entity.KnowledgeBase;
import com.formbuilder.forms.entity.Submission;
import com.formbuilder.forms.entity.User;
import com.formbuilder.forms.repo.AccessCodeRepository;
import com.formbuilder.forms.repo.KnowledgeBaseRepository;
import com.formbuilder.forms.repo.SubmissionRepository;
import com.formbuilder.forms.repo.UserRepository;
import com.formbuilder.grants.entity.Field;
import com.formbuilder.grants.entity.Form;
import com.formbuilder.grants.entity.GrantsUser;
import com.formbuilder.grants.entity.Section;
import com.formbuilder.grants.repo.FormRepository;
import com.formbuilder.grants.repo.GrantsUserRepository;
import com.formbuilder.grants.repo.SectionRepository;
import jakarta.persistence.EntityManagerFactory;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.hibernate.SessionFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest
@ActiveProfiles("test")
class RepositoryTest {

    private static final AtomicBoolean GRANTS_SCHEMA_READY = new AtomicBoolean(false);

    @Autowired
    @Qualifier("grantsEntityManagerFactory")
    private EntityManagerFactory grantsEmf;

    @Autowired
    @Qualifier("grantsTransactionManager")
    private PlatformTransactionManager grantsTm;

    @Autowired
    @Qualifier("formsTransactionManager")
    private PlatformTransactionManager formsTm;

    @Autowired
    private FormRepository formRepository;
    @Autowired
    private SectionRepository sectionRepository;
    @Autowired
    private GrantsUserRepository grantsUserRepository;
    @Autowired
    private SubmissionRepository submissionRepository;
    @Autowired
    private AccessCodeRepository accessCodeRepository;
    @Autowired
    private KnowledgeBaseRepository knowledgeBaseRepository;
    @Autowired
    private UserRepository userRepository;

    @BeforeEach
    void createGrantsSchema() {
        // grants-dpp is never auto-altered by the application; the test creates the mapped tables
        // in the in-memory database only.
        if (GRANTS_SCHEMA_READY.compareAndSet(false, true)) {
            grantsEmf.unwrap(SessionFactory.class).getSchemaManager().exportMappedObjects(true);
        }
    }

    @Test
    void persistsAndReloadsFormWithJsonStructureSectionsAndFields() {
        TransactionTemplate tx = new TransactionTemplate(grantsTm);

        Map<String, Object> structure = new HashMap<>();
        Map<String, Object> sectionJson = new HashMap<>();
        sectionJson.put("id", "s1");
        sectionJson.put("title", "Basics");
        List<Object> sectionsJson = new ArrayList<>();
        sectionsJson.add(sectionJson);
        structure.put("sections", sectionsJson);

        UUID formId = tx.execute(status -> {
            Form form = new Form();
            form.setTitle("Grant form");
            form.setDescription("A description");
            form.setStructure(structure);
            form.setCreatorId(42L);
            form.setValidationRules(new ArrayList<>(List.of(Map.of("id", "rule1"))));
            form.setOverrideCodes(new ArrayList<>(List.of(Map.of("code", "MANAGER123", "ruleId", "rule1"))));

            Section second = new Section();
            second.setTitle("Second");
            second.setSortOrder(1);
            form.addSection(second);

            Section first = new Section();
            first.setTitle("First");
            first.setSortOrder(0);
            first.setLogic(new HashMap<>(Map.of("dependsOnSection", "x", "condition", "all_valid")));
            form.addSection(first);

            Field f2 = new Field();
            f2.setLabel("Email");
            f2.setType("text");
            f2.setSortOrder(1);
            f2.setRequired(true);
            f2.setValidation(new HashMap<>(Map.of("regex", ".+@.+", "message", "bad")));
            first.addField(f2);

            Field f1 = new Field();
            f1.setLabel("Name");
            f1.setType("text");
            f1.setSortOrder(0);
            f1.setOptions(new HashMap<>(Map.of("choices", List.of("a", "b"))));
            first.addField(f1);

            return formRepository.save(form).getId();
        });
        assertThat(formId).isNotNull();

        tx.executeWithoutResult(status -> {
            Form loaded = formRepository.findById(formId).orElseThrow();
            assertThat(loaded.getTitle()).isEqualTo("Grant form");
            assertThat(loaded.getStatus()).isEqualTo("draft");
            assertThat(loaded.getScreenBuilderStatus()).isEqualTo("DISABLED");
            assertThat(loaded.getCreatorId()).isEqualTo(42L);
            assertThat(loaded.getCreatedAt()).isNotNull();

            List<?> loadedSections = (List<?>) loaded.getStructure().get("sections");
            assertThat(loadedSections).hasSize(1);
            assertThat(((Map<?, ?>) loadedSections.get(0)).get("title")).isEqualTo("Basics");
            assertThat(loaded.getValidationRules()).hasSize(1);
            assertThat(((Map<?, ?>) loaded.getOverrideCodes().get(0)).get("code")).isEqualTo("MANAGER123");

            List<Section> sections = sectionRepository.findByFormIdOrderBySortOrderAsc(formId);
            assertThat(sections).extracting(Section::getTitle).containsExactly("First", "Second");
            assertThat(sections.get(0).getLogic()).containsEntry("condition", "all_valid");

            List<Field> fields = sections.get(0).getFields();
            assertThat(fields).extracting(Field::getLabel).containsExactly("Name", "Email");
            assertThat(fields.get(1).getRequired()).isTrue();
            assertThat(fields.get(1).getValidation()).containsEntry("regex", ".+@.+");
            assertThat(fields.get(0).getOptions()).containsKey("choices");
            assertThat(fields.get(0).getIsSupplement()).isFalse();
        });

        // ON DELETE CASCADE semantics through the entity cascade
        tx.executeWithoutResult(status -> formRepository.deleteById(formId));
        tx.executeWithoutResult(status ->
                assertThat(sectionRepository.findByFormIdOrderBySortOrderAsc(formId)).isEmpty());
    }

    @Test
    void grantsUserMapsPasswordAndPasswordHash() {
        TransactionTemplate tx = new TransactionTemplate(grantsTm);
        String name = "user-" + UUID.randomUUID().toString().substring(0, 8);

        Long id = tx.execute(status -> {
            GrantsUser u = new GrantsUser();
            u.setUsername(name);
            u.setEmail(name + "@example.com");
            u.setPassword("plain-or-legacy");
            u.setPasswordHash("$2a$10$hash");
            return grantsUserRepository.save(u).getId();
        });
        assertThat(id).isNotNull();

        tx.executeWithoutResult(status -> {
            GrantsUser loaded = grantsUserRepository.findByUsername(name).orElseThrow();
            assertThat(loaded.getId()).isEqualTo(id);
            assertThat(loaded.getPassword()).isEqualTo("plain-or-legacy");
            assertThat(loaded.getPasswordHash()).isEqualTo("$2a$10$hash");
            assertThat(loaded.getRole()).isEqualTo("user");
            assertThat(loaded.getActive()).isTrue();
            assertThat(loaded.getCreatedAt()).isNotNull();
            assertThat(grantsUserRepository.findByEmail(name + "@example.com")).isPresent();
        });
    }

    @Test
    void persistsSubmissionWithJsonData() {
        TransactionTemplate tx = new TransactionTemplate(formsTm);
        UUID formId = UUID.randomUUID();

        UUID id = tx.execute(status -> {
            Submission s = new Submission();
            s.setFormId(formId);
            s.setUserId(7L);
            s.setData(new HashMap<>(Map.of("name", "Ann", "age", 30)));
            return submissionRepository.save(s).getId();
        });

        tx.executeWithoutResult(status -> {
            Submission loaded = submissionRepository.findById(id).orElseThrow();
            assertThat(loaded.getData()).containsEntry("name", "Ann");
            assertThat(loaded.getUserId()).isEqualTo(7L);
            assertThat(submissionRepository.findByFormId(formId)).hasSize(1);
            assertThat(submissionRepository.findByUserId(7L)).extracting(Submission::getId).contains(id);
        });
    }

    @Test
    void accessCodeCodeIsUniqueAndDefaultsToUnused() {
        TransactionTemplate tx = new TransactionTemplate(formsTm);
        String code = "CODE-" + UUID.randomUUID();
        UUID formId = UUID.randomUUID();

        tx.executeWithoutResult(status -> {
            AccessCode ac = new AccessCode();
            ac.setCode(code);
            ac.setFormId(formId);
            ac.setExpiresAt(Instant.now().plusSeconds(3600));
            accessCodeRepository.save(ac);
        });

        tx.executeWithoutResult(status -> {
            AccessCode loaded = accessCodeRepository.findByCode(code).orElseThrow();
            assertThat(loaded.getUsed()).isFalse();
            assertThat(loaded.getFormId()).isEqualTo(formId);
            assertThat(loaded.getExpiresAt()).isNotNull();
        });

        assertThatThrownBy(() -> tx.executeWithoutResult(status -> {
            AccessCode dup = new AccessCode();
            dup.setCode(code);
            dup.setFormId(formId);
            accessCodeRepository.saveAndFlush(dup);
        })).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void persistsKnowledgeBaseAndLegacyUser() {
        TransactionTemplate tx = new TransactionTemplate(formsTm);
        String name = "legacy-" + UUID.randomUUID().toString().substring(0, 8);

        tx.executeWithoutResult(status -> {
            KnowledgeBase kb = new KnowledgeBase();
            kb.setKey("policy");
            kb.setValue("Some long text");
            kb.setUserId(99L);
            knowledgeBaseRepository.save(kb);

            User u = new User();
            u.setUsername(name);
            u.setEmail(name + "@example.com");
            u.setPassword("secret");
            userRepository.save(u);
        });

        tx.executeWithoutResult(status -> {
            List<KnowledgeBase> kbs = knowledgeBaseRepository.findByUserId(99L);
            assertThat(kbs).isNotEmpty();
            assertThat(kbs.get(0).getType()).isEqualTo("manual");
            assertThat(kbs.get(0).getValue()).isEqualTo("Some long text");
            User loaded = userRepository.findByUsername(name).orElseThrow();
            assertThat(loaded.getRole()).isEqualTo("user");
        });
    }
}
