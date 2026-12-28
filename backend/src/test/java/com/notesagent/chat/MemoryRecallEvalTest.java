package com.notesagent.chat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

/** Isolate lexical ranking from extraction and model variability. Never load account data. */
class MemoryRecallEvalTest {
    // Frozen 8.9.4 baseline. Never use the old keyword router for live requests.
    static ContextBuilder.Task baselineTask(String query) {
        if (query.isBlank() || query.matches("(?s).*(我的画像|了解我|对我的了解|记得我|我的偏好|我的习惯|关于我的记忆).*")) return ContextBuilder.Task.OVERVIEW;
        if (query.matches("(?s).*(复盘|回顾).*")) return ContextBuilder.Task.REVIEW;
        if (query.matches("(?s).*(日程|安排一下|安排今天|安排明天|今天的安排|明天的安排|怎么安排|规划今天|规划明天|明天的计划|今天的计划|制定计划|生成草案|排个计划|时间表).*")) return ContextBuilder.Task.PLAN;
        if (query.matches("(?s).*(近况|最近怎么样|最近的状态|最近的进展).*")) return ContextBuilder.Task.REVIEW;
        return ContextBuilder.Task.CHAT;
    }


    static List<JsonNode> rows(String name) throws Exception {
        var mapper = new ObjectMapper();
        var rows = new ArrayList<JsonNode>();
        var path = Path.of("../agent-service/tests/memory_eval", name + ".jsonl");
        for (var line : Files.readAllLines(path)) rows.add(mapper.readTree(line));
        return rows;
    }

    @Test void rankVisibleEvents() throws Exception {
        var events = rows("events");
        var questions = rows("gold");
        var report = new ArrayList<String>();
        int full = 0, hits = 0, total = 0, recency = 0;
        for (var q : questions) {
            var at = OffsetDateTime.parse(q.get("at").asText());
            var pool = new ArrayList<UserMemory.Entry>();
            for (var e : events) {
                var time = OffsetDateTime.parse(e.get("at").asText());
                if (!e.get("visible").asBoolean() || !time.isBefore(at)) continue;
                pool.addFirst(new UserMemory.Entry(new UUID(0, e.get("id").asInt()), "recent",
                        e.get("content").asText(), "confirmed", time.toLocalDate(), null, null,
                        null, null, null, null, false, false, null, null, null, null));
            }
            var expected = new LinkedHashSet<Long>();
            q.get("evidence").forEach(id -> expected.add(id.asLong()));
            var ranked = BaselineContrast.contextual(q.get("query").asText(), at.toLocalDate(),
                    ProfileRecall.lexical(q.get("query").asText(), pool)).stream()
                    .map(e -> e.id().getLeastSignificantBits()).toList();
            assertThat(ranked).containsAll(expected).doesNotHaveDuplicates().doesNotContain(20L);
            recency += (int) pool.stream().limit(5).filter(e -> expected.contains(e.id().getLeastSignificantBits())).count();
            var top = ranked.stream().limit(5).toList();
            var missed = new LinkedHashSet<>(expected);
            missed.removeAll(top);
            if (missed.isEmpty()) full++;
            hits += expected.size() - missed.size();
            total += expected.size();
            report.add(q.get("id").asText() + " top5=" + top + " missing=" + missed);
        }
        report.add("recency=" + recency + "/" + total);
        report.add("evidence=" + hits + "/" + total + " complete=" + full + "/" + questions.size());
        Files.write(Path.of("target/memory-recall.txt"), report);
        assertThat(hits).isGreaterThanOrEqualTo(recency);
        assertThat(total).isPositive();
    }
    @Test void exportAblationInputs() throws Exception {
        var mapper = new ObjectMapper();
        var events = rows("events");
        var output = mapper.createObjectNode();
        var adaptive = mapper.createObjectNode();
        var policy = mapper.createObjectNode();
        // Fixed synthetic profile, independent of the question and answer key.
        var durable = Set.of(1, 2, 4, 6, 10, 13, 18, 25, 28, 33);
        for (var q : rows("gold")) {
            var at = OffsetDateTime.parse(q.get("at").asText());
            var day = at.toLocalDate();
            String query = q.get("query").asText();
            var arms = output.putObject(q.get("id").asText());
            for (String arm : List.of("A", "B", "C")) {
                var pool = new ArrayList<UserMemory.Entry>();
                for (var e : events) {
                    var time = OffsetDateTime.parse(e.get("at").asText());
                    if (arm.equals("A") || !e.get("visible").asBoolean() || !time.isBefore(at)) continue;
                    int id = e.get("id").asInt();
                    boolean stable = durable.contains(id);
                    if (!stable && arm.equals("B")) continue;
                    var entry = new UserMemory.Entry(new UUID(0, id), stable ? "tendency" : "recent",
                            e.get("content").asText(), "confirmed", time.toLocalDate(), null, null,
                            null, null, null, stable ? null : time.toLocalDate().plusDays(6),
                            false, false, null, null, null, null);
                    if (ContextBuilder.eligible(ContextBuilder.Audience.DIALOGUE, day, entry)) pool.addFirst(entry);
                }
                var ranked = BaselineContrast.contextual(query, day, ProfileRecall.lexical(query, pool));
                var snapshot = ContextBuilder.build(ContextBuilder.Audience.DIALOGUE, day, ranked,
                        Map.of(), baselineTask(query));
                if (arm.equals("C")) {
                    var selectedPool = UserMemory.assemble(null, new UUID(0, 0), day, ContextBuilder.Audience.DIALOGUE,
                            new MemoryPolicy.Selection(ContextBuilder.Task.REFLECT, query, null), pool);
                    var chief = UserMemory.assemble(null, new UUID(0, 0), day, ContextBuilder.Audience.CHIEF,
                            new MemoryPolicy.Selection(ContextBuilder.Task.REFLECT, query, null), pool);
                    // The synthetic pools contain confirmed facts only and fit both budgets.
                    assertThat(chief.stable()).as(q.get("id").asText()).isEqualTo(selectedPool.stable());
                    assertThat(chief.recent()).as(q.get("id").asText()).isEqualTo(selectedPool.recent());
                    var adaptiveRow = adaptive.putObject(q.get("id").asText());
                    adaptiveRow.putPOJO("stable", selectedPool.stable().stream().map(e -> e.id().getLeastSignificantBits()).toList());
                    adaptiveRow.putPOJO("recent", selectedPool.recent().stream().map(e -> e.id().getLeastSignificantBits()).toList());
                    var matches = ProfileRecall.contextual(query, day, BaselineContrast.compact(query, pool, day));
                    var current = ContextBuilder.build(ContextBuilder.Audience.DIALOGUE, day, matches,
                            Map.of(), ContextBuilder.Task.COMPACT, query);
                    var selected = policy.putObject(q.get("id").asText());
                    selected.putPOJO("stable", current.stable().stream().map(e -> e.id().getLeastSignificantBits()).toList());
                    selected.putPOJO("recent", current.recent().stream().map(e -> e.id().getLeastSignificantBits()).toList());
                }
                var context = arms.putObject(arm);
                context.putPOJO("stable", snapshot.stable().stream().map(e -> e.id().getLeastSignificantBits()).toList());
                context.putPOJO("recent", snapshot.recent().stream().map(e -> e.id().getLeastSignificantBits()).toList());
            }
        }
        mapper.writeValue(Path.of("target/policy895.json").toFile(), policy);
        mapper.writeValue(Path.of("target/adaptive-ablation.json").toFile(), adaptive);
        mapper.writeValue(Path.of("target/ablation.json").toFile(), output);
    }

    @Test void exportFreshInputs() throws Exception {
        var mapper = new ObjectMapper();
        var events = rows("fresh-events");
        int hits = 0, included = 0, adaptiveHits = 0;
        var output = mapper.createObjectNode();
        var adaptive = mapper.createObjectNode();
        // Fixed synthetic profile, independent of the question and answer key.
        for (var q : rows("fresh-gold")) {
            var at = OffsetDateTime.parse(q.get("at").asText());
            var day = at.toLocalDate();
            String query = q.get("query").asText();
            var arms = output.putObject(q.get("id").asText());
            for (String arm : List.of("A", "B", "C")) {
                var pool = new ArrayList<UserMemory.Entry>();
                for (var e : events) {
                    var time = OffsetDateTime.parse(e.get("at").asText());
                    if (!q.get("person").equals(e.get("person")) || arm.equals("A") || !e.get("visible").asBoolean() || !time.isBefore(at)) continue;
                    int id = e.get("id").asInt();
                    boolean stable = e.get("durable").asBoolean();

                    var entry = new UserMemory.Entry(new UUID(0, id), stable ? "tendency" : "recent",
                            e.get("content").asText(), "confirmed", time.toLocalDate(), null, null,
                            null, null, null, stable ? null : time.toLocalDate().plusDays(6),
                            false, false, null, null, null, null);
                    if (ContextBuilder.eligible(ContextBuilder.Audience.DIALOGUE, day, entry)) pool.addFirst(entry);
                }
                var ranked = BaselineContrast.contextual(query, day, ProfileRecall.lexical(query, pool));
                var snapshot = ContextBuilder.build(ContextBuilder.Audience.DIALOGUE, day, ranked,
                        Map.of(), baselineTask(query));
                if (arm.equals("C")) {
                    var selectedPool = UserMemory.assemble(null, new UUID(0, 0), day, ContextBuilder.Audience.DIALOGUE,
                            new MemoryPolicy.Selection(ContextBuilder.Task.REFLECT, query, null), pool);
                    var selectedIds = java.util.stream.Stream.concat(selectedPool.stable().stream(), selectedPool.recent().stream())
                            .map(e -> e.id().getLeastSignificantBits()).collect(java.util.stream.Collectors.toSet());
                    for (var expected : q.get("evidence")) if (selectedIds.contains(expected.asLong())) adaptiveHits++;
                    var chief = UserMemory.assemble(null, new UUID(0, 0), day, ContextBuilder.Audience.CHIEF,
                            new MemoryPolicy.Selection(ContextBuilder.Task.REFLECT, query, null), pool);
                    // The synthetic pools contain confirmed facts only and fit both budgets.
                    assertThat(chief.stable()).as(q.get("id").asText()).isEqualTo(selectedPool.stable());
                    assertThat(chief.recent()).as(q.get("id").asText()).isEqualTo(selectedPool.recent());
                    var adaptiveRow = adaptive.putObject(q.get("id").asText());
                    adaptiveRow.putPOJO("stable", selectedPool.stable().stream().map(e -> e.id().getLeastSignificantBits()).toList());
                    adaptiveRow.putPOJO("recent", selectedPool.recent().stream().map(e -> e.id().getLeastSignificantBits()).toList());
                    var matches = ProfileRecall.contextual(query, day, BaselineContrast.compact(query, pool, day));
                    var current = ContextBuilder.build(ContextBuilder.Audience.DIALOGUE, day, matches,
                            Map.of(), ContextBuilder.Task.COMPACT, query);
                    snapshot = current;
                    var ids = new HashSet<Long>();
                    for (var row : snapshot.stable()) ids.add(row.id().getLeastSignificantBits());
                    for (var row : snapshot.recent()) ids.add(row.id().getLeastSignificantBits());
                    included += ids.size();
                    for (var expected : q.get("evidence")) if (ids.contains(expected.asLong())) hits++;
                    assertThat(snapshot.stable()).hasSizeLessThanOrEqualTo(4);
                    assertThat(snapshot.recent()).hasSizeLessThanOrEqualTo(4);
                }
                var context = arms.putObject(arm);
                context.putPOJO("stable", snapshot.stable().stream().map(e -> e.id().getLeastSignificantBits()).toList());
                context.putPOJO("recent", snapshot.recent().stream().map(e -> e.id().getLeastSignificantBits()).toList());
            }
        }
        mapper.writeValue(Path.of("target/adaptive-fresh.json").toFile(), adaptive);
        mapper.writeValue(Path.of("target/fresh.json").toFile(), output);
        assertThat(adaptiveHits).as("production adaptive hits out of 32").isGreaterThanOrEqualTo(23);
        // Frozen first run. Any budget expansion should be reviewed alongside measured quality.
        assertThat(hits).as("fresh evidence hits out of 32, %d records included", included)
                .isGreaterThanOrEqualTo(23);
    }
}
