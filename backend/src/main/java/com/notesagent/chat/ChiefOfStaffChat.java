package com.notesagent.chat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.notesagent.agent.llm.LlmClient;
import com.notesagent.api.ApiException;
import com.notesagent.library.LibraryFiles;
import com.notesagent.tenant.TenantAwareJdbc;
import com.notesagent.tenant.TenantContext;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@Service
public class ChiefOfStaffChat {
    private static final String SELECT = """
            select id, question, answer, suggestion_title, created_at, progress, proposal from app.chief_of_staff_turns where owner_id = ?
            """;
    private final RowMapper<Turn> turnRow = (row, index) -> new Turn(
            row.getObject("id", UUID.class), row.getString("question"), row.getString("answer"),
            row.getString("suggestion_title"), row.getTimestamp("created_at").toInstant(),
            readSteps(row.getString("progress")), readProposal(row.getString("proposal")));

    public record Turn(UUID id, String question, String answer, String suggestionTitle, Instant createdAt, List<Step> progress, Proposal proposal) {}

    private final ChiefOfStaff chief;
    private final ChiefDayPlans plans;
    private final LibraryFiles library;
    private final TenantAwareJdbc db;
    private final ObjectProvider<LlmClient> models;
    private final ObjectMapper mapper;
    private final String prompt;
    private final Set<UUID> running = ConcurrentHashMap.newKeySet();

    public ChiefOfStaffChat(ChiefOfStaff chief, ChiefDayPlans plans, LibraryFiles library, TenantAwareJdbc db, ObjectProvider<LlmClient> models, ObjectMapper mapper)
            throws IOException {
        this.chief = chief;
        this.plans = plans;
        this.library = library;
        this.db = db;
        this.models = models;
        this.mapper = mapper;
        this.prompt = new ClassPathResource("workspace-chief-chat.md").getContentAsString(StandardCharsets.UTF_8);
    }

    public List<Turn> history(UUID owner) {
        return db.readInTenant(owner, sql -> sql.query(SELECT + " order by created_at, id", turnRow, owner));
    }

    public SseEmitter stream(UUID owner, UUID id, String question, UUID suggestionId, LocalDate today, LocalDate planDay, String zone, boolean updatePlan, boolean applyPlan, UUID proposalId, List<UUID> attachmentIds) {
        if (question.indexOf(0) >= 0) throw new ApiException(400, "CHIEF_CHAT_INVALID", "消息包含无效字符");
        if ((updatePlan || applyPlan) && planDay == null) {
            throw new ApiException(400, "CHIEF_PLAN_DAY", "请先选择要更新的日期");
        }
        var emitter = new SseEmitter(180_000L);
        if (!running.add(owner)) throw new ApiException(409, "CHIEF_CHAT_BUSY", "幕僚长正在回复上一条消息");
        Thread.startVirtualThread(() -> {
            TenantContext.set(owner);
            try {
                send(emitter, "ready", Map.of());
                Turn turn = answer(owner, id, question.strip(), suggestionId, today, planDay, zone, updatePlan, applyPlan, proposalId, attachmentIds, emitter);
                send(emitter, "done", turn);
            } catch (ApiException failure) {
                send(emitter, "error", Map.of("message", failure.getMessage()));
            } catch (IOException | RuntimeException failure) {
                send(emitter, "error", Map.of("message", "幕僚长暂时无法回复，请稍后重试。"));
            } finally {
                TenantContext.clear();
                running.remove(owner);
                emitter.complete();
            }
        });
        return emitter;
    }

    private Turn answer(UUID owner, UUID id, String question, UUID suggestionId, LocalDate today, LocalDate planDay, String zone, boolean updatePlan, boolean applyPlan, UUID proposalId, List<UUID> attachmentIds,
                        SseEmitter emitter)
            throws IOException {
        var existing = db.readInTenant(owner, sql -> sql.query(SELECT + " and id = ?", turnRow, owner, id));
        if (!existing.isEmpty()) return existing.getFirst();

        var progress = new Progress(emitter);
        progress.begin("整理对话上下文", suggestionId == null ? "" : "核对引用建议及其笔记权限。");
        ChiefOfStaff.Suggestion suggestion = suggestionId == null ? null : chief.pending(owner).stream()
                .filter(item -> item.id().equals(suggestionId)).findFirst()
                .orElseThrow(() -> new ApiException(404, "SUGGESTION_UNAVAILABLE", "这条建议已处理或笔记来源已不可用，请移除引用后重试。"));
        if (!attachmentIds.isEmpty()) progress.begin("读取附件", "每份最多读取前 8 页的可提取文字。");
        var attachments = attachmentIds.stream().distinct().map(fileId -> {
            var file = library.info(owner, fileId)
                    .orElseThrow(() -> new ApiException(404, "CHIEF_ATTACHMENT_MISSING", "附件已不可用"));
            if (!"ready".equals(file.status())) {
                throw new ApiException(409, "CHIEF_ATTACHMENT_PENDING", "请等附件解析完成再发送");
            }
            return Map.of("name", file.name(), "pages", library.read(owner, fileId, 1, 8).stream()
                    .filter(page -> !page.text().isBlank())
                    .map(page -> Map.of("page", page.page(), "text", page.text().substring(0, Math.min(2400, page.text().length()))))
                    .toList());
        }).toList();
        if (!attachments.isEmpty()) {
            int pages = attachments.stream().mapToInt(file -> ((List<?>) file.get("pages")).size()).sum();
            progress.begin("核对附件内容", attachments.size() + " 份附件，" + pages + " 页含可用文字。");
        }
        if (updatePlan || applyPlan) {
            if (applyPlan && proposalId == null) throw unavailable();
            Proposal approved = null;
            if (proposalId != null) {
                Turn latest = db.readInTenant(owner, sql -> sql.query(SELECT
                        + " order by created_at desc, id desc limit 1", turnRow, owner).stream()
                        .findFirst().orElseThrow(ChiefOfStaffChat::unavailable));
                approved = latest.proposal();
                if (!latest.id().equals(proposalId) || approved == null || !approved.day().equals(planDay)
                        || !attachments.isEmpty()) throw unavailable();
            }
            progress.begin("读取规划资料", planDay + (applyPlan ? " · 更新日历" : " · 仅更新草案"));
            String instruction = suggestion == null ? question : question + "\n参考建议：" + suggestion.title() + "。 " + suggestion.reason();
            String reply = applyPlan ? "已更新 " + planDay + " 的日程，工作台和日历现在会显示新的安排。"
                    : "已更新 " + planDay + " 的规划草案，工作台会显示新的时间安排。检查无误后可确认写入日历。";
            java.util.function.BiFunction<JdbcTemplate, ChiefDayPlans.DayView, Turn> finish =
                    (sql, view) -> insertTurn(sql, owner, id, question, reply, suggestion, progress, null);
            Turn updated;
            if (approved != null && approved.patch() != null) {
                if (!applyPlan) throw unavailable();
                progress.begin("核对局部调整", approved.patch().changes().size() + " 项改动，"
                        + approved.patch().conflicts().size() + " 项重叠日程。");
                updated = plans.applyPatch(owner, planDay, zone, approved.patch(), finish);
            } else if (approved != null) {
                progress.begin(applyPlan ? "核对并写入日历" : "保存规划草案",
                        "沿用已确认方案的 " + approved.contents().blocks().size() + " 个时间段。");
                updated = plans.confirm(owner, planDay, zone, approved.revision(), approved.contents(), applyPlan, finish);
            } else {
                updated = plans.generate(owner, planDay, zone, instruction, attachments, progress::begin, finish);
            }
            send(emitter, "delta", Map.of("text", reply));
            return updated;
        }

        progress.begin("读取授权资料", "查阅近期笔记、已确认画像、任务和未来两周的日程。");
        var context = chief.context(owner, today, chief.authorizedNotes(owner));
        var recent = db.readInTenant(owner, sql -> sql.query(
                SELECT + " order by created_at desc, id desc limit 16", turnRow, owner));
        context.put("recentConversation", recent.reversed().stream().map(turn -> new Turn(turn.id(),
                turn.question(), turn.answer().substring(0, Math.min(2400, turn.answer().length())),
                turn.suggestionTitle(), turn.createdAt(), List.of(), turn.proposal())).toList());
        var now = plans.localNow(zone).withSecond(0).withNano(0);
        chief.addPlanningMemory(context, owner, now.toLocalDate(), zone);
        chief.addBrief(context, owner, now);
        progress.begin("汇总本轮资料", ChiefOfStaff.contextSummary(context));
        UUID reviewId = question.startsWith("【复盘回应 ") && question.indexOf("】")==42
                ? UUID.fromString(question.substring(6,42)) : null;
        String display = question;
        if (reviewId!=null) {
            var rows=db.readInTenant(owner, sql -> sql.queryForList("""
                select day,question,reflection,result from app.daily_reviews
                where owner_id=? and question_id=? and not dismissed
                """,owner,reviewId));
            if (rows.isEmpty()) throw new ApiException(409,"OLD_REVIEW","复盘已更新，请刷新后再回复。");
            var row=rows.getFirst();
            context.put("reviewDiscussion",row);
            display="【复盘追问 "+row.get("day")+"】"+row.get("question")+"\n我的回答："+question.substring(43);
            if (display.length()>4000) throw new ApiException(400,"LONG_REPLY","请缩短回复。");
        }
        String recorded=display;
        context.put("question", recorded);

        context.put("localNow", now);
        // Capture the exact versions seen by the model, before the streaming call.
        var snapshots = new java.util.LinkedHashMap<LocalDate, ChiefDayPlans.DayView>();
        if (planDay != null) {
            var view = plans.get(owner, planDay, zone);
            progress.begin("核对当天安排", planDay + " · " + view.calendar().size() + " 项日程"
                    + (view.draft() == null ? "，暂无规划。" : "，已载入当天规划。"));
            context.put("discussedDay", planDay);
            snapshots.put(planDay, view);
            context.put("currentDayPlan", view);
        } else {
            for (var day : List.of(now.toLocalDate(), now.toLocalDate().plusDays(1))) {
                snapshots.put(day, plans.get(owner, day, zone));
            }
            context.put("dayPlans", snapshots);
        }
        if (!attachments.isEmpty()) context.put("attachments", attachments);
        if (suggestion != null) context.put("selectedSuggestion", suggestion);

        LlmClient model = models.getIfAvailable();
        if (model == null) throw new ApiException(503, "CHIEF_MODEL_UNAVAILABLE", "幕僚长模型暂时不可用");
        var output = new ProposalStream(fragment -> send(emitter, "delta", Map.of("text", fragment)),
                () -> progress.begin("输出正文", ""));
        progress.begin("组织回复", "仅讨论，不改动草案或日历。");
        model.streamComplete(prompt, mapper.writeValueAsString(context), output::accept);
        output.flush();
        Proposal proposal = null;
        if (output.hasPlan()) {
            progress.begin("核对候选方案", "检查日期和起止时间，确认前不会写入日历。");
            try {
                var candidate = output.parse(mapper);
                var current = snapshots.get(candidate.day());
                if (current == null) throw unavailable();
                var patch = candidate.changes() == null ? null
                        : SchedulePatch.preview(candidate.day(), now, candidate.changes(), current.calendar());
                proposal = new Proposal(candidate.day(), candidate.contents(),
                        current.draft() == null ? null : current.draft().revision(), patch);
            } catch (IOException | ApiException | IllegalArgumentException failure) {
                output.notice("时间表未通过校验，请让幕僚长重新列出完整安排。日历未改动。");
            }
        }
        if (output.answer().isBlank() && proposal != null) output.notice("请核对这版安排。");
        if (output.answer().isBlank()) throw new ApiException(502, "CHIEF_CHAT_EMPTY", "幕僚长没有返回内容，请重试。");
        Proposal saved = proposal;
        return db.inTenant(owner, sql -> {
            if (reviewId!=null && sql.update("""
                    update app.daily_reviews set question_id=null,question=null where owner_id=? and question_id=?
                    """,owner,reviewId)!=1) throw new ApiException(409,"OLD_REVIEW","复盘已更新，请重新查看。");
            return insertTurn(sql, owner, id, recorded, output.answer(), suggestion, progress, saved);
        });
    }

    public record Proposal(LocalDate day, ChiefDayPlans.Contents contents, UUID revision, SchedulePatch patch) {}

    private static ApiException unavailable() {
        return new ApiException(409, "CHIEF_PROPOSAL_UNAVAILABLE", "请使用最新一版完整的日程方案。日历未改动。");
    }

    private Proposal readProposal(String raw) {
        if (raw == null) return null;
        try {
            return mapper.readValue(raw, Proposal.class);
        } catch (IOException failure) {
            throw new IllegalStateException(failure);
        }
    }

    private Turn insertTurn(JdbcTemplate sql, UUID owner, UUID id, String question, String answer,
                            ChiefOfStaff.Suggestion suggestion, Progress progress, Proposal proposal) {
        String json;
        try {
            json = proposal == null ? null : mapper.writeValueAsString(proposal);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        return sql.queryForObject("""
                insert into app.chief_of_staff_turns (owner_id, id, question, answer, suggestion_title, progress, proposal)
                values (?, ?, ?, ?, ?, ?, cast(? as jsonb)) returning id, question, answer, suggestion_title, created_at, progress, proposal
                """, turnRow, owner, id, question, answer,
                suggestion == null ? null : suggestion.title(), progress.encode(), json);
    }

    public record Step(String text, String detail, Long elapsedMs) {}
    private static final ObjectMapper STEPS = new ObjectMapper();

    private static List<Step> readSteps(String raw) {
        if (raw.startsWith("[")) {
            try {
                return List.of(STEPS.readValue(raw, Step[].class));
            } catch (IOException ignored) {
                // Older records contain plain text, one step per line.
            }
        }
        return raw.lines().map(line -> new Step(line, "", null)).toList();
    }

    private final class Progress {
        private final List<Step> steps = new ArrayList<>();
        private final SseEmitter emitter;
        private long start;

        Progress(SseEmitter emitter) { this.emitter = emitter; }

        void begin(String text, String detail) {
            finish();
            start = System.nanoTime();
            var step = new Step(text, detail, null);
            steps.add(step);
            send(emitter, "stage", step);
        }

        void finish() {
            if (steps.isEmpty() || steps.getLast().elapsedMs() != null) return;
            var last = steps.getLast();
            var timed = new Step(last.text(), last.detail(), (System.nanoTime() - start) / 1_000_000);
            steps.set(steps.size() - 1, timed);
            send(emitter, "stage_end", timed);
        }

        String encode() {
            finish();
            try {
                return STEPS.writeValueAsString(steps);
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    private void send(SseEmitter emitter, String name, Object data) {
        try {
            emitter.send(SseEmitter.event().name(name).data(mapper.writeValueAsString(data)));
        } catch (IOException | IllegalStateException ignored) {
            // Continue saving the turn if the browser leaves the page.
        }
    }
}
