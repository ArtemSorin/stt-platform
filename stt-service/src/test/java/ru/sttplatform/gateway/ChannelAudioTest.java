package ru.sttplatform.gateway.session;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import ru.sttplatform.gateway.api.BrowserApiController;
import ru.sttplatform.gateway.clients.ApiException;
import ru.sttplatform.gateway.config.GatewayProperties;
import ru.sttplatform.diarization.session.DiarizationSession;
import ru.sttplatform.diarization.session.SessionRegistry;
import ru.sttplatform.stt.integration.IntegrationProperties;
import ru.sttplatform.stt.nemotron.NemotronAsrClient;
import ru.sttplatform.stt.transcript.InterviewAudioSpool;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.*;

class ChannelAudioTest {
    @Test
    void separates_little_endian_samples_without_mixing_or_changing_time() {
        byte[] input = {1, 2, 11, 12, 3, 4, 13, 14, 5, 6, 15, 16};
        var channels = SessionManager.splitChannels(input);
        assertArrayEquals(new byte[]{1, 2, 3, 4, 5, 6}, channels.system());
        assertArrayEquals(new byte[]{11, 12, 13, 14, 15, 16}, channels.microphone());
    }

    @Test
    void rejects_truncated_or_oversized_channel_frames() {
        for (int size : new int[]{0, 2, 3, 5, 40964})
            assertThrows(ApiException.class, () -> SessionManager.splitChannels(new byte[size]));
        assertEquals(20480, SessionManager.splitChannels(new byte[40960]).system().length);
    }

    @Test
    void controller_forwards_one_pair_and_rejects_invalid_or_unsequenced_data() throws Exception {
        SessionManager sessions = mock(SessionManager.class);
        var controller = new BrowserApiController(sessions, new GatewayProperties(null, null, null));
        MockHttpServletRequest request = new MockHttpServletRequest();
        byte[] frame = {1, 2, 3, 4};
        request.setContent(frame);
        assertEquals(true, controller.audioChannels(request, "session", "7").get("ok"));
        verify(sessions).liveAudioChannels("session", 7, frame);

        MockHttpServletRequest bad = new MockHttpServletRequest();
        bad.setContent(new byte[]{1, 2, 3});
        assertThrows(ApiException.class, () -> controller.audioChannels(bad, "session", "8"));
        MockHttpServletRequest noSequence = new MockHttpServletRequest();
        noSequence.setContent(frame);
        assertThrows(ApiException.class, () -> controller.audioChannels(noSequence, "session", null));
        verifyNoMoreInteractions(sessions);
    }

    @Test
    void test_audio_can_be_recorded_without_feeding_answer_and_microphone_loss_is_reported() throws Exception {
        SessionManager sessions = mock(SessionManager.class);
        var controller = new BrowserApiController(sessions, new GatewayProperties(null, null, null));
        MockHttpServletRequest audio = new MockHttpServletRequest();
        audio.setContent(new byte[]{1, 2});
        assertEquals(true, controller.audio(audio, "session", "3", false).get("ok"));
        verify(sessions).liveAudio("session", 3, new byte[]{1, 2}, false);
        assertEquals(true, controller.microphoneLost(new MockHttpServletRequest(), "session").get("ok"));
        verify(sessions).microphoneLost("session");
    }

    @Test
    void live_stt_receives_only_system_audio_while_both_channels_are_recorded(@TempDir Path root) throws Exception {
        byte[] system = {1, 2, 3, 4};
        byte[] microphone = {11, 12, 13, 14};
        var queue = new ArrayBlockingQueue<byte[]>(128);
        try (var spool = new InterviewAudioSpool(root, "channels", true)) {
            var orchestrator = mock(Orchestrator.class, CALLS_REAL_METHODS);
            ReflectionTestUtils.setField(orchestrator, "separateChannels", true);
            ReflectionTestUtils.setField(orchestrator, "sttQueue", queue);
            ReflectionTestUtils.setField(orchestrator, "audio", new ArrayDeque<>());
            ReflectionTestUtils.setField(orchestrator, "spans", new java.util.ArrayList<>());
            ReflectionTestUtils.setField(orchestrator, "audioSpool", spool);
            orchestrator.enableDiarizationFallback("queue_overflow", 0);
            orchestrator.submitChannels(0, system, microphone);
            assertArrayEquals(system, queue.remove());
            assertTrue(queue.isEmpty());
            assertEquals("queue_overflow", ReflectionTestUtils.getField(orchestrator, "diarizationFallbackReason"));
            assertEquals(0L, ReflectionTestUtils.getField(orchestrator, "fallbackStartSample"));
            spool.seal(2);
            assertArrayEquals(system, spool.read(0, 0, 2));
            assertArrayEquals(microphone, spool.read(1, 0, 2));
        }
    }

    @Test
    void channel_session_rejects_repeated_sequence_and_format_switch() throws Exception {
        var manager = new SessionManager(mock(SessionRegistry.class), new GatewayProperties(null, null, null),
                mock(NemotronAsrClient.class), mock(IntegrationProperties.class));
        Class<?> activeClass = Class.forName("ru.sttplatform.gateway.session.SessionManager$Active");
        var constructor = activeClass.getDeclaredConstructor(String.class);
        constructor.setAccessible(true);
        Object active = constructor.newInstance("session");
        var diarization = mock(DiarizationSession.class);
        var orchestrator = mock(Orchestrator.class);
        ReflectionTestUtils.setField(active, "diarization", diarization);
        ReflectionTestUtils.setField(active, "orchestrator", orchestrator);
        ReflectionTestUtils.setField(active, "phase", "live");
        ReflectionTestUtils.setField(active, "audioMode", "channels");
        ReflectionTestUtils.setField(manager, "current", active);

        byte[] pair = {1, 2, 11, 12, 3, 4, 13, 14};
        manager.liveAudioChannels("session", 0, pair);
        verify(diarization).liveAudio(new byte[]{1, 2, 3, 4});
        verify(orchestrator).submitChannels(0, new byte[]{1, 2, 3, 4}, new byte[]{11, 12, 13, 14});
        assertThrows(ApiException.class, () -> manager.liveAudioChannels("session", 0, pair));
        assertThrows(ApiException.class, () -> manager.liveAudio("session", 1, new byte[]{1, 2}));
        manager.liveAudioChannels("session", 1, pair);
        verify(orchestrator).submitChannels(2, new byte[]{1, 2, 3, 4}, new byte[]{11, 12, 13, 14});
    }

    @Test
    void degraded_diarization_keeps_dual_channel_audio_and_interview_actions_available() throws Exception {
        var manager = new SessionManager(mock(SessionRegistry.class), new GatewayProperties(null, null, null),
                mock(NemotronAsrClient.class), mock(IntegrationProperties.class));
        Class<?> activeClass = Class.forName("ru.sttplatform.gateway.session.SessionManager$Active");
        var constructor = activeClass.getDeclaredConstructor(String.class);
        constructor.setAccessible(true);
        Object active = constructor.newInstance("session");
        var diarization = mock(DiarizationSession.class);
        var orchestrator = mock(Orchestrator.class);
        ReflectionTestUtils.setField(active, "diarization", diarization);
        ReflectionTestUtils.setField(active, "orchestrator", orchestrator);
        ReflectionTestUtils.setField(active, "phase", "degraded");
        when(diarization.phase()).thenReturn("degraded");
        ReflectionTestUtils.setField(active, "audioMode", "channels");
        ReflectionTestUtils.setField(manager, "current", active);
        when(diarization.status("session")).thenReturn(ru.sttplatform.common.json.Json.map(
                "phase", "degraded", "fallback_reason", "queue_overflow", "fallback_start_sample", 2L));

        byte[] pair = {1, 2, 11, 12, 3, 4, 13, 14};
        manager.liveAudioChannels("session", 0, pair);
        manager.questionAsked("session");

        verify(diarization).liveAudio(new byte[]{1, 2, 3, 4});
        var ordered = inOrder(orchestrator);
        ordered.verify(orchestrator).submitChannels(0, new byte[]{1, 2, 3, 4}, new byte[]{11, 12, 13, 14});
        ordered.verify(orchestrator).enableDiarizationFallback("queue_overflow", 2L);
        verify(orchestrator).questionAsked();
        verify(orchestrator, never()).audioCaptureLost(anyString());
    }

    @Test
    void degraded_phase_without_an_authorized_reason_does_not_enable_fallback() throws Exception {
        var manager = new SessionManager(mock(SessionRegistry.class), new GatewayProperties(null, null, null),
                mock(NemotronAsrClient.class), mock(IntegrationProperties.class));
        Class<?> activeClass = Class.forName("ru.sttplatform.gateway.session.SessionManager$Active");
        var constructor = activeClass.getDeclaredConstructor(String.class);
        constructor.setAccessible(true);
        Object active = constructor.newInstance("session");
        var diarization = mock(DiarizationSession.class);
        var orchestrator = mock(Orchestrator.class);
        ReflectionTestUtils.setField(active, "diarization", diarization);
        ReflectionTestUtils.setField(active, "orchestrator", orchestrator);
        ReflectionTestUtils.setField(active, "phase", "degraded");
        ReflectionTestUtils.setField(active, "audioMode", "channels");
        ReflectionTestUtils.setField(manager, "current", active);
        when(diarization.phase()).thenReturn("degraded");
        when(diarization.status("session")).thenReturn(ru.sttplatform.common.json.Json.map(
                "phase", "degraded", "fallback_reason", "startup_timeout", "fallback_start_sample", 0L));

        manager.liveAudioChannels("session", 0, new byte[]{1, 2, 11, 12});

        verify(orchestrator, never()).enableDiarizationFallback(anyString(), anyLong());
        verify(orchestrator).submitChannels(0, new byte[]{1, 2}, new byte[]{11, 12});
    }

    @Test
    void status_poll_racing_with_audio_waits_until_the_fallback_boundary_is_accepted() throws Exception {
        var registry = mock(SessionRegistry.class);
        var manager = new SessionManager(registry, new GatewayProperties(null, null, null),
                mock(NemotronAsrClient.class), mock(IntegrationProperties.class));
        Class<?> activeClass = Class.forName("ru.sttplatform.gateway.session.SessionManager$Active");
        var constructor = activeClass.getDeclaredConstructor(String.class);
        constructor.setAccessible(true);
        Object active = constructor.newInstance("session");
        var diarization = mock(DiarizationSession.class);
        var orchestrator = mock(Orchestrator.class);
        var enteredDiarization = new CountDownLatch(1);
        var releaseDiarization = new CountDownLatch(1);
        doAnswer(call -> {
            enteredDiarization.countDown();
            assertTrue(releaseDiarization.await(3, TimeUnit.SECONDS));
            return null;
        }).when(diarization).liveAudio(any());
        ReflectionTestUtils.setField(active, "diarization", diarization);
        ReflectionTestUtils.setField(active, "orchestrator", orchestrator);
        ReflectionTestUtils.setField(active, "phase", "live");
        ReflectionTestUtils.setField(active, "audioMode", "channels");
        ReflectionTestUtils.setField(manager, "current", active);
        var fallbackStatus = ru.sttplatform.common.json.Json.map("phase", "degraded", "session_id", "session",
                "fallback_reason", "queue_overflow", "fallback_start_sample", 2L);
        when(registry.status("session")).thenReturn(fallbackStatus);
        when(diarization.status("session")).thenReturn(fallbackStatus);
        when(orchestrator.status()).thenReturn(java.util.Map.of());

        var submission = CompletableFuture.runAsync(() -> manager.liveAudioChannels("session", 0,
                new byte[]{1, 2, 11, 12, 3, 4, 13, 14}));
        assertTrue(enteredDiarization.await(3, TimeUnit.SECONDS));
        manager.status("session");
        verify(orchestrator, never()).enableDiarizationFallback(anyString(), anyLong());

        releaseDiarization.countDown();
        submission.get(3, TimeUnit.SECONDS);

        var ordered = inOrder(orchestrator);
        ordered.verify(orchestrator).submitChannels(0, new byte[]{1, 2, 3, 4}, new byte[]{11, 12, 13, 14});
        ordered.verify(orchestrator).enableDiarizationFallback("queue_overflow", 2L);
        verify(orchestrator, times(1)).enableDiarizationFallback(anyString(), anyLong());
    }

    @Test
    void capture_loss_stops_the_interview_without_authorizing_diarization_fallback() throws Exception {
        var registry = mock(SessionRegistry.class);
        var manager = new SessionManager(registry, new GatewayProperties(null, null, null),
                mock(NemotronAsrClient.class), mock(IntegrationProperties.class));
        Class<?> activeClass = Class.forName("ru.sttplatform.gateway.session.SessionManager$Active");
        var constructor = activeClass.getDeclaredConstructor(String.class);
        constructor.setAccessible(true);
        Object active = constructor.newInstance("session");
        var diarization = mock(DiarizationSession.class);
        var orchestrator = mock(Orchestrator.class);
        ReflectionTestUtils.setField(active, "diarization", diarization);
        ReflectionTestUtils.setField(active, "orchestrator", orchestrator);
        ReflectionTestUtils.setField(active, "phase", "live");
        ReflectionTestUtils.setField(active, "audioMode", "channels");
        ReflectionTestUtils.setField(manager, "current", active);
        var liveStatus = ru.sttplatform.common.json.Json.map("phase", "live", "session_id", "session");
        when(registry.status("session")).thenReturn(liveStatus);
        when(diarization.status("session")).thenReturn(liveStatus);
        when(diarization.phase()).thenReturn("live");
        when(orchestrator.status()).thenReturn(java.util.Map.of());

        manager.finish("session", "capture_error");

        verify(orchestrator).audioCaptureLost(anyString());
        verify(diarization).requestStop("capture_error");
        verify(orchestrator, never()).enableDiarizationFallback(anyString(), anyLong());
    }

    @Test
    void session_manager_passes_deferred_report_setting_to_analytics(@TempDir Path root) throws Exception {
        try (var stt = new ru.sttplatform.testsupport.MiniWsServer();
             var analytics = new ru.sttplatform.testsupport.MiniWsServer()) {
            var manager = new SessionManager(mock(SessionRegistry.class),
                    new GatewayProperties(stt.httpUrl(), analytics.httpUrl(), root.toString()),
                    mock(NemotronAsrClient.class), new IntegrationProperties(null, null));
            ReflectionTestUtils.setField(manager, "deferredFinalReport", true);
            try {
                manager.startTest("", false);
                var peer = analytics.awaitConnection(0, 3000);
                assertTrue(ru.sttplatform.testsupport.MiniWsServer.await(() -> !peer.texts.isEmpty(), 3000));
                var start = ru.sttplatform.common.json.Json.tree(peer.texts.get(0));
                assertTrue(start.path("deferredFinalReport").asBoolean());
            } finally { manager.shutdown(); }
        }
    }

}
