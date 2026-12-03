package com.processing.cardmanagement.repositories;

import com.processing.cardmanagement.exceptions.PanCollisionException;
import com.processing.cardmanagement.mappers.CardExpiryDateMapper;
import com.processing.cardmanagement.mappers.CardPersistenceMapperImpl;
import com.processing.cardmanagement.models.Card;
import com.processing.cardmanagement.models.CardStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.YearMonth;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({CardRepositoryPersistenceAdapter.class, CardExpiryDateMapper.class, CardPersistenceMapperImpl.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Testcontainers
class CardRepositoryIT {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @Autowired
    private CardRepository repository;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private TransactionTemplate transactions;

    @BeforeEach
    void cleanDatabase() {
        jdbc.execute("TRUNCATE cards RESTART IDENTITY CASCADE");
    }

    @Test
    void roundTripsAllCardFields() {
        Card card = newCard(uniquePan(), CardStatus.ACTIVE);

        transactions.executeWithoutResult(status -> repository.create(card));

        var foundCard = transactions.execute(status -> repository.findByPan(card.pan()));
        assertThat(foundCard)
                .hasValueSatisfying(found -> assertThat(found).usingRecursiveComparison()
                        .withComparatorForType(BigDecimal::compareTo, BigDecimal.class)
                        .isEqualTo(card));
    }

    @Test
    void rejectsDuplicateActivePan() {
        String pan = uniquePan();
        Card original = newCard(pan, CardStatus.ACTIVE);
        transactions.executeWithoutResult(status -> repository.create(original));

        assertThatThrownBy(() -> transactions.executeWithoutResult(
                status -> repository.create(newCard(pan, CardStatus.ACTIVE))))
                .isInstanceOf(PanCollisionException.class);

        UUID persistedId = transactions.execute(status -> repository.findByPan(pan).orElseThrow().id());
        assertThat(persistedId).isEqualTo(original.id());
    }

    @Test
    void reusesPanOfDeletedCard() {
        String pan = uniquePan();
        transactions.executeWithoutResult(status -> repository.create(newCard(pan, CardStatus.DELETED)));
        Card replacement = newCard(pan, CardStatus.ACTIVE);

        transactions.executeWithoutResult(status -> repository.create(replacement));

        transactions.executeWithoutResult(status -> {
            assertThat(repository.findByPan(pan)).hasValueSatisfying(
                    found -> assertThat(found.id()).isEqualTo(replacement.id()));
            assertThat(jdbc.queryForList("SELECT status FROM cards WHERE pan = ?", String.class, pan))
                    .containsExactlyInAnyOrder("ACTIVE", "DELETED");
        });
    }

    private static Card newCard(String pan, CardStatus status) {
        return new Card(UUID.randomUUID(), pan, "400000", "TEST CARD", YearMonth.of(2035, 8),
                status, "643", BigDecimal.valueOf(1000), BigDecimal.valueOf(5000),
                BigDecimal.valueOf(1200), "ISS001", Instant.parse("2026-01-01T12:00:00Z"));
    }

    private static String uniquePan() {
        return String.format(Locale.ROOT, "400000%010d", ThreadLocalRandom.current().nextLong(10_000_000_000L));
    }
}
