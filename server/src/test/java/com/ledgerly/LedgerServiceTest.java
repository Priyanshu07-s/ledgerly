package com.ledgerly;

import com.ledgerly.ledger.AccountBalanceResult;
import com.ledgerly.ledger.AccountFrozenException;
import com.ledgerly.ledger.AccountResult;
import com.ledgerly.ledger.AccountStatus;
import com.ledgerly.ledger.AccountType;
import com.ledgerly.ledger.AlreadyReversedException;
import com.ledgerly.ledger.CreateAccountCommand;
import com.ledgerly.ledger.EntryDirection;
import com.ledgerly.ledger.IdempotencyConflictException;
import com.ledgerly.ledger.InsufficientFundsException;
import com.ledgerly.ledger.InvalidLedgerRequestException;
import com.ledgerly.ledger.LedgerConstants;
import com.ledgerly.ledger.LedgerOverflowException;
import com.ledgerly.ledger.LedgerService;
import com.ledgerly.ledger.OutboxService;
import com.ledgerly.ledger.ResourceNotFoundException;
import com.ledgerly.ledger.ReverseTransactionCommand;
import com.ledgerly.ledger.TransactionResult;
import com.ledgerly.ledger.TransactionStatus;
import com.ledgerly.ledger.TransferCommand;
import com.ledgerly.security.UserRepository;
import com.ledgerly.support.TestAuthClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;

@SpringBootTest
@ActiveProfiles("test")
class LedgerServiceTest {

    @Autowired
    private LedgerService ledgerService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private UserRepository userRepository;

    @MockitoSpyBean
    private OutboxService outboxService;

    @AfterEach
    void resetSpies() {
        Mockito.reset(outboxService);
    }

    @Test
    void createsAccountWithZeroCachedBalanceAndAuditRow() {
        TestAuthClient.ensureClientUser(userRepository, "client-a");
        String reqId = "req-" + UUID.randomUUID();
        AccountResult created = ledgerService.createAccount(
            new CreateAccountCommand(AccountType.CUSTOMER_WALLET, "USD", "client-a", "client-a", reqId)
        );

        assertThat(created.id()).isGreaterThan(LedgerConstants.SYSTEM_FUNDING_ACCOUNT_ID);
        assertThat(created.accountType()).isEqualTo(AccountType.CUSTOMER_WALLET);
        assertThat(created.currency()).isEqualTo("USD");
        assertThat(created.ownerClientId()).isEqualTo("client-a");
        assertThat(created.status()).isEqualTo(AccountStatus.ACTIVE);
        assertThat(created.system()).isFalse();
        assertThat(created.allowNegative()).isFalse();
        assertThat(created.balanceMinor()).isZero();

        AccountBalanceResult balance = ledgerService.getAccountBalance(created.id());
        assertThat(balance.balanceMinor()).isZero();
        assertThat(balance.cachedVersion()).isEqualTo(0L);
        assertThat(balance.system()).isFalse();

        Integer auditCount = jdbcTemplate.queryForObject(
            """
            SELECT COUNT(*)
              FROM audit_log
             WHERE action = 'ACCOUNT_CREATED'
               AND entity_type = 'ACCOUNT'
               AND entity_id = ?
               AND request_id = ?
            """,
            Integer.class,
            String.valueOf(created.id()),
            reqId
        );
        assertThat(auditCount).isEqualTo(1);
    }

    @Test
    void rejectsInvalidAccountCreationAndQueriesForMissingAccount() {
        long countBefore = tableCount("accounts");

        assertThatThrownBy(() -> ledgerService.createAccount(
            new CreateAccountCommand(AccountType.CUSTOMER_WALLET, "usd", "client-a", "client-a", null)
        )).isInstanceOf(InvalidLedgerRequestException.class);

        assertThatThrownBy(() -> ledgerService.createAccount(
            new CreateAccountCommand(null, "USD", "client-a", "client-a", null)
        )).isInstanceOf(InvalidLedgerRequestException.class);

        assertThatThrownBy(() -> ledgerService.createAccount(
            new CreateAccountCommand(AccountType.CUSTOMER_WALLET, "USD", " ", "client-a", null)
        )).isInstanceOf(InvalidLedgerRequestException.class);

        assertThat(tableCount("accounts")).isEqualTo(countBefore);

        assertThatThrownBy(() -> ledgerService.getAccountBalance(999_999L))
            .isInstanceOf(ResourceNotFoundException.class);
    }

    @Test
    void postsTransferFromFundingAndBetweenWalletsWithAuditOutboxAndIdempotency() {
        AccountResult alice = createUsdWallet("alice");
        AccountResult bob = createUsdWallet("bob");
        long fundingBefore = ledgerService.getAccountBalance(LedgerConstants.SYSTEM_FUNDING_ACCOUNT_ID).balanceMinor();
        assertThat(ledgerService.getAccountBalance(LedgerConstants.SYSTEM_FUNDING_ACCOUNT_ID).cachedVersion()).isNull();

        TransactionResult deposit = ledgerService.transfer(new TransferCommand(
            "admin",
            uniqueKey(),
            LedgerConstants.SYSTEM_FUNDING_ACCOUNT_ID,
            alice.id(),
            10_000L,
            "initial deposit",
            "req-dep-1"
        ));

        assertThat(deposit.status()).isEqualTo(TransactionStatus.POSTED);
        assertThat(deposit.entries()).hasSize(2);
        assertThat(deposit.entries().get(0).accountId()).isEqualTo(LedgerConstants.SYSTEM_FUNDING_ACCOUNT_ID);
        assertThat(deposit.entries().get(0).direction()).isEqualTo(EntryDirection.DEBIT);
        assertThat(deposit.entries().get(0).amountMinor()).isEqualTo(10_000L);
        assertThat(deposit.entries().get(1).accountId()).isEqualTo(alice.id());
        assertThat(deposit.entries().get(1).direction()).isEqualTo(EntryDirection.CREDIT);
        assertThat(deposit.entries().get(1).amountMinor()).isEqualTo(10_000L);

        assertThat(ledgerService.getAccountBalance(LedgerConstants.SYSTEM_FUNDING_ACCOUNT_ID).balanceMinor())
            .isEqualTo(fundingBefore - 10_000L);
        assertThat(ledgerService.getAccountBalance(alice.id()).balanceMinor()).isEqualTo(10_000L);
        assertThat(ledgerService.getAccountBalance(alice.id()).cachedVersion()).isEqualTo(1L);

        // Transfer from higher ID (bob or alice depending on sequence) and back to verify ascending lock order works either way
        TransactionResult payment = ledgerService.transfer(new TransferCommand(
            "alice",
            uniqueKey(),
            alice.id(),
            bob.id(),
            3_500L,
            "alice to bob",
            "req-pay-1"
        ));

        assertThat(ledgerService.getAccountBalance(alice.id()).balanceMinor()).isEqualTo(6_500L);
        assertThat(ledgerService.getAccountBalance(alice.id()).cachedVersion()).isEqualTo(2L);
        assertThat(ledgerService.getAccountBalance(bob.id()).balanceMinor()).isEqualTo(3_500L);
        assertThat(ledgerService.getAccountBalance(bob.id()).cachedVersion()).isEqualTo(1L);

        // Reverse-id-order transfer (bob.id() > alice.id()) verifies ascending lock sorting
        TransactionResult returnPayment = ledgerService.transfer(new TransferCommand(
            "bob",
            uniqueKey(),
            bob.id(),
            alice.id(),
            500L,
            "bob to alice",
            "req-pay-2"
        ));
        assertThat(returnPayment.status()).isEqualTo(TransactionStatus.POSTED);
        assertThat(ledgerService.getAccountBalance(alice.id()).balanceMinor()).isEqualTo(7_000L);
        assertThat(ledgerService.getAccountBalance(bob.id()).balanceMinor()).isEqualTo(3_000L);

        // Verify funding account still has no cached balance row
        Integer fundingCachedRows = jdbcTemplate.queryForObject(
            "SELECT COUNT(*) FROM account_balances WHERE account_id = ?",
            Integer.class,
            LedgerConstants.SYSTEM_FUNDING_ACCOUNT_ID
        );
        assertThat(fundingCachedRows).isZero();

        // Verify audit and outbox rows committed for the transfer
        Integer auditRows = jdbcTemplate.queryForObject(
            "SELECT COUNT(*) FROM audit_log WHERE action = 'TRANSFER_POSTED' AND entity_id = ?",
            Integer.class,
            String.valueOf(payment.id())
        );
        assertThat(auditRows).isEqualTo(1);

        Map<String, Object> outbox = jdbcTemplate.queryForMap(
            "SELECT aggregate_type, event_type, status FROM outbox_events WHERE aggregate_id = ?",
            String.valueOf(payment.id())
        );
        assertThat(outbox.get("aggregate_type")).isEqualTo("TRANSACTION");
        assertThat(outbox.get("event_type")).isEqualTo("TRANSFER_POSTED");
        assertThat(outbox.get("status")).isEqualTo("PENDING");
    }

    @Test
    void rejectsInvalidTransfersAndStoresNothingSoSameKeyCanRetry() {
        AccountResult usdA = createUsdWallet("client-1");
        TestAuthClient.ensureClientUser(userRepository, "client2", "client-2");
        AccountResult usdB = createUsdWallet("client-2");
        TestAuthClient.ensureClientUser(userRepository, "client-3");
        AccountResult eurAccount = ledgerService.createAccount(
            new CreateAccountCommand(AccountType.CUSTOMER_WALLET, "EUR", "client-3", "client-3", null)
        );
        AccountResult frozenAccount = createUsdWallet("client-frozen");
        jdbcTemplate.update("UPDATE accounts SET status = 'FROZEN' WHERE id = ?", frozenAccount.id());

        fundAccount(usdA.id(), 500L);

        long txBefore = tableCount("transactions");
        long entriesBefore = tableCount("journal_entries");
        long auditBefore = tableCount("audit_log");
        long outboxBefore = tableCount("outbox_events");
        long idempBefore = tableCount("idempotency_records");

        // Non-positive amount
        assertThatThrownBy(() -> ledgerService.transfer(
            new TransferCommand("client-1", uniqueKey(), usdA.id(), usdB.id(), 0L, null, null)
        )).isInstanceOf(InvalidLedgerRequestException.class);

        assertThatThrownBy(() -> ledgerService.transfer(
            new TransferCommand("client-1", uniqueKey(), usdA.id(), usdB.id(), -50L, null, null)
        )).isInstanceOf(InvalidLedgerRequestException.class);

        // Same source and destination
        assertThatThrownBy(() -> ledgerService.transfer(
            new TransferCommand("client-1", uniqueKey(), usdA.id(), usdA.id(), 100L, null, null)
        )).isInstanceOf(InvalidLedgerRequestException.class);

        // Missing account
        assertThatThrownBy(() -> ledgerService.transfer(
            new TransferCommand("client-1", uniqueKey(), usdA.id(), 999_999L, 100L, null, null)
        )).isInstanceOf(ResourceNotFoundException.class);

        // Currency mismatch
        assertThatThrownBy(() -> ledgerService.transfer(
            new TransferCommand("client-1", uniqueKey(), usdA.id(), eurAccount.id(), 100L, null, null)
        )).isInstanceOf(InvalidLedgerRequestException.class);

        // Frozen source and frozen destination
        assertThatThrownBy(() -> ledgerService.transfer(
            new TransferCommand("client-frozen", uniqueKey(), frozenAccount.id(), usdB.id(), 100L, null, null)
        )).isInstanceOf(AccountFrozenException.class);

        assertThatThrownBy(() -> ledgerService.transfer(
            new TransferCommand("client-1", uniqueKey(), usdA.id(), frozenAccount.id(), 100L, null, null)
        )).isInstanceOf(AccountFrozenException.class);

        // Insufficient funds using a specific key that we will later retry after funding
        String retryableKey = uniqueKey();
        assertThatThrownBy(() -> ledgerService.transfer(
            new TransferCommand("client-1", retryableKey, usdA.id(), usdB.id(), 1_000L, "retryable", null)
        )).isInstanceOf(InsufficientFundsException.class);

        // Verify none of the rejected requests stored anything
        assertThat(tableCount("transactions")).isEqualTo(txBefore);
        assertThat(tableCount("journal_entries")).isEqualTo(entriesBefore);
        assertThat(tableCount("audit_log")).isEqualTo(auditBefore);
        assertThat(tableCount("outbox_events")).isEqualTo(outboxBefore);
        assertThat(tableCount("idempotency_records")).isEqualTo(idempBefore);

        // Top up usdA and verify the previously rejected idempotency key can now succeed
        fundAccount(usdA.id(), 600L);
        TransactionResult retried = ledgerService.transfer(
            new TransferCommand("client-1", retryableKey, usdA.id(), usdB.id(), 1_000L, "retryable", null)
        );
        assertThat(retried.status()).isEqualTo(TransactionStatus.POSTED);
        assertThat(ledgerService.getAccountBalance(usdA.id()).balanceMinor()).isEqualTo(100L);
        assertThat(ledgerService.getAccountBalance(usdB.id()).balanceMinor()).isEqualTo(1_000L);
    }

    @Test
    void rejectsBalanceOverflow() {
        AccountResult rich = createUsdWallet("rich");
        long nearMax = Long.MAX_VALUE - 1_000_000L;
        fundAccount(rich.id(), nearMax);

        long txBefore = tableCount("transactions");
        assertThatThrownBy(() -> ledgerService.transfer(new TransferCommand(
            "admin",
            uniqueKey(),
            LedgerConstants.SYSTEM_FUNDING_ACCOUNT_ID,
            rich.id(),
            2_000_000L,
            "overflow",
            null
        ))).isInstanceOf(LedgerOverflowException.class);

        assertThat(tableCount("transactions")).isEqualTo(txBefore);
        assertThat(ledgerService.getAccountBalance(rich.id()).balanceMinor()).isEqualTo(nearMax);

        // Return funds to funding account so subsequent tests are unaffected by near-limit balances
        ledgerService.transfer(new TransferCommand(
            "rich",
            uniqueKey(),
            rich.id(),
            LedgerConstants.SYSTEM_FUNDING_ACCOUNT_ID,
            nearMax,
            "return nearMax",
            null
        ));
        assertThat(ledgerService.getAccountBalance(rich.id()).balanceMinor()).isZero();
    }

    @Test
    void reversesPostedTransactionOnceAndRejectsFrozenOrOverdrawingReversals() {
        AccountResult alice = createUsdWallet("alice-rev");
        AccountResult bob = createUsdWallet("bob-rev");
        fundAccount(alice.id(), 1_000L);

        TransactionResult transfer = ledgerService.transfer(new TransferCommand(
            "alice-rev",
            uniqueKey(),
            alice.id(),
            bob.id(),
            600L,
            "to reverse",
            null
        ));

        // Spend part of bob's funds so reversing 600 would overdraw bob
        AccountResult charlie = createUsdWallet("charlie-rev");
        TransactionResult spend = ledgerService.transfer(new TransferCommand(
            "bob-rev",
            uniqueKey(),
            bob.id(),
            charlie.id(),
            200L,
            "spend",
            null
        ));

        assertThatThrownBy(() -> ledgerService.reverseTransaction(
            new ReverseTransactionCommand(transfer.id(), "admin", "would overdraw", "req-rev-fail")
        )).isInstanceOf(InsufficientFundsException.class);

        // Reverse bob->charlie first so bob has 600 again
        TransactionResult reversedSpend = ledgerService.reverseTransaction(
            new ReverseTransactionCommand(spend.id(), "admin", "undo spend", "req-rev-spend")
        );
        assertThat(reversedSpend.status()).isEqualTo(TransactionStatus.REVERSAL);
        assertThat(reversedSpend.reversesTransactionId()).isEqualTo(spend.id());
        assertThat(ledgerService.getAccountBalance(bob.id()).balanceMinor()).isEqualTo(600L);
        assertThat(ledgerService.getAccountBalance(charlie.id()).balanceMinor()).isZero();

        // Frozen account blocks reversal
        jdbcTemplate.update("UPDATE accounts SET status = 'FROZEN' WHERE id = ?", bob.id());
        assertThatThrownBy(() -> ledgerService.reverseTransaction(
            new ReverseTransactionCommand(transfer.id(), "admin", "frozen", null)
        )).isInstanceOf(AccountFrozenException.class);
        jdbcTemplate.update("UPDATE accounts SET status = 'ACTIVE' WHERE id = ?", bob.id());

        // Reversing a REVERSAL transaction itself is rejected
        assertThatThrownBy(() -> ledgerService.reverseTransaction(
            new ReverseTransactionCommand(reversedSpend.id(), "admin", null, null)
        )).isInstanceOf(InvalidLedgerRequestException.class);

        // Reversing a non-existent transaction is rejected
        assertThatThrownBy(() -> ledgerService.reverseTransaction(
            new ReverseTransactionCommand(999_999L, "admin", null, null)
        )).isInstanceOf(ResourceNotFoundException.class);

        // Now reverse the original alice->bob transfer
        TransactionResult reversal = ledgerService.reverseTransaction(
            new ReverseTransactionCommand(transfer.id(), "admin", "refund", "req-rev-ok")
        );
        assertThat(reversal.status()).isEqualTo(TransactionStatus.REVERSAL);
        assertThat(reversal.reversesTransactionId()).isEqualTo(transfer.id());
        assertThat(reversal.entries()).hasSize(2);
        assertThat(ledgerService.getAccountBalance(alice.id()).balanceMinor()).isEqualTo(1_000L);
        assertThat(ledgerService.getAccountBalance(bob.id()).balanceMinor()).isZero();

        String originalStatus = jdbcTemplate.queryForObject(
            "SELECT status FROM transactions WHERE id = ?",
            String.class,
            transfer.id()
        );
        assertThat(originalStatus).isEqualTo("REVERSED");

        // Second reversal attempt is rejected
        assertThatThrownBy(() -> ledgerService.reverseTransaction(
            new ReverseTransactionCommand(transfer.id(), "admin", "double reverse", null)
        )).isInstanceOf(AlreadyReversedException.class);

        Integer revAuditCount = jdbcTemplate.queryForObject(
            "SELECT COUNT(*) FROM audit_log WHERE action = 'TRANSACTION_REVERSED' AND entity_id = ?",
            Integer.class,
            String.valueOf(reversal.id())
        );
        assertThat(revAuditCount).isEqualTo(1);

        Integer revOutboxCount = jdbcTemplate.queryForObject(
            "SELECT COUNT(*) FROM outbox_events WHERE event_type = 'TRANSACTION_REVERSED' AND aggregate_id = ?",
            Integer.class,
            String.valueOf(reversal.id())
        );
        assertThat(revOutboxCount).isEqualTo(1);
    }

    @Test
    void replaysIdempotentTransferAndRejectsMismatchedBodyAndScopesByClient() {
        AccountResult a = createUsdWallet("idemp-a");
        AccountResult b = createUsdWallet("idemp-b");
        fundAccount(a.id(), 1_000L);

        String sharedKey = uniqueKey();
        TransferCommand firstCmd = new TransferCommand("client-1", sharedKey, a.id(), b.id(), 250L, "memo-1", "r1");
        TransactionResult first = ledgerService.transfer(firstCmd);

        long txAfterFirst = tableCount("transactions");
        long auditAfterFirst = tableCount("audit_log");
        long outboxAfterFirst = tableCount("outbox_events");

        // Same client, same key, same body -> returns stored response without mutating state
        TransactionResult replay = ledgerService.transfer(
            new TransferCommand("client-1", sharedKey, a.id(), b.id(), 250L, "memo-1", "r2")
        );
        assertThat(replay).isEqualTo(first);
        assertThat(tableCount("transactions")).isEqualTo(txAfterFirst);
        assertThat(tableCount("audit_log")).isEqualTo(auditAfterFirst);
        assertThat(tableCount("outbox_events")).isEqualTo(outboxAfterFirst);
        assertThat(ledgerService.getAccountBalance(a.id()).balanceMinor()).isEqualTo(750L);

        // Same client, same key, different body -> IdempotencyConflictException
        assertThatThrownBy(() -> ledgerService.transfer(
            new TransferCommand("client-1", sharedKey, a.id(), b.id(), 251L, "memo-1", "r3")
        )).isInstanceOf(IdempotencyConflictException.class);

        assertThatThrownBy(() -> ledgerService.transfer(
            new TransferCommand("client-1", sharedKey, a.id(), b.id(), 250L, "memo-2", "r4")
        )).isInstanceOf(IdempotencyConflictException.class);

        // Different client with the same key executes independently
        TransactionResult otherClientTx = ledgerService.transfer(
            new TransferCommand("client-2", sharedKey, a.id(), b.id(), 100L, "memo-1", "r5")
        );
        assertThat(otherClientTx.id()).isNotEqualTo(first.id());
        assertThat(ledgerService.getAccountBalance(a.id()).balanceMinor()).isEqualTo(650L);
        assertThat(ledgerService.getAccountBalance(b.id()).balanceMinor()).isEqualTo(350L);
    }

    @Test
    void concurrentDuplicateWaitsForClaimerAndReturnsStoredResponse() throws Exception {
        AccountResult a = createUsdWallet("conc-a");
        AccountResult b = createUsdWallet("conc-b");
        fundAccount(a.id(), 1_000L);

        CountDownLatch enteredOutbox = new CountDownLatch(1);
        CountDownLatch releaseOutbox = new CountDownLatch(1);

        doAnswer(invocation -> {
            enteredOutbox.countDown();
            if (!releaseOutbox.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Timed out waiting to release first transfer");
            }
            return invocation.callRealMethod();
        }).when(outboxService).enqueue(anyString(), anyString(), anyString(), anyMap());

        String key = uniqueKey();
        TransferCommand cmd = new TransferCommand("conc-client", key, a.id(), b.id(), 400L, "conc", "req-c");
        long txBefore = tableCount("transactions");

        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<TransactionResult> firstFuture = pool.submit(() -> ledgerService.transfer(cmd));
            assertThat(enteredOutbox.await(10, TimeUnit.SECONDS)).isTrue();

            // Second request enters while first holds uncommitted idempotency claim; must block until commit
            Future<TransactionResult> secondFuture = pool.submit(() -> ledgerService.transfer(cmd));
            Thread.sleep(200);
            assertThat(secondFuture.isDone()).isFalse();

            releaseOutbox.countDown();

            TransactionResult first = firstFuture.get(10, TimeUnit.SECONDS);
            TransactionResult second = secondFuture.get(10, TimeUnit.SECONDS);

            assertThat(second).isEqualTo(first);
            assertThat(tableCount("transactions")).isEqualTo(txBefore + 1);
            assertThat(ledgerService.getAccountBalance(a.id()).balanceMinor()).isEqualTo(600L);
            assertThat(ledgerService.getAccountBalance(b.id()).balanceMinor()).isEqualTo(400L);
        }
    }

    @Test
    void fundingAccountIsNotLockedDuringConcurrentTransfer() throws Exception {
        AccountResult a = createUsdWallet("fund-a");
        AccountResult b = createUsdWallet("fund-b");

        CountDownLatch enteredOutbox = new CountDownLatch(1);
        CountDownLatch releaseOutbox = new CountDownLatch(1);

        doAnswer(invocation -> {
            if (enteredOutbox.getCount() > 0) {
                enteredOutbox.countDown();
                if (!releaseOutbox.await(10, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Timed out waiting to release funding transfer");
                }
            }
            return invocation.callRealMethod();
        }).when(outboxService).enqueue(anyString(), anyString(), anyString(), anyMap());

        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<TransactionResult> first = pool.submit(() -> ledgerService.transfer(new TransferCommand(
                "admin", uniqueKey(), LedgerConstants.SYSTEM_FUNDING_ACCOUNT_ID, a.id(), 200L, "f1", null
            )));
            assertThat(enteredOutbox.await(10, TimeUnit.SECONDS)).isTrue();

            // Second funding transfer to a different destination completes without waiting on account 1
            Future<TransactionResult> second = pool.submit(() -> ledgerService.transfer(new TransferCommand(
                "admin", uniqueKey(), LedgerConstants.SYSTEM_FUNDING_ACCOUNT_ID, b.id(), 300L, "f2", null
            )));
            TransactionResult secondResult = second.get(5, TimeUnit.SECONDS);
            assertThat(secondResult.status()).isEqualTo(TransactionStatus.POSTED);

            releaseOutbox.countDown();
            TransactionResult firstResult = first.get(5, TimeUnit.SECONDS);
            assertThat(firstResult.status()).isEqualTo(TransactionStatus.POSTED);
        }
    }

    @Test
    void forcedMidTransferFailureRollsBackAllStateAtomically() {
        AccountResult a = createUsdWallet("fail-a");
        AccountResult b = createUsdWallet("fail-b");
        fundAccount(a.id(), 1_000L);

        long txBefore = tableCount("transactions");
        long entriesBefore = tableCount("journal_entries");
        long auditBefore = tableCount("audit_log");
        long outboxBefore = tableCount("outbox_events");
        long idempBefore = tableCount("idempotency_records");
        AccountBalanceResult aBefore = ledgerService.getAccountBalance(a.id());
        AccountBalanceResult bBefore = ledgerService.getAccountBalance(b.id());

        doThrow(new IllegalStateException("Simulated mid-transfer failure"))
            .when(outboxService).enqueue(anyString(), anyString(), anyString(), anyMap());

        String key = uniqueKey();
        TransferCommand cmd = new TransferCommand("fail-client", key, a.id(), b.id(), 300L, "will fail", "req-fail");

        assertThatThrownBy(() -> ledgerService.transfer(cmd))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("Simulated mid-transfer failure");

        // Zero partial data across every table
        assertThat(tableCount("transactions")).isEqualTo(txBefore);
        assertThat(tableCount("journal_entries")).isEqualTo(entriesBefore);
        assertThat(tableCount("audit_log")).isEqualTo(auditBefore);
        assertThat(tableCount("outbox_events")).isEqualTo(outboxBefore);
        assertThat(tableCount("idempotency_records")).isEqualTo(idempBefore);

        AccountBalanceResult aAfterFail = ledgerService.getAccountBalance(a.id());
        AccountBalanceResult bAfterFail = ledgerService.getAccountBalance(b.id());
        assertThat(aAfterFail.balanceMinor()).isEqualTo(aBefore.balanceMinor());
        assertThat(aAfterFail.cachedVersion()).isEqualTo(aBefore.cachedVersion());
        assertThat(bAfterFail.balanceMinor()).isEqualTo(bBefore.balanceMinor());
        assertThat(bAfterFail.cachedVersion()).isEqualTo(bBefore.cachedVersion());

        // Reset spy and verify the same idempotency key now succeeds cleanly
        Mockito.reset(outboxService);
        TransactionResult recovered = ledgerService.transfer(cmd);
        assertThat(recovered.status()).isEqualTo(TransactionStatus.POSTED);
        assertThat(ledgerService.getAccountBalance(a.id()).balanceMinor()).isEqualTo(700L);
        assertThat(ledgerService.getAccountBalance(b.id()).balanceMinor()).isEqualTo(300L);
    }

    private AccountResult createUsdWallet(String ownerClientId) {
        TestAuthClient.ensureClientUser(userRepository, ownerClientId);
        return ledgerService.createAccount(
            new CreateAccountCommand(AccountType.CUSTOMER_WALLET, "USD", ownerClientId, ownerClientId, null)
        );
    }

    private void fundAccount(long destinationAccountId, long amountMinor) {
        ledgerService.transfer(new TransferCommand(
            "admin",
            uniqueKey(),
            LedgerConstants.SYSTEM_FUNDING_ACCOUNT_ID,
            destinationAccountId,
            amountMinor,
            "seed funds",
            null
        ));
    }

    private String uniqueKey() {
        return "key-" + UUID.randomUUID();
    }

    private long tableCount(String tableName) {
        Long count = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM " + tableName, Long.class);
        return count == null ? 0L : count;
    }
}
