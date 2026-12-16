package ru.sttplatform.stt.nemotron.stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** Сквозная проверка с настоящим ASR. На вход подаётся синтетический русский PCM16, моно, 16 кГц. */
@EnabledIfEnvironmentVariable(named = "NEMOTRON_REALTIME_TEST_PCM", matches = ".+")
class NemotronRealtimeSmokeTest {
    @Test
    void recognizes_two_fragments_with_absolute_model_word_times() throws Exception {
        byte[] pcm = Files.readAllBytes(Path.of(System.getenv("NEMOTRON_REALTIME_TEST_PCM")));
        String endpoint = System.getenv().getOrDefault("NEMOTRON_REALTIME_TEST_URL", "http://127.0.0.1:9000");
        var events = new LinkedBlockingQueue<TimedEvent>();
        var errors = new LinkedBlockingQueue<Throwable>();
        var words = new ArrayList<NemotronRealtime.Word>();
        double duration = pcm.length / 32000.0;
        try (var stream = new NemotronRealtime(HttpClient.newHttpClient(), endpoint, "ru-RU", event -> events.add(new TimedEvent(event, System.nanoTime())), errors::add)) {
            for (int fragment = 0; fragment < 2; fragment++) {
                long sentFirst = System.nanoTime();
                for (int start = 0; start < pcm.length; start += 3200) {
                    stream.accept(Arrays.copyOfRange(pcm, start, Math.min(start + 3200, pcm.length)));
                    Thread.sleep(100);
                }
                long sentCommit = System.nanoTime();
                stream.commit(fragment == 1);
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(25);
                words.clear();
                boolean finished = false;
                long partialMs = -1;
                while (System.nanoTime() < deadline) {
                    assertTrue(errors.isEmpty(), () -> String.valueOf(errors.peek()));
                    var timed = events.poll(250, TimeUnit.MILLISECONDS);
                    if (timed == null) continue;
                    var event = timed.event();
                    if ("partial".equals(event.type()) && partialMs < 0)
                        partialMs = TimeUnit.NANOSECONDS.toMillis(timed.received() - sentFirst);
                    if ("final".equals(event.type())) words.addAll(event.words());
                    if (event.flush() || event.eof()) {
                        finished = true;
                        System.out.printf("Nemotron live PCM fragment=%d firstPartialMs=%d commitAckMs=%d words=%d%n",
                                fragment + 1, partialMs, TimeUnit.NANOSECONDS.toMillis(timed.received() - sentCommit), words.size());
                        break;
                    }
                }
                assertTrue(finished, "ASR did not acknowledge commit");
                assertTrue(words.stream().anyMatch(word -> word.word().matches(".*[А-Яа-яЁё].*")),
                        "ASR did not return Russian words with real timestamps");
                double offset = fragment * duration;
                assertTrue(words.stream().allMatch(word -> word.start() >= offset && word.end() <= offset + duration + .25));
            }
        }
    }
    private record TimedEvent(NemotronRealtime.Event event, long received) {}
}
