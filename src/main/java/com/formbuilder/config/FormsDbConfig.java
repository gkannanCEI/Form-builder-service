package com.formbuilder.config;

import com.zaxxer.hikari.HikariDataSource;
import jakarta.persistence.EntityManagerFactory;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.jdbc.DataSourceProperties;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * Primary connection: <code>forms_db</code> (Submissions, AccessCodes, KnowledgeBases, legacy Users).
 * Schema is kept in sync with the entities (Sequelize <code>sync({alter:true})</code> equivalent)
 * through <code>hibernate.hbm2ddl.auto=update</code>.
 */
@Configuration
@EnableJpaRepositories(
        basePackages = "com.formbuilder.forms.repo",
        entityManagerFactoryRef = "formsEntityManagerFactory",
        transactionManagerRef = "formsTransactionManager")
public class FormsDbConfig {

    private static final Logger log = LoggerFactory.getLogger(FormsDbConfig.class);

    public static final String ENTITY_PACKAGE = "com.formbuilder.forms.entity";

    @Bean
    @Primary
    @ConfigurationProperties("app.datasource.forms")
    public DataSourceProperties formsDataSourceProperties() {
        return new DataSourceProperties();
    }

    @Bean
    @Primary
    public DataSource formsDataSource(@Qualifier("formsDataSourceProperties") DataSourceProperties props) {
        HikariDataSource ds = props.initializeDataSourceBuilder().type(HikariDataSource.class).build();
        ds.setPoolName("forms-db-pool");
        if (props.determineUrl() != null && props.determineUrl().startsWith("jdbc:postgresql")) {
            // Lets string-typed properties bind to PostgreSQL enum columns created by Sequelize.
            ds.addDataSourceProperty("stringtype", "unspecified");
        }
        return ds;
    }

    @Bean
    @Primary
    public LocalContainerEntityManagerFactoryBean formsEntityManagerFactory(
            @Qualifier("formsDataSource") DataSource dataSource,
            @Value("${app.jpa.forms.ddl-auto:update}") String ddlAuto,
            @Value("${app.jpa.show-sql:false}") boolean showSql) {

        if ("update".equalsIgnoreCase(ddlAuto)) {
            // One-time guarded migration: userId columns changed from UUID to BIGINT
            // (to reference grants-dpp.users.id). Postgres cannot cast uuid -> bigint, so the
            // columns are dropped and recreated by the schema update. No-op once the type matches.
            JdbcTemplate jdbc = new JdbcTemplate(dataSource);
            dropColumnIfWrongType(jdbc, "Submissions", "userId", "uuid");
            dropColumnIfWrongType(jdbc, "KnowledgeBases", "userId", "uuid");
        }

        HibernateJpaVendorAdapter adapter = new HibernateJpaVendorAdapter();
        adapter.setShowSql(showSql);

        LocalContainerEntityManagerFactoryBean emf = new LocalContainerEntityManagerFactoryBean();
        emf.setDataSource(dataSource);
        emf.setPackagesToScan(ENTITY_PACKAGE);
        emf.setPersistenceUnitName("forms");
        emf.setJpaVendorAdapter(adapter);

        Map<String, Object> props = new HashMap<>();
        props.put("hibernate.hbm2ddl.auto", ddlAuto);
        // Sequelize created case-sensitive (quoted) table/column names such as "Submissions"."userId".
        props.put("hibernate.globally_quoted_identifiers", "true");
        emf.setJpaPropertyMap(props);
        return emf;
    }

    @Bean
    @Primary
    public PlatformTransactionManager formsTransactionManager(
            @Qualifier("formsEntityManagerFactory") EntityManagerFactory emf) {
        return new JpaTransactionManager(emf);
    }

    /**
     * Drops a column if it currently exists with an incompatible data type so the subsequent
     * schema update can recreate it with the new type. Silent no-op once the type matches.
     */
    static void dropColumnIfWrongType(JdbcTemplate jdbc, String tableName, String columnName,
                                      String incompatibleType) {
        List<String> rows = jdbc.queryForList(
                "SELECT data_type FROM information_schema.columns WHERE table_name = ? AND column_name = ?",
                String.class, tableName, columnName);
        if (rows.isEmpty()) {
            return; // Column/table doesn't exist yet - schema update will create it fresh.
        }
        if (incompatibleType.equalsIgnoreCase(rows.get(0))) {
            log.info("Migrating {}.{}: dropping incompatible {} column before recreation as BIGINT",
                    tableName, columnName, incompatibleType);
            jdbc.execute("ALTER TABLE \"" + tableName + "\" DROP COLUMN \"" + columnName + "\"");
        }
    }
}
