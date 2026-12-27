package com.ledgerly.ledger;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;

/**
 * Coordinates transactional idempotency claims in {@code idempotency_records} using
 * PostgreSQL {@code INSERT ... ON CONFLICT DO NOTHING} so concurrent duplicates block
 * until the claiming transaction commits or rolls back.
 */
@Service
public class IdempotencyService {

    private static final String CLAIM_SQL =
        """
        INSERT INTO idempotency_records (client_id, key, request_hash)
        VALUES (?, ?, ?)
        ON CONFLICT (client_id, key) DO NOTHING
        RETURNING id
        """;

    private static final String SELECT_EXISTING_SQL =
        """
        SELECT request_hash, response_status, response::text AS response_json, transaction_id
          FROM idempotency_records
         WHERE client_id = ? AND key = ?
        """;

    private static final String COMPLETE_SQL =
        """
        UPDATE idempotency_records
           SET response_status = ?,
               response = CAST(? AS jsonb),
               transaction_id = ?
         WHERE id = ?
        """;

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;

    public IdempotencyService(JdbcTemplate jdbcTemplate, ObjectMapper objectMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
    }

    public String computeTransferRequestHash(TransferCommand command) {
        TransferRequestHashPayload payload = new TransferRequestHashPayload(
            command.sourceAccountId(),
            command.destinationAccountId(),
            command.amountMinor(),
            command.memo()
        );
        String canonicalJson = objectMapper.writeValueAsString(payload);
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(canonicalJson.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", ex);
        }
    }

    @Transactional(propagation = Propagation.REQUIRED)
    public ClaimOutcome claimOrFetchExisting(String clientId, String key, String requestHash) {
        List<Long> insertedIds = jdbcTemplate.query(
            CLAIM_SQL,
            (rs, rowNum) -> rs.getLong(1),
            clientId,
            key,
            requestHash
        );

        if (!insertedIds.isEmpty()) {
            return new ClaimOutcome.Claimed(insertedIds.getFirst());
        }

        List<ClaimOutcome.Replay> existing = jdbcTemplate.query(
            SELECT_EXISTING_SQL,
            (rs, rowNum) -> new ClaimOutcome.Replay(
                rs.getString("request_hash"),
                rs.getInt("response_status"),
                rs.getString("response_json"),
                rs.getObject("transaction_id", Long.class)
            ),
            clientId,
            key
        );

        if (existing.isEmpty()) {
            throw new IllegalStateException(
                "Idempotency record conflicted on insert but was not found on select"
            );
        }
        return existing.getFirst();
    }

    @Transactional(propagation = Propagation.REQUIRED)
    public void complete(long recordId, int responseStatus, TransactionResult result) {
        String responseJson = objectMapper.writeValueAsString(result);
        int updated = jdbcTemplate.update(
            COMPLETE_SQL,
            responseStatus,
            responseJson,
            result.id(),
            recordId
        );
        if (updated != 1) {
            throw new IllegalStateException("Expected 1 idempotency record update, got " + updated);
        }
    }

    public TransactionResult deserializeTransaction(String responseJson) {
        if (responseJson == null || responseJson.isBlank()) {
            throw new IllegalStateException("Stored idempotency response is empty");
        }
        return objectMapper.readValue(responseJson, TransactionResult.class);
    }

    public sealed interface ClaimOutcome permits ClaimOutcome.Claimed, ClaimOutcome.Replay {
        record Claimed(long recordId) implements ClaimOutcome {
        }

        record Replay(
            String requestHash,
            int responseStatus,
            String responseJson,
            Long transactionId
        ) implements ClaimOutcome {
        }
    }

    private record TransferRequestHashPayload(
        long sourceAccountId,
        long destinationAccountId,
        long amountMinor,
        String memo
    ) {
    }
}
