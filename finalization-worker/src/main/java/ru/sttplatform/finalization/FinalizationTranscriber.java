package ru.sttplatform.finalization;

import com.fasterxml.jackson.databind.JsonNode;
import ru.sttplatform.common.json.Json;
import ru.sttplatform.gateway.session.FinalAnswerAssembler;
import ru.sttplatform.gateway.session.InterviewJournalReplay;
import ru.sttplatform.stt.transcript.ArchiveWave;
import ru.sttplatform.stt.transcript.FinalTranscriptBuilder;
import ru.sttplatform.stt.transcript.InterviewAudioSpool;
import ru.sttplatform.stt.transcript.PostInterviewAsr;
import ru.sttplatform.stt.transcript.WhisperFinalTranscript;
import ru.sttplatform.stt.nemotron.NemotronAsrClient;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Восстанавливает ответы из проверенного WAV и завершённого журнала интервью. */
public final class FinalizationTranscriber {
    private static final int RATE = 16000;

    /** @param answers итоговые ответы для аналитики
     * @param words слова итоговой транскрипции
     * @param source источник транскрипции
     * @param askedQuestions подтверждённые вопросы в порядке журнала */
    public record Result(List<Map<String, Object>> answers, List<Map<String, Object>> words, String source,
                         List<InterviewJournalReplay.AskedQuestion> askedQuestions) {}

    /** Выполняет итоговое распознавание и сопоставление со всеми принятыми ответами.
     * @param id ID интервью
     * @param wave проверенный WAV
     * @param journal завершённый журнал
     * @param input метаданные и резервный таймлайн потокового ASR
     * @param pcm временный путь для извлечения PCM
     * @param whisper клиент сервера распознавания
     * @return итоговый текст и ответы
     * @throws IOException при некорректных входах или недоступности распознавания
     * @throws InterruptedException если обработка прервана */
    public Result transcribe(String id, Path wave, Path journal, JsonNode input, Path pcm,
                             NemotronAsrClient whisper) throws IOException, InterruptedException {
        return transcribe(id, wave, journal, input, pcm, whisper, false);
    }

    /** Разрешает потоковый резерв только после исчерпания повторов итогового распознавания.
     * @param id ID интервью
     * @param wave проверенный WAV
     * @param journal завершённый журнал
     * @param input метаданные и резервный таймлайн потокового ASR
     * @param pcm временный путь для извлечения PCM
     * @param whisper клиент сервера распознавания
     * @param allowVoskOnlyFallback разрешить полностью резервную транскрипцию
     * @return итоговый текст и ответы
     * @throws IOException при некорректных входах или недоступности распознавания
     * @throws InterruptedException если обработка прервана */
    public Result transcribe(String id, Path wave, Path journal, JsonNode input, Path pcm,
                             NemotronAsrClient whisper, boolean allowVoskOnlyFallback)
            throws IOException, InterruptedException {
        int channels = input.path("channels").asInt();
        long samples = input.path("samples").asLong(-1);
        boolean testMode = input.path("testMode").asBoolean();
        boolean whisperFinal = "whisper".equals(input.path("finalBackend").asText());
        if (input.path("schemaVersion").asInt() != 1 || !id.equals(input.path("sessionId").asText()) || input.path("sampleRate").asInt() != RATE
                || (channels != 1 && channels != 2) || samples <= 0
                || (!whisperFinal && (!input.path("words").isArray() || !input.path("roles").isArray()))) throw new IOException("Некорректные данные записи");
        var intervals = new InterviewJournalReplay().read(journal, id, samples);
        ArchiveWave.extract(wave, pcm, channels, samples);
        try (var audio = InterviewAudioSpool.openExisting(pcm, channels == 2, samples)) {
            if (whisperFinal) {
                if (!(whisper instanceof ru.sttplatform.stt.nemotron.WhisperFinalClient))
                    throw new IOException("Whisper final endpoint is required for this archived job");
                var rows = WhisperFinalTranscript.decode(
                        audio, whisper, (done, total) -> {}, testMode,
                        WhisperFinalTranscript.archivedRoles(input.path("roles"), samples));
                List<FinalAnswerAssembler.Word> words = new ArrayList<>();
                for (var row : rows) words.add(new FinalAnswerAssembler.Word(String.valueOf(row.get("word")),
                        Math.round(((Number) row.get("start")).doubleValue() * RATE),
                        Math.round(((Number) row.get("end")).doubleValue() * RATE),
                        String.valueOf(row.get("role")), String.valueOf(row.get("source")), "whisper",
                        String.valueOf(row.get("role_status"))));
                List<Map<String,Object>> answers = new ArrayList<>();
                for (var answer : new FinalAnswerAssembler().assemble(intervals, words, testMode)) {
                    var q = answer.interval();
                    answers.add(Json.map("answerId", q.answerId(), "questionId", q.questionId(),
                            "followUpId", q.followUpId(), "attemptId", q.attemptId(), "text", answer.text(),
                            "skipped", q.start() == q.end() && answer.text().isBlank(),
                            "source", "whisper", "transcriptIncomplete", !answer.warnings().isEmpty()));
                }
                return new Result(List.copyOf(answers), rows, "whisper",
                        new InterviewJournalReplay().readAskedQuestions(journal, id, samples));
            }
            List<FinalTranscriptBuilder.SpeakerSpan> roles = new ArrayList<>();
            List<PostInterviewAsr.SpeechEvidence> evidence = new ArrayList<>();
            for (JsonNode row : input.path("roles")) {
                var role = Json.MAPPER.treeToValue(row, FinalTranscriptBuilder.SpeakerSpan.class);
                if (role.start() < 0 || role.end() <= role.start() || role.end() > samples)
                    throw new IOException("Некорректные границы диаризации");
                roles.add(role);
                evidence.add(new PostInterviewAsr.SpeechEvidence(0, role.start(), role.end()));
            }
            for (JsonNode row : input.path("words")) {
                if (!isStream(row.path("model").asText())) continue;
                long first = Math.round(row.path("start").asDouble(-1) * RATE);
                long last = Math.round(row.path("end").asDouble(-1) * RATE);
                int channel = "microphone".equals(row.path("source").asText()) ? 1 : 0;
                if (first < 0 || last < first || last > samples || channel >= channels)
                    throw new IOException("Некорректные границы слов потокового ASR");
                if (last > first) evidence.add(new PostInterviewAsr.SpeechEvidence(channel, first, last,
                        Math.max(1, Math.min(RATE / 5L, (last - first) / 2)), row.path("word").asText()));
            }
            var result = new PostInterviewAsr(audio).transcribe(evidence, whisper, (done, total) -> {},
                    PostInterviewAsr.HybridInput.from(input, samples));
            if (result.words().isEmpty() && !result.gaps().isEmpty() && !allowVoskOnlyFallback)
                throw new IOException("Nemotron ASR не обработал запись; требуется повтор");
            var builder = new FinalTranscriptBuilder();
            List<Map<String, Object>> rows = builder.build(audio, result.words(), roles, testMode);
            boolean fallbackComplete = true;
            boolean fallbackUsed = false;
            boolean legacyStream = java.util.stream.StreamSupport.stream(input.path("words").spliterator(), false)
                    .anyMatch(row -> "vosk".equals(row.path("model").asText()))
                    && java.util.stream.StreamSupport.stream(input.path("words").spliterator(), false)
                    .noneMatch(row -> "nemotron_stream".equals(row.path("model").asText()));
            String streamSource = legacyStream ? "vosk" : "nemotron_stream";
            for (var gap : result.gaps()) {
                List<PostInterviewAsr.Word> reserve = new ArrayList<>();
                for (JsonNode row : input.path("words")) {
                    if (!isStream(row.path("model").asText())) continue;
                    int channel = "microphone".equals(row.path("source").asText()) ? 1 : 0;
                    long first = Math.round(row.path("start").asDouble() * RATE);
                    long last = Math.round(row.path("end").asDouble() * RATE);
                    long midpoint = first + (last - first) / 2;
                    boolean covered = result.words().stream().anyMatch(word -> word.channel() == channel
                            && midpoint >= word.start() && midpoint < word.end());
                    if (channel == gap.channel() && midpoint >= gap.start() && midpoint < gap.end() && !covered)
                        reserve.add(new PostInterviewAsr.Word(channel, row.path("word").asText(), first, last, -1, null));
                }
                if (reserve.isEmpty()) {
                    fallbackComplete = false;
                    rows.add(Json.map("word", "[Аудио этого участка не распознано]",
                            "start", gap.start() / (double) RATE, "end", gap.end() / (double) RATE,
                            "role", testMode ? "Кандидат" : gap.channel() == 1 ? "Интервьюер 1" : "Не определено",
                            "source", gap.channel() == 1 ? "microphone" : testMode ? "test" : "system", "model", "unavailable",
                            "word_id", "gap:" + gap.channel() + ":" + gap.start(), "speaker_id", "gap", "status", "final"));
                } else {
                    fallbackUsed = true;
                    for (var row : builder.build(audio, reserve, roles, testMode)) {
                        row.put("role", row.get("role") + (legacyStream ? " (резерв Vosk)" : " (резерв Nemotron)"));
                        row.put("model", streamSource);
                        rows.add(row);
                    }
                }
            }
            if (allowVoskOnlyFallback && result.words().isEmpty() && (!fallbackUsed || !fallbackComplete))
                throw new IOException("Nemotron ASR недоступен, а потоковая транскрипция неполна");
            String source = result.gaps().isEmpty() ? (result.hybrid() ? "nemotron_hybrid" : "nemotron_batch")
                    : result.words().isEmpty() ? streamSource + "_fallback" : "mixed";
            List<FinalAnswerAssembler.Word> words = new ArrayList<>();
            for (var row : rows) words.add(new FinalAnswerAssembler.Word(String.valueOf(row.get("word")),
                    Math.round(((Number) row.get("start")).doubleValue() * RATE),
                    Math.round(((Number) row.get("end")).doubleValue() * RATE),
                    String.valueOf(row.get("role")), String.valueOf(row.get("source")), String.valueOf(row.get("model"))));
            List<Map<String, Object>> answers = new ArrayList<>();
            for (var answer : new FinalAnswerAssembler().assemble(intervals, words, testMode)) {
                var interval = answer.interval();
                answers.add(Json.map("answerId", interval.answerId(), "questionId", interval.questionId(),
                        "followUpId", interval.followUpId(), "attemptId", interval.attemptId(), "text", answer.text(),
                        "skipped", interval.start() == interval.end() && answer.text().isBlank(),
                        "source", source.endsWith("_fallback") ? streamSource : source,
                        "transcriptIncomplete", !answer.warnings().isEmpty()));
            }
            var asked = new InterviewJournalReplay().readAskedQuestions(journal, id, samples);
            return new Result(List.copyOf(answers), List.copyOf(rows), source, asked);
        }
    }

    private static boolean isStream(String model) {
        // Old queued jobs are still readable; no legacy recognizer is invoked.
        return "nemotron_stream".equals(model) || "vosk".equals(model);
    }
}
