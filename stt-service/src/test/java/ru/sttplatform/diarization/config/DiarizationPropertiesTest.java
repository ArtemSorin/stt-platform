package ru.sttplatform.diarization.config;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class DiarizationPropertiesTest {
    @Test
    void defaults_to_320_frames_but_preserves_an_explicit_override() {
        var defaults = new DiarizationProperties(null, null, null, null, null, null, null, null, null);
        assertEquals(320, defaults.queueChunks());

        var configured = new DiarizationProperties(null, null, null, null, null, null, 64, null, null);
        assertEquals(64, configured.queueChunks());
    }
}
