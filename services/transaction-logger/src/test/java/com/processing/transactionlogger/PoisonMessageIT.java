package com.processing.transactionlogger;

import com.processing.common.dto.transactionlogger.TransactionRequest;
import com.processing.common.dto.transactionlogger.TransactionStatus;
import com.processing.transactionlogger.config.RabbitMQConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.containers.wait.strategy.Wait;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class PoisonMessageIT {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @Container
    static final GenericContainer<?> RABBIT = new GenericContainer<>("rabbitmq:3.13-management")
            .withEnv("RABBITMQ_DEFAULT_USER", "integration").withEnv("RABBITMQ_DEFAULT_PASS", "integration")
            .withExposedPorts(5672).waitingFor(Wait.forLogMessage(".*Server startup complete.*\\n", 1));

    @DynamicPropertySource
    static void rabbitProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.rabbitmq.host", RABBIT::getHost);
        registry.add("spring.rabbitmq.port", () -> RABBIT.getMappedPort(5672));
        registry.add("spring.rabbitmq.username", () -> "integration");
        registry.add("spring.rabbitmq.password", () -> "integration");
    }

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private AmqpAdmin admin;

    @Autowired
    private RabbitTemplate rabbit;

    @BeforeEach
    void prepareTopologyAndClean() {
        var exchange = new DirectExchange(RabbitMQConfig.DLX_EXCHANGE);
        var queue = QueueBuilder.durable(RabbitMQConfig.DLQ_QUEUE).ttl(60_000).build();
        admin.declareExchange(exchange);
        admin.declareQueue(queue);
        admin.declareBinding(BindingBuilder.bind(queue).to(exchange).with(RabbitMQConfig.DLQ_ROUTING_KEY));
        admin.purgeQueue(RabbitMQConfig.QUEUE, false);
        admin.purgeQueue(RabbitMQConfig.DLQ_QUEUE, false);
        jdbc.execute("TRUNCATE transactions RESTART IDENTITY CASCADE");
    }

    @Test
    void deadLettersPoisonAndProcessesNextTransaction() {
        byte[] brokenJson = "{\"stan\":".getBytes(StandardCharsets.UTF_8);
        var properties = new MessageProperties();
        properties.setContentType(MessageProperties.CONTENT_TYPE_JSON);
        rabbit.send(RabbitMQConfig.EXCHANGE, RabbitMQConfig.ROUTING_KEY, new Message(brokenJson, properties));

        Message deadLetter = await().atMost(5, SECONDS).pollInterval(100, MILLISECONDS)
                .until(() -> rabbit.receive(RabbitMQConfig.DLQ_QUEUE), Objects::nonNull);
        assertThat(deadLetter.getBody()).isEqualTo(brokenJson);
        assertThat(deadLetter.getMessageProperties().getXDeathHeader()).singleElement().satisfies(death -> {
            assertThat(String.valueOf(death.get("reason"))).isEqualTo("rejected");
            assertThat(String.valueOf(death.get("queue"))).isEqualTo(RabbitMQConfig.QUEUE);
            assertThat(death.get("count")).isEqualTo(1L);
        });
        assertThat(admin.getQueueInfo(RabbitMQConfig.QUEUE)).isNotNull()
                .satisfies(queue -> assertThat(queue.getMessageCount()).isZero());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM transactions", Integer.class)).isZero();

        Instant now = Instant.now();
        var valid = new TransactionRequest(UUID.randomUUID(), "0100", digits(6), digits(12),
                "400000" + digits(10), "000000", BigDecimal.valueOf(100), "643", "TERM0001",
                "POS", "MERCH0000000001", "5411", "ACQ001", "ISS001", null,
                TransactionStatus.APPROVED, null, "TEST01", 0, now, now);
        rabbit.convertAndSend(RabbitMQConfig.EXCHANGE, RabbitMQConfig.ROUTING_KEY, valid);

        await().atMost(5, SECONDS).pollInterval(100, MILLISECONDS).untilAsserted(() ->
                assertThat(jdbc.queryForList("SELECT rrn FROM transactions WHERE id = ?", String.class, valid.id()))
                        .containsExactly(valid.rrn()));
    }

    private static String digits(int length) {
        long bound = (long) Math.pow(10, length);
        return String.format(Locale.ROOT, "%0" + length + "d", ThreadLocalRandom.current().nextLong(bound));
    }
}
