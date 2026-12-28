package com.ledgerly.risk;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Periodic outbox poller for committed risk events and scheduled retries.
 */
@Component
@ConditionalOnProperty(
    name = "ledgerly.risk.outbox.schedule-enabled",
    havingValue = "true",
    matchIfMissing = true
)
public class RiskOutboxScheduler {

    private final RiskOutboxConsumer consumer;

    public RiskOutboxScheduler(RiskOutboxConsumer consumer) {
        this.consumer = consumer;
    }

    @Scheduled(fixedDelayString = "${ledgerly.risk.outbox.poll-interval-ms:2000}")
    public void pollOutbox() {
        consumer.processPendingBatch();
    }
}
