package ru.sttplatform.diarization.session;

import com.k2fsa.sherpa.onnx.OnlineStream;
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.sttplatform.diarization.audio.AudioChunk;
import ru.sttplatform.diarization.nemotron.NemotronStream;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class LiveSessionRoleProgressTest {
    @Test
    void confirms_settled_speech_before_a_long_utterance_ends(@TempDir Path output) throws Exception {
        var nemo = mock(NemotronStream.class);
        when(nemo.processedSeconds()).thenReturn(2.56, 3.20, 5.76);
        when(nemo.segments()).thenReturn(List.of(candidate(2.56))).thenReturn(List.of(candidate(3.20)))
                .thenReturn(List.of(candidate(5.76)));
        var extractor = mock(SpeakerEmbeddingExtractor.class);
        var stream = mock(OnlineStream.class);
        when(extractor.createStream()).thenReturn(stream);
        when(extractor.compute(stream)).thenReturn(new float[]{1, 0});
        var metrics = new LiveSession.Capture(92_160, 320, 4, 0, 0, 0, 0, "running", null);

        try (var live = new LiveSession(nemo, extractor, new float[]{1, 0}, .60, output,
                "test", "test", "test", "test", 16_000, 1, 10, .64, .64, 0, "v3-streaming", metrics)) {
            var before = live.process(chunk(0, 0, 40_960), 0, metrics);
            assertEquals(30_720, before.settledSamples());
            assertTrue(before.segments().isEmpty(), "недостаточно подтверждённой чистой речи");

            var first = live.process(chunk(1, 40_960, 10_240), 0, metrics);
            assertEquals(40_960, first.settledSamples());
            assertEquals(1, first.segments().size());
            assertEquals("Кандидат", first.segments().get(0).get("label"));
            assertEquals(0.0, first.segments().get(0).get("start"));
            assertEquals(2.56, first.segments().get(0).get("end"));

            var next = live.process(chunk(2, 51_200, 40_960), 0, metrics);
            assertEquals(1, next.segments().size());
            assertEquals(2.56, next.segments().get(0).get("start"));
            assertEquals(5.12, next.segments().get(0).get("end"));
        }
    }

    private static AudioChunk chunk(long index, long start, int count) {
        float[] audio = new float[count];
        Arrays.fill(audio, .12f);
        return new AudioChunk(index, start, audio, System.nanoTime());
    }

    private static NemotronStream.Segment candidate(double end) {
        var segment = new NemotronStream.Segment();
        segment.endTime = end;
        return segment;
    }
}
