package com.notesagent.chat;

import java.util.*;
import java.util.regex.Pattern;

/** Evidence for a single current claim. Never combine explanations from different claims. */
record ProfileUnderstanding(Level level, UUID basisId, boolean repeated, boolean reason,
                            boolean boundary, boolean disputed) {
    enum Level { UNKNOWN, FACT, PATTERN, REASON, BOUNDARY }

    private static final Pattern CAUSE = Pattern.compile(
            "(?:^|[，。；,;]) *(?:因为|原因是|原因[：:])[^，。；,;？?]{3,}");
    private static final Pattern LIMIT = Pattern.compile(
            "(?:^|[，。；,;]) *(?:除非|例外[：:]|但如果|但遇到|只有在)[^，。；,;？?]{3,}");
    private static final Pattern UNCERTAIN = Pattern.compile(
            "可能|也许|不确定|不知道|不清楚|不详|未知|猜测|待确认|待核实|未说明|[？?]");

    static ProfileUnderstanding assess(List<UserMemory.Entry> rows, boolean disputed) {
        var best = new ProfileUnderstanding(Level.UNKNOWN, null, false, false, false, disputed);
        for (var row : rows) {
            if (!"confirmed".equals(row.state())) continue;
            boolean repeated = repeatedAcrossConversations(row);
            boolean explicit = "user_confirmed".equals(row.knowledge())
                    && !UNCERTAIN.matcher(row.content()).find();
            boolean reason = explicit && CAUSE.matcher(row.content()).find();
            boolean boundary = explicit && LIMIT.matcher(row.content()).find();
            Level level = Level.FACT;
            if (!disputed && repeated) {
                level = Level.PATTERN;
                if (reason) level = boundary ? Level.BOUNDARY : Level.REASON;
            }
            if (level.compareTo(best.level()) > 0)
                best = new ProfileUnderstanding(level, row.id(), repeated, reason, boundary, disputed);
        }
        return best;
    }

    // Keep one question per topic. Never transfer reasons or exceptions between different claims.
    static String topicGap(UserMemory.Entry row, List<UserMemory.Entry> stable, Set<UUID> pending) {
        boolean disputed = pending.contains(row.id());
        if (!"confirmed".equals(row.state()) || "recent".equals(row.kind())) return null;
        if (row.profileTopic() == null || row.profileTopic().isBlank()) return gap(row, disputed);
        var topic = stable.stream().filter(other -> "confirmed".equals(other.state())
                && row.profileTopic().equals(other.profileTopic())).toList();
        if (topic.size() <= 1) return gap(row, disputed);
        var contested = topic.stream().filter(other -> pending.contains(other.id())).findFirst();
        if (contested.isPresent()) return contested.get().id().equals(row.id()) ? "applicability" : null;
        // A confirmed correction takes precedence over observations on the same topic.
        var basis = topic.stream().max(Comparator
                .comparing((UserMemory.Entry item) -> "user_confirmed".equals(item.knowledge()))
                .thenComparing(UserMemory.Entry::observedOn).thenComparing(UserMemory.Entry::id)).orElseThrow();
        return basis.id().equals(row.id()) ? gap(row, false) : null;
    }

    // A missing field is a possible gap, never a claim that the user has not answered.
    static String gap(UserMemory.Entry row, boolean disputed) {
        if (!"confirmed".equals(row.state()) || "recent".equals(row.kind())) return null;
        if (disputed) return "applicability";
        if (!"tendency".equals(row.kind())) return null;
        var evidence = assess(List.of(row), false);
        if (!evidence.repeated()) return "repeatability";
        if (!evidence.reason()) return "reason";
        return evidence.boundary() ? null : "boundary";
    }

    private static boolean repeatedAcrossConversations(UserMemory.Entry row) {
        if (row.profileSources() == null) return false;
        // Quotes come from the visibility-checked join against the original user messages.
        record Quote(String conversation, String text, java.time.Instant at) {}
        var quotes = new ArrayList<Quote>();
        for (var item : row.profileSources()) {
            if (!item.path("matchesClaim").asBoolean(false)) continue;
            String conversation = item.path("conversationId").asText("");
            String text = ContextBuilder.comparisonKey(item.path("quote").asText(""))
                    .replaceAll("(?U)[\\p{P}\\s]+", "");
            if (conversation.isBlank() || text.isBlank()) continue;
            java.time.Instant at;
            try {
                at = java.time.Instant.parse(item.path("createdAt").asText(""));
            } catch (java.time.format.DateTimeParseException invalidTimestamp) {
                continue;
            }
            for (var previous : quotes) {
                if (!conversation.equals(previous.conversation())
                        && !text.contains(previous.text()) && !previous.text().contains(text)
                        && java.time.Duration.between(previous.at(), at).abs().toHours() >= 24) return true;
            }
            quotes.add(new Quote(conversation, text, at));
        }
        return false;
    }
}
