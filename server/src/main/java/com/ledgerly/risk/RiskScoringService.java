package com.ledgerly.risk;

import com.ledgerly.ledger.ResourceNotFoundException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Computes deterministic R2 risk signals, code-derived score/level (R3), persists one assessment
 * per transaction, and queues HIGH-risk items for analyst/admin review (R6).
 */
@Service
public class RiskScoringService {

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};
    private static final TypeReference<List<String>> LIST_TYPE = new TypeReference<>() {};

    private static final String LOAD_TX_CONTEXT_SQL =
        """
        SELECT t.id AS transaction_id,
               t.status AS transaction_status,
               t.reverses_id AS reverses_id,
               t.created_at AS created_at,
               de.account_id AS source_account_id,
               de.amount_minor AS amount_minor,
               sa.is_system AS source_is_system,
               ce.account_id AS destination_account_id
          FROM transactions t
          JOIN journal_entries de
            ON de.transaction_id = t.id
           AND de.direction = 'DEBIT'
          JOIN accounts sa
            ON sa.id = de.account_id
          JOIN journal_entries ce
            ON ce.transaction_id = t.id
           AND ce.direction = 'CREDIT'
         WHERE t.id = ?
         ORDER BY de.id ASC, ce.id ASC
         LIMIT 1
        """;

    private static final String VELOCITY_COUNT_SQL =
        """
        SELECT COUNT(*)
          FROM transactions t
          JOIN journal_entries je ON je.transaction_id = t.id
         WHERE je.account_id = ?
           AND je.direction = 'DEBIT'
           AND t.reverses_id IS NULL
           AND t.status IN ('POSTED', 'REVERSED')
           AND t.created_at >= ?
           AND t.id <= ?
        """;

    private static final String PRIOR_AMOUNTS_SQL =
        """
        SELECT je.amount_minor
          FROM transactions t
          JOIN journal_entries je ON je.transaction_id = t.id
         WHERE je.account_id = ?
           AND je.direction = 'DEBIT'
           AND t.reverses_id IS NULL
           AND t.status IN ('POSTED', 'REVERSED')
           AND t.id < ?
         ORDER BY t.created_at ASC, t.id ASC
        """;

    private static final String PRIOR_COUNTERPARTY_SQL =
        """
        SELECT EXISTS (
            SELECT 1
              FROM transactions t
              JOIN journal_entries de
                ON de.transaction_id = t.id
               AND de.account_id = ?
               AND de.direction = 'DEBIT'
              JOIN journal_entries ce
                ON ce.transaction_id = t.id
               AND ce.account_id = ?
               AND ce.direction = 'CREDIT'
             WHERE t.reverses_id IS NULL
               AND t.status IN ('POSTED', 'REVERSED')
               AND t.id < ?
        )
        """;

    private static final String INSERT_ASSESSMENT_SQL =
        """
        INSERT INTO risk_assessments (
            transaction_id, score, risk_level, signals, reasons,
            explanation_status, explanation_next_retry_at, assessed_at
        )
        VALUES (?, ?, ?, CAST(? AS jsonb), CAST(? AS jsonb), ?, ?, ?)
        ON CONFLICT (transaction_id) DO NOTHING
        RETURNING id, transaction_id, score, risk_level, signals::text AS signals_json, reasons::text AS reasons_json, assessed_at
        """;

    private static final String SELECT_ASSESSMENT_SQL =
        """
        SELECT id, transaction_id, score, risk_level, signals::text AS signals_json, reasons::text AS reasons_json, assessed_at
          FROM risk_assessments
         WHERE transaction_id = ?
        """;

    private static final String INSERT_REVIEW_ITEM_SQL =
        """
        INSERT INTO review_items (transaction_id, risk_assessment_id, status)
        VALUES (?, ?, 'PENDING')
        ON CONFLICT (transaction_id) DO NOTHING
        """;

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;
    private final RiskProperties properties;
    private final ApplicationEventPublisher eventPublisher;
    private final Clock clock;

    @Autowired
    public RiskScoringService(
        JdbcTemplate jdbcTemplate,
        ObjectMapper objectMapper,
        RiskProperties properties,
        ApplicationEventPublisher eventPublisher,
        Clock clock
    ) {
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
        this.properties = properties;
        this.eventPublisher = eventPublisher;
        this.clock = clock;
    }

    public RiskScoringService(
        JdbcTemplate jdbcTemplate,
        ObjectMapper objectMapper,
        RiskProperties properties
    ) {
        this(jdbcTemplate, objectMapper, properties, null, Clock.systemUTC());
    }

    @Transactional
    public RiskAssessmentResult assessAndRecord(long transactionId) {
        List<RiskAssessmentResult> existing = jdbcTemplate.query(
            SELECT_ASSESSMENT_SQL,
            (rs, rowNum) -> mapAssessmentRow(rs),
            transactionId
        );
        if (!existing.isEmpty()) {
            return existing.getFirst();
        }

        TxContext context = loadTransactionContext(transactionId);
        ComputedEvaluation evaluation = evaluateTransaction(context);

        String signalsJson = objectMapper.writeValueAsString(evaluation.signals().toMap());
        String reasonsJson = objectMapper.writeValueAsString(evaluation.reasons());
        Instant now = clock.instant();
        boolean isHighRiskTransfer = evaluation.riskLevel() == RiskLevel.HIGH
            && context.reversesId() == null
            && !"REVERSAL".equals(context.transactionStatus());
        String initialExplanationStatus = isHighRiskTransfer
            ? ExplanationStatus.PENDING.name()
            : ExplanationStatus.NOT_REQUIRED.name();
        Timestamp retryAtTs = isHighRiskTransfer ? Timestamp.from(now) : null;

        List<RiskAssessmentResult> inserted = jdbcTemplate.query(
            INSERT_ASSESSMENT_SQL,
            (rs, rowNum) -> mapAssessmentRow(rs),
            context.transactionId(),
            evaluation.score(),
            evaluation.riskLevel().name(),
            signalsJson,
            reasonsJson,
            initialExplanationStatus,
            retryAtTs,
            Timestamp.from(now)
        );

        if (inserted.isEmpty()) {
            List<RiskAssessmentResult> concurrent = jdbcTemplate.query(
                SELECT_ASSESSMENT_SQL,
                (rs, rowNum) -> mapAssessmentRow(rs),
                transactionId
            );
            if (!concurrent.isEmpty()) {
                return concurrent.getFirst();
            }
            throw new IllegalStateException("Failed to insert or load risk assessment for transaction " + transactionId);
        }

        RiskAssessmentResult result = inserted.getFirst();
        if (isHighRiskTransfer) {
            jdbcTemplate.update(INSERT_REVIEW_ITEM_SQL, result.transactionId(), result.id());
            if (eventPublisher != null) {
                eventPublisher.publishEvent(new HighRiskAssessmentCreated(result.id(), result.transactionId()));
            }
        }
        return result;
    }

    private TxContext loadTransactionContext(long transactionId) {
        List<TxContext> rows = jdbcTemplate.query(
            LOAD_TX_CONTEXT_SQL,
            (rs, rowNum) -> new TxContext(
                rs.getLong("transaction_id"),
                rs.getString("transaction_status"),
                rs.getObject("reverses_id", Long.class),
                rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                rs.getLong("source_account_id"),
                rs.getLong("amount_minor"),
                rs.getBoolean("source_is_system"),
                rs.getLong("destination_account_id")
            ),
            transactionId
        );
        if (rows.isEmpty()) {
            throw new ResourceNotFoundException("Transaction " + transactionId + " not found for risk assessment");
        }
        return rows.getFirst();
    }

    private ComputedEvaluation evaluateTransaction(TxContext context) {
        ZoneId zoneId = properties.resolvedZoneId();
        ZonedDateTime localTime = context.createdAt().atZone(zoneId);
        int localHour = localTime.getHour();

        if ("REVERSAL".equals(context.transactionStatus()) || context.reversesId() != null) {
            return baselineLowEvaluation(context, localHour, zoneId, false, "Reversal transaction");
        }

        if (context.sourceIsSystem()) {
            return baselineLowEvaluation(context, localHour, zoneId, true, "System funding transfer");
        }

        Instant createdAt = context.createdAt();
        Timestamp windowStartTs = Timestamp.from(
            createdAt.minusSeconds(properties.getVelocity().getWindowMinutes() * 60L)
        );

        Integer velocityObj = jdbcTemplate.queryForObject(
            VELOCITY_COUNT_SQL,
            Integer.class,
            context.sourceAccountId(),
            windowStartTs,
            context.transactionId()
        );
        int velocityCount = velocityObj == null ? 1 : velocityObj;
        boolean velocityTriggered = velocityCount >= properties.getVelocity().getMinCount();

        List<Long> priorAmounts = jdbcTemplate.queryForList(
            PRIOR_AMOUNTS_SQL,
            Long.class,
            context.sourceAccountId(),
            context.transactionId()
        );

        int historyCount = priorAmounts.size();
        double mean = 0.0;
        double stdDev = 0.0;
        double zScore = 0.0;
        if (historyCount > 0) {
            mean = priorAmounts.stream().mapToDouble(Long::doubleValue).average().orElse(0.0);
            double varianceSum = 0.0;
            for (Long priorAmount : priorAmounts) {
                double diff = priorAmount - mean;
                varianceSum += diff * diff;
            }
            stdDev = Math.sqrt(varianceSum / historyCount);
        }
        boolean zScoreTriggered = false;
        if (historyCount >= properties.getZScore().getMinHistoryCount()) {
            double effectiveStdDev = Math.max(stdDev, properties.getZScore().getMinStdDevFloorMinor());
            zScore = (context.amountMinor() - mean) / effectiveStdDev;
            zScoreTriggered = zScore >= properties.getZScore().getThreshold();
        }

        Boolean priorExistsObj = jdbcTemplate.queryForObject(
            PRIOR_COUNTERPARTY_SQL,
            Boolean.class,
            context.sourceAccountId(),
            context.destinationAccountId(),
            context.transactionId()
        );
        boolean newCounterparty = priorExistsObj == null || !priorExistsObj;

        long divisor = properties.getRoundNumber().getDivisorMinor();
        long minRound = properties.getRoundNumber().getMinAmountMinor();
        boolean roundNumber = context.amountMinor() >= minRound && context.amountMinor() % divisor == 0;

        boolean unusualHour = isHourInWindow(
            localHour,
            properties.getUnusualHour().getStartHour(),
            properties.getUnusualHour().getEndHour()
        );

        int rawScore = 0;
        List<String> reasons = new ArrayList<>();
        if (velocityTriggered) {
            rawScore += properties.getWeights().getVelocity();
            reasons.add(String.format(
                Locale.ROOT,
                "High transfer velocity: %d outgoing transfers in last %d minutes (threshold >= %d)",
                velocityCount,
                properties.getVelocity().getWindowMinutes(),
                properties.getVelocity().getMinCount()
            ));
        }
        if (zScoreTriggered) {
            rawScore += properties.getWeights().getZScore();
            reasons.add(String.format(
                Locale.ROOT,
                "Amount spike vs account history: z-score %.2f across %d prior transfers (threshold >= %.2f)",
                zScore,
                historyCount,
                properties.getZScore().getThreshold()
            ));
        }
        if (newCounterparty) {
            rawScore += properties.getWeights().getNewCounterparty();
            reasons.add(String.format(
                Locale.ROOT,
                "New counterparty: no prior transfers from account %d to account %d",
                context.sourceAccountId(),
                context.destinationAccountId()
            ));
        }
        if (roundNumber) {
            rawScore += properties.getWeights().getRoundNumber();
            reasons.add(String.format(
                Locale.ROOT,
                "Round-number amount: %d minor units (multiple of %d)",
                context.amountMinor(),
                divisor
            ));
        }
        if (unusualHour) {
            rawScore += properties.getWeights().getUnusualHour();
            reasons.add(String.format(
                Locale.ROOT,
                "Unusual transfer hour: %02d:00 in %s (window %02d:00-%02d:00)",
                localHour,
                zoneId.getId(),
                properties.getUnusualHour().getStartHour(),
                properties.getUnusualHour().getEndHour()
            ));
        }
        if (reasons.isEmpty()) {
            reasons.add("No risk signals triggered");
        }

        int score = Math.min(100, Math.max(0, rawScore));
        RiskLevel level;
        if (score >= properties.getThresholds().getHigh()) {
            level = RiskLevel.HIGH;
        } else if (score >= properties.getThresholds().getMedium()) {
            level = RiskLevel.MEDIUM;
        } else {
            level = RiskLevel.LOW;
        }

        RiskSignals signals = new RiskSignals(
            context.sourceAccountId(),
            context.destinationAccountId(),
            context.amountMinor(),
            false,
            velocityCount,
            properties.getVelocity().getWindowMinutes(),
            velocityTriggered,
            historyCount,
            roundTwoDecimals(mean),
            roundTwoDecimals(stdDev),
            roundTwoDecimals(zScore),
            zScoreTriggered,
            newCounterparty,
            roundNumber,
            unusualHour,
            localHour,
            zoneId.getId()
        );

        return new ComputedEvaluation(score, level, signals, List.copyOf(reasons));
    }

    static boolean isHourInWindow(int hour, int startHour, int endHour) {
        if (startHour == endHour) {
            return false;
        }
        if (startHour < endHour) {
            return hour >= startHour && hour < endHour;
        }
        return hour >= startHour || hour < endHour;
    }

    private ComputedEvaluation baselineLowEvaluation(
        TxContext context,
        int localHour,
        ZoneId zoneId,
        boolean systemFunding,
        String reason
    ) {
        RiskSignals baselineSignals = new RiskSignals(
            context.sourceAccountId(),
            context.destinationAccountId(),
            context.amountMinor(),
            systemFunding,
            0,
            properties.getVelocity().getWindowMinutes(),
            false,
            0,
            0.0,
            0.0,
            0.0,
            false,
            false,
            false,
            false,
            localHour,
            zoneId.getId()
        );
        return new ComputedEvaluation(0, RiskLevel.LOW, baselineSignals, List.of(reason));
    }

    private static double roundTwoDecimals(double value) {
        return Math.round(value * 100.0) / 100.0;
    }

    private RiskAssessmentResult mapAssessmentRow(java.sql.ResultSet rs) throws java.sql.SQLException {
        Map<String, Object> signals = objectMapper.readValue(rs.getString("signals_json"), MAP_TYPE);
        List<String> reasons = objectMapper.readValue(rs.getString("reasons_json"), LIST_TYPE);
        Instant assessedAt = rs.getObject("assessed_at", OffsetDateTime.class).toInstant();
        return new RiskAssessmentResult(
            rs.getLong("id"),
            rs.getLong("transaction_id"),
            rs.getInt("score"),
            RiskLevel.valueOf(rs.getString("risk_level")),
            signals,
            reasons,
            assessedAt
        );
    }

    private record TxContext(
        long transactionId,
        String transactionStatus,
        Long reversesId,
        Instant createdAt,
        long sourceAccountId,
        long amountMinor,
        boolean sourceIsSystem,
        long destinationAccountId
    ) {
    }

    private record ComputedEvaluation(
        int score,
        RiskLevel riskLevel,
        RiskSignals signals,
        List<String> reasons
    ) {
    }
}
