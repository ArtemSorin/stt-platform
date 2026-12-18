package ru.sttplatform.stt.transcript;

import com.fasterxml.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ru.sttplatform.common.json.Json;
import ru.sttplatform.stt.nemotron.NemotronAsrClient;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.BiConsumer;

/** Распознаёт полную запись по каналам и повторяет непокрытые участки речи с отдельным контекстом. */
public final class PostInterviewAsr {
    private static final Logger log = LoggerFactory.getLogger(PostInterviewAsr.class);
    private static final int RATE = 16_000;
    static final long BLOCK_SAMPLES = 120L * RATE;
    private static final long MIN_RETRY = 12L * RATE;
    private static final long ALIGNMENT_TOLERANCE = RATE / 10L;
    private static final long CONTEXT = RATE / 2L;
    private static final String TRANSCRIBE_PATH = "/transcribe-json";
    private static final String TRANSCRIBE_VAD_PATH = "/transcribe-json-vad";
    private final InterviewAudioSpool audio;

    /** @param audio закрытая запись интервью */
    public PostInterviewAsr(InterviewAudioSpool audio) { this.audio = audio; }

    /** Обрабатывает каналы с VAD и повторяет непокрытые признаки речи без фильтра.
     * @param evidence признаки речи из потокового ASR и диаризации
     * @param client локальный Nemotron ASR
     * @param progress число завершённых каналов и их общее число
     * @return слова, обработанные участки и нераспознанные интервалы
     * @throws IOException при ошибке чтения исходной записи
     * @throws InterruptedException если запрос прерван
     */
    public Result transcribe(List<SpeechEvidence> evidence, NemotronAsrClient client,
                             BiConsumer<Integer, Integer> progress) throws IOException, InterruptedException {
        return transcribe(evidence, client, progress, null);
    }

    /** Uses trusted system finals and repairs known holes, with full system fallback on failure. */
    public Result transcribe(List<SpeechEvidence> evidence, NemotronAsrClient client,
                             BiConsumer<Integer, Integer> progress, HybridInput hybrid)
            throws IOException, InterruptedException {
        List<Word> words = new ArrayList<>();
        List<Chunk> chunks = new ArrayList<>();
        List<Gap> gaps = new ArrayList<>();
        boolean useHybrid = hybrid != null && audio.channels() == 2 && hybrid.samples() == audio.samples();
        progress.accept(0, audio.channels());
        for (int channel = 0; channel < audio.channels(); channel++) {
            if (channel == 0 && useHybrid) {
                words.addAll(hybrid.words());
                for (Range range : hybrid.missing()) {
                    for (long first = range.start(); first < range.end(); first += BLOCK_SAMPLES) {
                        process(0, first, Math.min(first + BLOCK_SAMPLES, range.end()),
                                evidence, client, words, chunks, gaps, false);
                    }
                }
                // Speaker/stream evidence can reveal a missing region even after a successful EOF.
                for (Interval missing : uncoveredEvidence(0, evidence, words)) {
                    for (long first = missing.start(); first < missing.end(); first += BLOCK_SAMPLES) {
                        process(0, first, Math.min(first + BLOCK_SAMPLES, missing.end()),
                                evidence, client, words, chunks, gaps, false);
                    }
                }
                addUnresolvedEvidenceGaps(0, evidence, words, gaps);
                if (gaps.isEmpty()) {
                    progress.accept(1, audio.channels());
                    continue;
                }
                // Do not publish a partially repaired system timeline in place of the baseline.
                useHybrid = false;
                words.clear();
                chunks.clear();
                gaps.clear();
            }
            if (audio.samples() > 0) {
                // Read every sample, but bound the finalizer heap and preserve context across block seams.
                for (long first = 0; first < audio.samples(); first += BLOCK_SAMPLES) {
                    process(channel, first, Math.min(first + BLOCK_SAMPLES, audio.samples()),
                            evidence, client, words, chunks, gaps, true);
                }
                for (Interval missing : uncoveredEvidence(channel, evidence, words)) {
                    log.warn("ASR не покрыл признаки речи в канале {} на участке {}–{} с; повтор отдельно",
                            channel, missing.start() / (double) RATE, missing.end() / (double) RATE);
                    for (long first = missing.start(); first < missing.end(); first += BLOCK_SAMPLES) {
                        process(channel, first, Math.min(first + BLOCK_SAMPLES, missing.end()),
                                evidence, client, words, chunks, gaps, false);
                    }
                }
                addUnresolvedEvidenceGaps(channel, evidence, words, gaps);
            }
            progress.accept(channel + 1, audio.channels());
        }
        sortAndDeduplicate(words);
        return new Result(List.copyOf(words), List.copyOf(chunks), coalesceGaps(gaps), useHybrid);
    }

    private void process(int channel, long start, long end, List<SpeechEvidence> evidence, NemotronAsrClient client,
                         List<Word> words, List<Chunk> chunks, List<Gap> gaps, boolean vadFilter)
            throws IOException, InterruptedException {
        long readStart = Math.max(0, start - CONTEXT), readEnd = Math.min(audio.samples(), end + CONTEXT);
        boolean speech = evidence.stream().anyMatch(s -> s.channel() == channel
                && Math.min(end, s.end()) - Math.max(start, s.start()) >= s.minimumOverlap());
        IOException failure = null;
        List<Word> found = null;
        boolean disconnected = false;
        int index = chunks.size();
        byte[] pcm = audio.read(channel, readStart, readEnd);
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                NemotronAsrClient.Reply reply = client.post(vadFilter ? TRANSCRIBE_VAD_PATH : TRANSCRIBE_PATH, pcm);
                if (reply.status() != 200) throw new IOException("Nemotron ASR ответил HTTP " + reply.status());
                found = parse(reply.body(), channel, index, readStart, readEnd, start, end);
                if (found.isEmpty() && speech && !vadFilter)
                    throw new IOException("Nemotron ASR не распознал участок с признаками речи");
                failure = null;
                break;
            } catch (IOException | IllegalArgumentException error) {
                failure = new IOException("Канал " + channel + " [" + start / (double) RATE + "–"
                        + end / (double) RATE + " с]: " + error.getMessage(), error);
                if (error instanceof java.net.ConnectException) { disconnected = true; break; }
            }
        }
        if (failure != null) {
            if (!disconnected && end - start > MIN_RETRY) {
                long middle = start + (end - start) / 2;
                log.warn("Nemotron ASR не обработал канал {} на участке {}–{} с; повтор по частям", channel, start / (double) RATE, end / (double) RATE);
                process(channel, start, middle, evidence, client, words, chunks, gaps, vadFilter);
                process(channel, middle, end, evidence, client, words, chunks, gaps, vadFilter);
            } else {
                log.error("Nemotron ASR не обработал канал {} на участке {}–{} с; используется резерв", channel, start / (double) RATE, end / (double) RATE, failure);
                gaps.add(new Gap(channel, start, end));
                chunks.add(new Chunk(channel, start, end, 0));
            }
            return;
        }
        for (Word word : found) {
            int previous = words.size() - 1;
            if (previous >= 0 && duplicate(words.get(previous), word)) {
                Word old = words.get(previous);
                if (word.confidence() != null && (old.confidence() == null || word.confidence() > old.confidence())) words.set(previous, word);
            } else words.add(word);
        }
        chunks.add(new Chunk(channel, start, end, found.size()));
    }

    private List<Interval> uncoveredEvidence(int channel, List<SpeechEvidence> evidence, List<Word> words) {
        List<Interval> intervals = evidence.stream()
                .filter(item -> item.channel() == channel)
                .filter(item -> !covered(item, evidence, words))
                .map(item -> new Interval(Math.max(0, item.start()), Math.min(audio.samples(), item.end())))
                .filter(item -> item.end() > item.start())
                .sorted(Comparator.comparingLong(Interval::start).thenComparingLong(Interval::end))
                .toList();
        if (intervals.isEmpty()) return List.of();

        List<Interval> merged = new ArrayList<>();
        long start = intervals.get(0).start(), end = intervals.get(0).end();
        for (int i = 1; i < intervals.size(); i++) {
            Interval next = intervals.get(i);
            if (next.start() <= end + 2 * CONTEXT) end = Math.max(end, next.end());
            else { merged.add(new Interval(start, end)); start = next.start(); end = next.end(); }
        }
        merged.add(new Interval(start, end));
        return merged;
    }

    private static boolean covered(SpeechEvidence evidence, List<SpeechEvidence> all, List<Word> words) {
        long required = Math.max(1, evidence.minimumOverlap());
        if (evidence.streamWord().isEmpty()) {
            // Диаризация подтверждает речь интервалом, который может содержать несколько коротких слов.
            var matching = words.stream().filter(word -> word.channel() == evidence.channel()
                    && word.start() < evidence.end() && word.end() > evidence.start())
                    .sorted(Comparator.comparingLong(Word::start)).toList();
            long coveredUntil = evidence.start();
            long coveredSamples = 0;
            for (Word word : matching) {
                long first = Math.max(coveredUntil, word.start());
                long last = Math.min(evidence.end(), word.end());
                if (last <= first) continue;
                coveredSamples += last - first;
                if (coveredSamples >= required) return true;
                coveredUntil = last;
            }
            return false;
        }
        for (Word word : words) {
            if (word.channel() != evidence.channel()) continue;
            if (overlap(word, evidence) >= required) return true;
            if (Math.abs(word.start() - evidence.start()) > ALIGNMENT_TOLERANCE
                    || Math.abs(word.end() - evidence.end()) > ALIGNMENT_TOLERANCE
                    || !evidence.streamWord().equals(normalized(word.text()))) continue;
            // Live and batch sometimes put the same word in neighboring encoder frames.
            // Do not use that tolerance to hide the loss of a nearby repeat already covered by this word.
            boolean anchoredElsewhere = all.stream().anyMatch(other -> other != evidence
                    && other.channel() == evidence.channel() && evidence.streamWord().equals(other.streamWord())
                    && overlap(word, other) >= Math.max(1, other.minimumOverlap()));
            if (!anchoredElsewhere) return true;
        }
        return false;
    }

    private static long overlap(Word word, SpeechEvidence evidence) {
        return Math.min(word.end(), evidence.end()) - Math.max(word.start(), evidence.start());
    }

    private static String normalized(String text) {
        if (text == null) return "";
        return java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFKC)
                .toLowerCase(java.util.Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]+", "");
    }

    private void addUnresolvedEvidenceGaps(int channel, List<SpeechEvidence> evidence, List<Word> words, List<Gap> gaps) {
        for (SpeechEvidence item : evidence) {
            if (item.channel() != channel || covered(item, evidence, words)) continue;
            long start = Math.max(0, item.start()), end = Math.min(audio.samples(), item.end());
            if (end <= start || gaps.stream().anyMatch(gap -> gap.channel() == channel
                    && gap.start() <= start && gap.end() >= end)) continue;
            gaps.add(new Gap(channel, start, end));
        }
    }

    private static void sortAndDeduplicate(List<Word> words) {
        words.sort(Comparator.comparingInt(Word::channel).thenComparingLong(Word::start)
                .thenComparingLong(Word::end));
        List<Word> unique = new ArrayList<>();
        for (Word word : words) {
            int duplicateIndex = -1;
            for (int i = unique.size() - 1; i >= 0; i--) {
                Word candidate = unique.get(i);
                if (candidate.end() <= word.start()) break;
                if (duplicate(candidate, word)) { duplicateIndex = i; break; }
            }
            if (duplicateIndex < 0) unique.add(word);
            else {
                Word old = unique.get(duplicateIndex);
                if (word.confidence() != null && (old.confidence() == null || word.confidence() > old.confidence()))
                    unique.set(duplicateIndex, word);
            }
        }
        words.clear();
        words.addAll(unique);
    }

    private static List<Gap> coalesceGaps(List<Gap> gaps) {
        List<Gap> ordered = gaps.stream().sorted(Comparator.comparingInt(Gap::channel)
                .thenComparingLong(Gap::start).thenComparingLong(Gap::end)).toList();
        if (ordered.isEmpty()) return List.of();
        List<Gap> merged = new ArrayList<>();
        Gap current = ordered.get(0);
        for (int i = 1; i < ordered.size(); i++) {
            Gap next = ordered.get(i);
            if (next.channel() == current.channel() && next.start() <= current.end())
                current = new Gap(current.channel(), current.start(), Math.max(current.end(), next.end()));
            else { merged.add(current); current = next; }
        }
        merged.add(current);
        return List.copyOf(merged);
    }

    private record Interval(long start, long end) {}

    private static List<Word> parse(String body, int channel, int chunk, long readStart, long readEnd,
                                    long coreStart, long coreEnd) throws IOException {
        JsonNode root = Json.tree(body);
        if (root == null || !root.path("words").isArray()) throw new IOException("Nemotron ASR не вернул массив слов");
        List<Word> result = new ArrayList<>();
        for (JsonNode word : root.path("words")) {
            String text = word.path("word").asText("").trim();
            if (text.isBlank() || !word.path("start").isNumber() || !word.path("end").isNumber())
                throw new IOException("Некорректное слово Nemotron ASR");
            double start = readStart + word.path("start").asDouble() * RATE;
            double end = readStart + word.path("end").asDouble() * RATE;
            if (!Double.isFinite(start) || !Double.isFinite(end) || start < readStart - 1 || end > readEnd + 1 || end < start)
                throw new IOException("Некорректное время слова Nemotron ASR");
            double middle = (start + end) / 2;
            if (middle >= coreStart && middle < coreEnd)
                result.add(new Word(channel, text, Math.round(start), Math.round(end), chunk,
                        word.hasNonNull("confidence") ? word.path("confidence").asDouble() : null));
        }
        result.sort(Comparator.comparingLong(Word::start).thenComparingLong(Word::end));
        return result;
    }

    private static boolean duplicate(Word a, Word b) {
        if (a.channel() != b.channel() || a.chunk() == b.chunk() || !a.text().equalsIgnoreCase(b.text())) return false;
        long overlap = Math.min(a.end(), b.end()) - Math.max(a.start(), b.start());
        return overlap > 0 && overlap * 2 >= Math.min(a.end() - a.start(), b.end() - b.start());
    }

    /** @param channel номер канала
     * @param start начало признака речи в сэмплах
     * @param end конец признака речи в сэмплах
     * @param minimumOverlap минимальное пересечение
     * @param streamWord слово из живого распознавания или пустая строка для сигнала диаризации */
    public record SpeechEvidence(int channel, long start, long end, long minimumOverlap, String streamWord) {
        public SpeechEvidence {
            streamWord = normalized(streamWord);
        }

        public SpeechEvidence(int channel, long start, long end, long minimumOverlap) {
            this(channel, start, end, minimumOverlap, "");
        }

        /** @param channel номер канала
         * @param start начало интервала
         * @param end конец интервала */
        public SpeechEvidence(int channel, long start, long end) {
            // Nemotron diarization may mark a span shorter than 200 ms; requiring 200 ms then
            // creates a false gap even if a decoded word spans the whole interval.
            this(channel, start, end, Math.max(1, Math.min(RATE / 5L, (end - start) / 2)));
        }
    }
    /** @param channel номер канала
     * @param text слово
     * @param start абсолютное начало в сэмплах
     * @param end абсолютный конец в сэмплах
     * @param chunk номер части
     * @param confidence оценка Nemotron ASR */
    public record Word(int channel, String text, long start, long end, int chunk, Double confidence) {}
    /** @param channel номер канала
     * @param start начало участка
     * @param end конец участка
     * @param words количество слов */
    public record Chunk(int channel, long start, long end, int words) {}
    /** @param channel номер канала
     * @param start начало участка
     * @param end конец участка */
    public record Gap(int channel, long start, long end) {}
    /** @param words итоговые слова
     * @param chunks обработанные участки
     * @param gaps нераспознанные участки */
    public record Result(List<Word> words, List<Chunk> chunks, List<Gap> gaps, boolean hybrid) {
        public Result(List<Word> words, List<Chunk> chunks, List<Gap> gaps) {
            this(words, chunks, gaps, false);
        }
    }

    static final int HYBRID_STREAM_CHUNK = -2;

    public record Range(long start, long end) {
        boolean contains(long sample) { return sample >= start && sample < end; }
    }

    /** Validated against the sealed WAV length; old or untrusted journals always choose full ASR. */
    public record HybridInput(long samples, List<Word> words, List<Range> missing) {
        public static HybridInput from(JsonNode input, long samples) {
            var audit = input.path("systemLiveCoverage");
            var acknowledged = audit.path("acknowledgedSamples");
            if (!"hybrid".equals(input.path("transcriptionMode").asText())
                    || !audit.path("complete").isBoolean() || !audit.path("complete").asBoolean()
                    || !acknowledged.isIntegralNumber() || !acknowledged.canConvertToLong()
                    || acknowledged.asLong() != samples || samples <= 0 || !input.path("words").isArray()) return null;

            List<Range> missing = new ArrayList<>();
            var holes = audit.path("missing");
            if (!holes.isMissingNode() && !holes.isArray()) return null;
            long previousEnd = 0;
            for (var hole : holes) {
                var a = hole.path("start");
                var b = hole.path("end");
                if (!a.isIntegralNumber() || !b.isIntegralNumber() || !a.canConvertToLong() || !b.canConvertToLong()
                        || a.asLong() < previousEnd || b.asLong() <= a.asLong() || b.asLong() > samples) return null;
                missing.add(new Range(a.asLong(), b.asLong()));
                previousEnd = b.asLong();
            }
            List<Word> words = new ArrayList<>();
            var seen = new java.util.HashSet<Word>();
            for (var row : input.path("words")) {
                if (!"nemotron_stream".equals(row.path("model").asText())
                        || !"system".equals(row.path("source").asText())) continue;
                String status = row.path("status").asText();
                if (!"final".equals(status) && !"replaced_by_whisper".equals(status)) continue;
                String text = row.path("word").asText("");
                double from = row.path("start").asDouble(Double.NaN) * RATE;
                double to = row.path("end").asDouble(Double.NaN) * RATE;
                if (text.isBlank() || !Double.isFinite(from) || !Double.isFinite(to)
                        || from < 0 || to < from || to > samples + RATE * .0005) return null;
                long start = Math.round(from);
                long end = Math.min(samples, Math.round(to));
                if (start > end) return null;
                if (missing.stream().anyMatch(range -> range.contains(start + (end - start) / 2))) continue;
                // Do not merge distinct repetitions; only an identical word with identical time is a replay.
                Word identity = new Word(0, text, start, end, HYBRID_STREAM_CHUNK, null);
                if (seen.add(identity)) words.add(new Word(0, text, start, end, HYBRID_STREAM_CHUNK,
                        row.path("confidence").isNumber() ? row.path("confidence").asDouble() : null));
            }
            return new HybridInput(samples, List.copyOf(words), List.copyOf(missing));
        }
    }
}
