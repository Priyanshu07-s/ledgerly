package com.ledgerly.ledger;

import com.ledgerly.ledger.LedgerService.AccountOwnership;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * Read-only ledger query service enforcing server-side identity and role scoping
 * without any Spring AI dependencies.
 */
@Service
public class LedgerReadService {

    private final LedgerService ledgerService;
    private final JdbcTemplate jdbcTemplate;

    public LedgerReadService(LedgerService ledgerService, JdbcTemplate jdbcTemplate) {
        this.ledgerService = ledgerService;
        this.jdbcTemplate = jdbcTemplate;
    }

    @Transactional(readOnly = true)
    public AccountBalanceResult getAccountBalanceScoped(
        long accountId,
        String callerClientId,
        boolean canReadAll
    ) {
        if (accountId <= 0) {
            throw new IllegalArgumentException("accountId must be positive");
        }
        requireCallerClientId(callerClientId);

        AccountOwnership ownership = ledgerService.getAccountOwnership(accountId);
        if (!canReadAll && (ownership.system() || !callerClientId.equals(ownership.ownerClientId()))) {
            throw new AccessDeniedException("Access denied to account " + accountId);
        }
        return ledgerService.getAccountBalance(accountId);
    }

    @Transactional(readOnly = true)
    public List<TransactionSearchHit> searchTransactionsScoped(
        SearchTransactionsQuery query,
        String callerClientId,
        boolean canReadAll,
        int maxResultSize
    ) {
        requireCallerClientId(callerClientId);
        if (maxResultSize <= 0) {
            throw new IllegalArgumentException("maxResultSize must be positive");
        }

        if (query.accountId() != null) {
            if (query.accountId() <= 0) {
                throw new IllegalArgumentException("accountId must be positive");
            }
            if (!canReadAll) {
                AccountOwnership ownership = ledgerService.getAccountOwnership(query.accountId());
                if (ownership.system() || !callerClientId.equals(ownership.ownerClientId())) {
                    throw new AccessDeniedException("Access denied to account " + query.accountId());
                }
            }
        }

        if (query.from() != null && query.to() != null && query.from().isAfter(query.to())) {
            throw new IllegalArgumentException("'from' timestamp must not be after 'to'");
        }

        int effectiveLimit;
        if (query.limit() == null) {
            effectiveLimit = Math.min(10, maxResultSize);
        } else {
            if (query.limit() <= 0) {
                throw new IllegalArgumentException("limit must be positive");
            }
            effectiveLimit = Math.min(query.limit(), maxResultSize);
        }

        String memoFilter = null;
        if (query.memoContains() != null && !query.memoContains().isBlank()) {
            String trimmed = query.memoContains().trim();
            if (trimmed.length() > 200) {
                throw new IllegalArgumentException("memoContains must be at most 200 characters");
            }
            memoFilter = escapeLike(trimmed);
        }

        StringBuilder sql = new StringBuilder(
            """
            SELECT t.id AS transaction_id,
                   t.status AS status,
                   t.reverses_id AS reverses_id,
                   t.memo AS memo,
                   t.created_by AS created_by,
                   t.created_at AS created_at,
                   de.account_id AS source_account_id,
                   ce.account_id AS destination_account_id,
                   de.amount_minor AS amount_minor,
                   sa.currency AS currency
              FROM transactions t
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
             WHERE 1 = 1
            """
        );

        List<Object> params = new ArrayList<>();
        if (!canReadAll) {
            sql.append(" AND (sa.owner_client_id = ? OR da.owner_client_id = ?)");
            params.add(callerClientId);
            params.add(callerClientId);
        }
        if (query.accountId() != null) {
            sql.append(" AND (de.account_id = ? OR ce.account_id = ?)");
            params.add(query.accountId());
            params.add(query.accountId());
        }
        if (query.status() != null) {
            sql.append(" AND t.status = ?");
            params.add(query.status().name());
        }
        if (query.from() != null) {
            sql.append(" AND t.created_at >= ?");
            params.add(Timestamp.from(query.from()));
        }
        if (query.to() != null) {
            sql.append(" AND t.created_at <= ?");
            params.add(Timestamp.from(query.to()));
        }
        if (memoFilter != null) {
            sql.append(" AND LOWER(COALESCE(t.memo, '')) LIKE LOWER(?) ESCAPE '\\'");
            params.add("%" + memoFilter + "%");
        }
        sql.append(" ORDER BY t.created_at DESC, t.id DESC LIMIT ?");
        params.add(effectiveLimit);

        return jdbcTemplate.query(
            sql.toString(),
            (rs, rowNum) -> new TransactionSearchHit(
                rs.getLong("transaction_id"),
                TransactionStatus.valueOf(rs.getString("status")),
                rs.getObject("reverses_id", Long.class),
                rs.getString("currency"),
                rs.getLong("amount_minor"),
                rs.getLong("source_account_id"),
                rs.getLong("destination_account_id"),
                rs.getString("memo"),
                rs.getString("created_by"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant()
            ),
            params.toArray()
        );
    }

    private static void requireCallerClientId(String callerClientId) {
        if (callerClientId == null || callerClientId.isBlank()) {
            throw new IllegalArgumentException("callerClientId must not be blank");
        }
    }

    private static String escapeLike(String value) {
        return value
            .replace("\\", "\\\\")
            .replace("%", "\\%")
            .replace("_", "\\_");
    }

    public record SearchTransactionsQuery(
        Long accountId,
        TransactionStatus status,
        Instant from,
        Instant to,
        String memoContains,
        Integer limit
    ) {
    }

    public record TransactionSearchHit(
        long transactionId,
        TransactionStatus status,
        Long reversesId,
        String currency,
        long amountMinor,
        long sourceAccountId,
        long destinationAccountId,
        String memo,
        String createdBy,
        Instant createdAt
    ) {
    }
}
