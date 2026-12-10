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
import java.util.List;
import java.util.Objects;
import java.util.UUID;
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
    public record CalendarBlock(UUID id, String title, LocalDateTime startsAt, LocalDateTime endsAt, boolean allDay, boolean replaceable) {}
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

    public DayView generate(UUID owner, LocalDate day, String zone, String instruction) {
        return generate(owner, day, zone, instruction, List.of(), null, false, (sql, view) -> view);
    }

    <T> T generate(UUID owner, LocalDate day, String zone, String instruction, List<?> attachments, String approvedProposal, boolean applyNow, BiFunction<JdbcTemplate, DayView, T> finish) {
        LocalDateTime now = requireDay(day, zone);
        var current = get(owner, day, zone);
        var earlier = db.readInTenant(owner, sql -> read(sql, owner, day.minusDays(1)));
        var context = chief.context(owner, now.toLocalDate(), chief.authorizedNotes(owner));
        context.put("targetDay", day);
        context.put("localNow", now.withSecond(0).withNano(0));
        context.put("targetCalendar", current.calendar().stream().filter(event -> !event.replaceable()).toList());
        context.put("replaceableCalendar", current.calendar().stream().filter(CalendarBlock::replaceable).toList());
        context.put("applyNow", applyNow);
        context.put("currentDraft", current.draft());
        context.put("previousDeferred", earlier == null ? List.of() : earlier.contents().deferred());
        context.put("instruction", instruction);
        if (approvedProposal != null) context.put("approvedProposal", approvedProposal);
        if (!attachments.isEmpty()) context.put("attachments", attachments);
        context.put("recentConversation", db.readInTenant(owner, sql -> sql.queryForList("""
                select question, left(answer, 1200) as answer from app.chief_of_staff_turns
                where owner_id=? order by created_at desc, id desc limit 12
                """, owner)).reversed());

        LlmClient model = models.getIfAvailable();
        if (model == null) throw new ApiException(503, "CHIEF_MODEL_UNAVAILABLE", "幕僚长模型暂时不可用");
        Contents contents;
        try {
            String text = model.complete(prompt, mapper.writeValueAsString(context)).text().strip();
            if (text.startsWith("```") && text.endsWith("```") && text.indexOf('\n') > 0) {
                text = text.substring(text.indexOf('\n') + 1, text.length() - 3).strip();
            }
            JsonNode proposed = mapper.readTree(text);
            if (proposed == null || !proposed.isObject()) throw invalid();
            contents = validate(mapper.treeToValue(proposed, Contents.class));
        } catch (ApiException | JsonProcessingException failure) {
            throw new ApiException(502, "CHIEF_PLAN_INVALID_OUTPUT", "这次生成的时间表格式有误，请重新生成。");
        } catch (LlmUnavailableException failure) {
            throw new ApiException(503, "CHIEF_PLAN_UNAVAILABLE", "幕僚长暂时无法生成规划，请稍后重试。");
        }
        return save(owner, day, zone, current.draft() == null ? null : current.draft().revision(), contents, true, applyNow ? current : null, finish);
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
        var fixed = events.stream().filter(event -> !event.allDay() && !event.replaceable()).toList();
        LocalDateTime previousEnd = null;
        for (Block block : contents.blocks()) {
            LocalDateTime start = day.atTime(LocalTime.parse(block.start()));
            LocalDateTime end = day.atTime(LocalTime.parse(block.end()));
            if (start.isBefore(now) || (previousEnd != null && start.isBefore(previousEnd))) {
                throw new ApiException(409, "CHIEF_PLAN_TIME_CONFLICT", "「" + block.title() + "」的时间已过或与本版安排重叠，日程没有更改。");
            }
            for (CalendarBlock event : fixed) {
                if (event.startsAt().isBefore(end) && event.endsAt().isAfter(start)) {
                    throw new ApiException(409, "CHIEF_PLAN_TIME_CONFLICT",
                            "「" + block.title() + "」与已有日程「" + event.title() + "」冲突，日程没有更改。");
                }
            }
            previousEnd = end;
        }

        for (CalendarBlock event : events) {
            if (event.replaceable()) {
                sql.update("delete from app.workspace_events where id=? and owner_id=?", event.id(), owner);
            }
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

    private List<CalendarBlock> calendar(JdbcTemplate sql, UUID owner, LocalDate day, LocalDateTime now) {
        return sql.query("""
                select id, title, starts_at, ends_at, all_day,
                    coalesce(chief_plan_day = ? and starts_at >= ?, false) as replaceable
                from app.workspace_events
                where owner_id=? and starts_at < ? and ends_at > ? order by starts_at, id
                """, (rs, i) -> new CalendarBlock(rs.getObject("id", UUID.class), rs.getString("title"),
                        rs.getObject("starts_at", LocalDateTime.class), rs.getObject("ends_at", LocalDateTime.class),
                        rs.getBoolean("all_day"), rs.getBoolean("replaceable")),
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
        LocalDateTime now;
        try {
            now = LocalDateTime.now(clock.withZone(ZoneId.of(zone == null ? "UTC" : zone)));
        } catch (DateTimeException failure) {
            throw new ApiException(400, "CHIEF_PLAN_ZONE", "无法识别当前时区");
        }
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

    private static Contents validate(Contents contents) {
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
