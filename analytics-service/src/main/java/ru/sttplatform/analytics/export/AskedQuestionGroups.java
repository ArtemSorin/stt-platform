package ru.sttplatform.analytics.export;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Собирает заданные уточнения под последним предъявлением соответствующего основного вопроса. */
final class AskedQuestionGroups {
    record Group(AskedQuestion main, List<AskedQuestion> followUps) {}

    static List<Group> group(List<AskedQuestion> questions, Set<String> catalogIds) throws IOException {
        List<Group> result = new ArrayList<>();
        AskedQuestion main = null;
        List<AskedQuestion> followUps = new ArrayList<>();
        for (AskedQuestion question : questions) {
            if (question == null || !catalogIds.contains(question.questionId()))
                throw new IOException("Заданный вопрос отсутствует в закреплённом банке");
            if (question.text() == null || question.text().isBlank())
                throw new IOException("В журнале отсутствует формулировка заданного вопроса");
            if (question.followUpId() == null) {
                if (main != null) result.add(new Group(main, List.copyOf(followUps)));
                main = question;
                followUps.clear();
            } else {
                if (main == null || !main.questionId().equals(question.questionId()))
                    throw new IOException("Уточнение не относится к текущему основному вопросу");
                followUps.add(question);
            }
        }
        if (main != null) result.add(new Group(main, List.copyOf(followUps)));
        return List.copyOf(result);
    }

    private AskedQuestionGroups() {}
}
