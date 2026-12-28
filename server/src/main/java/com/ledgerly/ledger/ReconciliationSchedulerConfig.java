package com.ledgerly.ledger;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Enables Spring scheduling only when reconciliation scheduling is enabled.
 */
@Configuration
@EnableScheduling
@ConditionalOnProperty(
    name = "ledgerly.reconciliation.schedule-enabled",
    havingValue = "true",
    matchIfMissing = true
)
public class ReconciliationSchedulerConfig {
}
