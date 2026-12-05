package com.processing.authorization.repositories;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Locale;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;

@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Testcontainers
class LimitUsageRepositoryIT {

    private static final LocalDate DATE = LocalDate.of(2026, 1, 15);

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @Autowired
    private LimitUsageRepository repository;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private TransactionTemplate transactions;

    private String pan;

    @BeforeEach
    void cleanDatabase() {
        jdbc.execute("TRUNCATE limit_usage RESTART IDENTITY CASCADE");
        pan = String.format(Locale.ROOT, "400000%010d", ThreadLocalRandom.current().nextLong(10_000_000_000L));
    }

    @Test
    void insertsFirstUsage() {
        assertThat(upsert(40)).isEqualTo(1);

        assertUsage(40);
    }

    @Test
    void accumulatesOnConflictUpToDailyLimit() {
        assertThat(upsert(40)).isEqualTo(1);

        assertThat(upsert(60)).isEqualTo(1);

        assertUsage(100);
    }

    @Test
    void rejectsDailyLimitExcessWithoutChangingUsage() {
        assertThat(upsert(40)).isEqualTo(1);

        assertThat(upsert(61)).isZero();

        assertUsage(40);
    }

    private int upsert(int amount) {
        return transactions.execute(status -> repository.upsertLimitUsage(pan, DATE, BigDecimal.valueOf(amount),
                BigDecimal.valueOf(100), BigDecimal.valueOf(500)));
    }

    private void assertUsage(int amount) {
        transactions.executeWithoutResult(status -> assertThat(repository.findAll()).singleElement()
                .satisfies(usage -> {
                    assertThat(usage.getPan()).isEqualTo(pan);
                    assertThat(usage.getUsageDate()).isEqualTo(DATE);
                    assertThat(usage.getDailyAmount()).isEqualByComparingTo(BigDecimal.valueOf(amount));
                    assertThat(usage.getMonthlyAmount()).isEqualByComparingTo(BigDecimal.valueOf(amount));
                }));
    }
}
