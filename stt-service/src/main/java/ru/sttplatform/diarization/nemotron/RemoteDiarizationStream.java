package ru.sttplatform.diarization.nemotron;

import com.fasterxml.jackson.databind.JsonNode;
import ru.sttplatform.common.json.Json;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/** Stateful remote Nemotron transport. A failed operation is never replayed on an ambiguous stream. */
public final class RemoteDiarizationStream implements DiarizationStream {
    private static final HttpClient CLIENT = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private final String base;
    private final String token;
    private final String resource;
    private boolean failed, finished, closed;
    private double processed;
    private List<NemotronStream.Segment> segments = List.of();

    public RemoteDiarizationStream(String url, String token, String preset) {
        URI endpoint = URI.create(url);
        if (!("http".equals(endpoint.getScheme()) || "https".equals(endpoint.getScheme()))
                || endpoint.getHost() == null || endpoint.getUserInfo() != null
                || endpoint.getRawQuery() != null || endpoint.getRawFragment() != null)
            throw new IllegalArgumentException("Invalid remote diarization HTTP URL");
        base = url.replaceAll("/+$", "");
        this.token = token;
        String id = exchange("POST", "/streams", "application/json",
                HttpRequest.BodyPublishers.ofString(Json.write(Json.map("preset", preset))), true).path("id").asText();
        if (!id.matches("[A-Za-z0-9_-]{1,128}")) throw new IllegalStateException("Invalid remote diarization stream ID");
        resource = "/streams/" + id;
    }

    @Override public synchronized void push(float[] samples) {
        checkOpen();
        if (finished) throw new IllegalStateException("Remote diarization stream is finished");
        // Source floats are normalized signed PCM16; use the original integer code, including -32768.
        if (samples.length > 131_072) throw new IllegalArgumentException("Oversized diarization frame");
        ByteBuffer pcm = ByteBuffer.allocate(samples.length * 2).order(ByteOrder.LITTLE_ENDIAN);
        for (float sample : samples)
            pcm.putShort((short) Math.max(-32768, Math.min(32767, Math.round(sample * 32768))));
        update("/feed", HttpRequest.BodyPublishers.ofByteArray(pcm.array()));
    }

    @Override public synchronized void finish() {
        checkOpen();
        if (!finished) {
            update("/flush", HttpRequest.BodyPublishers.noBody());
            finished = true;
        }
    }

    @Override public synchronized double processedSeconds() { checkOpen(); return processed; }
    @Override public synchronized List<NemotronStream.Segment> segments() { checkOpen(); return segments; }

    @Override public synchronized void close() {
        if (closed) return;
        closed = true;
        try { exchange("DELETE", resource, "application/octet-stream", HttpRequest.BodyPublishers.noBody(), false); }
        catch (RuntimeException error) {
            // Cleanup should not replace the preceding inference failure.
            org.slf4j.LoggerFactory.getLogger(RemoteDiarizationStream.class).debug("Remote diarization cleanup failed", error);
        }
    }

    private void update(String path, HttpRequest.BodyPublisher body) {
        try {
            JsonNode reply = exchange("POST", resource + path, "application/octet-stream", body, true);
            JsonNode progress = reply.path("processedSeconds");
            double seconds = progress.asDouble(Double.NaN);
            if (!progress.isNumber() || !Double.isFinite(seconds) || seconds < processed || !reply.path("segments").isArray())
                throw new IllegalStateException("Invalid remote diarization progress");
            List<NemotronStream.Segment> rows = new ArrayList<>();
            for (JsonNode node : reply.path("segments")) {
                JsonNode start = node.path("start"), end = node.path("end"), speaker = node.path("speaker");
                if (!start.isNumber() || !end.isNumber() || !Double.isFinite(start.asDouble())
                        || !Double.isFinite(end.asDouble()) || start.asDouble() < 0 || end.asDouble() < start.asDouble()
                        || !speaker.isIntegralNumber() || !speaker.canConvertToInt() || speaker.asInt() < 0)
                    throw new IllegalStateException("Invalid remote diarization segment");
                var row = new NemotronStream.Segment();
                row.startTime = start.asDouble();
                row.endTime = end.asDouble();
                row.speaker = speaker.asInt();
                rows.add(row);
            }
            processed = seconds;
            segments = List.copyOf(rows);
        } catch (RuntimeException error) {
            failed = true;
            throw error;
        }
    }

    private void checkOpen() {
        if (failed || closed) throw new IllegalStateException("Remote diarization stream is unavailable");
    }

    private JsonNode exchange(String method, String path, String content, HttpRequest.BodyPublisher body, boolean json) {
        var request = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(8))
                .header("Content-Type", content).method(method, body);
        if (token != null && !token.isEmpty()) request.header("Authorization", "Bearer " + token);
        try {
            var response = CLIENT.send(request.build(), HttpResponse.BodyHandlers.ofString(java.nio.charset.StandardCharsets.UTF_8));
            if (response.statusCode() / 100 != 2)
                throw new IllegalStateException("Remote diarization HTTP " + response.statusCode());
            if (!json) return null;
            JsonNode result = Json.tree(response.body());
            if (result == null || !result.isObject()) throw new IllegalStateException("Invalid remote diarization response");
            return result;
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Remote diarization interrupted", error);
        } catch (IOException error) {
            throw new IllegalStateException("Remote diarization unavailable", error);
        }
    }
}
