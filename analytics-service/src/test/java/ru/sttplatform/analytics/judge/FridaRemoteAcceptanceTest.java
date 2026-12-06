package ru.sttplatform.analytics.judge;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import ru.sttplatform.analytics.export.InterviewExcelReport;
import ru.sttplatform.analytics.export.ItOneReportLayout;
import ru.sttplatform.analytics.export.ItOneTestBank;
import ru.sttplatform.analytics.engine.*;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.ByteArrayInputStream;
import java.util.List;
import java.util.ArrayList;
import java.util.Map;
import java.util.zip.ZipInputStream;
import java.util.concurrent.TimeUnit;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;

/** Необязательная проверка настоящей модели на заданном тестовом адресе. */
@EnabledIfEnvironmentVariable(named = "FRIDA_TEST_URL", matches = ".+")
class FridaRemoteAcceptanceTest {
    @Test
    void full_partial_and_irrelevant_answers_produce_expected_actions() throws Exception {
        var props = new JudgeProperties(true, System.getenv("FRIDA_TEST_URL"), "sidecar", null,
                30000, 30000, 8000, 1800, true, 3, 1000, 32, null, null, null, null, null, null);
        var judge = new FridaJudge(props);
        var kb = TestKb.get();
        var policy = new DecisionPolicy(2, 0.08);
        for (int id : List.of(1, 3, 4)) {
            CompiledQuestion q = kb.byId(id);
            String partial = switch (id) {
                case 1 -> "JVM это виртуальная машина которая исполняет байткод";
                case 3 -> "Инкапсуляция объединяет данные и методы, абстракция выделяет важное";
                default -> "равно равно сравнивает значения";
            };
            for (String answer : List.of(q.question().reference(), partial, "Я ничего об этом не знаю")) {
                Verdict verdict = judge.decide(JudgeInput.single(q, answer)).get(35, TimeUnit.SECONDS);
                boolean[] hits = new boolean[q.poolSize()];
                AnswerAnalysis lexical = kb.analyzer().analyze(q, answer, hits);
                DecisionPolicy.Decision decision = policy.decide(q, q.level(), lexical.withVerdict(verdict),
                        0, 0, new boolean[q.followUps().length], hits, verdict, lexical.coverage());
                boolean full = answer.equals(q.question().reference());
                assertEquals("frida", verdict.source());
                assertEquals(!full, decision.followUp(), "Вопрос " + id + ", ответ: " + answer
                        + ", оценка модели=" + verdict.factsCoverage() + ", лексика=" + lexical.coverage());
            }
        }
        CompiledQuestion q = kb.byId(1);
        String paraphrase = "JVM это виртуальная машина исполняет байткод Java. JRE это среда запуска приложения с JVM и библиотеками. "
                + "JDK это набор инструментов для разработки включая компилятор javac и среду выполнения.";
        Verdict verdict = judge.decide(JudgeInput.single(q, paraphrase)).get(35, TimeUnit.SECONDS);
        boolean[] hits = new boolean[q.poolSize()];
        AnswerAnalysis lex = kb.analyzer().analyze(q, paraphrase, hits);
        var result = policy.decide(q, q.level(), lex.withVerdict(verdict), 0, 0,
                new boolean[q.followUps().length], hits, verdict, lex.coverage());
        assertFalse(result.followUp(), "Полный перефразированный ответ ошибочно требует уточнения");
    }

    @Test
    void final_frida_scoring_from_real_model_is_written_to_the_it_one_xlsx() throws Exception {
        var props = new JudgeProperties(true, System.getenv("FRIDA_TEST_URL"), "sidecar", null,
                30000, 30000, 8000, 1800, true, 3, 1000, 32, null, null, null, null, null, null);
        var judge = new FridaJudge(props);
        var knowledge = ItOneTestBank.knowledge();
        var session = new InterviewSession(knowledge, List.of(Level.INTERN), new DecisionPolicy(2, 0.08));
        var prompt = session.start();
        var question = knowledge.byId(prompt.questionId()).question();
        assertEquals("Q001", question.stableId());

        String finalTranscript = question.reference();
        session.submit(finalTranscript, finalTranscript, new AnswerTiming(1200, 12000), null);
        var attempt = session.lastAttempt();
        Verdict scoring = judge.score(session.judgeInput(attempt)).get(60, TimeUnit.SECONDS);
        assertEquals("frida", scoring.source());
        assertTrue(scoring.hasFacts(), "FRIDA должна вернуть оценку по фактам финальной расшифровки");

        session.applyScoring(attempt, scoring);
        var details = session.details("Контрольный синтетический кандидат", Instant.parse("2026-12-06T12:00:00Z"),
                Map.of("Источник итогового текста", "Whisper"));
        byte[] workbook = InterviewExcelReport.build(details);
        int row = ItOneReportLayout.load().byId("Q001").row();
        String grade = xlsxCell(workbook, "F" + row);
        String comment = xlsxCell(workbook, "I" + row);

        assertTrue(Integer.parseInt(grade) >= 1 && Integer.parseInt(grade) <= 5, "оценка записана в ячейку XLSX");
        assertTrue(comment.contains("FRIDA по финальной транскрипции"), comment);
        assertTrue(comment.contains("факты"), comment);
        System.out.printf("Реальная FRIDA записала в XLSX Q001: %s/5; %s%n", grade, comment);
    }

    private static String xlsxCell(byte[] workbook, String address) throws Exception {
        byte[] sheet = null;
        List<String> sharedStrings = new ArrayList<>();
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(workbook))) {
            for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                if ("xl/worksheets/sheet2.xml".equals(entry.getName())) sheet = zip.readAllBytes();
                else if ("xl/sharedStrings.xml".equals(entry.getName())) {
                    Document strings = parseXml(zip.readAllBytes());
                    var items = strings.getElementsByTagNameNS("http://schemas.openxmlformats.org/spreadsheetml/2006/main", "si");
                    for (int i = 0; i < items.getLength(); i++)
                        sharedStrings.add(items.item(i).getTextContent());
                }
            }
        }
        assertNotNull(sheet);
        Document questionSheet = parseXml(sheet);
        var cells = questionSheet.getElementsByTagNameNS("http://schemas.openxmlformats.org/spreadsheetml/2006/main", "c");
        for (int i = 0; i < cells.getLength(); i++) {
            Element cell = (Element) cells.item(i);
            if (!address.equals(cell.getAttribute("r"))) continue;
            var inline = cell.getElementsByTagNameNS("http://schemas.openxmlformats.org/spreadsheetml/2006/main", "is");
            if (inline.getLength() > 0) return inline.item(0).getTextContent();
            var value = cell.getElementsByTagNameNS("http://schemas.openxmlformats.org/spreadsheetml/2006/main", "v");
            if (value.getLength() == 0) return "";
            String text = value.item(0).getTextContent();
            return "s".equals(cell.getAttribute("t")) ? sharedStrings.get(Integer.parseInt(text)) : text;
        }
        return "";
    }

    private static Document parseXml(byte[] bytes) throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(true);
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        return factory.newDocumentBuilder().parse(new ByteArrayInputStream(bytes));
    }
}
