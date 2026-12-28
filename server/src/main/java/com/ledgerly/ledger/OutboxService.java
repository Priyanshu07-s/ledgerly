package com.ledgerly.ledger;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;

/**
 * Writes transactional outbox events inside the active ledger transaction so downstream
 * post-commit consumers (such as risk scoring) observe only committed state changes.
 */
@Service
public class OutboxService {

    private static final String INSERT_OUTBOX_SQL =
        """
        INSERT INTO outbox_events (aggregate_type, aggregate_id, event_type, payload, status, created_at, next_attempt_at)
        VALUES (?, ?, ?, CAST(? AS jsonb), 'PENDING', ?, ?)
        RETURNING id
        """;

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;
    private final ApplicationEventPublisher eventPublisher;
    private final Clock clock;

    @Autowired
    public OutboxService(
        JdbcTemplate jdbcTemplate,
        ObjectMapper objectMapper,
        ApplicationEventPublisher eventPublisher,
        Clock clock
    ) {
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
        this.eventPublisher = eventPublisher;
        this.clock = clock;
    }

    public OutboxService(
        JdbcTemplate jdbcTemplate,
        ObjectMapper objectMapper,
        ApplicationEventPublisher eventPublisher
    ) {
        this(jdbcTemplate, objectMapper, eventPublisher, Clock.systemUTC());
    }

    public OutboxService(JdbcTemplate jdbcTemplate, ObjectMapper objectMapper) {
        this(jdbcTemplate, objectMapper, null, Clock.systemUTC());
    }

    @Transactional(propagation = Propagation.REQUIRED)
    public long enqueue(
        String aggregateType,
        String aggregateId,
        String eventType,
        Map<String, Object> payload
    ) {
        String payloadJson = objectMapper.writeValueAsString(payload == null ? Map.of() : payload);
        Timestamp nowTs = Timestamp.from(clock.instant());
        Long id = jdbcTemplate.queryForObject(
            INSERT_OUTBOX_SQL,
            Long.class,
            aggregateType,
            aggregateId,
            eventType,
            payloadJson,
            nowTs,
            nowTs
        );
        if (id == null) {
            throw new IllegalStateException("Failed to insert outbox_events record");
        }
        if (eventPublisher != null) {
            eventPublisher.publishEvent(new OutboxEventEnqueued(id, aggregateType, aggregateId, eventType));
        }
        return id;
    }
}
