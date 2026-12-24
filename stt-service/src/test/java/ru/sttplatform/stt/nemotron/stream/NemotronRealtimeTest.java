package ru.sttplatform.stt.nemotron.stream;

import org.junit.jupiter.api.Test;
import ru.sttplatform.common.json.Json;

import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class NemotronRealtimeTest {
    @Test
    void keeps_absolute_word_times_across_flush_even_with_following_audio_already_queued() throws Exception {
        var events = new ArrayList<NemotronRealtime.Event>();
        var errors = new ArrayList<Throwable>();
        var ws = mock(WebSocket.class);
        when(ws.sendText(anyString(), eq(true))).thenReturn(CompletableFuture.completedFuture(ws));
        when(ws.sendBinary(any(ByteBuffer.class), eq(true))).thenReturn(CompletableFuture.completedFuture(ws));
        try (var stream = new NemotronRealtime("ru-RU", events::add, errors::add)) {
            stream.onOpen(ws);
            stream.accept(new byte[32000]);
            stream.commit(false);
            stream.accept(new byte[32000]);
            stream.commit(true);
            stream.onEvent(Json.tree("""
                    {"type":"conversation.item.input_audio_transcription.delta","delta":"пр","transcript":"пр"}
                    """));
            stream.onEvent(Json.tree("""
                    {"type":"conversation.item.input_audio_transcription.delta","delta":"нет","transcript":"нет","words":[{"word":"нет","start":0.1,"end":0.4}]}
                    """));
            for (int i = 0; i < 2; i++) {
                stream.onEvent(Json.tree("""
                        {"type":"conversation.item.input_audio_transcription.completed","transcript":"да",
                         "words":[{"word":"да","start":0.2,"end":0.5,"confidence":0.8}]}
                        """));
                stream.onEvent(Json.tree("""
                        {"type":"input_audio_buffer.committed"}
                        """));
            }
            assertEquals("нет", events.get(1).text());
            assertEquals(0.1, events.get(1).words().get(0).start(), 0.0001);
            assertEquals(0.2, events.get(2).words().get(0).start(), 0.0001);
            assertTrue(events.get(3).flush());
            assertEquals(1.2, events.get(4).words().get(0).start(), 0.0001);
            assertEquals(0.8, events.get(4).words().get(0).confidence(), 0.0001);
            assertTrue(events.get(5).eof());
            assertTrue(errors.isEmpty());

            var order = inOrder(ws);
            order.verify(ws).sendText(contains("\"type\":\"session.update\""), eq(true));
            order.verify(ws).sendBinary(any(ByteBuffer.class), eq(true));
            order.verify(ws).sendText(contains("input_audio_buffer.commit"), eq(true));
            order.verify(ws).sendBinary(any(ByteBuffer.class), eq(true));
            order.verify(ws).sendText(contains("input_audio_buffer.commit"), eq(true));
        }
    }

    @Test
    void rejects_odd_frames_and_bounds_pending_audio_before_upstream_connects() {
        var errors = new ArrayList<Throwable>();
        try (var stream = new NemotronRealtime("ru-RU", ignored -> {}, errors::add)) {
            stream.accept(new byte[320001]);
            assertEquals(1, errors.size());
        }
        try (var stream = new NemotronRealtime("ru-RU", ignored -> {}, errors::add)) {
            stream.accept(new byte[320000]);
            assertEquals(1, errors.size());
            stream.accept(new byte[2]);
            assertEquals(2, errors.size());
        }
    }

    @Test
    void reports_upstream_error_once_and_drops_invalid_word_times() throws Exception {
        var events = new ArrayList<NemotronRealtime.Event>();
        var errors = new ArrayList<Throwable>();
        try (var stream = new NemotronRealtime("ru-RU", events::add, errors::add)) {
            stream.onEvent(Json.tree("""
                    {"type":"conversation.item.input_audio_transcription.completed","transcript":"да",
                     "words":[{"word":"да","start":-1,"end":0.5},{"word":"да","start":0.1,"end":0.5}]}
                    """));
            assertEquals(1, events.get(0).words().size());
            assertNull(events.get(0).words().get(0).confidence());
            stream.onEvent(Json.tree("{\"type\":\"error\",\"error\":{\"message\":\"unavailable\"}}"));
            stream.onError(mock(WebSocket.class), new IllegalStateException("duplicate"));
            assertEquals(1, errors.size());
            assertEquals("unavailable", errors.get(0).getMessage());
        }
    }
}
