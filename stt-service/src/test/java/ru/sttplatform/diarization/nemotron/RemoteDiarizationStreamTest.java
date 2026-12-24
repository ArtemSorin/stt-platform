package ru.sttplatform.diarization.nemotron;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class RemoteDiarizationStreamTest {
    @Test void streamsExactPcmPreservesSnapshotAndCloses() throws Exception {
        var requests = new ArrayList<String>();
        var auth = new AtomicReference<String>();
        var pcm = new AtomicReference<byte[]>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            byte[] body = exchange.getRequestBody().readAllBytes();
            requests.add(exchange.getRequestMethod() + " " + path);
            auth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            String result;
            if (path.endsWith("/feed")) {
                pcm.set(body);
                result = "{\"processedSeconds\":0.16,\"segments\":[{\"start\":0.0,\"end\":0.16,\"speaker\":2}]}";
            } else if (path.endsWith("/flush")) {
                result = "{\"processedSeconds\":0.24,\"segments\":[{\"start\":0.0,\"end\":0.24,\"speaker\":2}]}";
            } else if (exchange.getRequestMethod().equals("DELETE")) {
                exchange.sendResponseHeaders(204, -1);
                exchange.close();
                return;
            } else {
                result = new String(body, StandardCharsets.UTF_8).contains("v3-streaming") ? "{\"id\":\"test-1\"}" : "{}";
            }
            byte[] output = result.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, output.length);
            exchange.getResponseBody().write(output);
            exchange.close();
        });
        server.start();
        try (var stream = new RemoteDiarizationStream("http://127.0.0.1:" + server.getAddress().getPort(),
                "test-secret", "v3-streaming")) {
            stream.push(new float[]{-1f, 0f, 32767 / 32768f});
            assertArrayEquals(new byte[]{0, (byte)128, 0, 0, (byte)255, 127}, pcm.get());
            assertEquals(0.16, stream.processedSeconds());
            assertEquals(2, stream.segments().get(0).speaker);
            stream.finish();
            stream.finish();
            assertEquals(0.24, stream.segments().get(0).endTime);
            assertThrows(IllegalStateException.class, () -> stream.push(new float[1]));
        } finally {
            server.stop(0);
        }
        assertEquals("Bearer test-secret", auth.get());
        assertEquals(java.util.List.of("POST /streams", "POST /streams/test-1/feed",
                "POST /streams/test-1/flush", "DELETE /streams/test-1"), requests);
    }

    @Test void failureInvalidatesStreamWithoutReplayingFrame() throws Exception {
        var feeds = new java.util.concurrent.atomic.AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            if (exchange.getRequestURI().getPath().endsWith("/feed")) {
                feeds.incrementAndGet();
                exchange.sendResponseHeaders(503, -1);
            } else if (exchange.getRequestMethod().equals("DELETE")) {
                exchange.sendResponseHeaders(204, -1);
            } else {
                var body = "{\"id\":\"test-2\"}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
            exchange.close();
        });
        server.start();
        try (var stream = new RemoteDiarizationStream("http://127.0.0.1:" + server.getAddress().getPort(), "", "v3-streaming")) {
            assertThrows(IllegalStateException.class, () -> stream.push(new float[1]));
            assertThrows(IllegalStateException.class, () -> stream.push(new float[1]));
            assertThrows(IllegalStateException.class, stream::segments);
        } finally {
            server.stop(0);
        }
        assertEquals(1, feeds.get());
    }
}
