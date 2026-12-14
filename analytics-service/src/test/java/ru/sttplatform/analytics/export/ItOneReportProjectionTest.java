package ru.sttplatform.analytics.export;

import org.junit.jupiter.api.Test;
import ru.sttplatform.analytics.engine.InterviewDetails;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

class ItOneReportProjectionTest {
    @Test
    void projection_contains_each_bank_question_once_and_preserves_session_states() throws Exception {
        var details = ItOneTestBank.details(1.0);
        var layout = ItOneReportLayout.load();
        Map<String, InterviewDetails.ReportQuestion> questions = details.reportQuestions().stream()
                .collect(Collectors.toMap(InterviewDetails.ReportQuestion::questionId, question -> question));

        assertTrue(details.bankVersion().startsWith("sha256:"));
        assertEquals(50, questions.size());
        assertEquals(50, layout.bindings().size());
        assertEquals(new HashSet<>(questions.keySet()), layout.bindings().stream()
                .map(ItOneReportLayout.RowBinding::questionId).collect(Collectors.toSet()));
        assertEquals(InterviewDetails.AnswerState.ANSWERED, questions.get("Q001").answerState());
        assertNotNull(questions.get("Q001").result().verdict());
        assertEquals(InterviewDetails.AnswerState.SKIPPED, questions.get("Q002").answerState());
        assertEquals(InterviewDetails.AnswerState.NOT_SELECTED, questions.get("Q050").answerState());
        assertTrue(questions.get("Q001").followUps().stream().noneMatch(InterviewDetails.FollowUpInfo::asked));
        assertEquals("Вопросы!E56", layout.byId("Q050").address());
    }

    @Test
    void layout_keeps_formula_anchors_and_five_required_questions_explicit() throws Exception {
        var layout = ItOneReportLayout.load();
        Map<Integer, String> requiredRows = layout.bindings().stream().filter(ItOneReportLayout.RowBinding::mandatory)
                .collect(Collectors.toMap(ItOneReportLayout.RowBinding::row, ItOneReportLayout.RowBinding::questionId));
        assertEquals(Map.of(11, "Q013", 17, "Q018", 32, "Q021", 33, "Q034", 40, "Q040"), requiredRows);
        assertEquals("JAVA_FOUNDATION", layout.byId("Q001").summaryRole());
        assertEquals("JAVA_PLATFORM", layout.byId("Q013").summaryRole());
        assertEquals("JAVA_DATA", layout.byId("Q021").summaryRole());
        assertEquals("JAVA_BACKEND", layout.byId("Q024").summaryRole());
    }

    @Test
    void duplicate_ids_addresses_invalid_rows_and_missing_bank_ids_are_rejected() throws Exception {
        var original = ItOneReportLayout.load().bindings();

        List<ItOneReportLayout.RowBinding> duplicateId = new ArrayList<>(original);
        duplicateId.set(1, duplicateId.get(0));
        assertThrows(IOException.class, () -> ItOneReportLayout.validate(duplicateId));

        List<ItOneReportLayout.RowBinding> duplicateAddress = new ArrayList<>(original);
        var binding = duplicateAddress.get(1);
        duplicateAddress.set(1, new ItOneReportLayout.RowBinding(binding.questionId(), duplicateAddress.get(0).address(),
                binding.row(), binding.summaryRole(), binding.sectionTitle(), binding.priority(), binding.mandatory()));
        assertThrows(IOException.class, () -> ItOneReportLayout.validate(duplicateAddress));

        List<ItOneReportLayout.RowBinding> wrongAddress = new ArrayList<>(original);
        binding = wrongAddress.get(0);
        wrongAddress.set(0, new ItOneReportLayout.RowBinding(binding.questionId(), "Вопросы!E99", 2,
                binding.summaryRole(), binding.sectionTitle(), binding.priority(), binding.mandatory()));
        List<ItOneReportLayout.RowBinding> invalid = wrongAddress;
        assertThrows(IOException.class, () -> ItOneReportLayout.validate(invalid));

        List<ItOneReportLayout.RowBinding> missing = original.subList(0, 49);
        assertThrows(IOException.class, () -> ItOneReportLayout.validate(missing));
        assertEquals(50, Set.copyOf(original.stream().map(ItOneReportLayout.RowBinding::questionId).toList()).size());
    }
}
