package com.notesagent.chat;

import com.notesagent.embedding.EmbeddingPort;
import org.junit.jupiter.api.Test;
import java.util.*;
import static com.notesagent.chat.ContextBuilder.Task.*;
import static org.assertj.core.api.Assertions.assertThat;

class MemoryPolicyTest {
    private final List<String> calls = new ArrayList<>();
    private final Map<String,String> aliases = Map.of(
            "压力锅的工作原理", "请解释这个概念的原理和用途",
            "把周四腾出来", "怎么分配我明天的时间",
            "还可以怎么弄", "还有别的选择吗");
    private final EmbeddingPort port = new EmbeddingPort() {
        public boolean enabled() { return true; }
        public Result embed(String text) {
            calls.add(text);
            if (text.equals("offline")) throw new IllegalStateException();
            var vector = new float[MemoryPolicy.EXAMPLES_TEXT.size()];
            int i = MemoryPolicy.EXAMPLES_TEXT.indexOf(aliases.getOrDefault(text, text));
            if (i >= 0) vector[i] = 1;
            return new Result(vector, "test", vector.length);
        }
    };

    @Test void followUpUsesPreviousIntentButTopicSwitchDoesNot() {
        var policy = new MemoryPolicy(port);
        assertThat(policy.select("还可以怎么弄", "把周四腾出来").task()).isEqualTo(PLAN);
        calls.clear();
        assertThat(policy.select("压力锅的工作原理", "把周四腾出来").task()).isEqualTo(KNOWLEDGE);
        assertThat(calls).containsExactly("压力锅的工作原理");
        assertThat(policy.select("还可以怎么弄", "压力锅的工作原理").task()).isEqualTo(KNOWLEDGE);
    }

    @Test void ambiguityAndOutageLimitContext() {
        var policy = new MemoryPolicy(port);
        assertThat(policy.select("offline", "").task()).isEqualTo(COMPACT);
        assertThat(policy.select("意图不明", "").task()).isEqualTo(COMPACT);
        assertThat(policy.select("还可以怎么弄", "").task()).isEqualTo(CHAT);
        assertThat(policy.select("", "").task()).isEqualTo(OVERVIEW);
        assertThat(COMPACT.stable).isLessThan(CHAT.stable);
        assertThat(KNOWLEDGE.stable + KNOWLEDGE.recent).isZero();
    }

    @Test void scopesRestrictKnowledgeAndUncertainTurns() {
        var policy = new MemoryPolicy(port);
        var knowledge = policy.select("压力锅的工作原理", "把周四腾出来").scope();
        assertThat(knowledge.allowsReads()).isFalse();
        assertThat(knowledge.preload()).isFalse();
        var input = new HashMap<String,Object>();
        var memory = new UserMemory(null, null, new ProfileRecall(port), null);
        assertThat(memory.addConversationContext(input, UUID.randomUUID(), day,
                "压力锅的工作原理", "")).isEqualTo(knowledge);
        assertThat(input).containsEntry("memoryScope", "CONVERSATION")
                .containsEntry("personalNotesAvailable", false)
                .doesNotContainKeys("userMemory", "recentStatus", "situation", "planningRules");
        for (var query : List.of("offline", "意图不明")) {
            var scope = policy.select(query, "").scope();
            assertThat(scope.allowsReads()).isTrue();
            assertThat(scope.preload()).isFalse();
        }
        assertThat(policy.select("把周四腾出来", "").scope().preload()).isTrue();
    }

    @Test void overviewRequiresOnDemandLeaseAndOwner() {
        var owner = UUID.randomUUID();
        var reads = new WorkspaceReads(null, null);
        var query = new WorkspaceReads.Search("overview", "profile");
        try (var lease = reads.dialogue(owner, java.time.ZoneOffset.UTC, UUID.randomUUID())) {
            lease.seed(new HashMap<>(Map.of("memoryScope", "PERSONAL")));
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> reads.search(lease.key, owner, query))
                    .isInstanceOf(com.notesagent.api.ApiException.class);
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> reads.search(lease.key, UUID.randomUUID(), query))
                    .isInstanceOf(com.notesagent.api.ApiException.class);
        }
    }

    @Test void scopedSearchRejectsNoise() {
        var unrelated = memory("偏好清晨散步", "confirmed");
        var relevant = memory("数据库索引", "confirmed");
        var status = new UserMemory.Entry(UUID.randomUUID(), "recent", "实验已完成", "confirmed", day,
                null, null, null, null, null, null, false, false, null, null, null, null);
        assertThat(UserMemory.matches("数据库索引", "recent", List.of(status, relevant))).isEmpty();
        assertThat(UserMemory.matches("实验", "recent", List.of(status, unrelated))).containsExactly(status);
        assertThat(UserMemory.matches("recent", "overview", List.of(status, unrelated))).containsExactly(status);
        assertThat(UserMemory.matches("profile", "overview", List.of(status, unrelated))).containsExactly(unrelated);
        assertThat(UserMemory.matches("数据库索引", "long_term", List.of(unrelated))).isEmpty();
        assertThat(UserMemory.matches("数据库索引", "long_term", List.of(unrelated, relevant))).containsExactly(relevant);
    }

    @Test void localFallbackDoesNotPadWithUnrelatedMemories() {
        var row = new UserMemory.Entry(UUID.randomUUID(), "preference", "喜欢早起", "confirmed",
                java.time.LocalDate.of(2026, 1, 1), null, null, null, null, null, null,
                false, false, "作息", null, null, "user");
        assertThat(ProfileRecall.compact("虚拟内存", List.of(row))).isEmpty();
        assertThat(ProfileRecall.compact("我的作息怎么样", List.of(row))).containsExactly(row);
    }

    private final java.time.LocalDate day = java.time.LocalDate.of(2026, 6, 10);

    private UserMemory.Entry memory(String text, String state) {
        return new UserMemory.Entry(UUID.randomUUID(), "tendency", text, state, day,
                null, null, null, null, null, null, false, false, null, null, null, null);
    }

    @Test void fullPoolIsScopedBeforeSizingAndNeedsNoDocumentEmbeddings() {
        var rows = new ArrayList<UserMemory.Entry>();
        for (int i = 0; i < 32; i++) rows.add(memory("记录" + i, "confirmed"));
        rows.add(memory("未授权线索", "candidate"));
        var recall = new ProfileRecall(port);
        var result = UserMemory.assemble(recall, UUID.randomUUID(), day, ContextBuilder.Audience.CHIEF,
                new MemoryPolicy.Selection(PLAN, "换一种问法", null), rows);
        assertThat(result.stable()).containsExactlyInAnyOrderElementsOf(rows.subList(0,32));
        assertThat(calls).isEmpty();
        assertThat(UserMemory.assemble(recall, UUID.randomUUID(), day, ContextBuilder.Audience.DIALOGUE,
                new MemoryPolicy.Selection(KNOWLEDGE, "知识题", null), rows).stable()).isEmpty();
        assertThat(MemoryPolicy.fits(rows, ContextBuilder.Audience.DIALOGUE)).isFalse();
        assertThat(MemoryPolicy.fits(Collections.nCopies(25, memory("字".repeat(500), "confirmed")),
                ContextBuilder.Audience.DIALOGUE)).isFalse();
    }

    @Test void ambiguousLargePoolUsesPreparedVectorAndLocalFallbackSurvivesOutage() {
        var rows = new ArrayList<UserMemory.Entry>();
        for (int i = 0; i < 40; i++) rows.add(memory("其他记录" + i, "confirmed"));
        var match = memory("把周四腾出来", "confirmed");
        rows.add(match);
        var recall = new ProfileRecall(port);
        var owner = UUID.randomUUID();
        var vector = port.embed("怎么分配我明天的时间");
        var result = UserMemory.assemble(recall, owner, day, ContextBuilder.Audience.DIALOGUE,
                new MemoryPolicy.Selection(COMPACT, "日历", vector), rows);
        assertThat(result.stable()).hasSize(16).startsWith(match);
        assertThat(calls).doesNotContain("日历");
        rows.addFirst(memory("offline", "confirmed"));
        assertThat(UserMemory.assemble(recall, owner, day, ContextBuilder.Audience.DIALOGUE,
                new MemoryPolicy.Selection(COMPACT, "周四", vector), rows).stable()).startsWith(match);
    }

    @Test void optionalSyntheticSemanticReplay() throws Exception {
        var file = java.nio.file.Path.of("target/semantic897.json");
        org.junit.jupiter.api.Assumptions.assumeTrue(java.nio.file.Files.exists(file));
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var vectors = mapper.readTree(file.toFile());
        var embedding = new EmbeddingPort() {
            public boolean enabled() { return true; }
            public Result embed(String text) {
                var v = mapper.convertValue(vectors.get(text), float[].class);
                return new Result(v, "synthetic-replay", v.length);
            }
        };
        var labels = new ArrayList<String>();
        vectors.fieldNames().forEachRemaining(labels::add);
        Collections.rotate(labels.subList(2, labels.size()), -2);
        var rows = labels.stream().skip(2).map(text -> memory(text, "confirmed")).toList();
        var recall = new ProfileRecall(embedding);
        for (int i = 0; i < 2; i++) {
            var query = labels.get(i);
            var result = UserMemory.assemble(recall, UUID.randomUUID(), day, ContextBuilder.Audience.DIALOGUE,
                    new MemoryPolicy.Selection(COMPACT, query, embedding.embed(query)), rows);
            assertThat(result.stable()).contains(rows.get(rows.size() - 2 + i));
        }
    }
}
