package com.ledgerly.risk;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Concurrency-safe outbox consumer using {@code FOR UPDATE SKIP LOCKED} leases,
 * isolated per-event processing transactions, configurable retry backoff, and dead-letter {@code FAILED} terminal state.
 */
@Service
public class RiskOutboxConsumer {

    private static final Logger log = LoggerFactory.getLogger(RiskOutboxConsumer.class);
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};
    private static final int MAX_ERROR_LENGTH = 2000;

    private static final String CLAIM_NEXT_SQL =
        """
        WITH next_event AS (
            SELECT id
              FROM outbox_events
             WHERE status = 'PENDING'
               AND next_attempt_at <= ?
             ORDER BY created_at ASC, id ASC
             LIMIT 1
             FOR UPDATE SKIP LOCKED
        )
        UPDATE outbox_events o
           SET next_attempt_at = ?,
               attempts = o.attempts + 1
          FROM next_event
         WHERE o.id = next_event.id
        RETURNING o.id, o.aggregate_type, o.aggregate_id, o.event_type, o.payload::text AS payload_json, o.attempts
        """;

    private static final String MARK_PROCESSED_SQL =
        """
        UPDATE outbox_events
           SET status = 'PROCESSED',
               processed_at = ?,
               last_error = NULL
         WHERE id = ?
           AND status = 'PENDING'
        """;

    private static final String MARK_RETRY_SQL =
        """
        UPDATE outbox_events
           SET next_attempt_at = ?,
               last_error = ?
         WHERE id = ?
           AND status = 'PENDING'
        """;

    private static final String MARK_FAILED_SQL =
        """
        UPDATE outbox_events
           SET status = 'FAILED',
               processed_at = ?,
               last_error = ?
         WHERE id = ?
           AND status = 'PENDING'
        """;

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;
    private final RiskScoringService riskScoringService;
    private final RiskProperties properties;
    private final Clock clock;
    private final TransactionTemplate requiresNewTx;

    public RiskOutboxConsumer(
        JdbcTemplate jdbcTemplate,
        ObjectMapper objectMapper,
        RiskScoringService riskScoringService,
        RiskProperties properties,
        Clock clock,
        PlatformTransactionManager transactionManager
    ) {
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
        this.riskScoringService = riskScoringService;
        this.properties = properties;
        this.clock = clock;
        this.requiresNewTx = new TransactionTemplate(transactionManager);
        this.requiresNewTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public int processPendingBatch() {
        return processPendingBatch(properties.getOutbox().getBatchSize());
    }

    public int processPendingBatch(int maxEvents) {
        int handled = 0;
        for (int i = 0; i < maxEvents; i++) {
            if (!processNextPendingEvent()) {
                break;
            }
            handled++;
        }
        return handled;
    }

    public boolean processNextPendingEvent() {
        ClaimedEvent claimed = requiresNewTx.execute(status -> claimNextEvent());
        if (claimed == null) {
            return false;
        }

        try {
            requiresNewTx.executeWithoutResult(status -> dispatchEvent(claimed));
            requiresNewTx.executeWithoutResult(status -> markProcessed(claimed.id()));
        } catch (Exception ex) {
            log.warn(
                "Outbox event processing failed (eventId={}, eventType={}, attempt={}/{}): {}",
                claimed.id(),
                claimed.eventType(),
                claimed.attempts(),
                properties.getOutbox().getMaxAttempts(),
                ex.getMessage()
            );
            requiresNewTx.executeWithoutResult(status -> recordFailure(claimed, ex));
        }
        return true;
    }

    private ClaimedEvent claimNextEvent() {
        Instant now = clock.instant();
        Timestamp nowTs = Timestamp.from(now);
        Timestamp leaseUntilTs = Timestamp.from(now.plusSeconds(properties.getOutbox().getLeaseSeconds()));

        List<ClaimedEvent> claimed = jdbcTemplate.query(
            CLAIM_NEXT_SQL,
            (rs, rowNum) -> new ClaimedEvent(
                rs.getLong("id"),
                rs.getString("aggregate_type"),
                rs.getString("aggregate_id"),
                rs.getString("event_type"),
                rs.getString("payload_json"),
                rs.getInt("attempts")
            ),
            nowTs,
            leaseUntilTs
        );
        return claimed.isEmpty() ? null : claimed.getFirst();
    }

    private void dispatchEvent(ClaimedEvent event) {
        if ("TRANSFER_POSTED".equals(event.eventType())) {
            long transactionId = resolveTransactionId(event);
            riskScoringService.assessAndRecord(transactionId);
        }
    }

    private long resolveTransactionId(ClaimedEvent event) {
        if (event.payloadJson() != null && !event.payloadJson().isBlank()) {
            Map<String, Object> payload = objectMapper.readValue(event.payloadJson(), MAP_TYPE);
            Object rawTxId = payload.get("transactionId");
            if (rawTxId instanceof Number num) {
                return num.longValue();
            }
            if (rawTxId instanceof String str && !str.isBlank()) {
                return Long.parseLong(str);
            }
        }
        return Long.parseLong(event.aggregateId());
    }

    private void markProcessed(long eventId) {
        jdbcTemplate.update(
            MARK_PROCESSED_SQL,
            Timestamp.from(clock.instant()),
            eventId
        );
    }

    private void recordFailure(ClaimedEvent claimed, Exception ex) {
        Instant now = clock.instant();
        String errorText = summarizeError(ex);
        if (claimed.attempts() >= properties.getOutbox().getMaxAttempts()) {
            jdbcTemplate.update(
                MARK_FAILED_SQL,
                Timestamp.from(now),
                errorText,
                claimed.id()
            );
        } else {
            Timestamp retryAt = Timestamp.from(now.plusMillis(properties.getOutbox().getRetryDelayMs()));
            jdbcTemplate.update(
                MARK_RETRY_SQL,
                retryAt,
                errorText,
                claimed.id()
            );
        }
    }

    private static String summarizeError(Exception ex) {
        String message = ex.getMessage() == null ? "" : ex.getMessage();
        String summary = ex.getClass().getSimpleName() + (message.isBlank() ? "" : ": " + message);
        return summary.length() > MAX_ERROR_LENGTH ? summary.substring(0, MAX_ERROR_LENGTH) : summary;
    }

    private record ClaimedEvent(
        long id,
        String aggregateType,
        String aggregateId,
        String eventType,
        String payloadJson,
        int attempts
    ) {
    }
}
