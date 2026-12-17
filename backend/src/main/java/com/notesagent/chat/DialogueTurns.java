package com.notesagent.chat;

import com.notesagent.agent.llm.NodeReplyStream;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.notesagent.api.ApiException;
import com.notesagent.goal.GoalService;
import com.notesagent.notes.NoteDraftService;
import com.notesagent.tenant.TenantAwareJdbc;
import com.notesagent.tenant.TenantContext;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/** Owns the lifetime of a submitted message independently of its event stream. */
@Service
public class DialogueTurns {
    private static final String TASK_COLUMNS = """
            id, content, task_started_at > clock_timestamp() - interval '15 minutes' as running,
            (extract(epoch from (clock_timestamp() - task_started_at)) * 1000)::bigint as elapsed_ms,
            task_stage, task_stages, task_note::text, task_plan::text, task_result::text, task_error,
            task_attempt is not null as submitted, task_node_model::text
            """;
    private static final RowMapper<Turn> READ_TURN = (row, index) -> new Turn(
            row.getObject("id", UUID.class), row.getString("content"), row.getBoolean("running"),
            row.getLong("elapsed_ms"), row.getString("task_stage"),
            List.of((String[]) row.getArray("task_stages").getArray()),
            row.getString("task_note"), row.getString("task_plan"), row.getString("task_result"), row.getString("task_error"),
            row.getBoolean("submitted"), row.getString("task_node_model"));
    private record Turn(UUID id, String text, boolean running, long elapsedMs, String stage, List<String> stages,
                        String note, String plan, String result, String error, boolean submitted, String nodeModel) {}

    private final TenantAwareJdbc jdbc;
    private final DialogueService dialogue;
    private final NoteDraftService notes;
    private final ObjectMapper mapper;
    private final GoalService goals;
    private final ConversationRepository conversations;

    public DialogueTurns(TenantAwareJdbc jdbc, DialogueService dialogue, NoteDraftService notes, ObjectMapper mapper,
                         GoalService goals, ConversationRepository conversations) {
        this.jdbc = jdbc;
        this.dialogue = dialogue;
        this.notes = notes;
        this.mapper = mapper;
        this.goals = goals;
        this.conversations = conversations;
    }

    public SseEmitter stream(UUID conversation, UUID message, UUID session, String timeZone) {
        return stream(conversation, message, session, timeZone, null, false);
    }

    public SseEmitter stream(UUID conversation, UUID message, UUID session, String timeZone,
                             DialogueService.NodeModel requestedModel, boolean planning) {
        UUID owner = TenantContext.require();
        JsonNode suppliedModel = mapper.valueToTree(requestedModel);
        UUID attempt = UUID.randomUUID();
        Turn turn = jdbc.inTenant(owner, sql -> {
            Turn stored = sql.query("select " + TASK_COLUMNS + """
                    from app.conversation_messages
                    where id = ? and conversation_id = ? and owner_id = ? and role = 'you'
                    for update
                    """, READ_TURN, message, conversation, owner).stream().findFirst()
                    .orElseThrow(() -> new ApiException(404, "MESSAGE_NOT_FOUND", "原消息不存在"));
            if (stored.result() == null && (!stored.running() || stored.error() != null)) {
                String plan = planning && !stored.submitted() ? manualPlan(stored.text()).toString() : stored.plan();
                sql.update("""
                        update app.conversation_messages set task_attempt = ?, task_started_at = clock_timestamp(),
                            task_stage = ?, task_plan = cast(? as jsonb), task_stages = '{}', task_error = null,
                            task_node_model = case when task_attempt is null then cast(? as jsonb) else task_node_model end
                        where id = ? and owner_id = ?
                        """, attempt, plan != null ? "plan" : stored.note() == null ? "thinking" : "note", plan,
                        suppliedModel.isNull() ? null : suppliedModel.toString(), message, owner);
            }
            return stored;
        });
        var emitter = new SseEmitter(0L);
        Thread.startVirtualThread(() -> {
            try {
                if (turn.result() != null) {
                    JsonNode result = decode(turn.result());
                    if ("plan".equals(result.path("action").asText())) {
                        send(emitter, "done", Map.of("action", "processing"));
                    } else {
                        send(emitter, "done", withDraft(owner, result));
                    }
                } else if (turn.running() && turn.error() == null) {
                    send(emitter, "done", Map.of("action", "processing"));
                } else {
                    JsonNode nodeModel = turn.submitted()
                            ? (turn.nodeModel() == null ? null : decode(turn.nodeModel())) : suppliedModel;
                    JsonNode plan = planning && !turn.submitted() ? manualPlan(turn.text())
                            : turn.plan() == null ? null : decode(turn.plan());
                    run(owner, conversation, turn, session, timeZone, attempt, emitter, nodeModel, plan);
                }
            } finally {
                emitter.complete();
            }
        });
        return emitter;
    }

    private void run(UUID owner, UUID conversation, Turn turn, UUID session, String timeZone,
                     UUID attempt, SseEmitter emitter, JsonNode nodeModel, JsonNode plan) {
        Map<String, Object> result;
        try {
            send(emitter, "ready", Map.of());
            JsonNode note = turn.note() == null ? null : decode(turn.note());
            boolean recoverNote = note != null && turn.error() != null && !note.has("notebookName");
            result = (note == null || recoverNote) && plan == null ? dialogue.respondToMessage(owner, conversation, session, turn.id(), turn.text(),
                    timeZone, stage -> {
                        jdbc.inTenant(owner, sql -> sql.update("""
                                update app.conversation_messages set task_stages = array_append(task_stages, ?)
                                where id = ? and owner_id = ? and task_attempt = ?
                                """, stage, turn.id(), owner, attempt));
                        send(emitter, "stage", stage);
                    }, nodeModel, new NodeReplyStream.LivePreview(delta -> send(emitter, delta == null ? "preview-reset" : "delta",
                            delta == null ? Map.of() : delta), fragment -> send(emitter, "reasoning", fragment))) : Map.of();
            if (result.containsKey("action") && !"reply".equals(result.get("action"))) {
                send(emitter, "preview-reset", Map.of());
            }
            if (recoverNote && !"note".equals(result.get("action"))) {
                throw ApiException.conflict("NOTE_TARGET_UNRESOLVED", "无法恢复原笔记任务，请重新说明要整理的讲解和目标笔记本。");
            }
            if (plan == null && "study".equals(result.get("action"))) {
                plan = mapper.valueToTree(result);
                String intent = mapper.writeValueAsString(plan);
                int updated = jdbc.inTenant(owner, sql -> sql.update("""
                        update app.conversation_messages set task_stage = 'plan', task_plan = cast(? as jsonb)
                        where id = ? and owner_id = ? and task_attempt = ?
                        """, intent, turn.id(), owner, attempt));
                if (updated == 0) return;
            }
            if (plan != null) {
                try {
                    var zone = timeZone == null ? java.time.ZoneOffset.UTC : java.time.ZoneId.of(timeZone);
                    dialogue.enqueueProfileAnalysis(owner, turn.id(), java.time.LocalDate.now(zone));
                } catch (java.time.DateTimeException ignored) {
                    // A malformed client time zone should not prevent the requested plan.
                }
                send(emitter, "stage", "plan");
                completePlan(owner, conversation, turn.id(), attempt, plan, emitter);
                return;
            }
            if ((note == null || recoverNote) && "note".equals(result.get("action"))) {
                var routed = note == null ? mapper.<com.fasterxml.jackson.databind.node.ObjectNode>valueToTree(result)
                        : (com.fasterxml.jackson.databind.node.ObjectNode) note;
                routed.set("notebookName", mapper.valueToTree(result.get("notebookName")));
                note = routed;
                String intent = mapper.writeValueAsString(note);
                int updated = jdbc.inTenant(owner, sql -> sql.update("""
                        update app.conversation_messages set task_stage = 'note', task_note = cast(? as jsonb)
                        where id = ? and owner_id = ? and task_attempt = ?
                        """, intent, turn.id(), owner, attempt));
                if (updated == 0) return;
            }
            if (note != null) {
                send(emitter, "stage", "note");
                UUID termId = note.has("termId") ? UUID.fromString(note.get("termId").asText()) : null;
                var draft = notes.createMessageDraft(owner, conversation, turn.id(), termId,
                        note.path("notebookName").asText(null));
                result = new LinkedHashMap<>(Map.of("action", "note", "noteId", draft.get("noteId"),
                        "usage", note.path("usage")));
                if (draft.containsKey("usage")) result.put("noteUsage", draft.get("usage"));
            }
            String payload = mapper.writeValueAsString(result);
            jdbc.inTenant(owner, sql -> sql.update("""
                    update app.conversation_messages set task_result = cast(? as jsonb), task_stage = null
                    where id = ? and owner_id = ? and task_attempt = ?
                    """, payload, turn.id(), owner, attempt));
        } catch (RuntimeException | JsonProcessingException cause) {
            String message = cause instanceof ApiException error ? error.getMessage() : "这轮任务中断，可以从原消息重试。";
            jdbc.inTenant(owner, sql -> sql.update("""
                    update app.conversation_messages set task_error = ?, task_stage = null
                    where id = ? and owner_id = ? and task_attempt = ?
                    """, message, turn.id(), owner, attempt));
            send(emitter, "done", Map.of("action", "failed", "message", message));
            return;
        }
        send(emitter, "done", withDraft(owner, mapper.valueToTree(result)));
    }

    private JsonNode manualPlan(String goal) {
        return mapper.createObjectNode().put("goal", goal.strip());
    }

    private void completePlan(UUID owner, UUID conversation, UUID source, UUID attempt, JsonNode intent,
                              SseEmitter emitter) throws JsonProcessingException {
        String goal = intent.path("goal").asText();
        UUID handoff = intent.hasNonNull("studyHandoffId") ? UUID.fromString(intent.get("studyHandoffId").asText()) : null;
        var result = GoalService.proposalPayload(goal, handoff, goals.proposeForOwner(owner, goal, conversation, handoff));
        var usage = mapper.createArrayNode();
        if (intent.path("usage").isArray()) intent.path("usage").forEach(usage::add);
        if (result.get("usage") instanceof JsonNode planningUsage) planningUsage.forEach(usage::add);
        result.put("usage", usage);
        result.put("state", "pending");
        result.put("restorable", true);
        result.put("sourceMessageId", source.toString());
        UUID planMessage = UUID.randomUUID();
        String metadata = mapper.writeValueAsString(result);
        String marker = mapper.writeValueAsString(Map.of("action", "plan", "messageId", planMessage));
        boolean committed = jdbc.inTenant(owner, sql -> {
            int updated = sql.update("""
                    update app.conversation_messages set task_result = cast(? as jsonb), task_stage = null
                    where id = ? and owner_id = ? and task_attempt = ?
                    """, marker, source, owner, attempt);
            if (updated != 1) return false;
            conversations.appendMessage(owner, conversation, planMessage, "plan", "路径：" + goal, metadata);
            return true;
        });
        if (committed) {
            result.put("action", "plan");
            result.put("messageId", planMessage.toString());
            send(emitter, "done", result);
        }
    }

    public Map<UUID, Object> tasks(UUID conversation, int messageLimit) {
        UUID owner = TenantContext.require();
        // Read in bounded batches alongside the visible transcript.
        List<Turn> turns = jdbc.inTenant(owner, sql -> sql.query("select " + TASK_COLUMNS + """
                from app.conversation_messages
                where conversation_id = ? and owner_id = ? and task_attempt is not null
                    and id in (
                        select id from app.conversation_messages where conversation_id = ? and owner_id = ?
                        order by created_at desc, id desc limit ?
                    )
                """, READ_TURN, conversation, owner, conversation, owner, messageLimit));
        Map<UUID, Object> result = new LinkedHashMap<>();
        for (Turn turn : turns) {
            Object status;
            if (turn.result() != null) {
                JsonNode output = decode(turn.result());
                status = "note".equals(output.path("action").asText())
                        ? Map.of("state", "completed", "result", withDraft(owner, output))
                        : Map.of("state", "completed");
            } else if (turn.error() != null || !turn.running()) {
                status = Map.of("state", "failed", "message", turn.error() == null
                        ? "这轮任务已中断，可以从原消息重试。" : turn.error());
            } else {
                status = Map.of("state", "running", "stage", turn.stage(), "stages", turn.stages(),
                        "elapsedMs", Math.max(0, turn.elapsedMs()));
            }
            result.put(turn.id(), status);
        }
        return result;
    }

    private JsonNode withDraft(UUID owner, JsonNode result) {
        if (!"note".equals(result.path("action").asText())) return result;
        var output = (com.fasterxml.jackson.databind.node.ObjectNode) result.deepCopy();
        try {
            output.set("draft", mapper.valueToTree(notes.readDraft(owner, UUID.fromString(result.path("noteId").asText()))));
        } catch (ApiException error) {
            if (error.status() != 404) throw error;
        }
        return output;
    }

    private JsonNode decode(String result) {
        try {
            return mapper.readTree(result);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("Invalid dialogue result", error);
        }
    }

    private void send(SseEmitter emitter, String kind, Object value) {
        try {
            emitter.send(SseEmitter.event().name(kind).data(mapper.writeValueAsString(value)));
        } catch (IOException | IllegalStateException ignored) {
            // A disconnected viewer cannot cancel a submitted turn.
        }
    }
}
