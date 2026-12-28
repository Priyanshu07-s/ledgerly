package com.ledgerly.risk;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.util.List;

/**
 * Loader and typed representation for labelled synthetic risk evaluation scenarios.
 */
public final class SyntheticScenarioDataset {

    public static final String TUNING_RESOURCE = "/risk/tuning-scenarios.json";
    public static final String HELDOUT_RESOURCE = "/risk/heldout-scenarios.json";

    private SyntheticScenarioDataset() {
    }

    public static List<Scenario> load(ObjectMapper objectMapper, String resourcePath) throws IOException {
        try (InputStream is = SyntheticScenarioDataset.class.getResourceAsStream(resourcePath)) {
            if (is == null) {
                throw new IllegalStateException("Missing synthetic scenario resource: " + resourcePath);
            }
            return objectMapper.readValue(is, new TypeReference<>() {});
        }
    }

    public record Scenario(
        String id,
        String category,
        boolean expectedHighRisk,
        String description,
        List<TransferStep> priorOutgoingTransfers,
        TransferStep candidate
    ) {
    }

    public record TransferStep(
        String counterpartyKey,
        long amountMinor,
        Instant timestamp
    ) {
    }
}
