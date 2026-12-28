package com.ledgerly.risk;

import com.ledgerly.ledger.OutboxEventEnqueued;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.task.TaskExecutor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * Triggers asynchronous outbox processing strictly after the ledger transaction commits
 * so consumer slowness or failures never block or roll back a transfer (PRD R1).
 */
@Component
@ConditionalOnProperty(
    name = "ledgerly.risk.outbox.async-enabled",
    havingValue = "true",
    matchIfMissing = true
)
public class RiskOutboxWakeupListener {

    private static final Logger log = LoggerFactory.getLogger(RiskOutboxWakeupListener.class);

    private final RiskOutboxConsumer consumer;
    private final TaskExecutor riskOutboxExecutor;

    public RiskOutboxWakeupListener(
        RiskOutboxConsumer consumer,
        @Qualifier("riskOutboxExecutor") TaskExecutor riskOutboxExecutor
    ) {
        this.consumer = consumer;
        this.riskOutboxExecutor = riskOutboxExecutor;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onOutboxEventCommitted(OutboxEventEnqueued event) {
        riskOutboxExecutor.execute(() -> {
            try {
                consumer.processPendingBatch();
            } catch (Exception ex) {
                log.warn("Async outbox wakeup failed for eventId={}: {}", event.eventId(), ex.getMessage());
            }
        });
    }
}
