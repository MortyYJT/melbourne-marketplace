package com.melbournemarketplace.compat;

import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(classes = DatabaseCompatibilityIT.DatabaseApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Testcontainers(disabledWithoutDocker = true)
class DatabaseCompatibilityIT {
    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17");

    @DynamicPropertySource
    static void datasource(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        properties.add("spring.datasource.username", POSTGRES::getUsername);
        properties.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired AccountMapper accounts;
    @Autowired JdbcTemplate jdbc;

    @Test
    void flywayMigrationAndMybatisCrudUseTheSamePostgresDatabase() {
        Account account = new Account();
        account.setId(1L);
        account.setEmail("compat@example.test");
        assertThat(accounts.insert(account)).isEqualTo(1);
        assertThat(accounts.selectById(1L).getEmail()).isEqualTo("compat@example.test");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM flyway_schema_history WHERE success", Integer.class))
                .isEqualTo(1);
        account.setEmail("updated@example.test");
        assertThat(accounts.updateById(account)).isEqualTo(1);
        assertThat(accounts.selectById(1L).getEmail()).isEqualTo("updated@example.test");
        assertThat(accounts.deleteById(1L)).isEqualTo(1);
        System.out.println("COMPAT PASS: Flyway migration + MyBatis-Plus insert/select/update/delete on PostgreSQL 17");
    }

    @SpringBootConfiguration
    @EnableAutoConfiguration
    @MapperScan(basePackageClasses = AccountMapper.class)
    static class DatabaseApp { }

    interface AccountMapper extends BaseMapper<Account> { }

    @TableName("compat_account")
    public static class Account {
        @TableId private Long id;
        private String email;
        public Long getId() { return id; }
        public void setId(Long id) { this.id = id; }
        public String getEmail() { return email; }
        public void setEmail(String email) { this.email = email; }
    }
}
