package com.notesagent.api;

import com.notesagent.chat.WeeklyGoals;
import com.notesagent.tenant.CalendarWriteLock;
import com.notesagent.tenant.TenantAwareJdbc;
import com.notesagent.tenant.TenantContext;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.Set;
import java.util.UUID;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/workspace/weekly-goals")
public class WeeklyGoalController {
    private final TenantAwareJdbc db;
    public WeeklyGoalController(TenantAwareJdbc db) { this.db=db; }

    public record Input(@NotBlank @Size(max=120) String title, @Min(1) @Max(10080) Integer budget,
                        boolean completed, @NotNull @Size(max=100) Set<@NotNull UUID> taskIds) {}

    @GetMapping
    public WeeklyGoals.Week read(@RequestParam LocalDate day) {
        return WeeklyGoals.read(db,TenantContext.require(),day);
    }

    @PostMapping
    public WeeklyGoals.Week create(@RequestParam LocalDate day,@Valid @RequestBody Input input) {
        return save(day,null,input);
    }

    @PutMapping("/{id}")
    public WeeklyGoals.Week update(@RequestParam LocalDate day,@PathVariable UUID id,@Valid @RequestBody Input input) {
        return save(day,id,input);
    }

    private WeeklyGoals.Week save(LocalDate day, UUID existing, Input input) {
        UUID owner=TenantContext.require(), id=existing==null?UUID.randomUUID():existing;
        var start=day.with(DayOfWeek.MONDAY);
        return db.inTenant(owner,sql -> {
            CalendarWriteLock.acquire(sql,owner);
            if (existing==null) {
                sql.update("""
                    insert into app.weekly_goals(owner_id,week_start,id,title,budget,completed) values(?,?,?,?,?,?)
                    """,owner,start,id,input.title().strip(),input.budget(),input.completed());
            } else {
                if (sql.update("""
                    update app.weekly_goals set title=?,budget=?,completed=? where owner_id=? and week_start=? and id=?
                    """,input.title().strip(),input.budget(),input.completed(),owner,start,id)==0) throw missing();
                sql.update("delete from app.weekly_goal_tasks where owner_id=? and week_start=? and goal_id=?",owner,start,id);
            }
            for (var task:input.taskIds()) {
                if (sql.update("""
                    insert into app.weekly_goal_tasks(owner_id,week_start,goal_id,task_id)
                    select owner_id,?,?,id from app.workspace_tasks where id=? and owner_id=? on conflict do nothing
                    """,start,id,task,owner)==0)
                    throw new ApiException(409,"TASK_UNAVAILABLE","关联任务不可用，或已属于本周另一个目标。");
            }
            return WeeklyGoals.read(db,owner,start);
        });
    }

    @DeleteMapping("/{id}")
    public WeeklyGoals.Week remove(@RequestParam LocalDate day,@PathVariable UUID id) {
        UUID owner=TenantContext.require();
        return db.inTenant(owner,sql -> {
            CalendarWriteLock.acquire(sql,owner);
            if (sql.update("delete from app.weekly_goals where owner_id=? and week_start=? and id=?",
                    owner,day.with(DayOfWeek.MONDAY),id)==0) throw missing();
            return WeeklyGoals.read(db,owner,day);
        });
    }

    private ApiException missing() { return new ApiException(404,"GOAL_MISSING","该周目标已不存在"); }
}
