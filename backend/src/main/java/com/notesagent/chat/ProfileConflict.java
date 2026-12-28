package com.notesagent.chat;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/** Compare short, explicit statements only. Never infer an opposite from topic similarity. */
final class ProfileConflict {
    private static final Pattern STATEMENT = Pattern.compile(
            "^(?:用户|本人|我)?(工作日|周末|平时|上课时|上班时)?(?:我)?"
            + "(不再喜欢|不喜欢|喜欢|不希望|希望|不需要|需要|不能|必须|不习惯|习惯|通常不会|通常会|不会|会)"
            + "([^，,。！？!?；;、]{2,64})$");
    private static final String TIME = "([01]?[0-9]|2[0-3])(?:点(?:([0-5]?[0-9])分)?|[:：]([0-5][0-9]))";
    private static final Pattern BOUND = Pattern.compile(
            "^(?:用户|本人|我)?(工作日|周末|平时|上课时|上班时)?(?:我)?"
            + "(最早|最晚|不得早于|不得晚于|不能早于|不能晚于)" + TIME
            + "(起床|睡觉|入睡|出门|出发|到校|到岗|下班|上班|开始学习|开始工作)$");
    private static final Pattern FRONT_TIME = Pattern.compile(
            "^((?:用户|本人|我)?(?:工作日|周末|平时|上课时|上班时)?(?:我)?)(上午|下午|晚上|早上|中午)"
            + "(不再喜欢|不喜欢|喜欢|不希望|希望|不习惯|习惯)(写作|学习|运动|跑步|开会|工作|阅读)$");
    private static final Pattern EXCEPTION = Pattern.compile(
            "如果|除非|但是|不过|有时|偶尔|可能|仅限|只在|或者|还是|以前|之前|暂时|最近|这次|目前|并非|不再|并不");
    private static final Map<String,String> NEGATIVE = Map.of(
            "不再喜欢","喜欢", "不喜欢","喜欢", "不希望","希望", "不需要","需要",
            "不能","必须", "不习惯","习惯", "通常不会","通常会", "不会","会");
    private record Subject(String scope, String verb, String action) {}
    private record Claim(Subject subject, int earliest, int latest) {
        boolean conflicts(Claim other) {
            return latest < other.earliest || other.latest < earliest;
        }
    }

    private static Claim claim(UserMemory.Entry entry) {
        String text = ContextBuilder.comparisonKey(entry.content());
        var bound = BOUND.matcher(text);
        if (bound.matches()) {
            String minutes = bound.group(4) != null ? bound.group(4) : bound.group(5);
            int time = Integer.parseInt(bound.group(3)) * 60 + (minutes == null ? 0 : Integer.parseInt(minutes));
            boolean lower = bound.group(2).contains("早");
            return new Claim(new Subject(bound.group(1), "时限", bound.group(6)),
                    lower ? time : 0, lower ? 1439 : time);
        }
        text = FRONT_TIME.matcher(text).replaceFirst("$1$3$2$4");
        var match = STATEMENT.matcher(text);
        if (!match.matches()) return null;
        String verb = match.group(2);
        String action = match.group(3).strip()
                .replaceFirst("^在(上午|下午|晚上|早上|中午)(写作|学习|运动|跑步|开会|工作|阅读)$", "$1$2");
        if (action.startsWith("不") || EXCEPTION.matcher(action).find()) return null;
        int polarity = NEGATIVE.containsKey(verb) ? 0 : 1;
        return new Claim(new Subject(match.group(1), NEGATIVE.getOrDefault(verb, verb), action), polarity, polarity);
    }

    static Map<UUID,UUID> changes(java.util.List<UserMemory.Entry> rows) {
        var current = new HashMap<String,UserMemory.Entry>();
        record Prior(Claim claim, UserMemory.Entry entry) {}
        var claims = new HashMap<Subject,java.util.List<Prior>>();
        for (var row : rows) {
            if (!stableTopic(row) || !"confirmed".equals(row.state())) continue;
            current.merge(row.profileTopic(), row, (a, b) -> b.observedOn().isAfter(a.observedOn()) ? b : a);
            var claim = claim(row);
            if (claim != null) claims.computeIfAbsent(claim.subject(), unused -> new java.util.ArrayList<>()).add(new Prior(claim, row));
        }
        var pairs = new HashMap<UUID,UUID>();
        for (var row : rows) {
            if (!stableTopic(row) || !"candidate".equals(row.state())) continue;
            var prior = current.get(row.profileTopic());
            if (prior == null) {
                var claim = claim(row);
                if (claim == null) continue;
                var matches = claims.getOrDefault(claim.subject(), java.util.List.of()).stream()
                        .filter(old -> claim.conflicts(old.claim())).limit(2).toList();
                if (matches.size() != 1) continue;
                prior = matches.getFirst().entry();
            }
            if (!row.observedOn().isBefore(prior.observedOn())
                    && !MemoryEquivalence.key(prior.kind(), prior.content()).equals(
                            MemoryEquivalence.key(row.kind(), row.content()))) pairs.put(row.id(), prior.id());
        }
        return pairs;
    }

    // An older inference must not reopen a newer confirmed topic. Keep storage and review history intact.
    static java.util.List<UserMemory.Entry> current(java.util.List<UserMemory.Entry> rows) {
        var latest = new HashMap<String,java.time.LocalDate>();
        for (var row : rows) {
            if (stableTopic(row) && "confirmed".equals(row.state()))
                latest.merge(row.profileTopic(), row.observedOn(), (a, b) -> a.isAfter(b) ? a : b);
        }
        return rows.stream().filter(row -> !stableTopic(row) || !"candidate".equals(row.state())
                || !row.observedOn().isBefore(latest.getOrDefault(row.profileTopic(), row.observedOn()))).toList();
    }

    private static boolean stableTopic(UserMemory.Entry row) {
        return row.profileTopic() != null && !row.profileTopic().isBlank() && !"recent".equals(row.kind());
    }

    private ProfileConflict() {}
}
