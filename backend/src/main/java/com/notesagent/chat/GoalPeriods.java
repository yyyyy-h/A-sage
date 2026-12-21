package com.notesagent.chat;

import com.notesagent.tenant.TenantAwareJdbc;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

public final class GoalPeriods {
    private GoalPeriods() {}
    public record Period(UUID id, String title, String kind, LocalDate starts, LocalDate ends, UUID parent,
                         boolean completed, int total, int achieved) {}
    public record Action(UUID id, LocalDate week, String title, boolean completed, UUID parent) {}
    public record Overview(LocalDate month, List<Period> goals, List<Action> actions) {}

    public static Overview read(TenantAwareJdbc db, UUID owner, LocalDate date) {
        var month=date.withDayOfMonth(1);
        return db.readInTenant(owner,sql -> {
            var actions=sql.query("""
                select w.id,w.week_start,w.title,w.completed,l.goal_id
                from app.weekly_goals w left join app.goal_week_links l
                  on (l.owner_id,l.week_start,l.weekly_id)=(w.owner_id,w.week_start,w.id)
                where w.owner_id=? and w.week_start between ? and ?
                order by w.week_start,w.created_at,w.id
                """,(r,i) -> new Action(r.getObject(1,UUID.class),r.getObject(2,LocalDate.class),
                    r.getString(3),r.getBoolean(4),r.getObject(5,UUID.class)),
                    owner,month.minusDays(6),month.plusMonths(1).minusDays(1));
            var goals=sql.query("""
                select g.id,g.title,g.kind,g.starts,g.ends,g.parent,g.completed,
                  count(c.id),count(c.id) filter(where c.completed)
                from app.goal_periods g left join app.goal_periods c on c.owner_id=g.owner_id and c.parent=g.id
                where g.owner_id=? and ? between g.starts and g.ends
                group by g.owner_id,g.id order by g.kind desc,g.created_at,g.id
                """,(r,i) -> {
                    var id=r.getObject(1,UUID.class);
                    var linked=actions.stream().filter(a -> id.equals(a.parent())).toList();
                    boolean stage=r.getString(3).equals("stage");
                    return new Period(id,r.getString(2),r.getString(3),r.getObject(4,LocalDate.class),
                            r.getObject(5,LocalDate.class),r.getObject(6,UUID.class),r.getBoolean(7),
                            stage?r.getInt(8):linked.size(),stage?r.getInt(9):(int)linked.stream().filter(Action::completed).count());
                },owner,month);
            return new Overview(month,goals,actions);
        });
    }
}
