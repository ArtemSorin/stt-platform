package ru.sttplatform.stt.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** Address of the local Nemotron ASR sidecar; no model is loaded in the JVM. */
@ConfigurationProperties(prefix = "nemotron-asr")
public record NemotronAsrProperties(String url) {
    public NemotronAsrProperties {
        url = url == null ? "" : url.trim();
    }

    public boolean configured() {
        return !url.isBlank();
    }
}
