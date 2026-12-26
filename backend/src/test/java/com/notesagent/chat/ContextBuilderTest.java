package com.notesagent.chat;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class ContextBuilderTest {
    private final LocalDate today = LocalDate.of(2026, 12, 23);

    private UserMemory.Entry entry(String kind, String text, String state, int age) {
        var date = today.minusDays(age);
        return new UserMemory.Entry(UUID.randomUUID(), kind, text, state, date, null, null, null, null,
                null, "recent".equals(kind) ? date.plusDays(6) : null, false, false, null, null, null, null);
    }

    @Test void separatesTemporaryObservationsAndLimitsDisclosure() {
        var stable = entry("preference", "留出缓冲", "confirmed", 100);
        var current = entry("recent", "最近忙", "confirmed", 6);
        var clue = entry("recent", "可能要出差", "candidate", 1);
        var ranked = List.of(stable, current, clue, entry("recent", " 最近忙 ", "confirmed", 6),
                entry("recent", "旧消息", "confirmed", 7), entry("recent", "未来", "confirmed", -1));
        var chief = ContextBuilder.build(ContextBuilder.Audience.CHIEF, today, ranked);
        assertThat(chief.stable()).containsExactly(stable);
        assertThat(chief.recent()).containsExactly(current);
        var dialogue = ContextBuilder.build(ContextBuilder.Audience.DIALOGUE, today, ranked);
        assertThat(dialogue.recent()).containsExactly(clue, current);
        assertThat(dialogue.status().getFirst()).containsEntry("preliminary", true);
        assertThat(ContextBuilder.build(ContextBuilder.Audience.PROFILE, today.plusDays(1), ranked).recent())
                .doesNotContain(current);
    }

    @Test void linksDerivedObservationsToDistinctOriginalSources() {
        var note = UUID.randomUUID();
        var message = UUID.randomUUID();
        var quotes = new com.fasterxml.jackson.databind.ObjectMapper().createArrayNode();
        quotes.addObject().put("messageId", message.toString());
        quotes.addObject().put("messageId", message.toString());
        var row = new UserMemory.Entry(UUID.randomUUID(), "tendency", "留出缓冲", "confirmed", today,
                note, "笔记", message, null, null, null, false, false, "时间", quotes, null, "user");
        var expected = List.of(new RecentSituation.Source(note, "note", today, "a").ref(),
                new RecentSituation.Source(message, "dialogue", today, "b").ref());
        assertThat(expected).doesNotHaveDuplicates();
        var input = new java.util.HashMap<String,Object>();
        input.put("notes", List.of(java.util.Map.of("id", note)));
        input.put("userMemory", List.of(UserMemory.agentContext(row)));
        input.put("situation", List.of(java.util.Map.of("evidenceRefs", expected)));
        EvidenceRefs.annotate(input);
        var data = new com.fasterxml.jackson.databind.ObjectMapper().valueToTree(input);
        assertThat(data.at("/userMemory/0/additionalSourceCount").asInt(-1)).isEqualTo(1);
        assertThat(data.at("/situation/0/additionalSourceCount").asInt(-1)).isZero();
        assertThat(UserMemory.agentContext(row)).containsEntry("evidenceRefs", expected);
        assertThat(UserMemory.graphEntry(row)).containsEntry("evidenceRefs", expected);
        assertThat(EvidenceRefs.key("calendar", note)).isEqualTo(EvidenceRefs.key("change", note));
        assertThat(EvidenceRefs.key("note", note)).isNotEqualTo(EvidenceRefs.key("dialogue", note));
    }
}
