package com.ledgerly.ai;

import com.ledgerly.ai.RiskExplanationService.ExplanationResult;
import com.ledgerly.risk.HighRiskAssessmentCreated;
import com.ledgerly.risk.HighRiskExplanationContext;
import com.ledgerly.risk.RiskExplanationStateService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.task.TaskExecutor;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Asynchronous explanation worker that claims pending HIGH-risk assessments, invokes the LLM
 * completely outside any database transaction, and persists READY or UNAVAILABLE state (PRD R1, R4, R7).
 */
@Component
public class RiskExplanationWorker {

    private static final Logger log = LoggerFactory.getLogger(RiskExplanationWorker.class);

    private final RiskExplanationStateService stateService;
    private final RiskExplanationService explanationService;
    private final AiExplanationProperties properties;

    public RiskExplanationWorker(
        RiskExplanationStateService stateService,
        RiskExplanationService explanationService,
        AiExplanationProperties properties
    ) {
        this.stateService = stateService;
        this.explanationService = explanationService;
        this.properties = properties;
    }

    public int processPendingBatch() {
        return processPendingBatch(20);
    }

    public int processPendingBatch(int maxItems) {
        int handled = 0;
        for (int i = 0; i < maxItems; i++) {
            if (!processNextPendingExplanation()) {
                break;
            }
            handled++;
        }
        return handled;
    }

    public boolean processNextPendingExplanation() {
        Optional<HighRiskExplanationContext> maybeClaimed =
            stateService.claimNextPendingExplanation(properties.getLeaseSeconds());
        if (maybeClaimed.isEmpty()) {
            return false;
        }

        HighRiskExplanationContext context = maybeClaimed.get();
        String fallbackModel = explanationService.configuredModelLabel();
        try {
            ExplanationResult result = explanationService.explain(context);
            stateService.markReady(
                context.assessmentId(),
                result.modelName(),
                toPayloadMap(result.explanation())
            );
        } catch (LlmNotConfiguredException ex) {
            log.info(
                "LLM explanation unavailable for assessmentId={}: {}",
                context.assessmentId(),
                ex.getMessage()
            );
            stateService.recordFailure(
                context.assessmentId(),
                context.attemptCount(),
                properties.getMaxAttempts(),
                properties.getRetryDelayMs(),
                fallbackModel,
                ex.getMessage(),
                true
            );
        } catch (Exception ex) {
            log.warn(
                "LLM explanation failed for assessmentId={} (attempt {}/{}): {}",
                context.assessmentId(),
                context.attemptCount(),
                properties.getMaxAttempts(),
                ex.getMessage()
            );
            stateService.recordFailure(
                context.assessmentId(),
                context.attemptCount(),
                properties.getMaxAttempts(),
                properties.getRetryDelayMs(),
                fallbackModel,
                ex.getClass().getSimpleName() + ": " + ex.getMessage(),
                false
            );
        }
        return true;
    }

    private static Map<String, Object> toPayloadMap(RiskExplanation explanation) {
        List<Map<String, String>> reasons = explanation.reasons().stream()
            .map(r -> Map.of("signalId", r.signalId(), "explanation", r.explanation()))
            .toList();
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("summary", explanation.summary());
        map.put("reasons", reasons);
        map.put("recommendedAction", explanation.recommendedAction());
        return map;
    }

    @Component
    @ConditionalOnProperty(
        name = "ledgerly.ai.explanation.async-enabled",
        havingValue = "true",
        matchIfMissing = true
    )
    public static class AsyncWakeupListener {

        private final RiskExplanationWorker worker;
        private final TaskExecutor aiExplanationExecutor;

        public AsyncWakeupListener(
            RiskExplanationWorker worker,
            @Qualifier("aiExplanationExecutor") TaskExecutor aiExplanationExecutor
        ) {
            this.worker = worker;
            this.aiExplanationExecutor = aiExplanationExecutor;
        }

        @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
        public void onHighRiskAssessmentCreated(HighRiskAssessmentCreated event) {
            aiExplanationExecutor.execute(worker::processPendingBatch);
        }
    }

    @Component
    @ConditionalOnProperty(
        name = "ledgerly.ai.explanation.schedule-enabled",
        havingValue = "true",
        matchIfMissing = true
    )
    public static class ExplanationScheduler {

        private final RiskExplanationWorker worker;

        public ExplanationScheduler(RiskExplanationWorker worker) {
            this.worker = worker;
        }

        @Scheduled(fixedDelayString = "${ledgerly.ai.explanation.poll-interval-ms:2000}")
        public void pollPendingExplanations() {
            worker.processPendingBatch();
        }
    }
}
