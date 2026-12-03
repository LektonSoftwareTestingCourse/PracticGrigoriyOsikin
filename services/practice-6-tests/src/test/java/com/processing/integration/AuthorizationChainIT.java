package com.processing.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.ConnectionFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@Testcontainers
class AuthorizationChainIT {

    private static final Network NETWORK = Network.newNetwork();
    private static final String USER = "integration";
    private static final String PASSWORD = "integration";
    private static final BigDecimal AMOUNT = BigDecimal.valueOf(125);

    @Container
    static final PostgreSQLContainer<?> CARDS_DB = database("cards-db");

    @Container
    static final PostgreSQLContainer<?> AUTH_DB = database("auth-db");

    @Container
    static final PostgreSQLContainer<?> LOGGER_DB = database("logger-db");

    @Container
    static final GenericContainer<?> RABBIT = new GenericContainer<>("rabbitmq:3.13-management")
            .withNetwork(NETWORK).withNetworkAliases("rabbit")
            .withEnv("RABBITMQ_DEFAULT_USER", USER).withEnv("RABBITMQ_DEFAULT_PASS", PASSWORD)
            .withExposedPorts(5672).waitingFor(Wait.forLogMessage(".*Server startup complete.*\\n", 1));

    @Container
    static final GenericContainer<?> WIREMOCK = new GenericContainer<>("wiremock/wiremock:3.13.1")
            .withNetwork(NETWORK).withNetworkAliases("stubs").withExposedPorts(8080)
            .withCopyToContainer(Transferable.of("""
                    {"request":{"method":"GET","url":"/api/bin/400000"},
                     "response":{"status":200,"headers":{"Content-Type":"application/json"},
                                 "jsonBody":{"issuerId":"ISS001","bankName":"Test Bank","countryCode":"RU"}}}
                    """), "/home/wiremock/mappings/bin.json")
            .withCopyToContainer(Transferable.of("""
                    {"request":{"method":"POST","url":"/api/simulator/merchant/fee"},
                     "response":{"status":200,"headers":{"Content-Type":"application/json"},
                                 "jsonBody":{"acquirerFee":7}}}
                    """), "/home/wiremock/mappings/merchant.json")
            .waitingFor(Wait.forHttp("/__admin/mappings"));

    @Container
    static final GenericContainer<?> CARDS = withDatabase(service("card-management"), CARDS_DB, "cards-db")
            .dependsOn(CARDS_DB, RABBIT);

    @Container
    static final GenericContainer<?> AUTH = withDatabase(service("authorization"), AUTH_DB, "auth-db")
            .withEnv("CARD_MGMT_URL", "http://card-management:8080")
            .withEnv("BIN_LOOKUP_URL", "http://stubs:8080")
            .dependsOn(AUTH_DB, CARDS, WIREMOCK);

    @Container
    static final GenericContainer<?> LOGGER = withDatabase(service("transaction-logger"), LOGGER_DB, "logger-db")
            .withEnv("SPRING_AMQP_DESERIALIZATION_TRUST_ALL", "true")
            .dependsOn(LOGGER_DB, RABBIT);

    @Container
    static final GenericContainer<?> SWITCH = service("switch")
            .withEnv("AUTH_URL", "http://authorization:8080")
            .withEnv("LOGGER_URL", "http://transaction-logger:8080")
            .withEnv("MERCHANT_URL", "http://stubs:8080")
            .dependsOn(AUTH, LOGGER, RABBIT, WIREMOCK);

    private final HttpClient http = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(5)).build();
    private final ObjectMapper json = new ObjectMapper();

    @BeforeEach
    void cleanState() throws Exception {
        var factory = new ConnectionFactory();
        factory.setHost(RABBIT.getHost());
        factory.setPort(RABBIT.getMappedPort(5672));
        factory.setUsername(USER);
        factory.setPassword(PASSWORD);
        try (var connection = factory.newConnection(); var channel = connection.createChannel()) {
            channel.queuePurge("transaction-log");
            channel.queuePurge("transaction-log-dlq");
        }
        execute(LOGGER_DB, "TRUNCATE transactions RESTART IDENTITY CASCADE");
        execute(AUTH_DB, "TRUNCATE limit_usage RESTART IDENTITY CASCADE");
        execute(CARDS_DB, "TRUNCATE cards, reservations, reservation_rollbacks, outbox_event RESTART IDENTITY CASCADE");
        var cleanup = request(WIREMOCK, "/__admin/requests").DELETE().build();
        var response = http.send(cleanup, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
    }

    @Test
    void persistsApprovalAcrossServices() throws Exception {
        String pan = "400000" + digits(10);
        String stan = digits(6);
        Instant sentAt = Instant.now();
        String expiry = YearMonth.now().plusYears(2).format(DateTimeFormatter.ofPattern("MMyy"));
        execute(CARDS_DB, """
                INSERT INTO cards (id, pan, bin, cardholder_name, expiry_date, status, currency_code,
                                   daily_limit, monthly_limit, available_balance, issuer_id)
                VALUES (?, ?, '400000', 'TEST CARD', ?, 'ACTIVE', '643', 1000, 5000, 2000, 'ISS001')
                """, UUID.randomUUID(), pan, expiry);

        var response = post(SWITCH, "/api/internal/route", """
                {"mti":"0100","stan":"%s","pan":"%s","processingCode":"000000","amount":%s,"currencyCode":"643",
                 "transmissionDateTime":"%s","terminalId":"TERM0001","terminalType":"POS",
                 "merchantId":"MERCH0000000001","mcc":"5411","acquirerId":"ACQ001","issuerId":"ISS001"}
                """.formatted(stan, pan, AMOUNT, sentAt));

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        JsonNode approval = json.readTree(response.body());
        assertThat(approval.path("status").asText()).isEqualTo("APPROVED");
        assertThat(approval.path("responseCode").asText()).isEqualTo("00");
        String rrn = approval.path("rrn").asText();
        assertThat(rrn).matches("[0-9]{12}");

        await().atMost(5, SECONDS).pollInterval(100, MILLISECONDS).untilAsserted(() -> {
            var fees = selectNumbers(LOGGER_DB, """
                    SELECT acquiring_fee FROM transactions
                    WHERE rrn = ? AND stan = ? AND pan = ? AND status = 'APPROVED' AND amount = ?
                    """, rrn, stan, pan, AMOUNT);
            assertThat(fees).singleElement().satisfies(fee -> assertThat(fee).isEqualByComparingTo("7"));
        });
        var daily = selectNumbers(AUTH_DB, "SELECT daily_amount FROM limit_usage WHERE pan = ?", pan);
        var monthly = selectNumbers(AUTH_DB, "SELECT monthly_amount FROM limit_usage WHERE pan = ?", pan);
        assertThat(daily).singleElement().satisfies(amount -> assertThat(amount).isEqualByComparingTo(AMOUNT));
        assertThat(monthly).singleElement().satisfies(amount -> assertThat(amount).isEqualByComparingTo(AMOUNT));
        var reserves = selectNumbers(CARDS_DB, """
                SELECT reservation_amount FROM reservations WHERE rrn = ? AND pan = ? AND status = 'RESERVED'
                """, rrn, pan);
        assertThat(reserves).singleElement().satisfies(amount -> assertThat(amount).isEqualByComparingTo(AMOUNT));

        assertStubCalled("GET", "/api/bin/400000");
        assertStubCalled("POST", "/api/simulator/merchant/fee");
    }

    private void assertStubCalled(String method, String path) throws Exception {
        var result = post(WIREMOCK, "/__admin/requests/count",
                json.createObjectNode().put("method", method).put("url", path).toString());
        assertThat(result.statusCode()).as(result.body()).isEqualTo(200);
        assertThat(json.readTree(result.body()).path("count").asInt()).isEqualTo(1);
    }

    private HttpResponse<String> post(GenericContainer<?> service, String path, String body) throws Exception {
        var request = request(service, path).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private static HttpRequest.Builder request(GenericContainer<?> service, String path) {
        URI uri = URI.create("http://" + service.getHost() + ":" + service.getMappedPort(8080) + path);
        return HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(15));
    }

    private static PostgreSQLContainer<?> database(String alias) {
        return new PostgreSQLContainer<>("postgres:16-alpine").withNetwork(NETWORK).withNetworkAliases(alias)
                .withUsername(USER).withPassword(PASSWORD).withDatabaseName("integration");
    }

    private static GenericContainer<?> service(String name) {
        String jar = name + "-" + System.getProperty("service.version") + ".jar";
        Path path = Path.of("..", name, "target", jar).toAbsolutePath().normalize();
        return new GenericContainer<>("eclipse-temurin:21-jre")
                .withNetwork(NETWORK).withNetworkAliases(name).withExposedPorts(8080)
                .withCopyFileToContainer(MountableFile.forHostPath(path), "/app.jar")
                .withCommand("java", "-jar", "/app.jar")
                .withEnv("SERVER_PORT", "8080").withEnv("PORT", "8080")
                .withEnv("SPRING_RABBITMQ_HOST", "rabbit")
                .withEnv("SPRING_RABBITMQ_USERNAME", USER).withEnv("SPRING_RABBITMQ_PASSWORD", PASSWORD)
                .waitingFor(Wait.forHttp("/actuator/health").withStartupTimeout(Duration.ofMinutes(2)));
    }

    private static GenericContainer<?> withDatabase(
            GenericContainer<?> service, PostgreSQLContainer<?> db, String alias) {
        return service.withEnv("POSTGRES_HOST", alias).withEnv("POSTGRES_DB", db.getDatabaseName())
                .withEnv("POSTGRES_USER", db.getUsername()).withEnv("POSTGRES_PASSWORD", db.getPassword());
    }

    private static void execute(PostgreSQLContainer<?> db, String sql, Object... parameters) throws SQLException {
        try (var connection = DriverManager.getConnection(db.getJdbcUrl(), db.getUsername(), db.getPassword());
             var statement = connection.prepareStatement(sql)) {
            for (int index = 0; index < parameters.length; index++) {
                statement.setObject(index + 1, parameters[index]);
            }
            statement.executeUpdate();
        }
    }

    private static List<BigDecimal> selectNumbers(PostgreSQLContainer<?> db, String sql, Object... parameters)
            throws SQLException {
        try (var connection = DriverManager.getConnection(db.getJdbcUrl(), db.getUsername(), db.getPassword());
             var statement = connection.prepareStatement(sql)) {
            for (int index = 0; index < parameters.length; index++) {
                statement.setObject(index + 1, parameters[index]);
            }
            try (var rows = statement.executeQuery()) {
                List<BigDecimal> results = new ArrayList<>();
                while (rows.next()) {
                    results.add(rows.getBigDecimal(1));
                }
                return results;
            }
        }
    }

    private static String digits(int length) {
        long bound = (long) Math.pow(10, length);
        return String.format(Locale.ROOT, "%0" + length + "d", ThreadLocalRandom.current().nextLong(bound));
    }
}
