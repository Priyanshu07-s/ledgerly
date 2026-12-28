package com.ledgerly.risk;

import com.ledgerly.ledger.LedgerConstants;
import com.ledgerly.risk.SyntheticScenarioDataset.Scenario;
import com.ledgerly.risk.SyntheticScenarioDataset.TransferStep;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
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
class RiskScoringTuningTest {

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private RiskScoringService riskScoringService;

    @Test
    void evaluateTuningSetSyntheticPrecisionAndRecall() throws Exception {
        List<Scenario> tuning = SyntheticScenarioDataset.load(objectMapper, SyntheticScenarioDataset.TUNING_RESOURCE);

        int tp = 0;
        int fp = 0;
        int tn = 0;
        int fn = 0;

        for (Scenario scenario : tuning) {
            long candidateTxId = seedScenarioTransaction(scenario);
            RiskAssessmentResult assessment = riskScoringService.assessAndRecord(candidateTxId);
            boolean predictedHigh = assessment.riskLevel() == RiskLevel.HIGH;

            if (scenario.expectedHighRisk() && predictedHigh) {
                tp++;
            } else if (!scenario.expectedHighRisk() && predictedHigh) {
                fp++;
                System.out.printf(Locale.ROOT, "[TUNING-FP] %s (%s) score=%d level=%s reasons=%s%n",
                    scenario.id(), scenario.description(), assessment.score(), assessment.riskLevel(), assessment.reasons());
            } else if (!scenario.expectedHighRisk() && !predictedHigh) {
                tn++;
            } else {
                fn++;
                System.out.printf(Locale.ROOT, "[TUNING-FN] %s (%s) score=%d level=%s reasons=%s%n",
                    scenario.id(), scenario.description(), assessment.score(), assessment.riskLevel(), assessment.reasons());
            }
        }

        double precision = (tp + fp) == 0 ? 0.0 : tp / (double) (tp + fp);
        double recall = (tp + fn) == 0 ? 0.0 : tp / (double) (tp + fn);
        System.out.printf(
            Locale.ROOT,
            "[SYNTHETIC-RULE-CHECK tuning] total=%d tp=%d fp=%d tn=%d fn=%d precision=%.4f recall=%.4f%n",
            tuning.size(), tp, fp, tn, fn, precision, recall
        );

        assertThat(tp).isPositive();
        assertThat(precision).isGreaterThanOrEqualTo(0.95);
        assertThat(recall).isGreaterThanOrEqualTo(0.95);
    }

    private long seedScenarioTransaction(Scenario scenario) {
        long sourceAccountId = createWallet("synth-" + scenario.id() + "-src");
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
                k -> createWallet("synth-" + scenario.id() + "-" + k)
            );
        }
        long destId = counterpartyAccounts.computeIfAbsent(
            scenario.candidate().counterpartyKey(),
            k -> createWallet("synth-" + scenario.id() + "-" + k)
        );

        long initialFunding = totalSpend + 100_000L;
        insertHistoricalTransfer(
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
            insertHistoricalTransfer(sourceAccountId, cpAccount, step.amountMinor(), step.timestamp(), "synth-prior");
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

    private long createWallet(String ownerClientId) {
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

    private long insertHistoricalTransfer(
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
