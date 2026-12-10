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
    private static final int MAX_ANSWER = 24000;
    private static final String SELECT = """
            select id, question, answer, suggestion_title, created_at, progress from app.chief_of_staff_turns where owner_id = ?
            """;
    private static final RowMapper<Turn> TURN = (row, index) -> new Turn(
            row.getObject("id", UUID.class), row.getString("question"), row.getString("answer"),
            row.getString("suggestion_title"), row.getTimestamp("created_at").toInstant(),
            row.getString("progress").lines().toList());

    public record Turn(UUID id, String question, String answer, String suggestionTitle, Instant createdAt, List<String> progress) {}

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
        return db.readInTenant(owner, sql -> sql.query(SELECT + " order by created_at, id", TURN, owner));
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
        var existing = db.readInTenant(owner, sql -> sql.query(SELECT + " and id = ?", TURN, owner, id));
        if (!existing.isEmpty()) return existing.getFirst();

        var progress = new ArrayList<String>();
        stage(emitter, progress, "整理对话上下文");
        ChiefOfStaff.Suggestion suggestion = suggestionId == null ? null : chief.pending(owner).stream()
                .filter(item -> item.id().equals(suggestionId)).findFirst()
                .orElseThrow(() -> new ApiException(404, "SUGGESTION_UNAVAILABLE", "这条建议已处理或笔记来源已不可用，请移除引用后重试。"));
        if (!attachmentIds.isEmpty()) stage(emitter, progress, "读取附件中的可提取文字");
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
        if (updatePlan || applyPlan) {
            String approvedProposal = proposalId == null ? null : db.readInTenant(owner,
                    sql -> sql.query(SELECT + " and id = ?", TURN, owner, proposalId).stream().findFirst()
                            .map(Turn::answer).orElseThrow(() -> new ApiException(404, "CHIEF_PROPOSAL_UNAVAILABLE", "找不到要采用的规划建议。")));
            stage(emitter, progress, applyPlan ? "更新正式日程" : "更新规划草案");
            String instruction = suggestion == null ? question : question + "\n参考建议：" + suggestion.title() + "。 " + suggestion.reason();
            String reply = applyPlan ? "已更新 " + planDay + " 的日程，工作台和日历现在会显示新的安排。"
                    : "已更新 " + planDay + " 的规划草案，工作台会显示新的时间安排。检查无误后可确认写入日历。";
            Turn updated = plans.generate(owner, planDay, zone, instruction, attachments, approvedProposal, applyPlan,
                    (sql, view) -> insertTurn(sql, owner, id, question, reply, suggestion, progress));
            send(emitter, "delta", Map.of("text", reply));
            return updated;
        }

        stage(emitter, progress, "查阅获准使用的笔记、画像和日程");
        var context = chief.context(owner, today, chief.authorizedNotes(owner));
        var recent = db.readInTenant(owner, sql -> sql.query(
                SELECT + " order by created_at desc, id desc limit 16", TURN, owner));
        context.put("recentConversation", recent.reversed().stream().map(turn -> new Turn(turn.id(),
                turn.question(), turn.answer().substring(0, Math.min(2400, turn.answer().length())),
                turn.suggestionTitle(), turn.createdAt(), List.of())).toList());
        context.put("question", question);
        if (planDay != null) {
            stage(emitter, progress, "查看当天日程和草案");
            context.put("discussedDay", planDay);
            context.put("currentDayPlan", plans.get(owner, planDay, zone));
        }
        if (!attachments.isEmpty()) context.put("attachments", attachments);
        if (suggestion != null) context.put("selectedSuggestion", suggestion);

        LlmClient model = models.getIfAvailable();
        if (model == null) throw new ApiException(503, "CHIEF_MODEL_UNAVAILABLE", "幕僚长模型暂时不可用");
        var text = new StringBuilder();
        stage(emitter, progress, "组织回复");
        model.streamComplete(prompt, mapper.writeValueAsString(context), fragment -> {
            fragment = fragment.replace("\0", "");
            if (fragment.isEmpty() || text.length() + fragment.length() > MAX_ANSWER) return;
            text.append(fragment);
            send(emitter, "delta", Map.of("text", fragment));
        });
        if (text.toString().isBlank()) throw new ApiException(502, "CHIEF_CHAT_EMPTY", "幕僚长没有返回内容，请重试。");
        return db.inTenant(owner, sql -> insertTurn(sql, owner, id, question, text.toString().strip(), suggestion, progress));
    }

    private Turn insertTurn(JdbcTemplate sql, UUID owner, UUID id, String question, String answer,
                            ChiefOfStaff.Suggestion suggestion, List<String> progress) {
        return sql.queryForObject("""
                insert into app.chief_of_staff_turns (owner_id, id, question, answer, suggestion_title, progress)
                values (?, ?, ?, ?, ?, ?) returning id, question, answer, suggestion_title, created_at, progress
                """, TURN, owner, id, question, answer,
                suggestion == null ? null : suggestion.title(), String.join("\n", progress));
    }

    private void stage(SseEmitter emitter, List<String> progress, String text) {
        progress.add(text);
        send(emitter, "stage", Map.of("text", text));
    }

    private void send(SseEmitter emitter, String name, Object data) {
        try {
            emitter.send(SseEmitter.event().name(name).data(mapper.writeValueAsString(data)));
        } catch (IOException | IllegalStateException ignored) {
            // Continue saving the turn if the browser leaves the page.
        }
    }
}
