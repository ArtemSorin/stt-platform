package ru.sttplatform.gateway;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;
import ru.sttplatform.diarization.session.DiarizationSession;
import ru.sttplatform.diarization.session.SessionRegistry;
import ru.sttplatform.gateway.clients.ApiException;
import ru.sttplatform.gateway.config.GatewayProperties;
import ru.sttplatform.gateway.session.Orchestrator;
import ru.sttplatform.gateway.session.SessionManager;
import ru.sttplatform.stt.integration.IntegrationProperties;
import ru.sttplatform.stt.nemotron.NemotronAsrClient;

import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SessionManagerLifecycleTest {
    @TempDir Path temp;

    @Test
    void new_interview_starts_after_old_capture_is_closed_even_while_its_report_is_pending() throws Exception {
        var registry = mock(SessionRegistry.class);
        var manager = manager(registry);
        var previous = active("old", true);
        var oldOrchestrator = mock(Orchestrator.class);
        var oldDiarization = mock(DiarizationSession.class);
        when(oldOrchestrator.finalizationQueued()).thenReturn(true);
        when(oldDiarization.terminal()).thenReturn(true);
        ReflectionTestUtils.setField(previous, "orchestrator", oldOrchestrator);
        ReflectionTestUtils.setField(previous, "diarization", oldDiarization);
        ReflectionTestUtils.setField(manager, "current", previous);

        var next = mock(DiarizationSession.class);
        when(next.id()).thenReturn("new-session");
        when(next.status("new-session")).thenReturn(Map.of("session_id", "new-session", "phase", "enrolling"));
        when(registry.start()).thenReturn(next);

        Map<String, Object> status = manager.start();
        assertEquals("new-session", status.get("session_id"));
        verify(registry).start();
        verify(oldDiarization, never()).requestStop("server_shutdown");
    }

    @Test
    void durable_report_handoff_does_not_allow_a_second_live_capture_before_old_resources_close() throws Exception {
        var manager = manager(mock(SessionRegistry.class));
        var previous = active("old", false);
        var oldOrchestrator = mock(Orchestrator.class);
        when(oldOrchestrator.finalizationQueued()).thenReturn(true);
        ReflectionTestUtils.setField(previous, "orchestrator", oldOrchestrator);
        ReflectionTestUtils.setField(manager, "current", previous);

        ApiException conflict = assertThrows(ApiException.class, manager::start);
        assertEquals(409, conflict.code());
    }

    private SessionManager manager(SessionRegistry registry) {
        return new SessionManager(registry,
                new GatewayProperties("http://stt.invalid", "http://analytics.invalid",
                        temp.resolve("runs").toString(), temp.resolve("audio").toString()),
                mock(NemotronAsrClient.class), new IntegrationProperties(null, null));
    }

    private static Object active(String id, boolean done) throws Exception {
        Class<?> type = Class.forName(SessionManager.class.getName() + "$Active");
        var constructor = type.getDeclaredConstructor(String.class);
        constructor.setAccessible(true);
        Object active = constructor.newInstance(id);
        ReflectionTestUtils.setField(active, "done", done);
        return active;
    }
}
