package ru.sttplatform.stt.ws;

import org.junit.jupiter.api.Test;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

import static org.mockito.Mockito.*;

class SttWebSocketHandlerTest {
    @Test
    void drops_late_pcm_and_eof_for_disconnected_client() throws Exception {
        var handler = new SttWebSocketHandler("http://127.0.0.1:9000", "ru-RU");
        var session = mock(WebSocketSession.class);
        when(session.getId()).thenReturn("disconnected");
        handler.handleBinaryMessage(session, new BinaryMessage(new byte[]{0, 0}));
        handler.handleTextMessage(session, new TextMessage("eof"));
        verify(session, never()).sendMessage(any());
    }
}
