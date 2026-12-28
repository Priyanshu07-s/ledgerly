package com.ledgerly.ledger;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.util.Map;

/**
 * Writes transactional outbox events inside the active ledger transaction so downstream
 * post-commit consumers (such as risk scoring) observe only committed state changes.
 */
@Service
public class OutboxService {

    private static final String INSERT_OUTBOX_SQL =
        """
        INSERT INTO outbox_events (aggregate_type, aggregate_id, event_type, payload, status)
        VALUES (?, ?, ?, CAST(? AS jsonb), 'PENDING')
        RETURNING id
        """;

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;
    private final ApplicationEventPublisher eventPublisher;

    @Autowired
    public OutboxService(
        JdbcTemplate jdbcTemplate,
        ObjectMapper objectMapper,
        ApplicationEventPublisher eventPublisher
    ) {
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
        this.eventPublisher = eventPublisher;
    }

    public OutboxService(JdbcTemplate jdbcTemplate, ObjectMapper objectMapper) {
        this(jdbcTemplate, objectMapper, null);
    }

    @Transactional(propagation = Propagation.REQUIRED)
    public long enqueue(
        String aggregateType,
        String aggregateId,
        String eventType,
        Map<String, Object> payload
    ) {
        String payloadJson = objectMapper.writeValueAsString(payload == null ? Map.of() : payload);
        Long id = jdbcTemplate.queryForObject(
            INSERT_OUTBOX_SQL,
            Long.class,
            aggregateType,
            aggregateId,
            eventType,
            payloadJson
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
