package ru.sttplatform.diarization.session;

import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.sttplatform.diarization.config.DiarizationProperties;
import ru.sttplatform.diarization.nemotron.NemotronStream;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static ru.sttplatform.testsupport.MiniWsServer.await;

class DiarizationFallbackTest {
    @Test
    void typed_live_model_failure_reports_one_fallback_and_preserves_a_sample_boundary(@TempDir Path root) throws Exception {
        var live = mock(LiveSession.class);
        when(live.process(any(), anyInt(), any()))
                .thenReturn(new LiveSession.Update("Кандидат", .64, 10_240, List.of(), List.of()))
                .thenThrow(new DiarizationModelException("Nemotron push",
                        new IllegalStateException("test model refusal")));
        when(live.finishAfterModelFailure(any(), anyString())).thenReturn(Map.of());
        var session = newLiveSession(root, live);
        var events = new CopyOnWriteArrayList<Map<String, Object>>();
        session.setListener(events::add);

        for (int i = 0; i < 8; i++) session.liveAudio(new byte[5120]);

        assertTrue(await(() -> "degraded".equals(session.status(session.id()).get("phase")), 3000));
        var state = session.status(session.id());
        assertEquals("model_failure", state.get("fallback_reason"));
        assertEquals(4L * 2560, state.get("fallback_start_sample"));
        assertNull(state.get("error"));
        assertEquals(1, events.stream().filter(event -> "degraded".equals(event.get("type"))).count());
        verify(live).finishAfterModelFailure(any(), contains("Nemotron push"));
        verify(live, times(2)).process(any(), anyInt(), any());
        verify(live, never()).finish(any(), anyBoolean());

        session.requestStop("requested");
        assertEquals("finished", session.phase());
        session.dispose();
    }

    @Test
    void storage_or_transport_failure_does_not_authorize_diarization_fallback(@TempDir Path root) throws Exception {
        var live = mock(LiveSession.class);
        when(live.process(any(), anyInt(), any())).thenThrow(new IOException("test non-model failure"));
        when(live.finish(any(), anyBoolean())).thenReturn(Map.of());
        var session = newLiveSession(root, live);

        for (int i = 0; i < 4; i++) session.liveAudio(new byte[5120]);

        assertTrue(await(() -> "error".equals(session.status(session.id()).get("phase")), 3000));
        var state = session.status(session.id());
        assertNull(state.get("fallback_reason"));
        assertNotNull(state.get("error"));
        verify(live, never()).finishAfterModelFailure(any(), anyString());
        session.dispose();
    }

    @Test
    void model_refusal_after_stop_was_requested_does_not_activate_the_live_fallback(@TempDir Path root)
            throws Exception {
        var live = mock(LiveSession.class);
        var processing = new CountDownLatch(1);
        var continueProcessing = new CountDownLatch(1);
        when(live.process(any(), anyInt(), any())).thenAnswer(call -> {
            processing.countDown();
            assertTrue(continueProcessing.await(5, TimeUnit.SECONDS));
            throw new DiarizationModelException("CAM++ push", new IllegalStateException("test model refusal"));
        });
        when(live.finishAfterModelFailure(any(), anyString())).thenReturn(Map.of());
        var session = newLiveSession(root, live);

        for (int i = 0; i < 4; i++) session.liveAudio(new byte[5120]);
        assertTrue(processing.await(3, TimeUnit.SECONDS));
        session.requestStop("requested");
        continueProcessing.countDown();

        assertTrue(await(() -> "error".equals(session.status(session.id()).get("phase")), 3000));
        var state = session.status(session.id());
        assertNull(state.get("fallback_reason"));
        assertNotNull(state.get("error"));
        verify(live, never()).finish(any(), anyBoolean());
        verify(live).finishAfterModelFailure(any(), contains("CAM++ push"));
        session.dispose();
    }

    @Test
    void large_audio_request_is_split_into_160_ms_frames_and_overflow_boundary_is_exact(@TempDir Path root)
            throws Exception {
        var live = mock(LiveSession.class);
        var processing = new CountDownLatch(1);
        var continueProcessing = new CountDownLatch(1);
        var blockCount = new AtomicInteger();
        when(live.process(any(), anyInt(), any())).thenAnswer(call -> {
            var chunk = call.getArgument(0, ru.sttplatform.diarization.audio.AudioChunk.class);
            if (blockCount.getAndIncrement() == 0) {
                processing.countDown();
                assertTrue(continueProcessing.await(5, TimeUnit.SECONDS));
            }
            double end = (chunk.firstSample() + chunk.samples().length) / 16000.0;
            return new LiveSession.Update("Ожидаем речь", end, Math.round(end * 16_000), List.of(), List.of());
        });
        when(live.finish(any(), anyBoolean())).thenReturn(Map.of());
        var session = newLiveSession(root, live, 4);
        var events = new CopyOnWriteArrayList<Map<String, Object>>();
        session.setListener(events::add);

        for (int i = 0; i < 4; i++) session.liveAudio(new byte[5120]);
        assertTrue(processing.await(3, TimeUnit.SECONDS), "потребитель должен быть занят первым блоком");
        // Запрос 640 мс должен занять ровно четыре кадра, а следующий переполнить очередь.
        session.liveAudio(new byte[20480]);
        session.liveAudio(new byte[20480]);

        var state = session.status(session.id());
        assertEquals("queue_overflow", state.get("fallback_reason"));
        assertEquals(8L * 2560, state.get("fallback_start_sample"));
        @SuppressWarnings("unchecked")
        var capture = (Map<String, Object>) state.get("capture");
        assertEquals(4, capture.get("capacity_frames"));
        assertEquals(4L, capture.get("max_depth_frames"));
        assertEquals(4L, capture.get("dropped_frames"));
        assertEquals(1, events.stream().filter(event -> "degraded".equals(event.get("type"))).count());

        continueProcessing.countDown();
        assertTrue(await(() -> session.status(session.id()).get("output_dir") != null, 3000));
        session.requestStop("requested");
        assertEquals("finished", session.phase());
        verify(live, times(2)).process(any(), anyInt(), any());
        session.dispose();
    }

    private static DiarizationSession newLiveSession(Path root, LiveSession live) {
        return newLiveSession(root, live, 320);
    }

    private static DiarizationSession newLiveSession(Path root, LiveSession live, int capacity) {
        var props = new DiarizationProperties(null, null, null, null, null, null, capacity, null, null);
        return new DiarizationSession(props, mock(SpeakerEmbeddingExtractor.class), mock(NemotronStream.class),
                live, root.resolve("diarization-output"));
    }
}
