package ru.sttplatform.analytics.export;

/** Подтверждённое предъявление вопроса из журнала конкретного интервью.
 * @param attemptId номер попытки ответа
 * @param questionId идентификатор основного вопроса в закреплённом банке
 * @param followUpId идентификатор уточнения или {@code null}
 * @param text фактически показанная формулировка
 * @param spoken фактически выбранный текст озвучки
 * @param questionSequence номер события вопроса в аналитике
 * @param audioSample позиция подтверждения на аудиошкале
 */
public record AskedQuestion(long attemptId, String questionId, String followUpId, String text,
                            String spoken, Long questionSequence, long audioSample) {}
