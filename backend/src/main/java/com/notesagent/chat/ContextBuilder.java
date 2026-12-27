package com.notesagent.chat;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Assemble only visible observations. Ranking is supplied by ProfileRecall or the source query. */
final class ContextBuilder {
    enum Audience {
        DIALOGUE(80, 16), CHIEF(48, 12), PROFILE(40, 8);
        final int stable, recent;
        Audience(int stable, int recent) { this.stable = stable; this.recent = recent; }
    }

    enum Task {
        OVERVIEW(80, 16, ""),
        CHAT(16, 6, ""),
        PLAN(24, 10, "日程|作息|起床|睡觉|睡眠|午休|通勤|缓冲|截止|会议|空闲|时段|专注|精力|上午|下午|晚上"),
        REVIEW(12, 16, "复盘|进展|推迟|延期|完成|疲惫|精力|情绪|压力|状态|决策");

        final int stable, recent;
        private final java.util.regex.Pattern signals;

        Task(int stable, int recent, String terms) {
            this.stable = stable;
            this.recent = recent;
            this.signals = terms.isEmpty() ? null : java.util.regex.Pattern.compile(terms);
        }

        static Task detect(String query) {
            if (query.isBlank() || query.matches("(?s).*(我的画像|了解我|对我的了解|记得我|我的偏好|我的习惯|关于我的记忆).*")) return OVERVIEW;
            if (query.matches("(?s).*(复盘|回顾).*")) return REVIEW;
            if (query.matches("(?s).*(日程|安排一下|安排今天|安排明天|今天的安排|明天的安排|怎么安排|规划今天|规划明天|明天的计划|今天的计划|制定计划|生成草案|排个计划|时间表).*")) return PLAN;
            if (query.matches("(?s).*(近况|最近怎么样|最近的状态|最近的进展).*")) return REVIEW;
            return CHAT;
        }

        int bonus(UserMemory.Entry entry) {
            return signals != null && "confirmed".equals(entry.state())
                    && signals.matcher(entry.content()).find() ? 3 : 0;
        }
    }

    record Study(List<UserMemory.Entry> ranked, List<UserMemory.Entry> stable, List<UserMemory.Entry> recent,
                 boolean hasConfirmedRecent) {
        void forTeaching(Map<String,Object> body) {
            body.put("userMemory", stable.stream().map(UserMemory::graphEntry).toList());
            body.put("recentStatus", recent.stream().map(UserMemory::graphEntry).toList());
            if (ranked.size() > stable.size() + recent.size())
                body.put("profilePool", ranked.stream().map(UserMemory::graphEntry).toList());
        }

        void forLearningPlan(Map<String,Object> facts) {
            if (!stable.isEmpty()) facts.put("user_memory", stable.stream().map(UserMemory::agentContext).toList());
            if (!recent.isEmpty()) facts.put("recent_status", recent.stream().map(UserMemory::agentContext).toList());
        }
    }

    static Study study(List<UserMemory.Entry> ranked) {
        var unique = distinct(ranked);
        var stable = unique.stream().filter(e -> !"recent".equals(e.kind())).limit(40).toList();
        var recent = unique.stream().filter(e -> "recent".equals(e.kind())).toList();
        return new Study(unique, stable, recent.stream().limit(8).toList(),
                recent.stream().anyMatch(e -> "confirmed".equals(e.state())));
    }

    record Snapshot(List<UserMemory.Entry> stable, List<UserMemory.Entry> recent, boolean hasConfirmedRecent,
                    java.util.Set<java.util.UUID> pending) {
        private Map<String,Object> describe(UserMemory.Entry row, boolean graph) {
            var item = graph ? UserMemory.graphEntry(row) : UserMemory.agentContext(row);
            if (pending.contains(row.id())) item.put("needsCheck", true);
            return item;
        }

        List<Map<String, Object>> observations() {
            return stable.stream().map(row -> describe(row, true)).toList();
        }

        List<Map<String, Object>> status() {
            return recent.stream().map(row -> describe(row, true)).toList();
        }

        void forDialogue(Map<String, Object> input) {
            input.put("userMemory", observations());
            input.put("recentStatus", status());
        }

        void forChief(Map<String, Object> input) {
            input.put("confirmedProfile", stable.stream().map(row -> describe(row, false)).toList());
            input.put("recentStatus", status());
        }
    }

    static boolean eligible(Audience audience, LocalDate today, UserMemory.Entry entry) {
        if (!"confirmed".equals(entry.state())
                && (audience == Audience.CHIEF || !"candidate".equals(entry.state()))) return false;
        return !"recent".equals(entry.kind()) || (!entry.superseded() && !entry.observedOn().isAfter(today)
                && !today.isAfter(entry.expiresOn() == null ? entry.observedOn().plusDays(14) : entry.expiresOn()));
    }

    // Keep each source independently revocable. Collapse equivalent observations only after filtering.
    static String comparisonKey(String text) {
        return text.replaceAll("(?U)\\s+", " ").strip().toLowerCase(Locale.ROOT)
                .replaceFirst("。+$", "").stripTrailing();
    }

    private static String identity(UserMemory.Entry row) {
        String key = row.kind() + ":" + MemoryEquivalence.key(row.kind(), row.content());
        return "recent".equals(row.kind()) ? key + ":" + row.observedOn() + ":" + row.expiresOn() : key;
    }

    static java.util.Set<java.util.UUID> pendingIds(List<UserMemory.Entry> visible,
                                                     Map<java.util.UUID, java.util.UUID> changes) {
        if (changes.isEmpty()) return java.util.Set.of();
        var pending = new java.util.HashSet<>(changes.values());
        pending.addAll(changes.keySet());
        var keys = visible.stream().filter(row -> pending.contains(row.id()))
                .map(ContextBuilder::identity).collect(java.util.stream.Collectors.toSet());
        return visible.stream().filter(row -> keys.contains(identity(row))).map(UserMemory.Entry::id)
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    static List<UserMemory.Entry> distinct(List<UserMemory.Entry> eligible) {
        var selected = new LinkedHashMap<String, UserMemory.Entry>();
        var priority = Comparator.comparing((UserMemory.Entry e) -> "user_confirmed".equals(e.knowledge()))
                .thenComparing(e -> "confirmed".equals(e.state()))
                .thenComparing(UserMemory.Entry::observedOn);
        for (var row : eligible) {
            selected.merge(identity(row), row, (first, next) -> priority.compare(first, next) >= 0 ? first : next);
        }
        return List.copyOf(selected.values());
    }

    static Snapshot build(Audience audience, LocalDate today, List<UserMemory.Entry> ranked) {
        return build(audience, today, ranked, ProfileConflict.changes(ranked));
    }

    static Snapshot build(Audience audience, LocalDate today, List<UserMemory.Entry> ranked,
                          Map<java.util.UUID, java.util.UUID> changes) {
        return build(audience, today, ranked, changes, Task.OVERVIEW);
    }

    static Snapshot build(Audience audience, LocalDate today, List<UserMemory.Entry> ranked,
                          Map<java.util.UUID, java.util.UUID> changes, Task task) {
        var pending = pendingIds(ranked.stream().filter(row -> eligible(audience, today, row)).toList(), changes);
        var stable = new ArrayList<UserMemory.Entry>();
        var recent = new ArrayList<UserMemory.Entry>();
        boolean hasConfirmedRecent = false;
        // Prefer explicit observations within each relevance band, then preserve semantic order.
        record Candidate(UserMemory.Entry entry, int priority) {}
        var candidates = new ArrayList<Candidate>();
        for (int i = 0; i < ranked.size(); i++) {
            var entry = ranked.get(i);
            boolean confirmed = "confirmed".equals(entry.state());
            if (!eligible(audience, today, entry)) continue;
            boolean transientState = "recent".equals(entry.kind());
            if (transientState && confirmed) hasConfirmedRecent = true;
            int priority = i + (confirmed ? 0 : 4) - task.bonus(entry);
            if (transientState && entry.observedOn().isBefore(today.minusDays(6))) priority += 8;
            candidates.add(new Candidate(entry, priority));
        }
        candidates.sort(Comparator.comparingInt(Candidate::priority));
        for (var entry : distinct(candidates.stream().map(Candidate::entry).toList())) {
            boolean status = "recent".equals(entry.kind());
            var target = status ? recent : stable;
            if (target.size() >= (status ? Math.min(audience.recent, task.recent) : Math.min(audience.stable, task.stable))) continue;
            target.add(entry);
        }
        recent.sort(Comparator.comparing(UserMemory.Entry::observedOn).reversed());
        return new Snapshot(List.copyOf(stable), List.copyOf(recent), hasConfirmedRecent, java.util.Set.copyOf(pending));
    }
}
