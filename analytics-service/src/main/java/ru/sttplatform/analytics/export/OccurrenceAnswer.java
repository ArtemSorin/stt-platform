package ru.sttplatform.analytics.export;

/** Итоговый ответ, связанный с конкретным подтверждением вопроса.
 * @param attemptId номер попытки в журнале
 * @param text итоговый текст ответа
 * @param result результат конкретного предъявления основного вопроса
 */
public record OccurrenceAnswer(long attemptId, String text,
                               ru.sttplatform.analytics.engine.InterviewDetails.QuestionDetail result) {
    public OccurrenceAnswer(long attemptId, String text) { this(attemptId, text, null); }
}
