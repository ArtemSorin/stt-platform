package ru.sttplatform.gateway.session;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.beans.factory.annotation.Autowired;
import ru.sttplatform.common.archive.ArchiveQueue;
import ru.sttplatform.common.json.Json;
import ru.sttplatform.gateway.clients.ApiException;
import ru.sttplatform.gateway.config.GatewayProperties;
import ru.sttplatform.diarization.session.DiarizationSession;
import ru.sttplatform.diarization.session.SessionException;
import ru.sttplatform.diarization.session.SessionRegistry;
import ru.sttplatform.stt.nemotron.NemotronAsrClient;
import ru.sttplatform.stt.transcript.TranscriptStore;
import ru.sttplatform.stt.integration.IntegrationProperties;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Связывает браузер с STT и аналитикой; основной режим также запускает диаризацию внутри STT.
 * Заменяет прежние {@code BrowserMode.Interview} и вызовы {@code IntegrationBridge}.
 *
 * @version 1.0.0
 */
@Component
public class SessionManager {
    private static final Logger log = LoggerFactory.getLogger(SessionManager.class);
    private static final Set<String> TERMINAL = Set.of("finished", "error");
    private static final Set<String> FALLBACK_REASONS = Set.of("queue_overflow", "model_failure");

    /** Состояние интервью на стороне STT-сервиса.
     * @version 1.0.0
     */
    private static final class Active {
        final String id;
        final boolean testMode;
        Orchestrator orchestrator;
        DiarizationSession diarization;
        long expectedEnrollSequence, expectedLiveSequence;
        volatile long acceptedSamples;
        String audioMode = "mono";
        volatile boolean finalizing, done, fallbackActivated;
        volatile String phase = "enrolling";
        volatile String failure;
        volatile boolean transcriptReady;
        volatile String transcriptError;
        Active(String id) { this(id, false); }
        Active(String id, boolean testMode) { this.id = id; this.testMode = testMode; }
    }

    private final SessionRegistry diarizationSessions;
    private final GatewayProperties props;
    private final TranscriptStore transcriptStore;
    private final IntegrationProperties integrationProps;
    private volatile Active current;
    private ArchiveQueue archiveQueue;
    @Value("${finalization.worker-enabled:false}")
    private boolean backgroundFinalization;

    /** Подключает очередь для пилотного архива.
     * @param queue постоянная очередь файлов */
    @Autowired(required = false)
    public void setArchiveQueue(ArchiveQueue queue) { this.archiveQueue = queue; }
    // Все пользовательские интервью завершают обработку до запуска итогового распознавания.
    private final boolean deferredFinalReport = true;

    /**
     * Создаёт менеджер.
     *
     * @param diarizationSessions реестр локальных сессий диаризации
     * @param props адреса сервисов и каталог результатов
     * @param whisper клиент локального Whisper helper
     * @param integrationProps настройки аудиопотока
     */
    @org.springframework.beans.factory.annotation.Autowired
    public SessionManager(SessionRegistry diarizationSessions, GatewayProperties props, NemotronAsrClient live,
                          ru.sttplatform.stt.nemotron.WhisperFinalClient whisper,
                          IntegrationProperties integrationProps) {
        this(diarizationSessions, props, whisper.configured() ? whisper : live, integrationProps);
    }

    public SessionManager(SessionRegistry diarizationSessions, GatewayProperties props, NemotronAsrClient whisper,
                          IntegrationProperties integrationProps) {
        this.diarizationSessions = diarizationSessions;
        this.props = props;
        this.transcriptStore = new TranscriptStore(props);
        this.integrationProps = integrationProps;
        this.whisperClient = whisper;
    }

    private final NemotronAsrClient whisperClient;

    /**
     * Начинает интервью: локальные модели диаризации загружаются и ждут эталон.
     *
     * @return состояние с {@code session_id}
     */
    public synchronized Map<String, Object> start() {
        Active previous = current;
        if (previous != null && previous.orchestrator != null && !previous.done)
            throw new ApiException(409, "Сначала дождитесь завершения предыдущего отчёта.");
        DiarizationSession session;
        try {
            session = diarizationSessions.start();
        } catch (SessionException error) {
            throw new ApiException(error.code(), error.getMessage());
        } catch (Exception error) {
            throw new ApiException(503, "Не удалось загрузить модели диаризации: " + error.getMessage());
        }
        try { bindArchive(session.id()); }
        catch (RuntimeException error) { session.requestStop("capture_error"); session.dispose(); throw error; }
        if (previous != null) release(previous);
        Active next = new Active(session.id());
        next.diarization = session;
        current = next;
        return session.status(session.id());
    }

    /** Запускает отдельный тестовый режим без диаризации.
     * @param candidate имя кандидата для отчёта
     * @param whisperEnabled включено ли уточнение ответа через Whisper
     * @return состояние новой тестовой сессии
     * @throws ApiException если другая сессия ещё не завершена или запуск не удался
     */
    public synchronized Map<String, Object> startTest(String candidate, boolean whisperEnabled) {
        Active previous = current;
        if (previous != null && previous.orchestrator != null && !previous.done)
            throw new ApiException(409, "Сначала дождитесь завершения предыдущего отчёта.");
        if (previous != null && !previous.testMode && !TERMINAL.contains(previous.phase))
            throw new ApiException(409, "Сначала завершите основное интервью.");
        if (previous != null) release(previous);
        Active test = new Active(UUID.randomUUID().toString(), true);
        bindArchive(test.id);
        try {
            test.orchestrator = new Orchestrator(Path.of(props.outputDir()).toAbsolutePath().normalize()
                    .resolve(LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")) + "-test-" + test.id.substring(0, 8)),
                    props.sttUrl(), props.analyticsUrl(), test.id, whisperEnabled && whisperClient.configured(),
                    integrationProps, whisperClient, true, candidate, false, Path.of(props.audioSpoolDir()), deferredFinalReport);
            test.orchestrator.setArchiveQueue(archiveQueue);
            test.orchestrator.setBackgroundFinalization(backgroundFinalization);
            test.phase = "live";
            current = test;
            return status(test.id);
        } catch (RuntimeException | java.io.IOException failure) {
            release(test);
            throw new ApiException(503, "Не удалось запустить тестовый режим: " + failure.getMessage());
        }
    }

    private void bindArchive(String id) {
        if (archiveQueue == null) return;
        try { archiveQueue.bind(UUID.fromString(id)); }
        catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new ApiException(503, "Регистрация интервью прервана");
        } catch (java.io.IOException error) { throw new ApiException(503, "Реестр интервью недоступен: " + error.getMessage()); }
    }

    /**
     * Принимает кусок аудио эталона.
     *
     * @param token идентификатор сессии
     * @param sequence порядковый номер блока
     * @param pcm PCM16 16 кГц моно
     */
    public synchronized void enrollAudio(String token, long sequence, byte[] pcm) {
        Active a = require(token);
        if (sequence != a.expectedEnrollSequence) throw new ApiException(409, "Нарушен порядок чанков эталона.");
        try {
            requireDiarization(a).enrollAudio(sequence, pcm);
        } catch (SessionException error) {
            throw new ApiException(error.code(), error.getMessage());
        }
        a.expectedEnrollSequence++;
    }

    /**
     * Завершает запись эталона; при успехе подключает STT и аналитику.
     *
     * @param token идентификатор сессии
     * @param audioMode моно или раздельные каналы
     * @return состояние (live или retry)
     */
    public synchronized Map<String, Object> finishEnrollment(String token, String audioMode) {
        if (!"mono".equals(audioMode) && !"channels".equals(audioMode))
            throw new ApiException(400, "Неверный формат аудио интервью.");
        Active a = require(token);
        DiarizationSession session = requireDiarization(a);
        Map<String, Object> status;
        try {
            session.finishEnrollment("channels".equals(audioMode));
            status = session.status(a.id);
        } catch (SessionException error) {
            throw new ApiException(error.code(), error.getMessage());
        } catch (Exception error) {
            throw new ApiException(503, "Не удалось подготовить диаризацию: " + error.getMessage());
        }
        if (!"live".equals(status.get("phase"))) {
            a.phase = String.valueOf(status.get("phase"));
            return status(token);
        }
        try {
            a.orchestrator = new Orchestrator(Path.of(props.outputDir()).toAbsolutePath().normalize()
                    .resolve(LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")) + "-" + a.id.substring(0, 8)),
                    props.sttUrl(), props.analyticsUrl(), a.id, whisperClient.configured(), integrationProps,
                    whisperClient, false, "", "channels".equals(audioMode), Path.of(props.audioSpoolDir()),
                    deferredFinalReport, props.transcriptionMode());
            a.orchestrator.setArchiveQueue(archiveQueue);
            a.orchestrator.setBackgroundFinalization(backgroundFinalization);
            a.audioMode = audioMode;
            session.setListener(event -> onDiarizationEvent(a, Json.MAPPER.valueToTree(event)));
        } catch (RuntimeException | java.io.IOException failure) {
            a.failure = failure.getMessage();
            release(a);
            try {
                session.requestStop("capture_error");
            } catch (RuntimeException ignored) {
                // сессия диаризации уже остановлена
            }
            throw new ApiException(503, failure.getMessage());
        }
        a.phase = "live";
        return status(token);
    }

    /**
     * Принимает кадр интервью и раздаёт его: в диаризацию и в общий таймлайн оркестратора.
     *
     * @param token идентификатор сессии
     * @param sequence порядковый номер кадра
     * @param pcm PCM16 16 кГц моно
     */
    public synchronized void liveAudio(String token, long sequence, byte[] pcm) {
        liveAudio(token, sequence, pcm, true);
    }

    /** Передаёт моноаудио, сохраняя его и вне активного ответа тестового режима.
     * @param token идентификатор сессии
     * @param sequence номер кадра
     * @param pcm звук
     * @param candidateEnabled направлять ли звук в анализ ответа */
    public synchronized void liveAudio(String token, long sequence, byte[] pcm, boolean candidateEnabled) {
        Active a = require(token);
        if (!a.testMode && !candidateEnabled) throw new ApiException(400, "Отключение анализа доступно только в тестовом режиме.");
        acceptLive(a, sequence, pcm, null, "mono", candidateEnabled);
    }

    /** Принимает пару синхронных дорожек без смешивания.
     * @param token идентификатор сессии
     * @param sequence номер кадра
     * @param interleaved PCM16: системный звук и микрофон
     */
    public synchronized void liveAudioChannels(String token, long sequence, byte[] interleaved) {
        Active a = require(token);
        AudioChannels channels = splitChannels(interleaved);
        acceptLive(a, sequence, channels.system(), channels.microphone(), "channels", true);
    }

    record AudioChannels(byte[] system, byte[] microphone) {}

    static AudioChannels splitChannels(byte[] interleaved) {
        if (interleaved.length < 4 || interleaved.length % 4 != 0 || interleaved.length > 40960)
            throw new ApiException(400, "Неверный размер пары аудиоканалов.");
        byte[] system = new byte[interleaved.length / 2];
        byte[] microphone = new byte[system.length];
        for (int from = 0, to = 0; from < interleaved.length; from += 4, to += 2) {
            system[to] = interleaved[from];
            system[to + 1] = interleaved[from + 1];
            microphone[to] = interleaved[from + 2];
            microphone[to + 1] = interleaved[from + 3];
        }
        return new AudioChannels(system, microphone);
    }

    private void acceptLive(Active a, long sequence, byte[] pcm, byte[] microphone, String audioMode, boolean candidateEnabled) {
        if (a.orchestrator == null || (!a.testMode && a.diarization == null) || !receivingAudio(a.phase) || a.finalizing)
            throw new ApiException(409, "Анализ аудио сейчас недоступен.");
        if (!a.audioMode.equals(audioMode))
            throw new ApiException(409, "Формат аудио нельзя менять во время интервью.");
        if (sequence != a.expectedLiveSequence) throw new ApiException(409, "Нарушен порядок чанков интервью.");
        if (!a.testMode) {
            try {
                requireDiarization(a).liveAudio(pcm);
            } catch (SessionException | ApiException e) {
                stopWithError(a, "Передача звука в диаризацию остановилась: " + e.getMessage());
                throw new ApiException(409, a.failure);
            }
        }
        a.expectedLiveSequence++;
        try {
            if (microphone == null) a.orchestrator.submit(a.acceptedSamples, pcm, candidateEnabled);
            else a.orchestrator.submitChannels(a.acceptedSamples, pcm, microphone);
        } catch (RuntimeException e) {
            stopWithError(a, "Передача звука в STT остановилась: " + e.getMessage());
            throw new ApiException(409, a.failure);
        }
        a.acceptedSamples += pcm.length / 2;
        // Переполнение может указывать на кадр внутри текущего клиентского пакета.
        // Подключаем резерв только после записи всего пакета в общий аудиотракт.
        if (!a.testMode) activateFallbackIfRequired(a, requireDiarization(a).status(a.id));
    }

    /**
     * Интервьюер задал вопрос: с этого момента ответ слушается.
     *
     * @param token идентификатор сессии
     */
    public synchronized void questionAsked(String token) {
        liveOrchestrator(token).questionAsked();
    }

    /**
     * Вопрос пропущен.
     *
     * @param token идентификатор сессии
     */
    public synchronized void questionSkipped(String token) {
        liveOrchestrator(token).questionSkipped();
    }

    /**
     * Событие озвучки вопроса (для журнала).
     *
     * @param token идентификатор сессии
     * @param event start | finish | cancel | error
     * @param question текст вопроса
     * @param voice имя голоса
     * @param voiceLang язык голоса
     */
    public synchronized void ttsEvent(String token, String event, String question, String voice, String voiceLang) {
        Active a = require(token);
        if (a.orchestrator != null) a.orchestrator.ttsEvent(event, question, voice, voiceLang);
    }

    /**
     * Подсказка показана в интерфейсе (для измерения задержек).
     *
     * @param token идентификатор сессии
     * @param eventId идентификатор события
     */
    public synchronized void suggestionSeen(String token, String eventId) {
        Active a = require(token);
        if (a.orchestrator != null) a.orchestrator.suggestionSeen(eventId);
    }

    /**
     * Запрашивает остановку интервью; итоговый отчёт готовится в фоне.
     *
     * @param token идентификатор сессии
     * @param reason причина остановки
     * @return состояние
     */
    public Map<String, Object> finish(String token, String reason) {
        Active a;
        synchronized (this) {
            a = require(token);
            if (a.orchestrator != null && Set.of("capture_error", "system_audio_lost", "microphone_lost").contains(reason))
                a.orchestrator.audioCaptureLost("Запись одного из источников прервалась; полная транскрипция недоступна.");
        }
        if (a.testMode) {
            synchronized (this) {
                if (!a.finalizing && !a.done) {
                    a.finalizing = true;
                    a.phase = "stopping";
                    Thread thread = new Thread(() -> finalizeTest(a), "finalize-test-" + a.id.substring(0, 8));
                    thread.setDaemon(true);
                    thread.start();
                }
            }
            return status(token);
        }
        if (a.diarization != null) a.diarization.requestStop(reason);
        return status(token);
    }

    /**
     * Единое состояние для браузера: фаза диаризации, роль и блок {@code integration}.
     *
     * @param token заголовок {@code X-Session-Id} (может быть {@code null})
     * @return состояние
     */
    public Map<String, Object> status(String token) {
        Active activeSession = current;
        if (activeSession != null && activeSession.testMode) {
            if (token != null && !activeSession.id.equals(token))
                throw new ApiException(403, "Неверный идентификатор интервью.");
            return testStatus(activeSession);
        }
        Map<String, Object> result = new LinkedHashMap<>(diarizationSessions.status(token));
        Active a = current;
        if (a == null || !a.id.equals(result.get("session_id"))) return result;
        String phase = String.valueOf(result.get("phase"));
        a.phase = phase;
        activateFallbackIfRequired(a, result);
        Orchestrator orchestrator = a.orchestrator;
        if (orchestrator != null) {
            result.put("integration", integrationStatus(a));
            if (TERMINAL.contains(phase) && !a.done) result.put("phase", "stopping");   // отчёт ещё готовится
            else if (a.done) {
                Object bridgeError = orchestrator.status().get("bridge_error");
                String problem = a.failure != null ? a.failure : bridgeError == null ? null : String.valueOf(bridgeError);
                if (problem != null && result.get("error") == null) {
                    result.put("error", problem);
                    result.put("phase", "error");
                }
            }
        }
        return result;
    }

    private Map<String, Object> testStatus(Active a) {
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("session_id", a.id);
        state.put("phase", a.done ? (a.failure == null ? "finished" : "error") : a.phase);
        state.put("audio_seconds", a.acceptedSamples / 16_000.0);
        state.put("queue_depth_chunks", 0);
        state.put("role", "Кандидат · тестовый режим без диаризации");
        if (a.failure != null) state.put("error", a.failure);
        if (a.orchestrator != null) state.put("integration", integrationStatus(a));
        return state;
    }

    /** Проверяет завершение текущей сессии перед выдачей опубликованных файлов.
     * @param id идентификатор сессии
     * @return разрешена ли проверка файлов в хранилище
     */
    public boolean transcriptAccessible(String id) {
        Active a = current;
        return a == null || !a.id.equals(id) || (a.done && a.transcriptReady);
    }

    private Map<String, Object> integrationStatus(Active a) {
        Map<String, Object> status = new LinkedHashMap<>(a.orchestrator.status());
        if (a.done && a.transcriptReady) {
            String base = "/api/interviews/" + a.id + "/transcripts/";
            status.put("transcripts", Json.map("plain", base + "transcript.md",
                    "timed", base + "transcript-timed.md", "zip", base + "transcripts.zip"));
        }
        if (a.done && a.transcriptError != null) status.put("transcript_error", a.transcriptError);
        return status;
    }

    private void onDiarizationEvent(Active a, JsonNode event) {
        String type = event.path("type").asText();
        Orchestrator orchestrator = a.orchestrator;
        if (orchestrator == null) return;
        if ("degraded".equals(type)) {
            activateFallbackIfRequired(a, Json.map("fallback_reason", event.path("reason").asText(),
                    "fallback_start_sample", event.path("start_sample").asLong(-1)));
        } else if ("diarization".equals(type)) {
            orchestrator.onDiarization(rows(event.path("segments")), rows(event.path("active_segments")),
                    event.path("audio_seconds").asDouble(), event.path("settled_samples").asLong(), false);
        } else if ("error".equals(type)) {
            String message = "Ошибка диаризации: " + event.path("message").asText("неизвестная ошибка");
            a.failure = message;
            log.warn("{}", message);
            stopWithError(a, message);
        }
    }

    private static List<Map<String, Object>> rows(JsonNode array) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (JsonNode row : array) result.add(Json.toMap(row));
        return result;
    }

    /** Следит за диаризацией: как только она остановилась, собирает итог и запрашивает отчёт аналитики. */
    @Scheduled(fixedDelay = 300, initialDelay = 1000)
    void monitor() {
        Active a = current;
        if (a == null || a.orchestrator == null || a.finalizing) return;
        if (a.testMode) {
            Object error = a.orchestrator.status().get("bridge_error");
            if (error != null) {
                a.failure = String.valueOf(error);
                finish(a.id, "capture_error");
            }
            return;
        }
        try {
            Object bridgeError = a.orchestrator.status().get("bridge_error");
            if (bridgeError != null && !a.done) {
                stopWithError(a, "Ошибка внутренней передачи аудио/событий: " + bridgeError);
            }
            Map<String, Object> status = requireDiarization(a).status(a.id);
            activateFallbackIfRequired(a, status);
            String phase = String.valueOf(status.get("phase"));
            a.phase = phase;
            if ("stopping".equals(phase) || TERMINAL.contains(phase)) {
                a.finalizing = true;
                Thread thread = new Thread(() -> finalizeInterview(a), "finalize-" + a.id.substring(0, 8));
                thread.setDaemon(true);
                thread.start();
            }
        } catch (RuntimeException e) {
            log.debug("Опрос локальной диаризации: {}", e.toString());
        }
    }

    private void finalizeTest(Active a) {
        try {
            a.orchestrator.finish(a.acceptedSamples / 16_000.0, List.of());
        } catch (Throwable error) {
            a.failure = "Не удалось завершить тестовое интервью: " + error;
            log.error("Завершение тестового интервью", error);
        } finally {
            if (!a.orchestrator.finalizationQueued()) publishTranscript(a);
            a.orchestrator.close();
            if (!a.orchestrator.finalizationQueued()) a.orchestrator.archiveReplayInputs();
            a.orchestrator.releaseArchivedAudio();
            a.done = true;
            a.finalizing = false;
        }
    }

    private void finalizeInterview(Active a) {
        try {
            long deadline = System.nanoTime() + 120_000_000_000L;
            Map<String, Object> status;
            while (true) {
                status = requireDiarization(a).status(a.id);
                if (TERMINAL.contains(String.valueOf(status.get("phase"))) || System.nanoTime() > deadline) break;
                Thread.sleep(200);
            }
            boolean complete = "finished".equals(String.valueOf(status.get("phase")));
            boolean fallback = FALLBACK_REASONS.contains(String.valueOf(status.get("fallback_reason")));
            boolean rolesAvailable = complete || fallback;
            if (!rolesAvailable && a.failure == null)
                a.failure = "Диаризация не завершилась успешно; роли системного канала не определены.";
            double audioSeconds = status.get("audio_seconds") instanceof Number n ? n.doubleValue() : 0;
            requireDiarization(a).setListener(null);
            a.orchestrator.finish(audioSeconds, rolesAvailable ? requireDiarization(a).segments() : List.of(), rolesAvailable);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            a.failure = "Завершение интервью прервано.";
        } catch (Throwable e) {
            if (a.failure == null) a.failure = "Не удалось завершить интервью: " + e;
            log.error("Завершение интервью", e);
            try { a.orchestrator.finish(a.acceptedSamples / 16_000.0, List.of(), false); }
            catch (Throwable finalizationError) { log.error("Завершение STT без диаризации", finalizationError); }
        } finally {
            publishTranscript(a);
            a.orchestrator.close();
            a.orchestrator.archiveReplayInputs();
            a.orchestrator.releaseArchivedAudio();
            if (a.diarization != null) a.diarization.setListener(null);
            a.done = true;
        }
    }

    private void publishTranscript(Active a) {
        if (!a.orchestrator.transcriptComplete()) {
            String reason = a.orchestrator.transcriptError();
            a.transcriptError = reason == null ? "Транскрипция недоступна: обработка интервью не завершилась." : reason;
            a.orchestrator.finishTranscriptTiming(false);
            return;
        }
        try {
            transcriptStore.publish(a.orchestrator.outputDirectory(), a.id, a.orchestrator.finalTranscriptWords());
            if (archiveQueue != null) {
                Path transcriptDir = a.orchestrator.outputDirectory().resolve("transcripts");
                archiveQueue.submit(UUID.fromString(a.id), "transcript_md", transcriptDir.resolve("transcript.md"));
                archiveQueue.submit(UUID.fromString(a.id), "transcript_timed_md", transcriptDir.resolve("transcript-timed.md"));
                archiveQueue.submit(UUID.fromString(a.id), "transcripts_zip", transcriptDir.resolve("transcripts.zip"));
            }
            a.transcriptReady = true;
            a.orchestrator.finishTranscriptTiming(true);
            try { if (archiveQueue == null && !a.orchestrator.transcriptFallback()) a.orchestrator.deleteAudioSpool(); }
            catch (Exception error) { log.warn("Не удалось удалить временную аудиозапись: {}", error.toString()); }
        } catch (Exception error) {
            a.transcriptError = "Не удалось сохранить транскрипцию: " + error.getMessage();
            log.error("Сохранение транскрипции", error);
            a.orchestrator.finishTranscriptTiming(false);
        }
    }

    /** Отмечает потерю микрофона без прерывания системного аудиоканала.
     * @param token идентификатор сессии */
    public synchronized void microphoneLost(String token) {
        Active a = require(token);
        if (a.orchestrator != null) a.orchestrator.audioCaptureLost("Микрофон отключился; полная транскрипция недоступна.");
    }

    private void stopWithError(Active a, String message) {
        a.failure = message;
        log.warn("Интервью остановлено: {}", message);
        if (a.testMode) {
            finish(a.id, "capture_error");
            return;
        }
        try {
            requireDiarization(a).requestStop("capture_error");
        } catch (RuntimeException error) {
            log.warn("Остановка диаризации: {}", error.toString());
        }
    }

    /** Переходит в резерв только при одной из двух причин, опубликованных сессией диаризации.
     * @param a активное интервью
     * @param status актуальное состояние диаризации или событие о переходе
     */
    private void activateFallbackIfRequired(Active a, Map<String, Object> status) {
        Object reasonValue = status.get("fallback_reason");
        if (a.testMode || !(reasonValue instanceof String reason) || !FALLBACK_REASONS.contains(reason)) return;
        Object boundaryValue = status.get("fallback_start_sample");
        if (!(boundaryValue instanceof Number boundary) || boundary.longValue() < 0) return;
        synchronized (a) {
            // Событие queue_overflow публикуется до передачи текущего пакета в Orchestrator.
            // До принятия этих сэмплов граница резерва ещё не лежит на его временной шкале.
            if (boundary.longValue() > a.acceptedSamples) return;
            if (a.fallbackActivated || a.done || a.finalizing) return;
            a.fallbackActivated = true;
            a.phase = "degraded";
            a.orchestrator.enableDiarizationFallback(reason, boundary.longValue());
        }
    }

    private DiarizationSession requireDiarization(Active a) {
        if (a.diarization == null) throw new ApiException(409, "Сессия диаризации не запущена.");
        return a.diarization;
    }

    private Orchestrator liveOrchestrator(String token) {
        Active a = require(token);
        if (a.orchestrator == null || !receivingAudio(a.phase) || a.finalizing)
            throw new ApiException(409, "Интервью ещё не началось.");
        return a.orchestrator;
    }

    private static boolean receivingAudio(String phase) {
        return "live".equals(phase) || "degraded".equals(phase);
    }

    private Active require(String token) {
        Active a = current;
        if (a == null) throw new ApiException(409, "Сначала начните запись эталона.");
        if (token == null || !a.id.equals(token)) throw new ApiException(403, "Неверный идентификатор интервью.");
        return a;
    }

    private void release(Active a) {
        if (a.orchestrator != null && !a.done) a.orchestrator.close();
        if (a.diarization != null) {
            a.diarization.setListener(null);
            if (!a.diarization.terminal()) a.diarization.requestStop("server_shutdown");
        }
    }

    @PreDestroy
    void shutdown() {
        Active a = current;
        if (a != null) release(a);
    }
}
