package ru.sttplatform.stt.transcript;

import com.fasterxml.jackson.databind.JsonNode;
import ru.sttplatform.stt.nemotron.NemotronAsrClient;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;

/** Final text is decoded from the original recording; speaker metadata never supplies words or ASR hints. */
public final class WhisperFinalTranscript {
    private WhisperFinalTranscript() {}

    /** Reads only validated speaker metadata, not archived live words or fallback labels. */
    public static List<FinalTranscriptBuilder.SpeakerSpan> archivedRoles(JsonNode roles, long samples) {
        if (!roles.isArray()) return List.of();
        List<FinalTranscriptBuilder.SpeakerSpan> result = new ArrayList<>();
        for (JsonNode row : roles) {
            var start = row.path("start");
            var end = row.path("end");
            if (!start.isIntegralNumber() || !start.canConvertToLong()
                    || !end.isIntegralNumber() || !end.canConvertToLong()
                    || !row.path("role").isTextual() || !row.path("speaker").isTextual()
                    || (row.has("fallback") && !row.path("fallback").isBoolean())) continue;
            var span = new FinalTranscriptBuilder.SpeakerSpan(start.longValue(), end.longValue(),
                    row.path("role").textValue(), row.path("speaker").textValue(), row.path("fallback").asBoolean());
            if (confirmed(span, samples)) result.add(span);
        }
        return List.copyOf(result);
    }

    private static boolean confirmed(FinalTranscriptBuilder.SpeakerSpan span, long samples) {
        return !span.fallback() && span.start() >= 0 && span.end() > span.start() && span.end() <= samples
                && span.speaker() != null && !span.speaker().isBlank()
                && !"unknown".equalsIgnoreCase(span.speaker()) && !"null".equalsIgnoreCase(span.speaker())
                && ("Кандидат".equals(span.role()) || "Интервьюер".equals(span.role())
                    || (span.role() != null && span.role().matches("Интервьюер [1-9][0-9]*")));
    }

    public static List<Map<String,Object>> decode(InterviewAudioSpool audio, NemotronAsrClient whisper,
            BiConsumer<Integer,Integer> progress, boolean testMode,
            List<FinalTranscriptBuilder.SpeakerSpan> roles) throws IOException, InterruptedException {
        var result = new PostInterviewAsr(audio).transcribe(List.of(), whisper, progress);
        if (!result.gaps().isEmpty()) throw new IOException("Whisper did not decode all recording intervals");
        var confirmed = roles.stream().filter(span -> confirmed(span, audio.samples())).toList();
        List<Map<String,Object>> rows = new FinalTranscriptBuilder().build(audio, result.words(), confirmed, testMode, true);
        for (var row : rows) {
            row.put("model", "whisper");
            if (confirmed.isEmpty() && "system".equals(row.get("source"))) row.put("role_status", "channel_only");
            row.put("word_id", String.valueOf(row.get("word_id")).replace("nemotron_batch", "whisper"));
        }
        return List.copyOf(rows);
    }
}
