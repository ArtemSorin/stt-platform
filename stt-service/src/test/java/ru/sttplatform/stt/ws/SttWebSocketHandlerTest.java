package ru.sttplatform.stt.ws;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import ru.sttplatform.common.json.Json;
import ru.sttplatform.testsupport.MiniWsServer;

import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static ru.sttplatform.testsupport.MiniWsServer.await;

class SttWebSocketHandlerTest {
    @Test
    void proxies_isolated_pcm_channels_and_waits_for_upstream_completion_before_eof() throws Exception {
        try (var backend = new MiniWsServer()) {
            var handler = new SttWebSocketHandler(backend.httpUrl(), "ru-RU");
            var candidate = mock(WebSocketSession.class);
            var interviewer = mock(WebSocketSession.class);
            when(candidate.getId()).thenReturn("candidate");
            when(interviewer.getId()).thenReturn("interviewer");
            when(candidate.isOpen()).thenReturn(true);
            when(interviewer.isOpen()).thenReturn(true);
            var received = new CopyOnWriteArrayList<JsonNode>();
            var ended = new AtomicBoolean();
            doAnswer(call -> {
                received.add(Json.tree(((TextMessage) call.getArgument(0)).getPayload()));
                return null;
            }).when(candidate).sendMessage(any(TextMessage.class));
            doAnswer(call -> { ended.set(true); return null; }).when(candidate).close(CloseStatus.NORMAL);
            try {
                handler.afterConnectionEstablished(candidate);
                var first = backend.awaitConnection(0, 3000);
                handler.afterConnectionEstablished(interviewer);
                var second = backend.awaitConnection(1, 3000);
                assertEquals("/v1/audio/transcriptions/realtime", first.path);
                assertEquals("/v1/audio/transcriptions/realtime", second.path);
                assertTrue(await(() -> !first.texts.isEmpty() && !second.texts.isEmpty(), 3000));
                assertTrue(Json.tree(first.texts.get(0)).path("session").path("word_timestamps").asBoolean());
                handler.handleBinaryMessage(candidate, new BinaryMessage(new byte[]{1, 2}));
                handler.handleBinaryMessage(interviewer, new BinaryMessage(new byte[]{3, 4}));
                handler.handleTextMessage(candidate, new TextMessage("eof"));
                assertTrue(await(() -> first.texts.size() == 2 && !second.binaries.isEmpty(), 3000));
                assertArrayEquals(new byte[]{1, 2}, first.binaries.get(0));
                assertArrayEquals(new byte[]{3, 4}, second.binaries.get(0));
                assertFalse(ended.get());
                first.sendText("""
                        {"type":"conversation.item.input_audio_transcription.completed","transcript":"раз",
                         "words":[{"word":"раз","start":0.0,"end":0.00006}]}
                        """);
                first.sendText("{\"type\":\"input_audio_buffer.committed\"}");
                assertTrue(await(ended::get, 3000));
                assertEquals("раз", received.get(0).path("words").get(0).path("word").asText());
                verify(interviewer, never()).sendMessage(any());
            } finally {
                handler.afterConnectionClosed(candidate, CloseStatus.NORMAL);
                handler.afterConnectionClosed(interviewer, CloseStatus.NORMAL);
            }
        }
    }
}
