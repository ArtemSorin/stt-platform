package ru.sttplatform.analytics.export;

import org.junit.jupiter.api.Test;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import ru.sttplatform.analytics.engine.InterviewDetails;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.*;

class ExcelReportTest {
    @Test
    void comments_contain_only_answers_of_the_corresponding_occurrences() throws Exception {
        var details = ItOneTestBank.details(1.0);
        var asked = List.of(
                new AskedQuestion(1, "Q001", null, "Первый", null, 2L, 10),
                new AskedQuestion(2, "Q001", "F1", "Уточнение", null, 3L, 20),
                new AskedQuestion(3, "Q002", null, "Второй", null, 4L, 30));
        var answers = List.of(new OccurrenceAnswer(1, "Ответ первый"),
                new OccurrenceAnswer(2, "Ответ уточнения"), new OccurrenceAnswer(3, "Ответ второй"));
        var parts = unzip(ItOneReportTemplate.build(details, asked, answers));
        var sheet = parse(parts.get("xl/worksheets/sheet2.xml"));
        var strings = sharedStrings(parts);
        assertEquals("Первый\nУВ: Уточнение", value(sheet, "E2", strings));
        assertEquals("Второй", value(sheet, "E3", strings));
        assertEquals(ItOneTestBank.entries().get(2).text(), value(sheet, "E4", strings));
        Element secondRow = (Element) sheet.getElementsByTagNameNS(MAIN_NS, "row").item(2);
        assertEquals("3", secondRow.getAttribute("r"));
        assertFalse("1".equals(secondRow.getAttribute("hidden")));
        assertTrue(value(sheet, "I2", strings).contains("Ответ уточнения"));
        assertFalse(value(sheet, "I2", strings).contains("Ответ второй"));
        assertTrue(value(sheet, "I3", strings).contains("Ответ второй"));
        assertTrue(value(sheet, "I4", strings).contains("Не задан"));
        assertEquals("", value(sheet, "F4", strings));
        List<String> visibleQuestions = new ArrayList<>();
        for (var binding : ItOneReportLayout.load().bindings())
            visibleQuestions.add(value(sheet, "E" + binding.row(), strings));
        assertEquals(50, visibleQuestions.stream().filter(text -> !text.isBlank()).count());
    }
    @Test
    void summary_follows_the_asked_mandatory_question_to_its_actual_row() throws Exception {
        var base = ItOneTestBank.details(1.0);
        var details = withAnsweredQuestion(base, "Q013", base.questions().get(0));
        var asked = List.of(new AskedQuestion(1, "Q013", null, "Фактический вопрос", null, 2L, 10));
        var parts = unzip(ItOneReportTemplate.build(details, asked,
                List.of(new OccurrenceAnswer(1, "Ответ", base.questions().get(0)))));
        var summary = parse(parts.get("xl/worksheets/sheet1.xml"));
        var strings = sharedStrings(parts);
        assertEquals("Фактический вопрос", value(summary, "C22", strings));
        assertEquals("5", value(summary, "G22", strings));
        assertTrue(formulas(parts).get("xl/worksheets/sheet1.xml!C22").contains("E2"));
        assertTrue(formulas(parts).get("xl/worksheets/sheet1.xml!G22").contains("F2"));
        assertEquals(ItOneTestBank.entries().get(17).text(), value(summary, "C23", strings));
        assertEquals("Не входил в план", value(summary, "G23", strings));
        assertEquals("5", value(summary, "G13", strings));
        assertEquals("", value(summary, "G12", strings));
        assertEquals("", value(summary, "C17", strings));
        assertEquals("", value(summary, "C18", strings));
        assertEquals("\"\"", formulas(parts).get("xl/worksheets/sheet1.xml!C17"));
        assertEquals("\"\"", formulas(parts).get("xl/worksheets/sheet1.xml!C18"));
        assertEquals("Java и основы ООП", value(summary, "C12", strings));
        assertEquals("Java-платформа, параллелизм и качество", value(summary, "C13", strings));
        assertTrue(formulas(parts).get("xl/worksheets/sheet1.xml!C13").contains("Java-платформа"));
        assertTrue(value(summary, "D5", strings).contains("Оценок FRIDA: 1"));
        assertTrue(formulas(parts).get("xl/worksheets/sheet1.xml!G13").contains("F2"));
    }
    @Test
    void repeated_question_uses_its_own_occurrence_score() throws Exception {
        var strong = ItOneTestBank.details(1.0);
        var weak = ItOneTestBank.details(0.0);
        var asked = List.of(new AskedQuestion(1, "Q001", null, "Одинаковый вопрос", null, 2L, 10),
                new AskedQuestion(2, "Q001", null, "Одинаковый вопрос", null, 3L, 20));
        var answers = List.of(new OccurrenceAnswer(1, "Первый ответ", strong.questions().get(0)),
                new OccurrenceAnswer(2, "Второй ответ", weak.questions().get(0)));
        var parts = unzip(ItOneReportTemplate.build(strong, asked, answers));
        var sheet = parse(parts.get("xl/worksheets/sheet2.xml"));
        var strings = sharedStrings(parts);
        assertEquals("1", value(sheet, "F2", strings));
        assertTrue(value(sheet, "I2", strings).contains("Первый ответ"));
        assertTrue(value(sheet, "I2", strings).contains("Второй ответ"));
        assertEquals(ItOneTestBank.entries().get(1).text(), value(sheet, "E3", strings));
    }

    @Test
    void asked_projection_puts_q002_after_q001_and_keeps_every_unasked_bank_question_visible() throws Exception {
        var base = ItOneTestBank.details(1.0);
        var details = withAnsweredQuestion(base, "Q002", base.questions().get(0));
        var asked = List.of(
                new AskedQuestion(1, "Q001", null, "Что такое JVM, JRE и JDK?", null, 2L, 10),
                new AskedQuestion(2, "Q001", "F1", "Какой результат компиляции?", null, 3L, 20),
                new AskedQuestion(3, "Q002", null, "Чем отличаются примитивные типы от ссылочных?", null, 4L, 30));
        var answers = List.of(new OccurrenceAnswer(1, "Ответ про JVM", base.questions().get(0)),
                new OccurrenceAnswer(2, "Ответ на уточнение", base.questions().get(0)),
                new OccurrenceAnswer(3, "Примитив хранит значение, ссылка указывает на объект.", base.questions().get(0)));

        var parts = unzip(ItOneReportTemplate.build(details, asked, answers));
        var sheet = parse(parts.get("xl/worksheets/sheet2.xml"));
        var strings = sharedStrings(parts);
        var slots = ItOneReportLayout.load().bindings().stream().map(ItOneReportLayout.RowBinding::row).sorted().toList();
        assertEquals("Что такое JVM, JRE и JDK?\nУВ: Какой результат компиляции?", value(sheet, "E" + slots.get(0), strings));
        assertEquals("Чем отличаются примитивные типы от ссылочных?", value(sheet, "E" + slots.get(1), strings));
        assertEquals("5", value(sheet, "F" + slots.get(1), strings));
        assertTrue(value(sheet, "I" + slots.get(0), strings).contains("Ответ на уточнение"));
        assertEquals(ItOneTestBank.entries().get(2).text(), value(sheet, "E" + slots.get(2), strings));
        List<String> visibleQuestions = new ArrayList<>();
        for (int row : slots) visibleQuestions.add(value(sheet, "E" + row, strings));
        assertEquals(50, visibleQuestions.stream().filter(text -> !text.isBlank()).count());
        assertEquals(50, visibleQuestions.stream().distinct().count());
        assertTrue(value(sheet, "I" + slots.get(3), strings).contains("Не задан"));
        assertEquals("", value(sheet, "F" + slots.get(3), strings));
    }

    @Test
    void q002_not_reached_is_in_the_bank_tail_without_answer_or_score() throws Exception {
        var details = ItOneTestBank.details(1.0);
        var asked = List.of(new AskedQuestion(1, "Q001", null, "Что такое JVM, JRE и JDK?", null, 2L, 10));
        var answers = List.of(new OccurrenceAnswer(1, "Ответ про виртуальную машину"));

        var parts = unzip(ItOneReportTemplate.build(details, asked, answers));
        var sheet = parse(parts.get("xl/worksheets/sheet2.xml"));
        var strings = sharedStrings(parts);
        assertEquals("Чем отличаются примитивные типы от ссылочных?", value(sheet, "E3", strings));
        assertTrue(value(sheet, "I3", strings).contains("Не задан"));
        assertEquals("", value(sheet, "F3", strings));
    }

    @Test
    void confirmed_question_without_an_answer_is_marked_without_numeric_grade() throws Exception {
        var details = ItOneTestBank.details(1.0);
        var asked = List.of(new AskedQuestion(1, "Q002", null,
                "Чем отличаются примитивные типы от ссылочных?", null, 2L, 10));

        var parts = unzip(ItOneReportTemplate.build(details, asked, List.of(new OccurrenceAnswer(1, " "))));
        var sheet = parse(parts.get("xl/worksheets/sheet2.xml"));
        var strings = sharedStrings(parts);
        assertEquals("Чем отличаются примитивные типы от ссылочных?", value(sheet, "E2", strings));
        assertTrue(value(sheet, "I2", strings).contains("Без ответа"));
        assertEquals("", value(sheet, "F2", strings));
    }

    @Test
    void duplicate_text_with_different_question_ids_keeps_two_report_rows() throws Exception {
        var base = ItOneTestBank.details(1.0);
        String repeatedText = base.reportQuestions().get(0).question();
        var questions = base.reportQuestions().stream().map(question -> question.questionId().equals("Q002")
                ? new InterviewDetails.ReportQuestion(question.questionId(), question.level(), question.topic(),
                repeatedText, question.reference(), question.criteria(), question.followUps(), question.answerState(), question.result())
                : question).toList();
        var details = copyWithReportQuestions(base, questions);
        var asked = List.of(new AskedQuestion(1, "Q001", null, repeatedText, null, 2L, 10),
                new AskedQuestion(2, "Q002", null, repeatedText, null, 3L, 20));

        var parts = unzip(ItOneReportTemplate.build(details, asked, List.of()));
        var sheet = parse(parts.get("xl/worksheets/sheet2.xml"));
        var strings = sharedStrings(parts);
        assertEquals(repeatedText, value(sheet, "E2", strings));
        assertEquals(repeatedText, value(sheet, "E3", strings));
        assertEquals(ItOneTestBank.entries().get(2).text(), value(sheet, "E4", strings));
    }

    @Test
    void new_journal_export_preserves_template_structure_and_calculates_topic_averages_by_question_id() throws Exception {
        var base = ItOneTestBank.details(1.0);
        var weak = ItOneTestBank.details(0.0);
        var details = withAnsweredQuestion(base, "Q002", weak.questions().get(0));
        var asked = List.of(new AskedQuestion(1, "Q013", null, "Что такое многопоточность?", null, 2L, 10),
                new AskedQuestion(2, "Q002", null, "Чем отличаются примитивные типы от ссылочных?", null, 3L, 20));
        var answers = List.of(new OccurrenceAnswer(1, "Ответ", base.questions().get(0)),
                new OccurrenceAnswer(2, "Ответ", weak.questions().get(0)));
        var original = unzip(resource("report/it-one-template.xlsx"));
        var parts = unzip(ItOneReportTemplate.build(details, asked, answers));
        var summary = parse(parts.get("xl/worksheets/sheet1.xml"));
        var sheet = parse(parts.get("xl/worksheets/sheet2.xml"));
        var strings = sharedStrings(parts);

        assertEquals(original.keySet(), parts.keySet());
        assertEquals(styles(original), styles(parts));
        assertEquals(coordinates(original), coordinates(parts));
        assertEquals(templateFeatures(original), templateFeatures(parts));
        assertEquals("Что такое многопоточность?", value(sheet, "E2", strings));
        assertEquals("Чем отличаются примитивные типы от ссылочных?", value(sheet, "E3", strings));
        assertEquals("5", value(sheet, "F2", strings));
        assertEquals("1", value(sheet, "F3", strings));
        assertEquals("5", value(summary, "G13", strings));
        assertEquals("1", value(summary, "G12", strings));
        assertTrue(formulas(parts).get("xl/worksheets/sheet2.xml!F10").contains("G4"));
        assertTrue(formulas(parts).get("xl/worksheets/sheet2.xml!F31").contains("G2"));
    }
    @Test
    void oversized_question_is_rejected_instead_of_silently_truncated() throws Exception {
        var asked = List.of(new AskedQuestion(1, "Q001", null, "В".repeat(32768), null, 2L, 10));
        IOException error = assertThrows(IOException.class, () -> ItOneReportTemplate.build(ItOneTestBank.details(1.0), asked));
        assertTrue(error.getMessage().contains("E2"));
    }
    @Test
    void merged_topic_cell_keeps_each_question_topic_in_its_own_comment() throws Exception {
        var details = ItOneTestBank.details(1.0);
        var first = details.reportQuestions().stream().filter(q -> q.questionId().equals("Q001")).findFirst().orElseThrow();
        var second = details.reportQuestions().stream().filter(q -> q.questionId().equals("Q013")).findFirst().orElseThrow();
        var asked = List.of(new AskedQuestion(1, "Q001", null, "Первый", null, 2L, 10),
                new AskedQuestion(2, "Q013", null, "Второй", null, 3L, 20));
        var parts = unzip(ItOneReportTemplate.build(details, asked));
        var sheet = parse(parts.get("xl/worksheets/sheet2.xml"));
        var strings = sharedStrings(parts);
        assertTrue(value(sheet, "B2", strings).contains(first.topic()));
        assertTrue(value(sheet, "B2", strings).contains(second.topic()));
        assertTrue(value(sheet, "I2", strings).contains("Тема: " + first.topic()));
        assertTrue(value(sheet, "I3", strings).contains("Тема: " + second.topic()));
        assertEquals("", value(sheet, "B3", strings));
    }
    @Test
    void restored_answer_coordinates_select_their_own_question_results() throws Exception {
        var knowledge = ItOneTestBank.knowledge();
        var session = new ru.sttplatform.analytics.engine.InterviewSession(knowledge,
                List.of(ru.sttplatform.analytics.engine.Level.INTERN),
                new ru.sttplatform.analytics.engine.DecisionPolicy(0, 0.08));
        var first = session.start();
        var answer1 = knowledge.byId(first.questionId()).question().reference();
        var next = session.submit(answer1, answer1, new ru.sttplatform.analytics.engine.AnswerTiming(1200, 12000), null);
        var ref1 = session.saveAttemptRef(session.lastAttempt());
        var answer2 = knowledge.byId(next.next().questionId()).question().reference();
        session.submit(answer2, answer2, new ru.sttplatform.analytics.engine.AnswerTiming(1200, 12000), null);
        var ref2 = session.saveAttemptRef(session.lastAttempt());
        var restored = new ru.sttplatform.analytics.engine.InterviewSession(knowledge,
                List.of(ru.sttplatform.analytics.engine.Level.INTERN),
                new ru.sttplatform.analytics.engine.DecisionPolicy(0, 0.08));
        restored.restoreState(session.saveState());
        var details = restored.details("", java.time.Instant.EPOCH, Map.of());
        var mapped = restored.detailsByAnswer(details, Map.of(11, ref1, 12, ref2));
        assertSame(details.questions().get(0), mapped.get(11));
        assertSame(details.questions().get(1), mapped.get(12));
        assertThrows(IllegalArgumentException.class, () -> restored.detailsByAnswer(details,
                Map.of(13, new ru.sttplatform.analytics.engine.InterviewSession.SavedAttemptRef(0, 99))));
    }
    private static final String MAIN_NS = "http://schemas.openxmlformats.org/spreadsheetml/2006/main";
    private static final String CELL_INDEX_KEY = ExcelReportTest.class.getName() + ".cellIndex";

    @Test
    void output_uses_the_attached_template_without_changing_its_workbook_structure() throws Exception {
        byte[] source = resource("report/it-one-template.xlsx");
        InterviewDetails details = ItOneTestBank.details(1.0);
        Map<String, byte[]> original = unzip(source);
        Map<String, byte[]> result = unzip(InterviewExcelReport.build(details));

        assertEquals(original.keySet(), result.keySet(), "состав частей XLSX сохранён");
        for (String part : List.of("xl/workbook.xml", "xl/styles.xml", "xl/calcChain.xml")) {
            if (original.containsKey(part)) assertArrayEquals(original.get(part), result.get(part), part);
        }
        for (String part : original.keySet().stream().filter(name -> name.endsWith(".rels")).toList())
            assertArrayEquals(original.get(part), result.get(part), "отношения " + part);

        for (String part : result.keySet().stream().filter(name -> name.endsWith(".xml") || name.endsWith(".rels")).toList())
            parse(result.get(part));
        assertEquals(formulas(original), formulas(result), "формулы не изменены");
        assertEquals(styles(original), styles(result), "стили ячеек не изменены");
        assertEquals(coordinates(original), coordinates(result), "строки и ячейки не добавлены и не удалены");
        assertEquals(templateFeatures(original), templateFeatures(result), "валидация, печать, фильтры и объединения сохранены");
        assertEquals(sheetVisibility(original), sheetVisibility(result), "порядок и видимость листов сохранены");
        for (int sheet : List.of(4, 5, 6))
            assertEquals(cellValues(original, "xl/worksheets/sheet" + sheet + ".xml"),
                    cellValues(result, "xl/worksheets/sheet" + sheet + ".xml"), "содержимое листа " + sheet);
    }

    @Test
    void all_fifty_java_questions_and_reference_answers_follow_the_explicit_layout() throws Exception {
        InterviewDetails details = ItOneTestBank.details(1.0);
        var layout = ItOneReportLayout.load();
        Map<String, String[]> bank = new HashMap<>();
        for (var entry : ItOneTestBank.entries())
            bank.put(entry.id(), new String[]{entry.topic(), entry.text(), entry.reference(), entry.notes()});
        Map<String, byte[]> parts = unzip(InterviewExcelReport.build(details));
        Map<Integer, String> sst = sharedStrings(parts);
        Document questions = parse(parts.get("xl/worksheets/sheet2.xml"));

        assertEquals(50, layout.bindings().size());
        assertEquals(50, details.reportQuestions().size());
        assertEquals(50, layout.bindings().stream().map(ItOneReportLayout.RowBinding::address).distinct().count());
        for (var binding : layout.bindings()) {
            String[] source = bank.get(binding.questionId());
            assertNotNull(source, binding.questionId());
            int row = binding.row();
            assertEquals(source[1] + " — Тема: " + source[0],
                    value(questions, "E" + row, sst), binding.questionId() + " prompt and topic");
            assertEquals(source[3], value(questions, "K" + row, sst), binding.questionId() + " criteria");
            assertEquals(source[3], value(questions, "L" + row, sst), binding.questionId() + " criteria");
            assertEquals(source[3], value(questions, "M" + row, sst), binding.questionId() + " criteria");
            assertEquals(source[2], value(questions, "N" + row, sst), binding.questionId() + " reference");
            if (hasCell(questions, "C" + row)) assertEquals("Фикс", value(questions, "C" + row, sst));
        }
        assertEquals("Данные, транзакции и надёжность", value(questions, "B32", sst));
        for (String stale : List.of("CJM", "BPMN", "ВТБ", "интернет-магазина"))
            assertFalse(visibleText(parts, List.of(1, 2, 3)).contains(stale), "old sample marker remains: " + stale);

        Document tasks = parse(parts.get("xl/worksheets/sheet3.xml"));
        for (int row = 3; row <= 27; row++) for (char column = 'A'; column <= 'E'; column++) {
            String address = column + Integer.toString(row);
            if (hasCell(tasks, address)) assertEquals("", value(tasks, address, sst));
        }
        assertEquals("Вариант 1", value(tasks, "A2", sst));
        assertNull(first(questions, "hyperlinks"), "устаревшие внешние и внутренние ссылки не применяются к новым вопросам");
    }

    @Test
    void final_frida_result_changes_the_excel_grade_and_its_comment() throws Exception {
        Map<String, byte[]> strong = unzip(InterviewExcelReport.build(ItOneTestBank.details(1.0)));
        Map<String, byte[]> weak = unzip(InterviewExcelReport.build(ItOneTestBank.details(0.0)));
        Document strongQuestions = parse(strong.get("xl/worksheets/sheet2.xml"));
        Document weakQuestions = parse(weak.get("xl/worksheets/sheet2.xml"));

        assertEquals("5", value(strongQuestions, "F2", sharedStrings(strong)));
        assertEquals("1", value(weakQuestions, "F2", sharedStrings(weak)));
        assertTrue(value(strongQuestions, "I2", sharedStrings(strong)).contains("FRIDA"));
        assertTrue(value(weakQuestions, "I2", sharedStrings(weak)).contains("FRIDA"));
        assertNotEquals(value(strongQuestions, "I2", sharedStrings(strong)),
                value(weakQuestions, "I2", sharedStrings(weak)), "комментарий отражает отличающийся вердикт FRIDA");
        Document summary = parse(strong.get("xl/worksheets/sheet1.xml"));
        assertEquals("5", value(summary, "D7", sharedStrings(strong)));
        assertEquals("Expert", value(summary, "G7", sharedStrings(strong)));
        assertEquals("", value(summary, "G22", sharedStrings(strong)),
                "незаданный обязательный вопрос не получает оценку в сводке");
    }

    @Test
    void mandatory_summary_uses_visible_bank_questions_and_fills_only_scored_required_answers() throws Exception {
        InterviewDetails base = ItOneTestBank.details(1.0);
        InterviewDetails details = withAnsweredQuestion(base, "Q013", base.questions().get(0));
        Map<String, byte[]> parts = unzip(InterviewExcelReport.build(details));
        Map<Integer, String> sst = sharedStrings(parts);
        Document questionSheet = parse(parts.get("xl/worksheets/sheet2.xml"));
        Document summary = parse(parts.get("xl/worksheets/sheet1.xml"));

        var layout = ItOneReportLayout.load();
        List<ItOneReportLayout.RowBinding> required = layout.bindings().stream()
                .filter(ItOneReportLayout.RowBinding::mandatory).sorted(java.util.Comparator.comparingInt(ItOneReportLayout.RowBinding::row)).toList();
        for (int i = 0; i < required.size(); i++) {
            var binding = required.get(i);
            var source = details.reportQuestions().stream().filter(item -> item.questionId().equals(binding.questionId())).findFirst().orElseThrow();
            String prompt = value(questionSheet, "E" + binding.row(), sst);
            assertTrue(prompt.startsWith(source.question()), binding.questionId() + " shows the exact Java-bank prompt first");
            assertFalse(prompt.contains("\n"), "основной вопрос и тема помещаются в одну строку без изменения геометрии");
            assertEquals(prompt, value(summary, "C" + (22 + i), sst), "формула сводки показывает текст после пересчёта");
        }
        assertEquals("5", value(questionSheet, "F11", sst), "оценённый обязательный вопрос остаётся числом");
        assertEquals("5", value(summary, "G22", sst), "формула обязательной оценки ссылается на заполненный балл");
        assertEquals("", value(summary, "G23", sst), "незаданный обязательный вопрос не получает вымышленную оценку");
        assertTrue(formulas(parts).get("xl/worksheets/sheet1.xml!G22").contains("F11"));
        assertTrue(formulas(parts).get("xl/worksheets/sheet1.xml!C22").contains("E11"));
    }

    @Test
    void actual_follow_up_prompt_and_answer_are_added_to_the_existing_comment_field() throws Exception {
        InterviewDetails base = ItOneTestBank.details(1.0);
        var original = base.reportQuestions().stream().filter(question -> "Q001".equals(question.questionId())).findFirst().orElseThrow();
        String prompt = ItOneTestBank.entries().stream().filter(question -> "Q001".equals(question.id()))
                .findFirst().orElseThrow().followUps().get(0).text();
        String answer = "После компиляции получается файл с байткодом.";
        var result = original.result();
        var attempts = new ArrayList<>(result.attempts());
        attempts.add(new InterviewDetails.AttemptDetail(true, 1, prompt, answer, true, "Whisper", 7,
                1000, 4000, null, 0.8, 0.8, "NEXT_QUESTION", "criteria_met", result.attempts().get(0).answeredAt(), null));
        var details = new InterviewDetails.QuestionDetail(result.number(), result.level(), result.topic(), result.question(),
                result.reference(), result.criteria(), result.followUps(), attempts, result.concepts(), result.coverage(),
                result.completeness(), result.technical(), result.terminology(), result.speed(), result.termsUsed(),
                result.slangUsed(), result.hedgeCount(), result.words(), result.comment(), result.verdict());
        var reportQuestion = new InterviewDetails.ReportQuestion(original.questionId(), original.level(), original.topic(),
                original.question(), original.reference(), original.criteria(), original.followUps(), original.answerState(), details);
        List<InterviewDetails.ReportQuestion> questions = base.reportQuestions().stream()
                .map(question -> question.questionId().equals("Q001") ? reportQuestion : question).toList();
        InterviewDetails input = copyWithReportQuestions(base, questions);

        Map<String, byte[]> parts = unzip(InterviewExcelReport.build(input));
        String comment = value(parse(parts.get("xl/worksheets/sheet2.xml")), "I2", sharedStrings(parts));
        assertTrue(comment.contains(prompt), "отображается формулировка из фактической попытки уточнения");
        assertTrue(comment.contains(answer), "ответ уточнения остаётся в существующем поле комментария");
    }

    @Test
    void unanswered_interview_leaves_all_grades_blank_and_summary_reports_no_data() throws Exception {
        Map<String, byte[]> parts = unzip(InterviewExcelReport.build(ItOneTestBank.unanswered()));
        Document questions = parse(parts.get("xl/worksheets/sheet2.xml"));
        Document summary = parse(parts.get("xl/worksheets/sheet1.xml"));
        assertEquals("", value(questions, "F2", sharedStrings(parts)));
        assertTrue(value(questions, "I2", sharedStrings(parts)).contains("ответ не получен"));
        assertEquals("Нет данных", value(summary, "D7", sharedStrings(parts)));
        assertEquals("Нет данных", value(summary, "G7", sharedStrings(parts)));
    }

    @Test
    void candidate_text_is_written_as_text_and_unreferenced_sample_strings_are_removed() throws Exception {
        InterviewDetails details = ItOneTestBank.details(1.0);
        InterviewDetails unsafe = new InterviewDetails("=HYPERLINK(\"https://example.invalid\",\"кандидат\")",
                details.levels(), details.startedAt(), details.finishedAt(), details.finishedEarly(),
                details.plannedQuestions(), details.answeredQuestions(), details.report(), details.questions(),
                details.termsUsed(), details.slangUsed(), details.settings(), details.bankVersion(), details.reportQuestions());
        Map<String, byte[]> parts = unzip(InterviewExcelReport.build(unsafe));
        Document summary = parse(parts.get("xl/worksheets/sheet1.xml"));
        Element cell = cell(summary, "D2");
        assertEquals("inlineStr", cell.getAttribute("t"));
        assertNull(child(cell, "f"));
        assertTrue(value(summary, "D2", sharedStrings(parts)).startsWith("=HYPERLINK"));
        String sstText = parse(parts.get("xl/sharedStrings.xml")).getDocumentElement().getTextContent();
        assertFalse(sstText.contains("CJM"));
        assertFalse(sstText.contains("BPMN"));
        assertFalse(sstText.contains("магазин"));
    }

    @Test
    void summary_metadata_uses_real_candidate_and_interview_date_without_inventing_people_or_manual_grade() throws Exception {
        Map<String, byte[]> parts = unzip(InterviewExcelReport.build(ItOneTestBank.details(1.0)));
        Document summary = parse(parts.get("xl/worksheets/sheet1.xml"));
        Map<Integer, String> sst = sharedStrings(parts);
        assertEquals("Синтетический кандидат", value(summary, "D2", sst));
        assertEquals("", value(summary, "D3", sst));
        assertEquals("08.03.2026", value(summary, "D4", sst));
        assertTrue(value(summary, "D5", sst).contains("Whisper"));
        assertEquals("", value(summary, "D6", sst));
    }

    private static Map<String, byte[]> unzip(byte[] xlsx) throws IOException {
        Map<String, byte[]> parts = new LinkedHashMap<>();
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(xlsx))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) parts.put(entry.getName(), zip.readAllBytes());
        }
        return parts;
    }

    private static InterviewDetails withAnsweredQuestion(InterviewDetails base, String questionId,
                                                          InterviewDetails.QuestionDetail result) {
        List<InterviewDetails.ReportQuestion> questions = base.reportQuestions().stream().map(question ->
                question.questionId().equals(questionId)
                        ? new InterviewDetails.ReportQuestion(question.questionId(), question.level(), question.topic(),
                        question.question(), question.reference(), question.criteria(), question.followUps(),
                        InterviewDetails.AnswerState.ANSWERED, result)
                        : question).toList();
        return copyWithReportQuestions(base, questions);
    }

    private static InterviewDetails copyWithReportQuestions(InterviewDetails base,
                                                              List<InterviewDetails.ReportQuestion> questions) {
        return new InterviewDetails(base.candidate(), base.levels(), base.startedAt(), base.finishedAt(), base.finishedEarly(),
                base.plannedQuestions(), base.answeredQuestions(), base.report(), base.questions(), base.termsUsed(),
                base.slangUsed(), base.settings(), base.bankVersion(), questions);
    }

    private static Document parse(byte[] xml) throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(true);
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
        factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        return factory.newDocumentBuilder().parse(new ByteArrayInputStream(xml));
    }

    private static Map<Integer, String> sharedStrings(Map<String, byte[]> parts) throws Exception {
        List<String> values = new ArrayList<>();
        for (Element si : elements(parse(parts.get("xl/sharedStrings.xml")).getDocumentElement(), "si"))
            values.add(si.getTextContent());
        Map<Integer, String> indexed = new HashMap<>();
        for (int i = 0; i < values.size(); i++) indexed.put(i, values.get(i));
        return indexed;
    }

    private static String value(Document sheet, String address, Map<Integer, String> strings) throws Exception {
        Element cell = cell(sheet, address);
        Element inline = child(cell, "is");
        if (inline != null) return inline.getTextContent();
        Element val = child(cell, "v");
        if (val == null) return "";
        if ("s".equals(cell.getAttribute("t"))) {
            int index = Integer.parseInt(val.getTextContent());
            return strings.getOrDefault(index, "");
        }
        return val.getTextContent();
    }

    private static Map<String, String> formulas(Map<String, byte[]> parts) throws Exception {
        Map<String, String> formulas = new LinkedHashMap<>();
        for (String part : parts.keySet().stream().filter(name -> name.matches("xl/worksheets/sheet[0-9]+\\.xml")).toList()) {
            Document sheet = parse(parts.get(part));
            for (Element formula : elements(sheet.getDocumentElement(), "f")) {
                Element parent = (Element) formula.getParentNode();
                formulas.put(part + "!" + parent.getAttribute("r"), formula.getTextContent());
            }
        }
        return formulas;
    }

    private static Map<String, String> styles(Map<String, byte[]> parts) throws Exception {
        Map<String, String> styles = new LinkedHashMap<>();
        for (String part : parts.keySet().stream().filter(name -> name.matches("xl/worksheets/sheet[0-9]+\\.xml")).toList()) {
            Document sheet = parse(parts.get(part));
            for (Element cell : elements(sheet.getDocumentElement(), "c"))
                if (cell.hasAttribute("s")) styles.put(part + "!" + cell.getAttribute("r"), cell.getAttribute("s"));
        }
        return styles;
    }

    private static Map<String, Set<String>> coordinates(Map<String, byte[]> parts) throws Exception {
        Map<String, Set<String>> all = new LinkedHashMap<>();
        for (String part : parts.keySet().stream().filter(name -> name.matches("xl/worksheets/sheet[0-9]+\\.xml")).toList()) {
            Set<String> refs = new java.util.HashSet<>();
            for (Element cell : elements(parse(parts.get(part)).getDocumentElement(), "c")) refs.add(cell.getAttribute("r"));
            all.put(part, refs);
        }
        return all;
    }

    private static Map<String, String> templateFeatures(Map<String, byte[]> parts) throws Exception {
        Map<String, String> features = new LinkedHashMap<>();
        for (int i = 1; i <= 6; i++) {
            String part = "xl/worksheets/sheet" + i + ".xml";
            Document sheet = parse(parts.get(part));
            for (String name : List.of("dimension", "mergeCell", "autoFilter", "dataValidation", "conditionalFormatting",
                    "pageMargins", "pageSetup", "printOptions", "sheetViews", "sheetFormatPr", "cols", "drawing", "legacyDrawing")) {
                List<String> values = new ArrayList<>();
                for (Element node : elements(sheet.getDocumentElement(), name)) values.add(significant(node));
                features.put(part + "!" + name, String.join("|", values));
            }
        }
        return features;
    }

    private static String significant(Element node) {
        StringBuilder value = new StringBuilder(node.getLocalName());
        for (int i = 0; i < node.getAttributes().getLength(); i++) {
            var attr = node.getAttributes().item(i);
            value.append('|').append(attr.getNodeName()).append('=').append(attr.getNodeValue());
        }
        return value.toString();
    }

    private static Map<String, String> sheetVisibility(Map<String, byte[]> parts) throws Exception {
        Document workbook = parse(parts.get("xl/workbook.xml"));
        Map<String, String> sheets = new LinkedHashMap<>();
        for (Element sheet : elements(workbook.getDocumentElement(), "sheet"))
            sheets.put(sheet.getAttribute("name"), sheet.getAttribute("state"));
        return sheets;
    }

    private static Map<String, String> cellValues(Map<String, byte[]> parts, String sheet) throws Exception {
        Map<String, String> values = new LinkedHashMap<>();
        Document document = parse(parts.get(sheet));
        Map<Integer, String> shared = sharedStrings(parts);
        for (Element cell : elements(document.getDocumentElement(), "c"))
            values.put(cell.getAttribute("r"), value(document, cell.getAttribute("r"), shared));
        return values;
    }

    private static String visibleText(Map<String, byte[]> parts, List<Integer> sheetNumbers) throws Exception {
        StringBuilder text = new StringBuilder();
        Map<Integer, String> shared = sharedStrings(parts);
        for (int number : sheetNumbers) {
            Document document = parse(parts.get("xl/worksheets/sheet" + number + ".xml"));
            for (Element cell : elements(document.getDocumentElement(), "c"))
                text.append(value(document, cell.getAttribute("r"), shared)).append('\n');
        }
        return text.toString();
    }

    private static Element cell(Document sheet, String address) {
        Element cell = cellIndex(sheet).get(address);
        if (cell != null) return cell;
        fail("Нет ячейки " + address);
        throw new AssertionError();
    }

    private static boolean hasCell(Document sheet, String address) {
        return cellIndex(sheet).containsKey(address);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Element> cellIndex(Document sheet) {
        Map<String, Element> index = (Map<String, Element>) sheet.getUserData(CELL_INDEX_KEY);
        if (index != null) return index;
        index = new HashMap<>();
        for (Element cell : elements(sheet.getDocumentElement(), "c")) index.put(cell.getAttribute("r"), cell);
        sheet.setUserData(CELL_INDEX_KEY, index, null);
        return index;
    }

    private static Element child(Element parent, String localName) {
        for (Node node = parent.getFirstChild(); node != null; node = node.getNextSibling())
            if (node instanceof Element element && localName.equals(element.getLocalName())) return element;
        return null;
    }

    private static Element first(Document document, String localName) {
        NodeList nodes = document.getElementsByTagNameNS(MAIN_NS, localName);
        return nodes.getLength() == 0 ? null : (Element) nodes.item(0);
    }

    private static List<Element> elements(Element root, String localName) {
        NodeList nodes = root.getElementsByTagNameNS(MAIN_NS, localName);
        List<Element> elements = new ArrayList<>();
        for (int i = 0; i < nodes.getLength(); i++) elements.add((Element) nodes.item(i));
        return elements;
    }

    private static byte[] resource(String path) throws IOException {
        try (InputStream input = ExcelReportTest.class.getResourceAsStream("/" + path)) {
            if (input == null) throw new IOException("Не найден ресурс " + path);
            return input.readAllBytes();
        }
    }
}
