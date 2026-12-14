package ru.sttplatform.finalization;

import org.junit.jupiter.api.Test;
import ru.sttplatform.gateway.session.InterviewJournalReplay.AskedQuestion;
import java.io.IOException;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class QuestionJournalCompatibilityTest {
    @Test void distinguishes_legacy_complete_and_partially_recorded_journals() throws Exception {
        var old = new AskedQuestion(1, "Q1", null, null, null, null, 0);
        var current = new AskedQuestion(2, "Q2", null, "Вопрос", null, 3L, 10);
        assertFalse(FinalizationWorker.hasCompleteQuestionTexts(List.of(old)));
        assertTrue(FinalizationWorker.hasCompleteQuestionTexts(List.of(current)));
        assertTrue(FinalizationWorker.hasCompleteQuestionTexts(List.of()));
        assertThrows(IOException.class, () -> FinalizationWorker.hasCompleteQuestionTexts(List.of(old, current)));
    }
}
