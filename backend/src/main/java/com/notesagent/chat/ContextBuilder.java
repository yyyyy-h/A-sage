package com.notesagent.chat;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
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

    record Snapshot(List<UserMemory.Entry> stable, List<UserMemory.Entry> recent, boolean hasConfirmedRecent) {
        List<Map<String, Object>> observations() {
            return stable.stream().map(UserMemory::graphEntry).toList();
        }

        List<Map<String, Object>> status() {
            return recent.stream().map(UserMemory::graphEntry).toList();
        }

        void forDialogue(Map<String, Object> input) {
            input.put("userMemory", observations());
            input.put("recentStatus", status());
        }

        void forChief(Map<String, Object> input) {
            input.put("confirmedProfile", stable.stream().map(UserMemory::agentContext).toList());
            input.put("recentStatus", status());
        }
    }

    static boolean eligible(Audience audience, LocalDate today, UserMemory.Entry entry) {
        if (!"confirmed".equals(entry.state())
                && (audience == Audience.CHIEF || !"candidate".equals(entry.state()))) return false;
        return !"recent".equals(entry.kind()) || (!entry.superseded() && !entry.observedOn().isAfter(today)
                && !today.isAfter(entry.expiresOn() == null ? entry.observedOn().plusDays(14) : entry.expiresOn()));
    }

    static Snapshot build(Audience audience, LocalDate today, List<UserMemory.Entry> ranked) {
        var stable = new ArrayList<UserMemory.Entry>();
        var recent = new ArrayList<UserMemory.Entry>();
        boolean hasConfirmedRecent = false;
        var seen = new HashSet<String>();
        // Prefer explicit observations within each relevance band, then preserve semantic order.
        record Candidate(UserMemory.Entry entry, int priority) {}
        var candidates = new ArrayList<Candidate>();
        for (int i = 0; i < ranked.size(); i++) {
            var entry = ranked.get(i);
            boolean confirmed = "confirmed".equals(entry.state());
            if (!eligible(audience, today, entry)) continue;
            boolean transientState = "recent".equals(entry.kind());
            if (transientState && confirmed) hasConfirmedRecent = true;
            int priority = i + (confirmed ? 0 : 4);
            if (transientState && entry.observedOn().isBefore(today.minusDays(6))) priority += 8;
            candidates.add(new Candidate(entry, priority));
        }
        candidates.sort(Comparator.comparingInt(Candidate::priority));
        for (var candidate : candidates) {
            var entry = candidate.entry();
            boolean status = "recent".equals(entry.kind());
            var target = status ? recent : stable;
            if (target.size() >= (status ? audience.recent : audience.stable)) continue;
            if (seen.add(entry.kind() + ":" + entry.content().strip().toLowerCase(Locale.ROOT))) target.add(entry);
        }
        recent.sort(Comparator.comparing(UserMemory.Entry::observedOn).reversed());
        return new Snapshot(List.copyOf(stable), List.copyOf(recent), hasConfirmedRecent);
    }
}
