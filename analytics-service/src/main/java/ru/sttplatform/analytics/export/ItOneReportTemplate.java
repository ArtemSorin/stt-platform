package ru.sttplatform.analytics.export;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import ru.sttplatform.analytics.engine.InterviewDetails;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.transform.OutputKeys;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/** Заполняет только значения ячеек в закреплённой книге IT One и сохраняет исходные формулы и оформление. */
public final class ItOneReportTemplate {
    static final String TEMPLATE_RESOURCE = "/report/it-one-template.xlsx";
    static final String TEMPLATE_SHA256 = "26451fc9a9e3c5e189f32abeee6814757c1aa5da6d276b71cfadd0978a60a7ff";
    private static final String MAIN_NS = "http://schemas.openxmlformats.org/spreadsheetml/2006/main";
    private static final String CELL_INDEX_KEY = ItOneReportTemplate.class.getName() + ".cellIndex";
    private static final Pattern CELL = Pattern.compile("(?s)<c\\b(?=[^>]*\\bt=\"s\")[^>]*>.*?</c>");
    private static final Pattern SHARED_INDEX = Pattern.compile("<v>([0-9]+)</v>");
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("dd.MM.yyyy", Locale.ROOT);
    private static final Set<String> JAVA_IDS = javaIds();
    private static final Set<Integer> MAIN_ROWS = rows(2, 9, 11, 30, 32, 42, 59, 68);
    private static final Set<Integer> PROFILE_ROWS = rows(46, 48, 50, 54, 56, 58);
    private static final Set<Integer> BONUS_ROWS = rows(71, 92);

    private ItOneReportTemplate() {}

    /** Собирает XLSX по тем же байтам шаблона, которые включены в приложение.
     * @param details фактические ответы и состояние выбранной версии банка
     * @return готовый XLSX
     * @throws IOException если шаблон или XML-пакет недоступен либо повреждён
     */
    public static byte[] build(InterviewDetails details) throws IOException {
        return build(details, null);
    }

    /** Строит анкету по подтверждённой последовательности, либо по старому снимку.
     * @param details данные оценки
     * @param asked предъявления из журнала, {@code null} для старого формата
     * @return готовая книга
     * @throws IOException если данные или шаблон повреждены
     */
    public static byte[] build(InterviewDetails details, List<AskedQuestion> asked) throws IOException {
        return build(details, asked, List.of());
    }

    /** Формирует книгу с ответами, связанными с предъявлениями.
     * @param details данные оценки
     * @param asked подтверждённые вопросы
     * @param answers итоговые ответы по номеру попытки
     * @return готовая книга
     * @throws IOException если данные нельзя разместить в шаблоне
     */
    public static byte[] build(InterviewDetails details, List<AskedQuestion> asked,
                               List<OccurrenceAnswer> answers) throws IOException {
        if (details == null) throw new IllegalArgumentException("Нет данных интервью для XLSX");
        byte[] template = readTemplate();
        ItOneReportLayout layout = ItOneReportLayout.load();
        Map<String, InterviewDetails.ReportQuestion> questions = indexQuestions(details, layout);
        Map<String, byte[]> parts = unzip(template);

        Document summary = parse(required(parts, "xl/worksheets/sheet1.xml"));
        Document questionSheet = parse(required(parts, "xl/worksheets/sheet2.xml"));
        Document tasks = parse(required(parts, "xl/worksheets/sheet3.xml"));
        Map<Integer, Integer> scores = new HashMap<>();

        List<ItOneAssessment.Result> occurrenceAssessments = asked == null ? null : new ArrayList<>();
        fillSummaryMetadata(summary, details, questions, layout, occurrenceAssessments);
        clearQuestionContent(questionSheet);
        if (asked == null) fillQuestions(questionSheet, questions, layout, scores);
        else {
            fillAskedQuestions(questionSheet, questions, layout, scores, asked, answers, occurrenceAssessments);
            setInline(summary, "D5", summaryText(details, questions, layout, occurrenceAssessments));
        }
        if (asked != null) clearCell(questionSheet, "D55");
        clearTaskExamples(tasks);
        updateQuestionFormulaCaches(questionSheet, scores);
        updateSummaryFormulaCaches(summary, questionSheet, scores, layout, asked);

        parts.put("xl/worksheets/sheet1.xml", serialize(summary));
        parts.put("xl/worksheets/sheet2.xml", serialize(questionSheet));
        parts.put("xl/worksheets/sheet3.xml", serialize(tasks));
        compactSharedStrings(parts);
        return zip(parts);
    }

    private static void fillAskedQuestions(Document sheet, Map<String, InterviewDetails.ReportQuestion> questions,
                                           ItOneReportLayout layout, Map<Integer, Integer> scores,
                                           List<AskedQuestion> asked, List<OccurrenceAnswer> answers,
                                           List<ItOneAssessment.Result> assessments) throws IOException {
        var groups = AskedQuestionGroups.group(asked, questions.keySet());
        Map<Long, String> answerText = new HashMap<>();
        Map<Long, InterviewDetails.QuestionDetail> answerResults = new HashMap<>();
        for (var answer : answers) {
            if (answerText.putIfAbsent(answer.attemptId(), answer.text() == null ? "" : answer.text()) != null)
                throw new IOException("Повторный ответ одной попытки");
            if (answer.result() != null) answerResults.put(answer.attemptId(), answer.result());
        }
        var rows = layout.bindings().stream().map(ItOneReportLayout.RowBinding::row).sorted().toList();
        if (groups.size() > rows.size()) throw new IOException("Недостаточно строк шаблона для заданных вопросов");
        // Столбец B объединяет несколько строк, поэтому его нельзя заполнять как отдельные ячейки.
        Map<Integer, java.util.Set<String>> topicsByMergedCell = new LinkedHashMap<>();
        for (int i = 0; i < groups.size(); i++) {
            int row = rows.get(i);
            int anchor = row <= 9 ? 2 : row <= 30 ? 11 : row <= 42 ? 32 : row <= 57 ? 44 : 59;
            topicsByMergedCell.computeIfAbsent(anchor, ignored -> new java.util.LinkedHashSet<>())
                    .add(questions.get(groups.get(i).main().questionId()).topic());
        }
        for (var entry : topicsByMergedCell.entrySet())
            setInline(sheet, "B" + entry.getKey(), String.join(", ", entry.getValue()));
        for (int i = 0; i < groups.size(); i++) {
            var group = groups.get(i);
            int row = rows.get(i);
            // В образце часть строк скрыта: предъявленный вопрос должен оставаться видимым.
            ((Element) cell(sheet, "E" + row).getParentNode()).removeAttribute("hidden");
            var question = questions.get(group.main().questionId());
            StringBuilder prompt = new StringBuilder(group.main().text());
            for (var followUp : group.followUps()) prompt.append("\nУВ: ").append(followUp.text());
            setInline(sheet, "E" + row, prompt.toString());
            setInline(sheet, "K" + row, question.criteria());
            setInline(sheet, "L" + row, question.criteria());
            setInline(sheet, "M" + row, question.criteria());
            setInline(sheet, "N" + row, question.reference());
            InterviewDetails.QuestionDetail result = null;
            for (var occurrence : java.util.stream.Stream.concat(
                    java.util.stream.Stream.of(group.main()), group.followUps().stream()).toList()) {
                var candidate = answerResults.get(occurrence.attemptId());
                if (candidate != null && result != null && candidate != result)
                    throw new IOException("Ответы одного вопроса относятся к разным предъявлениям");
                if (candidate != null) result = candidate;
            }
            var occurrenceQuestion = new InterviewDetails.ReportQuestion(question.questionId(), question.level(),
                    question.topic(), question.question(), question.reference(), question.criteria(), question.followUps(),
                    result == null ? InterviewDetails.AnswerState.SKIPPED : InterviewDetails.AnswerState.ANSWERED, result);
            var assessment = ItOneAssessment.evaluate(occurrenceQuestion);
            assessments.add(assessment);
            StringBuilder comment = new StringBuilder("Тема: ").append(question.topic()).append("\n")
                    .append(assessment.comment());
            for (var occurrence : java.util.stream.Stream.concat(
                    java.util.stream.Stream.of(group.main()), group.followUps().stream()).toList()) {
                String answer = answerText.get(occurrence.attemptId());
                if (answer != null && !answer.isBlank())
                    comment.append("\nОтвет на ").append(occurrence.followUpId() == null ? "вопрос" : "уточнение")
                            .append(": ").append(answer);
            }
            setInline(sheet, "I" + row, comment.toString());
            if (assessment.score() != null) {
                setNumber(sheet, "F" + row, assessment.score());
                scores.put(row, assessment.score());
            }
        }
    }

    private static byte[] readTemplate() throws IOException {
        try (InputStream input = ItOneReportTemplate.class.getResourceAsStream(TEMPLATE_RESOURCE)) {
            if (input == null) throw new IOException("Не найден утверждённый шаблон IT One: " + TEMPLATE_RESOURCE);
            byte[] bytes = input.readAllBytes();
            if (!TEMPLATE_SHA256.equalsIgnoreCase(sha256(bytes)))
                throw new IOException("Шаблон IT One не совпадает с утверждённой версией SHA-256 " + TEMPLATE_SHA256);
            return bytes;
        }
    }

    private static Map<String, InterviewDetails.ReportQuestion> indexQuestions(InterviewDetails details,
                                                                                ItOneReportLayout layout) throws IOException {
        Map<String, InterviewDetails.ReportQuestion> indexed = new LinkedHashMap<>();
        for (InterviewDetails.ReportQuestion question : details.reportQuestions()) {
            if (indexed.putIfAbsent(question.questionId(), question) != null)
                throw new IOException("Повторный вопрос в данных XLSX: " + question.questionId());
        }
        Set<String> knownJavaIds = new HashSet<>(indexed.keySet());
        knownJavaIds.retainAll(JAVA_IDS);
        if (!knownJavaIds.isEmpty() && !indexed.keySet().equals(JAVA_IDS))
            throw new IOException("Неполный Java-банк для IT One: ожидаются все 50 ID Q001–Q050");
        if (indexed.size() == 50) {
            Set<String> mapped = new HashSet<>();
            for (ItOneReportLayout.RowBinding binding : layout.bindings()) mapped.add(binding.questionId());
            if (!indexed.keySet().equals(mapped)) throw new IOException("Состав вопросов не совпадает с картой IT One");
        }
        return indexed;
    }

    private static void fillSummaryMetadata(Document summary, InterviewDetails details,
                                            Map<String, InterviewDetails.ReportQuestion> questions,
                                            ItOneReportLayout layout, List<ItOneAssessment.Result> assessments) throws IOException {
        setInline(summary, "D2", details.candidate());
        clearCell(summary, "D3"); // Имя интервьюера заполняется только из реальных метаданных.
        String date = details.startedAt() == null ? ""
                : DATE.format(details.startedAt().atZone(ZoneId.of("Europe/Moscow")).toLocalDate());
        setInline(summary, "D4", date);
        setInline(summary, "D5", summaryText(details, questions, layout, assessments));
        clearCell(summary, "D6"); // Ручная оценка не подменяется автоматической.
    }

    private static String summaryText(InterviewDetails details,
                                      Map<String, InterviewDetails.ReportQuestion> questions,
                                      ItOneReportLayout layout, List<ItOneAssessment.Result> occurrenceAssessments) {
        int frida = 0, partial = 0, fallback = 0, withoutScore = 0;
        var assessments = occurrenceAssessments == null ? layout.bindings().stream()
                .map(binding -> questions.get(binding.questionId()))
                .map(question -> question == null ? null : ItOneAssessment.evaluate(question)).toList()
                : occurrenceAssessments;
        for (ItOneAssessment.Result assessment : assessments) {
            if (assessment == null) { withoutScore++; continue; }
            switch (assessment.source()) {
                case FRIDA -> frida++;
                case PARTIAL_FRIDA -> partial++;
                case BANK_FALLBACK -> fallback++;
                case NONE -> withoutScore++;
            }
        }
        String transcript = details.settings().getOrDefault("Источник итогового текста", "текущий текст ответа");
        String scoring = details.settings().getOrDefault("Состояние оценки FRIDA", "оценка доступна по данным ответа");
        return String.format(Locale.ROOT,
                "Ответов получено: %d из %d. Оценок FRIDA: %d; частичных оценок FRIDA: %d; резервных оценок: %d; без оценки: %d. Итоговый текст: %s. %s.",
                details.answeredQuestions(), details.plannedQuestions(), frida, partial, fallback, withoutScore,
                transcript, scoring);
    }

    private static void clearQuestionContent(Document sheet) throws IOException {
        for (int row : MAIN_ROWS) clearColumns(sheet, row, "BCDEFIKLMN");
        for (int row : PROFILE_ROWS) clearColumns(sheet, row, "BCDEFIKLMN");
        for (int row : BONUS_ROWS) clearColumns(sheet, row, "BCDEFIKLMN");
        clearCell(sheet, "D45");
        clearCell(sheet, "D49");
        clearCell(sheet, "D70");
        // Ссылки образца ведут к прежним бизнес-аналитическим материалам.
        Element hyperlinks = first(sheet, "hyperlinks");
        if (hyperlinks != null) hyperlinks.getParentNode().removeChild(hyperlinks);
    }

    private static void fillQuestions(Document sheet, Map<String, InterviewDetails.ReportQuestion> questions,
                                      ItOneReportLayout layout, Map<Integer, Integer> scores) throws IOException {
        Map<String, Integer> sectionHeaderRows = new LinkedHashMap<>();
        for (ItOneReportLayout.RowBinding binding : layout.bindings()) {
            sectionHeaderRows.putIfAbsent(binding.summaryRole(), binding.row());
        }
        for (ItOneReportLayout.RowBinding binding : layout.bindings()) {
            int row = binding.row();
            if (!"SENIOR_PROFILE".equals(binding.summaryRole())
                    && sectionHeaderRows.get(binding.summaryRole()) == row)
                setInline(sheet, "B" + row, binding.sectionTitle());
            InterviewDetails.ReportQuestion question = questions.get(binding.questionId());
            if (question == null) continue;

            // В образце отдельные типовые слоты намеренно отсутствуют для части вопросов.
            setInlineIfPresent(sheet, "C" + row, "Фикс");
            setInline(sheet, "D" + row, binding.priority().equals("HIGH") ? "Высокий приоритет" : "Средний приоритет");
            setInline(sheet, binding.address().substring(binding.address().indexOf('!') + 1),
                    question.question() + " — Тема: " + question.topic());
            setInline(sheet, "K" + row, question.criteria());
            setInline(sheet, "L" + row, question.criteria());
            setInline(sheet, "M" + row, question.criteria());
            setInline(sheet, "N" + row, question.reference());
            ItOneAssessment.Result assessment = ItOneAssessment.evaluate(question);
            setInline(sheet, "I" + row, assessmentComment(question, assessment.comment()));
            if (assessment.score() == null) clearCell(sheet, "F" + row);
            else {
                setNumber(sheet, "F" + row, assessment.score());
                scores.put(row, assessment.score());
            }
        }
        setInline(sheet, "B44", "ПРОФИЛЬ JAVA");
        setInline(sheet, "D44", "Только для Senior кандидатов");
        setInline(sheet, "D55", "Профиль Java: production-инцидент");
    }

    /** Добавляет фактически заданные уточнения в существующее поле комментария, не расширяя форму. */
    private static String assessmentComment(InterviewDetails.ReportQuestion question, String comment) {
        Set<String> clarifications = new LinkedHashSet<>();
        if (question.result() != null) for (InterviewDetails.AttemptDetail attempt : question.result().attempts()) {
            if (!attempt.followUp() || attempt.prompt() == null || attempt.prompt().isBlank()) continue;
            String text = attempt.prompt().strip();
            if (attempt.answered() && attempt.answer() != null && !attempt.answer().isBlank())
                text += " — ответ: " + attempt.answer().strip();
            clarifications.add(text);
        }
        if (clarifications.isEmpty()) question.followUps().stream().filter(InterviewDetails.FollowUpInfo::asked)
                .map(InterviewDetails.FollowUpInfo::text).filter(text -> text != null && !text.isBlank())
                .map(String::strip).forEach(clarifications::add);
        if (clarifications.isEmpty()) return comment;
        return comment + " Заданные уточнения: " + String.join("; ", clarifications) + ".";
    }

    private static void clearTaskExamples(Document tasks) throws IOException {
        for (int row = 3; row <= 27; row++) clearColumns(tasks, row, "ABCDE");
    }

    private static void updateQuestionFormulaCaches(Document sheet, Map<Integer, Integer> scores) throws IOException {
        for (int row : union(MAIN_ROWS, PROFILE_ROWS, BONUS_ROWS)) {
            if (hasFormula(sheet, "G" + row)) {
                Integer score = scores.get(row);
                setFormulaCache(sheet, "G" + row, score == null ? FormulaValue.text("") : FormulaValue.number(score));
            }
        }
        for (int row : BONUS_ROWS) {
            if (hasFormula(sheet, "H" + row)) setFormulaCache(sheet, "H" + row, FormulaValue.number(0));
        }
        if (hasFormula(sheet, "H93")) setFormulaCache(sheet, "H93", FormulaValue.number(0));

        setAverageCache(sheet, "F10", scores, 2, 9);
        setAverageCache(sheet, "F31", scores, 11, 30);
        setAverageCache(sheet, "F43", scores, 32, 42);
        setAverageCache(sheet, "F48", scores, 46, 48);
        setAverageCache(sheet, "F54", scores, 50, 54);
        setAverageCache(sheet, "F58", scores, 56, 58);
        setAverageCache(sheet, "F69", scores, 59, 68);
    }

    private static void updateSummaryFormulaCaches(Document summary, Document questionSheet,
                                                  Map<Integer, Integer> scores,
                                                  ItOneReportLayout layout, List<AskedQuestion> asked) throws IOException {
        setFormulaCache(summary, "C12", FormulaValue.text(cellText(questionSheet, "B2")));
        setFormulaCache(summary, "C13", FormulaValue.text(cellText(questionSheet, "B11")));
        setFormulaCache(summary, "C14", FormulaValue.text(cellText(questionSheet, "B59")));
        setFormulaCache(summary, "C15", FormulaValue.text(cellText(questionSheet, "B32")));
        setFormulaCache(summary, "C17", FormulaValue.text(cellText(questionSheet, "D45")));
        setFormulaCache(summary, "C18", FormulaValue.text(cellText(questionSheet, "D49")));
        setFormulaCache(summary, "C19", FormulaValue.text(cellText(questionSheet, "D55")));

        Map<String, Double> roleAverages = new HashMap<>();
        roleAverages.put("JAVA_FOUNDATION", average(scores, 2, 9));
        roleAverages.put("JAVA_PLATFORM", average(scores, 11, 30));
        roleAverages.put("JAVA_DATA", average(scores, 32, 42));
        roleAverages.put("JAVA_BACKEND", average(scores, 59, 68));
        roleAverages.put("SENIOR_PROFILE", average(scores, 56, 58));
        Map<String, String> summaryRefs = Map.of("JAVA_FOUNDATION", "G12", "JAVA_PLATFORM", "G13",
                "JAVA_BACKEND", "G14", "JAVA_DATA", "G15", "SENIOR_PROFILE", "G19");
        if (asked != null) {
            for (var entry : Map.of("JAVA_FOUNDATION", "C12", "JAVA_PLATFORM", "C13",
                    "JAVA_BACKEND", "C14", "JAVA_DATA", "C15").entrySet()) {
                String title = layout.bindings().stream().filter(item -> item.summaryRole().equals(entry.getKey()))
                        .findFirst().orElseThrow(() -> new IOException("Отсутствует группа отчёта")).sectionTitle();
                child(cell(summary, entry.getValue()), "f").setTextContent("\"" + title.replace("\"", "\"\"") + "\"");
                setFormulaCache(summary, entry.getValue(), FormulaValue.text(title));
            }
            var slots = layout.bindings().stream().map(ItOneReportLayout.RowBinding::row).sorted().toList();
            Map<String, List<Integer>> groupedRows = new HashMap<>();
            int slot = 0;
            for (AskedQuestion question : asked) {
                if (question.followUpId() != null) continue;
                var binding = layout.bindings().stream()
                        .filter(item -> item.questionId().equals(question.questionId())).findFirst()
                        .orElseThrow(() -> new IOException("Вопрос отсутствует в карте отчёта"));
                groupedRows.computeIfAbsent(binding.summaryRole(), ignored -> new ArrayList<>()).add(slots.get(slot++));
            }
            for (var entry : summaryRefs.entrySet()) {
                var group = groupedRows.getOrDefault(entry.getKey(), List.of());
                String refs = group.stream().map(row -> "Вопросы!F" + row)
                        .collect(java.util.stream.Collectors.joining(","));
                String formula = group.isEmpty() ? "0" : "IF(COUNT(" + refs + ")=0,0,AVERAGE(" + refs + "))";
                child(cell(summary, entry.getValue()), "f").setTextContent(formula);
                double mean = group.stream().filter(scores::containsKey).mapToInt(scores::get).average().orElse(0);
                roleAverages.put(entry.getKey(), mean);
            }
        }
        for (Map.Entry<String, String> item : summaryRefs.entrySet())
            setFormulaCache(summary, item.getValue(), FormulaValue.number(roleAverages.get(item.getKey())));
        setFormulaCache(summary, "G16", FormulaValue.number(0));
        setFormulaCache(summary, "G17", FormulaValue.number(0));
        setFormulaCache(summary, "G18", FormulaValue.number(0));

        var mandatory = layout.bindings().stream().filter(ItOneReportLayout.RowBinding::mandatory)
                .sorted(java.util.Comparator.comparingInt(ItOneReportLayout.RowBinding::row)).toList();
        if (mandatory.size() != 5) throw new IOException("Неверное число обязательных вопросов в карте IT One");
        Map<String, Integer> actualRows = new HashMap<>();
        if (asked != null) {
            var slots = layout.bindings().stream().map(ItOneReportLayout.RowBinding::row).sorted().toList();
            int slot = 0;
            for (AskedQuestion question : asked) if (question.followUpId() == null)
                actualRows.putIfAbsent(question.questionId(), slots.get(slot++));
        }
        for (int i = 0; i < mandatory.size(); i++) {
            int row = 22 + i;
            Integer questionRow = asked == null ? Integer.valueOf(mandatory.get(i).row()) : actualRows.get(mandatory.get(i).questionId());
            if (asked != null) {
                child(cell(summary, "C" + row), "f").setTextContent(questionRow == null ? "\"\"" : "Вопросы!E" + questionRow);
                child(cell(summary, "G" + row), "f").setTextContent(questionRow == null ? "\"\""
                        : "IF(Вопросы!F" + questionRow + " = \"\", \"\", Вопросы!F" + questionRow + ")");
            }
            if (questionRow == null) {
                setFormulaCache(summary, "C" + row, FormulaValue.text(""));
                setFormulaCache(summary, "G" + row, FormulaValue.text(""));
                continue;
            }
            setFormulaCache(summary, "C" + row, FormulaValue.text(cellText(questionSheet, "E" + questionRow)));
            Integer score = scores.get(questionRow);
            setFormulaCache(summary, "G" + row, score == null ? FormulaValue.text("") : FormulaValue.number(score));
        }

        List<Double> groupScores = List.of(roleAverages.get("JAVA_FOUNDATION"), roleAverages.get("JAVA_PLATFORM"),
                roleAverages.get("JAVA_DATA"), roleAverages.get("JAVA_BACKEND"));
        List<Double> scoredGroups = groupScores.stream().filter(value -> value > 0).toList();
        if (scoredGroups.isEmpty()) {
            setFormulaCache(summary, "D7", FormulaValue.text("Нет данных"));
            setFormulaCache(summary, "G7", FormulaValue.text("Нет данных"));
        } else {
            double result = Math.round(scoredGroups.stream().mapToDouble(Double::doubleValue).average().orElse(0) * 10.0) / 10.0;
            setFormulaCache(summary, "D7", FormulaValue.number(result));
            setFormulaCache(summary, "G7", FormulaValue.text(level(result)));
        }
    }

    private static String level(double score) {
        if (score < 1.4) return "Нет знаний";
        if (score <= 2.3) return "Junior";
        if (score <= 3.3) return "Regular";
        if (score <= 4.3) return "Senior";
        return "Expert";
    }

    private static void setAverageCache(Document sheet, String cell, Map<Integer, Integer> scores,
                                        int firstRow, int lastRow) throws IOException {
        if (hasFormula(sheet, cell)) setFormulaCache(sheet, cell, FormulaValue.number(average(scores, firstRow, lastRow)));
    }

    private static double average(Map<Integer, Integer> scores, int firstRow, int lastRow) {
        int count = 0;
        int total = 0;
        for (int row = firstRow; row <= lastRow; row++) {
            Integer score = scores.get(row);
            if (score != null) { total += score; count++; }
        }
        return count == 0 ? 0 : (double) total / count;
    }

    private static String cellText(Document sheet, String address) throws IOException {
        Element cell = cell(sheet, address);
        Element inline = child(cell, "is");
        if (inline != null) return inline.getTextContent();
        Element value = child(cell, "v");
        if (value == null) return "";
        if ("s".equals(cell.getAttribute("t")))
            throw new IOException("Ожидался уже обновлённый текст в " + address + ", а найден индекс shared string");
        return value.getTextContent();
    }

    private static void clearColumns(Document sheet, int row, String columns) throws IOException {
        for (int i = 0; i < columns.length(); i++) {
            String address = columns.charAt(i) + Integer.toString(row);
            if (hasCell(sheet, address) && !hasFormula(sheet, address)) clearCell(sheet, address);
        }
    }

    private static void setInline(Document sheet, String address, String value) throws IOException {
        // Excel не хранит текст свыше 32767 UTF-16 единиц в одной ячейке.
        if (value != null && value.length() > 32767)
            throw new IOException("Текст не помещается в ячейку Excel " + address);
        Element target = cell(sheet, address);
        if (child(target, "f") != null) throw new IOException("Нельзя заменять формулу в " + address);
        removeValues(target);
        if (value == null || value.isEmpty()) {
            target.removeAttribute("t");
            return;
        }
        target.setAttribute("t", "inlineStr");
        Element inline = sheet.createElementNS(MAIN_NS, "is");
        Element text = sheet.createElementNS(MAIN_NS, "t");
        String safe = xmlSafe(value);
        if (safe.length() > 32767) safe = safe.substring(0, 32767);
        if (!safe.equals(safe.strip()) || safe.contains("\n")) text.setAttributeNS(XMLConstants.XML_NS_URI, "xml:space", "preserve");
        text.setTextContent(safe);
        inline.appendChild(text);
        target.appendChild(inline);
    }

    private static void setInlineIfPresent(Document sheet, String address, String value) throws IOException {
        if (hasCell(sheet, address)) setInline(sheet, address, value);
    }

    private static void setNumber(Document sheet, String address, double value) throws IOException {
        Element target = cell(sheet, address);
        if (child(target, "f") != null) throw new IOException("Нельзя заменять формулу в " + address);
        removeValues(target);
        target.removeAttribute("t");
        Element node = sheet.createElementNS(MAIN_NS, "v");
        node.setTextContent(java.math.BigDecimal.valueOf(value).stripTrailingZeros().toPlainString());
        target.appendChild(node);
    }

    private static void clearCell(Document sheet, String address) throws IOException {
        if (!hasCell(sheet, address)) return;
        Element target = cell(sheet, address);
        if (child(target, "f") != null) return;
        removeValues(target);
        target.removeAttribute("t");
    }

    private static void removeValues(Element cell) {
        NodeList children = cell.getChildNodes();
        for (int i = children.getLength() - 1; i >= 0; i--) {
            Node node = children.item(i);
            if (node instanceof Element element && MAIN_NS.equals(element.getNamespaceURI())
                    && ("v".equals(element.getLocalName()) || "is".equals(element.getLocalName())))
                cell.removeChild(node);
        }
    }

    private static void setFormulaCache(Document sheet, String address, FormulaValue result) throws IOException {
        Element target = cell(sheet, address);
        Element formula = child(target, "f");
        if (formula == null) throw new IOException("Ожидалась исходная формула в " + address);
        Element value = child(target, "v");
        if (value == null) {
            value = sheet.createElementNS(MAIN_NS, "v");
            target.appendChild(value);
        }
        if (result.text()) {
            target.setAttribute("t", "str");
            value.setTextContent(result.stringValue());
        } else {
            target.removeAttribute("t");
            value.setTextContent(java.math.BigDecimal.valueOf(result.numberValue()).stripTrailingZeros().toPlainString());
        }
    }

    private static boolean hasFormula(Document sheet, String address) throws IOException {
        return child(cell(sheet, address), "f") != null;
    }

    private static boolean hasCell(Document sheet, String address) {
        return cellIndex(sheet).containsKey(address);
    }

    private static Element cell(Document sheet, String address) throws IOException {
        Element target = cellIndex(sheet).get(address);
        if (target == null) throw new IOException("В шаблоне отсутствует ячейка " + address);
        return target;
    }

    /** Индекс предотвращает повторный линейный обход всех ячеек при заполнении одной книги. */
    @SuppressWarnings("unchecked")
    private static Map<String, Element> cellIndex(Document sheet) {
        Map<String, Element> index = (Map<String, Element>) sheet.getUserData(CELL_INDEX_KEY);
        if (index != null) return index;
        index = new HashMap<>();
        NodeList cells = sheet.getElementsByTagNameNS(MAIN_NS, "c");
        for (int i = 0; i < cells.getLength(); i++) {
            Element candidate = (Element) cells.item(i);
            index.put(candidate.getAttribute("r"), candidate);
        }
        sheet.setUserData(CELL_INDEX_KEY, index, null);
        return index;
    }

    private static Element child(Element parent, String localName) {
        for (Node node = parent.getFirstChild(); node != null; node = node.getNextSibling())
            if (node instanceof Element element && MAIN_NS.equals(element.getNamespaceURI())
                    && localName.equals(element.getLocalName())) return element;
        return null;
    }

    private static Element first(Document document, String localName) {
        NodeList nodes = document.getElementsByTagNameNS(MAIN_NS, localName);
        return nodes.getLength() == 0 ? null : (Element) nodes.item(0);
    }

    private static byte[] serialize(Document document) throws IOException {
        try {
            TransformerFactory factory = TransformerFactory.newInstance();
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            var transformer = factory.newTransformer();
            transformer.setOutputProperty(OutputKeys.ENCODING, "UTF-8");
            transformer.setOutputProperty(OutputKeys.OMIT_XML_DECLARATION, "no");
            transformer.setOutputProperty(OutputKeys.INDENT, "no");
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            transformer.transform(new DOMSource(document), new StreamResult(output));
            return output.toByteArray();
        } catch (Exception error) { throw new IOException("Не удалось записать часть XLSX", error); }
    }

    private static Document parse(byte[] xml) throws IOException {
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(true);
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            factory.setXIncludeAware(false);
            factory.setExpandEntityReferences(false);
            return factory.newDocumentBuilder().parse(new ByteArrayInputStream(xml));
        } catch (Exception error) { throw new IOException("Неправильный XML внутри шаблона IT One", error); }
    }

    private static void compactSharedStrings(Map<String, byte[]> parts) throws IOException {
        byte[] originalSharedStrings = required(parts, "xl/sharedStrings.xml");
        Set<Integer> referenced = new HashSet<>();
        for (Map.Entry<String, byte[]> entry : parts.entrySet()) {
            if (!entry.getKey().matches("xl/worksheets/sheet[0-9]+\\.xml")) continue;
            Matcher cells = CELL.matcher(new String(entry.getValue(), StandardCharsets.UTF_8));
            while (cells.find()) {
                Matcher index = SHARED_INDEX.matcher(cells.group());
                if (!index.find()) throw new IOException("Ячейка shared string не содержит индекс");
                int oldIndex = Integer.parseInt(index.group(1));
                referenced.add(oldIndex);
            }
        }
        Document sharedStrings = parse(originalSharedStrings);
        Element root = sharedStrings.getDocumentElement();
        List<Element> values = elements(root, "si");
        List<Integer> indices = referenced.stream().sorted().toList();
        Map<Integer, Integer> remap = new HashMap<>();
        for (int i = 0; i < indices.size(); i++) {
            int oldIndex = indices.get(i);
            if (oldIndex < 0 || oldIndex >= values.size()) throw new IOException("Некорректный индекс shared string " + oldIndex);
            remap.put(oldIndex, i);
        }
        long referenceCount = 0;
        for (String sheetName : parts.keySet()) {
            if (!sheetName.matches("xl/worksheets/sheet[0-9]+\\.xml")) continue;
            String xml = new String(parts.get(sheetName), StandardCharsets.UTF_8);
            Matcher cells = CELL.matcher(xml);
            StringBuffer changed = new StringBuffer();
            while (cells.find()) {
                Matcher index = SHARED_INDEX.matcher(cells.group());
                if (!index.find()) throw new IOException("Ячейка shared string не содержит индекс");
                int oldIndex = Integer.parseInt(index.group(1));
                Integer newIndex = remap.get(oldIndex);
                if (newIndex == null) throw new IOException("Не удалось перенумеровать shared string " + oldIndex);
                String updatedCell = index.replaceFirst("<v>" + newIndex + "</v>");
                cells.appendReplacement(changed, Matcher.quoteReplacement(updatedCell));
                referenceCount++;
            }
            cells.appendTail(changed);
            parts.put(sheetName, changed.toString().getBytes(StandardCharsets.UTF_8));
        }
        for (int i = values.size() - 1; i >= 0; i--)
            if (!referenced.contains(i)) root.removeChild(values.get(i));
        root.setAttribute("count", Long.toString(referenceCount));
        root.setAttribute("uniqueCount", Integer.toString(indices.size()));
        parts.put("xl/sharedStrings.xml", serialize(sharedStrings));
    }

    private static List<Element> elements(Element root, String localName) {
        List<Element> values = new ArrayList<>();
        for (Node node = root.getFirstChild(); node != null; node = node.getNextSibling())
            if (node instanceof Element element && MAIN_NS.equals(element.getNamespaceURI())
                    && localName.equals(element.getLocalName())) values.add(element);
        return values;
    }

    private static Map<String, byte[]> unzip(byte[] bytes) throws IOException {
        Map<String, byte[]> parts = new LinkedHashMap<>();
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(bytes))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                if (parts.putIfAbsent(entry.getName(), zip.readAllBytes()) != null)
                    throw new IOException("Повторная часть XLSX " + entry.getName());
            }
        }
        return parts;
    }

    private static byte[] zip(Map<String, byte[]> parts) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(output)) {
            for (Map.Entry<String, byte[]> part : parts.entrySet()) {
                ZipEntry entry = new ZipEntry(part.getKey());
                entry.setTime(0L);
                zip.putNextEntry(entry);
                zip.write(part.getValue());
                zip.closeEntry();
            }
        }
        return output.toByteArray();
    }

    private static byte[] required(Map<String, byte[]> parts, String name) throws IOException {
        byte[] part = parts.get(name);
        if (part == null) throw new IOException("В шаблоне отсутствует часть " + name);
        return part;
    }

    private static String sha256(byte[] bytes) throws IOException {
        try { return java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (NoSuchAlgorithmException impossible) { throw new IOException("SHA-256 недоступен", impossible); }
    }

    private static String xmlSafe(String text) {
        StringBuilder safe = new StringBuilder(text.length());
        text.codePoints().filter(code -> code == 0x9 || code == 0xA || code == 0xD
                        || code >= 0x20 && code <= 0xD7FF || code >= 0xE000 && code <= 0xFFFD
                        || code >= 0x10000 && code <= 0x10FFFF)
                .forEach(safe::appendCodePoint);
        return safe.toString();
    }

    private static Set<String> javaIds() {
        Set<String> ids = new HashSet<>();
        for (int i = 1; i <= 50; i++) ids.add("Q" + String.format(Locale.ROOT, "%03d", i));
        return Set.copyOf(ids);
    }

    private static Set<Integer> rows(int... bounds) {
        Set<Integer> result = new HashSet<>();
        for (int i = 0; i < bounds.length; i += 2)
            for (int row = bounds[i]; row <= bounds[i + 1]; row++) result.add(row);
        return Set.copyOf(result);
    }

    private static Set<Integer> union(Set<Integer> left, Set<Integer> right, Set<Integer> third) {
        Set<Integer> merged = new HashSet<>(left);
        merged.addAll(right);
        merged.addAll(third);
        return merged;
    }

    private record FormulaValue(boolean text, String stringValue, double numberValue) {
        static FormulaValue text(String value) { return new FormulaValue(true, value == null ? "" : value, 0); }
        static FormulaValue number(double value) { return new FormulaValue(false, "", value); }
    }
}
