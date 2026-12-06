package ru.sttplatform.analytics.engine;

/**
 * Решение «уточнить или идти дальше». Работает только с уже посчитанными числами — O(число уточняющих вопросов).
 * @version 1.0.0
 */
public final class DecisionPolicy {
    // Дополнительная проверка от завышенных оценок фактов FRIDA; её нужно калибровать на реальной речи.
    static final double DEFAULT_MIN_LEXICAL_SUPPORT = 0.65;

    /**
     * Хранит действие по ответу и причину выбора.
     *
     * @param followUp нужно ли задать уточняющий вопрос
     * @param reason причина принятого решения
     * @param followUpIndex индекс уточнения или {@code -1}, если оно не выбрано
     * @version 1.0.0
     */
    public record Decision(boolean followUp, String reason, int followUpIndex) {}

    /**
     * Пороги решений по заключению модели. Стартовые значения нужно калибровать на своих ответах
     * ({@code GET /api/judge/selfcheck}), поэтому все они настраиваются.
     *
     * @param ignoranceP        с какой вероятности «не знаю» считается отказом
     * @param ignoranceMaxCov   «не знаю» учитывается, только если покрытие ниже этого значения
     * @param offTopicP         с какой вероятности ответ считается не по теме
     * @param offTopicMaxCov    «не по теме» учитывается, только если покрытие ниже этого значения
     * @param stagnationDelta   на сколько должно вырасти покрытие после уточнения, чтобы спрашивать дальше
     * @param sufficientShift   сдвиг порога «достаточно» относительно {@link Level#sufficientCoverage}
     * @version 1.0.0
     */
    public record Thresholds(double ignoranceP, double ignoranceMaxCov, double offTopicP, double offTopicMaxCov,
                             double stagnationDelta, double sufficientShift) {
        /**
         * Значения по умолчанию.
         *
         * @return пороги
         */
        public static Thresholds defaults() {
            return new Thresholds(0.6, 0.25, 0.6, 0.20, 0.05, 0.10);
        }
    }

    private final int maxFollowUps;
    private final double weakCoverage;
    private final Thresholds thresholds;
    private final double minimumLexicalSupport;

    /**
     * Создаёт политику с заданными лимитами и порогами модели по умолчанию.
     *
     * @param maxFollowUps максимальное число уточнений на основной вопрос
     * @param weakCoverage порог слабого покрытия эталона
     */
    public DecisionPolicy(int maxFollowUps, double weakCoverage) {
        this(maxFollowUps, weakCoverage, Thresholds.defaults());
    }

    /**
     * Создаёт политику с настраиваемыми порогами для решений по заключению модели.
     *
     * @param maxFollowUps максимум уточняющих вопросов на вопрос
     * @param weakCoverage порог «слабого» покрытия для правил на ключевых словах (запасной путь)
     * @param thresholds пороги для заключения модели
     */
    public DecisionPolicy(int maxFollowUps, double weakCoverage, Thresholds thresholds) {
        this(maxFollowUps, weakCoverage, thresholds, DEFAULT_MIN_LEXICAL_SUPPORT);
    }

    /** Порог лексической поддержки — защита от завышенной уверенности модели. */
    public DecisionPolicy(int maxFollowUps, double weakCoverage, Thresholds thresholds, double minimumLexicalSupport) {
        if (!Double.isFinite(minimumLexicalSupport) || minimumLexicalSupport < 0 || minimumLexicalSupport > 1)
            throw new IllegalArgumentException("minimum-lexical-support должен быть от 0 до 1");
        this.maxFollowUps = maxFollowUps;
        this.weakCoverage = weakCoverage;
        this.thresholds = thresholds;
        this.minimumLexicalSupport = minimumLexicalSupport;
    }

    /**
     * Решение по смысловому заключению модели. Покрытие в {@code a} уже взято у модели ({@link AnswerAnalysis#withVerdict}).
     * Без заключения (или без оценки фактов) работают прежние правила на ключевых словах.
     *
     * @param q скомпилированный вопрос
     * @param level уровень вопроса
     * @param a разбор ответа с наложенным заключением
     * @param prevCoverage покрытие предыдущей попытки
     * @param followUpsUsed сколько уточнений уже задано
     * @param asked какие уточнения уже заданы
     * @param hits лексические попадания (для запасного пути)
     * @param verdict заключение модели или {@code null}
     * @return выбранное действие и причина
     */
    public Decision decide(CompiledQuestion q, Level level, AnswerAnalysis a, double prevCoverage,
                           int followUpsUsed, boolean[] asked, boolean[] hits, Verdict verdict) {
        double found = 0;
        for (int i = 0; i < q.poolSize(); i++) if (hits[i]) found += q.poolW()[i];
        double lexical = q.poolTotalW() > 0 ? found / q.poolTotalW() : 1;
        return decide(q, level, a, prevCoverage, followUpsUsed, asked, hits, verdict, lexical);
    }

    /** Учитывает независимое лексическое покрытие до наложения вывода модели. */
    public Decision decide(CompiledQuestion q, Level level, AnswerAnalysis a, double prevCoverage,
                           int followUpsUsed, boolean[] asked, boolean[] hits, Verdict verdict,
                           double lexicalCoverage) {
        if (verdict == null || !verdict.hasFacts()) {
            Decision fallback = decide(q, level, a, prevCoverage, followUpsUsed, asked, hits);
            if (!Double.isNaN(lexicalCoverage) && ("ignorance".equals(fallback.reason())
                    || "off_topic".equals(fallback.reason()) || "no_signal".equals(fallback.reason())))
                return clarifyWeakAnswer(q, asked, hits, null, followUpsUsed, fallback.reason());
            return fallback;
        }
        if (a.words() == 0) return next("no_answer");
        double cov = a.coverage();
        double enough = Math.min(0.95, level.sufficientCoverage + thresholds.sufficientShift());
        if (verdict.ignorance() != null && verdict.ignorance() >= thresholds.ignoranceP()
                && cov < thresholds.ignoranceMaxCov()) {
            return Double.isNaN(lexicalCoverage) ? next("ignorance")
                    : clarifyWeakAnswer(q, asked, hits, verdict, followUpsUsed, "ignorance");
        }
        if (verdict.offTopic() != null && verdict.offTopic() >= thresholds.offTopicP()
                && cov < thresholds.offTopicMaxCov()) {
            return Double.isNaN(lexicalCoverage) ? next("off_topic")
                    : clarifyWeakAnswer(q, asked, hits, verdict, followUpsUsed, "off_topic");
        }
        if (cov >= enough && (Double.isNaN(lexicalCoverage) || lexicalCoverage >= minimumLexicalSupport))
            return next("sufficient");
        if (followUpsUsed >= maxFollowUps) return next("follow_up_budget");
        if (followUpsUsed >= 1 && cov - prevCoverage < thresholds.stagnationDelta()) return next("stagnation");
        int best = Double.isNaN(lexicalCoverage) ? pickFollowUp(q, asked, hits, verdict)
                : pickGroundedFollowUp(q, asked, hits, verdict);
        if (best < 0) return next("no_follow_ups");
        return new Decision(true, "needs_detail", best);
    }

    private Decision clarifyWeakAnswer(CompiledQuestion q, boolean[] asked, boolean[] hits,
                                       Verdict verdict, int followUpsUsed, String originalReason) {
        if (followUpsUsed > 0 || followUpsUsed >= maxFollowUps) return next(originalReason);
        int best = pickGroundedFollowUp(q, asked, hits, verdict);
        return best < 0 ? next(originalReason) : new Decision(true, "needs_detail", best);
    }

    /** Совмещает выбор FRIDA и вес ещё не упомянутых понятий, связанных с уточнением. */
    private int pickGroundedFollowUp(CompiledQuestion q, boolean[] asked, boolean[] hits, Verdict verdict) {
        int proposed = pickFollowUp(q, asked, hits, verdict);
        if (proposed < 0 || verdict == null || verdict.followUpIndex() == null || verdict.followUpShare() == null)
            return proposed;
        double[] missing = new double[asked.length];
        double max = 0;
        for (int j = 0; j < asked.length; j++) {
            if (asked[j]) continue;
            for (int p : q.followUps()[j].poolIdx()) if (!hits[p]) missing[j] += q.poolW()[p];
            max = Math.max(max, missing[j]);
        }
        if (max == 0) return proposed;
        int best = -1;
        double bestScore = -1;
        for (int i = 0; i < Math.min(verdict.followUpIndex().length, verdict.followUpShare().length); i++) {
            int idx = verdict.followUpIndex()[i];
            if (idx < 0 || idx >= asked.length || asked[idx]) continue;
            double score = 0.7 * missing[idx] / max + 0.3 * verdict.followUpShare()[i];
            if (score > bestScore) { bestScore = score; best = idx; }
        }
        return best < 0 ? proposed : best;
    }

    /** Уточнение выбирает модель; если она не выбирала, — прежнее правило «бить в ещё не названное». */
    private int pickFollowUp(CompiledQuestion q, boolean[] asked, boolean[] hits, Verdict verdict) {
        if (verdict != null && verdict.followUpIndex() != null && verdict.followUpShare() != null) {
            int best = -1;
            double bestShare = -1;
            for (int i = 0; i < Math.min(verdict.followUpIndex().length, verdict.followUpShare().length); i++) {
                int idx = verdict.followUpIndex()[i];
                if (idx < 0 || idx >= asked.length || asked[idx]) continue;
                if (verdict.followUpShare()[i] > bestShare) {
                    bestShare = verdict.followUpShare()[i];
                    best = idx;
                }
            }
            if (best >= 0) return best;
        }
        int best = -1;
        double bestScore = -1;
        CompiledQuestion.FollowUp[] fus = q.followUps();
        for (int j = 0; j < fus.length; j++) {
            if (asked[j]) continue;
            double s = 0;
            for (int p : fus[j].poolIdx()) if (!hits[p]) s += q.poolW()[p];
            if (s > bestScore) {
                bestScore = s;
                best = j;
            }
        }
        return best;
    }

    /**
     * Выбирает продолжение интервью по покрытию эталона и лимиту уточнений.
     *
     * @param q скомпилированный вопрос
     * @param level уровень вопроса
     * @param a анализ ответа
     * @param prevCoverage покрытие предыдущей попытки
     * @param followUpsUsed число уже заданных уточнений
     * @param asked признаки уже заданных уточнений по их индексам
     * @param hits признаки понятий эталона, найденных в ответе
     * @return выбранное действие и его причина
     */
    public Decision decide(CompiledQuestion q, Level level, AnswerAnalysis a, double prevCoverage,
                           int followUpsUsed, boolean[] asked, boolean[] hits) {
        if (a.words() == 0) {
            return next("no_answer");
        }
        if (a.ignorance() && a.coverage() < weakCoverage) {
            return next("ignorance");               // «не знаю» — не давим
        }
        if (a.coverage() >= level.sufficientCoverage) {
            return next("sufficient");              // ключевые понятия названы
        }
        if (followUpsUsed >= maxFollowUps) {
            return next("follow_up_budget");
        }
        double focus = a.techWeight() > 0 ? a.onTopicWeight() / a.techWeight() : 1.0;
        if (a.coverage() < weakCoverage && focus < 0.25) {
            return next("off_topic");               // уверенно говорит, но про другое — уточнять нечего
        }
        if (a.coverage() < weakCoverage && a.words() < 6) {
            return next("no_signal");               // почти ничего не сказано
        }
        if (followUpsUsed >= 1 && a.coverage() - prevCoverage < 0.03) {
            return next("stagnation");              // уточнение ничего не добавило
        }
        int best = -1;
        double bestScore = -1;
        CompiledQuestion.FollowUp[] fus = q.followUps();
        for (int j = 0; j < fus.length; j++) {
            if (asked[j]) continue;
            double s = 0;
            for (int p : fus[j].poolIdx()) {
                if (!hits[p]) s += q.poolW()[p];    // уточнение должно бить в то, что ещё не названо
            }
            if (s > bestScore) {
                bestScore = s;
                best = j;
            }
        }
        if (best < 0) {
            return next("no_follow_ups");
        }
        return new Decision(true, "needs_detail", best);
    }

    private static Decision next(String reason) {
        return new Decision(false, reason, -1);
    }
}
