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
        var seen = EvidenceRefs.annotate(input);
        var hits = EvidenceRefs.retrieved(List.of(java.util.Map.of("id", note)), "note", seen);
        assertThat(hits.getFirst()).containsEntry("additionalSourceCount", 0);
        var history = List.of(java.util.Map.<String,Object>of("id", message));
        assertThat(EvidenceRefs.retrieved(history, "dialogue", seen).getFirst()).containsEntry("additionalSourceCount", 0);
        assertThat(EvidenceRefs.retrieved(history, "chief", seen).getFirst()).containsEntry("additionalSourceCount", 1);
        assertThat(EvidenceRefs.retrieved(history, "chief", seen).getFirst()).containsEntry("additionalSourceCount", 0);
        assertThat(EvidenceRefs.retrieved(history, "chief", new java.util.HashSet<>()).getFirst())
                .containsEntry("additionalSourceCount", 1);
        var data = new com.fasterxml.jackson.databind.ObjectMapper().valueToTree(input);
        assertThat(data.at("/userMemory/0/additionalSourceCount").asInt(-1)).isEqualTo(1);
        assertThat(data.at("/situation/0/additionalSourceCount").asInt(-1)).isZero();
        assertThat(UserMemory.agentContext(row)).containsEntry("evidenceRefs", expected);
        assertThat(UserMemory.graphEntry(row)).containsEntry("evidenceRefs", expected);
        assertThat(EvidenceRefs.key("calendar", note)).isEqualTo(EvidenceRefs.key("change", note));
        assertThat(EvidenceRefs.key("note", note)).isNotEqualTo(EvidenceRefs.key("dialogue", note));
    }

    @Test void userConfirmationWinsEvenWhenRankedBelowCandidate() {
        var candidate = entry("preference", "喜欢  Java。", "candidate", 0);
        var chosen = new UserMemory.Entry(UUID.randomUUID(), "preference", "喜欢 java", "confirmed",
                today.minusDays(20), null, null, null, null, null, null, false, false, null, null, null, "user");
        var ranked = new java.util.ArrayList<>(List.of(candidate));
        for (int i = 0; i < 6; i++) ranked.add(entry("interest", "主题" + i, "confirmed", 0));
        ranked.add(chosen);
        ranked.add(entry("preference", "喜欢 java", "confirmed", 0));
        ranked.add(entry("recent", "喜欢 java", "confirmed", 0));
        for (var audience : ContextBuilder.Audience.values()) {
            var snapshot = ContextBuilder.build(audience, today, ranked);
            assertThat(snapshot.stable()).hasSize(7).contains(chosen).doesNotContain(candidate);
            assertThat(snapshot.recent()).hasSize(1);
        }
    }

    @Test void paraphrasesRetainScopeTimePolarityAndOriginalText() {
        var first = entry("preference", "我更喜欢在上午学习", "confirmed", 1);
        var equivalent = entry("preference", "用户偏好把学习安排在上午。", "confirmed", 0);
        var negative = entry("preference", "不喜欢在上午学习", "confirmed", 0);
        var condition = entry("preference", "周末更喜欢在上午学习", "confirmed", 0);
        var evening = entry("preference", "偏好晚上学习", "confirmed", 0);
        var yesterday = entry("recent", "作业已经完成", "confirmed", 1);
        var todayOnly = entry("recent", "已经完成了作业", "confirmed", 0);
        var rows = List.of(first, equivalent, negative, condition, evening, yesterday, todayOnly);
        for (var audience : ContextBuilder.Audience.values()) {
            var snapshot = ContextBuilder.build(audience, today, rows);
            assertThat(snapshot.stable()).containsExactlyInAnyOrder(equivalent, negative, condition, evening);
            assertThat(snapshot.recent()).containsExactly(todayOnly, yesterday);
            assertThat(ContextBuilder.build(audience, today, List.of(first)).stable()).containsExactly(first);
        }
        assertThat(MemoryEquivalence.key("constraint", "我一定要留出15分钟"))
                .isEqualTo(MemoryEquivalence.key("constraint", "必须留出15分钟"));
        assertThat(MemoryEquivalence.key("recent", yesterday.content()))
                .isEqualTo(MemoryEquivalence.key("recent", todayOnly.content()));
    }

    private UserMemory.Entry themed(String topic, String content, String state) {
        return new UserMemory.Entry(UUID.randomUUID(), "tendency", content, state, today, null, null,
                UUID.randomUUID(), null, null, null, false, false, topic, null, null, null);
    }

    @Test void understandingRequiresDistinctEvidenceAndConfirmedExplanations() {
        var quotes = new com.fasterxml.jackson.databind.ObjectMapper().createArrayNode();
        var first = UUID.randomUUID().toString();
        quotes.addObject().put("conversationId", first).put("quote", "我习惯晚上写作")
                .put("matchesClaim", true).put("createdAt", "2026-12-01T08:00:00+08:00");
        var other = quotes.addObject().put("conversationId", first).put("quote", "晚上适合写作")
                .put("matchesClaim", true).put("createdAt", "2026-12-02T00:00:00Z");
        java.util.function.Function<String,UserMemory.Entry> claim = text ->
                new UserMemory.Entry(UUID.randomUUID(), "tendency", text, "confirmed", today, null, null,
                        null, null, null, null, false, false, "写作习惯", quotes, null, "user");
        String fact = "我习惯晚上写作";
        String reason = fact + "，因为晚上干扰少";
        var detailed = claim.apply(reason + "，但如果次日早起就改到下午");
        var rows = List.of(detailed);
        assertThat(ProfileUnderstanding.assess(rows, false).level()).isEqualTo(ProfileUnderstanding.Level.FACT);
        other.put("conversationId", UUID.randomUUID().toString()).put("quote", fact + "。");
        assertThat(ProfileUnderstanding.assess(rows, false).repeated()).isFalse();
        other.put("quote", "昨天，我习惯晚上写作！");
        assertThat(ProfileUnderstanding.assess(rows, false).repeated()).isFalse();
        other.put("quote", "晚上适合写作").put("createdAt", "2026-12-01T23:59:59Z");
        assertThat(ProfileUnderstanding.assess(rows, false).repeated()).isFalse();
        other.put("createdAt", "2026-12-02T00:00:00Z").remove("matchesClaim");
        assertThat(ProfileUnderstanding.assess(rows, false).repeated()).isFalse();
        other.put("matchesClaim", true);
        assertThat(ProfileUnderstanding.assess(List.of(claim.apply(fact)), false).level())
                .isEqualTo(ProfileUnderstanding.Level.PATTERN);
        assertThat(ProfileUnderstanding.assess(List.of(claim.apply(reason)), false).level())
                .isEqualTo(ProfileUnderstanding.Level.REASON);
        assertThat(ProfileUnderstanding.assess(List.of(claim.apply(reason + "，可能是这样")), false).reason()).isFalse();
        assertThat(ProfileUnderstanding.assess(rows, false).level()).isEqualTo(ProfileUnderstanding.Level.BOUNDARY);
        assertThat(ProfileUnderstanding.assess(rows, true).level()).isEqualTo(ProfileUnderstanding.Level.FACT);
        quotes.remove(1);
        assertThat(ProfileUnderstanding.assess(rows, false).level()).isEqualTo(ProfileUnderstanding.Level.FACT);
    }

    @Test void profileIndexSeparatesRelationshipsFromCommunicationAndPreservesUncertainty() {
        var prior = themed("与导师的关系", "喜欢定期讨论", "confirmed");
        var pending = themed("与导师的关系", "希望导师直言", "candidate");
        var other = themed("音乐", "喜欢钢琴曲", "confirmed");
        var rows = List.of(prior, pending, other, entry("recent", "最近压力大", "confirmed", 0),
                entry("preference", "喜欢直言", "ignored", 1));
        var index = ProfileDimensions.build(rows, ProfileConflict.changes(rows));
        assertThat(index.dimensions()).extracting(ProfileDimensions.Section::label).containsExactly(
                "现实处境", "目标与价值", "认知与决策", "情绪与动机", "行为与习惯", "沟通与相处", "人际关系");
        assertThat(index.unclassified()).containsExactly(other.id());
        assertThat(index.dimensions().get(3).topics()).isEmpty();
        var communication = index.dimensions().get(5).topics().getFirst();
        assertThat(communication.pending()).containsExactly(pending.id());
        assertThat(communication.confirmed()).isEmpty();
        assertThat(communication.understanding().level()).isEqualTo(ProfileUnderstanding.Level.UNKNOWN);
        assertThat(communication.understanding().disputed()).isTrue();
        var relationship = index.dimensions().get(6).topics().getFirst();
        assertThat(relationship.confirmed()).containsExactly(prior.id());
        assertThat(relationship.needsCheck()).containsExactly(prior.id(), pending.id());
        assertThat(relationship.sourceCount()).isEqualTo(2);
        var afterRemoval = ProfileDimensions.build(List.of(prior), java.util.Map.of());
        assertThat(afterRemoval.dimensions().get(5).topics()).isEmpty();
        assertThat(afterRemoval.dimensions().get(6).topics().getFirst().needsCheck()).isEmpty();
    }

    @Test void duplicateSelectionPreservesWarningWithoutDisclosingTheCandidate() {
        var original = themed("时段", "喜欢上午写作", "confirmed");
        var copy = themed("写作", "喜欢上午写作", "confirmed");
        var candidate = themed("时段", "不喜欢上午写作", "candidate");
        var changes = ProfileConflict.changes(List.of(copy, original, candidate));
        var visible = List.of(copy, original);
        var chief = ContextBuilder.build(ContextBuilder.Audience.CHIEF, today, visible, changes);
        assertThat(chief.stable()).containsExactly(copy);
        assertThat(chief.pending()).contains(copy.id()).doesNotContain(candidate.id());
        assertThat(chief.observations().getFirst()).containsEntry("needsCheck", true);
        assertThat(ContextBuilder.pendingIds(List.of(copy), changes)).isEmpty();
        assertThat(ContextBuilder.pendingIds(visible, java.util.Map.of())).isEmpty();
    }

    @Test void sharedVectorsDoNotMergeSourcesOrCrossOwners() {
        var calls = new java.util.ArrayList<String>();
        var recall = new ProfileRecall(new com.notesagent.embedding.EmbeddingPort() {
            public boolean enabled() { return true; }
            public Result embed(String text) {
                calls.add(text);
                return new Result(new float[]{1}, "test", 1);
            }
        });
        var a = themed("时段", "喜欢上午写作", "confirmed");
        var b = themed("写作", "喜欢上午写作", "confirmed");
        var owner = UUID.randomUUID();
        assertThat(recall.rank(owner, "写作", List.of(a, b))).containsExactly(a, b);
        assertThat(recall.rank(owner, "写作", List.of(b))).containsExactly(b);
        assertThat(recall.rank(UUID.randomUUID(), "写作", List.of(b))).containsExactly(b);
        assertThat(calls).containsExactly("写作", a.content(), "写作", "写作", b.content());
    }

    @Test void studyBudgetsApplyAfterDedupAndOnlyTeachingGetsOverflow() {
        var rows = new java.util.ArrayList<UserMemory.Entry>();
        for (int i = 0; i < 40; i++) rows.add(entry("interest", "主题" + i, "confirmed", 1));
        for (int i = 0; i < 8; i++) rows.add(entry("recent", "进展" + i, "candidate", 1));
        rows.add(entry("interest", "主题1", "confirmed", 2));
        var node = new java.util.HashMap<String,Object>();
        ContextBuilder.study(rows).forTeaching(node);
        assertThat(node).doesNotContainKey("profilePool");
        rows.add(entry("recent", "额外进展", "confirmed", 1));
        var study = ContextBuilder.study(rows);
        assertThat(study.hasConfirmedRecent()).isTrue();
        study.forTeaching(node);
        assertThat((List<?>) node.get("profilePool")).hasSize(49);
        var plan = new java.util.HashMap<String,Object>();
        study.forLearningPlan(plan);
        assertThat(plan).containsOnlyKeys("user_memory", "recent_status");
        assertThat((List<?>) plan.get("user_memory")).hasSize(40);
        assertThat((List<?>) plan.get("recent_status")).hasSize(8);
    }

    @Test void taskChangesSelectionWithinAudienceLimits() {
        var regular = entry("preference", "喜欢推理小说", "confirmed", 1);
        var plan = entry("preference", "会议间留出缓冲", "confirmed", 1);
        var review = entry("tendency", "压力大时容易推迟决定", "confirmed", 1);
        var rows = new java.util.ArrayList<>(List.of(regular, plan, review));
        for (int i = 0; i < 60; i++) {
            rows.add(entry("preference", "兴趣项目" + i, "confirmed", 1));
            rows.add(entry("recent", "近况记录" + i, "confirmed", 1));
        }
        for (var audience : List.of(ContextBuilder.Audience.DIALOGUE, ContextBuilder.Audience.CHIEF)) {
            java.util.function.Function<String, ContextBuilder.Snapshot> select = query ->
                    ContextBuilder.build(audience, today, rows, java.util.Map.of(), ContextBuilder.Task.detect(query));
            var chat = select.apply("推荐一本书");
            assertThat(chat.stable()).hasSize(16).startsWith(regular);
            assertThat(chat.recent()).hasSize(6);
            var schedule = select.apply("明天怎么安排");
            assertThat(schedule.stable()).hasSize(24).startsWith(plan);
            assertThat(schedule.recent()).hasSize(10);
            var reflection = select.apply("回顾昨天的日程");
            assertThat(reflection.stable()).hasSize(12).startsWith(review);
            assertThat(reflection.recent()).hasSize(audience.recent);
            assertThat(select.apply("你对我的了解").stable()).hasSize(Math.min(63, audience.stable));
        }
    }

    @Test void searchRequiresEveryTermAndPrefersDirectEvidence() {
        var byTopic = themed("面试", "优先上午", "confirmed");
        var scattered = themed("工作", "上午适合面试", "confirmed");
        var exact = themed("工作", "面试 上午安排", "confirmed");
        var rows = List.of(byTopic, themed("运动", "上午跑步", "confirmed"), scattered, exact);
        assertThat(ProfileRecall.search(" 面试  上午 ", rows)).containsExactly(exact, scattered, byTopic);
        assertThat(ProfileRecall.search("面试 晚上", rows)).isEmpty();
        assertThat(ProfileRecall.search("  ", rows)).isEmpty();
    }

    @Test void disjointDailyBoundsRequireSameActionAndScope() {
        var old = themed("作息", "工作日最晚22:30睡觉", "confirmed");
        var next = themed("健康", "我工作日不能早于22点31分睡觉", "candidate");
        assertThat(ProfileConflict.changes(List.of(old, next))).containsEntry(next.id(), old.id());
        for (String text : List.of("工作日最早22点30分睡觉", "周末最早23点睡觉", "工作日最早23点下班",
                "工作日最晚23点睡觉", "工作日最早25点睡觉", "工作日最早23点睡觉，周三除外"))
            assertThat(ProfileConflict.changes(List.of(old, themed("健康", text, "candidate")))).isEmpty();
    }

    @Test void timeCanPrecedeThePreference() {
        var old = themed("时间", "工作日喜欢在上午写作", "confirmed");
        var next = themed("写作", "工作日上午不喜欢写作", "candidate");
        assertThat(ProfileConflict.changes(List.of(old, next))).containsEntry(next.id(), old.id());
    }

    @Test void compareOnlyUnambiguousOppositesWithMatchingConditions() {
        var prior = themed("时间", "工作日我喜欢上午写作", "confirmed");
        var next = themed("写作", "工作日不喜欢上午写作", "candidate");
        assertThat(ProfileConflict.changes(List.of(prior, next))).containsEntry(next.id(), prior.id());
        for (String text : List.of("周末不喜欢上午写作", "工作日不喜欢晚上写作", "以前不喜欢上午写作",
                "工作日不喜欢上午写作，但周二例外", "可能不喜欢上午写作", "工作日喜欢上午写作"))
            assertThat(ProfileConflict.changes(List.of(prior, themed("写作", text, "candidate")))).isEmpty();
        var other = themed("习惯", "工作日喜欢上午写作", "confirmed");
        assertThat(ProfileConflict.changes(List.of(prior, other, next))).isEmpty();
    }
}
