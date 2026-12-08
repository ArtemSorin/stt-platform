package ru.sttplatform.analytics.export;

import ru.sttplatform.analytics.engine.InterviewDetails;

import java.io.IOException;
import java.util.Set;

/** Выбирает формат отчёта по закреплённому банку и сохраняет старые выгрузки других банков. */
public final class InterviewExcelReport {
    private static final Set<String> JAVA_QUESTION_IDS = javaQuestionIds();

    private InterviewExcelReport() {}

    /** Формирует IT One для Java-банка, а прежний отчёт — для ранее поддерживавшихся каталогов.
     * @param details подробные данные окончательной оценки
     * @return байты XLSX
     * @throws IOException если данные Java-банка или его шаблон не прошли проверку
     */
    public static byte[] build(InterviewDetails details) throws IOException {
        if (details == null) throw new IllegalArgumentException("Нет данных интервью для XLSX");
        boolean containsJavaQuestion = details.reportQuestions().stream()
                .anyMatch(question -> JAVA_QUESTION_IDS.contains(question.questionId()));
        return containsJavaQuestion ? ItOneReportTemplate.build(details) : LegacyInterviewExcelReport.build(details);
    }

    /** Формирует анкету по подтверждённым вопросам сессии.
     * @param details данные оценки и закреплённого каталога
     * @param asked последовательность предъявлений или {@code null} для старого задания
     * @return байты отчёта
     * @throws IOException если данные нельзя безопасно разместить в шаблоне
     */
    public static byte[] build(InterviewDetails details, java.util.List<AskedQuestion> asked,
                               java.util.List<OccurrenceAnswer> answers) throws IOException {
        if (asked == null) return build(details);
        return ItOneReportTemplate.build(details, asked, answers);
    }

    private static Set<String> javaQuestionIds() {
        java.util.HashSet<String> ids = new java.util.HashSet<>();
        for (int i = 1; i <= 50; i++) ids.add("Q" + String.format(java.util.Locale.ROOT, "%03d", i));
        return Set.copyOf(ids);
    }
}
