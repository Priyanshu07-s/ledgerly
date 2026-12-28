package com.ledgerly.risk;

import com.ledgerly.audit.AuditRecordCommand;
import com.ledgerly.audit.AuditService;
import com.ledgerly.ledger.InvalidLedgerRequestException;
import com.ledgerly.ledger.ResourceNotFoundException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

/**
 * Admin operations to inspect FAILED outbox events and perform audited requeues.
 */
@Service
public class OutboxAdminService {

    private static final String LIST_FAILED_SQL =
        """
        SELECT id, aggregate_type, aggregate_id, event_type, status, attempts,
               next_attempt_at, last_error, created_at, processed_at
          FROM outbox_events
         WHERE status = 'FAILED'
         ORDER BY created_at DESC, id DESC
        """;

    private static final String LOCK_EVENT_SQL =
        """
        SELECT id, aggregate_id, event_type, status, attempts
          FROM outbox_events
         WHERE id = ?
           FOR UPDATE
        """;

    private static final String REQUEUE_FAILED_SQL =
        """
        UPDATE outbox_events
           SET status = 'PENDING',
               attempts = 0,
               next_attempt_at = ?,
               last_error = NULL,
               processed_at = NULL
         WHERE id = ?
           AND status = 'FAILED'
        RETURNING id, aggregate_type, aggregate_id, event_type, status, attempts,
                  next_attempt_at, last_error, created_at, processed_at
        """;

    private final JdbcTemplate jdbcTemplate;
    private final AuditService auditService;
    private final Clock clock;

    public OutboxAdminService(
        JdbcTemplate jdbcTemplate,
        AuditService auditService,
        Clock clock
    ) {
        this.jdbcTemplate = jdbcTemplate;
        this.auditService = auditService;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public List<OutboxEventResult> listFailedEvents() {
        return jdbcTemplate.query(LIST_FAILED_SQL, (rs, rowNum) -> mapRow(rs));
    }

    @Transactional
    public OutboxEventResult requeueFailedEvent(long eventId, String actor, String requestId) {
        if (actor == null || actor.isBlank()) {
            throw new InvalidLedgerRequestException("Actor must not be blank");
        }

        List<OutboxHeader> existing = jdbcTemplate.query(
            LOCK_EVENT_SQL,
            (rs, rowNum) -> new OutboxHeader(
                rs.getLong("id"),
                rs.getString("aggregate_id"),
                rs.getString("event_type"),
                rs.getString("status"),
                rs.getInt("attempts")
            ),
            eventId
        );
        if (existing.isEmpty()) {
            throw new ResourceNotFoundException("Outbox event " + eventId + " not found");
        }

        OutboxHeader header = existing.getFirst();
        if (!"FAILED".equals(header.status())) {
            throw new OutboxRequeueConflictException(eventId, header.status());
        }

        Instant now = clock.instant();
        List<OutboxEventResult> updated = jdbcTemplate.query(
            REQUEUE_FAILED_SQL,
            (rs, rowNum) -> mapRow(rs),
            Timestamp.from(now),
            eventId
        );
        if (updated.isEmpty()) {
            throw new OutboxRequeueConflictException(eventId, header.status());
        }

        auditService.record(new AuditRecordCommand(
            actor,
            "OUTBOX_EVENT_REQUEUED",
            "OUTBOX_EVENT",
            String.valueOf(eventId),
            requestId,
            Map.of(
                "aggregateId", header.aggregateId(),
                "eventType", header.eventType(),
                "previousAttempts", header.attempts()
            )
        ));

        return updated.getFirst();
    }

    private static OutboxEventResult mapRow(ResultSet rs) throws SQLException {
        OffsetDateTime processedAtOd = rs.getObject("processed_at", OffsetDateTime.class);
        return new OutboxEventResult(
            rs.getLong("id"),
            rs.getString("aggregate_type"),
            rs.getString("aggregate_id"),
            rs.getString("event_type"),
            rs.getString("status"),
            rs.getInt("attempts"),
            rs.getObject("next_attempt_at", OffsetDateTime.class).toInstant(),
            rs.getString("last_error"),
            rs.getObject("created_at", OffsetDateTime.class).toInstant(),
            processedAtOd == null ? null : processedAtOd.toInstant()
        );
    }

    private record OutboxHeader(
        long id,
        String aggregateId,
        String eventType,
        String status,
        int attempts
    ) {
    }
}
