package com.notesagent.chat;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.*;
import java.time.LocalDate;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static com.notesagent.chat.ProfileUnderstanding.Level.*;

class ProfileDepthEvalTest {
    private UserMemory.Entry claim(String topic, String state, String content, String quote, boolean matches) {
        var sources = new ObjectMapper().createArrayNode();
        sources.addObject().put("conversationId", "a").put("quote", "我会优先处理这件事")
                .put("matchesClaim", true).put("createdAt", "2026-01-01T08:00:00Z");
        sources.addObject().put("conversationId", "b").put("quote", quote)
                .put("matchesClaim", matches).put("createdAt", "2026-02-05T08:00:00Z");
        return new UserMemory.Entry(UUID.randomUUID(), "tendency", content, state, LocalDate.of(2026,2,5),
                null, null, UUID.randomUUID(), null, null, null, false, false, topic, sources, null, "user");
    }

    @Test void depthByDimension() {
        for (var dimension : ProfileDimensions.Dimension.values()) {
            String topic = dimension.label;
            String fact = "我通常先安排这件事";
            String why = fact + "，因为时间有限";
            String bounded = why + "，除非当天另有安排";
            String quote = "这次也把它放在第一位";
            var cases = Map.of(
                    claim(topic, "candidate", bounded, quote, true), UNKNOWN,
                    claim(topic, "confirmed", bounded, quote, false), FACT,
                    claim(topic, "confirmed", bounded, "我会优先处理这件事。", true), FACT,
                    claim(topic, "confirmed", fact, quote, true), PATTERN,
                    claim(topic, "confirmed", why, quote, true), REASON,
                    claim(topic, "confirmed", bounded, quote, true), BOUNDARY);
            cases.forEach((entry, expected) -> {
                var section = ProfileDimensions.build(List.of(entry), Map.of()).dimensions().stream()
                        .filter(d -> d.label().equals(topic)).findFirst().orElseThrow();
                assertThat(section.topics().getFirst().understanding().level()).as(topic).isEqualTo(expected);
            });
            var old = claim(topic, "confirmed", bounded, quote, true);
            var next = claim(topic, "candidate", "我最近改了顺序", quote, true);
            var conflict = ProfileDimensions.build(List.of(old, next), Map.of(next.id(), old.id()))
                    .dimensions().stream().filter(d -> d.label().equals(topic)).findFirst().orElseThrow()
                    .topics().getFirst().understanding();
            assertThat(conflict.disputed()).isTrue();
            assertThat(conflict.level()).isEqualTo(FACT);
        }
    }

    @Test void contrastRequiresVisibleRelatedEvidenceAndPreservesTheBestHits() {
        var anchor = claim("临时加班", "confirmed", "我一般答应加班", "", false);
        var unrelated = claim("其他", "confirmed", "拒绝了不熟悉的聚餐邀请", "", false);
        var rejected = claim("临时加班", "candidate", "我拒绝了加班", "", false);
        var exception = claim("临时加班", "confirmed", "接孩子时我拒绝加班", "", false);
        var rows = List.of(anchor, unrelated, rejected,
                claim("预算", "confirmed", "本月剩余预算", "", false), exception);
        assertThat(BaselineContrast.contrast("我永远不会拒绝加班吗", rows))
                .containsExactly(anchor, unrelated, rejected, exception, rows.get(3));
        assertThat(BaselineContrast.contrast("加班多少次", rows)).isEqualTo(rows);
        assertThat(BaselineContrast.contrast("我会答应加班吗", List.of(anchor, unrelated, rows.get(3), rows.get(3), rejected)))
                .endsWith(rejected);
    }

    @Test void dateHintsUseCurrentEvidenceWithoutDroppingEarlierPlans() {
        var day = LocalDate.of(2026, 5, 13);
        var records = new ArrayList<UserMemory.Entry>();
        for (int offset : new int[]{2, 1, 0})
            records.add(new UserMemory.Entry(UUID.randomUUID(), "recent", "记录" + offset, "confirmed",
                    day.minusDays(offset), null, null, null, null, null, null, false, false, null, null, null, null));
        assertThat(ProfileRecall.contextual("今天怎么样", day, records))
                .containsExactly(records.get(2), records.get(0), records.get(1));
        assertThat(ProfileRecall.contextual("昨天发生了什么", day, records)).startsWith(records.get(1));
        assertThat(ProfileRecall.contextual("整体状态", day, records)).isEqualTo(records);
    }

    @Test void rawTextCoverage() throws Exception {
        var targets = Map.of(10,"circumstances", 1,"goals", 16,"decisions", 26,"emotions",
                2,"habits", 25,"communication", 6,"relationships");
        var report = new ArrayList<String>();
        for (var event : MemoryRecallEvalTest.rows("events")) {
            int id = event.get("id").asInt();
            if (!targets.containsKey(id)) continue;
            var entry = claim(null, "confirmed", event.get("content").asText(), "", false);
            var keys = ProfileDimensions.build(List.of(entry), Map.of()).dimensions().stream()
                    .filter(d -> !d.topics().isEmpty()).map(ProfileDimensions.Section::key).toList();
            String expected = targets.get(id);
            assertThat(keys).as("event %s", id).contains(expected);
            report.add(id + " expected=" + expected + " actual=" + keys + " hit=" + keys.contains(expected));
        }
        assertThat(report).hasSize(7);
        Files.write(Path.of("target/profile-depth.txt"), report);
    }
}
