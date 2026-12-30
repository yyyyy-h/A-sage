package com.notesagent.chat;

import com.notesagent.api.ApiException;
import com.notesagent.tenant.CalendarWriteLock;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

record WorkspaceAction(String action, String title, LocalDate from, LocalDate to, LocalDateTime originalStart,
                       LocalDateTime startsAt, LocalDateTime endsAt, String newTitle, String description,
                       String status, LocalDate dueOn, Integer estimatedMinutes, boolean clearDue, boolean clearEstimate) {
    static void begin(JdbcTemplate sql, UUID owner, UUID turn) {
        CalendarWriteLock.acquire(sql, owner);
        sql.queryForObject("""
                select set_config('app.chief_before', coalesce(max(seq),0)::text, true)
                from app.chief_changes where owner_id=? and turn_id=?
                """, String.class, owner, turn);
        sql.queryForObject("select set_config('app.chief_command', ?, true)", String.class, turn.toString());
    }

    static WorkspaceCommand.Receipt undo(JdbcTemplate sql, UUID owner, UUID turn) {
        CalendarWriteLock.acquire(sql, owner);
        if (turn == null) {
            turn = sql.queryForList("select turn_id from app.chief_changes where owner_id=? order by seq desc limit 1",
                    UUID.class, owner).stream().findFirst().orElse(null);
        }
        int count = sql.queryForObject("select app.undo_chief(?,?)", Integer.class, owner, turn);
        if (count < 0) throw new ApiException(409, "CHIEF_UNDO_STALE", "相关记录已变动，无法安全撤销。所有改动均已保留。");
        return new WorkspaceCommand.Receipt(count == 0 ? WorkspaceCommand.Outcome.UNCHANGED : WorkspaceCommand.Outcome.UNDONE,
                count == 0 ? "没有可撤销的操作。" : "已撤销这次操作，恢复了 " + count + " 条记录。");
    }

    boolean query() { return "eventList".equals(action) || "taskList".equals(action); }

    CalendarInsert newEvent() {
        return new CalendarInsert(title, description, startsAt, endsAt);
    }

    void validate() {
        if (action == null || !Set.of("eventList","eventAdd","eventEdit","eventDelete","taskList","taskAdd","taskEdit","taskDelete","undo").contains(action)
                || (!query() && !action.equals("undo") && (title == null || title.isBlank()))
                || (title != null && title.length() > 200) || (newTitle != null && (newTitle.isBlank() || newTitle.length() > 200))
                || (description != null && description.length() > 2000)
                || (status != null && !Set.of("todo","doing","done").contains(status))
                || (estimatedMinutes != null && estimatedMinutes < 1)
                || (clearDue && dueOn != null) || (clearEstimate && estimatedMinutes != null)
                || (action.startsWith("event") && (status != null || dueOn != null || estimatedMinutes != null
                    || clearDue || clearEstimate))
                || (action.startsWith("task") && (originalStart != null || startsAt != null || endsAt != null))
                || (action.endsWith("Add") && (from != null || to != null || originalStart != null || newTitle != null
                    || clearDue || clearEstimate))
                || (from != null && to != null && from.isAfter(to))
                || (action.startsWith("event") && !query() && !action.equals("eventAdd") && originalStart == null && from == null)
                || (action.equals("eventEdit") && startsAt == null && endsAt == null && newTitle == null && description == null)
                || (action.equals("taskEdit") && status == null && newTitle == null && description == null
                    && estimatedMinutes == null && dueOn == null && !clearDue && !clearEstimate))
            throw new IllegalArgumentException();
    }

    List<Map<String,Object>> matches(JdbcTemplate sql, UUID owner) {
        boolean event = action.startsWith("event");
        String name = title == null ? "" : title.strip();
        LocalDate end = to != null ? to : from;
        String limit = query() ? " limit 51" : " limit 6 for update";
        List<Map<String,Object>> rows;
        if (event) {
            rows = sql.queryForList("""
                    select id,title,description,starts_at,ends_at,all_day from app.workspace_events
                    where owner_id=? and (case when ? then strpos(lower(title),lower(?))>0 else title=? end)
                    and (?::date is null or ends_at>?) and (?::date is null or starts_at<?)
                    and (?::timestamp is null or starts_at=?) order by starts_at,id
                    """ + limit, owner,query(),name,name,from,from,end,end == null ? null : end.plusDays(1),originalStart,originalStart);
        } else {
            rows = sql.queryForList("""
                    select id,title,description,status,due_on,estimated_minutes from app.workspace_tasks
                    where owner_id=? and (case when ? then strpos(lower(title),lower(?))>0 else title=? end)
                    and (?::date is null or due_on>=?) and (?::date is null or due_on<=?)
                    and (?::text is null or status=?) order by due_on,created_at,id
                    """ + limit, owner,query(),name,name,from,from,end,end,query()?status:null,status);
        }
        return rows;
    }

    String list(JdbcTemplate sql, UUID owner) {
        if (!query()) throw new IllegalArgumentException();
        return describeMatches(matches(sql, owner));
    }

    String describeMatches(List<Map<String,Object>> rows) {
        boolean event = action.startsWith("event");
        if (rows.isEmpty()) return "没有找到匹配的" + (event ? "日程。" : "任务。");
        if (query() || rows.size() > 1) {
            String heading = query() ? (rows.size()>50 ? "仅列出前 50 项，请缩小查询范围。" : "找到 " + rows.size() + " 项。")
                    : "有多项同名记录，尚未修改。请指定原时间或截止日期。";
            return heading + "\n\n" + rows.stream().limit(query()?50:5).map(row -> "- " + describe(row,event))
                    .collect(Collectors.joining("\n"));
        }
        throw new IllegalArgumentException();
    }

    String apply(JdbcTemplate sql, UUID owner, Map<String,Object> row) {
        boolean event = action.startsWith("event");
        if (action.equals("eventAdd")) return CalendarInsert.write(sql, owner, List.of(newEvent()));
        if (action.equals("taskAdd")) {
            var saved = sql.queryForMap("""
                    insert into app.workspace_tasks(id,owner_id,title,description,status,due_on,estimated_minutes)
                    values(?,?,?,?,?,?,?) returning *
                    """, UUID.randomUUID(), owner, title.strip(), description == null ? "" : description,
                    status == null ? "todo" : status, dueOn, estimatedMinutes);
            return "已添加任务 · " + describe(saved, false);
        }
        UUID id = (UUID)row.get("id");
        if (action.endsWith("Delete")) {
            int removed = sql.update(event ? "delete from app.workspace_events where owner_id=? and id=?"
                    : "delete from app.workspace_tasks where owner_id=? and id=?",owner,id);
            if (removed != 1) throw new IllegalStateException("Unexpected deletion count");
            return "已删除" + (event ? "日程" : "任务") + " · " + describe(row,event);
        }
        if (!event) {
            var saved = sql.queryForMap("""
                    update app.workspace_tasks set title=coalesce(?,title),description=coalesce(?,description),
                    status=coalesce(?,status),due_on=case when ? then null else coalesce(?,due_on) end,
                    estimated_minutes=case when ? then null else coalesce(?,estimated_minutes) end
                    where owner_id=? and id=? returning *
                    """,newTitle,description,status,clearDue,dueOn,clearEstimate,estimatedMinutes,owner,id);
            return "已更新任务 · " + describe(saved,false);
        }
        var oldStart = ((java.sql.Timestamp)row.get("starts_at")).toLocalDateTime();
        var oldEnd = ((java.sql.Timestamp)row.get("ends_at")).toLocalDateTime();
        var start = startsAt == null ? oldStart : startsAt;
        var finish = endsAt == null ? start.plus(java.time.Duration.between(oldStart,oldEnd)) : endsAt;
        if (!finish.isAfter(start) || (Boolean.TRUE.equals(row.get("all_day")) &&
                (start.toLocalTime().toSecondOfDay()!=0 || finish.toLocalTime().toSecondOfDay()!=0)))
            throw new ApiException(400,"CHIEF_EVENT_TIME","时间范围无效，日程未修改。");
        var saved = sql.queryForMap("""
                update app.workspace_events set title=coalesce(?,title),description=coalesce(?,description),
                starts_at=?,ends_at=?,chief_plan_day=null where owner_id=? and id=? returning *
                """,newTitle,description,start,finish,owner,id);
        boolean conflict = sql.queryForObject("""
                select exists(select from app.workspace_events where owner_id=? and id<>? and starts_at<? and ends_at>?)
                """,Boolean.class,owner,id,finish,start);
        return "已更新日程 · " + describe(saved,true) + (conflict ? "（时间重叠，已保留其他日程）" : "");
    }

    private static String describe(Map<String,Object> row, boolean event) {
        String text = row.get("title").toString();
        if (event) {
            var start = ((java.sql.Timestamp)row.get("starts_at")).toLocalDateTime();
            var end = ((java.sql.Timestamp)row.get("ends_at")).toLocalDateTime();
            text += " · " + start.toLocalDate() + (Boolean.TRUE.equals(row.get("all_day"))
                    ? " 全天至 " + end.toLocalDate().minusDays(1)
                    : " " + start.toLocalTime() + "–" + (start.toLocalDate().equals(end.toLocalDate()) ? "" : end.toLocalDate()+" ") + end.toLocalTime());
        } else {
            text += " · " + Map.of("todo","待办","doing","进行中","done","已完成").get(row.get("status"));
            if (row.get("due_on") != null) text += " · 截止 " + row.get("due_on");
            if (row.get("estimated_minutes") != null) text += " · " + row.get("estimated_minutes") + " 分钟";
        }
        String note = (String)row.get("description");
        return note.isBlank() ? text : text + " · " + note.substring(0,Math.min(120,note.length()));
    }
}
