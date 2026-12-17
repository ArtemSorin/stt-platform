package ru.sttplatform.diarization.session;

import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ru.sttplatform.common.audio.Pcm;
import ru.sttplatform.common.json.Json;
import ru.sttplatform.diarization.audio.AudioChunk;
import ru.sttplatform.diarization.audio.AudioFrames;
import ru.sttplatform.diarization.config.DiarizationProperties;
import ru.sttplatform.diarization.nemotron.NemotronStream;
import ru.sttplatform.diarization.nemotron.DiarizationStream;
import ru.sttplatform.diarization.nemotron.RemoteDiarizationStream;
import ru.sttplatform.diarization.roles.Embeddings;

import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Одно интервью в сервисе диаризации: эталон голоса кандидата → непрерывная сессия Nemotron + роли CAM++.
 * Фазы: {@code enrolling → preparing → (retry | live → degraded) → stopping → finished | error}.
 * Результаты по мере обработки уходят подписчику событиями {@code diarization} и {@code finished}.
 *
 * @version 1.0.0
 */
public final class DiarizationSession {
    private static final Logger log = LoggerFactory.getLogger(DiarizationSession.class);
    /** Максимум сэмплов в одном запросе аудио (0,64 с). */
    private static final int CHUNK_SAMPLES = 10240;
    /** Ёмкость очереди измеряется кадрами браузера по 160 мс. */
    private static final int QUEUE_FRAME_SAMPLES = Pcm.RATE * 160 / 1000;
    /** Сколько 160-мс кадров склеивается в блок Nemotron. */
    private static final int FRAMES_PER_NEMOTRON_BLOCK = 4;

    private final DiarizationProperties props;
    private final String id = UUID.randomUUID().toString();
    private final SpeakerEmbeddingExtractor extractor;
    private final DiarizationStream diarizer;
    private final long startupAt = System.nanoTime();
    private final ByteArrayOutputStream reference = new ByteArrayOutputStream();
    private final DiarizationAudioQueue queue;
    private final Path outputDir;
    private volatile Consumer<Map<String, Object>> listener;
    private volatile String phase = "enrolling", role = "Ожидаем речь", error, warning;
    private volatile String fallbackReason;
    private volatile long fallbackStartSample = -1;
    private volatile long modelFailureBoundary = -1;
    private volatile double audioSeconds;
    private volatile long lastContact = System.nanoTime();
    private long enrollmentSequence, liveSequence, liveCapturedSamples;
    private String stopReason = "running";
    private LiveSession session;
    private Thread worker;
    private boolean stopRequested, resourcesClosed, workerFinished, degraded;

    /**
     * Загружает модели Nemotron и CAM++ (один раз на сессию) и создаёт каталог результатов.
     *
     * @param props настройки сервиса
     * @throws Exception если модели не найдены или не загрузились
     */
    public DiarizationSession(DiarizationProperties props) throws Exception {
        this.props = props;
        this.queue = new DiarizationAudioQueue(props.queueChunks());
        Path root = DiarizationProperties.path(props.outputDir(), "output-dir");
        outputDir = root.resolve(LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
                + "-" + id.substring(0, 8));
        Files.createDirectories(root);
        diarizer = props.remoteUrl().isBlank() ? new NemotronStream(DiarizationProperties.path(props.nemoLib(), "nemo-lib"),
                DiarizationProperties.path(props.nemoModel(), "nemo-model"), props.preset(), props.nemotronGpu())
                : new RemoteDiarizationStream(props.remoteUrl(), props.remoteToken(), props.preset());
        try {
            extractor = Embeddings.extractor(DiarizationProperties.path(props.speakerModel(), "speaker-model"),
                    props.numThreads());
        } catch (Throwable failure) {
            diarizer.close();
            throw failure;
        }
        log.info("Новая сессия диаризации {}; модели загружены один раз.", id);
    }

    /** Создаёт live-сессию с подменяемым обработчиком для проверки отказа модели.
     * @param props настройки очереди
     * @param extractor извлекатель эмбеддингов
     * @param diarizer поток Nemotron
     * @param session готовая live-сессия
     * @param outputDir каталог артефактов
     */
    DiarizationSession(DiarizationProperties props, SpeakerEmbeddingExtractor extractor,
                       DiarizationStream diarizer, LiveSession session, Path outputDir) {
        this.props = props;
        this.extractor = extractor;
        this.diarizer = diarizer;
        this.session = session;
        this.outputDir = outputDir;
        this.queue = new DiarizationAudioQueue(props.queueChunks());
        phase = "live";
        worker = new Thread(this::consume, "nemotron-test-" + id.substring(0, 8));
        worker.setDaemon(true);
        worker.start();
    }

    /**
     * Идентификатор сессии.
     *
     * @return UUID
     */
    public String id() {
        return id;
    }

    /**
     * Подписывает получателя событий {@code diarization}/{@code finished}.
     *
     * @param consumer получатель или {@code null}
     */
    public void setListener(Consumer<Map<String, Object>> consumer) {
        this.listener = consumer;
    }

    /**
     * Завершена ли сессия (успешно или с ошибкой).
     *
     * @return {@code true} для фаз finished и error
     */
    public synchronized boolean terminal() {
        return phase.equals("finished") || phase.equals("error");
    }

    /**
     * Можно ли записать эталон заново.
     *
     * @return {@code true} в фазе retry
     */
    public synchronized boolean retryable() {
        return phase.equals("retry");
    }

    /**
     * Текущая фаза.
     *
     * @return имя фазы
     */
    public String phase() {
        return phase;
    }

    /**
     * Состояние сессии.
     *
     * @param token идентификатор, присланный клиентом; совпадение продлевает «жизнь» сессии
     * @return карта для JSON
     */
    public synchronized Map<String, Object> status(String token) {
        if (id.equals(token)) lastContact = System.nanoTime();
        boolean done = phase.equals("finished") || phase.equals("error") || workerFinished;
        DiarizationAudioQueue.Snapshot capture = queue.snapshot();
        return Json.map("session_id", id, "phase", phase, "role", role,
                "audio_seconds", Json.round(audioSeconds, 3),
                "enrollment_seconds", Json.round(reference.size() / (2.0 * Pcm.RATE), 3),
                "queue_depth_frames", queue.size(), "queue_depth_chunks", queue.size(),
                "error", error, "degraded", degraded,
                "warning", warning, "fallback_reason", fallbackReason,
                "fallback_start_sample", fallbackStartSample < 0 ? null : fallbackStartSample,
                "output_dir", done ? outputDir.toString() : null,
                "capture", Json.map("captured_audio_seconds", Json.round(liveCapturedSamples / (double) Pcm.RATE, 3),
                        "capacity_frames", queue.capacity(), "max_depth_frames", capture.maxDepth(),
                        "dropped_frames", capture.droppedChunks(),
                        "capacity_chunks", queue.capacity(), "max_depth_chunks", capture.maxDepth(),
                        "oldest_age_ms", capture.oldestAgeMs(),
                        "overflow_count", capture.overflowCount(), "dropped_chunks", capture.droppedChunks(),
                        "dropped_audio_seconds", Json.round(capture.droppedSamples() / (double) Pcm.RATE, 3),
                        "stop_reason", stopReason));
    }

    /**
     * Все подтверждённые сегменты ролей.
     *
     * @return копия списка сегментов
     */
    public synchronized List<Map<String, Object>> segments() {
        return session == null ? List.of() : session.allSegments();
    }

    /**
     * Принимает кусок аудио эталона.
     *
     * @param sequence ожидаемый порядковый номер блока
     * @param bytes PCM16 16 кГц моно
     */
    public synchronized void enrollAudio(long sequence, byte[] bytes) {
        validate(bytes);
        if (!phase.equals("enrolling")) throw new SessionException(409, "Запись эталона сейчас недоступна.");
        if (sequence != enrollmentSequence) throw new SessionException(409, "Нарушен порядок чанков эталона.");
        if (reference.size() + bytes.length > 30L * Pcm.RATE * 2) throw new SessionException(413, "Эталон длиннее 30 секунд.");
        reference.writeBytes(bytes);
        enrollmentSequence++;
        lastContact = System.nanoTime();
    }

    /**
     * Строит голосовой эталон и, если он получился, запускает обработку интервью.
     *
     * @param separateChannels в диаризацию поступает только системный канал
     * @throws Exception если не удалось создать файлы результата
     */
    public synchronized void finishEnrollment(boolean separateChannels) throws Exception {
        if (!phase.equals("enrolling")) throw new SessionException(409, "Эталон уже завершён.");
        phase = "preparing";
        float[] voice = Pcm.toFloats(reference.toByteArray());
        double seconds = voice.length / (double) Pcm.RATE;
        float[] candidate = Embeddings.embedding(extractor, voice, 0, seconds, 0);
        if (candidate == null) {
            phase = "retry";
            double rms = Embeddings.rms(voice);
            error = enrollmentError(seconds, rms);
            log.warn("Эталон кандидата не создан: session={}, duration_s={}, rms={}", id,
                    Json.round(seconds, 3), Json.round(rms, 6));
            return;
        }
        try {
            session = new LiveSession(diarizer, extractor, candidate, props.threshold(), outputDir,
                    separateChannels ? "browser_system_audio" : "browser_mixed_microphone_system_audio",
                    separateChannels ? "browser_separate_channels" : "browser_mixed_stream",
                    "browser_system_audio", separateChannels ? "browser system audio" : "browser microphone + system audio",
                    Pcm.RATE, 1, seconds, .64, props.settleSeconds(), (System.nanoTime() - startupAt) / 1e9,
                    props.preset(), metrics());
            error = null;
            phase = "live";
            worker = new Thread(this::consume, "nemotron-" + id.substring(0, 8));
            worker.start();
        } catch (Exception failure) {
            phase = "error";
            error = failure.toString();
            dispose();
            throw failure;
        }
    }

    static String enrollmentError(double seconds, double rms) {
        if (seconds < Embeddings.MIN_DURATION_SECONDS)
            return "Запись эталона слишком короткая. Попросите кандидата говорить из компьютера около 10 секунд и повторите запись.";
        if (rms < Embeddings.MIN_RMS)
            return "Системный звук при записи эталона отсутствует или слишком тихий. Проверьте передачу системного звука и громкость голоса кандидата, затем повторите запись.";
        return "Не удалось создать голосовой профиль из системного звука. Попросите кандидата говорить разборчиво около 10 секунд и повторите запись.";
    }

    /**
     * Принимает кадр интервью: системный канал или прежний смешанный сигнал.
     * Запросы длиннее 160 мс разбиваются на элементы фиксированной длительности, чтобы ёмкость
     * очереди не зависела от размера клиентского пакета.
     *
     * @param bytes PCM16 16 кГц моно
     */
    public synchronized void liveAudio(byte[] bytes) {
        validate(bytes);
        if (!phase.equals("live") && !phase.equals("degraded"))
            throw new SessionException(409, "Анализ аудио сейчас недоступен.");
        float[] samples = Pcm.toFloats(bytes);
        long firstSample = liveCapturedSamples;
        long capturedAtNanos = System.nanoTime();
        liveCapturedSamples += samples.length;
        lastContact = capturedAtNanos;
        for (int offset = 0; offset < samples.length; offset += QUEUE_FRAME_SAMPLES) {
            int end = Math.min(samples.length, offset + QUEUE_FRAME_SAMPLES);
            float[] frame = java.util.Arrays.copyOfRange(samples, offset, end);
            AudioChunk item = new AudioChunk(liveSequence++, firstSample + offset, frame, capturedAtNanos);
            DiarizationAudioQueue.Admission admission = queue.offer(item);
            if (admission == DiarizationAudioQueue.Admission.OVERFLOW) {
                fallbackReason = "queue_overflow";
                fallbackStartSample = item.firstSample();
                warning = "Очередь диаризации переполнена. Системный звук после указанной границы используется в резерве и может содержать другие голоса.";
                degraded = true;
                phase = "degraded";
                stopReason = "queue_overflow";
                stopRequested = true;
                notifyAll();
                emit(Json.map("type", "degraded", "reason", fallbackReason,
                        "start_sample", fallbackStartSample, "warning", warning));
            }
            // Остаток крупного запроса учитываем как пропущенные 160-мс кадры после переполнения.
        }
    }

    /**
     * Запрашивает остановку: уже принятые кадры будут обработаны, результаты сохранены.
     *
     * @param reason requested | system_audio_lost | microphone_lost | capture_error | client_disconnected | …
     */
    public synchronized void requestStop(String reason) {
        if (phase.equals("live") || phase.equals("degraded")) phase = "stopping";
        if (phase.equals("enrolling") || phase.equals("retry")) {
            phase = "finished";
            dispose();
            return;
        }
        if (phase.equals("preparing")) return;
        if (reason.equals("system_audio_lost") || reason.equals("microphone_lost") || reason.equals("capture_error"))
            error = "Источник аудио прервался; обработанная часть интервью сохранена.";
        if (!stopRequested) {
            stopRequested = true;
            stopReason = reason;
        }
        if (workerFinished && degraded) phase = "finished";
        notifyAll();
    }

    /** Сторож: если клиент 15 секунд не выходил на связь, интервью останавливается. */
    public synchronized void watchdog() {
        if (terminal()) return;
        if ((System.nanoTime() - lastContact) / 1e9 < 15) return;
        if (phase.equals("live") || phase.equals("degraded")) {
            error = "Вкладка или микрофон перестали передавать звук; интервью остановлено.";
            requestStop("client_disconnected");
        } else if (phase.equals("enrolling") || phase.equals("retry")) {
            phase = "finished";
            dispose();
        }
    }

    /** Освобождает модели и файлы; безопасно вызывать повторно. */
    public synchronized void dispose() {
        if (resourcesClosed) return;
        if (worker != null && worker.isAlive() && Thread.currentThread() != worker) return;
        resourcesClosed = true;
        try {
            if (session != null) session.close();
        } catch (Exception failure) {
            log.warn("Закрытие сессии: {}", failure.toString());
        }
        extractor.release();
        diarizer.close();
    }

    private static void validate(byte[] bytes) {
        if (bytes.length < 2 || bytes.length > 2 * CHUNK_SAMPLES || bytes.length % 2 != 0)
            throw new SessionException(400, "Ожидается PCM16 16 кГц, до 0,64 с на источник.");
    }

    private synchronized LiveSession.Capture metrics() {
        DiarizationAudioQueue.Snapshot capture = queue.snapshot();
        return new LiveSession.Capture(liveCapturedSamples, queue.capacity(), capture.maxDepth(),
                capture.overflowCount(), capture.droppedChunks(), capture.droppedSamples(), capture.oldestAgeMs(),
                stopReason, error);
    }

    private void emit(Map<String, Object> event) {
        Consumer<Map<String, Object>> target = listener;
        if (target == null) return;
        try {
            target.accept(event);
        } catch (RuntimeException failure) {
            log.debug("Подписчик событий недоступен: {}", failure.toString());
        }
    }

    private void consume() {
        try {
            List<AudioChunk> batch = new ArrayList<>(FRAMES_PER_NEMOTRON_BLOCK);
            long modelChunkIndex = 0;
            while (true) {
                AudioChunk chunk = queue.poll(200, TimeUnit.MILLISECONDS);
                if (chunk != null) {
                    batch.add(chunk);
                    if (batch.size() >= FRAMES_PER_NEMOTRON_BLOCK) {
                        processBlock(AudioFrames.mergeForNemotron(batch, modelChunkIndex++));
                        batch.clear();
                    }
                }
                boolean shouldFinish;
                synchronized (this) {
                    shouldFinish = stopRequested && queue.isEmpty();
                }
                if (shouldFinish) {
                    if (!batch.isEmpty()) {
                        processBlock(AudioFrames.mergeForNemotron(batch, modelChunkIndex++));
                        batch.clear();
                    }
                    break;
                }
            }
            session.finish(metrics(), !degraded && error == null);
            synchronized (this) {
                workerFinished = true;
                if (phase.equals("stopping")) phase = error == null ? "finished" : "error";
                else if (degraded) phase = "degraded";
                else phase = error == null ? "finished" : "error";
            }
            log.info("Файлы результата: {}", outputDir);
        } catch (DiarizationModelException failure) {
            failModel(failure);
        } catch (Throwable failure) {
            boolean preserveFallback;
            synchronized (this) {
                preserveFallback = fallbackReason != null && !phase.equals("stopping");
                error = preserveFallback ? null : failure.toString();
                if (preserveFallback) warning = "Диаризация остановила обработку с частичными ролями; резерв остаётся активен.";
                workerFinished = true;
                phase = preserveFallback ? "degraded" : "error";
                stopRequested = true;
                queue.disableAndDiscardPending();
            }
            log.error("Ошибка обработки интервью", failure);
            try {
                if (preserveFallback)
                    session.finishPartially(metrics(), "processing_failure", failure.toString());
                else session.finish(metrics(), false);
            } catch (Exception finalError) {
                synchronized (this) {
                    phase = "error";
                    error = "Не удалось сохранить частичные результаты диаризации: " + finalError;
                }
                log.warn("Не удалось сохранить итог: {}", finalError.toString());
            }
        } finally {
            emit(Json.map("type", "finished", "phase", phase, "error", error, "audio_seconds", Json.round(audioSeconds, 3)));
            dispose();
        }
    }

    private void failModel(DiarizationModelException failure) {
        boolean eligible, newFallback, interviewWasStopping;
        synchronized (this) {
            interviewWasStopping = phase.equals("stopping");
            eligible = fallbackReason != null || (!stopRequested && (phase.equals("live") || phase.equals("degraded")));
            newFallback = fallbackReason == null && eligible;
            if (fallbackReason == null && eligible) {
                fallbackReason = "model_failure";
                fallbackStartSample = Math.max(0, modelFailureBoundary);
                stopReason = fallbackReason;
                warning = "Модель диаризации отказала. Системный звук после указанной границы используется в резерве.";
                degraded = true;
            }
            error = eligible ? null : failure.toString();
            if (eligible) phase = interviewWasStopping ? "finished" : "degraded";
            queue.disableAndDiscardPending();
            stopRequested = true;
            workerFinished = true;
            notifyAll();
        }
        if (newFallback) emit(Json.map("type", "degraded", "reason", fallbackReason,
                "start_sample", fallbackStartSample, "warning", warning));
        try {
            session.finishAfterModelFailure(metrics(), failure.toString());
        } catch (Exception outputFailure) {
            synchronized (this) {
                String message = "Не удалось сохранить частичные результаты диаризации: " + outputFailure;
                if (eligible && !interviewWasStopping) {
                    phase = "degraded";
                    warning = message;
                    error = null;
                } else {
                    phase = "error";
                    error = message;
                }
            }
            log.error("Не удалось записать частичную сводку после отказа модели", outputFailure);
        }
        if (!eligible) synchronized (this) { phase = "error"; }
        log.error("Отказ модели диаризации", failure);
    }

    private void processBlock(AudioChunk merged) throws Exception {
        LiveSession.Update update;
        try {
            update = session.process(merged, queue.size(), metrics());
        } catch (DiarizationModelException failure) {
            modelFailureBoundary = merged.firstSample();
            throw failure;
        }
        role = update.role();
        audioSeconds = update.audioSeconds();
        emit(Json.map("type", "diarization", "role", role, "audio_seconds", update.audioSeconds(),
                "settled_samples", update.settledSamples(),
                "segments", update.segments(), "active_segments", update.activeSegments()));
    }
}
