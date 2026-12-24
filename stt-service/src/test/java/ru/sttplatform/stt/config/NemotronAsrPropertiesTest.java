package ru.sttplatform.stt.config;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class NemotronAsrPropertiesTest {
    @Test
    void trims_configured_url() {
        var config = new NemotronAsrProperties(" http://nemotron-asr:9000 ");
        assertEquals("http://nemotron-asr:9000", config.url());
        assertTrue(config.configured());
    }

    @Test
    void handles_missing_or_blank_url() {
        assertFalse(new NemotronAsrProperties(null).configured());
        assertFalse(new NemotronAsrProperties(" ").configured());
    }
}
