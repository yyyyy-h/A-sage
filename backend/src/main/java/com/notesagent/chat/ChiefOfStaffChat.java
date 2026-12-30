package com.notesagent.chat;

import static com.notesagent.agent.AgentBudget.LIMITS;

import com.notesagent.chat.WorkspaceCommand.Outcome;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.notesagent.agent.ToolHarness;
import com.notesagent.agent.ToolHarness.Tool;
import com.notesagent.agent.ToolHarness.Permission;
import com.notesagent.agent.llm.LlmClient;
import com.notesagent.api.ApiException;
import com.notesagent.library.LibraryFiles;
import com.notesagent.tenant.TenantAwareJdbc;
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
public class ChiefOfStaffChat implements AgentRuns.Handler {
    record Request(String text, UUID suggestion, LocalDate today, LocalDate planDay, String zone, List<UUID> files) {}
    public String kind() { return "chief"; }

    public void resume(AgentRuns.Run run, TurnHarness emitter) throws IOException {
        execute(run,emitter);
    }

    private static final String TURN_FIELDS = """
            select id, question, answer, suggestion_title, created_at, progress, proposal, attachments, pending_write is not null as pending, exists(select 1 from app.chief_changes c where c.owner_id=chief_of_staff_turns.owner_id and c.turn_id=chief_of_staff_turns.id) as undoable
            """;
    private static final String SELECT = TURN_FIELDS + " from app.chief_of_staff_turns where owner_id = ?";
    private static final String MEMORY = TURN_FIELDS + " from app.chief_memory_evidence chief_of_staff_turns where owner_id = ?";
    private final RowMapper<Turn> turnRow = (row, index) -> new Turn(
            row.getObject("id", UUID.class), row.getString("question"), row.getString("answer"),
            row.getString("suggestion_title"), row.getTimestamp("created_at").toInstant(),
            readSteps(row.getString("progress")), readProposal(row.getString("proposal")), readAttachments(row.getString("attachments")), row.getBoolean("undoable"), row.getBoolean("pending"));

    public record Attachment(UUID id, String name) {}

    private static List<Attachment> readAttachments(String json) {
        try {
            return List.of(STEPS.readValue(json, Attachment[].class));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    public record Turn(UUID id, String question, String answer, String suggestionTitle, Instant createdAt, List<Step> progress, Proposal proposal, List<Attachment> attachments, boolean undoable, boolean pending) {
        @com.fasterxml.jackson.annotation.JsonProperty
        public Outcome outcome() {
            if (pending) return Outcome.CONFIRM;
            if (proposal != null) return Outcome.PROPOSAL;
            return progress.isEmpty() ? null : progress.getLast().outcome();
        }
    }

    private final WorkspaceReads reads;
    private final ChiefOfStaff chief;
    private final ChiefDayPlans plans;
    private final LibraryFiles library;
    private final TenantAwareJdbc db;
    private final ObjectProvider<LlmClient> models;
    private final ObjectMapper mapper;
    private final String prompt;
    private final Map<UUID, UUID> running = new ConcurrentHashMap<>();

    private final AgentRuns runs;
    private final DialogueProfileJobs profileJobs;

    public record Recovery(boolean running, Turn turn) {}

    public Recovery recover(UUID owner, UUID id) {
        if (id.equals(running.get(owner)) || runs.active(owner,id,kind())) return new Recovery(true, null);
        var saved = db.readInTenant(owner, sql -> sql.query(SELECT + " and id = ?", turnRow, owner, id));
        return new Recovery(false, saved.isEmpty() ? null : saved.getFirst());
    }

    public ChiefOfStaffChat(DialogueProfileJobs profileJobs, AgentRuns runs, WorkspaceReads reads, ChiefOfStaff chief, ChiefDayPlans plans, LibraryFiles library, TenantAwareJdbc db, ObjectProvider<LlmClient> models, ObjectMapper mapper)
            throws IOException {
        this.runs = runs;
        this.profileJobs = profileJobs;
        this.reads = reads;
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

    public SseEmitter stream(UUID owner, UUID id, String question, UUID suggestionId, LocalDate today, LocalDate planDay, String zone, boolean updatePlan, boolean applyPlan, UUID proposalId, UUID undoId, List<UUID> attachmentIds) {
        if (question.indexOf(0) >= 0) throw new ApiException(400, "CHIEF_CHAT_INVALID", "消息包含无效字符");
        if ((updatePlan || applyPlan) && planDay == null) {
            throw new ApiException(400, "CHIEF_PLAN_DAY", "请先选择要更新的日期");
        }
        if (runs.active(owner,null,kind()) || running.putIfAbsent(owner, id) != null) throw new ApiException(409, "CHIEF_CHAT_BUSY", "幕僚长正在回复上一条消息");
        return TurnHarness.start(owner, mapper, (LIMITS.seconds() + 60L) * 1000, "CHIEF_CHAT_UNAVAILABLE",
                "幕僚长暂时无法回复，请稍后重试。", () -> running.remove(owner, id), emitter -> {
            boolean direct = updatePlan || applyPlan || undoId != null || question.strip().matches("确认执行 [0-9a-f]{8}")
                    || Set.of("撤销", "撤销上一步", "撤销上一次操作", "撤销刚才的操作").contains(question.strip());
            var run = direct ? null : runs.begin(new AgentRuns.Key(owner,id,kind()),
                    new Request(question.strip(),suggestionId,today,planDay,zone,attachmentIds), new ApiException(409,"CHIEF_CHAT_BUSY","幕僚长正在恢复上一轮操作"));
            Turn turn;
            if (run == null) {
                emitter.send("ready", Map.of());
                turn = answer(owner, id, question.strip(), suggestionId, today, planDay, zone, updatePlan, applyPlan,
                        proposalId, undoId, attachmentIds, emitter, null);
            } else {
                turn = execute(run, emitter);
            }
            emitter.send("done", turn);
        });
    }

    private Turn execute(AgentRuns.Run run, TurnHarness emitter) throws IOException {
        return runs.track(run, () -> executeTracked(run,emitter));
    }

    private Turn executeTracked(AgentRuns.Run run, TurnHarness emitter) throws IOException {
        var owner = run.key().owner();
        var req = mapper.convertValue(run.request(),Request.class);
        boolean release = true;
        try {
            emitter.send("ready",Map.of());
            if (run.exhausted())
                return interrupted(run, emitter);
            var saved = answer(owner,run.key().id(),req.text(),req.suggestion(),req.today(),req.planDay(),req.zone(),
                    false,false,null,null,req.files(),emitter,run);
            try {
                profileJobs.enqueueChief(owner, saved.id(), req.today(), req.text());
            } catch (RuntimeException failure) {
                org.slf4j.LoggerFactory.getLogger(getClass()).warn("画像分析任务登记失败，错误类型 {}", failure.getClass().getSimpleName());
            }
            return saved;
        } catch (com.notesagent.agent.llm.LlmUnavailableException disconnected) {
            if (run.attempts() >= 3) return interrupted(run, emitter);
            release = false;
            throw new ApiException(409,"CHIEF_CHAT_BUSY","服务中断，正在等待恢复。");
        } finally {
            if (release) runs.finish(run);
        }
    }

    private Turn interrupted(AgentRuns.Run run, TurnHarness emitter) {
        var owner = run.key().owner();
        var id = run.key().id();
        return db.inTenant(owner,sql -> {
            runs.lock(sql,run);
            var turns = sql.query(SELECT + " and id=?",turnRow,owner,id);
            var progress = new Progress(emitter);
            String notice = "自动恢复已停止，请核对当前状态后继续。";
            if (!turns.isEmpty()) {
                Turn current = turns.getFirst();
                if (current.pending() || current.outcome()!=Outcome.APPLIED || run.commands().isEmpty()) return current;
                sql.update("update app.chief_of_staff_turns set answer=answer || ? where owner_id=? and id=?",
                        "\n\n" + notice,owner,id);
                return sql.queryForObject(SELECT + " and id=?",turnRow,owner,id);
            }
            progress.begin("恢复已停止","");
            progress.outcome = Outcome.FAILED;
            return insertTurn(sql,owner,id,run.request().path("text").asText(),notice,null,progress,null,List.of());
        });
    }

    private Turn answer(UUID owner, UUID id, String question, UUID suggestionId, LocalDate today, LocalDate planDay, String zone, boolean updatePlan, boolean applyPlan, UUID proposalId, UUID undoId, List<UUID> attachmentIds,
                        TurnHarness emitter, AgentRuns.Run run)
            throws IOException {
        var existing = db.readInTenant(owner, sql -> sql.query(SELECT + " and id = ?", turnRow, owner, id));
        Turn previous = existing.isEmpty() ? null : existing.getFirst();
        if (previous != null && (run == null || run.commands().isEmpty() || previous.outcome()!=Outcome.APPLIED
                || previous.pending() || !previous.undoable())) return previous;

        var tools = new ToolHarness(question.startsWith("【复盘回应 ") ? ToolHarness.Scope.REVIEW : ToolHarness.Scope.CHIEF);
        var progress = new Progress(emitter);
        if (previous != null) progress.steps.addAll(previous.progress());
        if (run != null && run.attempts()>1)
            progress.begin("恢复中断的执行","已提交 " + run.commands().size() + " 步，重新核对当前状态。");
        if (undoId != null || Set.of("撤销", "撤销上一步", "撤销上一次操作", "撤销刚才的操作").contains(question)) {
            progress.begin("撤销操作", "核对记录是否被再次修改。", true);
            return tools.execute(Tool.UNDO, Permission.REQUESTED_UNDO, () -> db.inTenant(owner, sql -> insertTurn(sql, owner, id, question,
                    progress.record(WorkspaceAction.undo(sql, owner, undoId)), null, progress, null, List.of())));
        }
        if (question.matches("确认执行 [0-9a-f]{8}") && !applyPlan && !updatePlan && attachmentIds.isEmpty()) {
            var now = plans.localNow(zone).withSecond(0).withNano(0);
            return db.inTenant(owner, sql -> {
                com.notesagent.tenant.CalendarWriteLock.acquire(sql, owner);
                var rows = sql.queryForList("""
                        select id, pending_write::text as pending from app.chief_of_staff_turns
                        where owner_id=? and created_at > clock_timestamp() - interval '10 minutes'
                        order by created_at desc,id desc limit 1
                        """, owner);
                progress.outcome = Outcome.FAILED;
                String receipt = "确认已失效，未执行。请重新说明要做的改动。";
                if (!rows.isEmpty() && rows.getFirst().get("pending") instanceof String json
                        && rows.getFirst().get("id").toString().startsWith(question.substring(5))) {
                    try {
                        var write = mapper.readValue(json, WorkspaceWrite.class);
                        write.validate(now);
                        progress.begin("执行已确认操作", "按上一条明细执行。", true);
                        receipt = progress.record(write.execute(tools, sql, owner, id, WorkspaceWrite.Decision.EXECUTE));
                    } catch (IOException invalid) {
                        throw unavailable();
                    }
                }
                return insertTurn(sql, owner, id, question, receipt, null, progress, null, List.of());
            });
        }
        progress.begin("整理对话上下文", suggestionId == null ? "" : "核对引用建议及其笔记权限。");
        ChiefOfStaff.Suggestion suggestion = suggestionId == null ? null : chief.pending(owner).stream()
                .filter(item -> item.id().equals(suggestionId)).findFirst()
                .orElseThrow(() -> new ApiException(404, "SUGGESTION_UNAVAILABLE", "这条建议已处理或笔记来源已不可用，请移除引用后重试。"));
        if (!attachmentIds.isEmpty()) progress.begin("读取附件", "每份最多读取前 8 页的可提取文字。");
        var refs = new ArrayList<Attachment>();
        var attachments = attachmentIds.stream().distinct().map(fileId -> {
            var file = library.info(owner, fileId)
                    .orElseThrow(() -> new ApiException(404, "CHIEF_ATTACHMENT_MISSING", "附件已不可用"));
            if (!"ready".equals(file.status())) {
                throw new ApiException(409, "CHIEF_ATTACHMENT_PENDING", "请等附件解析完成再发送");
            }
            refs.add(new Attachment(fileId, file.name()));
            return Map.of("name", file.name(), "totalPages", file.pageCount(), "pages", tools.read(Tool.LIBRARY, () -> library.read(owner, fileId, 1, 8)).stream()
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
            progress.outcome = applyPlan ? Outcome.APPLIED : Outcome.DRAFT;
            String reply = applyPlan ? "已更新 " + planDay + " 的日程，工作台和日历现在会显示新的安排。"
                    : "已更新 " + planDay + " 的规划草案，工作台会显示新的时间安排。检查无误后可确认写入日历。";
            java.util.function.BiFunction<JdbcTemplate, ChiefDayPlans.DayView, Turn> finish =
                    (sql, view) -> insertTurn(sql, owner, id, question, reply, suggestion, progress, null, refs);
            Turn updated;
            if (approved != null && approved.patch() != null) {
                if (!applyPlan) throw unavailable();
                progress.begin("核对局部调整", approved.patch().changes().size() + " 项改动，"
                        + approved.patch().conflicts().size() + " 项重叠日程。");
                var patch = approved.patch();
                updated = tools.execute(Tool.APPLY_PLAN, Permission.CONFIRMED_PLAN, () -> db.inTenant(owner, sql -> {
                    WorkspaceAction.begin(sql, owner, id);
                    return plans.applyPatch(owner, planDay, zone, patch, finish);
                }));
            } else if (approved != null) {
                progress.begin(applyPlan ? "核对并写入日历" : "保存规划草案",
                        "沿用已确认方案的 " + approved.contents().blocks().size() + " 个时间段。");
                var confirmed = approved;
                updated = tools.execute(Tool.APPLY_PLAN, Permission.CONFIRMED_PLAN, () -> db.inTenant(owner, sql -> {
                    WorkspaceAction.begin(sql, owner, id);
                    return plans.confirm(owner, planDay, zone, confirmed.revision(), confirmed.contents(), applyPlan, finish);
                }));
            } else {
                updated = plans.generate(owner, planDay, zone, instruction, attachments, progress::begin, finish);
            }
            emitter.send("delta", Map.of("text", reply));
            return updated;
        }

        progress.begin("读取授权资料", "根据当前请求选择需要的上下文。");
        var recent = db.readInTenant(owner, sql -> sql.query(
                MEMORY + " and id<>? order by created_at desc, id desc limit 40", turnRow, owner,id));
        var selection = chief.chatSelection(question, recent.isEmpty() ? "" : recent.getFirst().question(),
                planDay != null || updatePlan || applyPlan || suggestion != null, question.startsWith("【复盘回应 "));
        var scope = selection.scope();
        Map<String,Object> context = !scope.preload() ? new java.util.HashMap<>()
                : chief.context(owner, today, chief.authorizedNotes(owner), selection);
        context.put("today", today);
        context.put("recentConversation", recent.stream().limit(scope.allowsReads() ? 40 : 2).toList().reversed().stream().map(turn -> new Turn(turn.id(),
                turn.question(), turn.answer().substring(0, Math.min(6000, turn.answer().length())),
                scope.preload() ? turn.suggestionTitle() : null, turn.createdAt(), List.of(),
                scope.preload() ? turn.proposal() : null, List.of(), false, false)).toList());
        var now = plans.localNow(zone).withSecond(0).withNano(0);
        if (scope.preload()) {
            chief.addPlanningMemory(context, owner, now.toLocalDate(), zone);
            chief.addBrief(context, owner, now);
            progress.begin("汇总本轮资料", ChiefOfStaff.contextSummary(context));
        }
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
        var snapshots = new java.util.concurrent.ConcurrentHashMap<LocalDate, ChiefDayPlans.DayView>();
        var planningDays = List.of(now.toLocalDate(), now.toLocalDate().plusDays(1));
        if (scope.allowsReads()) context.put("planningDays", planningDays);
        if (planDay != null) {
            var view = plans.get(owner, planDay, zone);
            progress.begin("核对当天安排", planDay + " · " + view.calendar().size() + " 项日程"
                    + (view.draft() == null ? "，暂无规划。" : "，已载入当天规划。"));
            context.put("discussedDay", planDay);
            snapshots.put(planDay, view);
            context.put("currentDayPlan", view);
        } else if (scope.preload()) {
            for (var day : planningDays) {
                snapshots.put(day, plans.get(owner, day, zone));
            }
            context.put("dayPlans", snapshots);
        }
        if (!attachments.isEmpty()) context.put("attachments", attachments);
        if (suggestion != null) context.put("selectedSuggestion", suggestion);

        LlmClient model = models.getIfAvailable();
        if (model == null) throw new ApiException(503, "CHIEF_MODEL_UNAVAILABLE", "幕僚长模型暂时不可用");
        var output = new ProposalStream(fragment -> emitter.send("delta", Map.of("text", fragment)),
                () -> progress.begin("输出正文", ""));
        progress.begin("组织回复", "根据本轮要求判断是否需要查询或操作任务和日历。");
        context.put("memoryScope", scope.name());
        if (previous != null) {
            context.put("completedOperations",run.commands());
            context.put("previousReceipt",previous.answer());
            context.put("resumeInstruction","本轮中途重启。completedOperations 已提交，禁止重做。查询当前数据，仅继续未完成的指令。");
        }
        class Submission {
            volatile Turn committed = previous;
            volatile boolean attempted = previous != null;

            final java.util.Set<WorkspaceWrite> executed = new java.util.HashSet<>(run == null ? List.of() : List.of(mapper.convertValue(run.commands(),WorkspaceWrite[].class)));

            Turn save(org.springframework.jdbc.core.JdbcTemplate sql, String message, String pending) {
                if (committed == null)
                    return insertTurn(sql, owner, id, recorded, message, suggestion, progress, null, refs, pending);
                sql.update("""
                        update app.chief_of_staff_turns set answer=?, progress=?, pending_write=cast(? as jsonb)
                        where owner_id=? and id=?
                        """, committed.answer() + "\n\n" + message, progress.encode(), pending, owner, id);
                return sql.queryForObject(SELECT + " and id = ?", turnRow, owner, id);
            }

            record Call(UUID id, String raw) {}

            Map<String,Object> result(Turn turn) {
                return Map.of("status", turn.outcome().name(), "receipt", turn.answer(), "undoable", turn.undoable());
            }

            Turn saved(org.springframework.jdbc.core.JdbcTemplate sql, Call call, Turn turn, String status) {
                var response = status == null ? result(turn) : Map.<String,Object>of("status",status,"receipt",turn.answer());
                runs.ledger.receipt(sql,run,call.id(),call.raw(),response);
                return turn;
            }

            Turn apply(ProposalStream.Candidate candidate, Call call) throws IOException {
                var actions = candidate.tool() == null ? candidate.tools() : List.of(candidate.tool());
                if (reviewId != null || question.startsWith("【复盘回应 ")) throw unavailable();
                var write = new WorkspaceWrite(actions, candidate.createEvents());
                write.validate(now);
                if (executed.contains(write)) {
                    db.inTenant(owner,sql -> {
                        runs.lock(sql,run);
                        return saved(sql,call,committed,"DUPLICATE");
                    });
                    return committed;
                }
                var decision = write.decide(question, candidate.intent(), !attachments.isEmpty(), now);
                String pending = mapper.writeValueAsString(write);
                return db.inTenant(owner, sql -> {
                    runs.lock(sql,run);
                    if (decision == WorkspaceWrite.Decision.DECLINE || decision == WorkspaceWrite.Decision.ASK) {
                        if (committed != null) throw unavailable();
                        progress.outcome = decision == WorkspaceWrite.Decision.ASK ? Outcome.QUESTION : Outcome.UNCHANGED;
                        String message = decision == WorkspaceWrite.Decision.ASK
                                ? "你想改哪一项，具体怎么调整？日历和任务还没有改动。"
                                : "本轮未执行，日历和任务保持不变。";
                        return saved(sql,call,save(sql, message, null),null);
                    }
                    com.notesagent.tenant.CalendarWriteLock.acquire(sql, owner);
                    boolean conflict = decision == WorkspaceWrite.Decision.EXECUTE && write.overlaps(sql, owner);
                    if (conflict || decision == WorkspaceWrite.Decision.CONFIRM) {
                        String warning = conflict ? "目标时段已有安排，继续会保留原日程并产生重叠。\n\n" : "";
                        return saved(sql,call,save(sql, warning + write.preview(id), pending),null);
                    }
                    progress.begin("执行并核对操作", "第 " + (executed.size() + 1) + " 次提交，已核对本轮指令和操作明细。", true);
                    var result = write.execute(tools.nextCommand(write), sql, owner, id, decision);
                    if (committed != null && result.outcome() == Outcome.QUESTION) throw unavailable();
                    if (result.outcome() == Outcome.APPLIED) {
                        runs.checkpoint(sql,run,pending);
                        executed.add(write);
                    }
                    return saved(sql,call,save(sql, progress.record(result), null),null);
                });
            }

            Map<String,Object> compensate(Call call) {
                if (committed == null) {
                    var rejection = Map.<String,Object>of("status","REJECTED","receipt","操作未通过校验，未提交。请核对目标和时间。");
                    db.inTenant(owner,sql -> {
                        runs.lock(sql,run);
                        runs.ledger.receipt(sql,run,call.id(),call.raw(),rejection);
                        return null;
                    });
                    return rejection;
                }
                try {
                    committed = db.inTenant(owner, sql -> {
                        runs.lock(sql,run);
                        progress.begin("回滚本轮操作", "后续操作失败，核对已保存的变更。", true);
                        var undo = WorkspaceAction.undo(sql, owner, id);
                        progress.outcome = Outcome.FAILED;
                        return saved(sql,call,save(sql, "后续操作失败。" + undo.text(), null),"ROLLED_BACK");
                    });
                    return Map.of("status", "ROLLED_BACK", "receipt", committed.answer());
                } catch (RuntimeException stale) {
                    progress.outcome = Outcome.FAILED;
                    committed = db.inTenant(owner, sql -> {
                        runs.lock(sql,run);
                        return saved(sql,call,save(sql,
                            "后续操作失败，无法安全回滚。此前操作已提交，请核对当前记录。", null),"PARTIAL");
                    });
                    return Map.of("status", "PARTIAL", "receipt", committed.answer());
                }
            }

            Call register(String raw, UUID suppliedId) {
                var call = new Call(suppliedId == null ? UUID.randomUUID() : suppliedId,raw);
                db.inTenant(owner,sql -> {
                    runs.lock(sql,run);
                    if (suppliedId == null) {
                        String digest = sql.queryForObject("select encode(sha256(convert_to(?, 'UTF8')), 'hex')",String.class,raw);
                        runs.ledger.begin(sql,run,new ToolLedger.Event(call.id(),"submit",digest,"begin"));
                    }
                    runs.ledger.validate(sql,run,call.id(),raw);
                    return null;
                });
                return call;
            }

            Map<String,Object> submit(String raw, UUID suppliedId) {
                var call = register(raw,suppliedId);
                attempted = true;
                try {
                    var command = new ProposalStream(ignored -> {}, () -> {});
                    command.accept(raw);
                    command.flush();
                    if (!command.hasPlan() || !command.answer().isBlank()) throw new IllegalArgumentException();
                    var candidate = command.parse(mapper);
                    if (candidate.tool() == null && candidate.tools() == null && candidate.createEvents() == null)
                        throw new IllegalArgumentException();
                    var prior = committed;
                    committed = apply(candidate,call);
                    if (prior == committed) return Map.of("status", "DUPLICATE", "receipt", committed.answer());
                    return Map.of("status", committed.outcome().name(), "receipt", committed.answer(),
                            "undoable", committed.undoable());
                } catch (IOException | IllegalArgumentException | ApiException | org.springframework.dao.DataAccessException invalid) {
                    return compensate(call);
                }
            }
        }
        var submission = new Submission();
        try (var lease = scope.allowsReads() ? reads.open(owner, tools, java.time.ZoneId.of(zone == null ? "UTC" : zone)) : null) {
            if (lease != null) {
                lease.seed(context);
                lease.completed = run.commands().size();
                if (reviewId == null && !question.startsWith("【复盘回应 ")) lease.submit = submission::submit;
                lease.daySnapshot = day -> planningDays.contains(day)
                        ? snapshots.computeIfAbsent(day, d -> plans.get(owner, d, zone)) : null;
            }
            model.streamComplete(prompt, mapper.writeValueAsString(context), new LlmClient.ContextStream() {
                @Override public String writeCapability() {
                    return lease == null || lease.submit == null ? null : lease.writeKey.toString();
                }
                @Override public String graphHeader() { return run == null ? null : run.graphHeader(); }
                @Override public String readCapability() { return lease == null ? null : lease.key.toString(); }
                @Override public void disposition(String value) {
                    // The model service can never attest a mutation.
                    progress.outcome = switch (value) {
                        case "question" -> Outcome.QUESTION;
                        case "failed" -> Outcome.FAILED;
                        default -> Outcome.ANSWER;
                    };
                }
                @Override public void reading(String action) {
                    progress.begin(switch (action) {
                        case "taskList" -> "查询任务";
                        case "memory" -> "检索已确认记忆";
                        case "long_term" -> "查阅长期画像";
                        case "overview" -> "查阅已确认的个人概况";
                        case "recent" -> "核对近期状态";
                        case "contrast" -> "查找反例和例外";
                        case "history" -> "查找历史对话";
                        case "notes" -> "查找授权笔记";
                        default -> "查询日历";
                    }, "核对记录后继续判断下一步。");
                }
                @Override public void accept(String text) { output.accept(text); }

                @Override public void context(int inputTokens, int window, int omitted, Map<String, Integer> sources) {
                    String detail = "长期画像 %d 条 · 近期状态 %d 条 · 笔记 %d 篇 · 历史 %d 轮 · 任务 %d 项 · 日程 %d 项 · 附件 %d 份"
                            .formatted(sources.getOrDefault("profile", 0), sources.getOrDefault("status", 0),
                                    sources.getOrDefault("notes", 0), sources.getOrDefault("history", 0),
                                    sources.getOrDefault("tasks", 0), sources.getOrDefault("calendar", 0),
                                    sources.getOrDefault("attachments", 0));
                    if (sources.containsKey("situation")) detail += " · 近况摘要 " + sources.get("situation") + " 条";
                    if (inputTokens > 0) detail += " · 输入 %,d / %,d tokens".formatted(inputTokens, window);
                    if (omitted > 0) detail += " · 预算内省略 " + omitted + " 条";
                    progress.begin("本轮上下文", detail);
                }
            });
        } catch (RuntimeException failure) {
            if (failure instanceof com.notesagent.agent.llm.LlmUnavailableException) throw failure;
            if (submission.committed != null) return submission.committed;
            throw failure;
        }
        output.flush();
        if (submission.attempted) {
            Turn receipt = submission.committed;
            if (receipt == null) {
                progress.outcome = Outcome.FAILED;
                return db.inTenant(owner, sql -> insertTurn(sql, owner, id, recorded,
                        "操作未通过校验，任务和日历未改动。请核对目标和时间。", suggestion, progress, null, refs));
            }
            if (output.hasPlan() || output.answer().isBlank() || receipt.pending()
                    || (receipt.outcome() != Outcome.APPLIED && receipt.outcome() != Outcome.UNDONE) || output.answer().equals(receipt.answer())) return receipt;
            progress.outcome = receipt.outcome();
            String answer = receipt.answer() + "\n\n" + output.answer();
            try {
                return db.inTenant(owner, sql -> {
                    runs.lock(sql,run);
                    sql.update("update app.chief_of_staff_turns set answer=?, progress=? where owner_id=? and id=?",
                            answer, progress.encode(), owner, id);
                    runs.finish(sql,run);
                    return sql.queryForObject(SELECT + " and id = ?", turnRow, owner, id);
                });
            } catch (RuntimeException failure) {
                return receipt;
            }
        }
        Proposal proposal = null;
        if (output.hasPlan()) {
            progress.begin("核对日程", "检查日期和起止时间。");
            try {
                if (!scope.allowsReads()) throw unavailable();
                var candidate = output.parse(mapper);
                if (candidate.tool() != null || candidate.tools() != null || candidate.createEvents() != null) {
                    return submission.apply(candidate,submission.register(mapper.writeValueAsString(candidate),null));
                } else {
                    var current = snapshots.get(candidate.day());
                    if (current == null) throw unavailable();
                    var patch = candidate.changes() == null ? null
                            : SchedulePatch.preview(candidate.day(), now, candidate.changes(), current.calendar());
                    proposal = new Proposal(candidate.day(), candidate.contents(),
                            current.draft() == null ? null : current.draft().revision(), patch);
                }
            } catch (IOException | ApiException | IllegalArgumentException failure) {
                if (failure instanceof ApiException api && Set.of("CHIEF_UNDO_STALE", "CHIEF_VERIFY_FAILED").contains(api.code())) throw api;
                progress.outcome = Outcome.FAILED;
                output.notice("未通过操作校验，任务和日历未改动。请核对事项名称和时间。");
            }
        }
        if (output.answer().isBlank() && proposal != null) output.notice("请核对这版安排。");
        if (output.answer().isBlank()) throw new ApiException(502, "CHIEF_CHAT_EMPTY", "幕僚长没有返回内容，请重试。");
        Proposal saved = proposal;
        return db.inTenant(owner, sql -> {
            var turn = insertTurn(sql, owner, id, recorded, output.answer(), suggestion, progress, saved, refs);
            if (reviewId != null && sql.update("""
                    with answered as (
                        update app.daily_reviews set question_id=null,question=null
                        where owner_id=? and question_id=? and not dismissed returning evidence_id
                    )
                    update app.chief_of_staff_turns t set review_evidence_id=a.evidence_id
                    from answered a where t.owner_id=? and t.id=?
                    """,owner,reviewId,owner,id)!=1) throw new ApiException(409,"OLD_REVIEW","复盘已更新，请重新查看。");
            return turn;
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
                            ChiefOfStaff.Suggestion suggestion, Progress progress, Proposal proposal, List<Attachment> attachments) {
        return insertTurn(sql, owner, id, question, answer, suggestion, progress, proposal, attachments, null);
    }

    private Turn insertTurn(JdbcTemplate sql, UUID owner, UUID id, String question, String answer,
                            ChiefOfStaff.Suggestion suggestion, Progress progress, Proposal proposal, List<Attachment> attachments, String pending) {
        String json;
        String files;
        try {
            files = mapper.writeValueAsString(attachments);
            json = proposal == null ? null : mapper.writeValueAsString(proposal);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        return sql.queryForObject("""
                insert into app.chief_of_staff_turns (owner_id, id, question, answer, suggestion_title, progress, proposal, attachments, pending_write)
                values (?, ?, ?, ?, ?, ?, cast(? as jsonb), cast(? as jsonb), cast(? as jsonb)) returning id, question, answer, suggestion_title, created_at, progress, proposal, attachments, pending_write is not null as pending, exists(select 1 from app.chief_changes c where c.owner_id=chief_of_staff_turns.owner_id and c.turn_id=chief_of_staff_turns.id) as undoable
                """, turnRow, owner, id, question, answer,
                suggestion == null ? null : suggestion.title(), progress.encode(), json, files, pending);
    }

    public record Step(String text, String detail, Long elapsedMs, boolean calendarWrite, Outcome outcome) {}
    private static final ObjectMapper STEPS = new ObjectMapper();

    private static List<Step> readSteps(String raw) {
        if (raw.startsWith("[")) {
            try {
                return List.of(STEPS.readValue(raw, Step[].class));
            } catch (IOException ignored) {
                // Older records contain plain text, one step per line.
            }
        }
        return raw.lines().map(line -> new Step(line, "", null, false, null)).toList();
    }

    private final class Progress {
        private final List<Step> steps = new ArrayList<>();
        private final TurnHarness emitter;
        private long start;

        Progress(TurnHarness emitter) { this.emitter = emitter; }

        void begin(String text, String detail) {
            begin(text, detail, false);
        }

        void begin(String text, String detail, boolean calendarWrite) {
            finish();
            start = System.nanoTime();
            var step = new Step(text, detail, null, calendarWrite, null);
            steps.add(step);
            emitter.send("stage", step);
        }

        void finish() {
            if (steps.isEmpty() || steps.getLast().elapsedMs() != null) return;
            var last = steps.getLast();
            var timed = new Step(last.text(), last.detail(), (System.nanoTime() - start) / 1_000_000, last.calendarWrite(), null);
            steps.set(steps.size() - 1, timed);
            emitter.send("stage_end", timed);
        }

        private Outcome outcome = Outcome.ANSWER;

        String record(WorkspaceCommand.Receipt receipt) {
            outcome = receipt.outcome();
            return receipt.text();
        }

        String encode() {
            finish();
            if (!steps.isEmpty()) {
                Step last = steps.getLast();
                steps.set(steps.size()-1, new Step(last.text(), last.detail(), last.elapsedMs(), last.calendarWrite(), outcome));
            }
            try {
                return STEPS.writeValueAsString(steps);
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        }
    }

}
