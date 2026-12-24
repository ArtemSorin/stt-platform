package ru.sttplatform.finalization;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.sttplatform.common.json.Json;
import ru.sttplatform.stt.transcript.ArchiveWave;
import ru.sttplatform.stt.nemotron.NemotronAsrClient;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class FinalizationTranscriberTest {
    @TempDir Path directory;

    @Test
    void restoresMonoAnswerAndRequiresCompleteJournal() throws Exception {
        String id = java.util.UUID.randomUUID().toString();
        Path pcm = directory.resolve("source.pcm"), wave = directory.resolve("source.wav"), journal = directory.resolve("events.jsonl");
        Files.write(pcm, new byte[32000]);
        ArchiveWave.write(pcm, wave, 1, 16000);
        String prefix = "{\"sessionId\":\"" + id + "\",\"eventSequence\":0,\"audioSample\":0,\"attemptId\":1,\"type\":\"ready\",\"questionId\":\"Q1\",\"questionText\":\"Вопрос сессии\",\"questionSequence\":8}\n"
                + "{\"sessionId\":\"" + id + "\",\"eventSequence\":1,\"audioSample\":16000,\"attemptId\":1,\"type\":\"decision\",\"questionId\":\"Q1\",\"answerId\":1}\n";
        Files.writeString(journal, prefix + "{\"sessionId\":\"" + id + "\",\"eventSequence\":2,\"audioSample\":16000,\"attemptId\":1,\"type\":\"journal_complete\"}\n");
        var input = Json.tree("{\"schemaVersion\":1,\"sessionId\":\"" + id + "\",\"sampleRate\":16000,\"samples\":16000,\"channels\":1,\"testMode\":true,\"words\":[],\"roles\":[]}");
        var whisper = mock(NemotronAsrClient.class);
        when(whisper.post(anyString(), any(byte[].class))).thenReturn(new NemotronAsrClient.Reply(200,
                "{\"words\":[{\"word\":\"ответ\",\"start\":0.1,\"end\":0.4}]}"));
        var result = new FinalizationTranscriber().transcribe(id, wave, journal, input, directory.resolve("output.pcm"), whisper);
        assertEquals("nemotron_batch", result.source());
        assertEquals("ответ", result.answers().get(0).get("text"));
        assertEquals(1, result.askedQuestions().size());
        assertEquals("Вопрос сессии", result.askedQuestions().get(0).text());
        assertEquals(8L, result.askedQuestions().get(0).questionSequence());
        Files.writeString(journal, prefix);
        assertThrows(java.io.IOException.class, () -> new FinalizationTranscriber().transcribe(
                id, wave, journal, input, directory.resolve("another.pcm"), whisper));
    }

    @Test
    void transcribesBothSynchronizedChannelsAndUsesCandidateAnswer() throws Exception {
        String id = java.util.UUID.randomUUID().toString();
        int samples = 16_000;
        ByteBuffer pcm = ByteBuffer.allocate(samples * 4).order(ByteOrder.LITTLE_ENDIAN);
        byte[] system = new byte[samples * 2], microphone = new byte[samples * 2];
        for (int i = 0; i < samples; i++) {
            short first = (short) (1000 + i % 100), second = (short) (-4000 - i % 100);
            pcm.putShort(first).putShort(second);
            ByteBuffer.wrap(system, i * 2, 2).order(ByteOrder.LITTLE_ENDIAN).putShort(first);
            ByteBuffer.wrap(microphone, i * 2, 2).order(ByteOrder.LITTLE_ENDIAN).putShort(second);
        }
        Path source = directory.resolve("stereo.pcm"), wave = directory.resolve("stereo.wav");
        Path journal = directory.resolve("stereo.jsonl");
        Files.write(source, pcm.array());
        ArchiveWave.write(source, wave, 2, samples);
        writeCompleteJournal(id, journal, samples);
        var input = Json.tree("{\"schemaVersion\":1,\"sessionId\":\"" + id
                + "\",\"sampleRate\":16000,\"samples\":" + samples
                + ",\"channels\":2,\"testMode\":false,\"words\":[],"
                + "\"roles\":[{\"start\":0,\"end\":16000,\"role\":\"Кандидат\",\"speaker\":\"candidate-1\"}]}");
        var whisper = mock(NemotronAsrClient.class);
        List<byte[]> sent = new ArrayList<>();
        when(whisper.post(anyString(), any(byte[].class))).thenAnswer(call -> {
            sent.add(call.getArgument(1));
            String word = sent.size() == 1 ? "ответ" : "вопрос";
            return new NemotronAsrClient.Reply(200, "{\"words\":[{\"word\":\"" + word
                    + "\",\"start\":0.1,\"end\":0.4}]}");
        });

        var result = new FinalizationTranscriber().transcribe(id, wave, journal, input,
                directory.resolve("stereo-restored.pcm"), whisper);

        assertEquals(2, sent.size());
        assertArrayEquals(system, sent.get(0));
        assertArrayEquals(microphone, sent.get(1));
        assertEquals("ответ", result.answers().get(0).get("text"));
        assertTrue(result.words().stream().anyMatch(word -> "Интервьюер 1".equals(word.get("role"))));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void replaysPersistedHybridPolicyAgainstStereoWave(boolean validCoverage) throws Exception {
        String id = java.util.UUID.randomUUID().toString();
        int samples = 16000;
        var stereo = ByteBuffer.allocate(samples * 4).order(ByteOrder.LITTLE_ENDIAN);
        var system = ByteBuffer.allocate(samples * 2).order(ByteOrder.LITTLE_ENDIAN);
        var mic = ByteBuffer.allocate(samples * 2).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < samples; i++) {
            short a = (short) (1000 + i % 100);
            short b = (short) (-3000 - i % 100);
            stereo.putShort(a).putShort(b);
            system.putShort(a);
            mic.putShort(b);
        }
        Path raw = directory.resolve("hybrid.pcm"), wave = directory.resolve("hybrid.wav");
        Path journal = directory.resolve("hybrid.jsonl");
        Files.write(raw, stereo.array());
        ArchiveWave.write(raw, wave, 2, samples);
        writeCompleteJournal(id, journal, samples);
        var input = Json.tree("""
                {"schemaVersion":1,"sessionId":"%s","channels":2,"sampleRate":16000,"samples":16000,
                 "transcriptionMode":"hybrid","systemLiveCoverage":{"complete":%s,"acknowledgedSamples":%d},
                 "words":[{"model":"nemotron_stream","source":"system","status":"final",
                           "word":"поток","start":0.1,"end":0.4}],
                 "roles":[{"start":0,"end":16000,"role":"Кандидат","speaker":"c"}]}
                """.formatted(id, validCoverage, validCoverage ? samples : samples / 2));
        Path saved = directory.resolve("hybrid-input.json");
        Files.writeString(saved, input.toString());
        var client = mock(NemotronAsrClient.class);
        List<byte[]> sent = new ArrayList<>();
        when(client.post(anyString(), any(byte[].class))).thenAnswer(call -> {
            byte[] audio = call.getArgument(1);
            sent.add(audio);
            String word = java.util.Arrays.equals(audio, mic.array()) ? "вопрос" : "полный";
            return new NemotronAsrClient.Reply(200,
                    "{\"words\":[{\"word\":\"" + word + "\",\"start\":0.1,\"end\":0.4}]}");
        });
        var result = new FinalizationTranscriber().transcribe(id, wave, journal, Json.tree(Files.readString(saved)),
                directory.resolve("hybrid-restored.pcm"), client);
        assertEquals(validCoverage ? "nemotron_hybrid" : "nemotron_batch", result.source());
        assertEquals(validCoverage ? "поток" : "полный", result.answers().get(0).get("text"));
        assertEquals(validCoverage ? 1 : 2, sent.size());
        if (!validCoverage) assertArrayEquals(system.array(), sent.get(0));
        assertArrayEquals(mic.array(), sent.get(sent.size() - 1));
        assertTrue(result.words().stream().anyMatch(row -> "microphone".equals(row.get("source"))
                && "Интервьюер 1".equals(row.get("role"))));
        assertTrue(result.words().stream().anyMatch(row -> "system".equals(row.get("source"))
                && (validCoverage ? "nemotron_stream" : "nemotron_batch").equals(row.get("model"))));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"vosk", "nemotron_stream"})
    void preservesStreamProvenanceAfterRetriesAndRejectsMissingFallback(String engine) throws Exception {
        String id = java.util.UUID.randomUUID().toString();
        Path pcm = directory.resolve("fallback.pcm"), wave = directory.resolve("fallback.wav");
        Path journal = directory.resolve("fallback.jsonl");
        Files.write(pcm, new byte[32000]);
        ArchiveWave.write(pcm, wave, 1, 16000);
        writeCompleteJournal(id, journal, 16000);
        var input = Json.tree("{\"schemaVersion\":1,\"sessionId\":\"" + id
                + "\",\"sampleRate\":16000,\"samples\":16000,\"channels\":1,\"testMode\":true,"
                + "\"words\":[{\"model\":\"" + engine + "\",\"source\":\"system\",\"start\":0.1,\"end\":0.4,\"word\":\"резерв\"}],\"roles\":[]}");
        var whisper = mock(NemotronAsrClient.class);
        when(whisper.post(anyString(), any(byte[].class))).thenReturn(new NemotronAsrClient.Reply(503, "недоступен"));
        var transcriber = new FinalizationTranscriber();

        assertThrows(java.io.IOException.class, () -> transcriber.transcribe(id, wave, journal, input,
                directory.resolve("retry.pcm"), whisper));
        var fallback = transcriber.transcribe(id, wave, journal, input,
                directory.resolve("fallback-output.pcm"), whisper, true);
        assertEquals(engine + "_fallback", fallback.source());
        assertEquals(engine, fallback.answers().get(0).get("source"));
        assertEquals("резерв", fallback.answers().get(0).get("text"));
        assertTrue(fallback.words().stream().anyMatch(word -> String.valueOf(word.get("role")).contains(engine.equals("vosk") ? "резерв Vosk" : "резерв Nemotron")));

        var noReserve = input.deepCopy();
        ((com.fasterxml.jackson.databind.node.ObjectNode) noReserve).set("words", Json.MAPPER.createArrayNode());
        assertThrows(java.io.IOException.class, () -> transcriber.transcribe(id, wave, journal, noReserve,
                directory.resolve("no-reserve.pcm"), whisper, true));
    }

    @Test
    void legacyWhisperJobIsReDecodedOnBothChannelsByNemotron() throws Exception {
        String id = java.util.UUID.randomUUID().toString();
        Path raw = directory.resolve("whisper.pcm"), wave = directory.resolve("whisper.wav"), journal = directory.resolve("whisper.jsonl");
        var stereo = ByteBuffer.allocate(16_000 * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < 16_000; i++) stereo.putShort((short) 1000).putShort((short) -3000);
        Files.write(raw, stereo.array());
        ArchiveWave.write(raw, wave, 2, 16_000);
        writeCompleteJournal(id, journal, 16_000);
        var input = Json.tree("""
                {"schemaVersion":1,"sessionId":"%s","channels":2,"sampleRate":16000,"samples":16000,
                 "finalBackend":"whisper","transcriptionMode":"hybrid",
                 "systemLiveCoverage":{"complete":true,"acknowledgedSamples":16000},
                 "words":[{"model":"nemotron_stream","source":"system","status":"final",
                           "word":"old-live-text","start":0.1,"end":0.4}],
                 "roles":[{"start":1600,"end":6400,"role":"Кандидат","speaker":"candidate"},
                          {"start":8000,"end":9600,"role":"Интервьюер 1","speaker":"remote-interviewer"},
                          {"start":9600,"end":11200,"role":"Кандидат","speaker":"contradiction"},
                          {"start":9600,"end":11200,"role":"Интервьюер 1","speaker":"contradiction"},
                          {"start":11200,"end":12800,"role":"Кандидат","speaker":"fallback","fallback":true},
                          {"start":12800,"end":16001,"role":"Кандидат","speaker":"out-of-bounds"}]}
                """.formatted(id));
        var whisper = mock(NemotronAsrClient.class);
        when(whisper.post(anyString(), any(byte[].class))).thenAnswer(call -> {
            byte[] audio = call.getArgument(1);
            int sample = ByteBuffer.wrap(audio).order(ByteOrder.LITTLE_ENDIAN).getShort();
            String word = sample > 0 ? "whisper-answer" : "whisper-question";
            String extra = sample > 0 ? """
                    ,{"word":"remote-question","start":0.5,"end":0.6}
                    ,{"word":"conflicting","start":0.6,"end":0.7}
                    ,{"word":"unconfirmed","start":0.7,"end":0.8}
                    ,{"word":"invalid-metadata","start":0.8,"end":0.9}
                    """ : "";
            return new NemotronAsrClient.Reply(200,
                    "{\"words\":[{\"word\":\"" + word + "\",\"start\":0.1,\"end\":0.4}" + extra + "]}");
        });
        var transcriber = new FinalizationTranscriber();
        var result = transcriber.transcribe(id, wave, journal, input,
                directory.resolve("whisper-restored.pcm"), whisper);
        assertEquals("nemotron_batch", result.source());
        assertEquals("whisper-answer", result.answers().get(0).get("text"));
        assertTrue(result.words().stream().allMatch(row -> "nemotron_batch".equals(row.get("model"))));
        assertEquals(6, result.words().size());
        var byWord = result.words().stream().collect(java.util.stream.Collectors.toMap(
                row -> row.get("word").toString(), row -> row));
        assertEquals("Кандидат", byWord.get("whisper-answer").get("role"));
        assertEquals("candidate", byWord.get("whisper-answer").get("speaker_id"));
        assertEquals("Интервьюер 1", byWord.get("whisper-question").get("role"));
        assertEquals("Интервьюер 2", byWord.get("remote-question").get("role"));
        for (String unknown : java.util.List.of("conflicting", "unconfirmed", "invalid-metadata"))
            assertEquals("unknown", byWord.get(unknown).get("role_status"));
        assertEquals(true, result.answers().get(0).get("transcriptIncomplete"));
        verify(whisper, times(2)).post(eq("/transcribe-json-vad"), any(byte[].class));
        ((com.fasterxml.jackson.databind.node.ObjectNode) input).remove(java.util.List.of("roles", "words"));
        var missing = transcriber.transcribe(id, wave, journal, input, directory.resolve("whisper-missing.pcm"), whisper);
        assertTrue(missing.words().stream().filter(row -> "system".equals(row.get("source")))
                .allMatch(row -> "unknown".equals(row.get("role_status")) && "Не определено".equals(row.get("role"))));
        assertEquals("", missing.answers().get(0).get("text"));
        assertEquals(true, missing.answers().get(0).get("transcriptIncomplete"));
        doReturn(new NemotronAsrClient.Reply(503, "")).when(whisper).post(anyString(), any(byte[].class));
        assertThrows(java.io.IOException.class, () -> transcriber.transcribe(id, wave, journal, input,
                directory.resolve("whisper-failure.pcm"), whisper, true));
    }

    @Test
    void gap_remains_blocking_for_unknown_and_conflicting_spans_but_not_known_interviewer_only() {
        var gap = new ru.sttplatform.gateway.session.FinalAnswerAssembler.Word(
                "", 100, 500, "Не определено", "system", "unavailable");
        var spans = java.util.List.of(
                new ru.sttplatform.stt.transcript.FinalTranscriptBuilder.SpeakerSpan(100, 400, "Интервьюер 2", "i", false),
                new ru.sttplatform.stt.transcript.FinalTranscriptBuilder.SpeakerSpan(200, 300, "Кандидат", "c", false));
        var parts = FinalizationTranscriber.candidateGapParts(gap, spans);
        assertEquals(java.util.List.of(200L, 400L), parts.stream().map(part -> part.start()).toList());
        assertEquals(java.util.List.of(300L, 500L), parts.stream().map(part -> part.end()).toList());
    }

    private static void writeCompleteJournal(String id, Path journal, int samples) throws Exception {
        String prefix = "{\"sessionId\":\"" + id + "\",\"eventSequence\":0,\"audioSample\":0,\"attemptId\":1,\"type\":\"ready\",\"questionId\":\"Q1\"}\n"
                + "{\"sessionId\":\"" + id + "\",\"eventSequence\":1,\"audioSample\":" + samples
                + ",\"attemptId\":1,\"type\":\"decision\",\"questionId\":\"Q1\",\"answerId\":1}\n";
        Files.writeString(journal, prefix + "{\"sessionId\":\"" + id + "\",\"eventSequence\":2,\"audioSample\":"
                + samples + ",\"attemptId\":1,\"type\":\"journal_complete\"}\n");
    }
}
