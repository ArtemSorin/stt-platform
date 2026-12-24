package ru.sttplatform.stt.ws;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.AbstractWebSocketHandler;
import ru.sttplatform.common.json.Json;
import ru.sttplatform.stt.nemotron.stream.NemotronRealtime;

import java.io.IOException;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** /ws/stt передаёт PCM16/16 кГц в Nemotron; flush завершает фрагмент, eof завершает поток. */
@Component
public class SttWebSocketHandler extends AbstractWebSocketHandler {
    private static final Logger log = LoggerFactory.getLogger(SttWebSocketHandler.class);
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final Map<String, NemotronRealtime> sessions = new ConcurrentHashMap<>();
    private final String endpoint;
    private final String language;

    public SttWebSocketHandler(@Value("${nemotron-asr.url:http://127.0.0.1:9000}") String endpoint,
                               @Value("${nemotron-asr.language:ru-RU}") String language) {
        this.endpoint = endpoint == null || endpoint.isBlank() ? "http://127.0.0.1:9000" : endpoint;
        this.language = language;
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        var asr = new NemotronRealtime(client, endpoint, language,
                event -> sendEvent(session, event), error -> fail(session, error));
        sessions.put(session.getId(), asr);
        if (!session.isOpen()) {
            closeRecognition(session);
        }
    }

    @Override
    protected void handleBinaryMessage(WebSocketSession session, BinaryMessage message) {
        var asr = sessions.get(session.getId());
        if (asr != null) {
            var buffer = message.getPayload();
            byte[] pcm = new byte[buffer.remaining()];
            buffer.get(pcm);
            asr.accept(pcm);
        }
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) {
        var asr = sessions.get(session.getId());
        if (asr == null) return;
        switch (message.getPayload().trim()) {
            case "flush" -> asr.commit(false);
            case "eof" -> asr.commit(true);
            default -> { /* Других управляющих команд у /ws/stt нет. */ }
        }
    }

    @Override
    public void handleTransportError(WebSocketSession session, Throwable exception) {
        fail(session, exception);
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        closeRecognition(session);
    }

    private void sendEvent(WebSocketSession session, NemotronRealtime.Event event) {
        var result = Json.map("type", event.type(), "text", event.text(), "words", event.words());
        if (event.flush()) result.put("flush", true);
        if (event.eof()) result.put("eofAcknowledgedSamples", event.acknowledgedSamples());
        try {
            synchronized (session) {
                if (!session.isOpen()) return;
                session.sendMessage(new TextMessage(Json.write(result)));
                if (event.eof()) session.close(CloseStatus.NORMAL);
            }
        } catch (IOException error) {
            fail(session, error);
        } finally {
            if (event.eof()) closeRecognition(session);
        }
    }

    private void fail(WebSocketSession session, Throwable error) {
        log.warn("Ошибка потока Nemotron ASR {}: {}", session.getId(), error.toString());
        closeRecognition(session);
        try {
            synchronized (session) {
                if (session.isOpen()) {
                    try {
                        session.sendMessage(new TextMessage(Json.write(Json.map("type", "error",
                                "message", "Поток Nemotron ASR прерван"))));
                    } finally {
                        session.close(CloseStatus.SERVER_ERROR);
                    }
                }
            }
        } catch (IOException closeError) {
            log.debug("Не удалось закрыть WebSocket STT {}", session.getId(), closeError);
        }
    }

    private void closeRecognition(WebSocketSession session) {
        var asr = sessions.remove(session.getId());
        if (asr != null) asr.close();
    }
}
