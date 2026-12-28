package com.ledgerly.risk;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Enables scheduled risk outbox polling when {@code ledgerly.risk.outbox.schedule-enabled} is true.
 */
@Configuration
@EnableScheduling
@ConditionalOnProperty(
    name = "ledgerly.risk.outbox.schedule-enabled",
    havingValue = "true",
    matchIfMissing = true
)
public class RiskOutboxSchedulerConfig {
}
