package com.melbournemarketplace.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.melbournemarketplace.app.mybatis.UuidTypeHandler;
import java.util.UUID;
import javax.sql.DataSource;
import org.apache.ibatis.session.SqlSessionFactory;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.transaction.PlatformTransactionManager;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ApplicationBoundaryTests extends AppInfrastructure {
    @Autowired ApplicationContext context;
    @Autowired JdbcTemplate jdbc;

    @Test
    void oneApplicationOwnsTheDatabaseAndSecurityBoundary() {
        assertThat(context.getBeansOfType(DataSource.class)).hasSize(1);
        assertThat(context.getBeansOfType(PlatformTransactionManager.class)).hasSize(1);
        assertThat(context.getBeansOfType(SecurityFilterChain.class)).hasSize(1);
        assertThat(context.getBeansOfType(Flyway.class)).hasSize(1);
        assertThat(context.getBeansOfType(SqlSessionFactory.class)).hasSize(1);
        var configuration = context.getBean(SqlSessionFactory.class).getConfiguration();
        assertThat(configuration).isInstanceOf(MybatisConfiguration.class);
        assertThat(configuration.getTypeHandlerRegistry().getTypeHandler(UUID.class)).isInstanceOf(UuidTypeHandler.class);
        assertThat(configuration.getEnvironment().getDataSource()).isSameAs(context.getBean(DataSource.class));
        assertThat(jdbc.queryForObject("SHOW transaction_isolation", String.class)).isEqualTo("read committed");
        assertThat(jdbc.queryForList("""
                SELECT tablename FROM pg_tables WHERE schemaname = current_schema()
                """, String.class)).contains("users", "suburbs", "flyway_schema_history")
                .doesNotContain("tradable_listings", "simulated_payments", "simulated_refunds");
        var flyway = context.getBean(Flyway.class);
        assertThat(flyway.migrate().migrationsExecuted).isZero();
    }
}
