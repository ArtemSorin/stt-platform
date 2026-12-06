package ru.sttplatform.analytics.export;

import ru.sttplatform.analytics.engine.AnswerTiming;
import ru.sttplatform.analytics.engine.DecisionPolicy;
import ru.sttplatform.analytics.engine.Glossary;
import ru.sttplatform.analytics.engine.InterviewDetails;
import ru.sttplatform.analytics.engine.InterviewKnowledge;
import ru.sttplatform.analytics.engine.InterviewSession;
import ru.sttplatform.analytics.engine.Level;
import ru.sttplatform.analytics.engine.QuestionCatalog;
import ru.sttplatform.analytics.engine.Verdict;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/** Синтетическая сессия на той же закреплённой редакции банка, что используется приложением. */
public final class ItOneTestBank {
    private ItOneTestBank() {}

    public static InterviewKnowledge knowledge() throws IOException {
        var catalog = QuestionCatalog.parse(resource("interview/team-questions.tsv"),
                resource("interview/team-followups.tsv"));
        return InterviewKnowledge.build(QuestionCatalog.toQuestions(catalog),
                Glossary.parse(resource("interview/glossary.txt")));
    }

    public static List<QuestionCatalog.Entry> entries() throws IOException {
        return QuestionCatalog.parse(resource("interview/team-questions.tsv"),
                resource("interview/team-followups.tsv"));
    }

    public static InterviewDetails details(double probability) throws IOException {
        InterviewKnowledge knowledge = knowledge();
        InterviewSession session = new InterviewSession(knowledge, List.of(Level.INTERN), new DecisionPolicy(0, 0.08));
        InterviewSession.Prompt prompt = session.start();
        var question = knowledge.byId(prompt.questionId()).question();
        Verdict verdict = new Verdict(List.of(new Verdict.Fact("ключевой факт", probability)), 0.01, 0.01,
                new int[0], new double[0], probability, probability, probability, "frida", 12, false);
        session.submit(question.reference(), question.reference(), new AnswerTiming(1200, 12000), verdict);
        return session.details("Синтетический кандидат", Instant.parse("2026-03-08T10:00:00Z"),
                Map.of("Источник итогового текста", "Whisper"));
    }

    public static InterviewDetails unanswered() throws IOException {
        InterviewKnowledge knowledge = knowledge();
        InterviewSession session = new InterviewSession(knowledge, List.of(Level.INTERN), new DecisionPolicy(0, 0.08));
        session.start();
        return session.details("Кандидат без ответа", Instant.parse("2026-03-08T10:00:00Z"), Map.of());
    }

    private static String resource(String path) throws IOException {
        try (InputStream input = ItOneTestBank.class.getResourceAsStream("/" + path)) {
            if (input == null) throw new IOException("Не найден тестовый ресурс: " + path);
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
