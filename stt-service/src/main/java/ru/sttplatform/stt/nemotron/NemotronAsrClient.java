package ru.sttplatform.stt.nemotron;

import org.springframework.stereotype.Component;
import ru.sttplatform.stt.config.NemotronAsrProperties;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/**
 * HTTP-клиент ASR-сервера Nemotron ASR ({@code /transcribe}, {@code /transcribe-json},
 * {@code /transcribe-json-vad}).
 *
 * @version 1.0.0
 */
@Component
@org.springframework.context.annotation.Primary
public class NemotronAsrClient {
    /**
     * Ответ Nemotron ASR-сервера.
     *
     * @param status HTTP-код
     * @param body тело ответа (UTF-8)
     * @version 1.0.0
     */
    public record Reply(int status, String body) {}

    private final NemotronAsrProperties props;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    /**
     * Создаёт клиент.
     *
     * @param props настройки Nemotron ASR
     */
    public NemotronAsrClient(NemotronAsrProperties props) {
        this.props = props;
    }

    /**
     * Настроен ли Nemotron ASR.
     *
     * @return {@code true}, если задан адрес
     */
    public boolean configured() {
        return props.configured();
    }

    /**
     * Базовый адрес ASR-сервера без завершающего слэша.
     *
     * @return адрес
     */
    public String baseUrl() {
        return props.url().replaceAll("/+$", "");
    }

    /**
     * Отвечает ли ASR-сервер на {@code GET /health}.
     *
     * @return {@code true}, если сервер принимает соединения
     */
    public boolean reachable() {
        if (!configured()) return false;
        try {
            HttpResponse<Void> r = http.send(HttpRequest.newBuilder(URI.create(baseUrl() + "/health"))
                    .timeout(Duration.ofSeconds(2)).GET().build(), HttpResponse.BodyHandlers.discarding());
            return r.statusCode() >= 200 && r.statusCode() < 300;
        } catch (IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * Отправляет сырой PCM 16 кГц / 16 бит / моно на указанный путь Nemotron ASR-сервера.
     *
     * @param path путь транскрипции, включая итоговый вариант с VAD
     * @param pcm байты PCM без WAV-заголовка
     * @return статус и тело ответа
     * @throws IOException при сетевой ошибке
     * @throws InterruptedException если поток прерван
     */
    public Reply post(String path, byte[] pcm) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl() + path))
                .timeout(Duration.ofSeconds(Math.min(7200L, 120L + 4L * (pcm.length / 32_000L))))
                .header("Content-Type", "application/octet-stream")
                .POST(HttpRequest.BodyPublishers.ofByteArray(pcm)).build();
        HttpResponse<String> r = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        return new Reply(r.statusCode(), r.body());
    }
}
