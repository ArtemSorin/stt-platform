package ru.sttplatform.gateway.session;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import org.springframework.test.util.ReflectionTestUtils;
import static org.mockito.Mockito.*;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OrchestratorTest {
    @Test
    void audible_unconfirmed_audio_waits_for_a_real_role() {
        byte[] speech = {0x10, 0x27, 0x10, 0x27};
        assertTrue(Orchestrator.awaitsVoiceRole(10, speech, List.of()));
        assertTrue(Orchestrator.awaitsVoiceRole(10, speech,
                List.of(new Orchestrator.VoiceSpan(10, 12, "Кандидат", "1", true))));
        assertFalse(Orchestrator.awaitsVoiceRole(10, speech,
                List.of(new Orchestrator.VoiceSpan(10, 12, "Кандидат", "1", false))));
        assertFalse(Orchestrator.awaitsVoiceRole(10, new byte[4], List.of()));
    }

    @Test
    void a_later_unknown_frame_does_not_hold_a_confirmed_current_frame() {
        byte[] quiet = { (byte) 185, 0, (byte) 185, 0 };
        byte[] speech = {0x10, 0x27, 0x10, 0x27};
        assertFalse(Orchestrator.awaitsVoiceRole(10, quiet, List.of()));
        assertTrue(Orchestrator.awaitsVoiceRole(10, speech, List.of()));
        assertFalse(Orchestrator.awaitsVoiceRole(10, speech,
                List.of(new Orchestrator.VoiceSpan(10, 14, "Кандидат", "1", false))));
    }

    @Test
    void low_nonzero_background_advances_candidate_vad_without_admitting_other_or_unknown_speech() {
        var orchestrator = mock(Orchestrator.class, CALLS_REAL_METHODS);
        var detector = new ru.sttplatform.stt.integration.EndpointDetector(
                new ru.sttplatform.stt.integration.EndpointDetector.Config());
        ReflectionTestUtils.setField(orchestrator, "answerArmed", true);
        ReflectionTestUtils.setField(orchestrator, "candidateDetector", detector);
        ReflectionTestUtils.setField(orchestrator, "analyticsSendLock", new Object());
        ReflectionTestUtils.setField(orchestrator, "finalWords", List.of());
        ReflectionTestUtils.setField(orchestrator, "spans",
                List.of(new Orchestrator.VoiceSpan(1600, 2400, "Интервьюер 2", "other", false)));
        ReflectionTestUtils.setField(orchestrator, "preliminaryWords", Map.of());
        var peer = mock(ru.sttplatform.common.ws.WsPeer.class);
        when(peer.isOpen()).thenReturn(true);
        ReflectionTestUtils.setField(orchestrator, "interview", peer);

        byte[] roomNoise = new byte[1600];
        for (int i = 0; i < roomNoise.length; i += 2) roomNoise[i] = 100;
        byte[] speech = new byte[1600];
        java.util.Arrays.fill(speech, (byte) 30);
        ReflectionTestUtils.invokeMethod(orchestrator, "observeCandidateAudio", 0L, roomNoise, new byte[1600]);
        org.junit.jupiter.api.Assertions.assertEquals(50, detector.audioMs());
        ReflectionTestUtils.invokeMethod(orchestrator, "observeCandidateAudio", 800L, speech, new byte[1600]);
        ReflectionTestUtils.invokeMethod(orchestrator, "observeCandidateAudio", 1600L, roomNoise, new byte[1600]);
        org.junit.jupiter.api.Assertions.assertEquals(50, detector.audioMs());

        // A confirmed answer followed by a quiet captured pause must reach the analytics endpoint.
        ReflectionTestUtils.setField(orchestrator, "spans",
                List.of(new Orchestrator.VoiceSpan(2400, 4000, "Кандидат", "candidate", false)));
        for (long first = 2400; first < 4000; first += 800) {
            ReflectionTestUtils.invokeMethod(orchestrator, "observeCandidateAudio", first, speech, speech);
        }
        org.junit.jupiter.api.Assertions.assertEquals(
                ru.sttplatform.stt.integration.EndpointDetector.State.SPEAKING, detector.state());
        for (long first = 4000; first < 16800; first += 800) {
            ReflectionTestUtils.invokeMethod(orchestrator, "observeCandidateAudio", first, roomNoise, new byte[1600]);
        }
        org.junit.jupiter.api.Assertions.assertEquals(
                ru.sttplatform.stt.integration.EndpointDetector.State.ENDPOINT, detector.state());

    }

    @Test
    void other_voice_is_excluded_from_candidate_audio_in_both_channel_modes() {
        byte[] system = {1, 1, 2, 2, 3, 3, 4, 4};
        var spans = List.of(new Orchestrator.VoiceSpan(10, 14, "Кандидат", "candidate", false),
                new Orchestrator.VoiceSpan(11, 13, "Интервьюер 1", "other", false));
        byte[] expected = {1, 1, 0, 0, 0, 0, 4, 4};
        assertArrayEquals(expected, Orchestrator.gateCandidateAudio(10, system, spans, 10, true));
        assertArrayEquals(expected, Orchestrator.gateCandidateAudio(10, system, spans, 10, false));
    }

    @Test
    void candidate_gate_excludes_unconfirmed_and_pre_answer_audio() {
        byte[] system = {1, 1, 2, 2, 3, 3, 4, 4};
        var spans = List.of(new Orchestrator.VoiceSpan(10, 12, "Кандидат", "candidate", false),
                new Orchestrator.VoiceSpan(12, 14, "Кандидат", "candidate", true));
        assertArrayEquals(new byte[]{0, 0, 2, 2, 0, 0, 0, 0},
                Orchestrator.gateCandidateAudio(10, system, spans, 11, true));
    }

    @Test
    void rejects_preview_results_for_audio_already_covered_by_final_decision() {
        assertTrue(Orchestrator.isPreviewAtOrBeforeDecision(142_500, 144_429));
        assertTrue(Orchestrator.isPreviewAtOrBeforeDecision(144_429, 144_429));
        assertFalse(Orchestrator.isPreviewAtOrBeforeDecision(144_430, 144_429));
        assertFalse(Orchestrator.isPreviewAtOrBeforeDecision(10, 0));
    }

    @Test
    void test_mode_does_not_send_words_outside_an_enabled_answer_to_preview() {
        var orchestrator = mock(Orchestrator.class, CALLS_REAL_METHODS);
        ReflectionTestUtils.setField(orchestrator, "testCandidateEnabledRanges",
                List.of(new Orchestrator.SampleRange(16_000, 32_000)));
        assertFalse(Boolean.TRUE.equals(ReflectionTestUtils.invokeMethod(orchestrator, "testWordEnabled", Map.of("start", .2, "end", .4))));
        assertTrue(Boolean.TRUE.equals(ReflectionTestUtils.invokeMethod(orchestrator, "testWordEnabled", Map.of("start", 1.2, "end", 1.4))));
        assertFalse(Boolean.TRUE.equals(ReflectionTestUtils.invokeMethod(orchestrator, "testWordEnabled", Map.of("start", 2.2, "end", 2.4))));
    }

    @Test
    void live_whisper_accepts_only_confirmed_candidate_words() {
        var orchestrator = mock(Orchestrator.class, CALLS_REAL_METHODS);
        ReflectionTestUtils.setField(orchestrator, "omittedAudioRanges",
                List.of(new Orchestrator.SampleRange(2_000, 3_000)));
        ReflectionTestUtils.setField(orchestrator, "spans", List.of(
                new Orchestrator.VoiceSpan(0, 16_000, "Кандидат", "candidate", false),
                new Orchestrator.VoiceSpan(16_000, 32_000, "Интервьюер 2", "other", false),
                new Orchestrator.VoiceSpan(32_000, 48_000, "Кандидат", "candidate", true)));
        assertTrue(Boolean.TRUE.equals(ReflectionTestUtils.invokeMethod(orchestrator, "confirmedCandidateWord", 100L, 1000L)));
        assertFalse(Boolean.TRUE.equals(ReflectionTestUtils.invokeMethod(orchestrator, "confirmedCandidateWord", 2_500L, 2_900L)));
        assertFalse(Boolean.TRUE.equals(ReflectionTestUtils.invokeMethod(orchestrator, "confirmedCandidateWord", 17_000L, 18_000L)));
        assertFalse(Boolean.TRUE.equals(ReflectionTestUtils.invokeMethod(orchestrator, "confirmedCandidateWord", 33_000L, 34_000L)));
    }
}
