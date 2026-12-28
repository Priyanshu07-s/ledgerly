package com.ledgerly.risk;

import com.ledgerly.ledger.LedgerConstants;
import com.ledgerly.risk.SyntheticScenarioDataset.Scenario;
import com.ledgerly.risk.SyntheticScenarioDataset.TransferStep;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.ObjectMapper;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@ActiveProfiles("test")
class RiskScoringAndHeldoutTest {

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private RiskScoringService riskScoringService;

    @Test
    void evaluateHeldoutSetSyntheticPrecisionAndRecall() throws Exception {
        List<Scenario> heldout = SyntheticScenarioDataset.load(objectMapper, SyntheticScenarioDataset.HELDOUT_RESOURCE);

        int tp = 0;
        int fp = 0;
        int tn = 0;
        int fn = 0;

        for (Scenario scenario : heldout) {
            long candidateTxId = seedScenarioTransaction(jdbcTemplate, scenario);
            RiskAssessmentResult assessment = riskScoringService.assessAndRecord(candidateTxId);
            boolean predictedHigh = assessment.riskLevel() == RiskLevel.HIGH;

            if (scenario.expectedHighRisk() && predictedHigh) {
                tp++;
            } else if (!scenario.expectedHighRisk() && predictedHigh) {
                fp++;
                System.out.printf(Locale.ROOT, "[HELDOUT-FP] %s (%s) score=%d level=%s reasons=%s%n",
                    scenario.id(), scenario.description(), assessment.score(), assessment.riskLevel(), assessment.reasons());
            } else if (!scenario.expectedHighRisk() && !predictedHigh) {
                tn++;
            } else {
                fn++;
                System.out.printf(Locale.ROOT, "[HELDOUT-FN] %s (%s) score=%d level=%s reasons=%s%n",
                    scenario.id(), scenario.description(), assessment.score(), assessment.riskLevel(), assessment.reasons());
            }
        }

        double precision = (tp + fp) == 0 ? 0.0 : tp / (double) (tp + fp);
        double recall = (tp + fn) == 0 ? 0.0 : tp / (double) (tp + fn);
        System.out.printf(
            Locale.ROOT,
            "[SYNTHETIC-RULE-CHECK heldout] total=%d tp=%d fp=%d tn=%d fn=%d precision=%.4f recall=%.4f%n",
            heldout.size(), tp, fp, tn, fn, precision, recall
        );

        assertThat(tp).isPositive();
        assertThat(precision).isGreaterThanOrEqualTo(0.85);
        assertThat(recall).isGreaterThanOrEqualTo(0.85);
    }

    @Test
    void assessmentProducesCodeDerivedLevelsAndIgnoresSystemFundingDeposits() {
        long srcWallet = createWallet(jdbcTemplate, "levels-src");
        long knownDest = createWallet(jdbcTemplate, "levels-known");
        long newDest = createWallet(jdbcTemplate, "levels-new");

        // System funding transfer -> always LOW score 0, never queued
        long fundingTxId = insertHistoricalTransfer(
            jdbcTemplate,
            LedgerConstants.SYSTEM_FUNDING_ACCOUNT_ID,
            srcWallet,
            1_000_000L,
            Instant.parse("2026-12-20T10:00:00Z"),
            "funding"
        );
        jdbcTemplate.update(
            "UPDATE account_balances SET balance_minor = balance_minor + ? WHERE account_id = ?",
            1_000_000L,
            srcWallet
        );
        RiskAssessmentResult fundingRisk = riskScoringService.assessAndRecord(fundingTxId);
        assertThat(fundingRisk.score()).isZero();
        assertThat(fundingRisk.riskLevel()).isEqualTo(RiskLevel.LOW);
        assertThat(fundingRisk.signals()).containsEntry("systemFunding", true);

        // Prior normal transfers to knownDest (~$65-$115) so a $100 transfer is well within history (z < 3.0)
        insertHistoricalTransfer(jdbcTemplate, srcWallet, knownDest, 6_500L, Instant.parse("2026-12-21T12:00:00Z"), "p1");
        insertHistoricalTransfer(jdbcTemplate, srcWallet, knownDest, 11_200L, Instant.parse("2026-12-22T12:00:00Z"), "p2");
        insertHistoricalTransfer(jdbcTemplate, srcWallet, knownDest, 8_800L, Instant.parse("2026-12-23T12:00:00Z"), "p3");

        // LOW: repeat counterparty, daytime, non-round, normal amount -> score 0
        long lowTxId = insertHistoricalTransfer(
            jdbcTemplate, srcWallet, knownDest, 8_450L, Instant.parse("2026-12-28T13:00:00Z"), "low"
        );
        RiskAssessmentResult lowRisk = riskScoringService.assessAndRecord(lowTxId);
        assertThat(lowRisk.score()).isZero();
        assertThat(lowRisk.riskLevel()).isEqualTo(RiskLevel.LOW);

        // MEDIUM: new counterparty (20) + round number (15) = 35
        long mediumTxId = insertHistoricalTransfer(
            jdbcTemplate, srcWallet, newDest, 10_000L, Instant.parse("2026-12-28T15:00:00Z"), "medium"
        );
        RiskAssessmentResult mediumRisk = riskScoringService.assessAndRecord(mediumTxId);
        assertThat(mediumRisk.score()).isEqualTo(35);
        assertThat(mediumRisk.riskLevel()).isEqualTo(RiskLevel.MEDIUM);

        Integer reviewItemsCount = jdbcTemplate.queryForObject(
            "SELECT COUNT(*) FROM review_items WHERE transaction_id IN (?, ?, ?)",
            Integer.class,
            fundingTxId, lowTxId, mediumTxId
        );
        assertThat(reviewItemsCount).isZero();

        // HIGH: late-night (15) + new counterparty (20) + round number (15) + z-score spike (25) = 75 -> queued for review
        long highDest = createWallet(jdbcTemplate, "levels-high");
        long highTxId = insertHistoricalTransfer(
            jdbcTemplate, srcWallet, highDest, 300_000L, Instant.parse("2026-12-28T02:00:00Z"), "high"
        );
        RiskAssessmentResult highRisk = riskScoringService.assessAndRecord(highTxId);
        assertThat(highRisk.score()).isEqualTo(75);
        assertThat(highRisk.riskLevel()).isEqualTo(RiskLevel.HIGH);

        Integer queuedHighCount = jdbcTemplate.queryForObject(
            "SELECT COUNT(*) FROM review_items WHERE transaction_id = ? AND status = 'PENDING'",
            Integer.class,
            highTxId
        );
        assertThat(queuedHighCount).isEqualTo(1);
    }

    @Nested
    @SpringBootTest
    @ActiveProfiles("test")
    @TestPropertySource(properties = {
        "ledgerly.risk.time-zone=America/New_York",
        "ledgerly.risk.thresholds.high=40",
        "ledgerly.risk.round-number.divisor-minor=5000",
        "ledgerly.risk.round-number.min-amount-minor=5000"
    })
    class CustomTimezoneAndThresholdConfigTest {

        @Autowired
        private JdbcTemplate customJdbc;

        @Autowired
        private RiskScoringService customRiskService;

        @Test
        void timezoneAndThresholdsAreConfigurable() {
            long src = createWallet(customJdbc, "tz-src");
            long dst = createWallet(customJdbc, "tz-dst");

            insertHistoricalTransfer(
                customJdbc,
                LedgerConstants.SYSTEM_FUNDING_ACCOUNT_ID,
                src,
                100_000L,
                Instant.parse("2026-12-20T10:00:00Z"),
                "seed"
            );

            // 07:30 UTC == 02:30 EST in America/New_York -> triggers unusualHour (15)
            // + newCounterparty (20) + custom roundNumber divisor 5000 (15) = 50 >= custom high threshold 40 -> HIGH
            long txId = insertHistoricalTransfer(
                customJdbc,
                src,
                dst,
                5_000L,
                Instant.parse("2026-12-28T07:30:00Z"),
                "tz-test"
            );

            RiskAssessmentResult result = customRiskService.assessAndRecord(txId);
            assertThat(result.signals()).containsEntry("timeZone", "America/New_York");
            assertThat(result.signals()).containsEntry("localHour", 2);
            assertThat(result.signals()).containsEntry("unusualHour", true);
            assertThat(result.signals()).containsEntry("roundNumber", true);
            assertThat(result.signals()).containsEntry("newCounterparty", true);
            assertThat(result.score()).isEqualTo(50);
            assertThat(result.riskLevel()).isEqualTo(RiskLevel.HIGH);
        }
    }

    static long seedScenarioTransaction(JdbcTemplate jdbcTemplate, Scenario scenario) {
        long sourceAccountId = createWallet(jdbcTemplate, "synth-" + scenario.id() + "-src");
        Map<String, Long> counterpartyAccounts = new HashMap<>();

        long totalSpend = scenario.candidate().amountMinor();
        Instant earliest = scenario.candidate().timestamp();
        for (TransferStep step : scenario.priorOutgoingTransfers()) {
            totalSpend += step.amountMinor();
            if (step.timestamp().isBefore(earliest)) {
                earliest = step.timestamp();
            }
            counterpartyAccounts.computeIfAbsent(
                step.counterpartyKey(),
                k -> createWallet(jdbcTemplate, "synth-" + scenario.id() + "-" + k)
            );
        }
        long destId = counterpartyAccounts.computeIfAbsent(
            scenario.candidate().counterpartyKey(),
            k -> createWallet(jdbcTemplate, "synth-" + scenario.id() + "-" + k)
        );

        long initialFunding = totalSpend + 100_000L;
        insertHistoricalTransfer(
            jdbcTemplate,
            LedgerConstants.SYSTEM_FUNDING_ACCOUNT_ID,
            sourceAccountId,
            initialFunding,
            earliest.minus(Duration.ofDays(30)),
            "synth-seed"
        );
        jdbcTemplate.update(
            "UPDATE account_balances SET balance_minor = balance_minor + ? WHERE account_id = ?",
            initialFunding,
            sourceAccountId
        );

        for (TransferStep step : scenario.priorOutgoingTransfers()) {
            long cpAccount = counterpartyAccounts.get(step.counterpartyKey());
            insertHistoricalTransfer(jdbcTemplate, sourceAccountId, cpAccount, step.amountMinor(), step.timestamp(), "synth-prior");
            jdbcTemplate.update(
                "UPDATE account_balances SET balance_minor = balance_minor - ? WHERE account_id = ?",
                step.amountMinor(),
                sourceAccountId
            );
            jdbcTemplate.update(
                "UPDATE account_balances SET balance_minor = balance_minor + ? WHERE account_id = ?",
                step.amountMinor(),
                cpAccount
            );
        }

        long candidateTxId = insertHistoricalTransfer(
            jdbcTemplate,
            sourceAccountId,
            destId,
            scenario.candidate().amountMinor(),
            scenario.candidate().timestamp(),
            "synth-candidate-" + scenario.id()
        );
        jdbcTemplate.update(
            "UPDATE account_balances SET balance_minor = balance_minor - ? WHERE account_id = ?",
            scenario.candidate().amountMinor(),
            sourceAccountId
        );
        jdbcTemplate.update(
            "UPDATE account_balances SET balance_minor = balance_minor + ? WHERE account_id = ?",
            scenario.candidate().amountMinor(),
            destId
        );
        return candidateTxId;
    }

    private static long createWallet(JdbcTemplate jdbcTemplate, String ownerClientId) {
        Long id = jdbcTemplate.queryForObject(
            """
            INSERT INTO accounts (account_type, currency, owner_client_id, status, is_system, allow_negative)
            VALUES ('CUSTOMER_WALLET', 'USD', ?, 'ACTIVE', FALSE, FALSE)
            RETURNING id
            """,
            Long.class,
            ownerClientId
        );
        jdbcTemplate.update(
            "INSERT INTO account_balances (account_id, balance_minor, version) VALUES (?, 0, 0)",
            id
        );
        return id;
    }

    private static long insertHistoricalTransfer(
        JdbcTemplate jdbcTemplate,
        long sourceId,
        long destId,
        long amountMinor,
        Instant createdAt,
        String memo
    ) {
        Timestamp ts = Timestamp.from(createdAt);
        Long txId = jdbcTemplate.queryForObject(
            """
            INSERT INTO transactions (status, memo, created_by, created_at)
            VALUES ('POSTED', ?, 'synth-runner', ?)
            RETURNING id
            """,
            Long.class,
            memo,
            ts
        );
        jdbcTemplate.update(
            """
            INSERT INTO journal_entries (transaction_id, account_id, direction, amount_minor, created_at)
            VALUES (?, ?, 'DEBIT', ?, ?), (?, ?, 'CREDIT', ?, ?)
            """,
            txId, sourceId, amountMinor, ts,
            txId, destId, amountMinor, ts
        );
        return txId;
    }
}
