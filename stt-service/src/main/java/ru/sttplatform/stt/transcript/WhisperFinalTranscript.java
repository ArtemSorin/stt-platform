package ru.sttplatform.stt.transcript;

import ru.sttplatform.stt.nemotron.NemotronAsrClient;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;

/** Final text is decoded from the original recording; no live ASR or speaker labels are consulted. */
public final class WhisperFinalTranscript {
    private WhisperFinalTranscript() {}

    public static List<Map<String,Object>> decode(InterviewAudioSpool audio, NemotronAsrClient whisper,
            BiConsumer<Integer,Integer> progress, boolean testMode) throws IOException, InterruptedException {
        var result = new PostInterviewAsr(audio).transcribe(List.of(), whisper, progress);
        if (!result.gaps().isEmpty()) throw new IOException("Whisper did not decode all recording intervals");
        List<Map<String,Object>> rows = new FinalTranscriptBuilder().build(audio, result.words(), List.of(), testMode);
        for (var row : rows) {
            row.put("model", "whisper");
            if ("system".equals(row.get("source"))) row.put("role_status", "channel_only");
            row.put("word_id", String.valueOf(row.get("word_id")).replace("nemotron_batch", "whisper"));
        }
        return List.copyOf(rows);
    }
}
