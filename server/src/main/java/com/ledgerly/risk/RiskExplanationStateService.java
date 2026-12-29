package com.ledgerly.risk;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Transactional boundary service inside {@code com.ledgerly.risk} used by {@code com.ledgerly.ai}
 * so LLM calls always execute outside any database transaction.
 */
@Service
public class RiskExplanationStateService {

    private static final int MAX_ERROR_LENGTH = 2000;
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};
    private static final TypeReference<List<String>> LIST_TYPE = new TypeReference<>() {};

    private static final String CLAIM_NEXT_PENDING_SQL =
        """
        WITH candidate AS (
            SELECT ra.id
              FROM risk_assessments ra
             WHERE ra.risk_level = 'HIGH'
               AND ra.explanation_status = 'PENDING'
               AND (ra.explanation_next_retry_at IS NULL OR ra.explanation_next_retry_at <= ?)
             ORDER BY ra.assessed_at ASC, ra.id ASC
             LIMIT 1
             FOR UPDATE SKIP LOCKED
        ),
        updated AS (
            UPDATE risk_assessments ra
               SET explanation_next_retry_at = ?,
                   explanation_attempts = ra.explanation_attempts + 1
              FROM candidate
             WHERE ra.id = candidate.id
            RETURNING ra.id, ra.transaction_id, ra.score, ra.risk_level,
                      ra.signals::text AS signals_json, ra.reasons::text AS reasons_json,
                      ra.explanation_attempts
        )
        SELECT u.id AS assessment_id,
               u.transaction_id AS transaction_id,
               u.score AS score,
               u.risk_level AS risk_level,
               u.signals_json AS signals_json,
               u.reasons_json AS reasons_json,
               u.explanation_attempts AS attempt_count,
               t.memo AS memo,
               sa.currency AS currency,
               de.amount_minor AS amount_minor
          FROM updated u
          JOIN transactions t ON t.id = u.transaction_id
          CROSS JOIN LATERAL (
              SELECT account_id, amount_minor
                FROM journal_entries
               WHERE transaction_id = u.transaction_id
                 AND direction = 'DEBIT'
               ORDER BY id ASC
               LIMIT 1
          ) de
          JOIN accounts sa ON sa.id = de.account_id
        """;

    private static final String MARK_READY_SQL =
        """
        UPDATE risk_assessments
           SET explanation_status = 'READY',
               explanation_model = ?,
               explanation_error = NULL,
               explanation = CAST(? AS jsonb),
               explanation_next_retry_at = NULL,
               explained_at = ?
         WHERE id = ?
        """;

    private static final String MARK_RETRY_SQL =
        """
        UPDATE risk_assessments
           SET explanation_status = 'PENDING',
               explanation_model = ?,
               explanation_error = ?,
               explanation_next_retry_at = ?
         WHERE id = ?
           AND explanation_status = 'PENDING'
        """;

    private static final String MARK_UNAVAILABLE_SQL =
        """
        UPDATE risk_assessments
           SET explanation_status = 'UNAVAILABLE',
               explanation_model = ?,
               explanation_error = ?,
               explanation = CAST(? AS jsonb),
               explanation_next_retry_at = NULL,
               explained_at = ?
         WHERE id = ?
        """;

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;
    private final RiskProperties riskProperties;
    private final Clock clock;

    public RiskExplanationStateService(
        JdbcTemplate jdbcTemplate,
        ObjectMapper objectMapper,
        RiskProperties riskProperties,
        Clock clock
    ) {
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
        this.riskProperties = riskProperties;
        this.clock = clock;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Optional<HighRiskExplanationContext> claimNextPendingExplanation(long leaseSeconds) {
        Instant now = clock.instant();
        Timestamp nowTs = Timestamp.from(now);
        Timestamp leaseUntilTs = Timestamp.from(now.plusSeconds(leaseSeconds));

        List<HighRiskExplanationContext> claimed = jdbcTemplate.query(
            CLAIM_NEXT_PENDING_SQL,
            (rs, rowNum) -> mapContext(rs),
            nowTs,
            leaseUntilTs
        );
        return claimed.isEmpty() ? Optional.empty() : Optional.of(claimed.getFirst());
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void markReady(long assessmentId, String modelName, Map<String, Object> explanationPayload) {
        String explanationJson = objectMapper.writeValueAsString(explanationPayload);
        jdbcTemplate.update(
            MARK_READY_SQL,
            truncateModel(modelName),
            explanationJson,
            Timestamp.from(clock.instant()),
            assessmentId
        );
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordFailure(
        long assessmentId,
        int attemptCount,
        int maxAttempts,
        long retryDelayMs,
        String modelName,
        String errorMessage,
        boolean permanent
    ) {
        Instant now = clock.instant();
        String safeError = truncateError(errorMessage);
        String safeModel = truncateModel(modelName);
        if (permanent || attemptCount >= maxAttempts) {
            Map<String, Object> unavailableBody = new LinkedHashMap<>();
            unavailableBody.put("status", ExplanationStatus.UNAVAILABLE.name());
            unavailableBody.put("message", "Explanation unavailable");
            jdbcTemplate.update(
                MARK_UNAVAILABLE_SQL,
                safeModel,
                safeError,
                objectMapper.writeValueAsString(unavailableBody),
                Timestamp.from(now),
                assessmentId
            );
        } else {
            Timestamp nextRetryAt = Timestamp.from(now.plusMillis(retryDelayMs));
            jdbcTemplate.update(
                MARK_RETRY_SQL,
                safeModel,
                safeError,
                nextRetryAt,
                assessmentId
            );
        }
    }

    private HighRiskExplanationContext mapContext(ResultSet rs) throws SQLException {
        Map<String, Object> signals = objectMapper.readValue(rs.getString("signals_json"), MAP_TYPE);
        List<String> reasons = objectMapper.readValue(rs.getString("reasons_json"), LIST_TYPE);
        return new HighRiskExplanationContext(
            rs.getLong("assessment_id"),
            rs.getLong("transaction_id"),
            rs.getInt("score"),
            RiskLevel.valueOf(rs.getString("risk_level")),
            signals,
            reasons,
            rs.getString("currency"),
            rs.getLong("amount_minor"),
            rs.getString("memo"),
            rs.getInt("attempt_count"),
            riskProperties.getVelocity().getWindowMinutes(),
            riskProperties.getVelocity().getMinCount(),
            riskProperties.getZScore().getThreshold(),
            riskProperties.getRoundNumber().getDivisorMinor(),
            riskProperties.getUnusualHour().getStartHour(),
            riskProperties.getUnusualHour().getEndHour()
        );
    }

    private static String truncateModel(String modelName) {
        if (modelName == null || modelName.isBlank()) {
            return null;
        }
        String trimmed = modelName.trim();
        return trimmed.length() > 128 ? trimmed.substring(0, 128) : trimmed;
    }

    private static String truncateError(String error) {
        if (error == null || error.isBlank()) {
            return "Unknown explanation failure";
        }
        return error.length() > MAX_ERROR_LENGTH ? error.substring(0, MAX_ERROR_LENGTH) : error;
    }
}
