package com.ledgerly.risk;

import com.ledgerly.audit.AuditRecordCommand;
import com.ledgerly.audit.AuditService;
import com.ledgerly.ledger.InvalidLedgerRequestException;
import com.ledgerly.ledger.ResourceNotFoundException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

/**
 * Service managing the HIGH-risk review queue (PRD R6).
 * Decisions are single-use, audited, and never modify balances or transactions.
 */
@Service
public class ReviewQueueService {

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};
    private static final TypeReference<List<String>> LIST_TYPE = new TypeReference<>() {};

    private static final String BASE_SELECT_SQL =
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

    private static final String LIST_ALL_SQL = BASE_SELECT_SQL + " ORDER BY ri.created_at DESC, ri.id DESC";
    private static final String LIST_BY_STATUS_SQL = BASE_SELECT_SQL + " WHERE ri.status = ? ORDER BY ri.created_at DESC, ri.id DESC";
    private static final String FIND_BY_ID_SQL = BASE_SELECT_SQL + " WHERE ri.id = ?";

    private static final String LOCK_REVIEW_SQL =
        """
        SELECT id, transaction_id, risk_assessment_id, status
          FROM review_items
         WHERE id = ?
           FOR UPDATE
        """;

    private static final String DECIDE_PENDING_SQL =
        """
        UPDATE review_items
           SET status = ?,
               decided_by = ?,
               decision_reason = ?,
               decided_at = ?,
               updated_at = now()
         WHERE id = ?
           AND status = 'PENDING'
        RETURNING id
        """;

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;
    private final AuditService auditService;
    private final Clock clock;

    public ReviewQueueService(
        JdbcTemplate jdbcTemplate,
        ObjectMapper objectMapper,
        AuditService auditService,
        Clock clock
    ) {
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
        this.auditService = auditService;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public List<ReviewItemResult> listReviews(ReviewStatus status) {
        if (status == null) {
            return jdbcTemplate.query(LIST_ALL_SQL, (rs, rowNum) -> mapRow(rs));
        }
        return jdbcTemplate.query(LIST_BY_STATUS_SQL, (rs, rowNum) -> mapRow(rs), status.name());
    }

    @Transactional(readOnly = true)
    public ReviewItemResult getReview(long reviewId) {
        List<ReviewItemResult> results = jdbcTemplate.query(FIND_BY_ID_SQL, (rs, rowNum) -> mapRow(rs), reviewId);
        if (results.isEmpty()) {
            throw new ResourceNotFoundException("Review item " + reviewId + " not found");
        }
        return results.getFirst();
    }

    @Transactional
    public ReviewItemResult decide(
        long reviewId,
        ReviewStatus targetStatus,
        String reason,
        String actor,
        String requestId
    ) {
        if (targetStatus != ReviewStatus.APPROVED && targetStatus != ReviewStatus.REJECTED) {
            throw new InvalidLedgerRequestException("Review decision status must be APPROVED or REJECTED");
        }
        if (reason == null || reason.isBlank()) {
            throw new InvalidLedgerRequestException("Decision reason must not be blank");
        }
        String trimmedReason = reason.trim();
        if (trimmedReason.length() > 500) {
            throw new InvalidLedgerRequestException("Decision reason must not exceed 500 characters");
        }
        if (actor == null || actor.isBlank()) {
            throw new InvalidLedgerRequestException("Decision actor must not be blank");
        }

        List<ReviewHeader> locked = jdbcTemplate.query(
            LOCK_REVIEW_SQL,
            (rs, rowNum) -> new ReviewHeader(
                rs.getLong("id"),
                rs.getLong("transaction_id"),
                rs.getLong("risk_assessment_id"),
                ReviewStatus.valueOf(rs.getString("status"))
            ),
            reviewId
        );
        if (locked.isEmpty()) {
            throw new ResourceNotFoundException("Review item " + reviewId + " not found");
        }

        ReviewHeader header = locked.getFirst();
        if (header.status() != ReviewStatus.PENDING) {
            throw new ReviewAlreadyDecidedException(reviewId, header.status());
        }

        Instant decidedAt = clock.instant();
        List<Long> updated = jdbcTemplate.queryForList(
            DECIDE_PENDING_SQL,
            Long.class,
            targetStatus.name(),
            actor,
            trimmedReason,
            Timestamp.from(decidedAt),
            reviewId
        );
        if (updated.isEmpty()) {
            throw new ReviewAlreadyDecidedException(reviewId, header.status());
        }

        String auditAction = targetStatus == ReviewStatus.APPROVED ? "REVIEW_APPROVED" : "REVIEW_REJECTED";
        auditService.record(new AuditRecordCommand(
            actor,
            auditAction,
            "REVIEW_ITEM",
            String.valueOf(reviewId),
            requestId,
            Map.of(
                "transactionId", header.transactionId(),
                "riskAssessmentId", header.riskAssessmentId(),
                "decision", targetStatus.name(),
                "reason", trimmedReason
            )
        ));

        return getReview(reviewId);
    }

    private ReviewItemResult mapRow(ResultSet rs) throws SQLException {
        List<String> reasons = objectMapper.readValue(rs.getString("reasons_json"), LIST_TYPE);
        Map<String, Object> signals = objectMapper.readValue(rs.getString("signals_json"), MAP_TYPE);
        String explanationJson = rs.getString("explanation_json");
        Map<String, Object> explanation = explanationJson == null ? null : objectMapper.readValue(explanationJson, MAP_TYPE);
        OffsetDateTime explainedOd = rs.getObject("explained_at", OffsetDateTime.class);
        Instant explainedAt = explainedOd == null ? null : explainedOd.toInstant();
        OffsetDateTime decidedOd = rs.getObject("decided_at", OffsetDateTime.class);
        Instant decidedAt = decidedOd == null ? null : decidedOd.toInstant();
        Instant createdAt = rs.getObject("created_at", OffsetDateTime.class).toInstant();

        return new ReviewItemResult(
            rs.getLong("review_id"),
            rs.getLong("transaction_id"),
            rs.getLong("risk_assessment_id"),
            ReviewStatus.valueOf(rs.getString("review_status")),
            rs.getInt("score"),
            RiskLevel.valueOf(rs.getString("risk_level")),
            reasons,
            signals,
            ExplanationStatus.valueOf(rs.getString("explanation_status")),
            rs.getString("explanation_model"),
            explanation,
            explainedAt,
            rs.getLong("amount_minor"),
            rs.getString("currency"),
            rs.getLong("source_account_id"),
            rs.getLong("destination_account_id"),
            rs.getString("transaction_status"),
            rs.getString("decided_by"),
            rs.getString("decision_reason"),
            decidedAt,
            createdAt
        );
    }

    private record ReviewHeader(
        long id,
        long transactionId,
        long riskAssessmentId,
        ReviewStatus status
    ) {
    }
}
