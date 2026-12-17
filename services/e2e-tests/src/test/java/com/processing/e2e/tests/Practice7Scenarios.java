package com.processing.e2e.tests;

import io.restassured.config.HttpClientConfig;
import io.restassured.config.RestAssuredConfig;
import io.restassured.http.ContentType;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import org.awaitility.core.ConditionTimeoutException;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;
import org.testng.asserts.SoftAssert;

import java.math.BigDecimal;
import java.io.IOException;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertNotNull;


public class Practice7Scenarios {

    private static final String CARDS = "/api/cards";
    private static final String GATEWAY = "http://localhost:" + env("GATEWAY_PORT", "8080");
    private static final String BIN_LOOKUP = "http://localhost:" + env("BIN_LOOKUP_PORT", "8096");
    private static final String DATABASE = "jdbc:postgresql://localhost:"
            + env("DB_PORT", "5432") + "/" + env("DB_NAME", "smp_db");
    private static final RestAssuredConfig HTTP = RestAssuredConfig.config().httpClient(
            HttpClientConfig.httpClientConfig().setParam("http.connection.timeout", 2000)
                    .setParam("http.socket.timeout", 10000));
    private static final RestAssuredConfig BIN_HEALTH_HTTP = RestAssuredConfig.config().httpClient(
            HttpClientConfig.httpClientConfig().setParam("http.connection.timeout", 1000)
                    .setParam("http.socket.timeout", 1000));

    @BeforeClass
    public void waitForGateway() {
        await().atMost(Duration.ofSeconds(90)).pollInterval(Duration.ofSeconds(1)).ignoreExceptions()
                .until(() -> gateway().get("/health").statusCode() == 200);
    }

    @Test(description = "SC-001: successful purchase")
    public void purchase() throws SQLException {
        verifyPurchase("SC-001");
    }

    @Test(description = "SC-002: insufficient funds")
    public void insufficientFunds() throws SQLException {
        verifyDecline("SC-002", 1000, 5000, "51");
    }

    @Test(description = "SC-003: daily limit exceeded")
    public void dailyLimitExceeded() throws SQLException {
        verifyDecline("SC-003", 10000, 1000, "61");
    }

    @Test(description = "SC-004: repeated rollback of the same reservation")
    public void rollback() throws SQLException {
        String pan = createCard(10000, 50000);
        Purchase purchase = new Purchase(pan, 1500);
        Response response = authorize(purchase);
        SoftAssert checks = new SoftAssert();
        checkAuthorization(checks, purchase, response, "00");
        String rrn = response.jsonPath().getString("rrn");
        assertNotNull(rrn, "Purchase RRN is required for rollback");
        checkBalance(checks, pan, 8500);
        Map<String, Object> body = Map.of("pan", pan, "rrn", rrn, "amount", 1500);

        Response first = gateway().body(body).post(CARDS + "/{pan}/rollback", pan);
        System.out.println("SC-004 first rollback: " + first.statusCode() + " " + first.asString());
        checks.assertEquals(first.statusCode(), 200, "Response: first rollback");
        checkBalance(checks, pan, 10000);

        Response repeat = gateway().body(body).post(CARDS + "/{pan}/rollback", pan);
        System.out.println("SC-004 repeated rollback: " + repeat.statusCode() + " " + repeat.asString());
        checks.assertEquals(repeat.statusCode(), 409, "Response: repeated rollback");
        checkBalance(checks, pan, 10000);
        checks.assertEquals(scalar("SELECT count(*) FROM reservation_rollbacks WHERE pan = ?", pan),
                "1", "Data: a single rollback");
        checks.assertEquals(scalar("SELECT status FROM reservations WHERE pan = ?", pan),
                "ROLLED_BACK", "Data: original reservation status");
        checkTransaction(checks, purchase, response, "APPROVED");
        try {
            await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertEquals(
                    scalar("SELECT count(*) FROM card_notifications WHERE event_type = 'CardServiceRollbackEvent'"
                            + " AND payload ->> 'pan' = ?", pan), "1", "Trace: single rollback notification"));
        } catch (ConditionTimeoutException failure) {
            checks.fail("Trace: rollback notification for pan=" + pan + ": " + failure.getMessage());
        }
        checks.assertAll();
    }

    @Test(description = "SC-005: purchase when Bin Lookup is unavailable")
    public void binLookupUnavailable() throws Exception {
        // Keep the container address registered while simulating an unresponsive dependency.
        compose("pause", "bin-lookup");
        try {
            await().atMost(Duration.ofSeconds(10)).until(() -> {
                try {
                    return binLookupHealth() != 200;
                } catch (Exception unavailable) {
                    return unavailable instanceof IOException;
                }
            });
            verifyPurchase("SC-005");
        } finally {
            compose("unpause", "bin-lookup");
            await().atMost(Duration.ofSeconds(90)).pollInterval(Duration.ofSeconds(1)).ignoreExceptions()
                    .until(() -> binLookupHealth() == 200);
        }
    }

    private static int binLookupHealth() {
        return given().config(BIN_HEALTH_HTTP).baseUri(BIN_LOOKUP).get("/actuator/health").statusCode();
    }

    private static void verifyPurchase(String scenario) throws SQLException {
        String pan = createCard(10000, 50000);
        Purchase purchase = new Purchase(pan, 1500);
        Response response = authorize(purchase);
        SoftAssert checks = new SoftAssert();
        checkAuthorization(checks, purchase, response, "00");
        checkBalance(checks, pan, 8500);
        checks.assertEquals(scalar("SELECT count(*) FROM reservations WHERE pan = ?", pan),
                "1", "Data: exactly one reservation");
        checks.assertEquals(scalar("SELECT reservation_amount FROM reservations WHERE pan = ?", pan),
                "1500", "Data: reservation amount");
        checkTransaction(checks, purchase, response, "APPROVED");
        System.out.println(scenario + " pan=" + pan + " stan=" + purchase.stan());
        checks.assertAll();
    }

    private static void verifyDecline(String scenario, int balance, int dailyLimit, String code) throws SQLException {
        String pan = createCard(balance, dailyLimit);
        String usageSql = "SELECT coalesce(string_agg(usage_date || ':' || daily_amount || ':' || monthly_amount,"
                + " ',' ORDER BY usage_date), 'empty') FROM limit_usage WHERE pan = ?";
        String usageBefore = scalar(usageSql, pan);
        Purchase purchase = new Purchase(pan, 1500);
        Response response = authorize(purchase);
        SoftAssert checks = new SoftAssert();
        checkAuthorization(checks, purchase, response, code);
        checkBalance(checks, pan, balance);
        checks.assertEquals(scalar("SELECT count(*) FROM reservations WHERE pan = ?", pan),
                "0", "Data: declined purchase has no reservation");
        checks.assertEquals(scalar(usageSql, pan), usageBefore, "Data: daily and monthly usage");
        checkTransaction(checks, purchase, response, "DECLINED");
        System.out.println(scenario + " pan=" + pan + " stan=" + purchase.stan());
        checks.assertAll();
    }

    private static void checkAuthorization(SoftAssert checks, Purchase purchase, Response response, String code) {
        String approved = "00".equals(code) ? "APPROVED" : "DECLINED";
        checks.assertEquals(response.statusCode(), 200, "Response: HTTP status");
        checks.assertEquals(response.jsonPath().getString("status"), approved, "Response: status");
        checks.assertEquals(response.jsonPath().getString("responseCode"), code, "Response: ISO code");
        checks.assertEquals(response.jsonPath().getString("stan"), purchase.stan(), "Response: STAN");
        String rrn = response.jsonPath().getString("rrn");
        String authCode = response.jsonPath().getString("authCode");
        if ("00".equals(code)) {
            checks.assertTrue(rrn != null && rrn.matches("[0-9]{12}"), "Response: RRN: " + rrn);
            checks.assertTrue(authCode != null && !authCode.isBlank(), "Response: authCode: " + authCode);
        } else {
            checks.assertNull(rrn, "Response: RRN on decline");
            checks.assertNull(authCode, "Response: authCode on decline");
        }
    }

    private static void checkBalance(SoftAssert checks, String pan, int expected) {
        Response card = gateway().get(CARDS + "/{pan}", pan);
        card.then().log().ifValidationFails().statusCode(200);
        BigDecimal balance = new BigDecimal(card.jsonPath().getString("availableBalance"));
        System.out.println("Data pan=" + pan + " availableBalance=" + balance);
        checks.assertTrue(balance.compareTo(BigDecimal.valueOf(expected)) == 0,
                "Data: availableBalance expected " + expected + ", actual " + balance);
    }

    private static void checkTransaction(SoftAssert checks, Purchase purchase, Response response, String status) {
        try {
            await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
                Response search = gateway().queryParam("pan", purchase.pan()).get("/api/transactions/search");
                search.then().statusCode(200);
                var rows = search.jsonPath().getList("transactions");
                assertEquals(rows.size(), 1, "Trace: exactly one transaction for PAN, response=" + search.asString());
                assertEquals(search.jsonPath().getString("transactions[0].stan"), purchase.stan(), "Trace: STAN");
                assertEquals(search.jsonPath().getString("transactions[0].status"), status, "Trace: status");
                assertEquals(search.jsonPath().getInt("transactions[0].amount"), purchase.amount(), "Trace: amount");
                assertEquals(search.jsonPath().getString("transactions[0].rrn"),
                        response.jsonPath().getString("rrn"), "Trace: RRN");
                assertEquals(search.jsonPath().getString("transactions[0].authCode"),
                        response.jsonPath().getString("authCode"), "Trace: authCode");
                System.out.println("Trace pan=" + purchase.pan() + " " + search.asString());
            });
        } catch (ConditionTimeoutException failure) {
            checks.fail("Trace pan=" + purchase.pan() + " stan=" + purchase.stan() + ": " + failure.getMessage());
        }
    }

    private static String createCard(int balance, int dailyLimit) {
        Response response = gateway().body(Map.of("bin", "400000", "cardholderName", "PRACTICE CARD",
                "currencyCode", "643", "initialBalance", balance, "dailyLimit", dailyLimit,
                "monthlyLimit", 500000)).post(CARDS);
        return response.then().log().ifValidationFails().statusCode(201).extract().path("pan");
    }

    private static Response authorize(Purchase purchase) {
        Response response = gateway().body(Map.ofEntries(
                Map.entry("pan", purchase.pan()), Map.entry("amount", purchase.amount()),
                Map.entry("stan", purchase.stan()), Map.entry("terminalId", purchase.terminal()),
                Map.entry("mti", "0100"), Map.entry("processingCode", "000000"),
                Map.entry("currencyCode", "643"), Map.entry("transmissionDateTime", Instant.now().toString()),
                Map.entry("terminalType", "POS"), Map.entry("merchantId", "MERCH00000000007"),
                Map.entry("mcc", "5411"), Map.entry("acquirerId", "ACQ001")))
                .post("/api/transactions");
        System.out.println("Response pan=" + purchase.pan() + " stan=" + purchase.stan()
                + " terminal=" + purchase.terminal() + " HTTP " + response.statusCode() + " " + response.asString());
        return response;
    }

    private static RequestSpecification gateway() {
        return given().config(HTTP).baseUri(GATEWAY).contentType(ContentType.JSON);
    }

    private static String scalar(String sql, String pan) throws SQLException {
        try (var connection = DriverManager.getConnection(DATABASE,
                env("DB_USER", "smp_user"), env("DB_PASSWORD", "smp_password"));
                var statement = connection.prepareStatement(sql)) {
            statement.setString(1, pan);
            statement.setQueryTimeout(5);
            try (var result = statement.executeQuery()) {
                String value = result.next() ? result.getString(1) : null;
                System.out.println("Data pan=" + pan + " " + sql + " -> " + value);
                return value;
            }
        }
    }

    private static void compose(String... arguments) throws Exception {
        var command = new ArrayList<>(List.of("docker", "compose", "--env-file", ".env.example",
                "-p", env("PRACTICE7_PROJECT", "practice7")));
        command.addAll(List.of(arguments));
        var process = new ProcessBuilder(command).directory(Path.of("../..").toFile()).inheritIO().start();
        if (!process.waitFor(110, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new IllegalStateException("Docker Compose timed out: " + command);
        }
        assertEquals(process.exitValue(), 0, command.toString());
    }

    private static String env(String name, String fallback) {
        return System.getenv().getOrDefault(name, fallback);
    }

    private record Purchase(String pan, int amount, String stan, String terminal) {
        private Purchase(String pan, int amount) {
            this(pan, amount, String.format(Locale.ROOT, "%06d", ThreadLocalRandom.current().nextInt(1000000)),
                    String.format(Locale.ROOT, "T%07d", ThreadLocalRandom.current().nextInt(10000000)));
        }
    }
}
