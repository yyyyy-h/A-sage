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
        KNOWLEDGE(0, 0, ""), COMPACT(4, 4, ""), FOLLOW_UP(4, 2, ""),
        REFLECT(20, 10, ""), PORTRAIT(32, 3, ""),
        PLAN(24, 10, "日程|作息|起床|睡觉|睡眠|午休|通勤|缓冲|截止|会议|空闲|时段|专注|精力|上午|下午|晚上"),
        REVIEW(12, 16, "复盘|进展|推迟|延期|完成|疲惫|精力|情绪|压力|状态|决策");

        final int stable, recent;
        private final java.util.regex.Pattern signals;

        Task(int stable, int recent, String terms) {
            this.stable = stable;
            this.recent = recent;
            this.signals = terms.isEmpty() ? null : java.util.regex.Pattern.compile(terms);
        }

        int bonus(UserMemory.Entry entry) {
            return signals != null && "confirmed".equals(entry.state())
                    && signals.matcher(entry.content()).find() ? 3 : 0;
        }
    }

    record Snapshot(List<UserMemory.Entry> stable, List<UserMemory.Entry> recent, boolean hasConfirmedRecent,
                    java.util.Set<java.util.UUID> pending, Map<java.util.UUID, String> comparisons,
                    Map<String, String> coverage) {
        Snapshot markUncertain(java.util.Set<java.util.UUID> ids) {
            if (ids.isEmpty()) return this;
            var all = new java.util.HashSet<>(pending);
            all.addAll(ids);
            return new Snapshot(stable,recent,hasConfirmedRecent,java.util.Set.copyOf(all),comparisons,coverage);
        }

        Snapshot withCoverage(List<UserMemory.Entry> visible, Map<java.util.UUID, java.util.UUID> changes) {
            var gaps = new LinkedHashMap<String,String>();
            var disputed = pendingIds(visible, changes);
            var confirmed = visible.stream().filter(r -> "confirmed".equals(r.state())
                    && !"recent".equals(r.kind()) && !r.superseded() && !disputed.contains(r.id())).toList();
            if (!confirmed.isEmpty()) {
                for (var d : ProfileDimensions.Dimension.values()) {
                    long topics = confirmed.stream().filter(d::matches)
                            .map(r -> comparisonKey(r.profileTopic() == null ? r.content() : r.profileTopic()))
                            .distinct().limit(2).count();
                    if (topics < 2) gaps.put(d.name().toLowerCase(Locale.ROOT), topics == 0 ? "unknown" : "limited");
                }
            }
            return new Snapshot(stable, recent, hasConfirmedRecent, pending, comparisons, Map.copyOf(gaps));
        }

        private void addCoverage(Map<String,Object> input) {
            if (!coverage.isEmpty()) input.put("profileCoverage", coverage);
        }

        private Map<String,Object> describe(UserMemory.Entry row, boolean graph) {
            var item = graph ? UserMemory.graphEntry(row) : UserMemory.agentContext(row);
            if (pending.contains(row.id())) item.put("needsCheck", true);
            var gap = ProfileUnderstanding.topicGap(row, stable, pending);
            if (!graph && row.profileTopic() != null) item.put("profileTopic", row.profileTopic());
            if (gap != null) item.put("possibleGap", gap);
            if (comparisons.containsKey(row.id())) item.put("comparison", comparisons.get(row.id()));
            return item;
        }

        List<Map<String, Object>> observations() {
            return stable.stream().map(row -> describe(row, true)).toList();
        }

        List<Map<String, Object>> status() {
            return recent.stream().map(row -> describe(row, true)).toList();
        }

        void forDialogue(Map<String, Object> input) {
            addCoverage(input);
            input.put("userMemory", observations());
            input.put("recentStatus", status());
        }

        void forChief(Map<String, Object> input) {
            addCoverage(input);
            var profile = stable.stream().map(row -> describe(row, false)).toList();
            var statuses = status();
            for (int i = 0; i < profile.size(); i++) profile.get(i).put("observationId", "profile-" + (i + 1));
            for (int i = 0; i < statuses.size(); i++) statuses.get(i).put("observationId", "status-" + (i + 1));
            input.put("confirmedProfile", profile);
            input.put("recentStatus", statuses);
        }
    }

    static boolean eligible(Audience audience, LocalDate today, UserMemory.Entry entry) {
        if (!"confirmed".equals(entry.state())
                && (audience == Audience.CHIEF || !"candidate".equals(entry.state()))) return false;
        return MemoryLifetime.active(entry, today);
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
        return build(audience, today, ranked, changes, task, "");
    }

    static Snapshot build(Audience audience, LocalDate today, List<UserMemory.Entry> ranked,
                          Map<java.util.UUID, java.util.UUID> changes, Task task, String query) {
        var visible = ranked.stream().filter(row -> eligible(audience, today, row)).toList();
        var pending = pendingIds(visible, changes);
        var stable = new ArrayList<UserMemory.Entry>();
        var recent = new ArrayList<UserMemory.Entry>();
        boolean hasConfirmedRecent = visible.stream().anyMatch(row ->
                "recent".equals(row.kind()) && "confirmed".equals(row.state()));
        var ordered = MemoryLifetime.order(distinct(visible), today, task);
        if (!query.isBlank() && switch (task) {
            case REFLECT, REVIEW, PORTRAIT, COMPACT, CHAT -> true;
            default -> false;
        }) ordered = MemoryContrast.reserve(query, ordered);
        var comparisons = new java.util.HashMap<java.util.UUID, String>();
        if (audience == Audience.DIALOGUE && !changes.isEmpty()) {
            var byId = new java.util.HashMap<java.util.UUID, UserMemory.Entry>();
            var partners = new java.util.HashMap<java.util.UUID, java.util.UUID>();
            for (var row : ordered) {
                byId.put(row.id(), row);
                var prior = changes.get(row.id());
                if (prior != null) {
                    partners.put(row.id(), prior);
                    partners.putIfAbsent(prior, row.id());
                }
            }
            var paired = new java.util.LinkedHashSet<UserMemory.Entry>();
            for (var row : ordered) {
                if (!paired.add(row)) continue;
                var other = byId.get(partners.get(row.id()));
                if (other != null) paired.add(other);
            }
            ordered = List.copyOf(paired);
        }
        if ((task == Task.COMPACT || task == Task.CHAT) && !query.isBlank()) {
            ordered.stream().filter(row -> "confirmed".equals(row.state()) && "recent".equals(row.kind()))
                    .sorted(Comparator.comparing(UserMemory.Entry::observedOn).reversed())
                    .limit(2).forEach(recent::add);
        }
        for (var entry : ordered) {
            if (recent.contains(entry)) continue;
            boolean status = "recent".equals(entry.kind());
            var target = status ? recent : stable;
            if (target.size() >= (status ? Math.min(audience.recent, task.recent) : Math.min(audience.stable, task.stable))) continue;
            target.add(entry);
        }
        recent.sort(Comparator.comparing(UserMemory.Entry::observedOn).reversed());
        if (audience == Audience.DIALOGUE && !changes.isEmpty()) {
            var ids = stable.stream().map(UserMemory.Entry::id).toList();
            for (var id : ids) {
                var prior = changes.get(id);
                if (prior == null || !ids.contains(prior)) continue;
                String group = "revision-" + (ids.indexOf(prior) + 1);
                comparisons.put(id, group);
                comparisons.put(prior, group);
            }
        }
        return new Snapshot(List.copyOf(stable), List.copyOf(recent), hasConfirmedRecent,
                java.util.Set.copyOf(pending), Map.copyOf(comparisons), Map.of());
    }
}
