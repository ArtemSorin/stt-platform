package ru.sttplatform.stt.nemotron;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import ru.sttplatform.stt.config.NemotronAsrProperties;

/** Whisper supplies final transcription only. It shares the PCM transport, not the live endpoint. */
@Component("whisperFinalClient")
public class WhisperFinalClient extends NemotronAsrClient {
    public WhisperFinalClient(@Value("${WHISPER_URL:}") String url) {
        super(new NemotronAsrProperties(url));
    }
}
