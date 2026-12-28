package com.ledgerly.risk;

import com.ledgerly.risk.SyntheticScenarioDataset.Scenario;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class SyntheticScenarioDatasetTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void tuningAndHeldoutSetsAreValidDisjointAndIncludeLookAlikes() throws Exception {
        List<Scenario> tuning = SyntheticScenarioDataset.load(objectMapper, SyntheticScenarioDataset.TUNING_RESOURCE);
        List<Scenario> heldout = SyntheticScenarioDataset.load(objectMapper, SyntheticScenarioDataset.HELDOUT_RESOURCE);

        assertValidSet(tuning, 24, 9, 8);
        assertValidSet(heldout, 20, 7, 7);

        Set<String> tuningIds = tuning.stream().map(Scenario::id).collect(java.util.stream.Collectors.toSet());
        Set<String> heldoutIds = heldout.stream().map(Scenario::id).collect(java.util.stream.Collectors.toSet());
        assertThat(tuningIds).doesNotContainAnyElementsOf(heldoutIds);
    }

    private void assertValidSet(
        List<Scenario> scenarios,
        int expectedSize,
        int expectedSuspicious,
        int expectedLookalikes
    ) {
        assertThat(scenarios).hasSize(expectedSize);
        Set<String> seenIds = new HashSet<>();
        int suspiciousCount = 0;
        int lookalikeCount = 0;

        for (Scenario scenario : scenarios) {
            assertThat(seenIds.add(scenario.id())).isTrue();
            assertThat(scenario.description()).isNotBlank();
            assertThat(scenario.priorOutgoingTransfers()).isNotEmpty();
            assertThat(scenario.candidate()).isNotNull();
            assertThat(scenario.candidate().amountMinor()).isPositive();
            assertThat(scenario.candidate().counterpartyKey()).isNotBlank();
            assertThat(scenario.candidate().timestamp()).isNotNull();

            if ("SUSPICIOUS".equals(scenario.category())) {
                assertThat(scenario.expectedHighRisk()).isTrue();
                suspiciousCount++;
            } else if ("LEGITIMATE_LOOKALIKE".equals(scenario.category())) {
                assertThat(scenario.expectedHighRisk()).isFalse();
                lookalikeCount++;
            } else {
                assertThat(scenario.category()).isEqualTo("LEGITIMATE_NORMAL");
                assertThat(scenario.expectedHighRisk()).isFalse();
            }
        }

        assertThat(suspiciousCount).isEqualTo(expectedSuspicious);
        assertThat(lookalikeCount).isEqualTo(expectedLookalikes);
    }
}
