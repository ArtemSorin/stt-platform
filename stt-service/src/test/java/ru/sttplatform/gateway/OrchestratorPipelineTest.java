package ru.sttplatform.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;
import ru.sttplatform.common.json.Json;
import ru.sttplatform.gateway.session.Orchestrator;
import ru.sttplatform.stt.integration.IntegrationProperties;
import ru.sttplatform.stt.transcript.ArchiveWave;
import ru.sttplatform.stt.transcript.InterviewAudioSpool;
import ru.sttplatform.stt.vosk.SpeechSession;
import ru.sttplatform.stt.vosk.SpeechSessionFactory;
import ru.sttplatform.testsupport.MiniWsServer;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.*;
import static ru.sttplatform.testsupport.MiniWsServer.await;

/**
 * Настоящий сетевой мост stt-service ⇄ analytics-service: Orchestrator подключается по WebSocket к двум мини-серверам
 * (STT и аналитика), Vosk подменён сценарием. Проверяется: порядок и нумерация событий, передача «конца ответа»,
 * реакция на решение/откат, защита от чужих и несогласованных событий, завершение сеанса.
 * Требует переменную окружения INTERVIEW_EVENTS_TOKEN (≥ 32 символов) — её задаёт maven-surefire.
 */
class OrchestratorPipelineTest {

    static final int FRAME_BYTES = 1600;                   // 50 мс PCM16 / 16 кГц

    @TempDir Path dir;
    MiniWsServer stt, analytics;
    final List<JsonNode> received = new CopyOnWriteArrayList<>();
    Orchestrator orchestrator;
    SpeechSessionFactory factory;
    final AtomicInteger acceptCalls = new AtomicInteger();
    volatile String partialText = "джей ви эм это виртуальная машина";
    long nextSample;
    final AtomicInteger outSeq = new AtomicInteger(1);
    volatile boolean autoReport = true;

    @BeforeEach
    void start() throws Exception {
        stt = new MiniWsServer();
        stt.onText = (conn, text) -> { if ("eof".equals(text)) conn.close(); };
        analytics = new MiniWsServer();
        analytics.onText = (conn, text) -> {
            try {
                JsonNode node = Json.MAPPER.readTree(text);
                received.add(node);
                if (autoReport && "stop".equals(node.path("type").asText()))
                    conn.sendText(Json.write(Json.map("type", "report", "sessionId", "s1", "sequence", outSeq.getAndIncrement(),
                            "report", Map.of("total", 1), "excel", Map.of("file", "r.xlsx", "url", "/r.xlsx", "path", "/secret"),
                            "excelError", "")));
            } catch (Exception e) { throw new IllegalStateException(e); }
        };

        SpeechSession speech = mock(SpeechSession.class);
        when(speech.accept(any(), anyInt())).thenAnswer(inv -> {
            int n = acceptCalls.incrementAndGet();
            byte[] frame = inv.getArgument(0);
            boolean voiced = false;
            for (byte b : frame) if (b != 0) { voiced = true; break; }
            return voiced ? new SpeechSession.Event("partial", partialText + " " + n) : null;
        });
        when(speech.finish()).thenReturn(new SpeechSession.Event("final", partialText));
        factory = mock(SpeechSessionFactory.class);
        when(factory.create()).thenReturn(speech);

        orchestrator = new Orchestrator(dir, stt.httpUrl(), analytics.httpUrl(), "s1", false,
                new IntegrationProperties(null, null), null, true, "Иван");
    }

    @AfterEach
    void stop() {
        if (orchestrator != null) orchestrator.close();
        stt.close();
        analytics.close();
    }

    // ---------------------------------------------------------------- вспомогательные

    private static byte[] voiced() {
        return voiced(FRAME_BYTES);
    }

    private static byte[] voiced(int bytes) {
        byte[] b = new byte[bytes];
        for (int i = 0; i < bytes / 2; i++) {
            short s = (short) Math.round(6000 * Math.sin(2 * Math.PI * 220 * i / 16_000.0));
            b[2 * i] = (byte) (s & 0xff);
            b[2 * i + 1] = (byte) ((s >> 8) & 0xff);
        }
        return b;
    }

    private void feed(byte[] frame, int count) {
        for (int i = 0; i < count; i++) {
            orchestrator.submit(nextSample, frame);
            nextSample += frame.length / 2;
        }
    }

    /** Единственный live Vosk присылает слова с временными метками; второго локального ASR нет. */
    private void sendSystemWords() throws Exception {
        stt.awaitConnection(0, 3000).sendText(Json.write(Json.map("type", "final", "text", partialText,
                "words", List.of(Json.map("word", "джей", "start", .2, "end", .3),
                        Json.map("word", "ви", "start", .3, "end", .4),
                        Json.map("word", "эм", "start", .4, "end", .5),
                        Json.map("word", "это", "start", .5, "end", .6),
                        Json.map("word", "машина", "start", .6, "end", .7)))));
    }

    private void sendFromAnalytics(Map<String, Object> event) throws Exception {
        analytics.awaitConnection(0, 3000).sendText(Json.write(event));
    }

    /** Событие аналитики с очередным порядковым номером. */
    private void push(String type, Object... fields) throws Exception {
        Map<String, Object> event = new java.util.LinkedHashMap<>();
        event.put("type", type);
        event.put("sessionId", "s1");
        event.put("sequence", outSeq.getAndIncrement());
        for (int i = 0; i < fields.length; i += 2) event.put(String.valueOf(fields[i]), fields[i + 1]);
        sendFromAnalytics(event);
    }

    private JsonNode firstOfType(String type) {
        for (JsonNode n : received) if (type.equals(n.path("type").asText())) return n;
        return null;
    }

    private List<JsonNode> allOfType(String type) {
        List<JsonNode> out = new java.util.ArrayList<>();
        for (JsonNode n : received) if (type.equals(n.path("type").asText())) out.add(n);
        return out;
    }

    private void provideQuestion() throws Exception {
        assertTrue(await(() -> firstOfType("start") != null, 3000), "start не дошёл до аналитики");
        push("question", "graceMs", 0, "text", "Что такое JVM?", "followUp", false);
        assertTrue(await(() -> orchestrator.status().get("question") != null, 3000));
    }

    // ---------------------------------------------------------------- тесты

    @Test
    void expired_unknown_fragment_is_skipped_and_later_candidate_speech_keeps_flowing() throws Exception {
        try (var separateStt = new MiniWsServer(); var separateAnalytics = new MiniWsServer()) {
            var frames = new CopyOnWriteArrayList<JsonNode>();
            separateAnalytics.onText = (connection, text) -> {
                try { frames.add(Json.tree(text)); }
                catch (Exception error) { throw new IllegalStateException(error); }
            };
            try (var separate = new Orchestrator(dir.resolve("stalled"), separateStt.httpUrl(),
                    separateAnalytics.httpUrl(), "stalled", false,
                    new IntegrationProperties(null, null), null, false, "", true)) {
                var peer = separateAnalytics.awaitConnection(0, 3000);
                var sttPeer = separateStt.awaitConnection(0, 3000);
                peer.sendText(Json.write(Json.map("type", "question", "sessionId", "stalled",
                        "sequence", 1, "graceMs", 0, "text", "Вопрос")));
                assertTrue(await(() -> separate.status().get("question") != null, 3000));
                separate.questionAsked();
                for (int i = 0; i < 40; i++) {
                    separate.submitChannels(i * 800L, voiced(), new byte[FRAME_BYTES]);
                }
                assertTrue(await(() -> sttPeer.binaries.size() >= 40, 3000));
                sttPeer.sendText(Json.write(Json.map("type", "final", "text", "ответ кандидата голос интервьюера",
                        "words", List.of(Json.map("word", "неопределённое", "start", .2, "end", .4),
                                Json.map("word", "начало", "start", .7, "end", .8),
                                Json.map("word", "ответ", "start", 1.2, "end", 1.4),
                                Json.map("word", "кандидата", "start", 1.4, "end", 1.6)))));
                assertTrue(await(() -> !frames.isEmpty(), 3000));
                separate.onDiarization(List.of(), List.of(), 2.0, 16_000, false);
                assertEquals(List.of(), separate.status().get("omitted_audio_ranges"),
                        "время захвата не должно исчерпывать бюджет роли до накопления речи моделью");

                var confirmed = List.<Map<String, Object>>of(
                        Map.of("start", .64, "end", 2.0, "label", "Кандидат", "source_speaker_id", "1"));
                separate.onDiarization(confirmed, List.of(), 2.0, 32_000, false);
                assertFalse(frames.stream().anyMatch(frame -> frame.path("text").asText().contains("начало")),
                        "слова за неопределённым участком не обходят порядок аудио");
                for (int i = 40; i < 68; i++)
                    separate.submitChannels(i * 800L, new byte[FRAME_BYTES], new byte[FRAME_BYTES]);
                // Модель не успела подтвердить начальный 640-мс отрезок; следующий говорящий уже известен.
                separate.onDiarization(List.of(), List.of(), 3.4, 51_200, false);
                assertTrue(await(() -> frames.stream().anyMatch(frame -> "frame".equals(frame.path("type").asText())
                        && "SPEAKING".equals(frame.path("vadState").asText())), 3000),
                        "подтверждённая последующая речь не должна ждать конца интервью");
                assertTrue(await(() -> frames.stream().filter(frame -> "frame".equals(frame.path("type").asText()))
                        .anyMatch(frame -> frame.path("text").asText().contains("начало ответ кандидата")), 3000));
                separate.onDiarization(List.of(
                        Map.of("start", 0.0, "end", .64, "label", "Кандидат", "source_speaker_id", "1")),
                        List.of(), 3.4, 51_200, false);
                assertFalse(frames.stream().filter(frame -> "frame".equals(frame.path("type").asText()))
                        .anyMatch(frame -> frame.path("text").asText().contains("неопределённое")),
                        "речь из уже пропущенного неопределённого интервала не попадает в ответ кандидата");
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> timeline = (List<Map<String, Object>>) separate.status().get("timeline_words");
                assertEquals("omitted", timeline.get(0).get("role_status"),
                        "поздняя роль не должна возвращать пропущенный фрагмент кандидату");
                assertTrue(separate.status().get("omitted_audio_ranges") instanceof List<?> ranges && !ranges.isEmpty());
                assertNull(separate.status().get("bridge_error"), "тайм-аут роли не включает аварийный режим и не роняет интервью");
                assertNull(separate.status().get("diarization_fallback"),
                        "одна лишь задержка подтверждения роли не должна включать резерв системного звука");
                long previous = -1;
                for (JsonNode frame : frames) if ("frame".equals(frame.path("type").asText())
                        && frame.path("samples").asInt() > 0) {
                    long start = frame.path("audioStartSample").asLong();
                    assertTrue(start >= previous, "аудио не должно дублироваться или идти в обратном порядке");
                    previous = start;
                }
            }
        }
    }

    @Test
    void uncertain_live_role_does_not_change_the_original_two_channel_wav() throws Exception {
        try (var separateStt = new MiniWsServer(); var separateAnalytics = new MiniWsServer();
             var separate = new Orchestrator(dir.resolve("raw-audio"), separateStt.httpUrl(),
                     separateAnalytics.httpUrl(), "raw-audio", false,
                     new IntegrationProperties(null, null), null, false, "", true,
                     dir.resolve("spool"), true)) {
            byte[] system = voiced();
            byte[] microphone = new byte[FRAME_BYTES];
            for (int i = 0; i < microphone.length; i += 2) {
                microphone[i] = 0x34;
                microphone[i + 1] = 0x12;
            }
            separate.submitChannels(0, system, microphone);

            InterviewAudioSpool spool = (InterviewAudioSpool) ReflectionTestUtils.getField(separate, "audioSpool");
            assertNotNull(spool);
            spool.seal(FRAME_BYTES / 2L);
            Path wave = dir.resolve("raw-audio.wav");
            ArchiveWave.write(spool.path(), wave, spool.channels(), spool.samples());

            byte[] expectedPcm = new byte[system.length * 2];
            for (int i = 0, target = 0; i < system.length; i += 2, target += 4) {
                expectedPcm[target] = system[i];
                expectedPcm[target + 1] = system[i + 1];
                expectedPcm[target + 2] = microphone[i];
                expectedPcm[target + 3] = microphone[i + 1];
            }
            byte[] archive = java.nio.file.Files.readAllBytes(wave);
            assertEquals(44 + expectedPcm.length, archive.length);
            assertArrayEquals(expectedPcm, java.util.Arrays.copyOfRange(archive, 44, archive.length),
                    "live-фильтрация ролей не изменяет исходные синхронные каналы WAV");
        }
    }

    @Test
    void role_wait_expiry_marks_a_gap_without_using_unconfirmed_audio_as_vad_silence() throws Exception {
        try (var separateStt = new MiniWsServer(); var separateAnalytics = new MiniWsServer()) {
            var frames = new CopyOnWriteArrayList<JsonNode>();
            separateAnalytics.onText = (connection, text) -> {
                try { frames.add(Json.tree(text)); }
                catch (Exception error) { throw new IllegalStateException(error); }
            };
            try (var separate = new Orchestrator(dir.resolve("role-expiry"), separateStt.httpUrl(),
                    separateAnalytics.httpUrl(), "role-expiry", false,
                    new IntegrationProperties(null, null), null, false, "", true)) {
                var analyticsPeer = separateAnalytics.awaitConnection(0, 3000);
                analyticsPeer.sendText(Json.write(Json.map("type", "question", "sessionId", "role-expiry",
                        "sequence", 1, "graceMs", 0, "text", "Вопрос", "followUp", false)));
                assertTrue(await(() -> separate.status().get("question") != null, 3000));
                separate.questionAsked();
                var sttPeer = separateStt.awaitConnection(0, 3000);
                byte[] halfSecond = voiced(8000 * 2);
                for (int i = 0; i < 242; i++) {
                    separate.submitChannels(i * 8000L, halfSecond, new byte[halfSecond.length]);
                    if (i % 20 == 19) {
                        int expected = i + 1;
                        assertTrue(await(() -> sttPeer.binaries.size() >= expected, 3000));
                    }
                }

                assertFalse(frames.stream().anyMatch(frame -> "frame".equals(frame.path("type").asText())
                        && "SPEAKING".equals(frame.path("vadState").asText())));
                assertNull(separate.status().get("bridge_error"), "истечение буфера роли не завершает интервью ошибкой");
                @SuppressWarnings("unchecked")
                List<Map<String, Number>> omitted = (List<Map<String, Number>>) separate.status().get("omitted_audio_ranges");
                assertFalse(omitted.isEmpty(), "интервалы старше лимита фиксируются как пропуск live-анализа");
                assertTrue(omitted.get(0).get("start_sample").longValue() >= 0);
                assertTrue(omitted.get(0).get("end_sample").longValue() > omitted.get(0).get("start_sample").longValue());
            }
        }
    }

    @Test
    void fallback_sends_unlabelled_system_speech_to_analytics() throws Exception {
        try (var separateStt = new MiniWsServer(); var separateAnalytics = new MiniWsServer()) {
            var frames = new CopyOnWriteArrayList<JsonNode>();
            separateAnalytics.onText = (connection, text) -> {
                try { frames.add(Json.tree(text)); }
                catch (Exception error) { throw new IllegalStateException(error); }
            };
            try (var separate = new Orchestrator(dir.resolve("fallback"), separateStt.httpUrl(),
                    separateAnalytics.httpUrl(), "fallback", false,
                    new IntegrationProperties(null, null), null, false, "", true)) {
                var analyticsPeer = separateAnalytics.awaitConnection(0, 3000);
                analyticsPeer.sendText(Json.write(Json.map("type", "question", "sessionId", "fallback",
                        "sequence", 1, "graceMs", 0, "text", "Вопрос", "followUp", false)));
                assertTrue(await(() -> separate.status().get("question") != null, 3000));
                separate.questionAsked();
                separate.enableDiarizationFallback("queue_overflow", 0);
                for (int i = 0; i < 20; i++)
                    separate.submitChannels(i * 800L, voiced(), new byte[FRAME_BYTES]);
                separateStt.awaitConnection(0, 3000).sendText(Json.write(Json.map(
                        "type", "final", "text", "ответ кандидата",
                        "words", List.of(Json.map("word", "ответ", "start", .2, "end", .3),
                                Json.map("word", "кандидата", "start", .3, "end", .4)))));
                assertTrue(await(() -> frames.stream().anyMatch(frame ->
                        "frame".equals(frame.path("type").asText())
                        && frame.path("text").asText().contains("ответ кандидата")), 3000),
                        "распознанный системный звук должен дойти до аналитики");
                assertTrue(String.valueOf(separate.status().get("candidate_warning")).contains("другие голоса"));
            }
        }
    }

    @Test
    void late_diarization_after_overflow_preserves_roles_before_the_fallback_boundary() throws Exception {
        try (var separateStt = new MiniWsServer(); var separateAnalytics = new MiniWsServer()) {
            try (var separate = new Orchestrator(dir.resolve("fallback-late-role"), separateStt.httpUrl(),
                    separateAnalytics.httpUrl(), "fallback-late-role", false,
                    new IntegrationProperties(null, null), null, false, "", true)) {
                var analyticsPeer = separateAnalytics.awaitConnection(0, 3000);
                analyticsPeer.sendText(Json.write(Json.map("type", "question", "sessionId", "fallback-late-role",
                        "sequence", 1, "graceMs", 0, "text", "Вопрос", "followUp", false)));
                assertTrue(await(() -> separate.status().get("question") != null, 3000));
                separate.questionAsked();
                // Эта подтверждённая роль получена до переполнения; последующий отказ не должен стирать её.
                separate.onDiarization(List.of(Map.of("start", 0.0, "end", 0.5,
                        "label", "Кандидат", "source_speaker_id", "candidate")), List.of(), 0.5, 8_000, false);
                var sttPeer = separateStt.awaitConnection(0, 3000);
                for (int i = 0; i < 20; i++) separate.submitChannels(i * 800L, voiced(), new byte[FRAME_BYTES]);
                sttPeer.sendText(Json.write(Json.map("type", "final", "text", "ответ кандидат резерв",
                        "words", List.of(Json.map("word", "кандидат", "start", .2, "end", .3),
                                Json.map("word", "резерв", "start", .7, "end", .8)))));
                assertTrue(await(() -> ((List<?>) separate.status().get("timeline_words")).size() == 2, 3000));

                separate.enableDiarizationFallback("queue_overflow", 8_000);
                // Модель успевает опубликовать результат для уже принятого блока после перехода.
                separate.onDiarization(List.of(
                        Map.of("start", 0.0, "end", 1.0, "label", "Кандидат", "source_speaker_id", "candidate"),
                        Map.of("start", 0.5, "end", 1.0, "label", "Интервьюер 1", "source_speaker_id", "interviewer")),
                        List.of(), 1.0, 16_000, false);

                @SuppressWarnings("unchecked")
                List<Map<String, Object>> words = (List<Map<String, Object>>) separate.status().get("timeline_words");
                assertEquals("confirmed", words.get(0).get("role_status"));
                assertEquals("Кандидат", words.get(0).get("role"), words.get(0).toString());
                assertEquals("fallback", words.get(1).get("role_status"));
                assertEquals("Кандидат", words.get(1).get("role"));
            }
        }
    }

    @Test
    void separate_channels_open_only_one_live_stt_connection_and_send_system_audio() throws Exception {
        try (var separateStt = new MiniWsServer(); var separateAnalytics = new MiniWsServer()) {
            try (var separate = new Orchestrator(dir.resolve("separate"), separateStt.httpUrl(),
                    separateAnalytics.httpUrl(), "separate", false,
                    new IntegrationProperties(null, null), null, false, "", true)) {
                byte[] system = {1, 2, 3, 4};
                byte[] microphone = {11, 12, 13, 14};
                separate.submitChannels(0, system, microphone);
                var connection = separateStt.awaitConnection(0, 3000);
                assertTrue(await(() -> !connection.binaries.isEmpty(), 3000));
                assertArrayEquals(system, connection.binaries.get(0));
                assertEquals(1, separateStt.connections.size(), "микрофон не открывает соединение с Vosk");
            }
        }
    }

    @Test
    void writes_question_and_ready_events_to_session_journal() throws Exception {
        assertTrue(await(() -> firstOfType("start") != null, 3000));
        push("question", "questionId", "Q1", "graceMs", 0, "text", "Что такое JVM?", "followUp", false);
        assertTrue(await(() -> orchestrator.status().get("question") != null, 3000));
        orchestrator.questionAsked();
        assertTrue(await(() -> firstOfType("ready") != null, 3000));
        orchestrator.questionAsked();
        orchestrator.close();
        var lines = java.nio.file.Files.readAllLines(dir.resolve("interview-events.jsonl"));
        assertEquals(2, lines.size());
        var q = Json.MAPPER.readTree(lines.get(0));
        var ready = Json.MAPPER.readTree(lines.get(1));
        assertEquals("question_issued", q.path("type").asText());
        assertEquals("Q1", q.path("questionId").asText());
        assertEquals("ready", ready.path("type").asText());
        assertEquals("Q1", ready.path("questionId").asText());
        assertEquals("Что такое JVM?", ready.path("questionText").asText());
        assertEquals(q.path("eventSequence").asLong() + 1, ready.path("eventSequence").asLong());
        assertEquals(1, ready.path("attemptId").asInt());
        assertEquals(1, ready.path("eventSequence").asInt());
    }

    @Test
    void journal_ignores_repeated_confirmation_but_keeps_distinct_identical_questions() throws Exception {
        assertTrue(await(() -> firstOfType("start") != null, 3000));
        push("question", "questionId", "Q1", "graceMs", 0, "text", "Одинаковый вопрос", "followUp", false);
        assertTrue(await(() -> orchestrator.status().get("question") != null, 3000));
        orchestrator.questionAsked();
        orchestrator.questionAsked(); // Повтор после потери ответа HTTP не создаёт второе предъявление.
        push("question", "questionId", "Q1", "graceMs", 0, "text", "Одинаковый вопрос", "followUp", false);
        assertTrue(await(() -> ((Number) ((Map<?, ?>) orchestrator.status().get("question")).get("sequence")).longValue() == 2, 3000));
        orchestrator.questionAsked();
        orchestrator.close();
        var ready = new java.util.ArrayList<JsonNode>();
        for (String line : java.nio.file.Files.readAllLines(dir.resolve("interview-events.jsonl"))) {
            JsonNode event = Json.tree(line);
            if ("ready".equals(event.path("type").asText())) ready.add(event);
        }
        assertEquals(2, ready.size());
        assertEquals(ready.get(0).path("questionText").asText(), ready.get(1).path("questionText").asText());
        assertNotEquals(ready.get(0).path("questionSequence").asLong(), ready.get(1).path("questionSequence").asLong());
        assertNotEquals(ready.get(0).path("attemptId").asLong(), ready.get(1).path("attemptId").asLong());
    }

    @Test
    void scenario_reference_is_journaled_without_exposing_it_in_status() throws Exception {
        assertTrue(await(() -> firstOfType("start") != null, 3000));
        push("scenario_rubric", "criteria", Map.of("completeness", Map.of("instructions", "критерий")));
        push("scenario_question", "questionId", "Q1", "reference", "эталон-секрет", "text", "Вопрос");
        push("question", "questionId", "Q1", "text", "Вопрос", "graceMs", 0);
        assertTrue(await(() -> orchestrator.status().get("question") != null, 3000));
        assertFalse(Json.write(orchestrator.status()).contains("эталон-секрет"));
        orchestrator.close();
        String journal = java.nio.file.Files.readString(dir.resolve("interview-events.jsonl"));
        assertTrue(journal.contains("эталон-секрет"));
        assertTrue(journal.contains("scenario_question"));
        assertTrue(journal.contains("scenario_rubric"));
        assertTrue(journal.contains("критерий"));
    }

    @Test
    void connects_to_both_services_and_announces_the_session() throws Exception {
        assertTrue(await(() -> firstOfType("start") != null, 3000));
        JsonNode start = firstOfType("start");
        assertEquals("s1", start.path("sessionId").asText());
        assertEquals(0, start.path("sequence").asInt());
        assertEquals("Иван", start.path("candidate").asText());
        assertTrue(start.path("testMode").asBoolean());
        assertEquals(1, stt.connections.size());
        assertEquals("/ws/stt", stt.connections.get(0).path);
        assertEquals("/ws/interview-events", analytics.connections.get(0).path);
        assertEquals(System.getenv("INTERVIEW_EVENTS_TOKEN"), analytics.connections.get(0).headers.get("X-Internal-Token"),
                "внутренний токен должен уходить в заголовке рукопожатия");
    }

    @Test
    void candidate_audio_becomes_ordered_frame_events_and_the_end_of_answer_is_forwarded_promptly() throws Exception {
        provideQuestion();
        orchestrator.questionAsked();
        assertTrue(await(() -> firstOfType("ready") != null, 3000));
        JsonNode ready = firstOfType("ready");
        assertEquals(1, ready.path("attemptId").asInt());
        assertEquals(1, ready.path("sequence").asInt());

        feed(new byte[FRAME_BYTES], 4);                      // 200 мс тишины
        sendSystemWords();
        assertTrue(await(() -> partialText.equals(orchestrator.status().get("mixed_transcript")), 3000),
                "тестовые слова Vosk должны попасть в общую временную шкалу до подачи речи");
        feed(voiced(), 30);                                  // 1,5 с речи
        long silenceStart = System.nanoTime();
        feed(new byte[FRAME_BYTES], 12);                     // 600 мс тишины → мягкий конец на 450 мс

        assertTrue(await(() -> allOfType("frame").stream().anyMatch(f -> "ENDPOINT".equals(f.path("vadState").asText())), 3000),
                "мягкий конец ответа не дошёл до аналитики");
        double toEndpointMs = (System.nanoTime() - silenceStart) / 1e6;
        assertTrue(toEndpointMs < 1500, "конвейер STT→аналитика не должен задерживать конец ответа: " + toEndpointMs + " мс");

        List<JsonNode> frames = allOfType("frame");
        long previous = 0;
        for (JsonNode f : received) {
            long seq = f.path("sequence").asLong();
            if (f.path("type").asText().equals("start")) continue;
            assertEquals(previous + 1, seq, "порядковые номера событий идут без пропусков");
            previous = seq;
            assertEquals(1, f.path("attemptId").asInt());
        }
        JsonNode endpoint = frames.stream().filter(f -> "ENDPOINT".equals(f.path("vadState").asText())).findFirst().orElseThrow();
        assertTrue(endpoint.path("silenceMs").asLong() >= 450);
        assertEquals("snapshot", endpoint.path("asrType").asText(), "текст берётся из общего Vosk без второго распознавания");
        assertTrue(endpoint.path("text").asText().contains("джей"));
        assertEquals(800, endpoint.path("samples").asInt());
        assertTrue(frames.stream().anyMatch(f -> "SPEAKING".equals(f.path("vadState").asText())));
        verifyNoInteractions(factory);                       // второго локального Vosk больше нет
    }

    @Test
    void question_waits_for_matching_audio_grace_confirmation() throws Exception {
        provideQuestion();
        orchestrator.questionAsked();
        push("decision", "answerId", 1, "attemptId", 1, "action", "NEXT_QUESTION", "audioSample", 0);
        push("question", "questionId", "Q2", "text", "Второй вопрос", "graceMs", 1000);
        assertTrue(await(() -> Boolean.TRUE.equals(orchestrator.status().get("question_pending")), 3000));
        assertThrows(IllegalStateException.class, () -> orchestrator.questionAsked());
        assertThrows(IllegalStateException.class, () -> orchestrator.questionSkipped());
        push("grace_complete", "answerId", 99);
        assertTrue(await(() -> ((Map<?, ?>) orchestrator.status().get("question")).get("text").equals("Что такое JVM?"), 3000));
        push("grace_complete", "answerId", 1);
        assertTrue(await(() -> Boolean.FALSE.equals(orchestrator.status().get("question_pending"))
                && ((Map<?, ?>) orchestrator.status().get("question")).get("text").equals("Второй вопрос"), 3000));
    }

    @Test
    void retracted_pending_question_cannot_be_unlocked_by_late_confirmation() throws Exception {
        provideQuestion();
        orchestrator.questionAsked();
        push("decision", "answerId", 1, "attemptId", 1, "action", "NEXT_QUESTION", "audioSample", 0);
        push("question", "questionId", "Q2", "text", "Второй вопрос", "graceMs", 1000);
        push("retract", "reason", "speech_resumed",
                "question", Map.of("text", "Что такое JVM?", "followUp", false));
        assertTrue(await(() -> Boolean.TRUE.equals(orchestrator.status().get("decision_retracted")), 3000));
        push("grace_complete", "answerId", 1);
        push("decision", "answerId", 2, "attemptId", 1, "action", "NEXT_QUESTION", "audioSample", 0);
        assertTrue(await(() -> Boolean.TRUE.equals(orchestrator.status().get("question_pending")), 3000));
        assertEquals("Что такое JVM?", ((Map<?, ?>) orchestrator.status().get("question")).get("text"));
        assertEquals(true, orchestrator.status().get("decision_retracted"));
    }

    @Test
    void decision_and_retract_from_analytics_are_reflected_in_the_status() throws Exception {
        provideQuestion();
        orchestrator.questionAsked();
        feed(voiced(), 20);
        push("decision", "answerId", 1, "attemptId", 1, "action", "ASK_FOLLOW_UP", "reason", "needs_detail",
                "audioSample", nextSample);
        assertTrue(await(() -> orchestrator.status().get("decision") != null, 3000));
        Map<?, ?> decision = (Map<?, ?>) orchestrator.status().get("decision");
        assertEquals("ASK_FOLLOW_UP", decision.get("action"));
        assertNotNull(decision.get("event_id"));
        assertEquals(false, orchestrator.status().get("decision_retracted"));

        push("retract", "reason", "speech_resumed", "question", Map.of("text", "Что такое JVM?", "followUp", false));
        assertTrue(await(() -> orchestrator.status().get("decision") == null, 3000));
        assertEquals(true, orchestrator.status().get("decision_retracted"));
        Map<?, ?> question = (Map<?, ?>) orchestrator.status().get("question");
        assertEquals("Что такое JVM?", question.get("text"));
    }

    @Test
    void events_with_a_foreign_session_or_a_broken_sequence_are_rejected() throws Exception {
        provideQuestion();
        sendFromAnalytics(Json.map("type", "decision", "sessionId", "ЧУЖОЙ", "sequence", 2, "answerId", 1));
        assertTrue(await(() -> orchestrator.status().get("bridge_error") != null, 3000));
        assertEquals("Analytics прислал событие с чужим sessionId.", orchestrator.status().get("bridge_error"));
        assertNull(orchestrator.status().get("decision"));

        sendFromAnalytics(Json.map("type", "decision", "sessionId", "s1", "sequence", 9, "answerId", 1));
        assertTrue(await(() -> "Нарушен порядок событий analytics-service.".equals(orchestrator.status().get("bridge_error")), 3000));
        assertNull(orchestrator.status().get("decision"), "решение вне очереди применять нельзя");
    }

    @Test
    void question_and_skip_and_tts_signals_are_forwarded() throws Exception {
        assertThrows(IllegalStateException.class, () -> orchestrator.questionAsked(), "вопроса ещё нет");
        provideQuestion();
        orchestrator.questionAsked();
        assertTrue(await(() -> firstOfType("ready") != null, 3000));

        feed(new byte[FRAME_BYTES], 4);
        orchestrator.ttsEvent("start", "Что такое JVM?", "v", "ru");
        orchestrator.ttsEvent("bogus", "x", "v", "ru");
        orchestrator.ttsEvent("finish", "Что такое JVM?", "v", "ru");
        assertTrue(await(() -> firstOfType("tts_end") != null, 3000));
        assertEquals(1, allOfType("tts_end").size(), "только finish превращается в tts_end");
        assertEquals(200, firstOfType("tts_end").path("afterMs").asLong());

        orchestrator.questionSkipped();
        assertTrue(await(() -> firstOfType("skip") != null, 3000));
    }

    @Test
    void audio_must_be_contiguous_and_is_ignored_after_close() {
        feed(voiced(), 2);
        assertThrows(IllegalStateException.class, () -> orchestrator.submit(nextSample + 5, voiced()),
                "пропуск в шкале сэмплов — потеря аудио, молча проглатывать нельзя");
        orchestrator.close();
        assertDoesNotThrow(() -> orchestrator.submit(0, voiced()));
        assertDoesNotThrow(() -> orchestrator.close());
    }

    @Test
    void finishing_flushes_the_recognizer_and_closes_the_stt_stream() throws Exception {
        provideQuestion();
        orchestrator.questionAsked();
        sendSystemWords();
        feed(voiced(), 10);
        orchestrator.finish(0.5, List.of());
        orchestrator.finish(0.5, List.of());                 // повторный вызов безопасен
        assertTrue(stt.connections.get(0).texts.contains("eof"));
        assertNotNull(firstOfType("stop"));
        assertNull(orchestrator.status().get("bridge_error"));
        assertEquals(Map.of("total", 1), orchestrator.status().get("report"));
        assertEquals(Map.of("file", "r.xlsx", "url", "/r.xlsx"), orchestrator.status().get("excel"),
                "наружу отдаются только имя файла и ссылка, но не локальный путь");
    }

    @Test
    void audio_is_mirrored_to_the_vosk_stream() throws Exception {
        feed(voiced(), 3);
        assertTrue(await(() -> stt.connections.get(0).binaries.size() >= 3, 3000));
        assertEquals(FRAME_BYTES, stt.connections.get(0).binaries.get(0).length);
        assertEquals(3 * FRAME_BYTES / 2 / 16_000.0, (Double) orchestrator.status().get("audio_seconds"), 1e-9);
    }

    @Test
    void connection_failure_is_reported_with_a_clear_message() {
        var e = assertThrows(IllegalStateException.class, () -> new Orchestrator(dir.resolve("x"),
                "http://127.0.0.1:1", analytics.httpUrl(), "s2", false, new IntegrationProperties(null, null), null, true));
        assertTrue(e.getMessage().contains("Не удалось подключиться к stt-service"));
    }

    @Test
    void analytics_connection_drop_is_surfaced_as_a_bridge_error() throws Exception {
        assertTrue(await(() -> !analytics.connections.isEmpty(), 3000));
        analytics.connections.get(0).drop();
        assertTrue(await(() -> orchestrator.status().get("bridge_error") != null, 5000));
        assertTrue(String.valueOf(orchestrator.status().get("bridge_error")).contains("аналитики"));
    }

    @Test
    void integration_properties_define_the_detector_thresholds() {
        var detector = new IntegrationProperties(300, 5000).newDetector();
        assertNotNull(detector);
        var defaults = new IntegrationProperties(null, null);
        assertEquals(450, defaults.endSilenceMs());
        assertEquals(15_000, defaults.noSpeechTimeoutMs());
    }

    @Test
    void finish_reports_a_failure_when_stop_cannot_be_delivered() throws Exception {
        autoReport = false;
        assertTrue(await(() -> !analytics.connections.isEmpty(), 3000));
        analytics.connections.get(0).drop();
        await(() -> orchestrator.status().get("bridge_error") != null, 5000);
        orchestrator.finish(0.1, List.of());
        assertNotNull(orchestrator.status().get("bridge_error"));
    }

    @Test
    void analytics_status_events_update_the_whisper_state_and_errors() throws Exception {
        provideQuestion();
        push("service_status", "whisper", "configured");
        assertTrue(await(() -> "готов".equals(orchestrator.status().get("whisper_state")), 3000));
        push("service_status", "whisper", "disabled");
        assertTrue(await(() -> "выключен".equals(orchestrator.status().get("whisper_state")), 3000));
        push("whisper_error", "message", "модель недоступна");
        assertTrue(await(() -> "ошибка: модель недоступна".equals(orchestrator.status().get("whisper_state")), 3000));
        push("finalizing", "message", "…");
        assertTrue(await(() -> "обработка".equals(orchestrator.status().get("whisper_state")), 3000));
        push("error", "message", "аналитика упала");
        assertTrue(await(() -> "аналитика упала".equals(orchestrator.status().get("bridge_error")), 3000));
    }

    @Test
    void preview_from_analytics_is_shown_only_for_candidate_speech_and_dropped_after_the_decision() throws Exception {
        provideQuestion();
        orchestrator.questionAsked();
        feed(voiced(), 20);
        push("preview", "requestId", "peek-1", "action", "ASK_FOLLOW_UP", "computeMs", 4.2);
        // в тестовом режиме роль «Кандидат» подтверждается только после появления текста распознавания
        await(() -> orchestrator.status().get("preview") != null, 1500);
        push("preview_retract", "reason", "updated");
        assertTrue(await(() -> orchestrator.status().get("preview") == null, 3000));
        push("decision", "answerId", 1, "attemptId", 1, "action", "NEXT_QUESTION", "audioSample", nextSample);
        assertTrue(await(() -> orchestrator.status().get("decision") != null, 3000));
        assertNull(orchestrator.status().get("preview"));
    }

    @Test
    void decision_measures_the_delay_between_the_end_of_speech_and_its_arrival() throws Exception {
        provideQuestion();
        orchestrator.questionAsked();
        feed(voiced(), 20);
        feed(new byte[FRAME_BYTES], 10);
        push("decision", "answerId", 1, "attemptId", 1, "action", "NEXT_QUESTION", "audioSample", nextSample);
        assertTrue(await(() -> orchestrator.status().get("decision") != null, 3000));
        Map<?, ?> decision = (Map<?, ?>) orchestrator.status().get("decision");
        assertEquals(nextSample / 16_000.0, ((Number) decision.get("answer_end_s")).doubleValue(), 0.002);
        assertNotNull(decision.get("end_to_decision_ms"));
    }
}
