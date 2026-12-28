package com.notesagent.chat;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.notesagent.agent.llm.LlmClient;
import com.notesagent.agent.llm.LlmUnavailableException;
import com.notesagent.api.ApiException;
import com.notesagent.tenant.TenantAwareJdbc;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;

@Service
public class ChiefOfStaff {
    static final String NOTE_ACCESS = """
            n.deleted_at is null and n.status = 'active'
                and coalesce(n.personal_context, b.use_for_personal_context, false)
            """;
    private static final String SOURCED = """
            from app.workspace_task_suggestions s join app.notes n on n.id = s.source_note_id and n.owner_id = s.owner_id
            left join app.notebooks b on b.id = n.notebook_id and b.owner_id = n.owner_id
            where s.owner_id = ? and s.state = 'pending' and strpos(n.body, s.evidence) > 0 and
            """ + NOTE_ACCESS;
    private static final RowMapper<Suggestion> SUGGESTION = (row, index) -> new Suggestion(
            row.getObject("id", UUID.class), row.getString("title"), row.getString("reason"),
            row.getObject("source_note_id", UUID.class), row.getString("note_title"), row.getString("evidence"));

    public record Suggestion(UUID id, String title, String reason, UUID noteId, String noteTitle, String evidence) {}
    public record Analysis(int added, boolean hasNotes) {}

    private final TenantAwareJdbc db;
    private final ObjectProvider<LlmClient> models;
    private final ObjectMapper mapper;
    private final UserMemory memory;
    private final DailyBrief briefs;
    private final String prompt;

    public ChiefOfStaff(TenantAwareJdbc db, ObjectProvider<LlmClient> models, ObjectMapper mapper, UserMemory memory, DailyBrief briefs)
            throws IOException {
        this.db = db;
        this.models = models;
        this.mapper = mapper;
        this.memory = memory;
        this.briefs = briefs;
        this.prompt = new ClassPathResource("workspace-chief-of-staff.md").getContentAsString(StandardCharsets.UTF_8);
    }

    public List<Suggestion> pending(UUID owner) {
        return db.readInTenant(owner, sql -> sql.query(
                "select s.*, n.title as note_title " + SOURCED + " order by s.created_at, s.id", SUGGESTION, owner));
    }

    public Analysis analyze(UUID owner, LocalDate today) {
        var notes = authorizedNotes(owner);
        if (notes.isEmpty()) return new Analysis(0, false);
        var input = context(owner, today, notes);
        input.put("previousSuggestions", db.readInTenant(owner, sql -> sql.queryForList("""
                select s.title, s.state from app.workspace_task_suggestions s
                join app.notes n on n.id = s.source_note_id and n.owner_id = s.owner_id
                left join app.notebooks b on b.id = n.notebook_id and b.owner_id = n.owner_id
                where s.owner_id = ? and
                """ + NOTE_ACCESS + " order by s.created_at desc limit 40", owner)));

        LlmClient model = models.getIfAvailable();
        if (model == null) throw new ApiException(503, "CHIEF_MODEL_UNAVAILABLE", "幕僚长模型暂时不可用");
        JsonNode proposed;
        try {
            String response = model.complete(prompt, mapper.writeValueAsString(input)).text().strip();
            if (response.startsWith("```") && response.endsWith("```") && response.indexOf('\n') > 0) {
                response = response.substring(response.indexOf('\n') + 1, response.length() - 3).strip();
            }
            proposed = mapper.readTree(response);
        } catch (JsonProcessingException | LlmUnavailableException error) {
            throw new ApiException(503, "CHIEF_ANALYSIS_FAILED", "幕僚长暂时无法完成分析，请稍后重试");
        }
        if (proposed == null || !proposed.isArray()) {
            throw new ApiException(502, "CHIEF_INVALID_RESULT", "幕僚长没有返回有效的候选清单，请重试");
        }
        var sources = new HashMap<String, String>();
        notes.forEach(note -> sources.put(note.get("id").toString(), (String) note.get("body")));
        int added = db.inTenant(owner, sql -> {
            var known = new HashSet<String>();
            sql.queryForList("select title from app.workspace_tasks where owner_id = ?", String.class, owner)
                    .forEach(title -> known.add(titleKey(title)));
            int saved = 0;
            for (JsonNode item : proposed) {
                if (saved >= 5) break;
                String title = field(item, "title", 200);
                String reason = field(item, "reason", 500);
                String evidence = field(item, "evidence", 240);
                String noteId = field(item, "noteId", 36);
                String body = sources.get(noteId);
                String normalized = titleKey(title);
                if (normalized.isEmpty() || normalized.length() > 200 || reason.isEmpty() || evidence.isEmpty() || body == null
                        || !body.contains(evidence) || !known.add(normalized)) continue;
                saved += sql.update("""
                        insert into app.workspace_task_suggestions
                            (id, owner_id, source_note_id, title, title_key, reason, evidence)
                        select ?, n.owner_id, n.id, ?, ?, ?, ?
                        from app.notes n left join app.notebooks b on b.id = n.notebook_id and b.owner_id = n.owner_id
                        where n.owner_id = ? and n.id = ? and strpos(n.body, ?) > 0 and
                        """ + NOTE_ACCESS + " on conflict (owner_id, title_key) do nothing",
                        UUID.randomUUID(), title, normalized, reason, evidence, owner, UUID.fromString(noteId), evidence);
            }
            return saved;
        });
        return new Analysis(added, true);
    }

    List<Map<String, Object>> authorizedNotes(UUID owner) {
        return db.readInTenant(owner, sql -> sql.queryForList("""
                select n.id, n.title, left(n.body, 3000) as body, n.updated_at
                from app.notes n left join app.notebooks b on b.id = n.notebook_id and b.owner_id = n.owner_id
                where n.owner_id = ? and
                """ + NOTE_ACCESS + " order by n.updated_at desc, n.id limit 12", owner));
    }

    MemoryPolicy.Selection chatSelection(String question, String previous, boolean plan, boolean review) {
        if (plan || review) return new MemoryPolicy.Selection(
                plan ? ContextBuilder.Task.PLAN : ContextBuilder.Task.REVIEW, question, null);
        return memory.select(question, previous);
    }

    Map<String, Object> context(UUID owner, LocalDate today, List<Map<String, Object>> notes) {
        return context(owner, today, notes, "");
    }

    Map<String, Object> context(UUID owner, LocalDate today, List<Map<String, Object>> notes, String question) {
        return context(owner, today, notes, memory.select(question, ""));
    }

    Map<String, Object> context(UUID owner, LocalDate today, List<Map<String, Object>> notes,
                                String question, ContextBuilder.Task task) {
        return context(owner, today, notes, new MemoryPolicy.Selection(task, question, null));
    }

    Map<String, Object> context(UUID owner, LocalDate today, List<Map<String, Object>> notes,
                                MemoryPolicy.Selection selection) {
        var context = db.readInTenant(owner, sql -> Map.of(
                "tasks", sql.queryForList("""
                        select id, title, left(description,500) description, status, due_on, estimated_minutes from app.workspace_tasks where owner_id = ?
                        order by (status = 'done'), due_on nulls last, created_at desc,id limit 60
                        """, owner),
                "calendar", sql.queryForList("""
                        select title, starts_at, ends_at, all_day from app.workspace_events
                        where owner_id = ? and ends_at > ? and starts_at < ? order by starts_at,id limit 40
                        """, owner, today.atStartOfDay(), today.plusDays(14).atStartOfDay())));
        var input = new HashMap<String, Object>(context);
        input.put("today", today);
        input.put("notes", notes);
        memory.selected(owner, today, ContextBuilder.Audience.CHIEF, selection)
                .forChief(input);
        return input;
    }

    void addPlanningMemory(Map<String, Object> context, UUID owner, LocalDate today, String zone) {
        var localZone = java.time.ZoneId.of(zone == null ? "UTC" : zone);
        memory.addSituation(context, owner, today, localZone, null);
        record Evidence(PlanningMemory.Statement statement, boolean review) {}
        var history = db.readInTenant(owner, sql -> sql.query("""
                select created_at, question, review_evidence_id is not null as review from app.chief_memory_evidence
                where owner_id=? order by created_at desc, id desc limit 200
                """, (rs, row) -> new Evidence(new PlanningMemory.Statement(
                rs.getTimestamp("created_at").toInstant().atZone(localZone).toLocalDate(),
                rs.getString("question")), rs.getBoolean("review")), owner));
        context.put("goalPeriods",GoalPeriods.read(db,owner,today));
        if (today.plusDays(1).getMonth()!=today.getMonth())
            context.put("nextMonthGoals",GoalPeriods.read(db,owner,today.plusDays(1)));
        context.put("weeklyGoals", WeeklyGoals.read(db,owner,today));
        if (today.getDayOfWeek()==java.time.DayOfWeek.SUNDAY)
            context.put("nextWeekGoals",WeeklyGoals.read(db,owner,today.plusDays(1)));
        var report = PlanningReview.load(db, owner, today);
        context.put("dailyReviews", report.daily().stream().filter(row -> row.get("result")!=null).limit(7)
                .map(row -> Map.of("day",row.get("day"),"observation",row.get("result"))).toList());
        context.put("todayEnergy", report.energy());
        context.put("planningRules", PlanningReview.ruleValues(report.rules()));
        context.put("executionPatterns", report.patterns().stream().map(row ->
                Map.of("label", row.get("label"), "samples", row.get("n"), "summary", row.get("summary"))).toList());
        context.put("decisionExamples",history.stream().filter(Evidence::review)
                .map(Evidence::statement).filter(t -> !t.date().isBefore(today.minusDays(29)))
                .limit(5).map(t -> new PlanningMemory.Statement(t.date(),t.text().substring(0,Math.min(600,t.text().length())))).toList());
        context.putAll(PlanningMemory.recall(history.stream().filter(t -> !t.review()).map(Evidence::statement).toList(), today));
    }

    public DailyBrief.Brief brief(UUID owner, String zone, boolean analyze) {
        var now=java.time.LocalDateTime.now(java.time.ZoneId.of(zone)).withSecond(0).withNano(0);
        var input=context(owner,now.toLocalDate(),authorizedNotes(owner));
        addPlanningMemory(input,owner,now.toLocalDate(),zone);
        return briefs.read(owner,now,input,analyze);
    }

    void addBrief(Map<String,Object> input, UUID owner, java.time.LocalDateTime now) {
        var brief=briefs.read(owner,now.withSecond(0).withNano(0),input,false);
        input.put("dailyBrief", new DailyBrief.Brief(brief.summary(),brief.alerts(),brief.items().stream()
                .sorted(java.util.Comparator.comparing(DailyBrief.Item::manual).reversed()).limit(60).toList(),brief.analyzed(),false));
    }

    static String contextSummary(Map<String, Object> context) {
        return "笔记 %d 篇 · 已确认画像 %d 条 · 近期状态 %d 条 · 任务 %d 项 · 日程 %d 项 · 近期对话 %d 轮 · 规划偏好线索 %d 条 · 临时规划要求 %d 条 · 手动偏好 %d 条 · 执行观察 %d 条".formatted(
                ((List<?>) context.get("notes")).size(), ((List<?>) context.get("confirmedProfile")).size(),
                ((List<?>) context.get("recentStatus")).size(), ((List<?>) context.get("tasks")).size(), ((List<?>) context.get("calendar")).size(),
                ((List<?>) context.get("recentConversation")).size(),
                ((List<?>) context.get("preferences")).size(), ((List<?>) context.get("temporary")).size(),
                ((List<?>) context.get("planningRules")).size(), ((List<?>) context.get("executionPatterns")).size());
    }

    public void resolve(UUID owner, UUID id, boolean accept) {
        db.inTenant(owner, sql -> {
            var items = sql.query("select s.*, n.title as note_title " + SOURCED + " and s.id = ? for update of s",
                    SUGGESTION, owner, id);
            if (items.isEmpty()) throw new ApiException(404, "SUGGESTION_UNAVAILABLE", "这条建议已处理或笔记来源已不可用");
            Suggestion item = items.getFirst();
            if (accept) {
                boolean exists = sql.queryForList("select title from app.workspace_tasks where owner_id = ?", String.class, owner)
                        .stream().anyMatch(title -> titleKey(title).equals(titleKey(item.title())));
                if (!exists) sql.update("""
                        insert into app.workspace_tasks(id, owner_id, title, description) values (?, ?, ?, ?)
                        """, UUID.randomUUID(), owner, item.title(), item.reason());
            }
            sql.update("update app.workspace_task_suggestions set state = ? where id = ? and owner_id = ?",
                    accept ? "accepted" : "dismissed", id, owner);
            return null;
        });
    }

    private static String titleKey(String title) {
        return title.toLowerCase(Locale.ROOT).replaceAll("[\\p{P}\\s]", "");
    }

    private static String field(JsonNode node, String key, int max) {
        JsonNode value = node.path(key);
        String text = value.isTextual() ? value.asText().strip() : "";
        return text.length() <= max && text.indexOf(0) < 0 ? text : "";
    }
}
