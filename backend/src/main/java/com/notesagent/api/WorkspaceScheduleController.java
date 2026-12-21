package com.notesagent.api;

import com.notesagent.tenant.CalendarWriteLock;
import com.notesagent.tenant.TenantAwareJdbc;
import com.notesagent.tenant.TenantContext;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/workspace")
public class WorkspaceScheduleController {
    private static final String STATUS = "todo|doing|done";
    private static final RowMapper<Task> TASK = (row, index) -> new Task(
            row.getObject("id", UUID.class), row.getString("title"), row.getString("description"),
            row.getString("status"), row.getObject("due_on", LocalDate.class),
            row.getObject("estimated_minutes", Integer.class), row.getBoolean("scheduled"));
    private static final RowMapper<Event> EVENT = (row, index) -> new Event(
            row.getObject("id", UUID.class), row.getObject("task_id", UUID.class),
            row.getString("title"), row.getString("description"), row.getObject("starts_at", LocalDateTime.class),
            row.getObject("ends_at", LocalDateTime.class), row.getBoolean("all_day"), row.getString("outcome"),
            row.getObject("actual_minutes", Integer.class), row.getObject("feedback_version", UUID.class));

    public record Task(UUID id, String title, String description, String status, LocalDate dueOn,
                       Integer estimatedMinutes, boolean scheduled) {}
    public record TaskInput(@NotBlank @Size(max = 200) String title, @Size(max = 2000) String description,
                            @Pattern(regexp = STATUS) String status, LocalDate dueOn,
                            @Positive Integer estimatedMinutes) {}
    public record StatusInput(@NotNull @Pattern(regexp = STATUS) String status) {}
    public record Event(UUID id, UUID taskId, String title, String description,
                        LocalDateTime startsAt, LocalDateTime endsAt, boolean allDay, String outcome,
                        Integer actualMinutes, UUID feedbackVersion) {}
    public record EventInput(UUID taskId, @NotBlank @Size(max = 200) String title,
                             @Size(max = 2000) String description, @NotNull LocalDateTime startsAt,
                             @NotNull LocalDateTime endsAt, boolean allDay) {}

    private final TenantAwareJdbc db;

    public WorkspaceScheduleController(TenantAwareJdbc db) {
        this.db = db;
    }

    @GetMapping("/tasks")
    public List<Task> tasks() {
        UUID owner = TenantContext.require();
        return db.inTenant(owner, sql -> sql.query("""
                select t.*, exists (select 1 from app.workspace_events e
                    where e.task_id = t.id and e.owner_id = t.owner_id) as scheduled
                from app.workspace_tasks t where t.owner_id = ? order by t.due_on asc nulls last, t.created_at desc, t.id
                """, TASK, owner));
    }

    @PostMapping("/tasks")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void createTask(@Valid @RequestBody TaskInput input) {
        UUID owner = TenantContext.require();
        db.inTenant(owner, sql -> sql.update("""
                insert into app.workspace_tasks(id, owner_id, title, description, status, due_on, estimated_minutes)
                values (?, ?, ?, ?, ?, ?, ?)
                """, UUID.randomUUID(), owner, input.title().strip(), description(input.description()),
                input.status() == null ? "todo" : input.status(), input.dueOn(), input.estimatedMinutes()));
    }

    @PutMapping("/tasks/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void updateTask(@PathVariable UUID id, @Valid @RequestBody TaskInput input) {
        UUID owner = TenantContext.require();
        requireChange(db.inTenant(owner, sql -> sql.update("""
                update app.workspace_tasks set title=?, description=?, status=coalesce(?, status), due_on=?, estimated_minutes=?
                where id=? and owner_id=?
                """, input.title().strip(), description(input.description()), input.status(), input.dueOn(),
                input.estimatedMinutes(), id, owner)));
    }

    @PatchMapping("/tasks/{id}/status")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void taskStatus(@PathVariable UUID id, @Valid @RequestBody StatusInput input) {
        UUID owner = TenantContext.require();
        requireChange(db.inTenant(owner, sql -> sql.update(
                "update app.workspace_tasks set status=? where id=? and owner_id=?", input.status(), id, owner)));
    }

    @DeleteMapping("/tasks/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteTask(@PathVariable UUID id) {
        UUID owner = TenantContext.require();
        requireChange(db.inTenant(owner, sql -> sql.update(
                "delete from app.workspace_tasks where id=? and owner_id=?", id, owner)));
    }

    @GetMapping("/events")
    public List<Event> events(@RequestParam LocalDate from, @RequestParam LocalDate to) {
        if (!to.isAfter(from) || to.isAfter(from.plusDays(62))) {
            throw new ApiException(400, "INVALID_DATE_RANGE", "请选择有效的日历日期范围");
        }
        UUID owner = TenantContext.require();
        return db.inTenant(owner, sql -> sql.query("""
                select * from app.workspace_events where owner_id=? and starts_at < ? and ends_at > ?
                order by starts_at, id
                """, EVENT, owner, to.atStartOfDay(), from.atStartOfDay()));
    }

    @PostMapping("/events")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void createEvent(@Valid @RequestBody EventInput input) {
        saveEvent(null, input);
    }

    @PutMapping("/events/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void updateEvent(@PathVariable UUID id, @Valid @RequestBody EventInput input) {
        saveEvent(id, input);
    }

    private void saveEvent(UUID id, EventInput input) {
        if (!input.endsAt().isAfter(input.startsAt()) || input.allDay()
                && (!input.startsAt().toLocalTime().equals(java.time.LocalTime.MIDNIGHT)
                    || !input.endsAt().toLocalTime().equals(java.time.LocalTime.MIDNIGHT))) {
            throw new ApiException(400, "INVALID_EVENT_TIME", "结束时间必须晚于开始时间，全天日程按日期保存");
        }
        UUID owner = TenantContext.require();
        int changed = db.inTenant(owner, sql -> {
            CalendarWriteLock.acquire(sql, owner);
            if (input.taskId() != null && sql.queryForList("""
                    select id from app.workspace_tasks where id=? and owner_id=? for key share
                    """, UUID.class, input.taskId(), owner).isEmpty()) return 0;
            if (id == null) {
                return sql.update("""
                        insert into app.workspace_events(task_id, title, description, starts_at, ends_at, all_day, id, owner_id)
                        values (?, ?, ?, ?, ?, ?, ?, ?)
                        """, input.taskId(), input.title().strip(), description(input.description()), input.startsAt(),
                        input.endsAt(), input.allDay(), UUID.randomUUID(), owner);
            }
            return sql.update("""
                    update app.workspace_events set task_id=?, title=?, description=?, starts_at=?, ends_at=?, all_day=?, chief_plan_day=null
                    where id=? and owner_id=?
                    """, input.taskId(), input.title().strip(), description(input.description()), input.startsAt(),
                    input.endsAt(), input.allDay(), id, owner);
        });
        requireChange(changed);
    }

    @DeleteMapping("/events/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteEvent(@PathVariable UUID id) {
        UUID owner = TenantContext.require();
        requireChange(db.inTenant(owner, sql -> {
            CalendarWriteLock.acquire(sql, owner);
            return sql.update("delete from app.workspace_events where id=? and owner_id=?", id, owner);
        }));
    }

    private static String description(String value) {
        return value == null ? "" : value.strip();
    }

    private static void requireChange(int changed) {
        if (changed == 0) throw new ApiException(404, "WORKSPACE_ITEM_NOT_FOUND", "找不到该任务或日程");
    }
}
