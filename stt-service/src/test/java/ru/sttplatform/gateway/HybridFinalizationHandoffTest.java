package ru.sttplatform.gateway;

import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import ru.sttplatform.common.archive.ArchiveQueue;
import ru.sttplatform.common.json.Json;
import ru.sttplatform.gateway.session.Orchestrator;
import ru.sttplatform.stt.integration.IntegrationProperties;
import ru.sttplatform.stt.nemotron.NemotronAsrClient;
import ru.sttplatform.testsupport.MiniWsServer;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static ru.sttplatform.testsupport.MiniWsServer.await;

class HybridFinalizationHandoffTest {
    @ParameterizedTest
    @CsvSource({"hybrid,ack,true", "hybrid,short,false", "hybrid,close,false", "hybrid,restart,false", "full,ack,true"})
    void freezesFinalWordsAndEofCoverageBeforeEnqueuing(String mode, String transport, boolean trusted,
                                                       @TempDir Path temp) throws Exception {
        try (var stt = new MiniWsServer(); var analytics = new MiniWsServer()) {
            String id = UUID.randomUUID().toString();
            stt.onText = (connection, text) -> {
                if (!"eof".equals(text)) return;
                try {
                    if (!"close".equals(transport)) {
                    // There is no trailing silence; the last word only arrives during the final commit.
                    connection.sendText(Json.write(Json.map("type", "final", "text", "последнее",
                            "words", List.of(Json.map("word", "последнее", "start", 0.8, "end", 1.0)))));
                    connection.sendText(Json.write(Json.map("type", "final", "text", "", "words", List.of(),
                            "eofAcknowledgedSamples", "short".equals(transport) ? 15_000 : 16_000)));
                }
                    connection.close();
                } catch (java.io.IOException error) { throw new IllegalStateException(error); }
            };
            analytics.onText = (connection, text) -> {
                try {
                    var event = Json.tree(text);
                    if ("prepare_final".equals(event.path("type").asText()))
                        connection.sendText(Json.write(Json.map("type", "finalization_ready", "sessionId", id,
                                "sequence", 1, "attemptId", 0, "audioSample", 16_000)));
                } catch (Exception error) { throw new IllegalStateException(error); }
            };
            var archive = mock(ArchiveQueue.class);
            var asr = mock(NemotronAsrClient.class);
            Path out = temp.resolve("out");
            try (var orchestrator = new Orchestrator(out, stt.httpUrl(), analytics.httpUrl(), id, true,
                    new IntegrationProperties(null, null), asr, false, "", true, temp.resolve("spool"), true, mode)) {
                orchestrator.setArchiveQueue(archive);
                orchestrator.setBackgroundFinalization(true);
                var stream = stt.awaitConnection(0, 3_000);
                byte[] system = new byte[16_000], mic = new byte[16_000];
                Arrays.fill(system, (byte) 7);
                Arrays.fill(mic, (byte) 9);
                orchestrator.submitChannels(0, system, mic);
                if ("restart".equals(transport)) {
                    stream.sendText(Json.write(Json.map("type", "error", "message", "Перезапуск ASR")));
                    stream.close();
                    assertTrue(await(() -> Boolean.TRUE.equals(orchestrator.status().get("system_live_degraded")), 3_000));
                }
                orchestrator.submitChannels(8_000, system, mic);
                orchestrator.finish(1, List.of());
                assertTrue(orchestrator.finalizationQueued());
                verify(archive).enqueueFinalization(UUID.fromString(id));
                verifyNoInteractions(asr);
                var input = Json.tree(Files.readString(out.resolve("archive-inputs.json")));
                assertEquals(mode, input.path("transcriptionMode").asText());
                assertEquals(trusted, input.path("systemLiveCoverage").path("complete").asBoolean());
                if (trusted) {
                    assertEquals(16_000, input.path("systemLiveCoverage").path("acknowledgedSamples").asLong());
                    assertEquals("последнее", input.path("words").get(0).path("word").asText());
                    assertEquals("Не определено", input.path("words").get(0).path("role").asText());
                }
                try (var wave = javax.sound.sampled.AudioSystem.getAudioInputStream(out.resolve("archive-audio.wav").toFile())) {
                    assertEquals(2, wave.getFormat().getChannels());
                    assertEquals(16_000, wave.getFrameLength());
                    var all = wave.readAllBytes();
                    assertEquals(64_000, all.length);
                    for (int i = 0; i < all.length; i += 4) {
                        if (all[i] != 7 || all[i + 1] != 7 || all[i + 2] != 9 || all[i + 3] != 9)
                            fail("Damaged PCM frame " + i / 4);
                    }
                }
            }
        }
    }
}
