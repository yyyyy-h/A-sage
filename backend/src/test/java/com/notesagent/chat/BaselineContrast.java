package com.notesagent.chat;

import java.util.*;
import static com.notesagent.chat.ProfileRecall.pairs;

// Frozen lexical comparison for historical recall experiments.
final class BaselineContrast {
    private static final java.util.regex.Pattern REFLECT = java.util.regex.Pattern.compile(
            "一直|每次|总是|永远|从不|一定|又是|是不是|为什么|怎么选|我会|我可能|原则|反思|复盘|同意吗|对吧|逃避");
    private static final java.util.regex.Pattern EXCEPTION = java.util.regex.Pattern.compile(
            "除非|例外|只有在|但如果|改为|改成|改了|纠正|从今天起|不再|不能|只能");
    private static final java.util.regex.Pattern DECISION = java.util.regex.Pattern.compile(
            "拒绝|推掉|婉拒|没接|接了|答应|主动|推迟|没做|占了|改期|挪到|优先|暂停|放弃|选择|决定|按时|因为");
    private static final java.util.regex.Pattern NEGATIVE = java.util.regex.Pattern.compile(
            "拒绝|婉拒|没接|不接|推掉|放弃|不再|不喜欢|不能|未能|取消");

    private static final java.util.regex.Pattern IMMEDIATE = java.util.regex.Pattern.compile("立刻|马上|立即");
    private static final java.util.regex.Pattern REFUSAL = java.util.regex.Pattern.compile("谢绝|婉拒|推掉");
    private static final java.util.regex.Pattern DELAY = java.util.regex.Pattern.compile("延期|顺延|延后");
    private static final Set<String> COMMON = Set.of("今天","我会","因为","所以","但是","一个","已经","时间","自己","这次","没有","现在","之前","最近","小时","如果","昨天","可以","主动","需要","一直","就是");
    private static Set<String> concepts(String text) {
        String normalized = IMMEDIATE.matcher(text).replaceAll("即时");
        normalized = REFUSAL.matcher(normalized).replaceAll("拒绝");
        var tokens = pairs(DELAY.matcher(normalized).replaceAll("推迟"));
        tokens.removeAll(COMMON);
        return tokens;
    }

    static List<UserMemory.Entry> contextual(String question, java.time.LocalDate day,
                                               List<UserMemory.Entry> ranked) {
        return contrast(question, ProfileRecall.contextual(question, day, ranked));
    }

    // Reserve at most two places after the strongest hits for a related exception
    // or a different choice. Call only on the audience-filtered, ranked pool.
    static List<UserMemory.Entry> contrast(String question, List<UserMemory.Entry> ranked) {
        return contrast(question, ranked, REFLECT.matcher(question).find());
    }

    static List<UserMemory.Entry> contrast(String question, List<UserMemory.Entry> ranked, boolean enabled) {
        if (ranked.size() <= 3 || !enabled) return ranked;
        var words = concepts(question);
        record Anchor(UserMemory.Entry row, Set<String> words, boolean negative) {}
        var anchors = ranked.stream().limit(3).filter(e -> "confirmed".equals(e.state()))
                .map(e -> new Anchor(e, concepts(e.content()), NEGATIVE.matcher(e.content()).find())).toList();
        record Link(UserMemory.Entry row, int score) {}
        var links = new ArrayList<Link>();
        for (var row : ranked.subList(3, ranked.size())) {
            if (!"confirmed".equals(row.state())) continue;
            String text = row.content();
            boolean exception = EXCEPTION.matcher(text).find();
            boolean negative = NEGATIVE.matcher(text).find();
            boolean choice = DECISION.matcher(text).find() || negative;
            var tokens = concepts(text);
            long direct = tokens.stream().filter(words::contains).count();
            int best = 0;
            int related = 0;
            for (var link : anchors) {
                var anchor = link.row();
                boolean same = row.profileTopic() != null && !row.profileTopic().isBlank()
                        && row.profileTopic().equals(anchor.profileTopic());
                int common = (int) link.words().stream().filter(tokens::contains).count();
                if (common > 0) related++;
                boolean opposite = negative != link.negative();
                if (!same && common + direct < 2) continue;
                if (!exception && !choice && !(same && opposite)) continue;
                int relevance = link == anchors.getFirst() ? 3 : 0;
                if (!Collections.disjoint(link.words(), words)) relevance += 2;
                int score = relevance + (same ? 5 : 0) + (opposite ? 3 : 0) + (exception ? 2 : 0)
                        + Math.min(4, common) + (int) Math.min(3, direct) * 2;
                best = Math.max(best, score);
            }
            if (best == 0 && related >= 2 && choice) best = 3;
            if (best > 0) links.add(new Link(row, best + related));
        }
        if (links.isEmpty()) return ranked;
        links.sort(Comparator.comparingInt(Link::score).reversed());
        var result = new ArrayList<>(ranked);
        for (int i = 0; i < Math.min(2, links.size()); i++) {
            var row = links.get(i).row();
            result.remove(row);
            result.add(3 + i, row);
        }
        return result;
    }

    // Input has already been scoped by audience, validity and owner. Keep a small chronological
    // sample alongside direct matches, then look one hop out for related durable context.
    static List<UserMemory.Entry> compact(String question, List<UserMemory.Entry> entries,
                                           java.time.LocalDate day) {
        var direct = ProfileRecall.compact(question, entries);
        boolean dated = question.contains("今天") || question.contains("昨天");
        if (direct.isEmpty() && !dated) return direct;
        var target = question.contains("昨天") && !question.contains("今天") ? day.minusDays(1) : day;
        var recent = entries.stream().filter(row -> "recent".equals(row.kind())
                && "confirmed".equals(row.state()) && !row.observedOn().isAfter(target)
                && !row.observedOn().isBefore(target.minusDays(direct.isEmpty() ? 0 : 6)))
                .sorted(Comparator.comparing(UserMemory.Entry::observedOn).reversed()).limit(2).toList();
        var hits = new LinkedHashSet<>(direct);
        hits.addAll(recent);
        var links = new HashSet<String>();
        for (var row : recent) links.addAll(pairs(row.content()));
        direct.stream().limit(2).forEach(row -> links.addAll(pairs(row.content())));
        entries.stream().filter(row -> !"recent".equals(row.kind()) && "confirmed".equals(row.state())
                && !hits.contains(row) && !Collections.disjoint(links, pairs(row.content())))
                .sorted(Comparator.comparingLong((UserMemory.Entry row) ->
                        pairs(row.content()).stream().filter(links::contains).count()).reversed())
                .limit(2).forEach(hits::add);
        return List.copyOf(hits);
    }

}
