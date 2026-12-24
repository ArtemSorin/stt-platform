package ru.sttplatform.stt.transcript;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.sttplatform.stt.nemotron.NemotronAsrClient;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class PostInterviewAsrTest {
    @TempDir Path directory;

    @Test void trustedSystemUsesFinalWordsAndOnlySendsFullMicrophone() throws Exception {
        var client = mock(NemotronAsrClient.class);
        var input = ru.sttplatform.common.json.Json.tree("""
                {"transcriptionMode":"hybrid","systemLiveCoverage":{"complete":true,"acknowledgedSamples":32000},
                 "words":[
                   {"model":"nemotron_stream","source":"system","status":"final","word":"hey","start":0.1,"end":0.2},
                   {"model":"nemotron_stream","source":"system","status":"final","word":"hey","start":0.1,"end":0.2},
                   {"model":"nemotron_stream","source":"system","status":"final","word":"hey","start":0.2,"end":0.3},
                   {"model":"nemotron_stream","source":"system","status":"partial","word":"skip","start":0.3,"end":0.4}]}
                """);
        when(client.post(anyString(), any(byte[].class))).thenAnswer(call -> {
            byte[] pcm = call.getArgument(1);
            assertEquals(64000, pcm.length);
            assertEquals(2, pcm[0]);
            return new NemotronAsrClient.Reply(200, """
                    {"words":[{"word":"mic","start":0.5,"end":0.6}]}
                    """);
        });
        try (var spool = new InterviewAudioSpool(directory, "hybrid", true)) {
            byte[] a = new byte[64000], b = new byte[64000];
            a[0] = 1;
            b[0] = 2;
            spool.append(0, a, b);
            spool.seal(32000);
            var decoder = new PostInterviewAsr(spool);
            var result = decoder.transcribe(List.of(), client, (done, total) -> {},
                    PostInterviewAsr.HybridInput.from(input, 32000));
            assertTrue(result.hybrid());
            assertEquals(List.of("hey", "hey", "mic"), result.words().stream().map(PostInterviewAsr.Word::text).toList());
            verify(client, times(1)).post(anyString(), any(byte[].class));
            assertNull(PostInterviewAsr.HybridInput.from(input, 32001));
        }
    }

    @Test void knownHoleIsReadOnceAndRepairFailureFallsBackToFullSystem() throws Exception {
        var client = mock(NemotronAsrClient.class);
        var input = ru.sttplatform.common.json.Json.tree("""
                {"transcriptionMode":"hybrid","systemLiveCoverage":{"complete":true,"acknowledgedSamples":64000,
                   "missing":[{"start":16000,"end":20000}]},"words":[]}
                """);
        try (var spool = new InterviewAudioSpool(directory, "repair", true)) {
            spool.append(0, new byte[128000], new byte[128000]);
            spool.seal(64000);
            var plan = PostInterviewAsr.HybridInput.from(input, 64000);
            List<Integer> reads = new ArrayList<>();
            when(client.post(anyString(), any(byte[].class))).thenAnswer(call -> {
                byte[] pcm = call.getArgument(1);
                reads.add(pcm.length);
                return new NemotronAsrClient.Reply(200, pcm.length == 40000 ?
                        "{\"words\":[{\"word\":\"repair\",\"start\":0.55,\"end\":0.65}]}" : "{\"words\":[]}");
            });
            var decoder = new PostInterviewAsr(spool);
            var result = decoder.transcribe(List.of(), client, (done, total) -> {}, plan);
            assertTrue(result.hybrid());
            assertEquals(List.of(40000, 128000), reads);
            assertEquals("repair", result.words().get(0).text());
            assertEquals(16800, result.words().get(0).start());

            doReturn(new NemotronAsrClient.Reply(503, "")).when(client).post(eq("/transcribe-json"), any(byte[].class));
            reads.clear();
            result = decoder.transcribe(List.of(), client, (done, total) -> {}, plan);
            assertFalse(result.hybrid());
            assertEquals(List.of(128000, 128000), reads);
        }
    }

    @Test void recordsAlignedChannelsAndProcessesEverySecondOnlyAfterSeal() throws Exception {
        NemotronAsrClient client = mock(NemotronAsrClient.class);
        List<Integer> seen = new ArrayList<>();
        when(client.post(eq("/transcribe-json-vad"), any(byte[].class))).thenAnswer(call -> {
            byte[] pcm = call.getArgument(1);
            assertEquals(25 * 16_000 * 2, pcm.length);
            seen.add((int) pcm[0]);
            return new NemotronAsrClient.Reply(200, "{\"words\":[{\"word\":\"слово\",\"start\":1,\"end\":1.2}]}");
        });
        Path path;
        try (InterviewAudioSpool source = new InterviewAudioSpool(directory, "session", true)) {
            path = source.path();
            for (int second = 0; second < 25; second++) {
                byte[] system = new byte[32_000], mic = new byte[32_000];
                java.util.Arrays.fill(system, (byte) 1); java.util.Arrays.fill(mic, (byte) 2);
                source.append(second * 16_000L, system, mic);
            }
            verifyNoInteractions(client);
            source.seal(25 * 16_000L);
            assertEquals(25L * 16_000 * 4, Files.size(path));
            assertEquals(1, source.read(0, 0, 1)[0]);
            assertEquals(2, source.read(1, 0, 1)[0]);
            List<Integer> progress = new ArrayList<>();
            var result = new PostInterviewAsr(source).transcribe(List.of(), client, (done, total) -> {
                assertEquals(2, total); progress.add(done);
            });
            assertEquals(List.of(1, 2), seen);
            assertEquals(List.of(0, 1, 2), progress);
            assertEquals(List.of(16_000L, 16_000L),
                    result.words().stream().map(PostInterviewAsr.Word::start).toList());
            source.delete();
        }
        assertFalse(Files.exists(path));
    }

    @Test void streamsLongRecordingsInBoundedBlocksAndPreservesAbsoluteOffsets() throws Exception {
        NemotronAsrClient client = mock(NemotronAsrClient.class);
        List<Integer> received = new ArrayList<>();
        when(client.post(eq("/transcribe-json-vad"), any(byte[].class))).thenAnswer(call -> {
            received.add(((byte[]) call.getArgument(1)).length);
            double start = received.size() == 1 ? 1 : 0.75;
            return new NemotronAsrClient.Reply(200,
                    "{\"words\":[{\"word\":\"слово\",\"start\":" + start + ",\"end\":" + (start + .2) + "}]}");
        });
        try (InterviewAudioSpool spool = new InterviewAudioSpool(directory, "two-blocks", false)) {
            long length = PostInterviewAsr.BLOCK_SAMPLES + 16_000;
            spool.append(0, new byte[(int) length * 2], null);
            spool.seal(length);
            var result = new PostInterviewAsr(spool).transcribe(List.of(), client, (done, total) -> {});
            assertEquals(List.of(120 * 32_000 + 16_000, 32_000 + 16_000), received);
            assertEquals(List.of(16_000L, PostInterviewAsr.BLOCK_SAMPLES + 4_000),
                    result.words().stream().map(PostInterviewAsr.Word::start).toList());
        }
    }

    @Test void shortDiarizationSpanDoesNotCreateAGapWhenAlreadyCovered() throws Exception {
        NemotronAsrClient client = mock(NemotronAsrClient.class);
        when(client.post(eq("/transcribe-json-vad"), any(byte[].class))).thenReturn(
                new NemotronAsrClient.Reply(200, "{\"words\":[{\"word\":\"да\",\"start\":1.08,\"end\":1.22}]}"));
        try (InterviewAudioSpool spool = new InterviewAudioSpool(directory, "short-diarization", false)) {
            spool.append(0, new byte[64_000], null);
            spool.seal(32_000);
            var evidence = new PostInterviewAsr.SpeechEvidence(0, 17_920, 19_200);
            var result = new PostInterviewAsr(spool).transcribe(List.of(evidence), client, (done, total) -> {});
            assertTrue(result.gaps().isEmpty());
            assertEquals(1, result.words().size());
            verify(client, never()).post(eq("/transcribe-json"), any(byte[].class));
        }
    }

    @Test void diarizationCoverageCombinesShortWordsButNeverDoubleCountsOverlaps() throws Exception {
        NemotronAsrClient client = mock(NemotronAsrClient.class);
        var evidence = new PostInterviewAsr.SpeechEvidence(0, 0, 8_000);
        try (InterviewAudioSpool spool = new InterviewAudioSpool(directory, "union-diarization", false)) {
            spool.append(0, new byte[32_000], null);
            spool.seal(16_000);
            var decoder = new PostInterviewAsr(spool);
            when(client.post(eq("/transcribe-json-vad"), any(byte[].class))).thenReturn(
                    new NemotronAsrClient.Reply(200, """
                    {"words":[{"word":"a","start":0.1,"end":0.15},{"word":"b","start":0.15,"end":0.31},
                              {"word":"c","start":0.31,"end":0.4}]}
                    """));
            var covered = decoder.transcribe(List.of(evidence), client, (done, total) -> {});
            assertTrue(covered.gaps().isEmpty());
            assertEquals(3, covered.words().size());
            verify(client, never()).post(eq("/transcribe-json"), any(byte[].class));

            when(client.post(eq("/transcribe-json-vad"), any(byte[].class))).thenReturn(
                    new NemotronAsrClient.Reply(200, """
                    {"words":[{"word":"a","start":0.1,"end":0.24},{"word":"b","start":0.15,"end":0.25}]}
                    """));
            when(client.post(eq("/transcribe-json"), any(byte[].class))).thenReturn(
                    new NemotronAsrClient.Reply(200, "{\"words\":[]}"));
            var missing = decoder.transcribe(List.of(evidence), client, (done, total) -> {});
            assertEquals(List.of(new PostInterviewAsr.Gap(0, 0, 8_000)), missing.gaps());
        }
    }

    @Test void sameStreamWordInAdjacentEncoderFrameIsCoveredButMissingRepeatIsNot() throws Exception {
        NemotronAsrClient client = mock(NemotronAsrClient.class);
        when(client.post(eq("/transcribe-json-vad"), any(byte[].class))).thenReturn(
                new NemotronAsrClient.Reply(200, "{\"words\":[{\"word\":\"День!\",\"start\":1.04,\"end\":1.12}]}"));
        when(client.post(eq("/transcribe-json"), any(byte[].class))).thenReturn(
                new NemotronAsrClient.Reply(200, "{\"words\":[]}"));
        try (InterviewAudioSpool spool = new InterviewAudioSpool(directory, "frame-shift", false)) {
            spool.append(0, new byte[64_000], null);
            spool.seal(32_000);
            var shifted = new PostInterviewAsr.SpeechEvidence(0, 17_920, 19_200, 640, "день");
            var earlier = new PostInterviewAsr.SpeechEvidence(0, 16_640, 17_920, 640, "день");
            var decoder = new PostInterviewAsr(spool);
            var result = decoder.transcribe(List.of(shifted), client, (done, total) -> {});
            assertTrue(result.gaps().isEmpty());
            verify(client, never()).post(eq("/transcribe-json"), any(byte[].class));
            result = decoder.transcribe(List.of(earlier, shifted), client, (done, total) -> {});
            assertEquals(List.of(new PostInterviewAsr.Gap(0, 17_920, 19_200)), result.gaps());
        }
    }

    @Test void retriesAnEmptySpeechChunkAndRejectsRepeatedFailureButAcceptsSilence() throws Exception {
        NemotronAsrClient client = mock(NemotronAsrClient.class);
        when(client.post(anyString(), any(byte[].class))).thenReturn(new NemotronAsrClient.Reply(200, "{\"words\":[]}"));
        try (InterviewAudioSpool source = new InterviewAudioSpool(directory, "session", false)) {
            source.append(0, new byte[32_000], null); source.seal(16_000);
            var pass = new PostInterviewAsr(source);
            assertTrue(pass.transcribe(List.of(), client, (a, b) -> {}).words().isEmpty());
            verify(client).post(eq("/transcribe-json-vad"), any(byte[].class));

            clearInvocations(client);
            assertEquals(1, pass.transcribe(List.of(new PostInterviewAsr.SpeechEvidence(0, 0, 16_000)), client, (a, b) -> {}).gaps().size());
            verify(client).post(eq("/transcribe-json-vad"), any(byte[].class));
            verify(client, times(2)).post(eq("/transcribe-json"), any(byte[].class));

            clearInvocations(client);
            assertEquals(1, pass.transcribe(List.of(new PostInterviewAsr.SpeechEvidence(0, 4_000, 5_600, 800)), client, (a, b) -> {}).gaps().size());
            verify(client).post(eq("/transcribe-json-vad"), any(byte[].class));
            verify(client, times(2)).post(eq("/transcribe-json"), any(byte[].class));
        }
    }

    @Test void mergesNearbyUncoveredEvidenceAndRetriesItWithoutVad() throws Exception {
        NemotronAsrClient client = mock(NemotronAsrClient.class);
        when(client.post(eq("/transcribe-json-vad"), any(byte[].class))).thenReturn(new NemotronAsrClient.Reply(200,
                "{\"words\":[{\"word\":\"первое\",\"start\":2.1,\"end\":2.5,\"confidence\":0.9}]}"));
        when(client.post(eq("/transcribe-json"), any(byte[].class))).thenAnswer(call -> {
            byte[] pcm = call.getArgument(1);
            assertEquals(2 * 16_000 * 2, pcm.length);
            return new NemotronAsrClient.Reply(200,
                    "{\"words\":[{\"word\":\"тихое\",\"start\":0.6,\"end\":1.4,\"confidence\":0.8}]}" );
        });
        try (InterviewAudioSpool source = new InterviewAudioSpool(directory, "vad-retry", false)) {
            source.append(0, new byte[20 * 32_000], null);
            source.seal(20L * 16_000);
            var result = new PostInterviewAsr(source).transcribe(List.of(
                    new PostInterviewAsr.SpeechEvidence(0, 10L * 16_000, 10L * 16_000 + 3_200, 1_000),
                    new PostInterviewAsr.SpeechEvidence(0, 10L * 16_000 + 12_800, 11L * 16_000, 1_000)),
                    client, (a, b) -> {});

            assertEquals(List.of("первое", "тихое"), result.words().stream().map(PostInterviewAsr.Word::text).toList());
            assertEquals(List.of(2L * 16_000 + 1_600, 10L * 16_000 + 1_600),
                    result.words().stream().map(PostInterviewAsr.Word::start).toList());
            assertTrue(result.gaps().isEmpty());
            verify(client).post(eq("/transcribe-json-vad"), any(byte[].class));
            verify(client).post(eq("/transcribe-json"), any(byte[].class));
        }
    }

    @Test void retriesInvalidResponsesBeforeReturningWholeChannel() throws Exception {
        NemotronAsrClient client = mock(NemotronAsrClient.class);
        AtomicInteger calls = new AtomicInteger();
        when(client.post(anyString(), any(byte[].class))).thenAnswer(call -> switch (calls.getAndIncrement()) {
            case 0 -> new NemotronAsrClient.Reply(500, "error");
            case 1 -> new NemotronAsrClient.Reply(200, "{\"words\":[{\"word\":\"граница\",\"start\":10.8,\"end\":11.18,\"confidence\":0.8}]}");
            default -> new NemotronAsrClient.Reply(200, "{\"words\":[{\"word\":\"граница\",\"start\":0.34,\"end\":0.7,\"confidence\":0.9}]}");
        });
        try (InterviewAudioSpool source = new InterviewAudioSpool(directory, "session", false)) {
            source.append(0, new byte[24 * 32_000], null); source.seal(24 * 16_000L);
            var result = new PostInterviewAsr(source).transcribe(List.of(), client, (a, b) -> {});
            assertEquals(1, result.words().size());
            assertEquals(0.8, result.words().get(0).confidence());
            assertEquals(2, calls.get());
        }
    }

    @Test void splitsOnlyAfterWholeChannelFailsAndKeepsWordsOnBothSides() throws Exception {
        NemotronAsrClient client = mock(NemotronAsrClient.class);
        AtomicInteger calls = new AtomicInteger();
        when(client.post(anyString(), any(byte[].class))).thenAnswer(call -> {
            int n = calls.getAndIncrement();
            if (n < 2) return new NemotronAsrClient.Reply(503, "error");
            return n == 2
                    ? new NemotronAsrClient.Reply(200, "{\"words\":[{\"word\":\"первое\",\"start\":10.4,\"end\":10.8}]}")
                    : new NemotronAsrClient.Reply(200, "{\"words\":[{\"word\":\"второе\",\"start\":0.6,\"end\":0.8}]}");
        });
        try (InterviewAudioSpool source = new InterviewAudioSpool(directory, "edge", false)) {
            source.append(0, new byte[22 * 32_000], null); source.seal(22L * 16_000);
            var result = new PostInterviewAsr(source).transcribe(
                    List.of(new PostInterviewAsr.SpeechEvidence(0, 10 * 16_000 + 6_400, 10 * 16_000 + 12_800, 1)),
                    client, (a, b) -> {});
            assertEquals(4, calls.get());
            assertEquals(2, result.words().size());
            assertTrue(result.gaps().isEmpty());
            assertEquals(Math.round(10.4 * 16_000), result.words().get(0).start());
        }
    }

    @Test void returnsUnresolvedSpeechGapsForVoskFallback() throws Exception {
        NemotronAsrClient client = mock(NemotronAsrClient.class);
        when(client.post(anyString(), any(byte[].class))).thenReturn(new NemotronAsrClient.Reply(200, "{\"words\":[]}"));
        try (InterviewAudioSpool source = new InterviewAudioSpool(directory, "edge", false)) {
            source.append(0, new byte[22 * 32_000], null); source.seal(22L * 16_000);
            var result = new PostInterviewAsr(source).transcribe(
                    List.of(new PostInterviewAsr.SpeechEvidence(0, 10 * 16_000, 11 * 16_000)), client, (a, b) -> {});
            assertEquals(1, result.gaps().size());
            assertEquals(10 * 16_000L, result.gaps().get(0).start());
            assertEquals(11 * 16_000L, result.gaps().get(0).end());
        }
    }

    @Test void rejectsOutOfOrderAndIncompleteFrames() throws Exception {
        try (InterviewAudioSpool source = new InterviewAudioSpool(directory, "session", true)) {
            source.append(0, new byte[]{1, 2}, new byte[]{3, 4});
            source.append(2, new byte[]{1, 2}, new byte[]{3, 4});
            assertThrows(IOException.class, () -> source.seal(2));
        }
    }

    @Test void overflowAndDiskErrorsMakeRecordingUnavailable() throws Exception {
        CountDownLatch started = new CountDownLatch(1), release = new CountDownLatch(1);
        try (var source = new InterviewAudioSpool(directory, "overflow", false, 1, path -> new java.io.OutputStream() {
            @Override public void write(int b) throws IOException { write(new byte[]{(byte) b}, 0, 1); }
            @Override public void write(byte[] b, int off, int len) throws IOException {
                started.countDown();
                try { if (!release.await(5, TimeUnit.SECONDS)) throw new IOException("timeout"); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IOException(e); }
            }
        })) {
            source.append(0, new byte[32_000], null);
            assertTrue(started.await(5, TimeUnit.SECONDS));
            source.append(16_000, new byte[32_000], null);
            source.append(32_000, new byte[32_000], null);
            release.countDown();
            assertThrows(IOException.class, () -> source.seal(48_000));
        }
        try (var source = new InterviewAudioSpool(directory, "disk", false, 2, path -> new java.io.OutputStream() {
            @Override public void write(int b) throws IOException { throw new IOException("диск"); }
            @Override public void write(byte[] b, int off, int len) throws IOException { throw new IOException("диск"); }
        })) {
            source.append(0, new byte[32_000], null);
            assertThrows(IOException.class, () -> source.seal(16_000));
        }
    }
}
