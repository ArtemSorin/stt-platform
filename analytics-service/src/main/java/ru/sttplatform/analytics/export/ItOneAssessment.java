package ru.sttplatform.analytics.export;

import ru.sttplatform.analytics.engine.InterviewDetails;
import ru.sttplatform.analytics.engine.Verdict;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Переводит доказательства интервью в оценку 1–5, сохраняя источник оценки в поле комментария. */
public final class ItOneAssessment {
    private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{N}]+", Pattern.UNICODE_CHARACTER_CLASS);
    private static final Pattern ADMISSION = Pattern.compile(
            "(?iuU)(?:\\bне\\s+(?:знаю|помню|сталкивался|уверен)\\b|\\bзатрудняюсь\\s+ответить\\b|\\bбез\\s+опыта\\b)");

    private static final int MIN_INCOMPLETE_WORDS = 12;
    private static final double MIN_INCOMPLETE_BANK_COVERAGE = 1.0 / 3.0;

    private ItOneAssessment() {}

    /** Оценивает один вопрос по финальным результатам FRIDA либо по резервным признакам банка.
     * @param question вопрос и его фактические ответы
     * @return оценка, источник и краткое обоснование; оценка может быть пустой
     */
    public static Result evaluate(InterviewDetails.ReportQuestion question) {
        if (question == null) throw new IllegalArgumentException("Не задан вопрос отчёта");
        if (question.answerState() != InterviewDetails.AnswerState.ANSWERED || question.result() == null)
            return new Result(null, EvidenceSource.NONE, stateComment(question.answerState()), 0, 0, 0);

        var detail = question.result();
        List<InterviewDetails.AttemptDetail> answered = detail.attempts().stream()
                .filter(InterviewDetails.AttemptDetail::answered).toList();
        String transcript = answered.stream().map(InterviewDetails.AttemptDetail::answer)
                .filter(value -> value != null && !value.isBlank()).reduce("", (left, right) -> left + " " + right).strip();
        boolean explicitAdmission = ADMISSION.matcher(transcript).find();
        int words = countWords(transcript);
        if (words < 4 && !explicitAdmission)
            return insufficient("Итоговый текст слишком короткий для оценки", answered.size());

        List<Verdict> verdicts = new ArrayList<>();
        for (InterviewDetails.AttemptDetail attempt : answered) {
            Verdict verdict = attempt.followUp() ? attempt.followUpScoring() : detail.verdict();
            if (verdict != null && verdict.hasFacts() && "frida".equalsIgnoreCase(verdict.source()))
                verdicts.add(verdict);
        }
        double bankCoverage = answered.stream().mapToDouble(InterviewDetails.AttemptDetail::bankCoverageAfter).max().orElse(0);
        if (!verdicts.isEmpty())
            return fromFrida(verdicts, answered, detail.terminology(), explicitAdmission, bankCoverage);

        boolean incomplete = answered.stream().anyMatch(InterviewDetails.AttemptDetail::transcriptIncomplete);
        // Transcript length alone is not evidence; use only coverage recomputed against the
        // bank from final answers (not the original live verdict or FRIDA's coverage).
        if (incomplete && (words < MIN_INCOMPLETE_WORDS || bankCoverage < MIN_INCOMPLETE_BANK_COVERAGE || explicitAdmission))
            return insufficient("Финальная транскрипция неполная, FRIDA не вернула пригодную оценку и по правилам банка недостаточно подтверждений", answered.size());

        double quality = explicitAdmission ? 0
                : clamp(0.50 * detail.coverage() + 0.25 * detail.completeness() / 10.0
                + 0.25 * detail.technical() / 10.0);
        int score = grade(quality);
        String comment = String.format(Locale.ROOT,
                "Резервная оценка по правилам активного банка: %d/5; покрытие %.0f%%, полнота %.0f%%, техническая точность %.0f%%. FRIDA не вернула пригодный вердикт по финальному тексту.",
                score, detail.coverage() * 100, detail.completeness() * 10, detail.technical() * 10);
        if (incomplete)
            comment += " Предварительно по доступной части финальной транскрипции; транскрипция неполная.";
        return new Result(score, EvidenceSource.BANK_FALLBACK, comment, quality, 0, answered.size());
    }

    private static Result fromFrida(List<Verdict> verdicts, List<InterviewDetails.AttemptDetail> answered,
                                    double terminology, boolean explicitAdmission, double bankCoverage) {
        double qualitySum = 0;
        double coverageSum = 0;
        double completenessSum = 0;
        double correctnessSum = 0;
        int completenessCount = 0;
        int correctnessCount = 0;
        int saidFacts = 0;
        int totalFacts = 0;
        for (Verdict verdict : verdicts) {
            double coverage = verdict.factsCoverage();
            double weighted = 0.50 * coverage;
            double weights = 0.50;
            if (verdict.completeness() != null) {
                weighted += 0.30 * verdict.completeness();
                weights += 0.30;
                completenessSum += verdict.completeness();
                completenessCount++;
            }
            if (verdict.correctness() != null) {
                weighted += 0.20 * verdict.correctness();
                weights += 0.20;
                correctnessSum += verdict.correctness();
                correctnessCount++;
            }
            double quality = weighted / weights;
            boolean modelFlagsPoorAnswer = ((verdict.ignorance() != null && verdict.ignorance() >= 0.60)
                    || (verdict.offTopic() != null && verdict.offTopic() >= 0.60)) && coverage < 0.25;
            boolean textAndBankConfirmNoKnowledge = explicitAdmission && bankCoverage < 0.25;
            if (modelFlagsPoorAnswer || textAndBankConfirmNoKnowledge)
                quality = Math.min(quality, 0.10);
            qualitySum += clamp(quality);
            coverageSum += coverage;
            totalFacts += verdict.facts().size();
            saidFacts += (int) verdict.facts().stream().filter(fact -> fact.p() >= 0.5).count();
        }
        double quality = qualitySum / verdicts.size();
        int score = grade(quality);
        EvidenceSource source = verdicts.size() >= answered.size()
                ? EvidenceSource.FRIDA : EvidenceSource.PARTIAL_FRIDA;
        String provenance = source == EvidenceSource.FRIDA
                ? "FRIDA по финальной транскрипции"
                : String.format(Locale.ROOT, "частичная оценка FRIDA: %d из %d ответов", verdicts.size(), answered.size());
        String metrics = String.format(Locale.ROOT, "факты %d из %d, покрытие %.0f%%",
                saidFacts, totalFacts, coverageSum / verdicts.size() * 100);
        if (completenessCount > 0) metrics += String.format(Locale.ROOT, ", полнота %.0f%%", completenessSum / completenessCount * 100);
        if (correctnessCount > 0) metrics += String.format(Locale.ROOT, ", точность %.0f%%", correctnessSum / correctnessCount * 100);
        if (Double.isFinite(terminology)) metrics += String.format(Locale.ROOT, ", терминология по общему отчёту %.0f%%", terminology * 10);
        String comment = provenance + ": " + score + "/5; " + metrics + ".";
        if (explicitAdmission && bankCoverage < 0.25)
            comment += " Оценка ограничена явным признанием незнания при низком покрытии банка.";
        if (answered.stream().anyMatch(InterviewDetails.AttemptDetail::transcriptIncomplete))
            comment += " Транскрипция помечена как неполная.";
        return new Result(score, source, comment, quality, verdicts.size(), answered.size());
    }

    private static Result insufficient(String reason, int answered) {
        return new Result(null, EvidenceSource.NONE, "Недостаточно данных: " + reason + ". Оценка не выставлена.",
                0, 0, answered);
    }

    private static String stateComment(InterviewDetails.AnswerState state) {
        return switch (state) {
            case NOT_SELECTED -> "Не выбран в план этого интервью; оценка не выставлена.";
            case NOT_ASKED -> "Не задан до завершения интервью; оценка не выставлена.";
            case SKIPPED -> "Вопрос задан, ответ не получен; оценка не выставлена.";
            case ANSWERED -> "Недостаточно данных для оценки; оценка не выставлена.";
        };
    }

    static int grade(double quality) {
        return Math.max(1, Math.min(5, 1 + (int) Math.floor(clamp(quality) * 5)));
    }

    private static int countWords(String text) {
        int count = 0;
        Matcher matcher = WORD.matcher(text);
        while (matcher.find()) count++;
        return count;
    }

    private static double clamp(double value) {
        if (!Double.isFinite(value)) return 0;
        return Math.max(0, Math.min(1, value));
    }

    /** Фиксирует источник рядом с выставленной оценкой.
     * @param score оценка 1–5 или {@code null}
     * @param source происхождение оценки
     * @param comment краткое обоснование для столбца комментариев
     * @param quality агрегированная доля 0–1
     * @param evaluatedAttempts число ответов с оценкой FRIDA
     * @param answeredAttempts число фактических ответов
     */
    public record Result(Integer score, EvidenceSource source, String comment, double quality,
                         int evaluatedAttempts, int answeredAttempts) {}

    /** Происхождение данных, которое показывается рядом с оценкой. */
    public enum EvidenceSource { FRIDA, PARTIAL_FRIDA, BANK_FALLBACK, NONE }
}
