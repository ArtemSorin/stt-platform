package ru.sttplatform.analytics.export;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Загружает и проверяет явную карту Java-вопросов в ячейки анкеты IT One. */
public final class ItOneReportLayout {
    private static final String RESOURCE = "/interview/it-one-report-layout.tsv";
    private static final Pattern ADDRESS = Pattern.compile("Вопросы!E([0-9]+)");
    private static final Set<String> ROLES = Set.of("JAVA_FOUNDATION", "JAVA_PLATFORM", "JAVA_DATA",
            "JAVA_BACKEND", "SENIOR_PROFILE");
    private static final Map<String, Set<Integer>> ROLE_ROWS = Map.of(
            "JAVA_FOUNDATION", Set.of(2, 3, 4, 5, 6, 7, 8, 9),
            "JAVA_PLATFORM", Set.of(11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21, 22, 23, 24, 25, 26, 27, 28, 29, 30),
            "JAVA_DATA", Set.of(32, 33, 34, 35, 36, 37, 38, 39, 40, 41, 42),
            "JAVA_BACKEND", Set.of(59, 60, 61, 62, 63, 64, 65, 66, 67, 68),
            "SENIOR_PROFILE", Set.of(56));
    private static final Set<String> EXPECTED_IDS = expectedIds();
    private static final Set<Integer> MANDATORY_ROWS = Set.of(11, 17, 32, 33, 40);

    private final List<RowBinding> bindings;
    private final Map<String, RowBinding> byId;

    private ItOneReportLayout(List<RowBinding> bindings) {
        this.bindings = List.copyOf(bindings);
        Map<String, RowBinding> index = new LinkedHashMap<>();
        for (RowBinding binding : bindings) index.put(binding.questionId(), binding);
        this.byId = Collections.unmodifiableMap(index);
    }

    /** Загружает карту из classpath и проверяет её против фиксированной геометрии шаблона.
     * @return проверенная карта из 50 строк
     * @throws IOException если ресурс отсутствует или недоступен
     */
    public static ItOneReportLayout load() throws IOException {
        InputStream resource = ItOneReportLayout.class.getResourceAsStream(RESOURCE);
        if (resource == null) throw new IOException("Не найдена карта строк IT One: " + RESOURCE);
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(resource, StandardCharsets.UTF_8))) {
            List<RowBinding> bindings = new ArrayList<>();
            String line;
            int lineNumber = 0;
            while ((line = reader.readLine()) != null) {
                lineNumber++;
                if (lineNumber == 1) line = line.replace("\uFEFF", "");
                if (line.isBlank() || line.stripLeading().startsWith("#")) continue;
                String[] fields = line.split("\t", -1);
                if (fields.length != 6) throw invalid(lineNumber, "ожидалось 6 полей");
                Matcher address = ADDRESS.matcher(fields[1]);
                if (!address.matches()) throw invalid(lineNumber, "недопустимый адрес " + fields[1]);
                int row = Integer.parseInt(address.group(1));
                if (!ROLE_ROWS.containsKey(fields[2]) || !ROLE_ROWS.get(fields[2]).contains(row))
                    throw invalid(lineNumber, "строка не входит в секцию " + fields[2]);
                if (fields[3].isBlank()) throw invalid(lineNumber, "не задан заголовок секции");
                if (!Set.of("HIGH", "NORMAL").contains(fields[4]))
                    throw invalid(lineNumber, "недопустимый приоритет " + fields[4]);
                if (!Set.of("true", "false").contains(fields[5]))
                    throw invalid(lineNumber, "недопустимый признак обязательного вопроса");
                bindings.add(new RowBinding(fields[0], fields[1], row, fields[2], fields[3], fields[4],
                        Boolean.parseBoolean(fields[5])));
            }
            validate(bindings);
            return new ItOneReportLayout(bindings);
        }
    }

    static void validate(List<RowBinding> bindings) throws IOException {
        Map<String, RowBinding> byId = new LinkedHashMap<>();
        Map<String, RowBinding> byAddress = new LinkedHashMap<>();
        Set<Integer> requiredRows = new java.util.HashSet<>();
        for (RowBinding binding : bindings) {
            if (!binding.questionId().matches("Q[0-9]{3}")) throw new IOException("Недопустимый ID: " + binding.questionId());
            Matcher address = ADDRESS.matcher(binding.address());
            if (!address.matches() || Integer.parseInt(address.group(1)) != binding.row())
                throw new IOException("Недопустимый адрес строки: " + binding.address());
            if (!ROLE_ROWS.containsKey(binding.summaryRole()) || !ROLE_ROWS.get(binding.summaryRole()).contains(binding.row()))
                throw new IOException("Строка вне секции " + binding.summaryRole() + ": " + binding.address());
            if (byId.putIfAbsent(binding.questionId(), binding) != null)
                throw new IOException("Повторный вопрос в карте: " + binding.questionId());
            if (byAddress.putIfAbsent(binding.address(), binding) != null)
                throw new IOException("Повторный адрес в карте: " + binding.address());
            if (binding.mandatory()) {
                if (!"HIGH".equals(binding.priority())) throw new IOException("Обязательный вопрос без высокого приоритета: " + binding.questionId());
                requiredRows.add(binding.row());
            }
        }
        if (!byId.keySet().equals(EXPECTED_IDS)) throw new IOException("Карта должна содержать Q001–Q050 без пропусков и дублей");
        if (!requiredRows.equals(MANDATORY_ROWS)) throw new IOException("Карта не совпадает с обязательными строками сводки");
    }

    private static Set<String> expectedIds() {
        java.util.HashSet<String> ids = new java.util.HashSet<>();
        for (int i = 1; i <= 50; i++) ids.add("Q" + String.format(java.util.Locale.ROOT, "%03d", i));
        return Set.copyOf(ids);
    }

    private static IOException invalid(int lineNumber, String message) {
        return new IOException("Ошибка карты IT One, строка " + lineNumber + ": " + message);
    }

    /** Все привязки в исходном порядке редакторской карты. */
    public List<RowBinding> bindings() { return bindings; }

    /** Привязка устойчивого ID к одной строке шаблона.
     * @param questionId ID вопроса
     * @return привязка или {@code null}, если ID не входит в текущую карту
     */
    public RowBinding byId(String questionId) { return byId.get(questionId); }

    /** Привязка строки к существующему адресу книги.
     * @param questionId устойчивый ID вопроса
     * @param address адрес ячейки вопроса
     * @param row номер строки в листе «Вопросы»
     * @param summaryRole группа с уже существующей формулой сводки
     * @param sectionTitle заголовок группы
     * @param priority приоритет, отображаемый в анкете
     * @param mandatory попадает ли вопрос в существующую обязательную сводку
     */
    public record RowBinding(String questionId, String address, int row, String summaryRole,
                             String sectionTitle, String priority, boolean mandatory) {}
}
