package com.notesagent.chat;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.notesagent.api.ApiException;
import com.notesagent.notes.NoteDraftService;
import com.notesagent.tenant.TenantAwareJdbc;
import com.notesagent.tenant.TenantContext;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/** Owns the lifetime of a submitted message independently of its event stream. */
@Service
public class DialogueTurns implements AgentRuns.Handler {
    private final AgentRuns runs;
    private record Request(UUID conversation, String zone) {}
    private record Start(Turn turn, AgentRuns.Run run) {}

    public String kind() { return "dialogue"; }

    private static final String TASK_COLUMNS = """
            id, content, task_started_at > clock_timestamp() - interval '15 minutes' as running,
            (extract(epoch from (clock_timestamp() - task_started_at)) * 1000)::bigint as elapsed_ms,
            task_stage, task_stages, task_note::text, task_result::text, task_error,
            task_attempt is not null as submitted, task_node_model::text
            """;
    private static final RowMapper<Turn> READ_TURN = (row, index) -> new Turn(
            row.getObject("id", UUID.class), row.getString("content"), row.getBoolean("running"),
            row.getLong("elapsed_ms"), row.getString("task_stage"),
            List.of((String[]) row.getArray("task_stages").getArray()),
            row.getString("task_note"), row.getString("task_result"), row.getString("task_error"),
            row.getBoolean("submitted"), row.getString("task_node_model"));
    private record Turn(UUID id, String text, boolean running, long elapsedMs, String stage, List<String> stages,
                        String note, String result, String error, boolean submitted, String nodeModel) {}

    private final TenantAwareJdbc jdbc;
    private final DialogueService dialogue;
    private final NoteDraftService notes;
    private final ObjectMapper mapper;

    public DialogueTurns(TenantAwareJdbc jdbc, DialogueService dialogue, NoteDraftService notes, ObjectMapper mapper, AgentRuns runs) {
        this.runs = runs;
        this.jdbc = jdbc;
        this.dialogue = dialogue;
        this.notes = notes;
        this.mapper = mapper;
    }

    public SseEmitter stream(UUID conversation, UUID message, String timeZone) {
        return stream(conversation, message, timeZone, null);
    }

    public SseEmitter stream(UUID conversation, UUID message, String timeZone,
                             DialogueService.NodeModel requestedModel) {
        UUID owner = TenantContext.require();
        JsonNode suppliedModel = mapper.valueToTree(requestedModel);
        Start start = jdbc.inTenant(owner, sql -> {
            Turn stored = sql.query("select " + TASK_COLUMNS + """
                    from app.conversation_messages
                    where id = ? and conversation_id = ? and owner_id = ? and role = 'you'
                    for update
                    """, READ_TURN, message, conversation, owner).stream().findFirst()
                    .orElseThrow(() -> new ApiException(404, "MESSAGE_NOT_FOUND", "原消息不存在"));
            AgentRuns.Run run = null;
            if (stored.result() == null && (!stored.running() || stored.error() != null)) {
                run = runs.begin(new AgentRuns.Key(owner,message,kind()),new Request(conversation,timeZone),
                        new ApiException(409,"DIALOGUE_BUSY","对话正在恢复"));
                sql.update("""
                        update app.conversation_messages set task_attempt = ?, task_started_at = clock_timestamp(),
                            task_stage = ?, task_stages = '{}', task_error = null,
                            task_node_model = case when task_attempt is null then cast(? as jsonb) else task_node_model end
                        where id = ? and owner_id = ?
                        """, run.lease(), stored.note() == null ? "thinking" : "note",
                        suppliedModel.isNull() ? null : suppliedModel.toString(), message, owner);
            }
            return new Start(stored,run);
        });
        Turn turn = start.turn();
        return TurnHarness.start(owner, mapper, 0L, "DIALOGUE_UNAVAILABLE",
                "对话暂时不可用，请稍后重试。", () -> {}, emitter -> {
            if (turn.result() != null) {
                JsonNode result = decode(turn.result());
                if ("plan".equals(result.path("action").asText())) {
                    emitter.send("done", Map.of("action", "processing"));
                } else {
                    emitter.send("done", withDraft(owner, result));
                }
            } else if (turn.running() && turn.error() == null) {
                emitter.send("done", Map.of("action", "processing"));
            } else {
                JsonNode nodeModel = turn.submitted()
                        ? (turn.nodeModel() == null ? null : decode(turn.nodeModel())) : suppliedModel;
                execute(start.run(),turn,emitter,nodeModel);
            }
        });
    }

    public void resume(AgentRuns.Run run, TurnHarness emitter) throws java.io.IOException {
        UUID owner = run.key().owner();
        var request = mapper.convertValue(run.request(),Request.class);
        Turn turn = jdbc.inTenant(owner, sql -> {
            runs.lock(sql,run);
            var rows = sql.query("select " + TASK_COLUMNS + """
                    from app.conversation_messages where id=? and owner_id=? and conversation_id=?
                    and role='you' and task_result is null and task_error is null for update
                    """,READ_TURN,run.key().id(),owner,request.conversation());
            if (rows.isEmpty() || run.exhausted()) {
                if (!rows.isEmpty()) sql.update("""
                        update app.conversation_messages set task_error=?, task_stage=null
                        where id=? and owner_id=?
                        ""","自动恢复已停止，可以从原消息重试。",run.key().id(),owner);
                runs.finish(sql,run);
                return null;
            }
            sql.update("""
                    update app.conversation_messages set task_attempt=?, task_started_at=clock_timestamp()
                    where id=? and owner_id=?
                    """,run.lease(),run.key().id(),owner);
            return rows.getFirst();
        });
        if (turn != null) execute(run,turn,emitter,turn.nodeModel()==null ? null : decode(turn.nodeModel()));
    }

    private void execute(AgentRuns.Run run, Turn turn, TurnHarness emitter, JsonNode nodeModel) throws java.io.IOException {
        runs.track(run, () -> {
            var request = mapper.convertValue(run.request(),Request.class);
            respond(run,request.conversation(),turn,request.zone(),emitter,nodeModel);
            return null;
        });
    }

    private void respond(AgentRuns.Run run, UUID conversation, Turn turn, String timeZone,
                         TurnHarness emitter, JsonNode nodeModel) {
        UUID owner = run.key().owner();
        UUID attempt = run.lease();
        var writes = new java.util.ArrayList<Runnable>(1);
        Map<String, Object> result;
        try {
            emitter.send("ready", Map.of());
            JsonNode note = turn.note() == null ? null : decode(turn.note());
            boolean recoverNote = note != null && turn.error() != null && !note.has("notebookName");
            result = (note == null || recoverNote) ? dialogue.respondToMessage(owner, conversation, turn.id(), turn.text(),
                    timeZone, stage -> {
                        jdbc.inTenant(owner, sql -> sql.update("""
                                update app.conversation_messages set task_stages = array_append(task_stages, ?)
                                where id = ? and owner_id = ? and task_attempt = ?
                                """, stage, turn.id(), owner, attempt));
                        emitter.send("stage", stage);
                    }, nodeModel, emitter.preview(), writes::add, run.graphHeader()) : Map.of();
            if (result.containsKey("action") && !"reply".equals(result.get("action"))) {
                emitter.send("preview-reset", Map.of());
            }
            if (recoverNote && !"note".equals(result.get("action"))) {
                throw ApiException.conflict("NOTE_TARGET_UNRESOLVED", "无法恢复原笔记任务，请重新说明要整理的讲解和目标笔记本。");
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
                emitter.send("stage", "note");
                UUID termId = note.has("termId") ? UUID.fromString(note.get("termId").asText()) : null;
                var draft = notes.createMessageDraft(owner, conversation, turn.id(), termId,
                        note.path("notebookName").asText(null));
                result = new LinkedHashMap<>(Map.of("action", "note", "noteId", draft.get("noteId"),
                        "usage", note.path("usage")));
                if (draft.containsKey("usage")) result.put("noteUsage", draft.get("usage"));
            }
            String payload = mapper.writeValueAsString(result);
            jdbc.inTenant(owner, sql -> {
                runs.lock(sql,run);
                int changed = sql.update("""
                    update app.conversation_messages set task_result = cast(? as jsonb), task_stage = null
                    where id = ? and owner_id = ? and task_attempt = ?
                    """, payload, turn.id(), owner, attempt);
                if (changed != 1) throw new IllegalStateException("Message disappeared");
                writes.forEach(Runnable::run);
                runs.finish(sql,run);
                return null;
            });
        } catch (RuntimeException | JsonProcessingException cause) {
            String message = cause instanceof ApiException error ? error.getMessage() : "这轮任务中断，可以从原消息重试。";
            jdbc.inTenant(owner, sql -> {
                runs.lock(sql,run);
                sql.update("""
                    update app.conversation_messages set task_error = ?, task_stage = null
                    where id = ? and owner_id = ? and task_attempt = ?
                    """, message, turn.id(), owner, attempt);
                runs.finish(sql,run);
                return null;
            });
            emitter.send("done", Map.of("action", "failed", "message", message));
            return;
        }
        emitter.send("done", withDraft(owner, mapper.valueToTree(result)));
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

}
