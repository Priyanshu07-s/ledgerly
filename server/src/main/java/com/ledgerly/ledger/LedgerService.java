package com.ledgerly.ledger;

import com.ledgerly.audit.AuditRecordCommand;
import com.ledgerly.audit.AuditService;
import com.ledgerly.ledger.IdempotencyService.ClaimOutcome;
import com.ledgerly.security.UserRepository;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Core double-entry ledger service: account creation, balance queries, idempotent
 * transfers with ordered non-system locking, and single-use transaction reversals.
 */
@Service
public class LedgerService {

    private static final Pattern CURRENCY_PATTERN = Pattern.compile("^[A-Z]{3}$");
    private static final int MAX_CLIENT_ID_LENGTH = 128;
    private static final int MAX_IDEMPOTENCY_KEY_LENGTH = 128;
    private static final int MAX_MEMO_LENGTH = 500;
    private static final BigInteger MIN_LONG = BigInteger.valueOf(Long.MIN_VALUE);
    private static final BigInteger MAX_LONG = BigInteger.valueOf(Long.MAX_VALUE);

    private static final RowMapper<AccountRow> ACCOUNT_ROW_MAPPER = (rs, rowNum) -> new AccountRow(
        rs.getLong("id"),
        AccountType.valueOf(rs.getString("account_type")),
        rs.getString("currency"),
        rs.getString("owner_client_id"),
        AccountStatus.valueOf(rs.getString("status")),
        rs.getBoolean("is_system"),
        rs.getBoolean("allow_negative"),
        rs.getObject("created_at", OffsetDateTime.class).toInstant()
    );

    private final JdbcTemplate jdbcTemplate;
    private final AuditService auditService;
    private final IdempotencyService idempotencyService;
    private final OutboxService outboxService;
    private final UserRepository userRepository;

    public LedgerService(
        JdbcTemplate jdbcTemplate,
        AuditService auditService,
        IdempotencyService idempotencyService,
        OutboxService outboxService,
        UserRepository userRepository
    ) {
        this.jdbcTemplate = jdbcTemplate;
        this.auditService = auditService;
        this.idempotencyService = idempotencyService;
        this.outboxService = outboxService;
        this.userRepository = userRepository;
    }

    @Transactional
    public AccountResult createAccount(CreateAccountCommand command) {
        validateCreateAccountCommand(command);

        AccountRow created = jdbcTemplate.queryForObject(
            """
            INSERT INTO accounts (account_type, currency, owner_client_id, status, is_system, allow_negative)
            VALUES (?, ?, ?, 'ACTIVE', FALSE, FALSE)
            RETURNING id, account_type, currency, owner_client_id, status, is_system, allow_negative, created_at
            """,
            ACCOUNT_ROW_MAPPER,
            command.accountType().name(),
            command.currency(),
            command.ownerClientId()
        );
        if (created == null) {
            throw new IllegalStateException("Failed to insert account");
        }

        jdbcTemplate.update(
            "INSERT INTO account_balances (account_id, balance_minor, version) VALUES (?, 0, 0)",
            created.id()
        );

        auditService.record(new AuditRecordCommand(
            command.actor(),
            "ACCOUNT_CREATED",
            "ACCOUNT",
            String.valueOf(created.id()),
            command.requestId(),
            Map.of(
                "accountType", created.accountType().name(),
                "currency", created.currency(),
                "ownerClientId", created.ownerClientId()
            )
        ));

        return new AccountResult(
            created.id(),
            created.accountType(),
            created.currency(),
            created.ownerClientId(),
            created.status(),
            created.system(),
            created.allowNegative(),
            0L,
            created.createdAt()
        );
    }

    @Transactional(readOnly = true)
    public AccountOwnership getAccountOwnership(long accountId) {
        AccountRow account = findAccountById(accountId);
        return new AccountOwnership(account.id(), account.ownerClientId(), account.system());
    }

    @Transactional
    public AccountResult freezeAccount(long accountId, String actor, String requestId) {
        return updateAccountStatus(accountId, AccountStatus.FROZEN, "ACCOUNT_FROZEN", actor, requestId);
    }

    @Transactional
    public AccountResult unfreezeAccount(long accountId, String actor, String requestId) {
        return updateAccountStatus(accountId, AccountStatus.ACTIVE, "ACCOUNT_UNFROZEN", actor, requestId);
    }

    @Transactional(readOnly = true)
    public AccountBalanceResult getAccountBalance(long accountId) {
        AccountRow account = findAccountById(accountId);
        if (account.system()) {
            long derivedBalance = toExactLong(deriveSystemBalance(account.id()), account.id());
            return new AccountBalanceResult(
                account.id(),
                account.currency(),
                account.status(),
                true,
                derivedBalance,
                null
            );
        }

        CachedBalance cached = findCachedBalance(account.id());
        return new AccountBalanceResult(
            account.id(),
            account.currency(),
            account.status(),
            false,
            cached.balanceMinor(),
            cached.version()
        );
    }

    @Transactional
    public TransactionResult transfer(TransferCommand command) {
        validateTransferCommand(command);

        String requestHash = idempotencyService.computeTransferRequestHash(command);
        ClaimOutcome claim = idempotencyService.claimOrFetchExisting(
            command.clientId(),
            command.idempotencyKey(),
            requestHash
        );

        if (claim instanceof ClaimOutcome.Replay replay) {
            if (!replay.requestHash().equals(requestHash)) {
                throw new IdempotencyConflictException(
                    "Idempotency-Key '" + command.idempotencyKey()
                        + "' was already used with a different request payload"
                );
            }
            return idempotencyService.deserializeTransaction(replay.responseJson());
        }

        ClaimOutcome.Claimed claimed = (ClaimOutcome.Claimed) claim;

        Map<Long, LoadedAccount> accounts = loadAndLockAccounts(
            List.of(command.sourceAccountId(), command.destinationAccountId())
        );
        LoadedAccount source = accounts.get(command.sourceAccountId());
        LoadedAccount destination = accounts.get(command.destinationAccountId());

        requireActiveAccount(source.row());
        requireActiveAccount(destination.row());

        if (!source.row().currency().equals(destination.row().currency())) {
            throw new InvalidLedgerRequestException(
                "Currency mismatch between source account " + source.row().id()
                    + " (" + source.row().currency() + ") and destination account "
                    + destination.row().id() + " (" + destination.row().currency() + ")"
            );
        }

        long newSourceBalance = computeUpdatedBalance(source, -command.amountMinor());
        long newDestBalance = computeUpdatedBalance(destination, command.amountMinor());

        InsertedTransaction tx = insertTransaction(
            TransactionStatus.POSTED,
            null,
            command.memo(),
            command.clientId()
        );

        List<JournalEntryResult> entries = List.of(
            insertJournalEntry(tx.id(), source.row().id(), EntryDirection.DEBIT, command.amountMinor()),
            insertJournalEntry(tx.id(), destination.row().id(), EntryDirection.CREDIT, command.amountMinor())
        );

        updateCachedBalanceIfNonSystem(source, newSourceBalance);
        updateCachedBalanceIfNonSystem(destination, newDestBalance);

        auditService.record(new AuditRecordCommand(
            command.clientId(),
            "TRANSFER_POSTED",
            "TRANSACTION",
            String.valueOf(tx.id()),
            command.requestId(),
            Map.of(
                "sourceAccountId", source.row().id(),
                "destinationAccountId", destination.row().id(),
                "amountMinor", command.amountMinor(),
                "currency", source.row().currency()
            )
        ));

        outboxService.enqueue(
            "TRANSACTION",
            String.valueOf(tx.id()),
            "TRANSFER_POSTED",
            Map.of(
                "transactionId", tx.id(),
                "sourceAccountId", source.row().id(),
                "destinationAccountId", destination.row().id(),
                "amountMinor", command.amountMinor(),
                "currency", source.row().currency(),
                "createdBy", command.clientId()
            )
        );

        TransactionResult result = new TransactionResult(
            tx.id(),
            TransactionStatus.POSTED,
            null,
            command.memo(),
            command.clientId(),
            tx.createdAt(),
            entries
        );

        idempotencyService.complete(claimed.recordId(), 201, result);
        return result;
    }

    @Transactional
    public TransactionResult reverseTransaction(ReverseTransactionCommand command) {
        validateReverseCommand(command);

        OriginalTransaction original = lockOriginalTransaction(command.transactionId());
        if (original.status() == TransactionStatus.REVERSED) {
            throw new AlreadyReversedException(command.transactionId());
        }
        if (original.status() == TransactionStatus.REVERSAL) {
            throw new InvalidLedgerRequestException(
                "Cannot reverse a reversal transaction: " + command.transactionId()
            );
        }

        List<JournalEntryResult> originalEntries = loadJournalEntries(original.id());
        if (originalEntries.size() < 2) {
            throw new IllegalStateException(
                "Transaction " + original.id() + " has fewer than 2 journal entries"
            );
        }

        List<Long> touchedAccountIds = originalEntries.stream()
            .map(JournalEntryResult::accountId)
            .toList();
        Map<Long, LoadedAccount> accounts = loadAndLockAccounts(touchedAccountIds);

        Map<Long, BigInteger> netDeltas = new LinkedHashMap<>();
        for (JournalEntryResult entry : originalEntries) {
            LoadedAccount account = accounts.get(entry.accountId());
            requireActiveAccount(account.row());

            EntryDirection reversedDirection = entry.direction().opposite();
            long signedAmount = reversedDirection == EntryDirection.CREDIT
                ? entry.amountMinor()
                : -entry.amountMinor();

            netDeltas.merge(entry.accountId(), BigInteger.valueOf(signedAmount), BigInteger::add);
        }

        Map<Long, Long> updatedBalances = new LinkedHashMap<>();
        for (Map.Entry<Long, BigInteger> deltaEntry : netDeltas.entrySet()) {
            LoadedAccount account = accounts.get(deltaEntry.getKey());
            long updated = computeUpdatedBalance(account, deltaEntry.getValue());
            updatedBalances.put(account.row().id(), updated);
        }

        int markedReversed = jdbcTemplate.update(
            "UPDATE transactions SET status = 'REVERSED' WHERE id = ? AND status = 'POSTED'",
            original.id()
        );
        if (markedReversed != 1) {
            throw new AlreadyReversedException(original.id());
        }

        String reversalMemo = command.memo() != null
            ? command.memo()
            : "Reversal of transaction " + original.id();

        InsertedTransaction reversalTx = insertTransaction(
            TransactionStatus.REVERSAL,
            original.id(),
            reversalMemo,
            command.actor()
        );

        List<JournalEntryResult> reversalEntries = new ArrayList<>(originalEntries.size());
        for (JournalEntryResult entry : originalEntries) {
            reversalEntries.add(insertJournalEntry(
                reversalTx.id(),
                entry.accountId(),
                entry.direction().opposite(),
                entry.amountMinor()
            ));
        }

        for (Map.Entry<Long, Long> updated : updatedBalances.entrySet()) {
            updateCachedBalanceIfNonSystem(accounts.get(updated.getKey()), updated.getValue());
        }

        String currency = accounts.values().iterator().next().row().currency();
        long reversedAmountMinor = originalEntries.stream()
            .filter(entry -> entry.direction() == EntryDirection.DEBIT)
            .mapToLong(JournalEntryResult::amountMinor)
            .sum();

        auditService.record(new AuditRecordCommand(
            command.actor(),
            "TRANSACTION_REVERSED",
            "TRANSACTION",
            String.valueOf(reversalTx.id()),
            command.requestId(),
            Map.of(
                "reversesTransactionId", original.id(),
                "reversalTransactionId", reversalTx.id(),
                "amountMinor", reversedAmountMinor,
                "currency", currency
            )
        ));

        outboxService.enqueue(
            "TRANSACTION",
            String.valueOf(reversalTx.id()),
            "TRANSACTION_REVERSED",
            Map.of(
                "transactionId", reversalTx.id(),
                "reversesTransactionId", original.id(),
                "amountMinor", reversedAmountMinor,
                "currency", currency,
                "createdBy", command.actor()
            )
        );

        return new TransactionResult(
            reversalTx.id(),
            TransactionStatus.REVERSAL,
            original.id(),
            reversalMemo,
            command.actor(),
            reversalTx.createdAt(),
            reversalEntries
        );
    }

    private void validateCreateAccountCommand(CreateAccountCommand command) {
        if (command == null) {
            throw new InvalidLedgerRequestException("Create account command must not be null");
        }
        if (command.accountType() == null) {
            throw new InvalidLedgerRequestException("Account type is required");
        }
        if (command.currency() == null || !CURRENCY_PATTERN.matcher(command.currency()).matches()) {
            throw new InvalidLedgerRequestException("Currency must be a 3-letter uppercase ISO code");
        }
        requireIdentifier(command.ownerClientId(), "ownerClientId", MAX_CLIENT_ID_LENGTH);
        requireIdentifier(command.actor(), "actor", MAX_CLIENT_ID_LENGTH);
        if (!userRepository.existsEnabledClientByClientId(command.ownerClientId())) {
            throw new InvalidLedgerRequestException(
                "Unknown or non-client ownerClientId: account owner must be an existing enabled CLIENT user"
            );
        }
    }

    private void validateTransferCommand(TransferCommand command) {
        if (command == null) {
            throw new InvalidLedgerRequestException("Transfer command must not be null");
        }
        requireIdentifier(command.clientId(), "clientId", MAX_CLIENT_ID_LENGTH);
        requireIdentifier(command.idempotencyKey(), "idempotencyKey", MAX_IDEMPOTENCY_KEY_LENGTH);
        if (command.amountMinor() <= 0) {
            throw new InvalidLedgerRequestException("Transfer amount must be positive");
        }
        if (command.sourceAccountId() == command.destinationAccountId()) {
            throw new InvalidLedgerRequestException("Source and destination accounts must differ");
        }
        if (command.memo() != null && command.memo().length() > MAX_MEMO_LENGTH) {
            throw new InvalidLedgerRequestException("Memo exceeds maximum length of " + MAX_MEMO_LENGTH);
        }
    }

    private void validateReverseCommand(ReverseTransactionCommand command) {
        if (command == null) {
            throw new InvalidLedgerRequestException("Reverse transaction command must not be null");
        }
        requireIdentifier(command.actor(), "actor", MAX_CLIENT_ID_LENGTH);
        if (command.memo() != null && command.memo().length() > MAX_MEMO_LENGTH) {
            throw new InvalidLedgerRequestException("Memo exceeds maximum length of " + MAX_MEMO_LENGTH);
        }
    }

    private void requireIdentifier(String value, String fieldName, int maxLength) {
        if (value == null || value.isBlank()) {
            throw new InvalidLedgerRequestException(fieldName + " must not be blank");
        }
        if (value.length() > maxLength) {
            throw new InvalidLedgerRequestException(fieldName + " exceeds max length " + maxLength);
        }
    }

    private AccountResult updateAccountStatus(
        long accountId,
        AccountStatus targetStatus,
        String auditAction,
        String actor,
        String requestId
    ) {
        requireIdentifier(actor, "actor", MAX_CLIENT_ID_LENGTH);

        AccountRow existing = findAccountById(accountId);
        if (existing.system()) {
            throw new InvalidLedgerRequestException("Cannot freeze or unfreeze system account " + accountId);
        }

        AccountRow updated = jdbcTemplate.queryForObject(
            """
            UPDATE accounts
               SET status = ?,
                   updated_at = now()
             WHERE id = ?
            RETURNING id, account_type, currency, owner_client_id, status, is_system, allow_negative, created_at
            """,
            ACCOUNT_ROW_MAPPER,
            targetStatus.name(),
            accountId
        );
        if (updated == null) {
            throw new ResourceNotFoundException("Account " + accountId + " not found");
        }

        CachedBalance cached = findCachedBalance(updated.id());

        auditService.record(new AuditRecordCommand(
            actor,
            auditAction,
            "ACCOUNT",
            String.valueOf(updated.id()),
            requestId,
            Map.of("status", updated.status().name(), "ownerClientId", updated.ownerClientId())
        ));

        return new AccountResult(
            updated.id(),
            updated.accountType(),
            updated.currency(),
            updated.ownerClientId(),
            updated.status(),
            updated.system(),
            updated.allowNegative(),
            cached.balanceMinor(),
            updated.createdAt()
        );
    }

    private AccountRow findAccountById(long accountId) {
        List<AccountRow> rows = jdbcTemplate.query(
            """
            SELECT id, account_type, currency, owner_client_id, status, is_system, allow_negative, created_at
              FROM accounts
             WHERE id = ?
            """,
            ACCOUNT_ROW_MAPPER,
            accountId
        );
        if (rows.isEmpty()) {
            throw new ResourceNotFoundException("Account " + accountId + " not found");
        }
        return rows.getFirst();
    }

    private Map<Long, LoadedAccount> loadAndLockAccounts(Collection<Long> accountIds) {
        Set<Long> uniqueIds = new LinkedHashSet<>(accountIds);
        Map<Long, Boolean> systemFlags = new LinkedHashMap<>();

        // Inspect is_system without taking locks so we never lock system/funding accounts.
        for (Long id : uniqueIds) {
            List<Boolean> flags = jdbcTemplate.query(
                "SELECT is_system FROM accounts WHERE id = ?",
                (rs, rowNum) -> rs.getBoolean("is_system"),
                id
            );
            if (flags.isEmpty()) {
                throw new ResourceNotFoundException("Account " + id + " not found");
            }
            systemFlags.put(id, flags.getFirst());
        }

        List<Long> nonSystemIds = systemFlags.entrySet().stream()
            .filter(entry -> !entry.getValue())
            .map(Map.Entry::getKey)
            .sorted()
            .toList();

        List<Long> systemIds = systemFlags.entrySet().stream()
            .filter(Map.Entry::getValue)
            .map(Map.Entry::getKey)
            .toList();

        Map<Long, LoadedAccount> loaded = new LinkedHashMap<>();

        // Lock non-system accounts strictly in ascending id order to prevent deadlocks.
        for (Long id : nonSystemIds) {
            AccountRow row = jdbcTemplate.queryForObject(
                """
                SELECT id, account_type, currency, owner_client_id, status, is_system, allow_negative, created_at
                  FROM accounts
                 WHERE id = ?
                   FOR UPDATE
                """,
                ACCOUNT_ROW_MAPPER,
                id
            );
            if (row == null) {
                throw new ResourceNotFoundException("Account " + id + " not found");
            }
            CachedBalance cached = findCachedBalance(id);
            loaded.put(id, new LoadedAccount(row, BigInteger.valueOf(cached.balanceMinor()), cached.version()));
        }

        for (Long id : systemIds) {
            AccountRow row = findAccountById(id);
            // System accounts with allow_negative never sum journal history during transfer/reversal.
            BigInteger balance = row.allowNegative() ? BigInteger.ZERO : deriveSystemBalance(id);
            loaded.put(id, new LoadedAccount(row, balance, null));
        }

        return loaded;
    }

    private CachedBalance findCachedBalance(long accountId) {
        List<CachedBalance> rows = jdbcTemplate.query(
            "SELECT balance_minor, version FROM account_balances WHERE account_id = ?",
            (rs, rowNum) -> new CachedBalance(rs.getLong("balance_minor"), rs.getLong("version")),
            accountId
        );
        if (rows.isEmpty()) {
            throw new IllegalStateException("Missing cached account_balances row for account " + accountId);
        }
        return rows.getFirst();
    }

    private BigInteger deriveSystemBalance(long accountId) {
        BigDecimal sum = jdbcTemplate.queryForObject(
            """
            SELECT COALESCE(SUM(CASE WHEN direction = 'CREDIT' THEN amount_minor ELSE -amount_minor END), 0)
              FROM journal_entries
             WHERE account_id = ?
            """,
            BigDecimal.class,
            accountId
        );
        return sum == null ? BigInteger.ZERO : sum.toBigIntegerExact();
    }

    private long toExactLong(BigInteger value, long accountId) {
        if (value.compareTo(MIN_LONG) < 0 || value.compareTo(MAX_LONG) > 0) {
            throw new LedgerOverflowException("Balance overflow for account " + accountId);
        }
        return value.longValueExact();
    }

    private void requireActiveAccount(AccountRow account) {
        if (account.status() == AccountStatus.FROZEN) {
            throw new AccountFrozenException(account.id());
        }
    }

    private long computeUpdatedBalance(LoadedAccount account, long signedDelta) {
        return computeUpdatedBalance(account, BigInteger.valueOf(signedDelta));
    }

    private long computeUpdatedBalance(LoadedAccount account, BigInteger signedDelta) {
        if (account.row().system() && account.row().allowNegative()) {
            return 0L;
        }
        BigInteger next = account.balanceMinor().add(signedDelta);
        long nextLong = toExactLong(next, account.row().id());
        if (!account.row().allowNegative() && nextLong < 0) {
            throw new InsufficientFundsException(
                "Insufficient funds on account " + account.row().id()
            );
        }
        return nextLong;
    }

    private void updateCachedBalanceIfNonSystem(LoadedAccount account, long newBalance) {
        if (account.row().system()) {
            return;
        }
        int updated = jdbcTemplate.update(
            """
            UPDATE account_balances
               SET balance_minor = ?,
                   version = version + 1,
                   updated_at = now()
             WHERE account_id = ?
               AND version = ?
            """,
            newBalance,
            account.row().id(),
            account.cachedVersion()
        );
        if (updated != 1) {
            throw new IllegalStateException(
                "Expected 1 account_balances row updated for account " + account.row().id()
            );
        }
    }

    private InsertedTransaction insertTransaction(
        TransactionStatus status,
        Long reversesId,
        String memo,
        String createdBy
    ) {
        InsertedTransaction inserted = jdbcTemplate.queryForObject(
            """
            INSERT INTO transactions (status, reverses_id, memo, created_by, created_at)
            VALUES (?, ?, ?, ?, clock_timestamp())
            RETURNING id, created_at
            """,
            (rs, rowNum) -> new InsertedTransaction(
                rs.getLong("id"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant()
            ),
            status.name(),
            reversesId,
            memo,
            createdBy
        );
        if (inserted == null) {
            throw new IllegalStateException("Failed to insert transaction");
        }
        return inserted;
    }

    private JournalEntryResult insertJournalEntry(
        long transactionId,
        long accountId,
        EntryDirection direction,
        long amountMinor
    ) {
        Long entryId = jdbcTemplate.queryForObject(
            """
            INSERT INTO journal_entries (transaction_id, account_id, direction, amount_minor)
            VALUES (?, ?, ?, ?)
            RETURNING id
            """,
            Long.class,
            transactionId,
            accountId,
            direction.name(),
            amountMinor
        );
        if (entryId == null) {
            throw new IllegalStateException("Failed to insert journal_entry");
        }
        return new JournalEntryResult(entryId, accountId, direction, amountMinor);
    }

    private OriginalTransaction lockOriginalTransaction(long transactionId) {
        List<OriginalTransaction> rows = jdbcTemplate.query(
            """
            SELECT id, status
              FROM transactions
             WHERE id = ?
               FOR UPDATE
            """,
            (rs, rowNum) -> new OriginalTransaction(
                rs.getLong("id"),
                TransactionStatus.valueOf(rs.getString("status"))
            ),
            transactionId
        );
        if (rows.isEmpty()) {
            throw new ResourceNotFoundException("Transaction " + transactionId + " not found");
        }
        return rows.getFirst();
    }

    private List<JournalEntryResult> loadJournalEntries(long transactionId) {
        return jdbcTemplate.query(
            """
            SELECT id, account_id, direction, amount_minor
              FROM journal_entries
             WHERE transaction_id = ?
             ORDER BY id ASC
            """,
            (rs, rowNum) -> new JournalEntryResult(
                rs.getLong("id"),
                rs.getLong("account_id"),
                EntryDirection.valueOf(rs.getString("direction")),
                rs.getLong("amount_minor")
            ),
            transactionId
        );
    }

    public record AccountOwnership(long accountId, String ownerClientId, boolean system) {
    }

    private record AccountRow(
        long id,
        AccountType accountType,
        String currency,
        String ownerClientId,
        AccountStatus status,
        boolean system,
        boolean allowNegative,
        Instant createdAt
    ) {
    }

    private record CachedBalance(long balanceMinor, long version) {
    }

    private record LoadedAccount(AccountRow row, BigInteger balanceMinor, Long cachedVersion) {
    }

    private record InsertedTransaction(long id, Instant createdAt) {
    }

    private record OriginalTransaction(long id, TransactionStatus status) {
    }
}
