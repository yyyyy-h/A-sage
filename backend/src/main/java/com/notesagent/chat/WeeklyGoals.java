package com.notesagent.chat;

import com.notesagent.tenant.TenantAwareJdbc;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

public final class WeeklyGoals {
    private WeeklyGoals() {}
    public record Task(UUID id, String title, boolean done) {}
    public record Goal(UUID id, String title, Integer budget, boolean completed, List<Task> tasks,
                       long actualMinutes, long scheduledMinutes, int missingDurations) {}
    public record Week(LocalDate start, List<Goal> goals) {}

    public static Week read(TenantAwareJdbc db, UUID owner, LocalDate date) {
        var monday=date.with(DayOfWeek.MONDAY);
        return db.readInTenant(owner,sql -> {
            record Link(UUID goal, Task task) {}
            var links=sql.query("""
                select l.goal_id,t.id,t.title,t.status from app.weekly_goal_tasks l
                join app.workspace_tasks t on t.id=l.task_id and t.owner_id=l.owner_id
                where l.owner_id=? and l.week_start=? order by t.due_on nulls last,t.id
                """,(r,i) -> new Link(r.getObject(1,UUID.class),
                    new Task(r.getObject(2,UUID.class),r.getString(3),"done".equals(r.getString(4)))),owner,monday);
            var goals=sql.query("""
                select g.id,g.title,g.budget,g.completed,
                  coalesce(sum(e.actual_minutes) filter(where e.outcome='done'),0) actual,
                  coalesce(sum(extract(epoch from e.ends_at-e.starts_at)/60)
                    filter(where not e.all_day and e.outcome is null),0) planned,
                  count(*) filter(where e.outcome='done' and e.actual_minutes is null) missing
                from app.weekly_goals g left join app.weekly_goal_tasks l
                  on (l.owner_id,l.week_start,l.goal_id)=(g.owner_id,g.week_start,g.id)
                left join app.workspace_events e on e.owner_id=g.owner_id and e.task_id=l.task_id
                  and e.starts_at>=? and e.starts_at<?
                where g.owner_id=? and g.week_start=?
                group by g.owner_id,g.week_start,g.id order by g.created_at,g.id
                """,(r,i) -> {
                    UUID id=r.getObject(1,UUID.class);
                    return new Goal(id,r.getString(2),r.getObject(3,Integer.class),r.getBoolean(4),
                            links.stream().filter(l -> l.goal().equals(id)).map(Link::task).toList(),
                            r.getLong(5),r.getLong(6),r.getInt(7));
                },monday.atStartOfDay(),monday.plusWeeks(1).atStartOfDay(),owner,monday);
            return new Week(monday,goals);
        });
    }
}
