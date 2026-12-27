package com.notesagent.chat;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.notesagent.agent.llm.LlmClient;
import com.notesagent.agent.llm.LlmUnavailableException;
import com.notesagent.api.ApiException;
import com.notesagent.tenant.CalendarWriteLock;
import com.notesagent.tenant.TenantAwareJdbc;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
public class ChiefDayPlans {
    private static final DateTimeFormatter MINUTE = DateTimeFormatter.ofPattern("HH:mm");
    private static final String SELECT = """
            select revision, applied, contents::text from app.chief_day_plans where owner_id=? and day=?
            """;

    public record Block(String start, String end, String title, String kind, UUID taskId, String reason) {}
    public record Deferred(String title, String reason) {}
    public record Contents(List<Block> blocks, List<Deferred> deferred) {}
    public record Draft(UUID revision, boolean applied, Contents contents) {}
    public record CalendarBlock(UUID id, String title, LocalDateTime startsAt, LocalDateTime endsAt, boolean allDay, boolean replaceable,
                                String outcome, Integer actualMinutes, UUID feedbackVersion) {}
    public record DayView(Draft draft, List<CalendarBlock> calendar) {}

    private final ChiefOfStaff chief;
    private final TenantAwareJdbc db;
    private final ObjectProvider<LlmClient> models;
    private final ObjectMapper mapper;
    private final String prompt;
    private final Clock clock = Clock.systemUTC();

    public ChiefDayPlans(ChiefOfStaff chief, TenantAwareJdbc db, ObjectProvider<LlmClient> models, ObjectMapper mapper)
            throws IOException {
        this.chief = chief;
        this.db = db;
        this.models = models;
        this.mapper = mapper;
        this.prompt = new ClassPathResource("workspace-chief-day-plan.md").getContentAsString(StandardCharsets.UTF_8);
    }

    public DayView get(UUID owner, LocalDate day, String zone) {
        LocalDateTime now = requireDay(day, zone);
        return db.readInTenant(owner, sql -> new DayView(read(sql, owner, day), calendar(sql, owner, day, now)));
    }

    <T> T confirm(UUID owner, LocalDate day, String zone, UUID revision, Contents contents, boolean apply,
                  BiFunction<JdbcTemplate, DayView, T> finish) {
        var current = get(owner, day, zone);
        return save(owner, day, zone, revision, validate(contents), true, apply ? current : null, finish);
    }

    LocalDateTime localNow(String zone) {
        try {
            return LocalDateTime.now(clock.withZone(ZoneId.of(zone == null ? "UTC" : zone)));
        } catch (DateTimeException failure) {
            throw new ApiException(400, "CHIEF_PLAN_ZONE", "无法识别当前时区");
        }
    }

    public DayView generate(UUID owner, LocalDate day, String zone, String instruction) {
        return generate(owner, day, zone, instruction, List.of(), (label, detail) -> {}, (sql, view) -> view);
    }

    <T> T generate(UUID owner, LocalDate day, String zone, String instruction, List<?> attachments,
                   BiConsumer<String, String> stage, BiFunction<JdbcTemplate, DayView, T> finish) {
        LocalDateTime now = requireDay(day, zone);
        var current = get(owner, day, zone);
        var earlier = db.readInTenant(owner, sql -> read(sql, owner, day.minusDays(1)));
        var context = chief.context(owner, now.toLocalDate(), chief.authorizedNotes(owner),
                instruction == null || instruction.isBlank() ? "日程安排" : instruction, ContextBuilder.Task.PLAN);
        chief.addPlanningMemory(context, owner, now.toLocalDate(), zone);
        chief.addBrief(context, owner, now);
        context.put("targetDay", day);
        context.put("localNow", now.withSecond(0).withNano(0));
        context.put("targetCalendar", current.calendar().stream().filter(event -> !event.replaceable()).toList());
        context.put("replaceableCalendar", current.calendar().stream().filter(CalendarBlock::replaceable).toList());
        context.put("currentDraft", current.draft());
        context.put("previousDeferred", earlier == null ? List.of() : earlier.contents().deferred());
        context.put("instruction", instruction);
        if (!attachments.isEmpty()) context.put("attachments", attachments);
        context.put("recentConversation", db.readInTenant(owner, sql -> sql.queryForList("""
                select question, left(answer, 1200) as answer from app.chief_memory_evidence
                where owner_id=? order by created_at desc, id desc limit 12
                """, owner)).reversed());

        stage.accept("整理时间安排", ChiefOfStaff.contextSummary(context) + "。目标日已有 " + current.calendar().size() + " 项日程。");
        LlmClient model = models.getIfAvailable();
        if (model == null) throw new ApiException(503, "CHIEF_MODEL_UNAVAILABLE", "幕僚长模型暂时不可用");
        Contents contents;
        try {
            String text = model.complete(prompt, mapper.writeValueAsString(context)).text().strip();
            if (text.startsWith("```") && text.endsWith("```") && text.indexOf('\n') > 0) {
                text = text.substring(text.indexOf('\n') + 1, text.length() - 3).strip();
            }
            stage.accept("检查时间表", "核对起止时间、任务关联与留白。");
            JsonNode proposed = mapper.readTree(text);
            if (proposed == null || !proposed.isObject()) throw invalid();
            contents = validate(mapper.treeToValue(proposed, Contents.class));
        } catch (ApiException | JsonProcessingException failure) {
            throw new ApiException(502, "CHIEF_PLAN_INVALID_OUTPUT", "这次生成的时间表格式有误，请重新生成。");
        } catch (LlmUnavailableException failure) {
            throw new ApiException(503, "CHIEF_PLAN_UNAVAILABLE", "幕僚长暂时无法生成规划，请稍后重试。");
        }
        long tasks = contents.blocks().stream().filter(block -> "task".equals(block.kind())).count();
        var tradeoff = contents.deferred().stream().filter(item -> !item.reason().isBlank())
                .map(item -> "暂缓或等待「" + item.title() + "」：" + item.reason()).findFirst()
                .or(() -> contents.blocks().stream().filter(block -> !block.reason().isBlank())
                        .map(block -> block.start() + " " + block.title() + "：" + block.reason()).findFirst());
        tradeoff.ifPresent(reason -> stage.accept("安排依据", reason));
        stage.accept("保存规划草案",
                tasks + " 项安排 · " + (contents.blocks().size() - tasks) + " 段留白 · " + contents.deferred().size() + " 项顺延或等待");
        return save(owner, day, zone, current.draft() == null ? null : current.draft().revision(), contents, true, null, finish);
    }

    public DayView save(UUID owner, LocalDate day, String zone, UUID expected, Contents contents) {
        return save(owner, day, zone, expected, validate(contents), false, null, (sql, view) -> view);
    }

    private <T> T save(UUID owner, LocalDate day, String zone, UUID expected, Contents contents, boolean regenerate,
                       DayView directUpdate, BiFunction<JdbcTemplate, DayView, T> finish) {
        return db.inTenant(owner, sql -> {
            CalendarWriteLock.acquire(sql, owner);
            LocalDateTime now = requireDay(day, zone);
            Draft current = read(sql, owner, day);
            if (!Objects.equals(expected, current == null ? null : current.revision())
                    || (current != null && current.applied() && !regenerate)) throw outdated();
            boolean applied = directUpdate != null;
            if (applied) {
                var events = calendar(sql, owner, day, now);
                if (!Objects.equals(current, directUpdate.draft()) || !Objects.equals(events, directUpdate.calendar())) {
                    throw outdated();
                }
                replaceSchedule(sql, owner, day, now, contents, events);
            }
            UUID revision = UUID.randomUUID();
            sql.update("""
                    insert into app.chief_day_plans(owner_id, day, revision, contents, applied) values (?, ?, ?, cast(? as jsonb), ?)
                    on conflict (owner_id, day) do update set revision=excluded.revision, contents=excluded.contents, applied=excluded.applied
                    """, owner, day, revision, encode(contents), applied);
            return finish.apply(sql, new DayView(new Draft(revision, applied, contents), calendar(sql, owner, day, now)));
        });
    }

    public DayView apply(UUID owner, LocalDate day, String zone, UUID expected) {
        return db.inTenant(owner, sql -> {
            CalendarWriteLock.acquire(sql, owner);
            LocalDateTime now = requireDay(day, zone);
            Draft draft = read(sql, owner, day);
            if (draft == null || !draft.revision().equals(expected)) throw outdated();
            var events = calendar(sql, owner, day, now);
            if (draft.applied()) return new DayView(draft, events);

            replaceSchedule(sql, owner, day, now, draft.contents(), events);
            sql.update("update app.chief_day_plans set applied=true where owner_id=? and day=?", owner, day);
            return new DayView(new Draft(draft.revision(), true, draft.contents()), calendar(sql, owner, day, now));
        });
    }

    private void replaceSchedule(JdbcTemplate sql, UUID owner, LocalDate day, LocalDateTime now, Contents contents,
                                 List<CalendarBlock> events) {
        if (contents.blocks().stream().noneMatch(block -> "task".equals(block.kind()))) {
            throw new ApiException(400, "CHIEF_PLAN_EMPTY", "规划没有可写入日历的任务，日程没有更改。");
        }
        var overlaps = new HashMap<UUID, LocalDateTime>();
        LocalDateTime previousEnd = null;
        for (Block block : contents.blocks()) {
            LocalDateTime start = day.atTime(LocalTime.parse(block.start()));
            LocalDateTime end = day.atTime(LocalTime.parse(block.end()));
            if (start.isBefore(now) || (previousEnd != null && start.isBefore(previousEnd))) {
                throw new ApiException(409, "CHIEF_PLAN_TIME_CONFLICT", "「" + block.title() + "」的时间已过或与本版安排重叠，日程没有更改。");
            }
            for (CalendarBlock event : events) {
                if (!event.allDay() && event.startsAt().isBefore(end) && event.endsAt().isAfter(start)) {
                    overlaps.putIfAbsent(event.id(), start);
                }
            }
            previousEnd = end;
        }

        for (CalendarBlock event : events) {
            LocalDateTime cutoff = overlaps.get(event.id());
            if (event.allDay() || (!event.replaceable() && cutoff == null)) continue;

            removeEvent(sql, owner, day, now, event, cutoff);
        }
        for (Block block : contents.blocks()) {
            if (!"task".equals(block.kind())) continue;
            if (block.taskId() != null && sql.queryForList("""
                    select id from app.workspace_tasks where id=? and owner_id=? and status <> 'done' for update
                    """, UUID.class, block.taskId(), owner).isEmpty()) {
                throw new ApiException(409, "CHIEF_PLAN_TASK_CHANGED", "「" + block.title() + "」关联的待办已完成或不可用，日程没有更改。");
            }
            sql.update("""
                    insert into app.workspace_events(id, owner_id, task_id, title, description, starts_at, ends_at, all_day, chief_plan_day)
                    values (?, ?, ?, ?, ?, ?, ?, false, ?)
                    """, UUID.randomUUID(), owner, block.taskId(), block.title(), block.reason(),
                    day.atTime(LocalTime.parse(block.start())), day.atTime(LocalTime.parse(block.end())), day);
        }
    }

    private void removeEvent(JdbcTemplate sql, UUID owner, LocalDate day, LocalDateTime now,
                             CalendarBlock event, LocalDateTime cutoff) {
        // Keep history and portions outside the confirmed day.
        LocalDateTime midnight = day.plusDays(1).atStartOfDay();
        if (event.endsAt().isAfter(midnight)) {
            sql.update("""
                    insert into app.workspace_events(id, owner_id, task_id, title, description, starts_at, ends_at, all_day)
                    select ?, owner_id, task_id, title, description, ?, ends_at, false
                    from app.workspace_events where id=? and owner_id=?
                    """, UUID.randomUUID(), midnight, event.id(), owner);
        }
        if (cutoff != null && (event.startsAt().isBefore(now) || event.startsAt().toLocalDate().isBefore(day))) {
            sql.update("update app.workspace_events set ends_at=? where id=? and owner_id=?", cutoff, event.id(), owner);
        } else {
            sql.update("delete from app.workspace_events where id=? and owner_id=?", event.id(), owner);
        }
    }

    <T> T applyPatch(UUID owner, LocalDate day, String zone, SchedulePatch patch,
                     BiFunction<JdbcTemplate, DayView, T> finish) {
        return db.inTenant(owner, sql -> {
            CalendarWriteLock.acquire(sql, owner);
            var now = requireDay(day, zone);
            var events = calendar(sql, owner, day, now);
            try {
                if (!patch.equals(SchedulePatch.preview(day, now, patch.changes(), events))) throw new IllegalArgumentException();
            } catch (IllegalArgumentException failure) {
                throw new ApiException(409, "CHIEF_PATCH_CHANGED", "原日程、冲突范围或可用时间已变化，请重新确认调整方案。");
            }
            for (var event : patch.conflicts()) {
                removeEvent(sql, owner, day, now, event, SchedulePatch.cutoff(day, patch.changes(), event));
            }
            for (var edit : patch.changes()) {
                if ("cancel".equals(edit.action())) {
                    sql.update("delete from app.workspace_events where owner_id=? and id=?", owner, edit.eventId());
                    continue;
                }
                var start = day.atTime(LocalTime.parse(edit.start()));
                var end = day.atTime(LocalTime.parse(edit.end()));
                if ("move".equals(edit.action())) {
                    sql.update("update app.workspace_events set starts_at=?, ends_at=? where owner_id=? and id=?",
                            start, end, owner, edit.eventId());
                } else {
                    sql.update("""
                            insert into app.workspace_events(id,owner_id,title,starts_at,ends_at,all_day,chief_plan_day)
                            values (?,?,?,?,?,false,?)
                            """, UUID.randomUUID(), owner, edit.title(), start, end, day);
                }
            }
            var draft = read(sql, owner, day);
            if (draft != null && draft.applied()) {
                // Refresh the applied summary from real events. Keep independently edited drafts intact.
                var blocks = sql.query("""
                        select starts_at, ends_at, title, task_id, description from app.workspace_events
                        where owner_id=? and chief_plan_day=? order by starts_at
                        """, (rs, i) -> new Block(rs.getObject(1, LocalDateTime.class).format(MINUTE),
                        rs.getObject(2, LocalDateTime.class).format(MINUTE), rs.getString(3), "task",
                        rs.getObject(4, UUID.class), rs.getString(5)), owner, day);
                var after = calendar(sql, owner, day, now);
                for (Block block : draft.contents().blocks()) {
                    if (!"buffer".equals(block.kind())) continue;
                    var start = day.atTime(LocalTime.parse(block.start()));
                    var end = day.atTime(LocalTime.parse(block.end()));
                    if (after.stream().noneMatch(e -> !e.allDay() && e.startsAt().isBefore(end) && e.endsAt().isAfter(start))) {
                        blocks.add(block);
                    }
                }
                blocks.sort(Comparator.comparing(Block::start));
                var contents = new Contents(blocks, draft.contents().deferred());
                sql.update("update app.chief_day_plans set revision=?,contents=cast(? as jsonb) where owner_id=? and day=?",
                        UUID.randomUUID(), encode(contents), owner, day);
            }
            return finish.apply(sql, new DayView(read(sql, owner, day), calendar(sql, owner, day, now)));
        });
    }

    private List<CalendarBlock> calendar(JdbcTemplate sql, UUID owner, LocalDate day, LocalDateTime now) {
        return sql.query("""
                select id, title, starts_at, ends_at, all_day, outcome, actual_minutes, feedback_version,
                    coalesce(chief_plan_day = ? and starts_at >= ?, false) as replaceable
                from app.workspace_events
                where owner_id=? and starts_at < ? and ends_at > ? order by starts_at, id
                """, (rs, i) -> new CalendarBlock(rs.getObject("id", UUID.class), rs.getString("title"),
                        rs.getObject("starts_at", LocalDateTime.class), rs.getObject("ends_at", LocalDateTime.class),
                        rs.getBoolean("all_day"), rs.getBoolean("replaceable"), rs.getString("outcome"),
                        rs.getObject("actual_minutes", Integer.class), rs.getObject("feedback_version", UUID.class)),
                day, now, owner, day.plusDays(1).atStartOfDay(), day.atStartOfDay());
    }

    private Draft read(JdbcTemplate sql, UUID owner, LocalDate day) {
        return sql.query(SELECT, (rs, i) -> {
            try {
                return new Draft(rs.getObject("revision", UUID.class), rs.getBoolean("applied"),
                        mapper.readValue(rs.getString(3), Contents.class));
            } catch (JsonProcessingException failure) {
                throw new IllegalStateException("Cannot read saved day plan", failure);
            }
        }, owner, day).stream().findFirst().orElse(null);
    }

    private LocalDateTime requireDay(LocalDate day, String zone) {
        LocalDateTime now = localNow(zone);
        if (!day.equals(now.toLocalDate()) && !day.equals(now.toLocalDate().plusDays(1))) {
            throw new ApiException(400, "CHIEF_PLAN_DAY", "请选择今天或明天");
        }
        return now;
    }

    private String encode(Contents contents) {
        try {
            return mapper.writeValueAsString(contents);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Cannot serialize day plan", failure);
        }
    }

    static Contents validate(Contents contents) {
        if (contents == null || contents.blocks() == null || contents.deferred() == null
                || contents.blocks().size() > 12 || contents.deferred().size() > 12) throw invalid();
        var blocks = contents.blocks().stream().map(block -> {
            if (block == null || !("task".equals(block.kind()) || "buffer".equals(block.kind()))) throw invalid();
            LocalTime start = parseTime(block.start());
            LocalTime end = parseTime(block.end());
            if (!end.isAfter(start)) throw invalid();
            return new Block(start.format(MINUTE), end.format(MINUTE), clean(block.title(), 200, false), block.kind(),
                    "buffer".equals(block.kind()) ? null : block.taskId(), clean(block.reason(), 500, true));
        }).sorted(Comparator.comparing(Block::start)).toList();
        var deferred = contents.deferred().stream().map(item -> {
            if (item == null) throw invalid();
            return new Deferred(clean(item.title(), 200, false), clean(item.reason(), 500, true));
        }).toList();
        return new Contents(blocks, deferred);
    }

    private static LocalTime parseTime(String value) {
        if (value == null || !value.matches("\\d{2}:\\d{2}")) throw invalid();
        try {
            return LocalTime.parse(value);
        } catch (DateTimeException failure) {
            throw invalid();
        }
    }

    private static String clean(String value, int max, boolean optional) {
        String result = value == null ? "" : value.strip();
        if ((!optional && result.isEmpty()) || result.length() > max || result.indexOf(0) >= 0) throw invalid();
        return result;
    }

    private static ApiException outdated() {
        return new ApiException(409, "CHIEF_PLAN_CHANGED", "草案已经更新，请重新载入后再操作。");
    }

    private static ApiException invalid() {
        return new ApiException(400, "CHIEF_PLAN_INVALID", "请检查每项安排的标题和起止时间。");
    }
}
