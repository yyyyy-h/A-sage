package com.notesagent.api;

import com.notesagent.chat.PlanningReview;
import com.notesagent.chat.DailyReviewWorker;
import com.notesagent.tenant.CalendarWriteLock;
import com.notesagent.tenant.TenantAwareJdbc;
import com.notesagent.tenant.TenantContext;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/workspace/planning-review")
public class PlanningReviewController {
    private final TenantAwareJdbc db;
    private final DailyReviewWorker worker;
    public PlanningReviewController(TenantAwareJdbc db, DailyReviewWorker worker) {
        this.db = db;
        this.worker = worker;
    }

    @PostMapping("/daily/{day}")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public void request(@PathVariable LocalDate day) {
        if (!worker.request(TenantContext.require(),day))
            throw new ApiException(409,"REVIEW_CHANGED","没有可启动的复盘，请重新查看当天记录。");
    }

    public record Mark(@NotNull UUID id, @NotNull UUID version,
            @Pattern(regexp="done|missed|postponed") String outcome,
            @Min(1) @Max(1440) Integer actualMinutes) {}
    public record Batch(@NotNull @Size(max=500) List<@NotNull @Valid Mark> marks, @Size(max=80) String zone, LocalDate day, @Size(max=2000) String reflection) {}
    public record Setting(@NotNull @Pattern(regexp="energy:[0-9]{4}-[0-9]{2}-[0-9]{2}|rule:[a-f0-9-]{36}|mute:[a-f0-9]{32}") String key,
                          @NotNull @Size(max=180) String value) {}

    @GetMapping
    public PlanningReview.Report get(@RequestParam LocalDate day) {
        return PlanningReview.load(db, TenantContext.require(), day);
    }

    @PutMapping
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void save(@Valid @RequestBody Batch batch) {
        UUID owner = TenantContext.require();
        db.inTenant(owner, sql -> {
            CalendarWriteLock.acquire(sql, owner);
            if (batch.zone()!=null && java.time.ZoneId.getAvailableZoneIds().contains(batch.zone())) {
                sql.queryForObject("select set_config('app.review_zone',name,true) from pg_timezone_names where name=?",
                        String.class,batch.zone());
            }
            for (Mark mark : batch.marks()) {
                if (mark.actualMinutes()!=null && !"done".equals(mark.outcome()))
                    throw new ApiException(400,"INVALID_DURATION","仅已完成日程可记录实际耗时");
                if (sql.update("""
                    update app.workspace_events set outcome=?, actual_minutes=?
                    where owner_id=? and id=? and feedback_version=?
                    """, mark.outcome(), mark.actualMinutes(), owner, mark.id(), mark.version()) != 1)
                    throw new ApiException(409,"STALE_EVENT","日程已有变化，请重新打开回顾后再保存。");
            }
            if (batch.reflection()!=null) {
                if (batch.day()==null) throw new ApiException(400,"DAY_REQUIRED","请选择日期");
                var day=batch.day();
                String note=batch.reflection().strip();
                sql.update("""
                    insert into app.daily_reviews(owner_id,day,due,reflection)
                    values(?,?,greatest(now()+interval '5 minutes',((?::date+1)+time '00:10') at time zone
                      coalesce(nullif(current_setting('app.review_zone',true),''),'Asia/Shanghai')),?)
                    on conflict(owner_id,day) do update set reflection=excluded.reflection,due=excluded.due,
                      attempts=0,lease=null,result=null,evidence=null,question=null,question_id=null,dismissed=false
                    """,owner,day,day,note);
                if (note.isEmpty()) sql.update("""
                    delete from app.daily_reviews where owner_id=? and day=? and not exists(
                      select 1 from app.workspace_events where owner_id=? and starts_at>=? and starts_at<? and outcome is not null)
                    """,owner,day,owner,day.atStartOfDay(),day.plusDays(1).atStartOfDay());
            } else if (batch.marks().isEmpty()) throw new ApiException(400,"EMPTY","没有回顾内容");
            return null;
        });
    }

    @DeleteMapping("/questions/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void clearQuestion(@PathVariable UUID id) {
        UUID owner=TenantContext.require();
        db.inTenant(owner,sql -> sql.update("update app.daily_reviews set question_id=null,question=null where owner_id=? and question_id=?",owner,id));
    }

    @DeleteMapping("/daily/{day}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void dismiss(@PathVariable LocalDate day) {
        UUID owner = TenantContext.require();
        db.inTenant(owner, sql -> sql.update("""
            update app.daily_reviews set dismissed=true,question_id=null,question=null,lease=null,result=null,evidence=null
            where owner_id=? and day=?
            """,owner,day));
    }

    @PutMapping("/setting")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void setting(@Valid @RequestBody Setting setting) {
        UUID owner = TenantContext.require();
        String value = setting.value().strip();
        if (setting.key().startsWith("energy:") && !value.matches("充沛|一般|疲惫|需要休息|"))
            throw new ApiException(400,"INVALID_ENERGY","请选择有效状态");
        db.inTenant(owner, sql -> {
            if (value.isEmpty()) sql.update("delete from app.planning_settings where owner_id=? and key=?", owner, setting.key());
            else sql.update("""
                insert into app.planning_settings values(?,?,?)
                on conflict(owner_id,key) do update set value=excluded.value
                """, owner, setting.key(), value);
            return null;
        });
    }
}
