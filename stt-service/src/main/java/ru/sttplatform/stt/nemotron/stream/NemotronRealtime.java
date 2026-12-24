package ru.sttplatform.stt.nemotron.stream;

import com.fasterxml.jackson.databind.JsonNode;
import ru.sttplatform.common.json.Json;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Один поток PCM и одна независимая сессия Nemotron для каждого аудиоканала. */
public final class NemotronRealtime implements WebSocket.Listener, AutoCloseable {
    private static final int RATE = 16_000;
    private static final int MAX_PENDING_PCM = RATE * 2 * 10;
    private static final int MAX_EVENT_CHARS = 1_000_000;
    private static final int WAIT_SECONDS = 20;
    private final Consumer<Event> output;
    private final Consumer<Throwable> failure;
    private final String language;
    private final StringBuilder fragments = new StringBuilder();
    private final ArrayDeque<Commit> commits = new ArrayDeque<>();
    private CompletableFuture<WebSocket> tail;
    private WebSocket socket;
    private long submittedSamples;
    private long offsetSamples;
    private int pendingBytes;
    private String partial = "";
    private boolean closed;
    private boolean eofSent;

    public record Word(String word, double start, double end, Double confidence) {}
    public record Event(String type, String text, List<Word> words, boolean flush, boolean eof, long acknowledgedSamples) {}
    private record Commit(long samples, boolean eof, CompletableFuture<Void> acknowledged) {}

    public NemotronRealtime(HttpClient client, String endpoint, String language,
                            Consumer<Event> output, Consumer<Throwable> failure) {
        this(language, output, failure);
        URI base = URI.create(endpoint);
        String scheme = switch (base.getScheme()) {
            case "http", "ws" -> "ws";
            case "https", "wss" -> "wss";
            default -> throw new IllegalArgumentException("Адрес Nemotron ASR должен быть HTTP(S) или WS(S)");
        };
        URI path = URI.create(scheme + "://" + base.getRawAuthority() + "/v1/audio/transcriptions/realtime");
        client.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(5)).buildAsync(path, this)
                .orTimeout(6, TimeUnit.SECONDS).whenComplete((ws, error) -> {
                    if (error != null) {
                        fail(error);
                    }
                });
    }

    NemotronRealtime(String language, Consumer<Event> output, Consumer<Throwable> failure) {
        this.language = language;
        this.output = output;
        this.failure = failure;
        configure();
    }

    @Override
    public void onOpen(WebSocket ws) {
        synchronized (this) {
            if (closed) {
                ws.abort();
                return;
            }
            socket = ws;
            tailConnection.complete(ws);
        }
        ws.request(1);
    }

    // Все отправки идут в одном порядке, включая команды flush/eof.
    private final CompletableFuture<WebSocket> tailConnection = new CompletableFuture<>();

    private synchronized void configure() {
        tail = tailConnection.thenCompose(ws -> ws.sendText(Json.write(Map.of("type", "session.update",
                "session", Map.of("sample_rate", RATE, "language", language, "word_timestamps", true,
                        "automatic_punctuation", true, "endpointing_ms", 600))), true));
        tail.whenComplete((ws, error) -> { if (error != null) fail(error); });
    }

    public synchronized void accept(byte[] pcm) {
        if (closed || eofSent || pcm.length == 0) return;
        if ((pcm.length & 1) != 0 || pcm.length > MAX_PENDING_PCM - pendingBytes) {
            fail(new IllegalStateException("Некорректный PCM16 или очередь Nemotron ASR переполнена"));
            return;
        }
        pendingBytes += pcm.length;
        submittedSamples += pcm.length / 2;
        tail = tail.thenCompose(ws -> ws.sendBinary(ByteBuffer.wrap(pcm), true));
        tail.whenComplete((ws, error) -> {
            synchronized (this) { pendingBytes -= pcm.length; }
            if (error != null) fail(error);
        });
    }

    public synchronized void commit(boolean eof) {
        if (closed || eofSent) return;
        if (commits.size() >= 4) {
            fail(new IllegalStateException("Nemotron ASR не подтверждает завершение аудио"));
            return;
        }
        eofSent = eof;
        var ack = new CompletableFuture<Void>();
        commits.addLast(new Commit(submittedSamples, eof, ack));
        ack.orTimeout(WAIT_SECONDS, TimeUnit.SECONDS).whenComplete((result, error) -> {
            if (error != null) fail(error);
        });
        tail = tail.thenCompose(ws -> ws.sendText("{\"type\":\"input_audio_buffer.commit\"}", true));
        tail.whenComplete((ws, error) -> { if (error != null) fail(error); });
    }

    @Override
    public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
        try {
            if (data.length() > MAX_EVENT_CHARS - fragments.length())
                throw new IllegalStateException("Слишком большое сообщение Nemotron ASR");
            fragments.append(data);
            if (last) {
                String full = fragments.toString();
                fragments.setLength(0);
                onEvent(Json.tree(full));
            }
        } catch (IOException | RuntimeException error) {
            fail(error);
        } finally {
            if (!ws.isInputClosed()) ws.request(1);
        }
        return null;
    }

    synchronized void onEvent(JsonNode message) {
        if (closed) return;
        String type = message.path("type").asText();
        if (type.endsWith(".delta")) {
            partial = message.has("transcript") ? message.path("transcript").asText()
                    : partial + message.path("delta").asText();
            output.accept(new Event("partial", partial, timedWords(message), false, false, -1));
        } else if (type.endsWith(".completed")) {
            partial = "";
            output.accept(new Event("final", message.path("transcript").asText(), timedWords(message), false, false, -1));
        } else if ("input_audio_buffer.committed".equals(type)) {
            Commit commit = commits.pollFirst();
            if (commit == null) throw new IllegalStateException("Неожиданное подтверждение Nemotron ASR");
            offsetSamples = commit.samples();
            partial = "";
            commit.acknowledged().complete(null);
            // Upstream отправляет распознанные слова до отдельного подтверждения commit.
            output.accept(new Event("final", "", List.of(), !commit.eof(), commit.eof(), commit.samples()));
        } else if ("error".equals(type)) {
            fail(new IllegalStateException(message.path("error").path("message").asText("Ошибка Nemotron ASR")));
        }
    }

    private List<Word> timedWords(JsonNode message) {
        List<Word> words = new ArrayList<>();
        for (JsonNode word : message.path("words")) {
            String text = word.path("word").asText().trim();
            double start = word.path("start").asDouble(Double.NaN);
            double end = word.path("end").asDouble(Double.NaN);
            double confidence = word.path("confidence").asDouble(Double.NaN);
            if (!text.isEmpty() && start >= 0 && end >= start && Double.isFinite(end)) {
                double offset = offsetSamples / (double) RATE;
                words.add(new Word(text, offset + start, offset + end,
                        Double.isFinite(confidence) && confidence >= 0 ? confidence : null));
            }
        }
        return List.copyOf(words);
    }

    @Override
    public CompletionStage<?> onClose(WebSocket ws, int statusCode, String reason) {
        fail(new IllegalStateException("Nemotron ASR закрыл WebSocket: " + statusCode));
        return null;
    }

    @Override
    public void onError(WebSocket ws, Throwable error) { fail(error); }

    private synchronized void fail(Throwable error) {
        if (closed) return;
        close();
        failure.accept(error);
    }

    @Override
    public synchronized void close() {
        if (closed) return;
        closed = true;
        if (socket != null) socket.abort();
        tailConnection.cancel(false);
        for (Commit commit : commits) commit.acknowledged().cancel(false);
        commits.clear();
    }
}
