package ru.sttplatform.analytics.export;

import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.util.List;
import java.util.Set;
import static org.junit.jupiter.api.Assertions.*;

class AskedQuestionGroupsTest {
    @Test void preserves_occurrences_and_follow_up_order() throws Exception {
        var first = new AskedQuestion(1, "Q1", null, "Одинаково", null, 1L, 10);
        var follow = new AskedQuestion(2, "Q1", "F1", "Уточнение", null, 2L, 20);
        var second = new AskedQuestion(3, "Q2", null, "Одинаково", null, 3L, 30);
        var groups = AskedQuestionGroups.group(List.of(first, follow, second), Set.of("Q1", "Q2"));
        assertEquals(2, groups.size());
        assertEquals(List.of(follow), groups.get(0).followUps());
        assertEquals(second, groups.get(1).main());
        assertThrows(IOException.class, () -> AskedQuestionGroups.group(List.of(second, follow), Set.of("Q1", "Q2")));
        assertThrows(IOException.class, () -> AskedQuestionGroups.group(List.of(first), Set.of("Q2")));
    }
}
