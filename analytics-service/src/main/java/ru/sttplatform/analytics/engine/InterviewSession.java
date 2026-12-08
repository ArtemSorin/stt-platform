package ru.sttplatform.analytics.engine;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Состояние одного собеседования: порядок вопросов, уточнения, накопление ответов.
 * submit() — горячий путь (микросекунды): разбор + решение. Остальное (отчёт) считается по требованию.
 * @version 1.0.0
 */
public final class InterviewSession {

    /**
     * Задаёт допустимый переход после анализа ответа.
     *
     * @version 1.0.0
     */
    public enum Action { ASK_FOLLOW_UP, NEXT_QUESTION, FINISH }

    /**
     * Описывает вопрос, который нужно показать или озвучить.
     *
     * @param questionId идентификатор вопроса в банке
     * @param number порядковый номер вопроса в сессии
     * @param total общее число запланированных вопросов
     * @param level уровень сложности
     * @param topic тема вопроса
     * @param text текст вопроса
     * @param followUp является ли вопрос уточняющим
     * @param followUpNumber номер уточнения
     * @param stableQuestionId постоянный ID основного вопроса
     * @param followUpId постоянный ID уточнения или null
     * @version 1.0.0
     */
    public record Prompt(int questionId, int number, int total, String level, String topic, String text,
                         boolean followUp, int followUpNumber, String stableQuestionId, String followUpId) {}

    /**
     * Содержит решение по ответу и следующий вопрос.
     *
     * @param action действие автомата интервью
     * @param reason причина решения
     * @param next следующий вопрос или {@code null} при завершении
     * @param analysis анализ текущего ответа
     * @param coverage покрытие эталонных понятий
     * @param lexicalCoverage независимое лексическое покрытие
     * @param engine источник решения
     * @param verdict заключение модели или {@code null}
     * @version 1.0.0
     */
    public record Step(Action action, String reason, Prompt next, AnswerAnalysis analysis, double coverage, double lexicalCoverage,
                       String engine, Verdict verdict) {}

    /** Состояние одной попытки ответа на вопрос.
     * @version 1.0.0
     */
    static final class Attempt {
        final String promptText;
        int followUpIndex = -1;
        String text = "";
        AnswerTiming timing = new AnswerTiming(0, 0);
        AnswerAnalysis analysis;
        boolean answered;
        int rank;          // 0 — промежуточный текст Vosk, 1 — финальный Vosk, 2 — Whisper
        String display = "";            // текст «как видит человек» (HashMap латиницей, без подмен для анализа)
        String action = "";
        String reason = "";
        java.time.Instant answeredAt;
        Verdict verdict;   // быстрая оценка модели, по которой принято решение
        Verdict scoring;   // фоновая оценка по критериям для отчёта (по самому точному тексту)
        Verdict followUpScoring;
        boolean transcriptIncomplete;

        Attempt(String promptText) {
            this.promptText = promptText;
        }

        /** Что известно о смысле ответа: быстрая оценка, дополненная фоновой. */
        Verdict effective() {
            return verdict == null ? scoring : verdict.mergedWith(scoring);
        }
    }

    /** Состояние вопроса, его ответов и уже использованных уточнений.
     * @version 1.0.0
     */
    static final class QuestionRun {
        final CompiledQuestion cq;
        final List<Attempt> attempts = new ArrayList<>();
        final boolean[] followUpAsked;
        boolean[] hits;
        int followUpsUsed;
        double lastCoverage;

        QuestionRun(CompiledQuestion cq) {
            this.cq = cq;
            this.followUpAsked = new boolean[cq.followUps().length];
            this.hits = new boolean[cq.poolSize()];
            this.attempts.add(new Attempt(cq.question().text()));
        }

        void recompute(AnswerAnalyzer analyzer) {
            hits = new boolean[cq.poolSize()];
            for (Attempt a : attempts) {
                if (a.answered) a.analysis = analyzer.analyze(cq, a.text, hits).withVerdict(a.effective());
            }
        }
    }

    private final InterviewKnowledge kb;
    private final AnswerAnalyzer analyzer;
    private final DecisionPolicy policy;
    private final List<CompiledQuestion> plan = new ArrayList<>();
    private final List<QuestionRun> runs = new ArrayList<>();
    private int pos = -1;
    private QuestionRun current;
    private QuestionRun lastRun;
    private Attempt lastAttempt;
    private boolean finished;
    private Snapshot undo;

    /** Создаёт интервью и формирует порядок вопросов выбранных уровней.
     * @param kb подготовленный банк вопросов
     * @param levels уровни вопросов; {@code null} или пустой список означает все уровни
     * @param policy правила принятия решений и переходов
     * @throws IllegalArgumentException если для выбранных уровней нет вопросов
     */
    public InterviewSession(InterviewKnowledge kb, List<Level> levels, DecisionPolicy policy) {
        this.kb = kb;
        this.analyzer = kb.analyzer();
        this.policy = policy;
        for (CompiledQuestion cq : kb.questions()) {
            if (levels == null || levels.isEmpty() || levels.contains(cq.level())) plan.add(cq);
        }
        // Новый каталог уже упорядочен явным полем order. Старый TSV сохраняет прежнее поведение.
        if (plan.stream().allMatch(cq -> !cq.question().explicitOrder()))
            plan.sort(Comparator.comparingInt(cq -> cq.level().ordinal()));
        if (plan.isEmpty()) throw new IllegalArgumentException("Нет вопросов для выбранных уровней");
    }

    /** Снимок сценария выбранных вопросов в порядке этого интервью.
     * @return неизменяемый список вопросов */
    public synchronized List<Question> scenarioQuestions() {
        return plan.stream().map(CompiledQuestion::question).toList();
    }

    /**
     * Начинает интервью и выбирает первый вопрос.
     *
     * @return вопрос для показа клиенту
     */
    public synchronized Prompt start() {
        pos = 0;
        current = new QuestionRun(plan.get(0));
        runs.add(current);
        return prompt(current, false, 0);
    }

    /** Принимает ответ, используя один текст и для анализа, и для показа.
     * @param text распознанный ответ
     * @param timing время ответа и длительность речи
     * @return решение интервью и следующий шаг
     */
    public synchronized Step submit(String text, AnswerTiming timing) {
        return submit(text, text, timing);
    }

    /** Принимает ответ с отдельным текстом для анализа и отображения.
     * @param text текст для анализа с каноническими терминами
     * @param display исходный текст для показа человеку
     * @param timing время ответа и длительность речи
     * @return решение интервью и следующий шаг
     */
    public synchronized Step submit(String text, String display, AnswerTiming timing) {
        return submit(text, display, timing, null);
    }

    /**
     * Принимает ответ и решает, что дальше.
     *
     * @param text текст для анализа (термины приведены к каноническим именам)
     * @param display текст для людей
     * @param timing тайминги ответа
     * @param v смысловое заключение модели или {@code null} — тогда решают правила на ключевых словах
     * @return решение и следующий вопрос
     */
    public synchronized Step submit(String text, String display, AnswerTiming timing, Verdict v) {
        if (current == null) throw new IllegalStateException("Интервью не начато или завершено");
        QuestionRun run = current;
        Attempt att = run.attempts.get(run.attempts.size() - 1);
        undo = new Snapshot(run, att, this);
        att.text = text == null ? "" : text;
        att.display = display == null ? att.text : display;
        att.timing = timing;
        att.answered = true;
        att.answeredAt = java.time.Instant.now();
        att.verdict = v;
        att.scoring = null;
        AnswerAnalysis lexical = analyzer.analyze(run.cq, att.text, run.hits);
        AnswerAnalysis a = lexical.withVerdict(v);
        att.analysis = a;
        double prev = run.lastCoverage;
        run.lastCoverage = a.coverage();
        lastRun = run;
        lastAttempt = att;

        DecisionPolicy.Decision d = policy.decide(run.cq, run.cq.level(), a, prev, run.followUpsUsed,
                run.followUpAsked, run.hits, v, lexical.coverage());
        att.reason = d.reason();
        if (d.followUp()) {
            att.action = "ASK_FOLLOW_UP";
            int idx = d.followUpIndex();
            run.followUpAsked[idx] = true;
            run.followUpsUsed++;
            Attempt followUpAttempt = new Attempt(run.cq.followUps()[idx].text());
            followUpAttempt.followUpIndex = idx;
            run.attempts.add(followUpAttempt);
            Prompt p = new Prompt(run.cq.id(), pos + 1, plan.size(), run.cq.level().title,
                    run.cq.question().topic(), run.cq.followUps()[idx].text(), true, run.followUpsUsed,
                    run.cq.question().stableId(), followUpId(run.cq.question(), idx));
            return new Step(Action.ASK_FOLLOW_UP, d.reason(), p, a, a.coverage(), lexical.coverage(), engine(v), v);
        }
        pos++;
        if (pos >= plan.size()) {
            att.action = "FINISH";
            current = null;
            finished = true;
            return new Step(Action.FINISH, d.reason(), null, a, a.coverage(), lexical.coverage(), engine(v), v);
        }
        att.action = "NEXT_QUESTION";
        current = new QuestionRun(plan.get(pos));
        runs.add(current);
        return new Step(Action.NEXT_QUESTION, d.reason(), prompt(current, false, 0), a, a.coverage(), lexical.coverage(), engine(v), v);
    }

    // ------------------------------------------------------------------ предварительное решение и откат

    /** Что решила бы система по этому тексту; сессию не меняет.
     * @param followUp требуется ли уточнение
     * @param reason причина решения
     * @param coverage покрытие понятий эталона
     * @param lexicalCoverage независимое лексическое покрытие
     * @param words число слов в тексте
     * @param followUpQuestion текст уточнения или {@code null}
     * @param engine источник предварительного решения
     * @param verdict заключение модели или {@code null}
     * @version 1.0.0
     */
    public record Peek(boolean followUp, String reason, double coverage, double lexicalCoverage, int words, String followUpQuestion,
                       String engine, Verdict verdict) {}

    /**
     * «Примерка» решения: используется на мягком конце ответа — решение уже готово, но пока не принято,
     * и если человек продолжит говорить, ничего не нужно откатывать.
     * @param text текст ответа кандидата
     * @return предварительный анализ и предполагаемое решение
     */
    public synchronized Peek peek(String text) {
        return peek(text, null);
    }

    /**
     * «Примерка» решения с заключением модели.
     *
     * @param text текст ответа
     * @param v заключение модели или {@code null} — тогда правила на ключевых словах
     * @return что решила бы система; сессию не меняет
     */
    public synchronized Peek peek(String text, Verdict v) {
        if (current == null) return new Peek(false, "finished", 0, 0, 0, null, engine(v), v);
        QuestionRun run = current;
        boolean[] hits = run.hits.clone();
        AnswerAnalysis lexical = analyzer.analyze(run.cq, text == null ? "" : text, hits);
        AnswerAnalysis a = lexical.withVerdict(v);
        DecisionPolicy.Decision d = policy.decide(run.cq, run.cq.level(), a, run.lastCoverage, run.followUpsUsed,
                run.followUpAsked, hits, v, lexical.coverage());
        String followUp = d.followUp() && d.followUpIndex() >= 0
                && d.followUpIndex() < run.cq.followUps().length
                ? run.cq.followUps()[d.followUpIndex()].text() : null;
        return new Peek(d.followUp(), d.reason(), a.coverage(), lexical.coverage(), a.words(), followUp, engine(v), v);
    }

    /** Состояние до последнего submit(): позволяет отменить решение, если человек всё-таки продолжил отвечать.
     * @version 1.0.0
     */
    private static final class Snapshot {
        final QuestionRun run;
        final Attempt att;
        final boolean[] hits;
        final double lastCoverage;
        final QuestionRun lastRun;
        final Attempt lastAttempt;
        final int pos;
        final QuestionRun current;
        final boolean finished;
        final int runsSize;
        final int followUpsUsed;
        final boolean[] followUpAsked;
        final int attemptsSize;
        final String text, display, action, reason;
        final AnswerTiming timing;
        final boolean answered;
        final AnswerAnalysis analysis;
        final java.time.Instant answeredAt;
        final int rank;
        final Verdict verdict, scoring;
        final boolean transcriptIncomplete;

        Snapshot(QuestionRun run, Attempt att, InterviewSession s) {
            this.run = run;
            this.att = att;
            this.hits = run.hits.clone();
            this.lastCoverage = run.lastCoverage;
            this.lastRun = s.lastRun;
            this.lastAttempt = s.lastAttempt;
            this.pos = s.pos;
            this.current = s.current;
            this.finished = s.finished;
            this.runsSize = s.runs.size();
            this.followUpsUsed = run.followUpsUsed;
            this.followUpAsked = run.followUpAsked.clone();
            this.attemptsSize = run.attempts.size();
            this.text = att.text;
            this.display = att.display;
            this.action = att.action;
            this.reason = att.reason;
            this.timing = att.timing;
            this.answered = att.answered;
            this.analysis = att.analysis;
            this.answeredAt = att.answeredAt;
            this.rank = att.rank;
            this.verdict = att.verdict;
            this.scoring = att.scoring;
            this.transcriptIncomplete = att.transcriptIncomplete;
        }
    }

    /**
     * Отменяет последнее решение (следующий вопрос или уточнение не задавались «по-настоящему»).
     * @return вопрос, на который кандидат продолжает отвечать, или null, если откатывать нечего
     */
    public synchronized Prompt undoLast() {
        Snapshot s = undo;
        if (s == null) return null;
        undo = null;
        while (runs.size() > s.runsSize) runs.remove(runs.size() - 1);
        pos = s.pos;
        current = s.current;
        finished = s.finished;
        QuestionRun run = s.run;
        while (run.attempts.size() > s.attemptsSize) run.attempts.remove(run.attempts.size() - 1);
        System.arraycopy(s.followUpAsked, 0, run.followUpAsked, 0, s.followUpAsked.length);
        run.followUpsUsed = s.followUpsUsed;
        run.hits = s.hits;
        run.lastCoverage = s.lastCoverage;
        lastRun = s.lastRun;
        lastAttempt = s.lastAttempt;
        Attempt att = s.att;
        att.text = s.text;
        att.display = s.display;
        att.timing = s.timing;
        att.answered = s.answered;
        att.analysis = s.analysis;
        att.action = s.action;
        att.reason = s.reason;
        att.answeredAt = s.answeredAt;
        att.rank = s.rank;
        att.verdict = s.verdict;
        att.scoring = s.scoring;
        att.transcriptIncomplete = s.transcriptIncomplete;
        int idx = run.attempts.indexOf(att);
        if (idx <= 0) return prompt(run, false, 0);
        return new Prompt(run.cq.id(), pos + 1, plan.size(), run.cq.level().title, run.cq.question().topic(),
                att.promptText, true, idx, run.cq.question().stableId(), followUpId(run.cq.question(), att.followUpIndex));
    }

    /** Ссылка на конкретный ответ — чтобы точный текст можно было подменить позже, в том числе из другого потока.
     * @version 1.0.0
     */
    public static final class AttemptRef {
        final QuestionRun run;
        final Attempt attempt;

        AttemptRef(QuestionRun run, Attempt attempt) {
            this.run = run;
            this.attempt = attempt;
        }
    }

    /** Координаты попытки в сохранённом состоянии интервью.
     * @param runIndex индекс заданного вопроса
     * @param attemptIndex индекс попытки в вопросе */
    public record SavedAttemptRef(int runIndex, int attemptIndex) {}

    /** Сохранённые данные попытки ответа.
     * @param promptText текст заданного вопроса
     * @param followUpIndex индекс уточнения либо -1
     * @param text нормализованный текст
     * @param display исходный текст
     * @param timing временные характеристики
     * @param answered признак принятого ответа
     * @param rank источник текста
     * @param action принятое действие
     * @param reason причина действия
     * @param answeredAt время ответа */
    public record SavedAttempt(String promptText, int followUpIndex, String text, String display,
                               AnswerTiming timing, boolean answered, int rank, String action,
                               String reason, String answeredAt) {}

    /** Состояние одного заданного основного вопроса.
     * @param questionId постоянный ID вопроса
     * @param attempts попытки в порядке задавания
     * @param followUpAsked признаки заданных уточнений
     * @param followUpsUsed число использованных уточнений
     * @param lastCoverage последнее покрытие эталона */
    public record SavedRun(String questionId, List<SavedAttempt> attempts, List<Boolean> followUpAsked,
                           int followUpsUsed, double lastCoverage) {}

    /** Снимок состояния после закрытия живого этапа.
     * @param runs заданные вопросы и попытки
     * @param position позиция в плане вопросов
     * @param currentRun индекс текущего вопроса либо -1
     * @param lastAttempt последняя принятая попытка или null
     * @param finished завершён ли банк вопросов */
    public record SavedState(List<SavedRun> runs, int position, int currentRun,
                             SavedAttemptRef lastAttempt, boolean finished) {}

    /** Сохраняет фактически принятые решения без повторного запуска политики переходов.
     * @return снимок состояния для отложенной обработки */
    public synchronized SavedState saveState() {
        List<SavedRun> savedRuns = new ArrayList<>();
        for (QuestionRun run : runs) {
            List<SavedAttempt> attempts = new ArrayList<>();
            for (Attempt attempt : run.attempts) {
                attempts.add(new SavedAttempt(attempt.promptText, attempt.followUpIndex, attempt.text,
                        attempt.display, attempt.timing, attempt.answered, attempt.rank, attempt.action,
                        attempt.reason, attempt.answeredAt == null ? null : attempt.answeredAt.toString()));
            }
            List<Boolean> asked = new ArrayList<>();
            for (boolean value : run.followUpAsked) asked.add(value);
            savedRuns.add(new SavedRun(run.cq.question().stableId(), List.copyOf(attempts),
                    List.copyOf(asked), run.followUpsUsed, run.lastCoverage));
        }
        return new SavedState(List.copyOf(savedRuns), pos, runs.indexOf(current),
                lastAttempt == null ? null : saveAttemptRef(new AttemptRef(lastRun, lastAttempt)), finished);
    }

    /** Переводит ссылку на попытку в координаты снимка.
     * @param ref ссылка из этой сессии
     * @return координаты попытки
     * @throws IllegalArgumentException если ссылка не принадлежит сессии */
    public synchronized SavedAttemptRef saveAttemptRef(AttemptRef ref) {
        if (ref == null) throw new IllegalArgumentException("Отсутствует ссылка на ответ");
        int runIndex = runs.indexOf(ref.run);
        int attemptIndex = runIndex < 0 ? -1 : ref.run.attempts.indexOf(ref.attempt);
        if (attemptIndex < 0) throw new IllegalArgumentException("Ответ не принадлежит интервью");
        return new SavedAttemptRef(runIndex, attemptIndex);
    }

    /** Восстанавливает ссылку на попытку из снимка.
     * @param ref сохранённые координаты
     * @return ссылка на восстановленный ответ
     * @throws IllegalArgumentException при недопустимых координатах */
    public synchronized AttemptRef restoreAttemptRef(SavedAttemptRef ref) {
        if (ref == null || ref.runIndex() < 0 || ref.runIndex() >= runs.size())
            throw new IllegalArgumentException("Неверный индекс вопроса");
        QuestionRun run = runs.get(ref.runIndex());
        if (ref.attemptIndex() < 0 || ref.attemptIndex() >= run.attempts.size())
            throw new IllegalArgumentException("Неверный индекс ответа");
        return new AttemptRef(run, run.attempts.get(ref.attemptIndex()));
    }

    /** Восстанавливает сохранённые ответы и порядок вопросов из закреплённого банка.
     * @param state снимок закрытого живого этапа
     * @throws IllegalArgumentException если снимок не соответствует банку */
    public synchronized void restoreState(SavedState state) {
        if (state == null || state.runs() == null || state.position() < -1
                || state.position() > plan.size() || state.currentRun() < -1
                || state.currentRun() >= state.runs().size())
            throw new IllegalArgumentException("Некорректное состояние интервью");
        List<QuestionRun> restored = new ArrayList<>();
        for (int index = 0; index < state.runs().size(); index++) {
            SavedRun saved = state.runs().get(index);
            if (saved == null || index >= plan.size()
                    || !plan.get(index).question().stableId().equals(saved.questionId())
                    || saved.attempts() == null || saved.attempts().isEmpty()
                    || saved.followUpAsked() == null
                    || saved.followUpAsked().size() != plan.get(index).followUps().length
                    || saved.followUpsUsed() < 0 || saved.followUpsUsed() > saved.followUpAsked().size())
                throw new IllegalArgumentException("Снимок не соответствует версии банка");
            QuestionRun run = new QuestionRun(plan.get(index));
            run.attempts.clear();
            for (SavedAttempt item : saved.attempts()) {
                if (item == null || item.promptText() == null || item.text() == null || item.display() == null
                        || item.timing() == null || item.followUpIndex() < -1
                        || item.followUpIndex() >= run.followUpAsked.length)
                    throw new IllegalArgumentException("Некорректная попытка ответа");
                Attempt attempt = new Attempt(item.promptText());
                attempt.followUpIndex = item.followUpIndex();
                attempt.text = item.text();
                attempt.display = item.display();
                attempt.timing = item.timing();
                attempt.answered = item.answered();
                attempt.rank = item.rank();
                attempt.action = item.action();
                attempt.reason = item.reason();
                try {
                    attempt.answeredAt = item.answeredAt() == null ? null : java.time.Instant.parse(item.answeredAt());
                } catch (java.time.format.DateTimeParseException error) {
                    throw new IllegalArgumentException("Некорректное время ответа", error);
                }
                run.attempts.add(attempt);
            }
            for (int i = 0; i < run.followUpAsked.length; i++) {
                if (saved.followUpAsked().get(i) == null) throw new IllegalArgumentException("Некорректное уточнение");
                run.followUpAsked[i] = saved.followUpAsked().get(i);
            }
            run.followUpsUsed = saved.followUpsUsed();
            run.lastCoverage = saved.lastCoverage();
            run.recompute(analyzer);
            restored.add(run);
        }
        if (state.lastAttempt() != null && (state.lastAttempt().runIndex() < 0
                || state.lastAttempt().runIndex() >= restored.size()
                || state.lastAttempt().attemptIndex() < 0
                || state.lastAttempt().attemptIndex() >= restored.get(state.lastAttempt().runIndex()).attempts.size()))
            throw new IllegalArgumentException("Некорректная последняя попытка");
        runs.clear();
        runs.addAll(restored);
        pos = state.position();
        current = state.currentRun() < 0 ? null : runs.get(state.currentRun());
        finished = state.finished();
        undo = null;
        AttemptRef last = state.lastAttempt() == null ? null : restoreAttemptRef(state.lastAttempt());
        lastRun = last == null ? null : last.run;
        lastAttempt = last == null ? null : last.attempt;
    }

    /**
     * Что отправить модели, чтобы оценить ответ на текущий вопрос (основной или уточняющий).
     *
     * @param answerDisplay текст ответа, как его видит человек (латиницей, без подмен для анализа)
     * @return вопрос, эталон, факты, предыдущие реплики и ещё не заданные уточнения
     */
    public synchronized JudgeInput judgeInput(String answerDisplay) {
        if (current == null) throw new IllegalStateException("Интервью не начато или завершено");
        QuestionRun run = current;
        return buildInput(run, run.attempts.get(run.attempts.size() - 1), answerDisplay);
    }

    /**
     * То же для уже принятого ответа — например, чтобы пересчитать оценки по уточнённому тексту Whisper.
     *
     * @param ref ссылка на попытку
     * @return данные для модели; текст ответа — актуальный текст попытки
     */
    public synchronized JudgeInput judgeInput(AttemptRef ref) {
        Attempt att = ref.attempt;
        return buildInput(ref.run, att, att.display == null || att.display.isBlank() ? att.text : att.display);
    }

    private JudgeInput buildInput(QuestionRun run, Attempt target, String targetText) {
        List<JudgeInput.Turn> turns = new ArrayList<>();
        for (Attempt a : run.attempts) {
            if (a == target) {
                turns.add(new JudgeInput.Turn(a.promptText, targetText == null ? "" : targetText));
                break;
            }
            if (a.answered) {
                turns.add(new JudgeInput.Turn(a.promptText, a.display == null || a.display.isBlank() ? a.text : a.display));
            }
        }
        List<JudgeInput.FollowUpOption> options = new ArrayList<>();
        CompiledQuestion.FollowUp[] fus = run.cq.followUps();
        for (int j = 0; j < fus.length; j++) {
            if (!run.followUpAsked[j]) options.add(new JudgeInput.FollowUpOption(j, fus[j].text()));
        }
        Question q = run.cq.question();
        return new JudgeInput(run.cq.level().title, q.topic(), q.text(), q.reference(), q.notes(),
                Facts.split(q.reference()), turns, options);
    }

    /** Проверяет, есть ли фактический текст для оценки.
     * @param ref ссылка на попытку
     * @return есть ли непустой текст ответа */
    public synchronized boolean hasAnswerText(AttemptRef ref) {
        return ref != null && ref.attempt.answered && ref.attempt.display != null
                && !ref.attempt.display.isBlank();
    }

    /** Строит вход для отдельной оценки уточнения с его собственным эталоном.
     * @param ref ссылка на попытку
     * @return вход модели или null для основного вопроса и отсутствующего эталона */
    public synchronized JudgeInput followUpJudgeInput(AttemptRef ref) {
        if (ref == null || ref.attempt.followUpIndex < 0) return null;
        Question q = ref.run.cq.question();
        if (q.followUpDetails().isEmpty()) return null;
        var detail = q.followUpDetails().get(ref.attempt.followUpIndex);
        if (detail.reference().isBlank()) return null;
        String answer = ref.attempt.display == null ? "" : ref.attempt.display;
        return new JudgeInput(q.level().title, q.topic(), detail.text(), detail.reference(), detail.notes(),
                Facts.split(detail.reference()), List.of(new JudgeInput.Turn(detail.text(), answer)), List.of());
    }

    /** Проверяет, отсутствует ли эталон у заданного уточнения.
     * @param ref ссылка на попытку
     * @return true, если уточнение нельзя оценить отдельно */
    public synchronized boolean missingFollowUpReference(AttemptRef ref) {
        if (ref == null || ref.attempt.followUpIndex < 0) return false;
        var details = ref.run.cq.question().followUpDetails();
        return details.isEmpty() || details.get(ref.attempt.followUpIndex).reference().isBlank();
    }

    /** Сохраняет оценку отдельного уточнения для детального отчёта.
     * @param ref ссылка на попытку
     * @param verdict результат модели */
    public synchronized void applyFollowUpScoring(AttemptRef ref, Verdict verdict) {
        if (ref != null) ref.attempt.followUpScoring = verdict;
    }

    /** Проверяет соответствие ответа фактически заданному вопросу и уточнению.
     * @param ref ссылка на попытку
     * @param questionId постоянный ID вопроса
     * @param followUpId ID уточнения или null
     * @return соответствует ли ответ указанным ID */
    public synchronized boolean matchesAnswer(AttemptRef ref, String questionId, String followUpId) {
        if (ref == null || !ref.run.cq.question().stableId().equals(questionId)) return false;
        String expected = followUpId(ref.run.cq.question(), ref.attempt.followUpIndex);
        return java.util.Objects.equals(expected, followUpId);
    }

    /** Заменяет live-текст итоговым, включая подтверждённый пустой результат.
     * @param ref ссылка на попытку
     * @param text нормализованный текст
     * @param display текст для отображения
     * @param whisper получен ли текст из итогового Whisper
     * @throws IllegalArgumentException если входные данные отсутствуют */
    public synchronized void replaceFinalAnswer(AttemptRef ref, String text, String display, boolean whisper) {
        replaceFinalAnswer(ref, text, display, whisper, false);
    }

    /** Заменяет live-текст итоговой расшифровкой и сохраняет качество именно этой попытки.
     * @param ref ссылка на попытку
     * @param text нормализованный текст
     * @param display текст для отображения
     * @param whisper получен ли текст из итогового Whisper
     * @param transcriptIncomplete есть ли в расшифровке спорные или нераспознанные участки
     * @throws IllegalArgumentException если входные данные отсутствуют
     */
    public synchronized void replaceFinalAnswer(AttemptRef ref, String text, String display, boolean whisper,
                                                boolean transcriptIncomplete) {
        if (ref == null || text == null || display == null) throw new IllegalArgumentException("Нет итогового ответа");
        ref.attempt.text = text;
        ref.attempt.display = display;
        ref.attempt.rank = whisper ? 2 : 1;
        ref.attempt.transcriptIncomplete = transcriptIncomplete;
        ref.attempt.verdict = null;
        ref.attempt.scoring = null;
        ref.run.recompute(analyzer);
    }

    /** Удаляет предварительные вердикты, чтобы итог не зависел от live-текста. */
    public synchronized void clearRealtimeVerdicts() {
        for (QuestionRun run : runs) {
            for (Attempt attempt : run.attempts) {
                attempt.verdict = null;
                attempt.scoring = null;
                attempt.followUpScoring = null;
            }
            run.recompute(analyzer);
        }
    }

    /**
     * Сохраняет фоновую оценку по критериям и пересчитывает оценку вопроса.
     *
     * @param ref ссылка на попытку, для которой считали
     * @param scoring заключение модели
     */
    public synchronized void applyScoring(AttemptRef ref, Verdict scoring) {
        if (ref == null || scoring == null) return;
        ref.attempt.scoring = scoring;
        ref.run.recompute(analyzer);
    }

    private static String engine(Verdict v) {
        return v != null && v.hasFacts() ? "frida" : "rules";
    }

    /**
     * Возвращает ссылку на последнюю сохранённую попытку текущего интервью.
     *
     * @return ссылка на попытку или {@code null}, если попыток ещё нет
     */
    public synchronized AttemptRef lastAttempt() {
        return lastAttempt == null ? null : new AttemptRef(lastRun, lastAttempt);
    }

    /**
     * Подменяет текст ответа более точным (финал Vosk → rank 1, Whisper → rank 2) и пересчитывает оценку этого вопроса.
     * Менее точный источник не затирает более точный.
     * @param ref ссылка на сохранённую попытку
     * @param text текст ответа кандидата
     * @param rank приоритет источника распознавания
     */
    public synchronized void refine(AttemptRef ref, String text, int rank) {
        refine(ref, text, text, rank);
    }

    /**
     * Заменяет текст сохранённой попытки результатом более точного распознавания.
     *
     * @param ref ссылка на сохранённую попытку
     * @param text текст ответа кандидата
     * @param display текст для показа пользователю
     * @param rank приоритет источника распознавания
     */
    public synchronized void refine(AttemptRef ref, String text, String display, int rank) {
        if (ref == null || text == null || text.isBlank() || rank < ref.attempt.rank) return;
        if (!text.equals(ref.attempt.text)) ref.attempt.scoring = null;   // оценка относилась к прежнему тексту
        ref.attempt.text = text;
        ref.attempt.display = display == null || display.isBlank() ? text : display;
        ref.attempt.rank = rank;
        ref.run.recompute(analyzer);
    }

    /**
     * Возвращает банк знаний текущего интервью.
     *
     * @return подготовленный банк знаний
     */
    public InterviewKnowledge knowledge() {
        return kb;
    }

    /**
     * Собирает оценки по вопросам и итог интервью.
     *
     * @return итоговые оценки интервью
     */
    public synchronized InterviewReport report() {
        List<QuestionRun> answered = new ArrayList<>();
        for (QuestionRun r : runs) {
            if (r.attempts.get(0).answered) answered.add(r);
        }
        return InterviewScorer.score(kb, answered, plan.size(), !finished);
    }

    /** Формирует подробные данные для Excel-отчёта.
     * @param candidate имя кандидата или подпись сессии
     * @param startedAt время начала интервью
     * @param settings настройки, фиксируемые в отчёте
     * @return подробные результаты интервью, включая эталонные ответы
     */
    public synchronized InterviewDetails details(String candidate, java.time.Instant startedAt,
                                                 java.util.Map<String, String> settings) {
        List<QuestionRun> answered = new ArrayList<>();
        for (QuestionRun r : runs) {
            if (r.attempts.get(0).answered) answered.add(r);
        }
        InterviewReport rep = InterviewScorer.score(kb, answered, plan.size(), !finished);

        java.util.Set<String> levels = new java.util.LinkedHashSet<>();
        for (CompiledQuestion cq : plan) levels.add(cq.level().title);

        java.util.Set<Integer> termsAll = new java.util.LinkedHashSet<>();
        java.util.Set<Integer> slangAll = new java.util.LinkedHashSet<>();
        List<InterviewDetails.QuestionDetail> out = new ArrayList<>();
        java.util.Map<String, InterviewDetails.QuestionDetail> detailsByQuestion = new java.util.HashMap<>();
        int number = 0;
        for (QuestionRun r : answered) {
            InterviewScorer.RunScore rs = InterviewScorer.scoreRun(kb, r);
            if (rs == null) continue;
            number++;
            CompiledQuestion cq = r.cq;

            List<InterviewDetails.ConceptDetail> concepts = new ArrayList<>();
            Verdict verdict = rs.verdict();
            if (verdict != null) {
                // смысловая проверка: что из эталона кандидат реально сообщил (а не какие слова совпали)
                double w = 1.0 / verdict.facts().size();
                for (Verdict.Fact f : verdict.facts()) {
                    concepts.add(new InterviewDetails.ConceptDetail(f.text(), w, true, f.p() >= 0.5));
                }
            } else {
                for (int p = 0; p < cq.poolSize(); p++) {
                    concepts.add(new InterviewDetails.ConceptDetail(kb.label(cq.poolIds()[p]), cq.poolW()[p], cq.core()[p], r.hits[p]));
                }
            }
            List<InterviewDetails.FollowUpInfo> fus = new ArrayList<>();
            for (int j = 0; j < cq.followUps().length; j++) {
                fus.add(new InterviewDetails.FollowUpInfo(cq.followUps()[j].text(), r.followUpAsked[j]));
            }
            List<String> terms = new ArrayList<>();
            List<String> slang = new ArrayList<>();
            for (int id : rs.glossaryIds()) {
                (kb.kindOf(id) == InterviewKnowledge.SLANG ? slang : terms).add(kb.label(id));
                (kb.kindOf(id) == InterviewKnowledge.SLANG ? slangAll : termsAll).add(id);
            }

            List<InterviewDetails.AttemptDetail> attempts = new ArrayList<>();
            boolean[] bankHits = new boolean[cq.poolSize()];
            int fu = 0;
            for (int i = 0; i < r.attempts.size(); i++) {
                Attempt a = r.attempts.get(i);
                boolean isFu = i > 0;
                if (isFu) fu++;
                AnswerTiming t = a.timing;
                int w = a.analysis == null ? 0 : a.analysis.words();
                Double wpm = (a.answered && w > 0 && t.speechMs() >= 2000) ? w / (t.speechMs() / 60000.0) : null;
                double sp = a.answered ? InterviewScorer.speedOf(w, t) : 0;
                double bankCoverageAfter = a.answered ? analyzer.analyze(cq, a.text, bankHits).coverage() : 0;
                String src = a.rank >= 2 ? "Whisper" : a.rank == 1 ? "Vosk" : "Vosk (быстрый)";
                attempts.add(new InterviewDetails.AttemptDetail(isFu, isFu ? fu : 0, a.promptText,
                        a.display == null || a.display.isBlank() ? a.text : a.display, a.answered, src, w,
                        t.latencyMs(), t.speechMs(), wpm, sp, a.analysis == null ? 0 : a.analysis.coverage(),
                        a.action, a.reason, a.answeredAt, a.followUpScoring, a.transcriptIncomplete, bankCoverageAfter));
            }
            InterviewDetails.QuestionDetail detail = new InterviewDetails.QuestionDetail(number, cq.level().title, cq.question().topic(),
                    cq.question().text(), cq.question().reference(), cq.question().notes(), fus, attempts, concepts,
                    rs.coverage(), rs.completeness(), rs.technical(), rs.terminology(), rs.speed(),
                    terms, slang, rs.hedge(), rs.words(), comment(r, rs), rs.verdict());
            out.add(detail);
            detailsByQuestion.put(cq.question().stableId(), detail);
        }
        List<String> termNames = new ArrayList<>();
        for (int id : termsAll) termNames.add(kb.label(id));
        List<String> slangNames = new ArrayList<>();
        for (int id : slangAll) slangNames.add(kb.label(id));
        java.util.Set<String> plannedIds = new java.util.HashSet<>();
        for (CompiledQuestion cq : plan) plannedIds.add(cq.question().stableId());
        java.util.Map<String, QuestionRun> runsByQuestion = new java.util.HashMap<>();
        for (QuestionRun run : runs) runsByQuestion.put(run.cq.question().stableId(), run);
        List<InterviewDetails.ReportQuestion> reportQuestions = new ArrayList<>();
        for (CompiledQuestion cq : kb.questions()) {
            String id = cq.question().stableId();
            QuestionRun run = runsByQuestion.get(id);
            InterviewDetails.AnswerState state = !plannedIds.contains(id)
                    ? InterviewDetails.AnswerState.NOT_SELECTED
                    : run == null ? InterviewDetails.AnswerState.NOT_ASKED
                    : run.attempts.isEmpty() || !run.attempts.get(0).answered
                    ? InterviewDetails.AnswerState.SKIPPED : InterviewDetails.AnswerState.ANSWERED;
            List<InterviewDetails.FollowUpInfo> followUps = new ArrayList<>();
            for (int i = 0; i < cq.question().followUps().size(); i++) {
                boolean asked = run != null && i < run.followUpAsked.length && run.followUpAsked[i];
                followUps.add(new InterviewDetails.FollowUpInfo(cq.question().followUps().get(i), asked));
            }
            reportQuestions.add(new InterviewDetails.ReportQuestion(id, cq.level().title, cq.question().topic(),
                    cq.question().text(), cq.question().reference(), cq.question().notes(), followUps, state,
                    detailsByQuestion.get(id)));
        }
        return new InterviewDetails(candidate, String.join(", ", levels), startedAt, java.time.Instant.now(),
                !finished, plan.size(), rep.answeredQuestions(), rep, out, termNames, slangNames,
                settings == null ? java.util.Map.of() : settings, kb.bankVersion(), reportQuestions);
    }

    /** Сопоставляет результаты с координатами попыток снимка, не объединяя повторные вопросы по ID банка.
     * @param details результат этой сессии после окончательного анализа
     * @param refs сохранённые координаты принятых ответов
     * @return результаты по ID ответов; пропущенные вопросы отсутствуют
     */
    public synchronized java.util.Map<Integer, InterviewDetails.QuestionDetail> detailsByAnswer(
            InterviewDetails details, java.util.Map<Integer, SavedAttemptRef> refs) {
        var byRun = new java.util.HashMap<Integer, InterviewDetails.QuestionDetail>();
        int detailIndex = 0;
        for (int i = 0; i < runs.size(); i++) {
            QuestionRun run = runs.get(i);
            if (!run.attempts.get(0).answered || InterviewScorer.scoreRun(kb, run) == null) continue;
            if (detailIndex >= details.questions().size()) throw new IllegalStateException("Несогласованные результаты вопросов");
            byRun.put(i, details.questions().get(detailIndex++));
        }
        if (detailIndex != details.questions().size()) throw new IllegalStateException("Несогласованные результаты вопросов");
        var result = new java.util.HashMap<Integer, InterviewDetails.QuestionDetail>();
        refs.forEach((id, ref) -> {
            restoreAttemptRef(ref); // Проверяем обе координаты до использования.
            var detail = byRun.get(ref.runIndex());
            if (detail != null) result.put(id, detail);
        });
        return java.util.Map.copyOf(result);
    }

    /** Короткий комментарий системы по вопросу: почему приняты такие решения и что бросилось в глаза. */
    private static String comment(QuestionRun r, InterviewScorer.RunScore rs) {
        List<String> parts = new ArrayList<>();
        Attempt lastAnswered = null;
        for (Attempt a : r.attempts) if (a.answered) lastAnswered = a;
        if (lastAnswered != null) parts.add("Итог: " + Reasons.text(lastAnswered.reason));
        if (r.followUpsUsed > 0) parts.add("уточняющих вопросов: " + r.followUpsUsed);
        if (rs.verdict() != null) {
            Verdict v = rs.verdict();
            long said = v.facts().stream().filter(f -> f.p() >= 0.5).count();
            StringBuilder m = new StringBuilder("смысловая оценка модели: факты эталона " + said + " из " + v.facts().size());
            if (v.correctness() != null) m.append(", точность ").append(Math.round(v.correctness() * 100)).append('%');
            if (v.terminology() != null) m.append(", терминология ").append(Math.round(v.terminology() * 100)).append('%');
            parts.add(m.toString());
        }
        Attempt first = r.attempts.get(0);
        if (first.answered && first.analysis != null && first.analysis.words() > 0 && first.timing.latencyMs() > 8000) {
            parts.add(String.format(java.util.Locale.ROOT, "долго начинал отвечать (%.1f с)", first.timing.latencyMs() / 1000.0));
        }
        if (rs.hedge() >= 4) parts.add("много слов-паразитов и неуверенных оборотов (" + rs.hedge() + ")");
        if (rs.last().ignorance()) parts.add("сказал, что не знает");
        return String.join("; ", parts);
    }

    /**
     * Проверяет, завершён ли список вопросов.
     *
     * @return {@code true}, если список вопросов завершён
     */
    public synchronized boolean isFinished() {
        return finished;
    }

    private Prompt prompt(QuestionRun r, boolean followUp, int n) {
        return new Prompt(r.cq.id(), pos + 1, plan.size(), r.cq.level().title, r.cq.question().topic(),
                r.cq.question().text(), followUp, n, r.cq.question().stableId(), null);
    }

    private static String followUpId(Question question, int index) {
        if (index < 0 || index >= question.followUps().size()) return null;
        return question.followUpDetails().isEmpty() ? null : question.followUpDetails().get(index).id();
    }
}
