package com.melbournemarketplace.search;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;

@Configuration(proxyBeanMethods = false)
@Profile("pg-baseline")
class PgBaselineConfiguration {
    @Bean
    DataSource baselineDataSource(
            @Value("${marketplace.baseline.url}") String url,
            @Value("${marketplace.baseline.username}") String username,
            @Value("${marketplace.baseline.password}") String password) {
        return new DriverManagerDataSource(url, username, password);
    }

    @Bean
    NamedParameterJdbcTemplate baselineJdbc(DataSource baselineDataSource) {
        return new NamedParameterJdbcTemplate(baselineDataSource);
    }

    @Bean
    TransactionTemplate baselineTransaction(DataSource baselineDataSource) {
        var manager = new DataSourceTransactionManager(baselineDataSource);
        manager.setEnforceReadOnly(true);
        var transaction = new TransactionTemplate(manager);
        transaction.setReadOnly(true);
        return transaction;
    }
}
