package ru.sttplatform.analytics.live;

import org.junit.jupiter.api.Test;
import ru.sttplatform.analytics.engine.*;
import ru.sttplatform.analytics.export.ItOneTestBank;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class ArchivedFinalScoringTest {
    private static final Verdict SCORE = new Verdict(List.of(new Verdict.Fact("fact", .95)),
            .03, .04, null, null, .95, .95, .95, "frida", 30, false);

    private record Call(JudgeInput input, CompletableFuture<Verdict> response) {}

    private static final class DelayedJudge implements AnswerJudge {
        final LinkedBlockingQueue<Call> calls = new LinkedBlockingQueue<>();
        @Override public boolean ready() { return true; }
        @Override public CompletableFuture<Verdict> decide(JudgeInput input) {
            throw new AssertionError("Live decision not expected during archived scoring");
        }
        @Override public CompletableFuture<Verdict> preview(JudgeInput input) {
            throw new AssertionError("Live preview not expected during archived scoring");
        }
        @Override public CompletableFuture<Verdict> score(JudgeInput input) {
            var response = new CompletableFuture<Verdict>();
            calls.add(new Call(input, response));
            return response;
        }
    }

    private record Run(LiveInterview live, InterviewSession session, DelayedJudge judge,
                       AtomicReference<Map<String, Object>> report, List<String> questions) {}

    private static Run run(long budgetMs) throws Exception {
        var knowledge = ItOneTestBank.knowledge();
        var session = new InterviewSession(knowledge, List.of(Level.INTERN), new DecisionPolicy(0, .08));
        var refs = new LinkedHashMap<Integer, InterviewSession.SavedAttemptRef>();
        var prompts = new ArrayList<InterviewSession.Prompt>();
        var prompt = session.start();
        for (int id = 1; id <= 4; id++) {
            prompts.add(prompt);
            var step = session.submit("предварительный текст ответа не для итоговой оценки",
                    "предварительный текст ответа не для итоговой оценки", new AnswerTiming(100, 8000), SCORE);
            refs.put(id, session.saveAttemptRef(session.lastAttempt()));
            prompt = step.next();
        }
        var snapshot = new LiveInterview.FinalizationSnapshot(session.saveState(), refs, "Тест",
                "2026-03-08T10:00:00Z", Map.of());
        var report = new AtomicReference<Map<String, Object>>();
        var live = new LiveInterview(new EventSpeechEngine(), session, new EndpointDetector(new EndpointDetector.Config()),
                event -> { if ("report".equals(event.get("type"))) report.set(event); });
        var judge = new DelayedJudge();
        live.setJudge(judge, 1);
        live.setRefinementWait(1); // The former shared front-loaded report deadline must not apply.
        live.setFinalScoringBudget(budgetMs);
        live.restoreFinalizationSnapshot(snapshot);
        live.onFinalSource("nemotron_batch");
        for (int id = 1; id <= prompts.size(); id++) {
            var question = prompts.get(id - 1);
            live.onFinalAnswer(id, question.stableQuestionId(), null,
                    "проверяем отдельный итоговый ответ номер " + id, "nemotron_batch");
        }
        return new Run(live, session, judge, report,
                prompts.stream().map(InterviewSession.Prompt::text).toList());
    }

    @Test void archives_four_distinct_answers_serially_beyond_the_old_shared_deadline() throws Exception {
        var run = run(3_000);
        var finished = CompletableFuture.runAsync(run.live()::onStop);
        for (int index = 0; index < 4; index++) {
            var call = run.judge().calls.poll(1, TimeUnit.SECONDS);
            assertNotNull(call);
            assertEquals(run.questions().get(index), call.input().question());
            assertTrue(call.input().turns().get(0).answer().endsWith(Integer.toString(index + 1)));
            assertNull(run.judge().calls.poll(25, TimeUnit.MILLISECONDS),
                    "Next HTTP deadline must not start while the current score is pending");
            assertNull(run.report().get());
            call.response().complete(SCORE);
        }
        finished.get(2, TimeUnit.SECONDS);
        assertEquals(false, run.report().get().get("scoringIncomplete"));
        assertTrue(run.session().details("Тест", java.time.Instant.EPOCH, Map.of()).reportQuestions().stream()
                .filter(row -> run.questions().contains(row.question()))
                .allMatch(row -> row.result().verdict().hasFacts()));
    }

    @Test void unusable_verdict_and_budget_timeout_leave_incomplete_report_without_late_mutations() throws Exception {
        var run = run(400);
        var finished = CompletableFuture.runAsync(run.live()::onStop);
        var first = run.judge().calls.poll(2, TimeUnit.SECONDS);
        assertNotNull(first);
        first.response().complete(null);
        var second = run.judge().calls.poll(2, TimeUnit.SECONDS);
        assertNotNull(second);
        finished.get(2, TimeUnit.SECONDS);
        assertEquals(true, run.report().get().get("scoringIncomplete"));
        assertTrue(run.judge().calls.isEmpty(), "Budget expiry must not dispatch the remaining scores");
        second.response().complete(SCORE);
        assertTrue(run.session().details("Тест", java.time.Instant.EPOCH, Map.of()).reportQuestions().stream()
                .filter(row -> run.questions().contains(row.question()))
                .allMatch(row -> row.result().verdict() == null));
    }
}
