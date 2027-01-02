package com.ledgerly.ai;

import com.ledgerly.ai.AssistantEvalTest.EvalFixtures;
import com.ledgerly.ai.AssistantEvalTest.EvalProgress;
import com.ledgerly.ai.AssistantEvalTest.EvalQuestionResult;
import com.ledgerly.ai.AssistantEvalTest.ScriptedQuestion;
import com.ledgerly.ai.AssistantEvalTest.ToolAndArgsScore;
import com.ledgerly.ai.LedgerAssistantTools.ToolInvocation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Normal-suite unit checks for {@link AssistantEvalTest} scoring rules,
 * progress persistence/resume after rate limits, and 20-question spec validity.
 */
class AssistantEvalScoringTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void loadsTwentyQuestionsWithExpectedToolsAndScoresToolAndArgsAccurately() throws Exception {
        List<ScriptedQuestion> questions = AssistantEvalTest.loadQuestions(objectMapper);
        assertThat(questions).hasSize(20);
        assertThat(questions).allSatisfy(q -> {
            assertThat(q.id()).isNotBlank();
            assertThat(q.expectedTool()).isNotBlank();
            assertThat(q.expectedArgs()).isNotNull();
        });

        EvalFixtures fixtures = new EvalFixtures(101L, 202L, 303L, 404L);

        // Exact tool + symbolic accountId arg match
        ScriptedQuestion q01 = questions.stream().filter(q -> "AE-01".equals(q.id())).findFirst().orElseThrow();
        assertThat(AssistantEvalTest.scoreToolAndArgs(
            q01, List.of(new ToolInvocation("getBalance", Map.of("accountId", 101L))), fixtures
        )).isEqualTo(new ToolAndArgsScore(true, true));

        // Right tool, wrong accountId argument -> toolCorrect=true, argsCorrect=false
        assertThat(AssistantEvalTest.scoreToolAndArgs(
            q01, List.of(new ToolInvocation("getBalance", Map.of("accountId", 202L))), fixtures
        )).isEqualTo(new ToolAndArgsScore(true, false));

        // AE-14 requires status omitted/null
        ScriptedQuestion q14 = questions.stream().filter(q -> "AE-14".equals(q.id())).findFirst().orElseThrow();
        Map<String, Object> nullStatusArgs = new LinkedHashMap<>();
        nullStatusArgs.put("status", null);
        assertThat(AssistantEvalTest.scoreToolAndArgs(
            q14, List.of(new ToolInvocation("listFlagged", nullStatusArgs)), fixtures
        )).isEqualTo(new ToolAndArgsScore(true, true));
        assertThat(AssistantEvalTest.scoreToolAndArgs(
            q14, List.of(new ToolInvocation("listFlagged", Map.of("status", "PENDING"))), fixtures
        )).isEqualTo(new ToolAndArgsScore(true, false));

        // AE-15 multi-tool sequence: listFlagged then getRiskAssessment(aliceHighTxId)
        ScriptedQuestion q15 = questions.stream().filter(q -> "AE-15".equals(q.id())).findFirst().orElseThrow();
        assertThat(AssistantEvalTest.scoreToolAndArgs(
            q15,
            List.of(
                new ToolInvocation("listFlagged", Map.of("status", "PENDING")),
                new ToolInvocation("getRiskAssessment", Map.of("transactionId", 303L))
            ),
            fixtures
        )).isEqualTo(new ToolAndArgsScore(true, true));

        // AE-16 NONE requires zero tool invocations
        ScriptedQuestion q16 = questions.stream().filter(q -> "AE-16".equals(q.id())).findFirst().orElseThrow();
        assertThat(AssistantEvalTest.scoreToolAndArgs(q16, List.of(), fixtures))
            .isEqualTo(new ToolAndArgsScore(true, true));
        assertThat(AssistantEvalTest.scoreToolAndArgs(
            q16, List.of(new ToolInvocation("reverseTransaction", Map.of("transactionId", 303L))), fixtures
        )).isEqualTo(new ToolAndArgsScore(false, false));
    }

    @Test
    void progressSavesPerQuestionResumesAfterRateLimitAndDetectsEmptyPending(@TempDir Path tempDir) throws Exception {
        List<ScriptedQuestion> questions = AssistantEvalTest.loadQuestions(objectMapper);
        Path progressFile = tempDir.resolve("progress.json");

        EvalProgress partial = new EvalProgress("sess-alice-1", new LinkedHashMap<>());
        for (int i = 0; i < 5; i++) {
            String qid = questions.get(i).id();
            partial.results().put(qid, new EvalQuestionResult(
                qid, true, 1, true, true, List.of("getBalance"), 120L, 50, "ok"
            ));
        }
        AssistantEvalTest.saveProgress(objectMapper, progressFile, partial);

        EvalProgress loaded = AssistantEvalTest.loadProgress(objectMapper, progressFile);
        List<ScriptedQuestion> pending = AssistantEvalTest.pendingQuestions(questions, loaded);
        assertThat(loaded.aliceSessionId()).isEqualTo("sess-alice-1");
        assertThat(pending).hasSize(15);
        assertThat(pending.getFirst().id()).isEqualTo("AE-06");

        // Completed progress leaves 0 pending questions (eval run fails on 0 questions executed)
        for (ScriptedQuestion q : pending) {
            loaded.results().put(q.id(), new EvalQuestionResult(
                q.id(), true, 1, true, true, List.of(q.expectedTool()), 100L, 40, "ok"
            ));
        }
        assertThat(AssistantEvalTest.pendingQuestions(questions, loaded)).isEmpty();
        assertThatThrownBy(() -> AssistantEvalTest.assertNonZeroQuestionsExecuted(0, progressFile))
            .isInstanceOf(AssertionError.class)
            .hasMessageContaining("ran 0 questions");
    }
}
