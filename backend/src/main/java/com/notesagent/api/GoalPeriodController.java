package com.notesagent.api;

import com.notesagent.chat.GoalPeriods;
import com.notesagent.tenant.CalendarWriteLock;
import com.notesagent.tenant.TenantAwareJdbc;
import com.notesagent.tenant.TenantContext;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.time.LocalDate;
import java.util.Set;
import java.util.UUID;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/workspace/goal-periods")
public class GoalPeriodController {
    private final TenantAwareJdbc db;
    public GoalPeriodController(TenantAwareJdbc db) { this.db=db; }

    public record Input(@NotBlank @Size(max=120) String title, @NotNull @Pattern(regexp="month|stage") String kind,
                        @NotNull LocalDate starts, @NotNull LocalDate ends, UUID parent, boolean completed,
                        @NotNull @Size(max=100) Set<@NotNull UUID> actions) {}

    @GetMapping
    public GoalPeriods.Overview read(@RequestParam LocalDate day) {
        return GoalPeriods.read(db,TenantContext.require(),day);
    }

    @PostMapping
    public GoalPeriods.Overview create(@Valid @RequestBody Input input) { return save(null,input); }

    @PutMapping("/{id}")
    public GoalPeriods.Overview update(@PathVariable UUID id,@Valid @RequestBody Input input) { return save(id,input); }

    private GoalPeriods.Overview save(UUID existing, Input input) {
        UUID owner=TenantContext.require(), id=existing==null?UUID.randomUUID():existing;
        var start=input.starts();
        var end=input.ends();
        boolean stage=input.kind().equals("stage");
        if (start.getDayOfMonth()!=1 || end.getDayOfMonth()!=1 || start.isAfter(end)
                || (stage && (input.parent()!=null || !input.actions().isEmpty())) || (!stage && !start.equals(end)))
            throw new ApiException(400,"INVALID_PERIOD","请检查目标的月份范围和层级。");
        return db.inTenant(owner,sql -> {
            CalendarWriteLock.acquire(sql,owner);
            if (input.parent()!=null && !sql.queryForObject("""
                select exists(select 1 from app.goal_periods where owner_id=? and id=? and kind='stage'
                    and ? between starts and ends)
                """,Boolean.class,owner,input.parent(),start)) throw conflict();
            if (existing==null) {
                sql.update("""
                    insert into app.goal_periods(owner_id,id,title,kind,starts,ends,parent,completed) values(?,?,?,?,?,?,?,?)
                    """,owner,id,input.title().strip(),input.kind(),start,end,input.parent(),input.completed());
            } else {
                if (stage && sql.queryForObject("""
                    select exists(select 1 from app.goal_periods where owner_id=? and parent=? and starts not between ? and ?)
                    """,Boolean.class,owner,id,start,end))
                    throw new ApiException(409,"OUTSIDE_STAGE","请先移出范围外的月目标，再缩短阶段。");
                if (sql.update("""
                    update app.goal_periods set title=?,starts=?,ends=?,parent=?,completed=?
                    where owner_id=? and id=? and kind=? and (kind='stage' or starts=?)
                    """,input.title().strip(),start,end,input.parent(),input.completed(),owner,id,input.kind(),start)==0)
                    throw conflict();
                sql.update("delete from app.goal_week_links where owner_id=? and goal_id=?",owner,id);
            }
            for (UUID week:input.actions()) {
                if (sql.update("""
                    insert into app.goal_week_links(owner_id,goal_id,week_start,weekly_id)
                    select owner_id,?,week_start,id from app.weekly_goals
                    where owner_id=? and id=? and week_start between ? and ? on conflict do nothing
                    """,id,owner,week,start.minusDays(6),start.plusMonths(1).minusDays(1))!=1) throw conflict();
            }
            return GoalPeriods.read(db,owner,start);
        });
    }

    @DeleteMapping("/{id}")
    public GoalPeriods.Overview remove(@PathVariable UUID id,@RequestParam LocalDate day) {
        UUID owner=TenantContext.require();
        return db.inTenant(owner,sql -> {
            CalendarWriteLock.acquire(sql,owner);
            sql.update("update app.goal_periods set parent=null where owner_id=? and parent=?",owner,id);
            if (sql.update("delete from app.goal_periods where owner_id=? and id=?",owner,id)==0) throw conflict();
            return GoalPeriods.read(db,owner,day);
        });
    }

    private ApiException conflict() {
        return new ApiException(409,"GOAL_CHANGED","目标不可用或已被关联，请重新打开后检查月份和归属。");
    }
}
