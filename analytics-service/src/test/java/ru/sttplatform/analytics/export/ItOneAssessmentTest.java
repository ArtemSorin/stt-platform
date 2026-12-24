package ru.sttplatform.analytics.export;

import org.junit.jupiter.api.Test;
import ru.sttplatform.analytics.engine.InterviewDetails;
import ru.sttplatform.analytics.engine.Verdict;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ItOneAssessmentTest {
    @Test
    void frida_quality_maps_to_all_five_grades_at_documented_boundaries() {
        double[] boundaries = {0.0, 0.2, 0.4, 0.6, 0.8};
        for (int i = 0; i < boundaries.length; i++) {
            var result = ItOneAssessment.evaluate(question(verdict(boundaries[i]), "полный технический ответ кандидата", false));
            assertEquals(i + 1, result.score(), "граница " + boundaries[i]);
            assertEquals(ItOneAssessment.EvidenceSource.FRIDA, result.source());
        }
    }

    @Test
    void final_frida_facts_and_metrics_change_grade_and_are_named_in_the_comment() {
        var weak = ItOneAssessment.evaluate(question(verdict(0.1), "ответ содержит несколько технических слов", false));
        var strong = ItOneAssessment.evaluate(question(verdict(0.95), "ответ содержит несколько технических слов", false));
        assertEquals(1, weak.score());
        assertEquals(5, strong.score());
        assertTrue(strong.comment().contains("FRIDA"));
        assertTrue(strong.comment().contains("факты"));
    }

    @Test
    void fallback_grade_is_marked_as_fallback_in_the_existing_comment_field() {
        var fallback = ItOneAssessment.evaluate(question(null, "ответ достаточно длинный для оценки", false));
        assertEquals(4, fallback.score());
        assertEquals(ItOneAssessment.EvidenceSource.BANK_FALLBACK, fallback.source());
        assertTrue(fallback.comment().contains("Резервная оценка"));
        assertTrue(fallback.comment().contains("FRIDA не вернула"));
    }

    @Test
    void partial_frida_and_unreliable_transcription_keep_their_provenance_visible() {
        var base = question(verdict(0.8), "основной финальный ответ содержит факты", false);
        var first = base.result().attempts().get(0);
        var followUp = new InterviewDetails.AttemptDetail(true, 1, "уточнение", "ответ на уточнение", true,
                "Whisper", 4, 0, 0, null, 0, 0.2, "NEXT_QUESTION", "sufficient", Instant.now(), null, true);
        var detail = copy(base.result(), List.of(first, followUp), verdict(0.8));
        var partial = ItOneAssessment.evaluate(new InterviewDetails.ReportQuestion("Q001", "Стажёр", "Java Core",
                "Вопрос", "Эталон", "Критерии", List.of(), InterviewDetails.AnswerState.ANSWERED, detail));
        assertEquals(ItOneAssessment.EvidenceSource.PARTIAL_FRIDA, partial.source());
        assertTrue(partial.comment().contains("частичная оценка FRIDA"));
        assertTrue(partial.comment().contains("неполная"));

        var noFrida = ItOneAssessment.evaluate(question(null, "достаточно длинный ответ содержит несколько слов", true));
        assertNull(noFrida.score());
        assertEquals(ItOneAssessment.EvidenceSource.NONE, noFrida.source());
        assertTrue(noFrida.comment().contains("неполная"));
    }

    @Test
    void incomplete_substantive_final_answer_can_receive_explicitly_provisional_bank_grade() throws Exception {
        String answer = "Метод equals проверяет логическое равенство объектов. У равных объектов hashCode обязан "
                + "совпадать, однако одинаковый хеш не означает равенство. HashMap сначала ищет корзину "
                + "по хешу, затем сравнивает ключи через equals.";
        Verdict unverifiedVerdict = new Verdict(List.of(new Verdict.Fact("ключевой факт", .95)),
                0.0, 0.0, new int[0], new double[0], .95, .95, .95, "rules", 10, false);
        var bank = ItOneTestBank.knowledge();
        var contractQuestion = java.util.Arrays.stream(bank.questions())
                .filter(row -> "Q013".equals(row.question().stableId())).findFirst().orElseThrow();
        double realCoverage = bank.analyzer().analyze(contractQuestion, answer,
                new boolean[contractQuestion.poolSize()]).coverage();
        assertEquals(.3376, realCoverage, .0001);
        var partial = ItOneAssessment.evaluate(question(unverifiedVerdict, answer, true, realCoverage));
        var complete = ItOneAssessment.evaluate(question(null, answer, false, realCoverage));
        assertEquals(complete.score(), partial.score());
        assertEquals(ItOneAssessment.EvidenceSource.BANK_FALLBACK, partial.source());
        assertEquals(0, partial.evaluatedAttempts());
        assertTrue(partial.comment().contains("Предварительно"));
        assertTrue(partial.comment().contains("транскрипция неполная"));

        var weak = ItOneAssessment.evaluate(question(null, answer, true, .32));
        assertNull(weak.score());
        assertEquals(ItOneAssessment.EvidenceSource.NONE, weak.source());
        assertNull(ItOneAssessment.evaluate(question(null, "   ", true)).score());
        assertNull(ItOneAssessment.evaluate(question(null, "Я про это вообще не знаю", true)).score());
        assertEquals(ItOneAssessment.EvidenceSource.FRIDA,
                ItOneAssessment.evaluate(question(verdict(.9), answer, true)).source());
    }

    @Test
    void short_answers_and_unasked_questions_have_no_grade_but_an_explicit_admission_can_be_scored() {
        var shortAnswer = ItOneAssessment.evaluate(question(null, "да", false));
        assertNull(shortAnswer.score());
        assertTrue(shortAnswer.comment().contains("слишком короткий"));

        var admission = ItOneAssessment.evaluate(question(null, "не знаю", false));
        assertEquals(1, admission.score());
        assertEquals(ItOneAssessment.EvidenceSource.BANK_FALLBACK, admission.source());

        var unasked = new InterviewDetails.ReportQuestion("Q002", "Стажёр", "Java Core", "Вопрос", "Эталон",
                "Критерии", List.of(), InterviewDetails.AnswerState.NOT_ASKED, null);
        assertNull(ItOneAssessment.evaluate(unasked).score());
        assertTrue(ItOneAssessment.evaluate(unasked).comment().contains("Не задан"));
    }

    @Test
    void explicit_admission_with_low_bank_coverage_caps_an_overconfident_frida_grade() {
        var result = ItOneAssessment.evaluate(question(verdict(0.95), "Я ничего об этом не знаю", false, 0.0));
        assertEquals(1, result.score());
        assertEquals(ItOneAssessment.EvidenceSource.FRIDA, result.source());
        assertTrue(result.comment().contains("явным признанием незнания"));
    }

    private static InterviewDetails.ReportQuestion question(Verdict verdict, String answer, boolean incomplete) {
        return question(verdict, answer, incomplete, 0.7);
    }

    private static InterviewDetails.ReportQuestion question(Verdict verdict, String answer, boolean incomplete,
                                                              double bankCoverage) {
        var attempt = new InterviewDetails.AttemptDetail(false, 0, "Вопрос", answer, true, "Whisper", 8,
                100, 1000, null, 0, bankCoverage, "NEXT_QUESTION", "sufficient", Instant.now(), null, incomplete);
        var detail = new InterviewDetails.QuestionDetail(1, "Стажёр", "Java Core", "Вопрос", "Эталон",
                "Критерии", List.of(), List.of(attempt), List.of(), bankCoverage, 7.5, 8.5, 6.0, 5.0,
                List.of(), List.of(), 0, 8, "", verdict);
        return new InterviewDetails.ReportQuestion("Q001", "Стажёр", "Java Core", "Вопрос", "Эталон",
                "Критерии", List.of(), InterviewDetails.AnswerState.ANSWERED, detail);
    }

    private static InterviewDetails.QuestionDetail copy(InterviewDetails.QuestionDetail source,
                                                        List<InterviewDetails.AttemptDetail> attempts,
                                                        Verdict verdict) {
        return new InterviewDetails.QuestionDetail(source.number(), source.level(), source.topic(), source.question(),
                source.reference(), source.criteria(), source.followUps(), attempts, source.concepts(), source.coverage(),
                source.completeness(), source.technical(), source.terminology(), source.speed(), source.termsUsed(),
                source.slangUsed(), source.hedgeCount(), source.words(), source.comment(), verdict);
    }

    private static Verdict verdict(double quality) {
        return new Verdict(List.of(new Verdict.Fact("ключевой факт", quality)), 0.0, 0.0, new int[0], new double[0],
                quality, quality, quality, "frida", 10, false);
    }
}
