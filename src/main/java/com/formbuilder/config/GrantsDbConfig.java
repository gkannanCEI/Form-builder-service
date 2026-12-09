package com.formbuilder.config;

import com.zaxxer.hikari.HikariDataSource;
import jakarta.persistence.EntityManagerFactory;
import java.util.HashMap;
import java.util.Map;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.jdbc.DataSourceProperties;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * Secondary connection: <code>grants-dpp</code>, shared with another application. It holds the
 * externally owned <code>users</code> table plus this application's forms/sections/fields tables.
 * <p>
 * PostgreSQL has no cross-database foreign keys or joins: relations between entities of this
 * datasource and those of <code>forms_db</code> must be resolved with two separate queries.
 * <p>
 * The schema of this database is never altered by default (<code>app.jpa.grants.ddl-auto=none</code>).
 */
@Configuration
@EnableJpaRepositories(
        basePackages = "com.formbuilder.grants.repo",
        entityManagerFactoryRef = "grantsEntityManagerFactory",
        transactionManagerRef = "grantsTransactionManager")
public class GrantsDbConfig {

    public static final String ENTITY_PACKAGE = "com.formbuilder.grants.entity";

    @Bean
    @ConfigurationProperties("app.datasource.grants")
    public DataSourceProperties grantsDataSourceProperties() {
        return new DataSourceProperties();
    }

    @Bean
    public DataSource grantsDataSource(@Qualifier("grantsDataSourceProperties") DataSourceProperties props) {
        HikariDataSource ds = props.initializeDataSourceBuilder().type(HikariDataSource.class).build();
        ds.setPoolName("grants-db-pool");
        if (props.determineUrl() != null && props.determineUrl().startsWith("jdbc:postgresql")) {
            // Lets string-typed properties bind to PostgreSQL enum columns created by Sequelize.
            ds.addDataSourceProperty("stringtype", "unspecified");
        }
        return ds;
    }

    @Bean
    public LocalContainerEntityManagerFactoryBean grantsEntityManagerFactory(
            @Qualifier("grantsDataSource") DataSource dataSource,
            @Value("${app.jpa.grants.ddl-auto:none}") String ddlAuto,
            @Value("${app.jpa.show-sql:false}") boolean showSql) {

        HibernateJpaVendorAdapter adapter = new HibernateJpaVendorAdapter();
        adapter.setShowSql(showSql);

        LocalContainerEntityManagerFactoryBean emf = new LocalContainerEntityManagerFactoryBean();
        emf.setDataSource(dataSource);
        emf.setPackagesToScan(ENTITY_PACKAGE);
        emf.setPersistenceUnitName("grants");
        emf.setJpaVendorAdapter(adapter);

        Map<String, Object> props = new HashMap<>();
        props.put("hibernate.hbm2ddl.auto", ddlAuto);
        props.put("hibernate.globally_quoted_identifiers", "true");
        emf.setJpaPropertyMap(props);
        return emf;
    }

    @Bean
    public PlatformTransactionManager grantsTransactionManager(
            @Qualifier("grantsEntityManagerFactory") EntityManagerFactory emf) {
        return new JpaTransactionManager(emf);
    }
}
