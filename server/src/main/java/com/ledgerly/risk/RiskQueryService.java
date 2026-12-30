package com.ledgerly.risk;

import com.ledgerly.ledger.ResourceNotFoundException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

/**
 * Read-only risk and review-queue query service enforcing server-side role and ownership checks,
 * kept free of Spring AI dependencies.
 */
@Service
public class RiskQueryService {

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};
    private static final TypeReference<List<String>> LIST_TYPE = new TypeReference<>() {};

    private static final String RISK_ASSESSMENT_BY_TX_SQL =
        """
        SELECT ra.id AS risk_assessment_id,
               ra.transaction_id AS transaction_id,
               ra.score AS score,
               ra.risk_level AS risk_level,
               ra.reasons::text AS reasons_json,
               ra.signals::text AS signals_json,
               ra.explanation_status AS explanation_status,
               ra.explanation_model AS explanation_model,
               ra.explanation::text AS explanation_json,
               ra.explained_at AS explained_at,
               ra.assessed_at AS assessed_at,
               t.memo AS memo,
               sa.currency AS currency,
               de.amount_minor AS amount_minor,
               de.account_id AS source_account_id,
               ce.account_id AS destination_account_id,
               sa.owner_client_id AS source_owner,
               da.owner_client_id AS destination_owner,
               ri.id AS review_id,
               ri.status AS review_status
          FROM risk_assessments ra
          JOIN transactions t ON t.id = ra.transaction_id
          CROSS JOIN LATERAL (
              SELECT account_id, amount_minor
                FROM journal_entries
               WHERE transaction_id = t.id
                 AND direction = 'DEBIT'
               ORDER BY id ASC
               LIMIT 1
          ) de
          CROSS JOIN LATERAL (
              SELECT account_id
                FROM journal_entries
               WHERE transaction_id = t.id
                 AND direction = 'CREDIT'
               ORDER BY id ASC
               LIMIT 1
          ) ce
          JOIN accounts sa ON sa.id = de.account_id
          JOIN accounts da ON da.id = ce.account_id
          LEFT JOIN review_items ri ON ri.risk_assessment_id = ra.id
         WHERE ra.transaction_id = ?
        """;

    private static final String FLAGGED_BASE_SQL =
        """
        SELECT ri.id AS review_id,
               ri.transaction_id AS transaction_id,
               ri.risk_assessment_id AS risk_assessment_id,
               ri.status AS review_status,
               ra.score AS score,
               ra.risk_level AS risk_level,
               ra.reasons::text AS reasons_json,
               ra.signals::text AS signals_json,
               ra.explanation_status AS explanation_status,
               ra.explanation_model AS explanation_model,
               ra.explanation::text AS explanation_json,
               ra.explained_at AS explained_at,
               de.amount_minor AS amount_minor,
               sa.currency AS currency,
               de.account_id AS source_account_id,
               ce.account_id AS destination_account_id,
               t.status AS transaction_status,
               t.memo AS memo,
               ri.decided_by AS decided_by,
               ri.decision_reason AS decision_reason,
               ri.decided_at AS decided_at,
               ri.created_at AS created_at
          FROM review_items ri
          JOIN risk_assessments ra ON ra.id = ri.risk_assessment_id
          JOIN transactions t ON t.id = ri.transaction_id
          CROSS JOIN LATERAL (
              SELECT account_id, amount_minor
                FROM journal_entries
               WHERE transaction_id = t.id
                 AND direction = 'DEBIT'
               ORDER BY id ASC
               LIMIT 1
          ) de
          CROSS JOIN LATERAL (
              SELECT account_id
                FROM journal_entries
               WHERE transaction_id = t.id
                 AND direction = 'CREDIT'
               ORDER BY id ASC
               LIMIT 1
          ) ce
          JOIN accounts sa ON sa.id = de.account_id
        """;

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;

    public RiskQueryService(JdbcTemplate jdbcTemplate, ObjectMapper objectMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
    }

    @Transactional(readOnly = true)
    public ScopedRiskAssessment getRiskAssessmentScoped(
        long transactionId,
        String callerClientId,
        boolean canReadAll
    ) {
        if (transactionId <= 0) {
            throw new IllegalArgumentException("transactionId must be positive");
        }
        if (callerClientId == null || callerClientId.isBlank()) {
            throw new IllegalArgumentException("callerClientId must not be blank");
        }

        List<ScopedAssessmentRow> rows = jdbcTemplate.query(
            RISK_ASSESSMENT_BY_TX_SQL,
            (rs, rowNum) -> mapAssessmentRow(rs),
            transactionId
        );
        if (rows.isEmpty()) {
            throw new ResourceNotFoundException("Risk assessment not found for transaction " + transactionId);
        }

        ScopedAssessmentRow row = rows.getFirst();
        if (!canReadAll
            && !callerClientId.equals(row.sourceOwner())
            && !callerClientId.equals(row.destinationOwner())) {
            throw new AccessDeniedException("Access denied to risk assessment for transaction " + transactionId);
        }

        // CLIENT sees its own assessment data only and never sees review queue metadata.
        Long exposedReviewId = canReadAll ? row.reviewId() : null;
        ReviewStatus exposedReviewStatus = canReadAll ? row.reviewStatus() : null;

        return new ScopedRiskAssessment(
            row.riskAssessmentId(),
            row.transactionId(),
            row.score(),
            row.riskLevel(),
            row.currency(),
            row.amountMinor(),
            row.sourceAccountId(),
            row.destinationAccountId(),
            row.reasons(),
            row.signals(),
            row.explanationStatus(),
            row.explanationModel(),
            row.explanation(),
            row.explainedAt(),
            row.assessedAt(),
            row.memo(),
            exposedReviewId,
            exposedReviewStatus
        );
    }

    @Transactional(readOnly = true)
    public List<FlaggedQueueItem> listFlaggedScoped(
        ReviewStatus status,
        String callerClientId,
        boolean canReadAll,
        Integer limit,
        int maxResultSize
    ) {
        if (callerClientId == null || callerClientId.isBlank()) {
            throw new IllegalArgumentException("callerClientId must not be blank");
        }
        if (!canReadAll) {
            throw new AccessDeniedException("CLIENT role cannot access the review queue");
        }
        if (maxResultSize <= 0) {
            throw new IllegalArgumentException("maxResultSize must be positive");
        }
        int effectiveLimit;
        if (limit == null) {
            effectiveLimit = Math.min(10, maxResultSize);
        } else {
            if (limit <= 0) {
                throw new IllegalArgumentException("limit must be positive");
            }
            effectiveLimit = Math.min(limit, maxResultSize);
        }

        String sql = status == null
            ? FLAGGED_BASE_SQL + " ORDER BY ri.created_at DESC, ri.id DESC LIMIT ?"
            : FLAGGED_BASE_SQL + " WHERE ri.status = ? ORDER BY ri.created_at DESC, ri.id DESC LIMIT ?";

        if (status == null) {
            return jdbcTemplate.query(sql, (rs, rowNum) -> mapFlaggedRow(rs), effectiveLimit);
        }
        return jdbcTemplate.query(sql, (rs, rowNum) -> mapFlaggedRow(rs), status.name(), effectiveLimit);
    }

    private ScopedAssessmentRow mapAssessmentRow(ResultSet rs) throws SQLException {
        String reviewStatusStr = rs.getString("review_status");
        return new ScopedAssessmentRow(
            rs.getLong("risk_assessment_id"),
            rs.getLong("transaction_id"),
            rs.getInt("score"),
            RiskLevel.valueOf(rs.getString("risk_level")),
            rs.getString("currency"),
            rs.getLong("amount_minor"),
            rs.getLong("source_account_id"),
            rs.getLong("destination_account_id"),
            rs.getString("source_owner"),
            rs.getString("destination_owner"),
            objectMapper.readValue(rs.getString("reasons_json"), LIST_TYPE),
            objectMapper.readValue(rs.getString("signals_json"), MAP_TYPE),
            ExplanationStatus.valueOf(rs.getString("explanation_status")),
            rs.getString("explanation_model"),
            parseNullableMap(rs.getString("explanation_json")),
            toInstant(rs.getTimestamp("explained_at")),
            rs.getObject("assessed_at", OffsetDateTime.class).toInstant(),
            rs.getString("memo"),
            rs.getObject("review_id", Long.class),
            reviewStatusStr == null ? null : ReviewStatus.valueOf(reviewStatusStr)
        );
    }

    private FlaggedQueueItem mapFlaggedRow(ResultSet rs) throws SQLException {
        return new FlaggedQueueItem(
            rs.getLong("review_id"),
            rs.getLong("transaction_id"),
            rs.getLong("risk_assessment_id"),
            ReviewStatus.valueOf(rs.getString("review_status")),
            rs.getInt("score"),
            RiskLevel.valueOf(rs.getString("risk_level")),
            objectMapper.readValue(rs.getString("reasons_json"), LIST_TYPE),
            objectMapper.readValue(rs.getString("signals_json"), MAP_TYPE),
            ExplanationStatus.valueOf(rs.getString("explanation_status")),
            rs.getString("explanation_model"),
            parseNullableMap(rs.getString("explanation_json")),
            toInstant(rs.getTimestamp("explained_at")),
            rs.getLong("amount_minor"),
            rs.getString("currency"),
            rs.getLong("source_account_id"),
            rs.getLong("destination_account_id"),
            rs.getString("transaction_status"),
            rs.getString("memo"),
            rs.getString("decided_by"),
            rs.getString("decision_reason"),
            toInstant(rs.getTimestamp("decided_at")),
            rs.getObject("created_at", OffsetDateTime.class).toInstant()
        );
    }

    private Map<String, Object> parseNullableMap(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        return objectMapper.readValue(json, MAP_TYPE);
    }

    private static Instant toInstant(Timestamp ts) {
        return ts == null ? null : ts.toInstant();
    }

    private record ScopedAssessmentRow(
        long riskAssessmentId,
        long transactionId,
        int score,
        RiskLevel riskLevel,
        String currency,
        long amountMinor,
        long sourceAccountId,
        long destinationAccountId,
        String sourceOwner,
        String destinationOwner,
        List<String> reasons,
        Map<String, Object> signals,
        ExplanationStatus explanationStatus,
        String explanationModel,
        Map<String, Object> explanation,
        Instant explainedAt,
        Instant assessedAt,
        String memo,
        Long reviewId,
        ReviewStatus reviewStatus
    ) {
    }

    public record ScopedRiskAssessment(
        long riskAssessmentId,
        long transactionId,
        int score,
        RiskLevel riskLevel,
        String currency,
        long amountMinor,
        long sourceAccountId,
        long destinationAccountId,
        List<String> reasons,
        Map<String, Object> signals,
        ExplanationStatus explanationStatus,
        String explanationModel,
        Map<String, Object> explanation,
        Instant explainedAt,
        Instant assessedAt,
        String memo,
        Long reviewId,
        ReviewStatus reviewStatus
    ) {
    }

    public record FlaggedQueueItem(
        long reviewId,
        long transactionId,
        long riskAssessmentId,
        ReviewStatus status,
        int score,
        RiskLevel riskLevel,
        List<String> reasons,
        Map<String, Object> signals,
        ExplanationStatus explanationStatus,
        String explanationModel,
        Map<String, Object> explanation,
        Instant explainedAt,
        long amountMinor,
        String currency,
        long sourceAccountId,
        long destinationAccountId,
        String transactionStatus,
        String memo,
        String decidedBy,
        String decisionReason,
        Instant decidedAt,
        Instant createdAt
    ) {
    }
}
