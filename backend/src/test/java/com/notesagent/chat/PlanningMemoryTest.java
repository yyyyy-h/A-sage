package com.notesagent.chat;

import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class PlanningMemoryTest {
    @Test
    void separatesDatedConstraintsAndKeepsNewestEvidence() {
        var today = LocalDate.of(2026, 12, 17);
        var habit = new PlanningMemory.Statement(today.minusDays(20), "我习惯上午学习");
        var state = new PlanningMemory.Statement(today, "今天很累，尽量少排");
        var result = PlanningMemory.recall(List.of(state,
                new PlanningMemory.Statement(today, "以后每天早上学习可以吗？如果以后每天安排学习。"),
                new PlanningMemory.Statement(today.minusDays(4), "今天没精力"), habit,
                new PlanningMemory.Statement(today.minusDays(30), habit.text())), today);
        assertThat(result.get("preferences")).containsExactly(habit);
        assertThat(result.get("temporary")).containsExactly(state);
    }
}
