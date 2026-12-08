package ru.sttplatform.analytics.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import ru.sttplatform.analytics.archive.CatalogStore;
import ru.sttplatform.analytics.archive.FinalizationJobStore;
import ru.sttplatform.analytics.engine.AnswerTiming;
import ru.sttplatform.analytics.engine.DecisionPolicy;
import ru.sttplatform.analytics.engine.InterviewSession;
import ru.sttplatform.analytics.engine.Level;
import ru.sttplatform.analytics.engine.Verdict;
import ru.sttplatform.analytics.export.ItOneReportLayout;
import ru.sttplatform.analytics.export.ItOneTestBank;
import ru.sttplatform.analytics.judge.FridaJudge;
import ru.sttplatform.analytics.judge.JudgeProperties;
import ru.sttplatform.analytics.live.LiveInterview;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.ByteArrayInputStream;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class FinalizationScoringControllerTest {
    @Test
    void accepts_unconfirmed_skips_and_rejects_mismatched_answer_attempts() {
        var asked = new ru.sttplatform.analytics.export.AskedQuestion(1, "Q1", null, "Вопрос", null, 2L, 10);
        var correct = new FinalizationScoringController.Answer(1, "Q1", null, "Ответ", "whisper", false, 1L, false);
        var invalid = new FinalizationScoringController.Answer(3, "Q2", null, "Ответ", "whisper", false, 1L, false);
        assertDoesNotThrow(() -> org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                FinalizationScoringController.class, "validateAnswerOccurrences", java.util.List.of(asked), java.util.List.of(correct)));
        assertThrows(org.springframework.web.server.ResponseStatusException.class,
                () -> org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                        FinalizationScoringController.class, "validateAnswerOccurrences", java.util.List.of(asked), java.util.List.of(invalid)));
        var absentSkip = new FinalizationScoringController.Answer(2, "Q2", null, "", "whisper", false, 0L, true);
        assertDoesNotThrow(() -> org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                FinalizationScoringController.class, "validateAnswerOccurrences", java.util.List.of(asked), java.util.List.of(absentSkip)));
    }
    @Test
    void validates_confirmed_occurrences_without_deduplicating_identical_text() {
        var first = new ru.sttplatform.analytics.export.AskedQuestion(1, "Q1", null, "Одинаково", null, 2L, 10);
        var second = new ru.sttplatform.analytics.export.AskedQuestion(2, "Q2", null, "Одинаково", null, 3L, 20);
        assertDoesNotThrow(() -> org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                FinalizationScoringController.class, "validateAskedQuestions", java.util.List.of(first, second)));
        var duplicate = new ru.sttplatform.analytics.export.AskedQuestion(2, "Q2", null, "Одинаково", null, 2L, 20);
        assertThrows(org.springframework.web.server.ResponseStatusException.class,
                () -> org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                        FinalizationScoringController.class, "validateAskedQuestions", java.util.List.of(first, duplicate)));
    }
    @Test
    void refusesUnknownCredentialsExpiredLeasesAndAlreadyPreparedResult() throws Exception {
        String token = "test-token-0123456789abcdef0123456789";
        var jobs = mock(FinalizationJobStore.class);
        var catalog = mock(CatalogStore.class);
        var controller = new FinalizationScoringController(jobs, catalog, mock(InterviewProperties.class),
                mock(DecisionPolicy.class), mock(FridaJudge.class), mock(JudgeProperties.class), new ObjectMapper(), token);
        UUID id = UUID.randomUUID(), lease = UUID.randomUUID();
        var request = new FinalizationScoringController.Request("vosk", List.of());
        assertEquals(HttpStatus.FORBIDDEN, assertThrows(ResponseStatusException.class,
                () -> controller.score("wrong", id, lease, request)).getStatusCode());
        verifyNoInteractions(jobs);
        assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class,
                () -> controller.score(token, id, lease, request)).getStatusCode());
        when(jobs.current(id, lease)).thenReturn(new FinalizationJobStore.Lease(id, "{}", "{}", "{}",
                lease, Instant.now().plusSeconds(60), 1));
        assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class,
                () -> controller.score(token, id, lease, request)).getStatusCode());
        verifyNoInteractions(catalog);
    }

    @Test
    void final_score_endpoint_restores_pinned_snapshot_and_returns_frida_scored_it_one_book() throws Exception {
        String token = "test-token-0123456789abcdef0123456789";
        UUID id = UUID.randomUUID(), leaseToken = UUID.randomUUID();
        long catalogVersion = 7;
        var mapper = new ObjectMapper();
        var properties = new InterviewProperties(null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null);
        var catalog = mock(CatalogStore.class);
        when(catalog.find(id)).thenReturn(new CatalogStore.Interview(id, catalogVersion, "finished", List.of(), "running"));
        var pinnedEntries = ItOneTestBank.entries();
        when(catalog.bind(id)).thenReturn(pinnedEntries);

        var knowledge = ItOneTestBank.knowledge();
        var session = new InterviewSession(knowledge, List.of(Level.INTERN), new DecisionPolicy(2, 0.08));
        var prompt = session.start();
        session.submit("предварительный ответ до итоговой транскрипции", new AnswerTiming(1200, 9000));
        var snapshot = new LiveInterview.FinalizationSnapshot(session.saveState(),
                Map.of(7, new InterviewSession.SavedAttemptRef(0, 0)), "Синтетический кандидат",
                "2026-03-08T10:00:00Z", Map.of());
        var saved = mapper.createObjectNode();
        saved.put("schemaVersion", 1);
        saved.put("interviewId", id.toString());
        saved.put("catalogVersion", catalogVersion);
        saved.set("levels", mapper.valueToTree(List.of(Level.INTERN.title)));
        saved.set("snapshot", mapper.valueToTree(snapshot));

        var jobs = mock(FinalizationJobStore.class);
        when(jobs.current(id, leaseToken)).thenReturn(new FinalizationJobStore.Lease(id, saved.toString(), "{}", null,
                leaseToken, Instant.now().plusSeconds(60), 1));
        var judge = mock(FridaJudge.class);
        when(judge.ready()).thenReturn(true);
        var verdict = new Verdict(List.of(new Verdict.Fact("ключевой факт", 0.98)), 0.01, 0.01,
                new int[]{0, 1, 2, 3, 4}, new double[]{0.01, 0.01, 0.02, 0.06, 0.90},
                0.98, 0.95, 0.96, "frida", 25, false);
        when(judge.score(any())).thenReturn(CompletableFuture.completedFuture(verdict));
        var judgeProperties = new JudgeProperties(true, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null);
        var controller = new FinalizationScoringController(jobs, catalog, properties,
                new DecisionPolicy(2, 0.08), judge, judgeProperties, mapper, token);
        var request = new FinalizationScoringController.Request("whisper", List.of(
                new FinalizationScoringController.Answer(7, prompt.stableQuestionId(), null,
                        "финальный ответ содержит достаточно технических слов", "whisper", false)));

        var response = controller.scoreWithReport(token, id, leaseToken, request);
        assertEquals(HttpStatus.OK, response.getStatusCode());
        var body = response.getBody();
        assertNotNull(body);
        assertEquals("whisper", body.get("report") instanceof Map<?, ?> report ? report.get("transcriptSource") : null);
        verify(judge).score(any());

        byte[] xlsx = Base64.getDecoder().decode((String) body.get("xlsx"));
        Map<String, byte[]> parts = unzip(xlsx);
        var binding = ItOneReportLayout.load().byId(prompt.stableQuestionId());
        assertNotNull(binding);
        Document questions = parse(parts.get("xl/worksheets/sheet2.xml"));
        var pinnedQuestion = pinnedEntries.stream().filter(question -> question.id().equals(prompt.stableQuestionId())).findFirst().orElseThrow();
        assertEquals(pinnedQuestion.text() + " — Тема: " + pinnedQuestion.topic(), cellText(questions, "E" + binding.row()),
                "архив берёт текст из каталога, закреплённого за этим интервью");
        assertEquals("5", cellText(questions, "F" + binding.row()));
        assertTrue(cellText(questions, "I" + binding.row()).contains("FRIDA по финальной транскрипции"));
        Document summary = parse(parts.get("xl/worksheets/sheet1.xml"));
        assertTrue(cellText(summary, "D5").contains("Оценок FRIDA: 1"));
        verify(catalog).bind(id);
    }

    private static Map<String, byte[]> unzip(byte[] xlsx) throws Exception {
        Map<String, byte[]> parts = new java.util.LinkedHashMap<>();
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(xlsx))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) parts.put(entry.getName(), zip.readAllBytes());
        }
        return parts;
    }

    private static Document parse(byte[] xml) throws Exception {
        var factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(true);
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        return factory.newDocumentBuilder().parse(new ByteArrayInputStream(xml));
    }

    private static String cellText(Document sheet, String address) {
        var cells = sheet.getElementsByTagNameNS(
                "http://schemas.openxmlformats.org/spreadsheetml/2006/main", "c");
        for (int i = 0; i < cells.getLength(); i++) {
            Element cell = (Element) cells.item(i);
            if (!address.equals(cell.getAttribute("r"))) continue;
            var inline = cell.getElementsByTagNameNS(
                    "http://schemas.openxmlformats.org/spreadsheetml/2006/main", "is");
            if (inline.getLength() > 0) return inline.item(0).getTextContent();
            var value = cell.getElementsByTagNameNS(
                    "http://schemas.openxmlformats.org/spreadsheetml/2006/main", "v");
            return value.getLength() > 0 ? value.item(0).getTextContent() : "";
        }
        return "";
    }
}
