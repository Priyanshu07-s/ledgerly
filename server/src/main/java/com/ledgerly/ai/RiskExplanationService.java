package com.ledgerly.ai;

import com.ledgerly.ai.RiskExplanationPromptBuilder.PromptBundle;
import com.ledgerly.risk.HighRiskExplanationContext;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.ResponseEntity;
import org.springframework.ai.chat.client.advisor.StructuredOutputValidationAdvisor;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Generates typed, schema-validated, signal-faithful explanations for HIGH-risk assessments
 * via Spring AI {@link ChatClient} with zero tools and strict timeout enforcement (PRD R4, R5, R7).
 */
@Service
public class RiskExplanationService {

    private final ChatModel chatModel;
    private final RiskExplanationPromptBuilder promptBuilder;
    private final RiskExplanationValidator validator;
    private final AiExplanationProperties properties;
    private final Executor llmCallExecutor;
    private final String configuredBaseUrl;
    private final String configuredApiKey;
    private final String configuredModel;

    public RiskExplanationService(
        ChatModel chatModel,
        RiskExplanationPromptBuilder promptBuilder,
        RiskExplanationValidator validator,
        AiExplanationProperties properties,
        @Qualifier("llmCallExecutor") Executor llmCallExecutor,
        @Value("${spring.ai.openai.base-url:}") String configuredBaseUrl,
        @Value("${spring.ai.openai.api-key:}") String configuredApiKey,
        @Value("${spring.ai.openai.chat.model:}") String configuredModel
    ) {
        this.chatModel = chatModel;
        this.promptBuilder = promptBuilder;
        this.validator = validator;
        this.properties = properties;
        this.llmCallExecutor = llmCallExecutor;
        this.configuredBaseUrl = configuredBaseUrl;
        this.configuredApiKey = configuredApiKey;
        this.configuredModel = configuredModel;
    }

    public String configuredModelLabel() {
        if (StringUtils.hasText(configuredModel)) {
            return configuredModel.trim();
        }
        return isMockChatModel() ? "mock" : "unconfigured";
    }

    public ExplanationResult explain(HighRiskExplanationContext context) {
        if (!properties.isEnabled()) {
            throw new LlmNotConfiguredException("AI risk explanations are disabled");
        }
        if (!isMockChatModel() && chatModel instanceof OpenAiChatModel && !isProviderConfigured()) {
            throw new LlmNotConfiguredException(
                "LLM credentials/model are not configured (LEDGERLY_LLM_BASE_URL / LEDGERLY_LLM_API_KEY / LEDGERLY_LLM_MODEL)"
            );
        }

        PromptBundle promptBundle = promptBuilder.build(context);
        ChatClient chatClient = ChatClient.builder(chatModel).build();

        CompletableFuture<ResponseEntity<ChatResponse, ModelRiskExplanation>> future = CompletableFuture.supplyAsync(
            () -> chatClient.prompt()
                .system(promptBundle.systemPrompt())
                .user(promptBundle.userPrompt())
                .advisors(StructuredOutputValidationAdvisor.builder()
                    .outputType(ModelRiskExplanation.class)
                    .maxRepeatAttempts(properties.getMaxSchemaRetries())
                    .build())
                .call()
                .responseEntity(ModelRiskExplanation.class),
            llmCallExecutor
        );

        ResponseEntity<ChatResponse, ModelRiskExplanation> response;
        try {
            response = future.get(properties.getTimeoutMs(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException ex) {
            future.cancel(true);
            throw new IllegalStateException(
                "LLM explanation timed out after " + properties.getTimeoutMs() + " ms",
                ex
            );
        } catch (InterruptedException ex) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw new IllegalStateException("LLM explanation interrupted", ex);
        } catch (ExecutionException ex) {
            Throwable cause = ex.getCause();
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw new IllegalStateException("LLM explanation failed: " + ex.getMessage(), cause);
        }

        ModelRiskExplanation draft = response.getEntity();
        RiskExplanation assembled = draft == null
            ? null
            : new RiskExplanation(draft.summary(), promptBundle.deterministicReasons(), draft.recommendedAction());
        try {
            validator.validate(draft, promptBundle);
            validator.validate(assembled, promptBundle);
        } catch (InvalidRiskExplanationException ex) {
            if (ex.getCandidateExplanation() == null && assembled != null) {
                throw new InvalidRiskExplanationException(ex.getMessage(), assembled, ex);
            }
            throw ex;
        }

        String resolvedModel = resolveModelName(response.getResponse());
        return new ExplanationResult(assembled, resolvedModel);
    }

    private boolean isMockChatModel() {
        return !(chatModel instanceof OpenAiChatModel)
            || chatModel.getClass().getName().contains("Mockito");
    }

    private boolean isProviderConfigured() {
        return StringUtils.hasText(configuredModel)
            && (StringUtils.hasText(configuredApiKey) || StringUtils.hasText(configuredBaseUrl));
    }

    private String resolveModelName(ChatResponse chatResponse) {
        if (chatResponse != null
            && chatResponse.getMetadata() != null
            && StringUtils.hasText(chatResponse.getMetadata().getModel())) {
            return chatResponse.getMetadata().getModel();
        }
        return configuredModelLabel();
    }

    public record ExplanationResult(
        RiskExplanation explanation,
        String modelName
    ) {
    }
}
