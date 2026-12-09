package com.formbuilder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.persistence.EntityManagerFactory;
import java.util.Map;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ApplicationSmokeTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    @Qualifier("formsDataSource")
    private DataSource formsDataSource;

    @Autowired
    @Qualifier("grantsDataSource")
    private DataSource grantsDataSource;

    @Autowired
    @Qualifier("formsEntityManagerFactory")
    private EntityManagerFactory formsEmf;

    @Autowired
    @Qualifier("grantsEntityManagerFactory")
    private EntityManagerFactory grantsEmf;

    @Test
    void contextBootsWithTwoDistinctDataSources() {
        assertThat(formsDataSource).isNotNull();
        assertThat(grantsDataSource).isNotNull();
        assertThat(formsDataSource).isNotSameAs(grantsDataSource);
    }

    @Test
    void schemaAutoUpdateAppliesOnlyToFormsDb() {
        Map<String, Object> forms = formsEmf.getProperties();
        Map<String, Object> grants = grantsEmf.getProperties();
        assertThat(forms.get("hibernate.hbm2ddl.auto")).isEqualTo("update");
        assertThat(grants.get("hibernate.hbm2ddl.auto")).isEqualTo("none");
    }

    @Test
    void rootReturnsServerRunning() throws Exception {
        mockMvc.perform(get("/"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.message").value("Server is running"));
    }

    @Test
    void apiTestReportsDatabaseConnections() throws Exception {
        mockMvc.perform(get("/api/test"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.message").value(
                        "Database connections (forms_db and grants-dpp) have been established successfully."));
    }

    @Test
    void unknownRouteReturnsJsonError() throws Exception {
        mockMvc.perform(get("/api/does-not-exist"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.success").value(false));
    }
}
