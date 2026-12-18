package ru.sttplatform.analytics.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import ru.sttplatform.analytics.archive.CatalogStore;
import ru.sttplatform.analytics.archive.FinalizationJobStore;
import ru.sttplatform.analytics.engine.*;
import ru.sttplatform.analytics.export.InterviewExcelReport;
import ru.sttplatform.analytics.judge.FridaJudge;
import ru.sttplatform.analytics.judge.JudgeProperties;
import ru.sttplatform.analytics.live.EventSpeechEngine;
import ru.sttplatform.analytics.live.LiveInterview;
import ru.sttplatform.analytics.live.ReportExporter;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

/** Восстанавливает аналитику из сохранённого снимка для действующей попытки обработчика. */
@RestController
@RequestMapping("/internal/finalization")
@ConditionalOnProperty(name = "finalization.worker-enabled", havingValue = "true")
public final class FinalizationScoringController {
    private final FinalizationJobStore jobs;
    private final CatalogStore catalog;
    private final InterviewProperties properties;
    private final DecisionPolicy policy;
    private final FridaJudge judge;
    private final JudgeProperties judgeProperties;
    private final ObjectMapper mapper;
    private final byte[] token;

    public FinalizationScoringController(FinalizationJobStore jobs, CatalogStore catalog,
                                         InterviewProperties properties, DecisionPolicy policy,
                                         FridaJudge judge, JudgeProperties judgeProperties, ObjectMapper mapper,
                                         @Value("${interview.events.token:}") String token) {
        if (token.length() < 32) throw new IllegalStateException("Не задан внутренний секрет");
        this.jobs = jobs; this.catalog = catalog; this.properties = properties; this.policy = policy;
        this.judge = judge; this.judgeProperties = judgeProperties; this.mapper = mapper;
        this.token = token.getBytes(StandardCharsets.UTF_8);
    }

    /** Итоговый текст одной принятой попытки. */
    public record Answer(int answerId, String questionId, String followUpId, String text,
                         String source, boolean transcriptIncomplete, Long attemptId, boolean skipped) {
        public Answer(int answerId, String questionId, String followUpId, String text,
                      String source, boolean transcriptIncomplete) {
            this(answerId, questionId, followUpId, text, source, transcriptIncomplete, null, false);
        }
    }
    /** Ответы и источник транскрипции. */
    public record Request(String transcriptSource, List<Answer> answers, List<ru.sttplatform.analytics.export.AskedQuestion> askedQuestions) {
        public Request(String transcriptSource, List<Answer> answers) { this(transcriptSource, answers, null); }
    }

    /** Строит XLSX по закреплённой версии банка; публикацию выполняет обработчик.
     * @param presented внутренний секрет
     * @param id интервью
     * @param leaseToken токен попытки
     * @param request итоговые ответы
     * @return байты временного результата
     * @throws Exception ошибка восстановления или экспорта */
    @PostMapping(value = "/{id}/score", produces = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet")
    public ResponseEntity<byte[]> score(@RequestHeader("X-Internal-Token") String presented,
                                        @PathVariable UUID id, @RequestHeader("X-Lease-Token") UUID leaseToken,
                                        @RequestBody Request request) throws Exception {
        return ResponseEntity.ok().contentType(MediaType.parseMediaType(
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
                .body(build(presented, id, leaseToken, request).xlsx());
    }

    /** Строит XLSX и структурированное представление одного и того же результата. */
    @PostMapping(value = "/{id}/score-with-report", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> scoreWithReport(@RequestHeader("X-Internal-Token") String presented,
                                        @PathVariable UUID id, @RequestHeader("X-Lease-Token") UUID leaseToken,
                                        @RequestBody Request request) throws Exception {
        var result = build(presented, id, leaseToken, request);
        return ResponseEntity.ok(Map.of("xlsx", java.util.Base64.getEncoder().encodeToString(result.xlsx()),
                "report", result.report()));
    }

    private record Scored(byte[] xlsx, Map<String, Object> report) {}

    private Scored build(String presented, UUID id, UUID leaseToken, Request request) throws Exception {
        if (!MessageDigest.isEqual(token, presented.getBytes(StandardCharsets.UTF_8)))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        var lease = jobs.current(id, leaseToken);
        if (lease == null || lease.resultManifest() != null)
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Аренда истекла или результат уже закреплён");
        var saved = mapper.readTree(lease.snapshot());
        var registered = catalog.find(id);
        if (saved.path("schemaVersion").asInt() != 1 || !saved.path("levels").isArray()
                || !id.toString().equals(saved.path("interviewId").asText()) || registered == null
                || saved.path("catalogVersion").asLong(-1) != registered.catalogVersion())
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "Неизвестная версия снимка");
        if (request.answers() == null || request.answers().size() > 10000)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Неверный список ответов");
        validateAskedQuestions(request.askedQuestions());
        validateAnswerOccurrences(request.askedQuestions(), request.answers());
        List<Level> levels = new java.util.ArrayList<>();
        saved.path("levels").forEach(level -> levels.add(Level.parse(level.asText())));
        var knowledge = InterviewConfig.catalogKnowledge(properties, catalog.bind(id));
        var speech = new EventSpeechEngine();
        AtomicReference<byte[]> xlsx = new AtomicReference<>();
        AtomicReference<String> error = new AtomicReference<>();
        AtomicReference<Map<String, Object>> report = new AtomicReference<>();
        var session = new InterviewSession(knowledge, levels, policy);
        var snapshot = mapper.treeToValue(saved.path("snapshot"), LiveInterview.FinalizationSnapshot.class);
        var live = new LiveInterview(speech, session,
                new EndpointDetector(new EndpointDetector.Config()), event -> {
                    if (event.containsKey("excelError")) error.set(String.valueOf(event.get("excelError")));
                    if ("report".equals(event.get("type"))) {
                        var summary = new java.util.LinkedHashMap<String, Object>();
                        for (String key : List.of("report", "transcriptSource", "scoringIncomplete", "transcriptIncomplete", "referencesMissing"))
                            if (event.containsKey(key)) summary.put(key, event.get(key));
                        report.set(summary);
                    }
                });
        live.setJudge(judgeProperties.enabled() ? judge : null, judgeProperties.decisionDeadlineMs());
        // Separate from the live refinement wait and below the worker's five-minute HTTP deadline.
        live.setFinalScoringBudget(165_000);
        live.setExport(details -> {
            var resultsByAnswer = request.askedQuestions() == null
                    ? java.util.Map.<Integer, InterviewDetails.QuestionDetail>of()
                    : session.detailsByAnswer(details, snapshot.answerRefs());
            var occurrenceAnswers = request.answers().stream().filter(answer -> answer.attemptId() != null)
                    .map(answer -> new ru.sttplatform.analytics.export.OccurrenceAnswer(
                            answer.attemptId(), answer.text(), resultsByAnswer.get(answer.answerId()))).toList();
            xlsx.set(InterviewExcelReport.build(details, request.askedQuestions(), occurrenceAnswers));
            return new ReportExporter.Result("report.xlsx", "", null);
        }, "", Map.of());
        try {
            live.restoreFinalizationSnapshot(snapshot);
            live.onFinalSource(request.transcriptSource());
            for (var answer : request.answers()) {
                if (answer == null) throw new IllegalArgumentException("Пустой ответ");
                live.onFinalAnswer(answer.answerId(), answer.questionId(), answer.followUpId(), answer.text(),
                        answer.source(), answer.transcriptIncomplete());
            }
            live.onStop();
            if (error.get() != null || xlsx.get() == null || report.get() == null)
                throw new IllegalStateException("Ошибка формирования XLSX: " + error.get());
            var current = jobs.current(id, leaseToken);
            if (current == null || current.resultManifest() != null)
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Аренда истекла во время оценки");
            return new Scored(xlsx.get(), report.get());
        } finally {
            live.close();
            speech.close();
        }
    }

    private static void validateAnswerOccurrences(List<ru.sttplatform.analytics.export.AskedQuestion> questions,
                                                  List<Answer> answers) {
        if (questions != null) {
            var attempts = new java.util.HashMap<Long, ru.sttplatform.analytics.export.AskedQuestion>();
            for (var asked : questions) attempts.put(asked.attemptId(), asked);
            for (var answer : answers) {
                var asked = answer == null || answer.attemptId() == null ? null : attempts.get(answer.attemptId());
                if (asked == null && answer != null && answer.skipped()
                        && (answer.text() == null || answer.text().isBlank())) continue;
                if (asked == null || !java.util.Objects.equals(asked.questionId(), answer.questionId())
                        || !java.util.Objects.equals(asked.followUpId(), answer.followUpId()))
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Ответ не соответствует подтверждённому вопросу");
            }
        }
    }

    /** Проверяет последовательность предъявлений, переданную из завершённого журнала.
     * Старые задания могут не содержать этот список.
     */
    private static void validateAskedQuestions(List<ru.sttplatform.analytics.export.AskedQuestion> questions) {
        if (questions == null) return;
        if (questions.size() > 10000)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Слишком много заданных вопросов");
        long previousAttempt = 0;
        long previousSample = -1;
        var seenSequences = new java.util.HashSet<Long>();
        for (var question : questions) {
            if (question == null || question.attemptId() <= previousAttempt
                    || question.audioSample() < previousSample || question.questionId() == null
                    || question.questionId().isBlank()
                    || (question.questionSequence() != null && !seenSequences.add(question.questionSequence())))
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Неверная последовательность заданных вопросов");
            previousAttempt = question.attemptId();
            previousSample = question.audioSample();
        }
    }
}
