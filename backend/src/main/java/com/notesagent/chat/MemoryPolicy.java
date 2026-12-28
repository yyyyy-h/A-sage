package com.notesagent.chat;

import com.notesagent.embedding.EmbeddingPort;
import java.util.*;
import static com.notesagent.chat.ContextBuilder.Task;

/** Compare whole utterances with examples. Never share user text or its vectors across calls. */
final class MemoryPolicy {
    private static final Map<Task, List<String>> EXAMPLES = Map.of(
        Task.KNOWLEDGE, List.of("请解释这个概念的原理和用途", "这两个专业术语有什么区别",
                "帮我翻译这段话", "什么是操作系统的进程调度算法", "这段代码为什么报错",
                "给我讲一下科学上如何定义注意力", "请科普认知心理学中的情绪调节", "能不能讲讲什么是项目管理"),
        Task.PLAN, List.of("怎么分配我明天的时间", "把手上的事情按轻重缓急排一下", "我接下来几天应该先做什么"),
        Task.REVIEW, List.of("我这段时间过得怎么样", "帮我回顾今天做的事情", "最近几天我表现如何"),
        Task.REFLECT, List.of("我总这样是不是因为害怕失败", "我该不该接受这个机会", "你觉得我的判断合理吗", "我是不是一直在逃避"),
        Task.PORTRAIT, List.of("你对我有哪些了解", "我是一个怎样的人", "我平时都有哪些习惯和偏好"),
        Task.FOLLOW_UP, List.of("再往下说一点", "那换成另一种呢", "还有别的选择吗", "接着刚才的话题聊", "为什么呢"),
        Task.CHAT, List.of("你好，陪我随便聊聊", "给我推荐一本书", "我想跟你说一件事")
    );
    static final List<String> EXAMPLES_TEXT = Arrays.stream(Task.values())
            .flatMap(task -> EXAMPLES.getOrDefault(task, List.of()).stream()).toList();
    private final EmbeddingPort embeddings;
    private volatile List<EmbeddingPort.Result> examples;

    MemoryPolicy(EmbeddingPort embeddings) { this.embeddings = embeddings; }

    // Bound both dimensions independently so a burst of recent activity cannot displace the profile.
    static boolean fits(List<UserMemory.Entry> rows, ContextBuilder.Audience audience) {
        int stable = 0, recent = 0, characters = 0;
        for (var row : rows) {
            if ("recent".equals(row.kind())) recent++; else stable++;
            characters += row.content().length();
            if (stable > Math.min(32, audience.stable) || recent > audience.recent || characters > 12000)
                return false;
        }
        return true;
    }

    enum Scope {
        CONVERSATION, ON_DEMAND, PERSONAL;

        boolean allowsReads() { return this != CONVERSATION; }
        boolean preload() { return this == PERSONAL; }
    }

    record Selection(Task task, String lookup, EmbeddingPort.Result vector) {
        Scope scope() {
            if (task == Task.KNOWLEDGE) return Scope.CONVERSATION;
            if (task == Task.COMPACT) return Scope.ON_DEMAND;
            return Scope.PERSONAL;
        }
    }

    Selection select(String query, String previous) {
        if (query.isBlank()) return new Selection(Task.OVERVIEW, query, null);
        if (embeddings.enabled()) {
            try {
                var known = examples;
                var texts = new ArrayList<String>();
                texts.add(query);
                if (known == null) texts.addAll(EXAMPLES_TEXT);
                var results = embeddings.embedBatch(texts);
                var vector = results.getFirst();
                if (known == null || !known.getFirst().model().equals(vector.model())) {
                    known = known == null ? List.copyOf(results.subList(1, results.size()))
                                          : embeddings.embedBatch(EXAMPLES_TEXT);
                    if (known.size() != EXAMPLES_TEXT.size()) throw new IllegalStateException();
                }
                var task = classify(vector, known);
                examples = known;
                if (task == Task.FOLLOW_UP && !previous.isBlank()) {
                    String prior = previous.substring(0, Math.min(previous.length(), 240));
                    var prev = embeddings.embed(prior);
                    task = classify(prev, known);
                    return new Selection(task == Task.FOLLOW_UP ? Task.CHAT : task, query + " " + prior, prev);
                }
                return new Selection(task == Task.FOLLOW_UP ? Task.CHAT : task, query, vector);
            } catch (RuntimeException unavailable) {
                // Ranking falls back to local text matching without retrying the failed service.
            }
        }
        return new Selection(Task.COMPACT, query, null);
    }

    private Task classify(EmbeddingPort.Result query, List<EmbeddingPort.Result> known) {
        var scores = new EnumMap<Task,Double>(Task.class);
        int i = 0;
        for (var task : Task.values()) {
            for (String ignored : EXAMPLES.getOrDefault(task, List.of())) {
                double score = ProfileRecall.similarity(query, known.get(i++));
                scores.merge(task, score, Math::max);
            }
        }
        var best = scores.entrySet().stream().sorted(Map.Entry.<Task,Double>comparingByValue().reversed()).toList();
        if (!(best.getFirst().getValue() >= .48)) return Task.COMPACT;
        if (best.getFirst().getValue() - best.get(1).getValue() < .025) return Task.COMPACT;
        return best.getFirst().getKey();
    }
}
