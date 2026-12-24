package ru.sttplatform.gateway;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import ru.sttplatform.analytics.engine.DecisionPolicy;
import ru.sttplatform.analytics.judge.FridaJudge;
import ru.sttplatform.analytics.judge.JudgeProperties;
import ru.sttplatform.analytics.export.ItOneReportLayout;
import ru.sttplatform.analytics.web.ExcelReportService;
import ru.sttplatform.analytics.web.InterviewConfig;
import ru.sttplatform.analytics.web.InterviewProperties;
import ru.sttplatform.analytics.web.InterviewWebSocketHandler;
import ru.sttplatform.common.json.Json;
import ru.sttplatform.gateway.session.Orchestrator;
import ru.sttplatform.stt.integration.IntegrationProperties;
import ru.sttplatform.stt.nemotron.NemotronAsrClient;
import ru.sttplatform.testsupport.MiniWsServer;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static ru.sttplatform.testsupport.MiniWsServer.await;

/** Проверяет связь настоящих оркестратора и обработчика аналитики с подставными моделями. */
class RealAnalyticsFinalizationTest {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void answer_reaches_real_analytics_after_whisper(boolean gap, @TempDir Path directory) throws Exception {
        var props = new InterviewProperties(null, null, null, null, null, null, null, null, null,
                directory.resolve("reports").toString(), null, null, null, null, null);
        var judgeProps = new JudgeProperties(false, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null);
        var handler = new InterviewWebSocketHandler(new InterviewConfig().interviewKnowledge(props),
                new DecisionPolicy(props.maxFollowUps(), props.weakCoverage()), props,
                new ExcelReportService(props), Json.MAPPER, new FridaJudge(judgeProps), judgeProps);
        var sent = new CopyOnWriteArrayList<com.fasterxml.jackson.databind.JsonNode>();
        try (var stt = new MiniWsServer(); var analytics = new MiniWsServer()) {
            stt.onText = (conn, text) -> { if ("eof".equals(text)) conn.close(); };
            WebSocketSession ws = mock(WebSocketSession.class);
            when(ws.getId()).thenReturn("real-analytics");
            when(ws.isOpen()).thenReturn(true);
            var connection = new java.util.concurrent.atomic.AtomicReference<MiniWsServer.Conn>();
            doAnswer(call -> { connection.get().sendText(((TextMessage) call.getArgument(0)).getPayload()); return null; })
                    .when(ws).sendMessage(any());
            analytics.onText = (conn, text) -> {
                try {
                    connection.set(conn);
                    var node = Json.tree(text);
                    sent.add(node);
                    handler.handleMessage(ws, new TextMessage(text));
                } catch (Exception error) { throw new IllegalStateException(error); }
            };
            NemotronAsrClient whisper = mock(NemotronAsrClient.class);
            when(whisper.post(anyString(), any())).thenReturn(new NemotronAsrClient.Reply(200,
                    "{\"words\":[{\"word\":\"финальный\",\"start\":0.2,\"end\":0.4}]}"));
            try (var orchestrator = new Orchestrator(directory.resolve("out"), stt.httpUrl(), analytics.httpUrl(),
                    "s", true, new IntegrationProperties(null, null), whisper, true, "", false,
                    directory.resolve("spool"), true)) {
                assertTrue(await(() -> orchestrator.status().get("question") != null, 5000));
                Object firstQuestion = ((java.util.Map<?, ?>) orchestrator.status().get("question")).get("questionId");
                orchestrator.questionAsked();
                assertTrue(await(() -> sent.stream().anyMatch(e -> "ready".equals(e.path("type").asText())), 5000));
                byte[] voiced = new byte[1600];
                for (int i = 0; i < 800; i++) {
                    short sample = (short) (6000 * Math.sin(i / 3.0));
                    voiced[2 * i] = (byte) sample;
                    voiced[2 * i + 1] = (byte) (sample >> 8);
                }
                long position = 0;
                for (int i = 0; i < 100; i++) {
                    byte[] pcm = i < 35 ? voiced : new byte[1600];
                    orchestrator.submit(position, pcm);
                    position += 800;
                }
                if (gap) {
                    stt.awaitConnection(0, 3000).sendText(Json.write(Json.map("type", "final", "text", "резерв",
                            "words", List.of(Json.map("word", "резерв", "start", 1.2, "end", 1.4)))));
                    assertTrue(await(() -> String.valueOf(orchestrator.status().get("mixed_transcript")).contains("резерв"), 3000));
                }
                assertTrue(await(() -> orchestrator.status().get("decision") != null, 10000));
                // Настоящие analytics и gateway проходят окно на общей шкале аудио.
                for (int i = 0; i < 40; i++) {
                    orchestrator.submit(position, new byte[1600]);
                    position += 800;
                }
                assertTrue(await(() -> Boolean.FALSE.equals(orchestrator.status().get("question_pending"))
                        && !firstQuestion.equals(((java.util.Map<?, ?>) orchestrator.status().get("question")).get("questionId")), 10000),
                        "следующий вопрос должен открыться после обработанного окна отмены");
                orchestrator.finish(5, List.of());
                assertNull(orchestrator.status().get("bridge_error"));
                assertTrue(sent.stream().anyMatch(e -> "final_answer".equals(e.path("type").asText())
                        && e.path("text").asText().contains("финальный")
                        && (!gap || e.path("text").asText().contains("резерв"))));
                if (gap) assertEquals("mixed", orchestrator.status().get("report_transcript_source"));
                assertTrue(sent.stream().anyMatch(e -> "stop".equals(e.path("type").asText())));
                Path report;
                try (var files = java.nio.file.Files.list(directory.resolve("reports"))) {
                    report = files.filter(p -> p.toString().endsWith(".xlsx")).findFirst().orElseThrow();
                }
                try (var zip = new java.util.zip.ZipFile(report.toFile())) {
                    int row = ItOneReportLayout.load().byId(String.valueOf(firstQuestion)).row();
                    String summary = cellText(zip, "xl/worksheets/sheet1.xml", "D5");
                    String score = cellText(zip, "xl/worksheets/sheet2.xml", "F" + row);
                    String comment = cellText(zip, "xl/worksheets/sheet2.xml", "I" + row);
                    assertTrue(summary.contains("Ответов получено: 1 из 50"), summary);
                    assertTrue(summary.contains(gap ? "Итоговая транскрипция с резервными участками" : "Nemotron ASR: полный проход"), summary);
                    assertEquals("", score, "однословный ответ не даёт достаточных оснований для оценки");
                    assertTrue(comment.contains("Недостаточно данных"), comment);
                }
            }
        }
    }

    /** Читает ячейку с inline string из существующего шаблона, не полагаясь на общий sharedStrings. */
    private static String cellText(java.util.zip.ZipFile zip, String sheetName, String address) throws Exception {
        var entry = zip.getEntry(sheetName);
        assertNotNull(entry, sheetName);
        org.w3c.dom.Document document;
        try (var input = zip.getInputStream(entry)) {
            var factory = javax.xml.parsers.DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(true);
            document = factory.newDocumentBuilder().parse(input);
        }
        var cells = document.getElementsByTagNameNS(
                "http://schemas.openxmlformats.org/spreadsheetml/2006/main", "c");
        for (int i = 0; i < cells.getLength(); i++) {
            var cell = (org.w3c.dom.Element) cells.item(i);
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
