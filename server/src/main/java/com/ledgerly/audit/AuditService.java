package com.ledgerly.audit;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

/**
 * Append-only audit log writer. Participates in the caller's transaction so state
 * mutations and audit rows commit or roll back atomically.
 */
@Service
public class AuditService {

    private static final String INSERT_AUDIT_SQL =
        """
        INSERT INTO audit_log (actor, action, entity_type, entity_id, request_id, details)
        VALUES (?, ?, ?, ?, ?, CAST(? AS jsonb))
        RETURNING id
        """;

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;

    public AuditService(JdbcTemplate jdbcTemplate, ObjectMapper objectMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
    }

    @Transactional(propagation = Propagation.REQUIRED)
    public long record(AuditRecordCommand command) {
        String detailsJson = command.details().isEmpty()
            ? null
            : objectMapper.writeValueAsString(command.details());

        Long id = jdbcTemplate.queryForObject(
            INSERT_AUDIT_SQL,
            Long.class,
            command.actor(),
            command.action(),
            command.entityType(),
            command.entityId(),
            command.requestId(),
            detailsJson
        );
        if (id == null) {
            throw new IllegalStateException("Failed to insert audit_log record");
        }
        return id;
    }
}
