package com.ledgerly.ledger;

import com.ledgerly.ledger.LedgerService.AccountOwnership;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * Read-only ledger query service enforcing server-side identity, ownership,
 * filter validation, and bounded pagination without any Spring AI dependencies.
 */
@Service
public class LedgerReadService {

    private static final String TRANSACTION_FROM_JOINS_SQL =
        """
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
        """;

    private static final String TRANSACTION_SELECT_COLUMNS_SQL =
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
        """;

    private final LedgerService ledgerService;
    private final JdbcTemplate jdbcTemplate;
    private final LedgerPaginationProperties paginationProperties;

    public LedgerReadService(
        LedgerService ledgerService,
        JdbcTemplate jdbcTemplate,
        LedgerPaginationProperties paginationProperties
    ) {
        this.ledgerService = ledgerService;
        this.jdbcTemplate = jdbcTemplate;
        this.paginationProperties = paginationProperties;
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
    public PageResponse<AccountResult> listAccountsScoped(
        ListAccountsQuery query,
        String callerClientId,
        boolean canReadAll,
        Integer page,
        Integer size
    ) {
        requireCallerClientId(callerClientId);
        PageWindow pageWindow = resolvePageWindow(page, size);

        String requestedOwner = query.ownerClientId() == null || query.ownerClientId().isBlank()
            ? null
            : query.ownerClientId().trim();

        if (!canReadAll && requestedOwner != null && !requestedOwner.equals(callerClientId)) {
            throw new AccessDeniedException("Clients may list only their own accounts");
        }

        StringBuilder whereSql = new StringBuilder(" WHERE 1 = 1");
        List<Object> params = new ArrayList<>();

        if (!canReadAll) {
            whereSql.append(" AND a.is_system = FALSE AND a.owner_client_id = ?");
            params.add(callerClientId);
        } else if (requestedOwner != null) {
            whereSql.append(" AND a.owner_client_id = ?");
            params.add(requestedOwner);
        }

        if (query.status() != null) {
            whereSql.append(" AND a.status = ?");
            params.add(query.status().name());
        }
        if (query.accountType() != null) {
            whereSql.append(" AND a.account_type = ?");
            params.add(query.accountType().name());
        }

        Long total = jdbcTemplate.queryForObject(
            "SELECT COUNT(*) FROM accounts a" + whereSql,
            Long.class,
            params.toArray()
        );
        long totalElements = total == null ? 0L : total;

        List<Object> pageParams = new ArrayList<>(params);
        pageParams.add(pageWindow.size());
        pageParams.add(pageWindow.offset());

        List<AccountResult> items = jdbcTemplate.query(
            """
            SELECT a.id,
                   a.account_type,
                   a.currency,
                   a.owner_client_id,
                   a.status,
                   a.is_system,
                   a.allow_negative,
                   a.created_at,
                   CASE
                       WHEN a.is_system THEN COALESCE((
                           SELECT SUM(CASE WHEN je.direction = 'CREDIT' THEN je.amount_minor ELSE -je.amount_minor END)
                             FROM journal_entries je
                            WHERE je.account_id = a.id
                       ), 0)
                       ELSE COALESCE(ab.balance_minor, 0)
                   END AS balance_minor
              FROM accounts a
              LEFT JOIN account_balances ab ON ab.account_id = a.id
            """ + whereSql + " ORDER BY a.id ASC LIMIT ? OFFSET ?",
            (rs, rowNum) -> {
                BigDecimal balDecimal = rs.getBigDecimal("balance_minor");
                long balanceMinor = balDecimal == null ? 0L : balDecimal.longValueExact();
                return new AccountResult(
                    rs.getLong("id"),
                    AccountType.valueOf(rs.getString("account_type")),
                    rs.getString("currency"),
                    rs.getString("owner_client_id"),
                    AccountStatus.valueOf(rs.getString("status")),
                    rs.getBoolean("is_system"),
                    rs.getBoolean("allow_negative"),
                    balanceMinor,
                    rs.getObject("created_at", OffsetDateTime.class).toInstant()
                );
            },
            pageParams.toArray()
        );

        return PageResponse.of(items, pageWindow.page(), pageWindow.size(), totalElements);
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

        int effectiveLimit;
        if (query.limit() == null) {
            effectiveLimit = Math.min(10, maxResultSize);
        } else {
            if (query.limit() <= 0) {
                throw new IllegalArgumentException("limit must be positive");
            }
            effectiveLimit = Math.min(query.limit(), maxResultSize);
        }

        TransactionFilterClause filter = buildTransactionFilter(query, callerClientId, canReadAll);
        List<Object> params = new ArrayList<>(filter.params());
        params.add(effectiveLimit);

        return jdbcTemplate.query(
            TRANSACTION_SELECT_COLUMNS_SQL + TRANSACTION_FROM_JOINS_SQL
                + filter.whereSql() + " ORDER BY t.created_at DESC, t.id DESC LIMIT ?",
            (rs, rowNum) -> mapSearchHit(rs),
            params.toArray()
        );
    }

    @Transactional(readOnly = true)
    public PageResponse<TransactionSearchHit> listTransactionsScoped(
        SearchTransactionsQuery query,
        String callerClientId,
        boolean canReadAll,
        Integer page,
        Integer size
    ) {
        requireCallerClientId(callerClientId);
        PageWindow pageWindow = resolvePageWindow(page, size);

        TransactionFilterClause filter;
        try {
            filter = buildTransactionFilter(query, callerClientId, canReadAll);
        } catch (IllegalArgumentException ex) {
            throw new InvalidLedgerRequestException(ex.getMessage());
        }

        Long total = jdbcTemplate.queryForObject(
            "SELECT COUNT(*) " + TRANSACTION_FROM_JOINS_SQL + filter.whereSql(),
            Long.class,
            filter.params().toArray()
        );
        long totalElements = total == null ? 0L : total;

        List<Object> pageParams = new ArrayList<>(filter.params());
        pageParams.add(pageWindow.size());
        pageParams.add(pageWindow.offset());

        List<TransactionSearchHit> items = jdbcTemplate.query(
            TRANSACTION_SELECT_COLUMNS_SQL + TRANSACTION_FROM_JOINS_SQL
                + filter.whereSql() + " ORDER BY t.created_at DESC, t.id DESC LIMIT ? OFFSET ?",
            (rs, rowNum) -> mapSearchHit(rs),
            pageParams.toArray()
        );

        return PageResponse.of(items, pageWindow.page(), pageWindow.size(), totalElements);
    }

    @Transactional(readOnly = true)
    public TransactionDetailResult getTransactionDetailScoped(
        long transactionId,
        String callerClientId,
        boolean canReadAll
    ) {
        requireCallerClientId(callerClientId);
        if (transactionId <= 0) {
            throw new InvalidLedgerRequestException("transactionId must be positive");
        }

        List<TransactionSearchHit> headers = jdbcTemplate.query(
            TRANSACTION_SELECT_COLUMNS_SQL + TRANSACTION_FROM_JOINS_SQL + " WHERE t.id = ?",
            (rs, rowNum) -> mapSearchHit(rs),
            transactionId
        );
        if (headers.isEmpty()) {
            throw new ResourceNotFoundException("Transaction " + transactionId + " not found");
        }
        TransactionSearchHit header = headers.getFirst();

        List<EntryWithOwner> rawEntries = jdbcTemplate.query(
            """
            SELECT je.id, je.account_id, je.direction, je.amount_minor,
                   a.owner_client_id, a.is_system
              FROM journal_entries je
              JOIN accounts a ON a.id = je.account_id
             WHERE je.transaction_id = ?
             ORDER BY je.id ASC
            """,
            (rs, rowNum) -> new EntryWithOwner(
                new JournalEntryResult(
                    rs.getLong("id"),
                    rs.getLong("account_id"),
                    EntryDirection.valueOf(rs.getString("direction")),
                    rs.getLong("amount_minor")
                ),
                rs.getString("owner_client_id"),
                rs.getBoolean("is_system")
            ),
            transactionId
        );

        if (!canReadAll) {
            boolean ownsParticipant = rawEntries.stream()
                .anyMatch(e -> !e.system() && callerClientId.equals(e.ownerClientId()));
            if (!ownsParticipant) {
                throw new AccessDeniedException("Clients may read only their own transactions");
            }
        }

        List<JournalEntryResult> entries = rawEntries.stream()
            .map(EntryWithOwner::entry)
            .toList();

        return new TransactionDetailResult(
            header.transactionId(),
            header.status(),
            header.reversesId(),
            header.currency(),
            header.amountMinor(),
            header.sourceAccountId(),
            header.destinationAccountId(),
            header.memo(),
            header.createdBy(),
            header.createdAt(),
            entries
        );
    }

    private TransactionFilterClause buildTransactionFilter(
        SearchTransactionsQuery query,
        String callerClientId,
        boolean canReadAll
    ) {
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

        String memoFilter = null;
        if (query.memoContains() != null && !query.memoContains().isBlank()) {
            String trimmed = query.memoContains().trim();
            if (trimmed.length() > 200) {
                throw new IllegalArgumentException("memoContains must be at most 200 characters");
            }
            memoFilter = escapeLike(trimmed);
        }

        StringBuilder whereSql = new StringBuilder(" WHERE 1 = 1");
        List<Object> params = new ArrayList<>();
        if (!canReadAll) {
            whereSql.append(
                """
                 AND EXISTS (
                     SELECT 1
                       FROM journal_entries je_own
                       JOIN accounts a_own ON a_own.id = je_own.account_id
                      WHERE je_own.transaction_id = t.id
                        AND a_own.is_system = FALSE
                        AND a_own.owner_client_id = ?
                 )
                """
            );
            params.add(callerClientId);
        }
        if (query.accountId() != null) {
            whereSql.append(
                """
                 AND EXISTS (
                     SELECT 1
                       FROM journal_entries je_acc
                      WHERE je_acc.transaction_id = t.id
                        AND je_acc.account_id = ?
                 )
                """
            );
            params.add(query.accountId());
        }
        if (query.status() != null) {
            whereSql.append(" AND t.status = ?");
            params.add(query.status().name());
        }
        if (query.from() != null) {
            whereSql.append(" AND t.created_at >= ?");
            params.add(Timestamp.from(query.from()));
        }
        if (query.to() != null) {
            whereSql.append(" AND t.created_at <= ?");
            params.add(Timestamp.from(query.to()));
        }
        if (memoFilter != null) {
            whereSql.append(" AND LOWER(COALESCE(t.memo, '')) LIKE LOWER(?) ESCAPE '\\'");
            params.add("%" + memoFilter + "%");
        }

        return new TransactionFilterClause(whereSql.toString(), params);
    }

    private PageWindow resolvePageWindow(Integer page, Integer size) {
        int effectivePage = page == null ? 0 : page;
        if (effectivePage < 0) {
            throw new InvalidLedgerRequestException("page must not be negative");
        }
        int requestedSize = size == null ? paginationProperties.getDefaultPageSize() : size;
        if (requestedSize <= 0) {
            throw new InvalidLedgerRequestException("size must be positive");
        }
        int effectiveSize = Math.min(requestedSize, paginationProperties.getMaxPageSize());
        long offset = (long) effectivePage * effectiveSize;
        return new PageWindow(effectivePage, effectiveSize, offset);
    }

    private static TransactionSearchHit mapSearchHit(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new TransactionSearchHit(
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

    public record ListAccountsQuery(
        AccountStatus status,
        AccountType accountType,
        String ownerClientId
    ) {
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

    private record TransactionFilterClause(String whereSql, List<Object> params) {
    }

    private record PageWindow(int page, int size, long offset) {
    }

    private record EntryWithOwner(JournalEntryResult entry, String ownerClientId, boolean system) {
    }
}
