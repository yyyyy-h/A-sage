package com.notesagent.chat;

import java.util.*;
import java.util.regex.Pattern;

/** A read-only index over the visible profile. Classification never confirms a claim. */
final class ProfileDimensions {
    private ProfileDimensions() {}

    enum Dimension {
        CIRCUMSTANCES("现实处境", "现实处境|身份|居住|学校|大学生|专业方向|实习|在职|工作环境|通勤|预算|经济状况|现实约束|家庭责任|通行限制|(?:只能|仅限|无法|不能).{0,10}(?:进场|到岗|入场|出行|上班|办公|通行)|(?:场地|工位|办公室|场馆).{0,8}(?:开放|关闭|限时)"),
        GOALS("目标与价值", "目标|价值观|优先级|理想|人生追求|职业规划|长期规划|最看重|更看重|志向|最重要的?是|首要任务|立志|致力于|(?:计划|争取|希望|力争).{0,18}(?:实现|达成|完成|交付|考取|成为)"),
        DECISIONS("认知与决策", "认知|决策|决定|思考方式|权衡|取舍|风险偏好|判断依据|做决定|不确定性|选择策略|(?:主动|决定|选择|宁愿|优先).{0,28}(?:因为|为了|而不是|换取)|(?:因为|考虑到).{0,28}(?:决定|选择|优先)|即时反馈|立刻得到反馈"),
        EMOTIONS("情绪与动机", "情绪|动机|压力|焦虑|担心|害怕|动力|紧张|忐忑|沮丧|烦躁|兴奋|失落|内疚|不安|挫败|开心|安全感|内在需求"),
        HABITS("行为与习惯", "行为|习惯|作息|睡眠|起床|睡觉|熬夜|时间分配|执行力|拖延|精力|运动|工作时段|学习时段|(?:通常|常常|经常|习惯|每天|总会|固定).{0,10}(?:上午|早上|下午|晚上|夜里|清晨|点钟|每周)|(?:早上|晚上|午后).{0,6}(?:效率|更适合)"),
        COMMUNICATION("沟通与相处", "沟通|反馈方式|表达偏好|直言|进谏|直说|倾听|反驳|回复风格|回答风格|简洁回答|交流边界|说话方式"),
        RELATIONSHIPS("人际关系", "人际|关系网|亲密关系|家人|亲人|祖父母|外婆|外公|奶奶|爷爷|姥姥|姥爷|兄弟|姐妹|亲友|父母|母亲|父亲|伴侣|恋人|朋友|同事|同学|室友|导师|上司|领导关系");

        boolean matches(UserMemory.Entry row) {
            if (row.dimensions() != null) {
                for (var key : row.dimensions()) if (name().equalsIgnoreCase(key.asText())) return true;
                return false;
            }
            return keywords.matcher(row.content()).find()
                    || row.profileTopic() != null && keywords.matcher(row.profileTopic()).find();
        }

        final String label;
        final Pattern keywords;
        Dimension(String label, String terms) {
            this.label = label;
            this.keywords = Pattern.compile(terms);
        }
    }

    record Index(List<Section> dimensions, List<UUID> unclassified) {}
    record Section(String key, String label, List<Topic> topics) {}
    record Topic(String name, List<UUID> confirmed, List<UUID> pending, List<UUID> needsCheck,
                 int sourceCount, java.time.LocalDate lastObserved, ProfileUnderstanding understanding) {}

    static Index build(List<UserMemory.Entry> entries, Map<UUID, UUID> changes) {
        var groups = new EnumMap<Dimension, Map<String,List<UserMemory.Entry>>>(Dimension.class);
        for (var d : Dimension.values()) groups.put(d, new LinkedHashMap<>());
        var unclassified = new ArrayList<UUID>();
        var check = new HashSet<>(changes.keySet());
        check.addAll(changes.values());
        for (var row : entries) {
            if ("recent".equals(row.kind()) || row.superseded()
                    || !Set.of("confirmed", "candidate").contains(row.state())) continue;
            String topic = row.profileTopic() == null ? "" : row.profileTopic().strip();
            boolean matched = false;
            for (var d : Dimension.values()) {
                if (!d.matches(row)) continue;
                String name = topic.isEmpty() ? row.content() : topic;
                groups.get(d).computeIfAbsent(name, ignored -> new ArrayList<>()).add(row);
                matched = true;
            }
            if (!matched) unclassified.add(row.id());
        }
        return new Index(groups.entrySet().stream().map(group -> {
            var d = group.getKey();
            var topics = group.getValue().entrySet().stream()
                    .map(e -> summarize(e.getKey(), e.getValue(), check))
                    .sorted(Comparator.comparing(Topic::lastObserved).reversed()).toList();
            return new Section(d.name().toLowerCase(Locale.ROOT), d.label, topics);
        }).toList(), List.copyOf(unclassified));
    }

    private static Topic summarize(String name, List<UserMemory.Entry> rows, Set<UUID> check) {
        var confirmed = new ArrayList<UUID>();
        var pending = new ArrayList<UUID>();
        var needsCheck = new ArrayList<UUID>();
        var sources = new HashSet<String>();
        var last = rows.getFirst().observedOn();
        for (var row : rows) {
            if ("confirmed".equals(row.state())) confirmed.add(row.id());
            else pending.add(row.id());
            if (check.contains(row.id())) needsCheck.add(row.id());
            sources.addAll(EvidenceRefs.of(row));
            if (row.observedOn().isAfter(last)) last = row.observedOn();
        }
        return new Topic(name, List.copyOf(confirmed), List.copyOf(pending), List.copyOf(needsCheck),
                sources.size(), last, ProfileUnderstanding.assess(rows, !needsCheck.isEmpty()));
    }
}
