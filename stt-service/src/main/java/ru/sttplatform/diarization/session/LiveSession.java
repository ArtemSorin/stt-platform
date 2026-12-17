package ru.sttplatform.diarization.session;

import ru.sttplatform.common.audio.Pcm;
import ru.sttplatform.common.json.Json;
import ru.sttplatform.diarization.audio.AudioChunk;
import ru.sttplatform.diarization.nemotron.NemotronStream;
import ru.sttplatform.diarization.nemotron.DiarizationStream;
import ru.sttplatform.diarization.roles.Embeddings;
import ru.sttplatform.diarization.roles.OnlineRoles;

import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor;

import java.io.BufferedWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Владеет сессией Nemotron, решениями о ролях и тремя основными файлами результата.
 *
 * @version 1.0.0
 */
public final class LiveSession implements AutoCloseable {
    /** Счётчики захвата и причина остановки.
     *
     * @param capturedSamples число принятых аудиосэмплов
     * @param capacity ёмкость очереди в аудиокадрах
     * @param maxDepth максимальная глубина очереди
     * @param overflowCount число переполнений очереди
     * @param droppedChunks число потерянных кадров
     * @param droppedSamples число потерянных сэмплов
     * @param oldestAgeMs возраст старейшего кадра, который всё ещё ожидает обработки
     * @param stopReason причина остановки захвата
     * @param error описание ошибки захвата или {@code null}
     * @version 1.0.0
     */
    public record Capture(long capturedSamples, int capacity, long maxDepth, long overflowCount,
                   long droppedChunks, long droppedSamples, long oldestAgeMs, String stopReason, String error) {}
    /** Результат обработки блока для интерфейса и моста интеграции.
     *
     * @param role последняя подтверждённая роль
     * @param audioSeconds позиция конца аудио, переданного модели
     * @param settledSamples позиция в сэмплах, до которой выход модели прошёл окно стабилизации
     * @param segments опубликованные сегменты таймлайна
     * @param activeSegments предварительные сегменты, ожидающие подтверждения
     * @version 1.0.0
     */
    public record Update(String role, double audioSeconds, long settledSamples, List<Map<String, Object>> segments,
                  List<Map<String, Object>> activeSegments) {}

    private final DiarizationStream diarizer;
    private final OnlineRoles roles;
    private final Path outputDir, logPath, segmentsPath, summaryPath;
    private final String source, mode, enrollmentSource, micName, preset;
    private final int inputRate, inputChannels;
    private final double enrollmentSeconds, chunkSeconds, settleSeconds, startupSeconds;
    private final BufferedWriter log;
    private final AudioRing audio = new AudioRing(120 * Pcm.RATE);
    private final List<Map<String, Object>> emitted = new ArrayList<>();
    private final Map<String, Double> lastEnd = new LinkedHashMap<>();
    private final List<Double> processingMs = new ArrayList<>(), outputDelay = new ArrayList<>(), backlog = new ArrayList<>(), queueWait = new ArrayList<>();
    private final long runStart = System.nanoTime();
    private volatile String currentRole = "Ожидаем речь";
    private Capture capture;
    private boolean finished;

    /** Открывает файловую и модельную часть диаризационной сессии.
     * @param diarizer потоковая модель диаризации
     * @param extractor извлекатель эмбеддингов CAM++
     * @param candidate эталонный эмбеддинг кандидата
     * @param threshold порог сходства голоса с эталоном
     * @param outputDir каталог файлов сессии
     * @param source источник аудио
     * @param mode режим обработки
     * @param enrollmentSource источник эталонной записи
     * @param micName имя микрофона
     * @param inputRate частота входного аудио
     * @param inputChannels число каналов входного аудио
     * @param enrollmentSeconds длительность эталонной записи
     * @param chunkSeconds длительность блока диаризации
     * @param settleSeconds время ожидания стабилизации роли
     * @param startupSeconds время загрузки модели
     * @param preset профиль модели
     * @param initial начальные метрики захвата аудио
     * @throws Exception если не удалось создать каталог, журнал или начальную сводку
     */
    public LiveSession(DiarizationStream diarizer, SpeakerEmbeddingExtractor extractor, float[] candidate,
                double threshold, Path outputDir, String source, String mode, String enrollmentSource, String micName,
                int inputRate, int inputChannels, double enrollmentSeconds, double chunkSeconds,
                double settleSeconds, double startupSeconds, String preset, Capture initial) throws Exception {
        this.diarizer = diarizer;
        this.roles = new OnlineRoles(candidate, extractor, threshold);
        this.outputDir = outputDir;
        this.logPath = outputDir.resolve("events.jsonl");
        this.segmentsPath = outputDir.resolve("segments.json");
        this.summaryPath = outputDir.resolve("summary.json");
        this.source = source;
        this.mode = mode;
        this.enrollmentSource = enrollmentSource;
        this.micName = micName;
        this.inputRate = inputRate;
        this.inputChannels = inputChannels;
        this.enrollmentSeconds = enrollmentSeconds;
        this.chunkSeconds = chunkSeconds;
        this.settleSeconds = settleSeconds;
        this.startupSeconds = startupSeconds;
        this.preset = preset;
        this.capture = initial;
        Files.createDirectories(outputDir);
        log = Files.newBufferedWriter(logPath, StandardCharsets.UTF_8);
        writeSegments();
        emit(Json.map("type", "session_started", "audio", source,
                "chunk_seconds", chunkSeconds, "pace", "live", "preset", preset, "device", "cpu",
                "queue_capacity_chunks", initial.capacity(), "queue_overflow_policy", "stop_and_report",
                "enrollment", enrollment(), "model_load_s", Json.round(startupSeconds, 3)));
    }

    private double elapsed() { return (System.nanoTime() - runStart) / 1e9; }
    /** Возвращает роль последнего подтверждённого сегмента.
     * @return {@code candidate}, {@code interviewer} или {@code unknown}
     */
    public String currentRole() { return currentRole; }

    /** Возвращает каталог артефактов текущей сессии.
     * @return путь к каталогу вывода
     */
    public Path outputDir() { return outputDir; }

    /** Проверяет, завершена ли обработка аудио.
     * @return {@code true}, если сессия уже завершена
     */
    public boolean isFinished() { return finished; }

    /** Возвращает копию уже опубликованных сегментов таймлайна.
     * @return независимый список сегментов сессии
     */
    public List<Map<String, Object>> allSegments() { return new ArrayList<>(emitted); }

    private Map<String, Object> enrollment() {
        return Json.map("duration", Json.round(enrollmentSeconds, 3), "preloaded", false, "source", enrollmentSource);
    }

    private void emit(Map<String, Object> event) throws Exception {
        String line = Json.MAPPER.writeValueAsString(event);
        log.write(line);
        log.newLine();
        log.flush();
    }

    private List<Map<String, Object>> completed(List<NemotronStream.Segment> raw, double cutoff, double fed) {
        List<Map<String, Object>> rows = new ArrayList<>();
        List<NemotronStream.Segment> ordered = new ArrayList<>(raw);
        ordered.sort(Comparator.comparingDouble((NemotronStream.Segment item) -> item.endTime)
                .thenComparingDouble(item -> item.startTime));
        for (NemotronStream.Segment segment : ordered) {
            String speaker = Integer.toString(segment.speaker);
            double start = Math.max(0, Math.max(segment.startTime, lastEnd.getOrDefault(speaker, 0.0)));
            double reportedEnd = Math.min(segment.endTime, fed);
            double end = Math.min(reportedEnd, cutoff);
            if (end <= start + .01) continue;
            // Длинная реплика может продолжаться. Проверяем её устойчивую часть по тем же
            // голосовым порогам, чтобы не ждать окончания реплики ради первых слов.
            boolean stillActive = end < reportedEnd - .001;
            if (stillActive && end - start < OnlineRoles.MIN_STABLE_EVIDENCE_SECONDS) continue;
            float[] voice = audio.sliceTail(start, end, 15);
            Map<String, Object> row = modelCall("CAM++ classify", () ->
                    roles.classify(voice, 0, voice.length / (double) Pcm.RATE, speaker));
            if (stillActive && "Не определено".equals(row.get("label"))) continue;
            row.put("start", Json.round(start, 3));
            row.put("end", Json.round(end, 3));
            row.put("duration", Json.round(end - start, 3));
            row.put("emitted_wall_s", Json.round(elapsed(), 3));
            row.put("emitted_after_audio_s", Json.round(fed, 3));
            double delay = Math.max(0, elapsed() - end);
            row.put("output_delay_s", Json.round(delay, 3));
            outputDelay.add(delay);
            lastEnd.put(speaker, end);
            emitted.add(row);
            rows.add(row);
        }
        return rows;
    }

    private List<Map<String, Object>> activePreviews(List<NemotronStream.Segment> raw, double processed, double fed) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (NemotronStream.Segment segment : raw) {
            if (segment.endTime < processed - .16 || segment.endTime <= segment.startTime) continue;
            double end = Math.min(segment.endTime, fed);
            float[] voice = audio.sliceTail(segment.startTime, end, 2);
            Map<String, Object> preview = modelCall("CAM++ preview", () -> roles.preview(voice, 0,
                    voice.length / (double) Pcm.RATE, Integer.toString(segment.speaker)));
            preview.put("start", Json.round(segment.startTime, 3));
            preview.put("observed_end", Json.round(end, 3));
            result.add(preview);
        }
        return result;
    }

    /** Обрабатывает упорядоченный кадр аудио и публикует новые сегменты.
     * @param chunk кадр с общей позицией в аудиошкале
     * @param queueDepth текущая глубина очереди захвата
     * @param metrics метрики захвата и сведения об ошибках очереди
     * @return обновление таймлайна и состояния роли
     * @throws Exception при ошибке модели диаризации или записи артефакта
     */
    public Update process(AudioChunk chunk, int queueDepth, Capture metrics) throws Exception {
        if (finished) throw new IllegalStateException("Сессия уже завершена.");
        if (chunk.firstSample() != audio.totalSamples()) throw new IllegalStateException("Нарушен порядок чанков микрофона.");
        capture = metrics;
        double audioStart = chunk.firstSample() / (double) Pcm.RATE;
        double audioEnd = (chunk.firstSample() + chunk.samples().length) / (double) Pcm.RATE;
        double waitSeconds = Math.max(0, (System.nanoTime() - chunk.capturedAtNanos()) / 1e9);
        queueWait.add(waitSeconds);
        audio.append(chunk.samples());
        long pushStart = System.nanoTime();
        modelRun("Nemotron push", () -> diarizer.push(chunk.samples()));
        double pushMs = (System.nanoTime() - pushStart) / 1e6;
        double processed = modelCall("Nemotron processedSeconds", diarizer::processedSeconds);
        List<NemotronStream.Segment> raw = modelCall("Nemotron segments", diarizer::segments);
        double settled = Math.max(0, Math.min(audioEnd, processed - settleSeconds));
        List<Map<String, Object>> newRows = completed(raw, settled, audioEnd);
        List<Map<String, Object>> active = activePreviews(raw, processed, audioEnd);
        double totalMs = (System.nanoTime() - pushStart) / 1e6;
        double wall = elapsed();
        processingMs.add(totalMs);
        backlog.add(Math.max(0, wall - audioEnd));
        emit(Json.map("type", "chunk", "index", chunk.index(),
                "audio_start_s", Json.round(audioStart, 3), "audio_end_s", Json.round(audioEnd, 3),
                "captured_wall_s", Json.round((chunk.capturedAtNanos() - runStart) / 1e9, 3),
                "queue_wait_s", Json.round(waitSeconds, 3), "queue_depth_chunks", queueDepth,
                "wall_elapsed_s", Json.round(wall, 3), "push_ms", Json.round(pushMs, 2),
                "total_processing_ms", Json.round(totalMs, 2), "model_processed_audio_s", Json.round(processed, 3),
                "backlog_s", Json.round(backlog.get(backlog.size() - 1), 3),
                "active_speakers", active, "segments", newRows));
        if (!newRows.isEmpty()) writeSegments();
        Out.writePretty(summaryPath, summary(0, false));
        if (!active.isEmpty()) currentRole = String.valueOf(active.get(active.size() - 1).get("label"));
        else if (!newRows.isEmpty()) currentRole = String.valueOf(newRows.get(newRows.size() - 1).get("label"));
        else currentRole = "Ожидаем речь";
        return new Update(currentRole, audioEnd, Math.round(settled * Pcm.RATE), newRows, active);
    }

    /** Завершает диаризацию, сохраняет сводку сессии и закрывает ресурсы.
     * @param metrics итоговые метрики захвата
     * @param success признак успешного завершения сценария
     * @return итоговая сводка сессии
     * @throws Exception при ошибке финализации модели или записи файлов
     */
    public Map<String, Object> finish(Capture metrics, boolean success) throws Exception {
        if (finished) return summary(0, success);
        capture = metrics;
        if (metrics.overflowCount() > 0 || metrics.error() != null) {
            emit(Json.map("type", "capture_stopped", "reason", metrics.stopReason(),
                    "overflow_count", metrics.overflowCount(), "dropped_chunks", metrics.droppedChunks(),
                    "dropped_audio_seconds", Json.round(metrics.droppedSamples() / (double) Pcm.RATE, 3),
                    "error", metrics.error()));
        }
        long flushStart = System.nanoTime();
        modelRun("Nemotron finish", diarizer::finish);
        double duration = audio.totalSamples() / (double) Pcm.RATE;
        List<Map<String, Object>> finalRows = completed(
                modelCall("Nemotron final segments", diarizer::segments), duration + 1, duration);
        double flushMs = (System.nanoTime() - flushStart) / 1e6;
        emit(Json.map("type", "stream_finished", "flush_ms", Json.round(flushMs, 2), "segments", finalRows));
        writeSegments();
        Map<String, Object> result = summary(flushMs, success);
        Out.writePretty(summaryPath, result);
        Map<String, Object> summaryEvent = Json.map("type", "summary");
        summaryEvent.putAll(result);
        emit(summaryEvent);
        finished = true;
        return result;
    }

    /** Сохраняет подтверждённые сегменты, если модель отказала и вызывать её снова нельзя.
     * @param metrics итоговые метрики захвата
     * @param message причина отказа модели
     * @return сохранённая частичная сводка
     * @throws Exception если не удалось записать частичные результаты
     */
    public Map<String, Object> finishAfterModelFailure(Capture metrics, String message) throws Exception {
        return finishPartially(metrics, "model_failed", "model_failure", message);
    }

    /** Сохраняет подтверждённые сегменты без дальнейшего вызова компонентов диаризации.
     * @param metrics итоговые метрики захвата
     * @param reason причина частичной остановки
     * @param message описание причины
     * @return сохранённая частичная сводка
     * @throws Exception если не удалось записать частичные результаты
     */
    public Map<String, Object> finishPartially(Capture metrics, String reason, String message) throws Exception {
        return finishPartially(metrics, "processing_stopped", reason, message);
    }

    private Map<String, Object> finishPartially(Capture metrics, String eventType, String resultKey,
                                                String message) throws Exception {
        if (finished) return summary(0, false);
        capture = metrics;
        emit(Json.map("type", eventType, resultKey, message));
        writeSegments();
        Map<String, Object> result = summary(0, false);
        result.put(resultKey, message);
        Out.writePretty(summaryPath, result);
        Map<String, Object> summaryEvent = Json.map("type", "summary");
        summaryEvent.putAll(result);
        emit(summaryEvent);
        finished = true;
        return result;
    }

    private static void modelRun(String operation, Runnable action) {
        try {
            action.run();
        } catch (RuntimeException | LinkageError failure) {
            throw new DiarizationModelException(operation, failure);
        }
    }

    private static <T> T modelCall(String operation, java.util.function.Supplier<T> action) {
        try {
            return action.get();
        } catch (RuntimeException | LinkageError failure) {
            throw new DiarizationModelException(operation, failure);
        }
    }

    private Map<String, Object> summary(double flushMs, boolean done) {
        double duration = audio.totalSamples() / (double) Pcm.RATE;
        Map<String, Integer> roleCounts = new LinkedHashMap<>(), confidenceCounts = new LinkedHashMap<>();
        for (Map<String, Object> row : emitted) {
            roleCounts.merge((String) row.get("label"), 1, Integer::sum);
            confidenceCounts.merge((String) row.get("confidence"), 1, Integer::sum);
        }
        double compute = (processingMs.stream().mapToDouble(Double::doubleValue).sum() + flushMs) / 1000;
        Map<String, Object> timing = Json.map("mean", Json.round(processingMs.stream()
                        .mapToDouble(Double::doubleValue).average().orElse(0), 2),
                "p50", Json.round(Json.percentile(processingMs, .5), 2),
                "p95", Json.round(Json.percentile(processingMs, .95), 2),
                "max", Json.round(processingMs.stream().mapToDouble(Double::doubleValue).max().orElse(0), 2));
        Map<String, Object> delays = outputDelay.isEmpty() ? null : Json.map(
                "p50", Json.round(Json.percentile(outputDelay, .5), 3),
                "p95", Json.round(Json.percentile(outputDelay, .95), 3),
                "max", Json.round(outputDelay.stream().mapToDouble(Double::doubleValue).max().orElse(0), 3));
        Map<String, Object> queueWaitSeconds = queueWait.isEmpty() ? null : Json.map(
                "p50", Json.round(Json.percentile(queueWait, .5), 3),
                "p95", Json.round(Json.percentile(queueWait, .95), 3),
                "max", Json.round(queueWait.stream().mapToDouble(Double::doubleValue).max().orElse(0), 3));
        return Json.map("audio", source, "mode", mode, "device", "cpu",
                "microphone", Json.map("name", micName, "input_sample_rate_hz", inputRate,
                        "input_channels", inputChannels, "model_sample_rate_hz", Pcm.RATE),
                "nemotron_model_load_once", true, "nemotron_stream_open_once", true, "speaker_model_load_once", true,
                "enrollment", enrollment(), "audio_seconds", Json.round(duration, 3), "chunks", processingMs.size(),
                "chunk_seconds", chunkSeconds, "model_startup_seconds", Json.round(startupSeconds, 3),
                "run_wall_seconds", Json.round(elapsed(), 3), "compute_seconds_sum", Json.round(compute, 3),
                "compute_over_audio", duration == 0 ? null : Json.round(compute / duration, 3),
                "chunk_processing_ms", timing,
                "max_backlog_seconds", backlog.isEmpty() ? null : Json.round(backlog.stream()
                        .mapToDouble(Double::doubleValue).max().orElse(0), 3),
                "capture", Json.map("captured_audio_seconds", Json.round(capture.capturedSamples() / (double) Pcm.RATE, 3),
                        "queue_capacity_frames", capture.capacity(), "max_queue_depth_frames", capture.maxDepth(),
                        "dropped_frames", capture.droppedChunks(),
                        "queue_capacity_chunks", capture.capacity(), "max_queue_depth_chunks", capture.maxDepth(),
                "queue_wait_seconds", queueWaitSeconds, "oldest_age_ms", capture.oldestAgeMs(),
                "overflow_count", capture.overflowCount(),
                        "dropped_chunks", capture.droppedChunks(),
                        "dropped_audio_seconds", Json.round(capture.droppedSamples() / (double) Pcm.RATE, 3),
                        "stop_reason", capture.stopReason(), "error", capture.error()),
                "output_delay_seconds", delays, "flush_ms", Json.round(flushMs, 2),
                "role_counts", roleCounts, "confidence_counts", confidenceCounts,
                "segments_emitted", emitted.size(), "finished", done,
                "outputs", Json.map("events_jsonl", logPath.toString(),
                        "segments_json", segmentsPath.toString(), "summary_json", summaryPath.toString()),
                "note", "Роли назначены автоматически; точность на этой живой записи не измерена.");
    }

    private void writeSegments() throws Exception {
        List<Map<String, Object>> ordered = new ArrayList<>(emitted);
        ordered.sort(Comparator.comparingDouble((Map<String, Object> row) -> (double) row.get("start"))
                .thenComparingDouble(row -> (double) row.get("end")));
        Out.writePretty(segmentsPath, ordered);
    }

    @Override public void close() throws Exception { log.close(); }

    /** Кольцевой буфер последних сэмплов для извлечения голосовых сегментов.
     *
     * @version 1.0.0
     */
    private static final class AudioRing {
        private final float[] samples;
        private long total;
        AudioRing(int capacity) { samples = new float[capacity]; }
        long totalSamples() { return total; }
        void append(float[] chunk) { for (float sample : chunk) samples[(int) (total++ % samples.length)] = sample; }
        float[] sliceTail(double startSeconds, double endSeconds, double maxSeconds) {
            long end = Math.min(total, Math.round(endSeconds * Pcm.RATE));
            long start = Math.max(Math.round(startSeconds * Pcm.RATE), end - Math.round(maxSeconds * Pcm.RATE));
            start = Math.max(start, Math.max(0, total - samples.length));
            if (start >= end) return new float[0];
            float[] result = new float[(int) (end - start)];
            for (int i = 0; i < result.length; i++) result[i] = samples[(int) ((start + i) % samples.length)];
            return result;
        }
    }
}
