package com.ledgerly.ai;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Enables scheduled explanation retries when {@code ledgerly.ai.explanation.schedule-enabled} is true.
 */
@Configuration
@EnableScheduling
@ConditionalOnProperty(
    name = "ledgerly.ai.explanation.schedule-enabled",
    havingValue = "true",
    matchIfMissing = true
)
public class RiskExplanationSchedulerConfig {
}
