package ru.sttplatform.stt.transcript;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.sttplatform.gateway.config.GatewayProperties;
import ru.sttplatform.gateway.session.SessionManager;
import static org.mockito.Mockito.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.*;

class TranscriptStoreTest {
    @TempDir Path root;

    private Map<String, Object> word(double start, double end, String role, String text, String status) {
        return Map.of("start", start, "end", end, "role", role, "word", text,
                "status", status, "source", "system", "word_id", text);
    }

    @Test void publishesOnlyFinalWordsWithRolesTimingAndZipAndSurvivesRestart() throws Exception {
        var store = new TranscriptStore(new GatewayProperties(null, null, root.toString()));
        String id = UUID.randomUUID().toString();
        Path session = Files.createDirectory(root.resolve("run"));
        assertNull(store.find(id, "transcript.md"));
        store.publish(session, id, List.of(
                word(4, 4.5, "Кандидат", "ответ", "final"),
                word(0, 1, "Интервьюер 2", "привет", "final"),
                word(1, 1.1, "Интервьюер 2", "!", "final"),
                word(2, 3, "Не определено", "слово", "final"),
                word(4, 4.5, "Кандидат", "устаревший", "replaced_by_whisper"),
                word(5, 5.1, "Кандидат", "частично", "preliminary"),
                word(7, 7.5, "Кандидат", "ещё", "final")));
        var restored = new TranscriptStore(new GatewayProperties(null, null, root.toString()));
        String plain = Files.readString(restored.find(id, "transcript.md"));
        assertEquals("Интервьюер 2: привет!\nНе определено: слово\nКандидат: ответ\nКандидат: ещё\n", plain);
        String timed = Files.readString(restored.find(id, "transcript-timed.md"));
        assertTrue(timed.contains("[00:00:00.000–00:00:01.100] Интервьюер 2: привет!"));
        assertNull(restored.find(UUID.randomUUID().toString(), "transcript.md"));
        assertNull(restored.find(id, "../ready.json"));
        try (var zip = new ZipInputStream(Files.newInputStream(restored.find(id, "transcripts.zip")), StandardCharsets.UTF_8)) {
            assertEquals("transcript.md", zip.getNextEntry().getName());
            assertEquals(plain, new String(zip.readAllBytes(), StandardCharsets.UTF_8));
            assertEquals("transcript-timed.md", zip.getNextEntry().getName());
            assertEquals(timed, new String(zip.readAllBytes(), StandardCharsets.UTF_8));
            assertNull(zip.getNextEntry());
        }
        store.publish(session, id, List.of());
        assertEquals(plain, Files.readString(restored.find(id, "transcript.md")));
    }

    private Map<String, Object> whisperWord(double start, String text) {
        var row = new java.util.HashMap<>(word(start, start + .25, "Кандидат", text, "final"));
        row.put("model", "whisper");
        return row;
    }

    @Test void formatsOnlyUnpunctuatedRussianWhisperTurnsWithoutChangingWordsOrTimes() throws Exception {
        var store = new TranscriptStore(new GatewayProperties(null, null, root.toString()));
        String id = UUID.randomUUID().toString();
        Path session = Files.createDirectory(root.resolve("whisper-style"));
        var first = whisperWord(1, "это");
        store.publish(session, id, List.of(first, whisperWord(1.4, "HTTP"),
                whisperWord(4, "как, например?"), whisperWord(7, "да…"), whisperWord(10, "пауза —"),
                whisperWord(13, "Java"), whisperWord(16, "слово,"),
                whisperWord(19, "да"), word(19.4, 19.65, "Кандидат", "резерв", "final"),
                whisperWord(22, "вопрос"), whisperWord(22.4, "?"),
                whisperWord(25, "ещё;"), whisperWord(28, "пример (")));
        String plain = Files.readString(store.find(id, "transcript.md"));
        assertEquals("""
                Кандидат: Это HTTP.
                Кандидат: как, например?
                Кандидат: да…
                Кандидат: пауза —
                Кандидат: Java
                Кандидат: слово,
                Кандидат: да резерв
                Кандидат: вопрос?
                Кандидат: ещё;
                Кандидат: пример (
                """, plain);
        assertTrue(Files.readString(store.find(id, "transcript-timed.md"))
                .contains("[00:00:01.000–00:00:01.650] Кандидат: Это HTTP."));
        assertEquals("это", first.get("word"));
    }

    @Test void invalidWordDoesNotPublishMarker() throws Exception {
        var store = new TranscriptStore(new GatewayProperties(null, null, root.toString()));
        String id = UUID.randomUUID().toString();
        Path session = Files.createDirectory(root.resolve("run"));
        assertThrows(java.io.IOException.class, () -> store.publish(session, id,
                List.of(word(2, 1, "Кандидат", "ошибка", "final"))));
        assertNull(store.find(id, "transcripts.zip"));
    }

    @Test void endpointIsUnavailableUntilSessionFinishes() throws Exception {
        var store = new TranscriptStore(new GatewayProperties(null, null, root.toString()));
        String id = UUID.randomUUID().toString();
        Path session = Files.createDirectory(root.resolve("run"));
        store.publish(session, id, List.of());
        SessionManager sessions = mock(SessionManager.class);
        var controller = new TranscriptController(store, sessions);
        assertEquals(404, controller.get(id, "transcripts.zip").getStatusCode().value());
        when(sessions.transcriptAccessible(id)).thenReturn(true);
        assertEquals(200, controller.get(id, "transcripts.zip").getStatusCode().value());
        assertEquals(200, controller.get(id, "transcript-timed.md").getStatusCode().value());
        assertEquals(404, controller.get(id, "../ready.json").getStatusCode().value());
    }

    @Test void emptyInterviewProducesTwoEmptyFiles() throws Exception {
        var store = new TranscriptStore(new GatewayProperties(null, null, root.toString()));
        String id = UUID.randomUUID().toString();
        Path session = Files.createDirectory(root.resolve("run"));
        store.publish(session, id, List.of());
        assertEquals("", Files.readString(store.find(id, "transcript.md")));
    }

    @Test void overlappingSpeakersRemainReadableTurns() throws Exception {
        var store = new TranscriptStore(new GatewayProperties(null, null, root.toString()));
        String id = UUID.randomUUID().toString();
        Path session = Files.createDirectory(root.resolve("overlap"));
        store.publish(session, id, List.of(
                word(1.0, 1.3, "Кандидат", "длинный", "final"),
                word(1.1, 1.2, "Интервьюер 1", "ага", "final"),
                word(1.3, 1.6, "Кандидат", "ответ", "final")));
        assertEquals("Кандидат: длинный ответ\nИнтервьюер 1: ага\n",
                Files.readString(store.find(id, "transcript.md")));
    }

    @Test void sequentialRoleChangeStillStartsNewTurnWithoutLongPause() throws Exception {
        var store = new TranscriptStore(new GatewayProperties(null, null, root.toString()));
        String id = UUID.randomUUID().toString();
        Path session = Files.createDirectory(root.resolve("handoff"));
        store.publish(session, id, List.of(
                word(1.0, 1.2, "Кандидат", "первый", "final"),
                word(1.3, 1.5, "Интервьюер 1", "вопрос", "final"),
                word(1.6, 1.8, "Кандидат", "второй", "final")));
        assertEquals("Кандидат: первый\nИнтервьюер 1: вопрос\nКандидат: второй\n",
                Files.readString(store.find(id, "transcript.md")));
    }

    @Test void interleavedWordsFromOverlappingTurnsStayInTwoLines() throws Exception {
        var store = new TranscriptStore(new GatewayProperties(null, null, root.toString()));
        String id = UUID.randomUUID().toString();
        Path session = Files.createDirectory(root.resolve("interleaved"));
        store.publish(session, id, List.of(
                word(1.0, 1.1, "Кандидат", "первое", "final"),
                word(1.05, 1.15, "Интервьюер 1", "раз", "final"),
                word(1.2, 1.3, "Кандидат", "второе", "final"),
                word(1.35, 1.4, "Интервьюер 1", "два", "final"),
                word(1.45, 1.55, "Кандидат", "третье", "final"),
                word(1.6, 1.7, "Интервьюер 1", "три", "final")));
        assertEquals("Кандидат: первое второе третье\nИнтервьюер 1: раз два три\n",
                Files.readString(store.find(id, "transcript.md")));
    }
}
