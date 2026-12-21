package com.notesagent.chat;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

final class PlanningMemory {
    record Statement(LocalDate date, String text) {}

    private static final Pattern UNCERTAIN = Pattern.compile(
            "[？?]|[吗呢]$|如果|假如|是不是|要不要|能不能|可不可以|怎么样|如何|是否");
    private static final Pattern TEMPORARY = Pattern.compile(
            "今天|今日|明天|明日|今晚|昨天|这次|这周|本周|最近|这几天|暂时|现在|周[一二三四五六日天]要|[0-9]+月[0-9]+日");
    private static final Pattern HABIT = Pattern.compile(
            "以后|今后|默认|平时|通常|一般都|习惯|偏好|尽量|每天|每周|一直|总是|不再|记住|固定|长期");
    private static final Pattern PLANNING = Pattern.compile(
            "排|时间|日程|计划|缓冲|休息|精力|效率|睡|起床|专注|学习|工作|早上|上午|下午|中午|晚上|小时|分钟|点钟|通勤|留白|疲惫|很累|没力气");

    // Newest first. Preserve user wording and dates, never infer habits from assistant replies.
    static Map<String, List<Statement>> recall(List<Statement> history, LocalDate today) {
        var preferences = new LinkedHashMap<String, Statement>();
        var temporary = new LinkedHashMap<String, Statement>();
        for (var turn : history) {
            if (turn.date().isAfter(today)) continue;
            for (String part : turn.text().split("(?<=[。！？!?；;\n])")) {
                String text = part.strip().replaceFirst("[。！!；;]$", "").strip();
                if (UNCERTAIN.matcher(text).find()) continue;
                if (text.isEmpty() || text.length() > 180 || !PLANNING.matcher(text).find()) continue;
                if (TEMPORARY.matcher(text).find()) {
                    if (temporary.size() < 5 && !turn.date().isBefore(today.minusDays(2)))
                        temporary.putIfAbsent(text, new Statement(turn.date(), text));
                } else if (preferences.size() < 8 && HABIT.matcher(text).find()) {
                    preferences.putIfAbsent(text, new Statement(turn.date(), text));
                }
            }
        }
        return Map.of("preferences", List.copyOf(preferences.values()), "temporary", List.copyOf(temporary.values()));
    }
}
