package com.ledgerly;

import com.ledgerly.ledger.AccountResult;
import com.ledgerly.ledger.AccountStatus;
import com.ledgerly.ledger.AccountType;
import com.ledgerly.ledger.LedgerConstants;
import com.ledgerly.ledger.TransactionResult;
import com.ledgerly.security.ClientUserSummary;
import com.ledgerly.security.UserRepository;
import com.ledgerly.security.UserRole;
import com.ledgerly.support.TestAuthClient;
import com.ledgerly.support.TestSecurityCredentials;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@TestPropertySource(properties = {
    "ledgerly.security.rate-limit.login-per-minute=12",
    "ledgerly.security.rate-limit.transfer-per-minute=6",
    "ledgerly.security.max-request-bytes=4096"
})
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class SecurityAndAuthorizationTest {

    @TestConfiguration
    static class FixedClockConfig {
        @Bean
        @Primary
        MutableClock testRateLimitClock() {
            return new MutableClock(Instant.parse("2026-12-28T10:00:00Z"));
        }
    }

    @LocalServerPort
    private int port;

    @Autowired
    private MutableClock rateLimitClock;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private JwtEncoder jwtEncoder;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private PasswordEncoder passwordEncoder;

    private final HttpClient httpClient = HttpClient.newBuilder()
        .version(HttpClient.Version.HTTP_2)
        .connectTimeout(Duration.ofSeconds(10))
        .build();

    @Test
    @Order(1)
    void seedUsersUseBcryptAndInvalidLoginReturns401() throws Exception {
        String adminHash = jdbcTemplate.queryForObject(
            "SELECT password_hash FROM users WHERE username = 'admin'",
            String.class
        );
        assertThat(adminHash).startsWith("$2");
        assertThat(passwordEncoder.matches(TestSecurityCredentials.ADMIN_PASSWORD, adminHash)).isTrue();

        HttpResponse<String> badLogin = postJson(
            "/api/auth/login",
            Map.of(),
            Map.of("username", "admin", "password", "wrong-password")
        );
        assertThat(badLogin.statusCode()).isEqualTo(401);

        Integer failedAudit = jdbcTemplate.queryForObject(
            "SELECT COUNT(*) FROM audit_log WHERE action = 'LOGIN_FAILED' AND actor = 'admin'",
            Integer.class
        );
        assertThat(failedAudit).isGreaterThanOrEqualTo(1);
    }

    @Test
    @Order(2)
    void missingExpiredAndTamperedTokensReturn401() throws Exception {
        // Missing token on every protected endpoint
        assertThat(postJson("/api/accounts", Map.of(), Map.of("accountType", "CUSTOMER_WALLET", "currency", "USD"))
            .statusCode()).isEqualTo(401);
        assertThat(postJson("/api/transfers", Map.of("Idempotency-Key", uniqueKey()),
            Map.of("sourceAccountId", 1L, "destinationAccountId", 2L, "amountMinor", 10L)).statusCode()).isEqualTo(401);
        assertThat(get("/api/accounts/1/balance", null).statusCode()).isEqualTo(401);
        assertThat(postJson("/api/transactions/1/reverse", Map.of(), Map.of()).statusCode()).isEqualTo(401);
        assertThat(postEmpty("/api/reconciliation", null).statusCode()).isEqualTo(401);
        assertThat(postEmpty("/api/accounts/2/freeze", null).statusCode()).isEqualTo(401);
        assertThat(postEmpty("/api/accounts/2/unfreeze", null).statusCode()).isEqualTo(401);

        // Expired token
        Instant past = Instant.now().minusSeconds(30);
        String expiredToken = jwtEncoder.encode(JwtEncoderParameters.from(
            JwsHeader.with(MacAlgorithm.HS256).build(),
            JwtClaimsSet.builder()
                .subject("admin")
                .claim("client_id", "admin")
                .claim("role", "ADMIN")
                .issuedAt(past.minusSeconds(60))
                .expiresAt(past)
                .build()
        )).getTokenValue();
        assertThat(get("/api/accounts/1/balance", expiredToken).statusCode()).isEqualTo(401);

        // Tampered payload/signature token
        String validToken = TestAuthClient.loginForToken(
            httpClient, objectMapper, port, "admin", TestSecurityCredentials.ADMIN_PASSWORD
        );
        String tamperedToken = validToken.substring(0, validToken.length() - 4) + "AAAA";
        assertThat(get("/api/accounts/1/balance", tamperedToken).statusCode()).isEqualTo(401);

        // Signed with wrong secret key
        SecretKey wrongKey = new SecretKeySpec(
            "wrong_secret_key_that_must_not_verify_123456".getBytes(StandardCharsets.UTF_8),
            "HmacSHA256"
        );
        String wrongKeyToken = NimbusJwtEncoder.withSecretKey(wrongKey).algorithm(MacAlgorithm.HS256).build()
            .encode(JwtEncoderParameters.from(
                JwsHeader.with(MacAlgorithm.HS256).build(),
                JwtClaimsSet.builder()
                    .subject("admin")
                    .claim("client_id", "admin")
                    .claim("role", "ADMIN")
                    .issuedAt(Instant.now())
                    .expiresAt(Instant.now().plusSeconds(300))
                    .build()
            )).getTokenValue();
        assertThat(get("/api/accounts/1/balance", wrongKeyToken).statusCode()).isEqualTo(401);
    }

    @Test
    @Order(3)
    void enforcesRoleAndOwnershipAndAuditsFreezeUnfreeze() throws Exception {
        String adminToken = TestAuthClient.loginForToken(
            httpClient, objectMapper, port, "admin", TestSecurityCredentials.ADMIN_PASSWORD
        );
        String analystToken = TestAuthClient.loginForToken(
            httpClient, objectMapper, port, "analyst", TestSecurityCredentials.ANALYST_PASSWORD
        );
        String client1Token = TestAuthClient.loginForToken(
            httpClient, objectMapper, port, "client", TestSecurityCredentials.CLIENT_PASSWORD
        );
        String client2Token = TestAuthClient.registerAndLogin(
            userRepository, passwordEncoder, httpClient, objectMapper, port,
            "client2", "client-2", UserRole.CLIENT, "pass-client-2"
        );

        // CLIENT creates own account (even if X-Client-Id header tries to spoof admin, token wins)
        HttpResponse<String> c1Create = postJson(
            "/api/accounts",
            Map.of("Authorization", "Bearer " + client1Token, "X-Client-Id", "admin"),
            Map.of("accountType", "CUSTOMER_WALLET", "currency", "USD")
        );
        assertThat(c1Create.statusCode()).isEqualTo(201);
        AccountResult acct1 = objectMapper.readValue(c1Create.body(), AccountResult.class);
        assertThat(acct1.ownerClientId()).isEqualTo("client-1");

        // ADMIN creates account for client-2
        HttpResponse<String> adminCreateForOther = postJson(
            "/api/accounts",
            Map.of("Authorization", "Bearer " + adminToken),
            Map.of("accountType", "CUSTOMER_WALLET", "currency", "USD", "ownerClientId", "client-2")
        );
        assertThat(adminCreateForOther.statusCode()).isEqualTo(201);
        AccountResult acct2 = objectMapper.readValue(adminCreateForOther.body(), AccountResult.class);
        assertThat(acct2.ownerClientId()).isEqualTo("client-2");

        // ADMIN funds acct1 from system funding account and acct1 pays acct2
        HttpResponse<String> seedResp = postTransfer(
            adminToken, uniqueKey(), LedgerConstants.SYSTEM_FUNDING_ACCOUNT_ID, acct1.id(), 1_000L
        );
        assertThat(seedResp.statusCode()).isEqualTo(201);

        HttpResponse<String> ownTransfer = postTransfer(client1Token, uniqueKey(), acct1.id(), acct2.id(), 200L);
        assertThat(ownTransfer.statusCode()).isEqualTo(201);
        TransactionResult clientTx = objectMapper.readValue(ownTransfer.body(), TransactionResult.class);

        // ANALYST can read any account balance
        assertThat(get("/api/accounts/" + LedgerConstants.SYSTEM_FUNDING_ACCOUNT_ID + "/balance", analystToken)
            .statusCode()).isEqualTo(200);
        assertThat(get("/api/accounts/" + acct1.id() + "/balance", analystToken).statusCode()).isEqualTo(200);
        assertThat(get("/api/accounts/" + acct2.id() + "/balance", analystToken).statusCode()).isEqualTo(200);

        // Snapshot DB counts before all 403 attempts
        long accountsBefore = tableCount("accounts");
        long txBefore = tableCount("transactions");
        long entriesBefore = tableCount("journal_entries");
        long idempBefore = tableCount("idempotency_records");
        long auditBefore = tableCount("audit_log");
        long outboxBefore = tableCount("outbox_events");

        // ANALYST forbidden on every write/action endpoint
        assertThat(postJson("/api/accounts", Map.of("Authorization", "Bearer " + analystToken),
            Map.of("accountType", "CUSTOMER_WALLET", "currency", "USD")).statusCode()).isEqualTo(403);
        assertThat(postTransfer(analystToken, uniqueKey(), acct1.id(), acct2.id(), 50L).statusCode()).isEqualTo(403);
        assertThat(postJson("/api/transactions/" + clientTx.id() + "/reverse",
            Map.of("Authorization", "Bearer " + analystToken), Map.of()).statusCode()).isEqualTo(403);
        assertThat(postEmpty("/api/reconciliation", analystToken).statusCode()).isEqualTo(403);
        assertThat(postEmpty("/api/accounts/" + acct1.id() + "/freeze", analystToken).statusCode()).isEqualTo(403);
        assertThat(postEmpty("/api/accounts/" + acct1.id() + "/unfreeze", analystToken).statusCode()).isEqualTo(403);

        // CLIENT forbidden on creating account for another owner
        assertThat(postJson("/api/accounts", Map.of("Authorization", "Bearer " + client1Token),
            Map.of("accountType", "CUSTOMER_WALLET", "currency", "USD", "ownerClientId", "client-2"))
            .statusCode()).isEqualTo(403);

        // CLIENT forbidden on reading another client's or system funding account's balance
        assertThat(get("/api/accounts/" + acct2.id() + "/balance", client1Token).statusCode()).isEqualTo(403);
        assertThat(get("/api/accounts/" + LedgerConstants.SYSTEM_FUNDING_ACCOUNT_ID + "/balance", client1Token)
            .statusCode()).isEqualTo(403);

        // CLIENT forbidden on debiting another client's account or system funding account
        assertThat(postTransfer(client1Token, uniqueKey(), acct2.id(), acct1.id(), 50L).statusCode()).isEqualTo(403);
        assertThat(postTransfer(client2Token, uniqueKey(), acct1.id(), acct2.id(), 50L).statusCode()).isEqualTo(403);
        assertThat(postTransfer(client1Token, uniqueKey(), LedgerConstants.SYSTEM_FUNDING_ACCOUNT_ID, acct1.id(), 50L)
            .statusCode()).isEqualTo(403);

        // CLIENT forbidden on reverse, reconcile, freeze, unfreeze
        assertThat(postJson("/api/transactions/" + clientTx.id() + "/reverse",
            Map.of("Authorization", "Bearer " + client1Token), Map.of()).statusCode()).isEqualTo(403);
        assertThat(postEmpty("/api/reconciliation", client1Token).statusCode()).isEqualTo(403);
        assertThat(postEmpty("/api/accounts/" + acct1.id() + "/freeze", client1Token).statusCode()).isEqualTo(403);
        assertThat(postEmpty("/api/accounts/" + acct1.id() + "/unfreeze", client1Token).statusCode()).isEqualTo(403);

        // None of the 403 attempts modified any table
        assertThat(tableCount("accounts")).isEqualTo(accountsBefore);
        assertThat(tableCount("transactions")).isEqualTo(txBefore);
        assertThat(tableCount("journal_entries")).isEqualTo(entriesBefore);
        assertThat(tableCount("idempotency_records")).isEqualTo(idempBefore);
        assertThat(tableCount("audit_log")).isEqualTo(auditBefore);
        assertThat(tableCount("outbox_events")).isEqualTo(outboxBefore);

        // ADMIN freeze -> blocks transfer (422), audited -> ADMIN unfreeze -> allows transfer (201), audited
        HttpResponse<String> freezeResp = postEmpty("/api/accounts/" + acct1.id() + "/freeze", adminToken);
        assertThat(freezeResp.statusCode()).isEqualTo(200);
        assertThat(objectMapper.readValue(freezeResp.body(), AccountResult.class).status())
            .isEqualTo(AccountStatus.FROZEN);
        assertThat(postTransfer(client1Token, uniqueKey(), acct1.id(), acct2.id(), 50L).statusCode()).isEqualTo(422);

        HttpResponse<String> unfreezeResp = postEmpty("/api/accounts/" + acct1.id() + "/unfreeze", adminToken);
        assertThat(unfreezeResp.statusCode()).isEqualTo(200);
        assertThat(objectMapper.readValue(unfreezeResp.body(), AccountResult.class).status())
            .isEqualTo(AccountStatus.ACTIVE);
        assertThat(postTransfer(client1Token, uniqueKey(), acct1.id(), acct2.id(), 50L).statusCode()).isEqualTo(201);

        Integer freezeAuditCount = jdbcTemplate.queryForObject(
            """
            SELECT COUNT(*)
              FROM audit_log
             WHERE entity_type = 'ACCOUNT'
               AND entity_id = ?
               AND action IN ('ACCOUNT_FROZEN', 'ACCOUNT_UNFROZEN')
            """,
            Integer.class,
            String.valueOf(acct1.id())
        );
        assertThat(freezeAuditCount).isEqualTo(2);

        // ADMIN reverse & reconcile succeed
        assertThat(postJson("/api/transactions/" + clientTx.id() + "/reverse",
            Map.of("Authorization", "Bearer " + adminToken), Map.of("memo", "admin reverse")).statusCode()).isEqualTo(201);
        assertThat(postEmpty("/api/reconciliation", adminToken).statusCode()).isEqualTo(200);
    }

    @Test
    @Order(4)
    void rateLimitsTransfersAndLoginsAndRejectsOversizedRequests() throws Exception {
        String adminToken = TestAuthClient.loginForToken(
            httpClient, objectMapper, port, "admin", TestSecurityCredentials.ADMIN_PASSWORD
        );
        String rlToken = TestAuthClient.registerAndLogin(
            userRepository, passwordEncoder, httpClient, objectMapper, port,
            "rl-user", "rl-client", UserRole.CLIENT, "pass-rl"
        );
        String destToken = TestAuthClient.registerAndLogin(
            userRepository, passwordEncoder, httpClient, objectMapper, port,
            "rl-dest-user", "rl-dest", UserRole.CLIENT, "pass-rl-dest"
        );

        AccountResult src = objectMapper.readValue(postJson(
            "/api/accounts",
            Map.of("Authorization", "Bearer " + rlToken),
            Map.of("accountType", "CUSTOMER_WALLET", "currency", "USD")
        ).body(), AccountResult.class);
        AccountResult dst = objectMapper.readValue(postJson(
            "/api/accounts",
            Map.of("Authorization", "Bearer " + destToken),
            Map.of("accountType", "CUSTOMER_WALLET", "currency", "USD")
        ).body(), AccountResult.class);

        assertThat(postTransfer(
            adminToken, uniqueKey(), LedgerConstants.SYSTEM_FUNDING_ACCOUNT_ID, src.id(), 1_000L
        ).statusCode()).isEqualTo(201);

        // Transfer rate limit is 6/min for rl-client: 6 succeed, 7th returns 429
        for (int i = 0; i < 6; i++) {
            assertThat(postTransfer(rlToken, uniqueKey(), src.id(), dst.id(), 10L).statusCode()).isEqualTo(201);
        }
        HttpResponse<String> rateLimitedTransfer = postTransfer(rlToken, uniqueKey(), src.id(), dst.id(), 10L);
        assertThat(rateLimitedTransfer.statusCode()).isEqualTo(429);

        // Percent-encoded transfer path must not bypass rate limit
        HttpResponse<String> encodedTransfer = postJson(
            "/api/transfer%73",
            Map.of("Authorization", "Bearer " + rlToken, "Idempotency-Key", uniqueKey()),
            Map.of("sourceAccountId", src.id(), "destinationAccountId", dst.id(), "amountMinor", 10L)
        );
        assertThat(encodedTransfer.statusCode()).isEqualTo(429);

        // Advancing clock to the next 1-minute window resets transfer rate limit
        rateLimitClock.advance(Duration.ofMinutes(1));
        assertThat(postTransfer(rlToken, uniqueKey(), src.id(), dst.id(), 10L).statusCode()).isEqualTo(201);

        // Request size limit is 4096 bytes -> oversized body returns 413 and changes nothing
        long txBeforeLarge = tableCount("transactions");
        String largeMemo = "x".repeat(5_000);
        HttpResponse<String> tooLarge = postJson(
            "/api/transfers",
            Map.of("Authorization", "Bearer " + adminToken, "Idempotency-Key", uniqueKey()),
            Map.of("sourceAccountId", src.id(), "destinationAccountId", dst.id(), "amountMinor", 10L, "memo", largeMemo)
        );
        assertThat(tooLarge.statusCode()).isEqualTo(413);
        assertThat(tableCount("transactions")).isEqualTo(txBeforeLarge);

        // Oversized chunked request with no Content-Length must also return 413 and change nothing
        byte[] chunkedPayload = objectMapper.writeValueAsBytes(
            Map.of("sourceAccountId", src.id(), "destinationAccountId", dst.id(), "amountMinor", 10L, "memo", largeMemo)
        );
        HttpClient http1Client = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(10))
            .build();
        HttpRequest chunkedRequest = HttpRequest.newBuilder()
            .uri(URI.create("http://localhost:" + port + "/api/transfers"))
            .timeout(Duration.ofSeconds(30))
            .header("Content-Type", "application/json")
            .header("Authorization", "Bearer " + adminToken)
            .header("Idempotency-Key", uniqueKey())
            .POST(HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(chunkedPayload)))
            .build();
        HttpResponse<String> chunkedResp = http1Client.send(chunkedRequest, HttpResponse.BodyHandlers.ofString());
        assertThat(chunkedResp.statusCode()).isEqualTo(413);
        assertThat(tableCount("transactions")).isEqualTo(txBeforeLarge);

        // Login rate limit is 12/min -> repeated logins trigger 429
        int login429Count = 0;
        for (int i = 0; i < 15; i++) {
            HttpResponse<String> loginResp = postJson(
                "/api/auth/login",
                Map.of(),
                Map.of("username", "admin", "password", TestSecurityCredentials.ADMIN_PASSWORD)
            );
            if (loginResp.statusCode() == 429) {
                login429Count++;
                break;
            }
        }
        assertThat(login429Count).isEqualTo(1);

        // Percent-encoded login path must not bypass rate limit
        HttpResponse<String> encodedLogin = postJson(
            "/api/auth/%6Cogin",
            Map.of(),
            Map.of("username", "admin", "password", TestSecurityCredentials.ADMIN_PASSWORD)
        );
        assertThat(encodedLogin.statusCode()).isEqualTo(429);

        // Advancing clock to the next 1-minute window resets login rate limit
        rateLimitClock.advance(Duration.ofMinutes(1));
        HttpResponse<String> nextWindowLogin = postJson(
            "/api/auth/login",
            Map.of(),
            Map.of("username", "admin", "password", TestSecurityCredentials.ADMIN_PASSWORD)
        );
        assertThat(nextWindowLogin.statusCode()).isEqualTo(200);
    }

    @Test
    @Order(5)
    void accountCreationRequiresExistingEnabledClientAndAdminClientDirectoryExposesNoPasswordData() throws Exception {
        String adminToken = TestAuthClient.loginForToken(
            httpClient, objectMapper, port, "admin", TestSecurityCredentials.ADMIN_PASSWORD
        );
        String analystToken = TestAuthClient.loginForToken(
            httpClient, objectMapper, port, "analyst", TestSecurityCredentials.ANALYST_PASSWORD
        );
        String client1Token = TestAuthClient.loginForToken(
            httpClient, objectMapper, port, "client", TestSecurityCredentials.CLIENT_PASSWORD
        );

        userRepository.upsertUser(
            "disabled-client", "disabled-client-id", passwordEncoder.encode("pass-disabled"), UserRole.CLIENT
        );
        jdbcTemplate.update("UPDATE users SET enabled = FALSE WHERE client_id = ?", "disabled-client-id");

        // Directory endpoint: ADMIN-only and zero password data exposed
        assertThat(get("/api/users/clients", null).statusCode()).isEqualTo(401);
        assertThat(get("/api/users/clients", client1Token).statusCode()).isEqualTo(403);
        assertThat(get("/api/users/clients", analystToken).statusCode()).isEqualTo(403);

        HttpResponse<String> dirResp = get("/api/users/clients", adminToken);
        assertThat(dirResp.statusCode()).isEqualTo(200);
        assertThat(dirResp.body().toLowerCase()).doesNotContain("password");
        assertThat(dirResp.body()).doesNotContain("$2");

        List<ClientUserSummary> clients = objectMapper.readValue(dirResp.body(), new TypeReference<>() {});
        assertThat(clients)
            .extracting(ClientUserSummary::clientId)
            .contains("client-1")
            .doesNotContain("admin", "analyst", "system", "disabled-client-id");
        assertThat(clients).allMatch(ClientUserSummary::enabled);

        long accountsBefore = tableCount("accounts");
        long balancesBefore = tableCount("account_balances");
        long auditBefore = tableCount("audit_log");

        // ADMIN must specify an existing enabled CLIENT ownerClientId
        List<Map<String, Object>> invalidPayloads = List.of(
            Map.of("accountType", "CUSTOMER_WALLET", "currency", "USD"),
            Map.of("accountType", "CUSTOMER_WALLET", "currency", "USD", "ownerClientId", "typo-nobody"),
            Map.of("accountType", "CUSTOMER_WALLET", "currency", "USD", "ownerClientId", "admin"),
            Map.of("accountType", "CUSTOMER_WALLET", "currency", "USD", "ownerClientId", "analyst"),
            Map.of("accountType", "CUSTOMER_WALLET", "currency", "USD", "ownerClientId", "system"),
            Map.of("accountType", "CUSTOMER_WALLET", "currency", "USD", "ownerClientId", "disabled-client-id")
        );

        for (Map<String, Object> payload : invalidPayloads) {
            HttpResponse<String> badResp = postJson(
                "/api/accounts",
                Map.of("Authorization", "Bearer " + adminToken),
                payload
            );
            assertThat(badResp.statusCode()).isEqualTo(400);
            Map<String, Object> errBody = objectMapper.readValue(badResp.body(), new TypeReference<>() {});
            assertThat(errBody).containsEntry("code", "INVALID_REQUEST");
        }

        assertThat(tableCount("accounts")).isEqualTo(accountsBefore);
        assertThat(tableCount("account_balances")).isEqualTo(balancesBefore);
        assertThat(tableCount("audit_log")).isEqualTo(auditBefore);

        // Valid existing CLIENT succeeds for ADMIN and system funding account remains intact
        HttpResponse<String> validResp = postJson(
            "/api/accounts",
            Map.of("Authorization", "Bearer " + adminToken),
            Map.of("accountType", "CUSTOMER_WALLET", "currency", "USD", "ownerClientId", "client-1")
        );
        assertThat(validResp.statusCode()).isEqualTo(201);
        AccountResult created = objectMapper.readValue(validResp.body(), AccountResult.class);
        assertThat(created.ownerClientId()).isEqualTo("client-1");

        HttpResponse<String> systemBalResp = get(
            "/api/accounts/" + LedgerConstants.SYSTEM_FUNDING_ACCOUNT_ID + "/balance",
            adminToken
        );
        assertThat(systemBalResp.statusCode()).isEqualTo(200);
    }

    static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;

        MutableClock(Instant initial) {
            this.current = new AtomicReference<>(initial);
        }

        void advance(Duration delta) {
            current.updateAndGet(now -> now.plus(delta));
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current.get();
        }
    }

    private HttpResponse<String> get(String path, String bearerToken) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
            .uri(URI.create("http://localhost:" + port + path))
            .timeout(Duration.ofSeconds(30))
            .GET();
        if (bearerToken != null) {
            builder.header("Authorization", "Bearer " + bearerToken);
        }
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> postEmpty(String path, String bearerToken) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
            .uri(URI.create("http://localhost:" + port + path))
            .timeout(Duration.ofSeconds(30))
            .POST(HttpRequest.BodyPublishers.noBody());
        if (bearerToken != null) {
            builder.header("Authorization", "Bearer " + bearerToken);
        }
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> postTransfer(
        String bearerToken,
        String idempotencyKey,
        long sourceId,
        long destId,
        long amountMinor
    ) throws Exception {
        return postJson(
            "/api/transfers",
            Map.of("Authorization", "Bearer " + bearerToken, "Idempotency-Key", idempotencyKey),
            Map.of("sourceAccountId", sourceId, "destinationAccountId", destId, "amountMinor", amountMinor)
        );
    }

    private HttpResponse<String> postJson(
        String path,
        Map<String, String> headers,
        Map<String, Object> body
    ) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
            .uri(URI.create("http://localhost:" + port + path))
            .timeout(Duration.ofSeconds(30))
            .header("Content-Type", "application/json");
        headers.forEach(builder::header);
        HttpRequest request = builder
            .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
            .build();
        return httpClient.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private long tableCount(String tableName) {
        Long count = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM " + tableName, Long.class);
        return count == null ? 0L : count;
    }

    private String uniqueKey() {
        return "key-" + UUID.randomUUID();
    }
}
