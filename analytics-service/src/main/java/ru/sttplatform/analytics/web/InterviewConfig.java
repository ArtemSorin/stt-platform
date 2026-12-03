package ru.sttplatform.analytics.web;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;
import ru.sttplatform.analytics.engine.DecisionPolicy;
import ru.sttplatform.analytics.engine.Glossary;
import ru.sttplatform.analytics.engine.InterviewKnowledge;
import ru.sttplatform.analytics.engine.QuestionBank;
import ru.sttplatform.analytics.engine.QuestionCatalog;
import org.springframework.beans.factory.annotation.Value;
import ru.sttplatform.analytics.engine.SpokenText;
import ru.sttplatform.analytics.judge.FridaJudge;
import ru.sttplatform.analytics.judge.JudgeProperties;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Создаёт банк знаний и политику принятия решений для интервью.
 *
 * @version 1.0.0
 */
@Configuration
public class InterviewConfig {
    @org.springframework.beans.factory.annotation.Value("${interview.judge.minimum-lexical-support:0.65}")
    private double minimumLexicalSupport = 0.65;
    @Value("${interview.followups-path:}")
    private String followupsPath = "";

    /**
     * Загружает каталог вопросов, словарь и произношение, затем прогревает банк знаний.
     *
     * @param p пути к каталогу и словарям
     * @return подготовленный банк знаний
     * @throws IOException при ошибке чтения, записи или обработки потока
     */
    @Bean
    public InterviewKnowledge interviewKnowledge(InterviewProperties p) throws IOException {
        boolean bundled = (p.questionsPath() == null || p.questionsPath().isBlank()) && followupsPath.isBlank();
        String tsv = load(p.questionsPath(), bundled ? "interview/team-questions.tsv" : "interview/questions.tsv");
        String glossary = load(p.glossaryPath(), "interview/glossary.txt");
        var questions = bundled
                ? QuestionCatalog.toQuestions(QuestionCatalog.parse(tsv,
                    load("", "interview/team-followups.tsv")))
                : followupsPath.isBlank() ? QuestionBank.parse(tsv)
                : QuestionCatalog.toQuestions(QuestionCatalog.parse(tsv,
                    Files.readString(Path.of(followupsPath), StandardCharsets.UTF_8)));
        InterviewKnowledge kb = InterviewKnowledge.build(questions, Glossary.parse(glossary))
                .withSpoken(SpokenText.parse(load(p.spokenPath(), "interview/spoken.txt")));
        kb.warmUp(30);   // прогрев JIT: первое реальное решение не должно быть «холодным»
        return kb;
    }

    static InterviewKnowledge catalogKnowledge(InterviewProperties properties, List<QuestionCatalog.Entry> entries) throws IOException {
        InterviewKnowledge knowledge = InterviewKnowledge.build(QuestionCatalog.toQuestions(entries),
                        Glossary.parse(load(properties.glossaryPath(), "interview/glossary.txt")))
                .withSpoken(SpokenText.parse(load(properties.spokenPath(), "interview/spoken.txt")));
        knowledge.warmUp(30);
        return knowledge;
    }

    /**
     * Создаёт политику переходов с порогами из настроек интервью и FRIDA.
     *
     * @param p настройки ограничений интервью
     * @param j настройки порогов FRIDA-Decisions
     * @return правила принятия решений по ответам
     */
    @Bean
    public DecisionPolicy decisionPolicy(InterviewProperties p, JudgeProperties j) {
        return new DecisionPolicy(p.maxFollowUps(), p.weakCoverage(),
                new DecisionPolicy.Thresholds(j.ignoranceP(), j.ignoranceMaxCoverage(), j.offTopicP(),
                        j.offTopicMaxCoverage(), j.stagnationDelta(), j.sufficientShift()), minimumLexicalSupport);
    }

    /**
     * Клиент смысловой оценки ответов моделью FRIDA-Decisions.
     *
     * @param j настройки модели
     * @return клиент; при {@code interview.judge.enabled=false} он всегда «не готов», и работают правила
     */
    @Bean
    public FridaJudge fridaJudge(JudgeProperties j) {
        if (j.enabled() && (j.decisionDeadlineMs() != 8000 || j.requestTimeoutMs() < 8000)) {
            throw new IllegalArgumentException("При включённой FRIDA ожидание решения должно быть 8000 мс, а HTTP-таймаут — не менее 8000 мс");
        }
        return new FridaJudge(j);
    }

    private static String load(String external, String classpath) throws IOException {
        if (external != null && !external.isBlank()) {
            return Files.readString(Path.of(external), StandardCharsets.UTF_8);
        }
        try (InputStream in = new ClassPathResource(classpath).getInputStream()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
