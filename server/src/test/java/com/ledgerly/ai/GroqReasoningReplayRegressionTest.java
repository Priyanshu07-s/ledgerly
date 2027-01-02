package com.ledgerly.ai;

import com.ledgerly.ledger.AccountResult;
import com.ledgerly.ledger.AccountType;
import com.ledgerly.ledger.CreateAccountCommand;
import com.ledgerly.ledger.LedgerConstants;
import com.ledgerly.ledger.LedgerService;
import com.ledgerly.ledger.TransactionResult;
import com.ledgerly.ledger.TransferCommand;
import com.ledgerly.risk.ExplanationStatus;
import com.ledgerly.risk.RiskAssessmentResult;
import com.ledgerly.risk.RiskLevel;
import com.ledgerly.risk.RiskScoringService;
import com.ledgerly.security.UserRepository;
import com.ledgerly.support.TestAuthClient;
import com.ledgerly.support.TestSecurityCredentials;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Regression test using a real local HTTP OpenAI-compatible stub (not a mocked ChatModel)
 * to reproduce Groq's 400 rejection when Spring AI replays {@code reasoning_content} on
 * follow-up tool-call messages, and verify risk explanations also work with the setting.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class GroqReasoningReplayRegressionTest {

    private static final HttpServer STUB_SERVER;
    private static final int STUB_PORT;
    private static final List<String> RECORDED_BODIES = new CopyOnWriteArrayList<>();
    private static final AtomicInteger CHAT_REQUEST_COUNT = new AtomicInteger();
    private static final AtomicInteger REJECTED_400_COUNT = new AtomicInteger();
    private static final AtomicLong TARGET_ACCOUNT_ID = new AtomicLong(1L);
    private static final AtomicInteger RISK_SCORE = new AtomicInteger(75);
    private static final ObjectMapper STATIC_MAPPER = new ObjectMapper();

    static {
        try {
            STUB_SERVER = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            STUB_SERVER.createContext("/v1/chat/completions", GroqReasoningReplayRegressionTest::handleChatCompletions);
            STUB_SERVER.start();
            STUB_PORT = STUB_SERVER.getAddress().getPort();
        } catch (IOException ex) {
            throw new IllegalStateException("Failed to start local LLM stub HTTP server", ex);
        }
    }

    @DynamicPropertySource
    static void stubLlmProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.ai.openai.base-url", () -> "http://127.0.0.1:" + STUB_PORT + "/v1");
        registry.add("spring.ai.openai.api-key", () -> "test-groq-stub-key");
        registry.add("spring.ai.openai.chat.model", () -> "openai/gpt-oss-20b");
        registry.add("spring.ai.openai.max-retries", () -> "0");
        registry.add("ledgerly.ai.explanation.async-enabled", () -> "false");
        registry.add("ledgerly.ai.explanation.schedule-enabled", () -> "false");
        registry.add("ledgerly.ai.explanation.timeout-ms", () -> "10000");
        registry.add("ledgerly.ai.explanation.max-attempts", () -> "1");
    }

    @AfterAll
    static void stopStubServer() {
        STUB_SERVER.stop(0);
    }

    @LocalServerPort
    private int port;

    @Autowired
    private LedgerService ledgerService;

    @Autowired
    private RiskScoringService riskScoringService;

    @Autowired
    private RiskExplanationWorker explanationWorker;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private UserRepository userRepository;

    private final HttpClient httpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .build();

    @Test
    void assistantToolCallFollowUpMustNotReplayReasoningContentAndRiskExplanationWorks() throws Exception {
        RECORDED_BODIES.clear();
        CHAT_REQUEST_COUNT.set(0);
        REJECTED_400_COUNT.set(0);

        String adminToken = TestAuthClient.loginForToken(
            httpClient, objectMapper, port, "admin", TestSecurityCredentials.ADMIN_PASSWORD
        );

        TestAuthClient.ensureClientUser(userRepository, "groq-user");
        AccountResult wallet = ledgerService.createAccount(
            new CreateAccountCommand(AccountType.CUSTOMER_WALLET, "USD", "groq-user", "admin", "gr-1")
        );
        ledgerService.transfer(new TransferCommand(
            "admin", "gr-fund", LedgerConstants.SYSTEM_FUNDING_ACCOUNT_ID, wallet.id(),
            250_000L, "deposit", "gr-f"
        ));
        TARGET_ACCOUNT_ID.set(wallet.id());

        // 1. Live-like streaming assistant request triggers reasoning + tool call, then tool-response follow-up
        HttpRequest chatReq = HttpRequest.newBuilder()
            .uri(URI.create("http://localhost:" + port + "/api/assistant/chat"))
            .timeout(Duration.ofSeconds(15))
            .header("Authorization", "Bearer " + adminToken)
            .header("Content-Type", "application/json")
            .header("Accept", "text/event-stream, application/json")
            .POST(HttpRequest.BodyPublishers.ofString(
                objectMapper.writeValueAsString(Map.of("message", "What is the balance of account " + wallet.id() + "?"))
            ))
            .build();

        HttpResponse<String> chatResp = httpClient.send(chatReq, HttpResponse.BodyHandlers.ofString());
        assertThat(chatResp.statusCode()).isEqualTo(200);
        assertThat(REJECTED_400_COUNT.get())
            .as("Follow-up request to Groq-compatible endpoint must not contain reasoning_content")
            .isZero();
        assertThat(CHAT_REQUEST_COUNT.get()).isEqualTo(2);
        assertThat(chatResp.body()).doesNotContain("event:error");
        assertThat(chatResp.body()).contains("Balance for account " + wallet.id() + " is 250000 USD.");

        // 2. Risk explanation also works cleanly against the real OpenAiChatModel with replay-reasoning-content=false
        TestAuthClient.ensureClientUser(userRepository, "groq-known");
        TestAuthClient.ensureClientUser(userRepository, "groq-dest");
        AccountResult known = ledgerService.createAccount(
            new CreateAccountCommand(AccountType.CUSTOMER_WALLET, "USD", "groq-known", "admin", "gr-k")
        );
        AccountResult dest = ledgerService.createAccount(
            new CreateAccountCommand(AccountType.CUSTOMER_WALLET, "USD", "groq-dest", "admin", "gr-d")
        );
        ledgerService.transfer(new TransferCommand("admin", "gr-f2", LedgerConstants.SYSTEM_FUNDING_ACCOUNT_ID, known.id(), 2_000_000L, "fund", "gr-f2"));
        ledgerService.transfer(new TransferCommand("admin", "gr-h1", known.id(), wallet.id(), 6_000L, "h1", "gr-h1"));
        ledgerService.transfer(new TransferCommand("admin", "gr-h2", known.id(), wallet.id(), 8_000L, "h2", "gr-h2"));
        ledgerService.transfer(new TransferCommand("admin", "gr-h3", known.id(), wallet.id(), 7_500L, "h3", "gr-h3"));

        TransactionResult highTx = ledgerService.transfer(new TransferCommand(
            "admin", "gr-high", known.id(), dest.id(), 500_000L, "wire transfer", "gr-hi"
        ));
        jdbcTemplate.update(
            "UPDATE transactions SET created_at = ? WHERE id = ?",
            Timestamp.from(Instant.parse("2026-12-28T02:00:00Z")),
            highTx.id()
        );
        RiskAssessmentResult assessment = riskScoringService.assessAndRecord(highTx.id());
        assertThat(assessment.riskLevel()).isEqualTo(RiskLevel.HIGH);
        RISK_SCORE.set(assessment.score());

        assertThat(explanationWorker.processNextPendingExplanation()).isTrue();
        Map<String, Object> row = jdbcTemplate.queryForMap(
            "SELECT explanation_status, explanation::text AS explanation_json FROM risk_assessments WHERE id = ?",
            assessment.id()
        );
        assertThat(row.get("explanation_status")).isEqualTo(ExplanationStatus.READY.name());
        assertThat((String) row.get("explanation_json")).contains("HOLD_AND_INVESTIGATE");
    }

    private static void handleChatCompletions(HttpExchange exchange) throws IOException {
        byte[] reqBytes = exchange.getRequestBody().readAllBytes();
        String reqBody = new String(reqBytes, StandardCharsets.UTF_8);
        RECORDED_BODIES.add(reqBody);

        Map<String, Object> payload = STATIC_MAPPER.readValue(reqBody, new TypeReference<>() {});
        boolean stream = Boolean.TRUE.equals(payload.get("stream"));

        // Match Groq API behavior: reject any message carrying 'reasoning_content' with HTTP 400
        if (reqBody.contains("reasoning_content")) {
            REJECTED_400_COUNT.incrementAndGet();
            String errJson = """
                {"error":{"message":"'messages.2' : property 'reasoning_content' is unsupported","type":"invalid_request_error","code":"invalid_request_error"}}
                """;
            sendResponse(exchange, 400, "application/json", errJson);
            return;
        }

        if (!stream) {
            String explanationContent = STATIC_MAPPER.writeValueAsString(Map.of(
                "summary", "Transfer of 500000 USD scored " + RISK_SCORE.get() + " due to new counterparty and unusual hour.",
                "recommendedAction", "HOLD_AND_INVESTIGATE"
            ));
            String jsonResp = STATIC_MAPPER.writeValueAsString(Map.of(
                "id", "chatcmpl-risk-1",
                "object", "chat.completion",
                "created", 1735800000L,
                "model", "openai/gpt-oss-20b",
                "choices", List.of(Map.of(
                    "index", 0,
                    "message", Map.of(
                        "role", "assistant",
                        "reasoning", "Evaluated deterministic signals.",
                        "content", explanationContent
                    ),
                    "finish_reason", "stop"
                )),
                "usage", Map.of("prompt_tokens", 20, "completion_tokens", 15, "total_tokens", 35)
            ));
            sendResponse(exchange, 200, "application/json", jsonResp);
            return;
        }

        int callNum = CHAT_REQUEST_COUNT.incrementAndGet();
        if (callNum == 1) {
            // Turn 1: return reasoning + tool call chunk (as Groq reasoning models do)
            Map<String, Object> choice1 = new LinkedHashMap<>();
            choice1.put("index", 0);
            choice1.put("delta", Map.of(
                "role", "assistant",
                "reasoning", "Let me call getBalance for the requested account."
            ));
            choice1.put("finish_reason", null);
            String chunk1 = STATIC_MAPPER.writeValueAsString(Map.of(
                "id", "chatcmpl-stream-1",
                "object", "chat.completion.chunk",
                "created", 1735800000L,
                "model", "openai/gpt-oss-20b",
                "choices", List.of(choice1)
            ));
            String chunk2 = STATIC_MAPPER.writeValueAsString(Map.of(
                "id", "chatcmpl-stream-1",
                "object", "chat.completion.chunk",
                "created", 1735800000L,
                "model", "openai/gpt-oss-20b",
                "choices", List.of(Map.of(
                    "index", 0,
                    "delta", Map.of(
                        "tool_calls", List.of(Map.of(
                            "index", 0,
                            "id", "call_bal_1",
                            "type", "function",
                            "function", Map.of(
                                "name", "getBalance",
                                "arguments", "{\"accountId\":" + TARGET_ACCOUNT_ID.get() + "}"
                            )
                        ))
                    ),
                    "finish_reason", "tool_calls"
                )),
                "usage", Map.of("prompt_tokens", 30, "completion_tokens", 12, "total_tokens", 42)
            ));
            String sse = "data: " + chunk1 + "\n\ndata: " + chunk2 + "\n\ndata: [DONE]\n\n";
            sendResponse(exchange, 200, "text/event-stream", sse);
            return;
        }

        // Turn 2: after tool response arrives cleanly without reasoning_content
        String finalChunk = STATIC_MAPPER.writeValueAsString(Map.of(
            "id", "chatcmpl-stream-2",
            "object", "chat.completion.chunk",
            "created", 1735800001L,
            "model", "openai/gpt-oss-20b",
            "choices", List.of(Map.of(
                "index", 0,
                "delta", Map.of(
                    "role", "assistant",
                    "content", "Balance for account " + TARGET_ACCOUNT_ID.get() + " is 250000 USD."
                ),
                "finish_reason", "stop"
            )),
            "usage", Map.of("prompt_tokens", 50, "completion_tokens", 10, "total_tokens", 60)
        ));
        String sse = "data: " + finalChunk + "\n\ndata: [DONE]\n\n";
        sendResponse(exchange, 200, "text/event-stream", sse);
    }

    private static void sendResponse(HttpExchange exchange, int status, String contentType, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }
}
