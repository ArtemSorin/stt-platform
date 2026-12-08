package ru.sttplatform.analytics.judge;

import com.fasterxml.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ru.sttplatform.analytics.engine.AnswerJudge;
import ru.sttplatform.analytics.engine.JudgeInput;
import ru.sttplatform.analytics.engine.Verdict;
import ru.sttplatform.common.json.Json;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Клиент модели FRIDA-Decisions по HTTP. Умеет два протокола: собственный сервер {@code judge/frida_server.py}
 * ({@code POST /judge}) и сервер vLLM ({@code POST /pooling}).
 * <ul>
 *   <li><b>Кэш и общий полёт.</b> Одинаковый запрос не отправляется дважды: подсказка на паузе и решение в конце
 *       ответа чаще всего про один и тот же текст.</li>
 *   <li><b>Автомат отказов.</b> После серии сбоев запросы ненадолго приостанавливаются; вызывающий код
 *       продолжает учитывать бюджет ожидания и может повторить запрос после восстановления.</li>
 *   <li><b>Приоритеты.</b> Решение идёт с высоким приоритетом, фоновая оценка — с низким, подсказка пропускается,
 *       если модель занята.</li>
 * </ul>
 *
 * @version 1.0.0
 */
public final class FridaJudge implements AnswerJudge {
    private static final Logger log = LoggerFactory.getLogger(FridaJudge.class);

    private final JudgeProperties props;
    private final FridaPromptBuilder prompts;
    private final HttpClient http;
    private final URI endpoint;
    private final Map<String, CacheEntry> cache = new LinkedHashMap<>(16, 0.75f, true);
    private final AtomicInteger inFlight = new AtomicInteger();
    private final AtomicInteger consecutiveFailures = new AtomicInteger();
    private final AtomicLong brokenUntilMs = new AtomicLong();
    private final AtomicLong calls = new AtomicLong(), failures = new AtomicLong(), truncated = new AtomicLong(),
            totalMs = new AtomicLong(), cacheHits = new AtomicLong(), skippedPreviews = new AtomicLong();
    private final java.util.concurrent.ConcurrentLinkedQueue<Double> recent = new java.util.concurrent.ConcurrentLinkedQueue<>();

    private static final class CacheEntry {
        final CompletableFuture<Verdict> future;
        String priority;
        boolean promotionRequested;

        CacheEntry(CompletableFuture<Verdict> future, String priority) {
            this.future = future;
            this.priority = priority;
        }
    }

    /**
     * Создаёт клиент.
     *
     * @param props настройки модели
     */
    public FridaJudge(JudgeProperties props) {
        this.props = props;
        this.prompts = new FridaPromptBuilder(props.maxStateChars());
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
        String base = props.url().replaceAll("/+$", "");
        this.endpoint = URI.create(base + ("vllm".equals(props.protocol()) ? "/pooling" : "/judge"));
    }

    /** Проверяет, доступна ли модель для нового запроса.
     * @return {@code true}, если оценивание включено и временная блокировка завершена
     */
    @Override
    public boolean ready() {
        return props.enabled() && System.currentTimeMillis() >= brokenUntilMs.get();
    }

    /** Запускает приоритетное решение по ответу кандидата.
     * @param input контекст вопроса и подтверждённого ответа
     * @return будущее с разобранным решением модели
     */
    @Override
    public CompletableFuture<Verdict> decide(JudgeInput input) {
        return run("d", input, prompts.decisionRequest(input), "decision", props.requestTimeoutMs());
    }

    /** Запускает предварительное решение, если фоновая оценка не занята.
     * @param input текущий контекст ответа
     * @return будущее с предварительным результатом либо {@code null}, если запрос пропущен
     */
    @Override
    public CompletableFuture<Verdict> preview(JudgeInput input) {
        if (!props.previewEnabled() || !ready() || inFlight.get() > 0) {
            skippedPreviews.incrementAndGet();
            return null;
        }
        return run("d", input, prompts.decisionRequest(input), "preview", props.requestTimeoutMs());
    }

    /** Ставит итоговую оценку в очередь низкого приоритета.
     * @param input полный контекст интервью для отчёта
     * @return будущее с результатами оценивания
     */
    @Override
    public CompletableFuture<Verdict> score(JudgeInput input) {
        return run("s", input, prompts.scoringRequest(input), "score", props.scoreTimeoutMs());
    }

    private CompletableFuture<Verdict> run(String kind, JudgeInput input, Map<String, Object> request,
                                           String priority, int timeoutMs) {
        String key = kind + Json.write(request);
        String requestKey = requestKey(key);
        CacheEntry entry;
        boolean promote = false;
        synchronized (cache) {
            entry = cache.get(key);
            if (entry != null && entry.future.isDone() && !entry.future.isCompletedExceptionally()
                    && !entry.future.isCancelled()) {
                Verdict verdict = entry.future.getNow(null);
                if ("d".equals(kind) && (verdict == null || !verdict.hasFacts())) {
                    cache.remove(key); // отменённая или неполная подсказка не должна блокировать решение.
                    entry = null;
                }
            }
            if (entry == null || entry.future.isCompletedExceptionally() || entry.future.isCancelled()) {
                if (!ready()) return CompletableFuture.failedFuture(new IllegalStateException("Модель оценки сейчас недоступна"));
                CompletableFuture<Verdict> future = send(request, input, priority, timeoutMs, requestKey);
                entry = new CacheEntry(future, priority);
                cache.put(key, entry);
                CacheEntry created = entry;
                future.whenComplete((verdict, error) -> {
                    synchronized (cache) {
                        if (error != null || ("d".equals(kind) && (verdict == null || !verdict.hasFacts())))
                            cache.remove(key, created); // сбои, отмены и неполные решения остаются повторяемыми.
                        trimCache();
                    }
                });
                trimCache();
            } else {
                cacheHits.incrementAndGet();
                if ("decision".equals(priority) && "preview".equals(entry.priority)
                        && !entry.future.isDone() && !entry.promotionRequested
                        && "sidecar".equals(props.protocol())) {
                    entry.priority = "decision";
                    entry.promotionRequested = true;
                    promote = true;
                }
            }
        }
        if (promote) promoteRemote(requestKey);
        return entry.future;
    }

    /** Удаляет только готовые записи: вытеснение работающего запроса могло бы запустить дубликат модели. */
    private void trimCache() {
        Iterator<Map.Entry<String, CacheEntry>> entries = cache.entrySet().iterator();
        while (cache.size() > props.cacheSize() && entries.hasNext()) {
            if (entries.next().getValue().future.isDone()) entries.remove();
        }
    }

    private CompletableFuture<Verdict> send(Map<String, Object> request, JudgeInput input, String priority,
                                            int timeoutMs, String requestKey) {
        Object body = "vllm".equals(props.protocol())
                ? Json.map("model", props.model(), "data", request) : request;
        HttpRequest.Builder builder = HttpRequest.newBuilder(endpoint).timeout(Duration.ofMillis(timeoutMs))
                .header("Content-Type", "application/json; charset=utf-8").header("X-Priority", priority);
        if ("sidecar".equals(props.protocol())) builder.header("X-Request-Key", requestKey);
        HttpRequest http = builder.POST(HttpRequest.BodyPublishers.ofString(Json.write(body), StandardCharsets.UTF_8)).build();
        long started = System.nanoTime();
        inFlight.incrementAndGet();
        calls.incrementAndGet();
        return this.http.sendAsync(http, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
                .thenApply(response -> {
                    if (response.statusCode() == 204) return null; // сервер снял устаревшую подсказку до запуска модели.
                    if (response.statusCode() != 200)
                        throw new IllegalStateException("Модель вернула HTTP " + response.statusCode() + ": " + shorten(response.body()));
                    try {
                        JsonNode root = Json.tree(response.body());
                        JsonNode payload = "vllm".equals(props.protocol()) ? root.path("data") : root;
                        Verdict verdict = FridaVerdictParser.parse(payload, input);
                        long ms = Math.round((System.nanoTime() - started) / 1e6);
                        // latencyMs в Verdict — время самой модели; для статистики берём полное время запроса
                        record(ms, verdict);
                        return verdict;
                    } catch (java.io.IOException e) {
                        throw new IllegalStateException("Некорректный JSON от модели", e);
                    }
                })
                .whenComplete((v, e) -> {
                    inFlight.decrementAndGet();
                    if (e != null) onFailure(e);
                    else consecutiveFailures.set(0);
                });
    }

    private String requestKey(String key) {
        try {
            return java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(key.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 недоступен", impossible);
        }
    }

    /** Повышает приоритет уже ожидающего в Python-сервисе одинакового расчёта без второго POST /judge. */
    private void promoteRemote(String requestKey) {
        URI promoteEndpoint = URI.create(props.url().replaceAll("/+$", "") + "/promote");
        HttpRequest promotion = HttpRequest.newBuilder(promoteEndpoint).timeout(Duration.ofSeconds(2))
                .header("Content-Type", "application/json; charset=utf-8")
                .POST(HttpRequest.BodyPublishers.ofString(Json.write(Json.map("request_key", requestKey)),
                        StandardCharsets.UTF_8)).build();
        http.sendAsync(promotion, HttpResponse.BodyHandlers.discarding()).whenComplete((response, error) -> {
            if (error != null || response.statusCode() != 200)
                log.debug("Не удалось повысить ожидающую подсказку FRIDA: {}", error == null ? response.statusCode() : error.toString());
        });
    }

    private void record(long ms, Verdict verdict) {
        totalMs.addAndGet(ms);
        if (verdict.stateTruncated()) truncated.incrementAndGet();
        recent.add((double) ms);
        while (recent.size() > 200) recent.poll();
    }

    private void onFailure(Throwable error) {
        failures.incrementAndGet();
        int n = consecutiveFailures.incrementAndGet();
        log.warn("Оценка моделью не удалась ({} подряд): {}", n, String.valueOf(error.getCause() == null ? error : error.getCause()));
        if (n >= props.breakerFailures()) {
            brokenUntilMs.set(System.currentTimeMillis() + props.breakerPauseMs());
            consecutiveFailures.set(0);
            log.warn("Модель оценки временно недоступна на {} с; действует бюджет ожидания решения.", props.breakerPauseMs() / 1000);
        }
    }

    private static String shorten(String s) {
        return s == null ? "" : s.length() > 200 ? s.substring(0, 200) + "…" : s;
    }

    /**
     * Статистика вызовов для проверки «укладывается ли модель в бюджет времени».
     *
     * @return счётчики и задержки (полное время HTTP-запроса, мс)
     */
    public Map<String, Object> stats() {
        List<Double> sample = new ArrayList<>(recent);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("enabled", props.enabled());
        m.put("ready", ready());
        m.put("url", endpoint.toString());
        m.put("protocol", props.protocol());
        m.put("calls", calls.get());
        m.put("failures", failures.get());
        m.put("cacheHits", cacheHits.get());
        m.put("skippedPreviews", skippedPreviews.get());
        m.put("stateTruncated", truncated.get());
        m.put("latencyMs", Json.distribution(sample));
        m.put("decisionDeadlineMs", props.decisionDeadlineMs());
        return m;
    }

    /**
     * Запрос состояния сервера модели ({@code GET /status}); для vLLM не поддерживается.
     *
     * @return ответ сервера или карта с ошибкой
     */
    public Map<String, Object> serverStatus() {
        if ("vllm".equals(props.protocol())) return Json.map("note", "для vLLM состояние сервера не запрашивается");
        try {
            HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(props.url().replaceAll("/+$", "") + "/status"))
                    .timeout(Duration.ofSeconds(2)).GET().build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            return r.statusCode() == 200 ? Json.toMap(Json.tree(r.body())) : Json.map("error", "HTTP " + r.statusCode());
        } catch (Exception e) {
            return Json.map("error", String.valueOf(e.getMessage()));
        }
    }

    /**
     * Построитель запросов (нужен проверке и тестам).
     *
     * @return построитель
     */
    public FridaPromptBuilder prompts() {
        return prompts;
    }
}
