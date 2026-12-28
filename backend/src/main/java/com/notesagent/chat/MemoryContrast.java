package com.notesagent.chat;

import java.util.*;
import com.notesagent.chat.UserMemory.Entry;

/** Retrieve comparisons, never infer a contradiction from wording. Input must be audience-filtered. */
final class MemoryContrast {
    private static boolean sameTopic(Entry a, Entry b) {
        return a.profileTopic() != null && !a.profileTopic().isBlank()
                && a.profileTopic().equals(b.profileTopic());
    }

    static List<Entry> lookup(String query, List<Entry> visible) {
        var pool = ContextBuilder.distinct(visible.stream().filter(e -> "confirmed".equals(e.state())).toList());
        var terms = ProfileRecall.pairs(query);
        var hits = new ArrayList<>(ProfileRecall.compact(query, pool).stream().filter(row -> {
            var overlap = ProfileRecall.pairs(row.content());
            overlap.addAll(ProfileRecall.pairs(Objects.toString(row.profileTopic(), "")));
            overlap.retainAll(terms);
            return overlap.size() >= Math.min(2, terms.size());
        }).toList());
        if (hits.isEmpty()) return List.of();
        var anchor = hits.getFirst();
        for (var row : pool)
            if (sameTopic(anchor, row) && !hits.contains(row)) hits.add(row);
        return reserve(query, hits);
    }

    static List<Entry> reserve(String query, List<Entry> ordered) {
        var anchor = ordered.stream().filter(e -> "confirmed".equals(e.state())).findFirst().orElse(null);
        if (anchor == null || ordered.size() < 3) return ordered;
        var subject = ProfileRecall.pairs(query);
        var terms = ProfileRecall.pairs(anchor.content());
        record Match(Entry row, int score) {}
        var matches = new ArrayList<Match>();
        for (var row : ordered) {
            if (!"confirmed".equals(row.state()) || row.id().equals(anchor.id())) continue;
            if (row.sourceMessageId() != null && row.sourceMessageId().equals(anchor.sourceMessageId())
                    || row.sourceNoteId() != null && row.sourceNoteId().equals(anchor.sourceNoteId())) continue;
            if (ContextBuilder.comparisonKey(row.content()).equals(ContextBuilder.comparisonKey(anchor.content()))) continue;
            boolean topic = sameTopic(anchor, row);
            var shared = ProfileRecall.pairs(row.content());
            shared.retainAll(terms);
            shared.retainAll(subject);
            if (!topic && shared.size() < 2 && !(subject.size() == 1 && shared.size() == 1)) continue;
            boolean cross = "recent".equals(anchor.kind()) != "recent".equals(row.kind());
            boolean otherDay = !anchor.observedOn().equals(row.observedOn());
            if (!cross && !otherDay && anchor.kind().equals(row.kind())) continue;
            int score = (topic ? 5 : 0) + (cross ? 4 : 0) + (otherDay ? 1 : 0)
                    + Math.min(3, shared.size());
            matches.add(new Match(row, score));
        }
        if (matches.isEmpty()) return ordered;
        matches.sort(Comparator.comparingInt(Match::score).reversed());
        var result = new ArrayList<>(ordered);
        int index = result.indexOf(anchor) + 1;
        var dates = new HashSet<java.time.LocalDate>();
        for (var match : matches) {
            if (!dates.add(match.row().observedOn())) continue;
            result.remove(match.row());
            result.add(index++, match.row());
            if (dates.size() == 2) break;
        }
        return result;
    }
}
