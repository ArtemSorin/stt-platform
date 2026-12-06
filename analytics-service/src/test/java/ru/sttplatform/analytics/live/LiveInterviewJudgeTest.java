package ru.sttplatform.analytics.live;

import org.junit.jupiter.api.Test;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import ru.sttplatform.analytics.export.InterviewExcelReport;
import ru.sttplatform.analytics.export.ItOneReportLayout;
import ru.sttplatform.analytics.export.ItOneTestBank;
import ru.sttplatform.analytics.engine.*;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipInputStream;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** Конвейер ответа с моделью оценки: ожидание заключения, откат на правила, фоновая оценка. */
class LiveInterviewJudgeTest {

    /** Управляемая модель: заключение выдаётся тестом, когда нужно. */
    static final class FakeJudge implements AnswerJudge {
        final List<CompletableFuture<Verdict>> decisions = new ArrayList<>();
        final List<CompletableFuture<Verdict>> scorings = new ArrayList<>();
        final List<JudgeInput> decisionInputs = new ArrayList<>();
        final List<JudgeInput> scoreInputs = new ArrayList<>();
        Verdict immediateScoring;
        final AtomicInteger previews = new AtomicInteger();
        boolean ready = true;
        Verdict immediate;

        @Override public CompletableFuture<Verdict> decide(JudgeInput input) {
            decisionInputs.add(input);
            CompletableFuture<Verdict> f = immediate != null ? CompletableFuture.completedFuture(immediate) : new CompletableFuture<>();
            decisions.add(f);
            return f;
        }

        @Override public CompletableFuture<Verdict> preview(JudgeInput input) {
            previews.incrementAndGet();
            return null;
        }

        @Override public CompletableFuture<Verdict> score(JudgeInput input) {
            scoreInputs.add(input);
            CompletableFuture<Verdict> f = immediateScoring == null ? new CompletableFuture<>() : CompletableFuture.completedFuture(immediateScoring);
            scorings.add(f);
            return f;
        }

        @Override public boolean ready() { return ready; }
    }

    private static Verdict verdict(double p) {
        List<Verdict.Fact> facts = List.of(new Verdict.Fact("а", p), new Verdict.Fact("б", p), new Verdict.Fact("в", p));
        return new Verdict(facts, 0.02, 0.02, new int[]{0, 1, 2, 3, 4}, new double[]{.1, .5, .2, .1, .1},
                null, null, null, "frida", 35, false);
    }

    private static final class Run {
        final List<Map<String, Object>> events = new ArrayList<>();
        final LiveInterview live;
        final FakeJudge judge = new FakeJudge();
        long nowMs;

        Run(String answer, int voiced, long deadlineMs) {
            this(TestKb.get(), answer, voiced, deadlineMs);
        }

        Run(InterviewKnowledge knowledge, String answer, int voiced, long deadlineMs) {
            InterviewSession session = new InterviewSession(knowledge, List.of(Level.INTERN), new DecisionPolicy(2, 0.08));
            live = new LiveInterview(new LiveInterviewTest.ScriptedEngine(answer, voiced), session,
                    new EndpointDetector(new EndpointDetector.Config()), events::add);
            live.setJudge(judge, deadlineMs);
            live.setDecisionClock(() -> java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(nowMs));
        }

        Map<String, Object> last(String type) {
            for (int i = events.size() - 1; i >= 0; i--) if (type.equals(events.get(i).get("type"))) return events.get(i);
            return null;
        }
        int count(String type) {
            int n = 0;
            for (var e : events) if (type.equals(e.get("type"))) n++;
            return n;
        }
        void frames(boolean voiced, int n) {
            for (int i = 0; i < n; i++) {
                nowMs += 50;
                live.onAudio(Pcm.frame(voiced), Pcm.FRAME_SAMPLES * 2);
            }
        }
        /** Тишина, пока не появится решение; возвращает число кадров или -1. */
        int silenceUntilDecision(int max) {
            for (int i = 1; i <= max; i++) {
                frames(false, 1);
                if (count("decision") >= 1) return i;
            }
            return -1;
        }
        void speak(int speechFrames) {
            live.onReady();
            frames(false, 8);
            frames(true, speechFrames);
        }
    }

    private static final String ANSWER = "джава это виртуальная машина она запускает программы а джи ди кей это для разработки там компилятор";
    private static final String FULL_ANSWER = TestKb.get().questions()[0].question().reference();

    @Test
    void deferred_report_scores_updated_text_only_after_stop() {
        Run r = new Run(ANSWER, 40, 5000);
        r.live.setDeferredFinalReport(true);
        r.judge.immediate = verdict(0.95);
        r.judge.immediateScoring = verdict(0.9);
        r.live.start();
        r.speak(40);
        assertTrue(r.silenceUntilDecision(100) > 0);
        int answerId = (Integer) r.last("decision").get("answerId");
        assertTrue(r.judge.scoreInputs.isEmpty());
        assertThrows(IllegalStateException.class, () ->
                r.live.onFinalAnswer(answerId, "legacy-1", null, "Рано", "whisper"));
        r.live.onPrepareFinal();
        assertThrows(IllegalArgumentException.class, () ->
                r.live.onFinalAnswer(answerId, "legacy-2", null, "Чужой ответ", "whisper"));
        r.live.onFinalAnswer(answerId, "legacy-1", null, "Точный финальный ответ", "whisper");
        assertThrows(IllegalStateException.class, () -> r.live.onRefined(answerId, "устаревший ответ"));
        assertThrows(IllegalArgumentException.class, () ->
                r.live.onFinalAnswer(answerId, "legacy-1", null, "Дубликат", "whisper"));
        assertTrue(r.judge.scoreInputs.isEmpty());
        assertNull(r.last("report"));
        r.live.onStop();
        assertEquals(1, r.judge.scoreInputs.size());
        assertEquals("Точный финальный ответ", r.judge.scoreInputs.get(0).turns().get(0).answer());
        assertNotNull(r.last("report"));
    }

    @Test
    void final_frida_scoring_changes_the_grade_and_comment_in_the_exported_it_one_xlsx() throws Exception {
        byte[] low = finalXlsx(0.1);
        byte[] high = finalXlsx(0.95);
        var binding = ItOneReportLayout.load().byId("Q001");
        assertNotNull(binding);
        assertEquals("1", xlsxCell(low, "F" + binding.row()));
        assertEquals("5", xlsxCell(high, "F" + binding.row()));
        String lowComment = xlsxCell(low, "I" + binding.row());
        String highComment = xlsxCell(high, "I" + binding.row());
        assertTrue(lowComment.contains("FRIDA"));
        assertTrue(highComment.contains("FRIDA"));
        assertNotEquals(lowComment, highComment);
    }

    private static byte[] finalXlsx(double quality) throws Exception {
        var knowledge = ItOneTestBank.knowledge();
        var answer = knowledge.questions()[0].question().reference();
        Run run = new Run(knowledge, answer, 40, 5000);
        run.live.setDeferredFinalReport(true);
        run.judge.immediate = verdict(0.95);
        run.judge.immediateScoring = new Verdict(List.of(new Verdict.Fact("ключевой факт", quality)),
                0.01, 0.01, new int[0], new double[0], quality, quality, quality, "frida", 15, false);
        AtomicReference<byte[]> exported = new AtomicReference<>();
        run.live.setExport(details -> {
            exported.set(InterviewExcelReport.build(details));
            return new ReportExporter.Result("report.xlsx", "", null);
        }, "Синтетический кандидат", Map.of());
        run.live.start();
        String questionId = (String) run.last("question").get("questionId");
        assertEquals("Q001", questionId);
        run.speak(40);
        assertTrue(run.silenceUntilDecision(100) > 0);
        int answerId = (Integer) run.last("decision").get("answerId");
        run.live.onPrepareFinal();
        String finalAnswer = "Финальный ответ кандидата для оценки FRIDA";
        run.live.onFinalAnswer(answerId, questionId, null, finalAnswer, "whisper");
        run.live.onStop();
        assertEquals(finalAnswer, run.judge.scoreInputs.get(0).turns().get(0).answer());
        assertNotNull(exported.get());
        return exported.get();
    }

    private static String xlsxCell(byte[] bytes, String address) throws Exception {
        byte[] sheet = null;
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(bytes))) {
            java.util.zip.ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null)
                if ("xl/worksheets/sheet2.xml".equals(entry.getName())) sheet = zip.readAllBytes();
        }
        assertNotNull(sheet);
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(true);
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        Document document = factory.newDocumentBuilder().parse(new ByteArrayInputStream(sheet));
        var cells = document.getElementsByTagNameNS("http://schemas.openxmlformats.org/spreadsheetml/2006/main", "c");
        for (int i = 0; i < cells.getLength(); i++) {
            Element cell = (Element) cells.item(i);
            if (!address.equals(cell.getAttribute("r"))) continue;
            var value = cell.getElementsByTagNameNS("http://schemas.openxmlformats.org/spreadsheetml/2006/main", "v");
            if (value.getLength() > 0) return value.item(0).getTextContent();
            var text = cell.getElementsByTagNameNS("http://schemas.openxmlformats.org/spreadsheetml/2006/main", "t");
            return text.getLength() == 0 ? "" : text.item(0).getTextContent();
        }
        fail("Нет ячейки " + address);
        return "";
    }

    @Test
    void deferred_report_does_not_score_a_skipped_answer() {
        Run r = new Run("", 0, 5000);
        r.live.setDeferredFinalReport(true);
        r.live.start();
        r.live.onSkip();
        int answerId = (Integer) r.last("decision").get("answerId");
        r.live.onPrepareFinal();
        r.live.onFinalAnswer(answerId, "legacy-1", null, "", "whisper");
        r.live.onStop();
        assertTrue(r.judge.scoreInputs.isEmpty());
        assertNotNull(r.last("report"));
        assertEquals(false, r.last("report").get("scoringIncomplete"));
    }

    @Test
    void late_final_scoring_does_not_change_report_after_timeout() {
        Run r = new Run(ANSWER, 40, 5000);
        r.live.setDeferredFinalReport(true);
        r.live.setRefinementWait(10);
        r.judge.immediate = verdict(0.95);
        r.live.start();
        r.speak(40);
        assertTrue(r.silenceUntilDecision(100) > 0);
        int answerId = (Integer) r.last("decision").get("answerId");
        r.live.onPrepareFinal();
        r.live.onFinalAnswer(answerId, "legacy-1", null, "Финальная транскрипция", "whisper");
        r.live.onStop();
        assertEquals(true, r.last("report").get("scoringIncomplete"));
        var session = (InterviewSession) org.springframework.test.util.ReflectionTestUtils.getField(r.live, "interview");
        var before = session.report();
        assertEquals(1, r.judge.scorings.size());
        r.judge.scorings.get(0).complete(verdict(0.95));
        assertEquals(before, session.report());
    }

    @Test
    void decision_waits_for_the_model_and_uses_its_verdict() {
        Run r = new Run(FULL_ANSWER, 40, 5000);
        r.live.start();
        r.speak(40);
        r.frames(false, 30);                                           // 1,5 с тишины, а модель ещё не ответила
        assertEquals(0, r.count("decision"), "решение не должно приниматься до заключения модели");
        assertEquals(1, r.judge.decisions.size());
        assertTrue(r.judge.decisionInputs.get(0).turns().get(0).answer().length() > 10);

        r.judge.decisions.get(0).complete(verdict(0.95));
        assertTrue(r.silenceUntilDecision(5) > 0);
        Map<String, Object> d = r.last("decision");
        assertEquals("NEXT_QUESTION", d.get("action"));
        assertEquals("sufficient", d.get("reason"));
        assertEquals("frida", d.get("engine"));
        assertEquals(3, ((Map<?, ?>) d.get("judge")).get("factsTotal"));
    }

    @Test
    void weak_answer_by_the_models_verdict_gets_a_grounded_follow_up() {
        Run r = new Run(ANSWER, 40, 5000);
        r.live.start();
        r.speak(40);
        r.judge.decisions.isEmpty();
        r.frames(false, 12);
        r.judge.decisions.get(0).complete(verdict(0.15));
        assertTrue(r.silenceUntilDecision(60) > 0);
        assertEquals("ASK_FOLLOW_UP", r.last("decision").get("action"));
        assertEquals("frida", r.last("decision").get("engine"));
        assertTrue(java.util.Arrays.stream(TestKb.get().questions()[0].followUps())
                .anyMatch(f -> f.text().equals(r.last("question").get("text"))));
    }

    @Test
    void fast_model_does_not_add_delay_beyond_the_usual_pause() {
        Run r = new Run(FULL_ANSWER, 40, 5000);
        r.judge.immediate = verdict(0.95);
        r.live.start();
        r.speak(40);
        int frames = r.silenceUntilDecision(100);
        long silenceMs = (Long) ((Map<?, ?>) r.last("decision").get("timing")).get("silenceMs");
        assertTrue(frames > 0 && silenceMs >= 450 && silenceMs <= 700, "тишина до решения: " + silenceMs + " мс");
    }

    @Test
    void model_too_slow_falls_back_to_keyword_rules() {
        Run r = new Run(ANSWER, 40, 400);
        r.live.start();
        r.speak(40);
        assertTrue(r.silenceUntilDecision(100) > 0);                  // заключение так и не пришло
        assertEquals("rules", r.last("decision").get("engine"));
        assertNull(r.last("decision").get("judge"));
    }

    @Test
    void failed_model_call_waits_for_deadline_before_falling_back() {
        Run r = new Run(ANSWER, 40, 8000);
        r.live.start();
        r.speak(40);
        r.frames(false, 12);
        r.judge.decisions.get(0).completeExceptionally(new IllegalStateException("сервер упал"));
        assertEquals(-1, r.silenceUntilDecision(100));
        assertTrue(r.silenceUntilDecision(100) > 0);
        assertEquals("rules", r.last("decision").get("engine"));
    }

    @Test
    void model_that_is_not_ready_waits_before_rules() {
        Run r = new Run(ANSWER, 40, 8000);
        r.judge.ready = false;
        r.live.start();
        r.speak(40);
        assertEquals(-1, r.silenceUntilDecision(100));
        assertTrue(r.silenceUntilDecision(100) > 0);
        assertTrue(r.judge.decisions.isEmpty());
        assertEquals("rules", r.last("decision").get("engine"));
    }

    @Test
    void unavailable_frida_never_falls_back_before_eight_real_seconds() {
        Run r = new Run(ANSWER, 40, 8000);
        r.judge.ready = false;
        r.live.start();
        r.speak(40);
        r.frames(false, 12);
        r.frames(false, 30); // набрать паузу до допустимого перехода к уточнению
        long started = (long) org.springframework.test.util.ReflectionTestUtils.getField(r.live, "tentativeStartedNanos");
        r.nowMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(started) + 7949;
        r.frames(false, 1);
        assertEquals(0, r.count("decision"));
        r.frames(false, 1);
        assertEquals("rules", r.last("decision").get("engine"));
    }

    @Test
    void recovers_from_an_error_within_the_budget_and_uses_frida() {
        Run r = new Run(FULL_ANSWER, 40, 8000);
        r.live.start();
        r.speak(40);
        r.frames(false, 12);
        r.judge.decisions.get(0).completeExceptionally(new IllegalStateException("временный сбой"));
        r.frames(false, 12);
        assertEquals(2, r.judge.decisions.size());
        assertEquals(0, r.count("decision"));
        r.judge.decisions.get(1).complete(verdict(0.95));
        assertTrue(r.silenceUntilDecision(5) > 0);
        assertEquals("frida", r.last("decision").get("engine"));
    }

    @Test
    void person_who_continues_speaking_cancels_the_pending_decision() {
        Run r = new Run(ANSWER, 80, 5000);
        r.live.start();
        r.speak(30);
        r.frames(false, 12);                                           // мягкий конец, запрос к модели ушёл
        assertEquals(1, r.judge.decisions.size());
        r.frames(true, 20);                                            // человек продолжил
        r.judge.decisions.get(0).complete(verdict(0.95));              // запоздалое заключение по старому тексту
        r.frames(true, 5);
        assertEquals(0, r.count("decision"));
    }

    @Test
    void scoring_runs_in_background_and_report_waits_for_it() {
        Run r = new Run(ANSWER, 40, 5000);
        r.judge.immediate = verdict(0.95);
        r.live.start();
        r.speak(40);
        assertTrue(r.silenceUntilDecision(100) > 0);
        assertEquals(1, r.judge.scorings.size(), "оценка по критериям запускается после решения");

        r.judge.scorings.get(0).complete(new Verdict(List.of(new Verdict.Fact("а", .9), new Verdict.Fact("б", .9), new Verdict.Fact("в", .9)),
                null, null, null, null, 0.9, 0.9, 0.9, "frida", 80, false));
        r.live.onStop();
        InterviewReport report = (InterviewReport) r.last("report").get("report");
        assertTrue(report.technical() > 7, "точность должна опираться на оценку модели: " + report.technical());
    }
}
