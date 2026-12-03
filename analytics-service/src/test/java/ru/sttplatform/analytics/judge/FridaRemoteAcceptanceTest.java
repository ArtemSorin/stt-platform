package ru.sttplatform.analytics.judge;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import ru.sttplatform.analytics.engine.*;

import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** Необязательная проверка настоящей модели на заданном тестовом адресе. */
@EnabledIfEnvironmentVariable(named = "FRIDA_TEST_URL", matches = ".+")
class FridaRemoteAcceptanceTest {
    @Test
    void full_partial_and_irrelevant_answers_produce_expected_actions() throws Exception {
        var props = new JudgeProperties(true, System.getenv("FRIDA_TEST_URL"), "sidecar", null,
                30000, 30000, 8000, 1800, true, 3, 1000, 32, null, null, null, null, null, null);
        var judge = new FridaJudge(props);
        var kb = TestKb.get();
        var policy = new DecisionPolicy(2, 0.08);
        for (int id : List.of(1, 3, 4)) {
            CompiledQuestion q = kb.byId(id);
            String partial = switch (id) {
                case 1 -> "JVM это виртуальная машина которая исполняет байткод";
                case 3 -> "Инкапсуляция объединяет данные и методы, абстракция выделяет важное";
                default -> "равно равно сравнивает значения";
            };
            for (String answer : List.of(q.question().reference(), partial, "Я ничего об этом не знаю")) {
                Verdict verdict = judge.decide(JudgeInput.single(q, answer)).get(35, TimeUnit.SECONDS);
                boolean[] hits = new boolean[q.poolSize()];
                AnswerAnalysis lexical = kb.analyzer().analyze(q, answer, hits);
                DecisionPolicy.Decision decision = policy.decide(q, q.level(), lexical.withVerdict(verdict),
                        0, 0, new boolean[q.followUps().length], hits, verdict, lexical.coverage());
                boolean full = answer.equals(q.question().reference());
                assertEquals("frida", verdict.source());
                assertEquals(!full, decision.followUp(), "Вопрос " + id + ", ответ: " + answer
                        + ", оценка модели=" + verdict.factsCoverage() + ", лексика=" + lexical.coverage());
            }
        }
        CompiledQuestion q = kb.byId(1);
        String paraphrase = "JVM это виртуальная машина исполняет байткод Java. JRE это среда запуска приложения с JVM и библиотеками. "
                + "JDK это набор инструментов для разработки включая компилятор javac и среду выполнения.";
        Verdict verdict = judge.decide(JudgeInput.single(q, paraphrase)).get(35, TimeUnit.SECONDS);
        boolean[] hits = new boolean[q.poolSize()];
        AnswerAnalysis lex = kb.analyzer().analyze(q, paraphrase, hits);
        var result = policy.decide(q, q.level(), lex.withVerdict(verdict), 0, 0,
                new boolean[q.followUps().length], hits, verdict, lex.coverage());
        assertFalse(result.followUp(), "Полный перефразированный ответ ошибочно требует уточнения");
    }
}
