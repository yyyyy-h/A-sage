package com.notesagent.chat;

import com.notesagent.agent.ToolHarness;
import com.notesagent.agent.ToolHarness.Permission;
import com.notesagent.agent.ToolHarness.Tool;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.JdbcTemplate;

/** Only the current request or a confirmed server snapshot can authorize a write. */
record WorkspaceWrite(List<WorkspaceAction> actions, List<CalendarInsert> events) {
    private static final Map<String,String> STATUS = Map.of("todo","待办","doing","进行中","done","已完成");
    private static final Map<String,String> LABEL = Map.of("taskAdd","新增任务","taskEdit","修改任务",
            "taskDelete","删除任务","eventAdd","新增日程","eventEdit","修改日程","eventDelete","删除日程");

    void validate(LocalDateTime now) {
        if ((actions == null) == (events == null)) throw new IllegalArgumentException();
        if (events != null) {
            CalendarInsert.validate(events, now);
            return;
        }
        if (actions.size() != 1) WorkspaceCommand.validateBatch(actions);
        for (var a : actions) {
            a.validate();
            if (a.startsAt() != null && a.endsAt() != null && !a.endsAt().isAfter(a.startsAt()))
                throw new IllegalArgumentException();
            if (!LABEL.containsKey(a.action())) throw new IllegalArgumentException();
        }
        WorkspaceCommand.validateEvents(actions, now);
    }

    record Intent(String mode, String evidence) {}
    enum Decision { EXECUTE, CONFIRM, DECLINE, ASK }

    // A negative or hypothetical request vetoes even a mistaken model tool call.
    private static final Pattern DISCUSSION = Pattern.compile(
            "[?？]|不要|不用|先别|先不|别改|别加|别删|别写|不必|不想|如果|假如|暂时不|仅讨论|只讨论|是否|能否|模拟|吗[。！]?$");

    // A trailing request to verify the result can itself contain a question.
    // Authorize only from the original instruction, never from details in the verification.
    private static final Pattern VERIFY_AFTER = Pattern.compile(
            "[，,。；;]\\s*(?:然后|之后|完成后|再|并)(?=[^，,。；;]*?(?:核对|检查|确认|查询))[^，,。；;]*是否(?:存在|成功|已完成|已添加|已写入|已生效|有冲突)[。？！?!]?$");

    Decision decide(String question, Intent intent, boolean attached, LocalDateTime now) {
        var verification = VERIFY_AFTER.matcher(question.strip());
        if (verification.find() && intent != null && "execute".equals(intent.mode())
                && intent.evidence() != null && question.strip().equals(intent.evidence().strip())) {
            String instruction = question.strip().substring(0, verification.start()).strip();
            if (instruction.isBlank() || DISCUSSION.matcher(instruction).find()) return Decision.DECLINE;
            if (DISCUSSION.matcher(verification.group().replace("是否", "").replace("？", "").replace("?", "")).find())
                return Decision.DECLINE;
            if (actions == null || actions.size() != 1 || !"taskAdd".equals(actions.getFirst().action())
                    || !instruction.matches("(?:请)?(?:帮我)?(?:新增|添加|创建)任务.*")) return Decision.CONFIRM;
            question = instruction;
            intent = new Intent("execute", instruction);
        }
        if (DISCUSSION.matcher(question).find() || intent != null && "discuss".equals(intent.mode()))
            return Decision.DECLINE;
        if (intent != null && "clarify".equals(intent.mode())) return Decision.ASK;
        if (intent == null || !"execute".equals(intent.mode()) || intent.evidence() == null
                || intent.evidence().isBlank() || !question.strip().equals(intent.evidence().strip()) || attached)
            return Decision.CONFIRM;
        String evidence = intent.evidence();
        if (events != null) {
            if (events.size() != 1) return Decision.CONFIRM;
            return eventDecision(events.getFirst(), evidence, now);
        }
        if (actions.size() != 1) return Decision.CONFIRM;
        var a = actions.getFirst();
        if (a.action().endsWith("Delete") || a.clearDue() || a.clearEstimate() || a.newTitle() != null
                || a.description() != null || !evidence.contains(a.title())) return Decision.CONFIRM;
        if ("eventAdd".equals(a.action())) return eventDecision(a.newEvent(), evidence, now);
        if ("eventEdit".equals(a.action())) {
            if (a.startsAt() == null || a.startsAt().isBefore(now)
                    || !mentionsDate(a.startsAt().toLocalDate(), evidence, now)
                    || a.from() == null && a.originalStart() == null)
                return Decision.CONFIRM;
            return Decision.EXECUTE;
        }
        if (a.status()!=null && !("todo".equals(a.status()) && "taskAdd".equals(a.action())) && !evidence.contains(STATUS.get(a.status()))
                && !("done".equals(a.status()) && evidence.contains("完成"))) return Decision.CONFIRM;
        if (a.estimatedMinutes()!=null && !evidence.contains(a.estimatedMinutes().toString())) return Decision.CONFIRM;
        if (a.dueOn()!=null && !mentionsDate(a.dueOn(), evidence, now)) return Decision.CONFIRM;
        return Decision.EXECUTE;
    }

    private static boolean mentionsDate(java.time.LocalDate day, String evidence, LocalDateTime now) {
        var today = now.toLocalDate();
        return evidence.contains(day.toString()) || day.equals(today) && evidence.contains("今天")
                || day.equals(today.plusDays(1)) && evidence.contains("明天")
                || day.equals(today.plusDays(2)) && evidence.contains("后天")
                || day.getYear() == today.getYear() && Pattern.compile("(?<![0-9])" + day.getMonthValue()
                        + "月" + day.getDayOfMonth() + "日").matcher(evidence).find()
                || evidence.contains(day.getYear()+"年"+day.getMonthValue()+"月"+day.getDayOfMonth()+"日");
    }

    private static Decision eventDecision(CalendarInsert event, String evidence, LocalDateTime now) {
        if (!evidence.contains(event.title()) || !mentionsDate(event.startsAt().toLocalDate(), evidence, now)
                || event.description()!=null && !evidence.contains(event.description())) return Decision.CONFIRM;
        if (!Pattern.compile("[点时:：]").matcher(evidence).find()) return Decision.ASK;
        var times = Pattern.compile("(?<!\\d)(\\d{1,2})[:：](\\d{2})").matcher(evidence);
        for (var time : List.of(event.startsAt(), event.endsAt())) {
            if (!times.find()) {
                if (time.equals(event.endsAt()) && !Pattern.compile("小时|分钟|半天|点|时长").matcher(evidence).find())
                    return Decision.ASK;
                break;
            }
            int hour = Integer.parseInt(times.group(1));
            if (hour != time.getHour() || Integer.parseInt(times.group(2)) != time.getMinute())
                return Decision.CONFIRM;
        }
        return Decision.EXECUTE;
    }

    // Called under the same calendar lock as the eventual write.
    boolean overlaps(JdbcTemplate sql, UUID owner) {
        UUID except = null;
        LocalDateTime start, end;
        if (events != null || "eventAdd".equals(actions.getFirst().action())) {
            var e = events != null ? events.getFirst() : actions.getFirst().newEvent();
            start = e.startsAt();
            end = e.endsAt();
        } else {
            var action = actions.getFirst();
            if (!"eventEdit".equals(action.action())) return false;
            var rows = action.matches(sql, owner);
            if (rows.size() != 1) return false; // handler returns the disambiguation request
            var row = rows.getFirst();
            if (Boolean.TRUE.equals(row.get("all_day"))) return true;
            except = (UUID) row.get("id");
            var oldStart = ((java.sql.Timestamp)row.get("starts_at")).toLocalDateTime();
            var oldEnd = ((java.sql.Timestamp)row.get("ends_at")).toLocalDateTime();
            start = action.startsAt();
            end = action.endsAt() == null ? start.plus(java.time.Duration.between(oldStart, oldEnd)) : action.endsAt();
        }
        return Boolean.TRUE.equals(sql.queryForObject("""
                select exists(select from app.workspace_events where owner_id=? and id is distinct from ?::uuid
                  and starts_at < ? and ends_at > ?)
                """, Boolean.class, owner, except, end, start));
    }

    String preview(UUID id) {
        var out = new StringBuilder("本轮未执行。请核对以下改动。\n\n");
        if (events != null) for (var e : events) {
            line(out, "新增日程", e.title());
            field(out, "开始", e.startsAt());
            field(out, "结束", e.endsAt());
            field(out, "备注", e.description());
        }
        if (actions != null) for (var a : actions) {
            line(out, LABEL.get(a.action()), a.title());
            field(out,"原开始",a.originalStart());
            field(out,"查找日期",a.from());
            field(out,"截至",a.to());
            field(out,"新标题",a.newTitle());
            field(out,"开始",a.startsAt());
            field(out,"结束",a.endsAt());
            field(out,"备注",a.description());
            field(out,"状态",a.status()==null ? null : STATUS.get(a.status()));
            field(out,"截止",a.clearDue() ? "清除" : a.dueOn());
            field(out,"预计分钟",a.clearEstimate() ? "清除" : a.estimatedMinutes());
        }
        return out.append("\n\n如需执行，请在 10 分钟内回复「确认执行 ")
                .append(id.toString(),0,8).append("」。发送其他消息后失效。").toString();
    }

    private static void line(StringBuilder out, String label, String title) {
        out.append("\n- **").append(label).append("** ");
        field(out, "事项", title);
    }

    private static void field(StringBuilder out, String label, Object value) {
        if (value != null) out.append(" · ").append(label).append(" `")
                .append(value.toString().replace('`','｀').replace("\n","↵").replace("\r","")).append('`');
    }

    WorkspaceCommand.Receipt execute(ToolHarness tools, JdbcTemplate sql, UUID owner, UUID id, Decision decision) {
        if (decision != Decision.EXECUTE) throw new SecurityException("Unapproved workspace write");
        if (actions != null) return tools.execute(Tool.WORKSPACE_CHANGE, Permission.REQUESTED_CHANGE,
                () -> WorkspaceCommand.execute(sql, owner, id, actions));
        return tools.execute(Tool.CALENDAR_INSERT, Permission.REQUESTED_INSERT, () -> {
            WorkspaceAction.begin(sql, owner, id);
            String receipt = CalendarInsert.write(sql, owner, events);
            return WorkspaceCommand.Receipt.verified(WorkspaceCommand.verify(sql, owner, id), receipt);
        });
    }
}
