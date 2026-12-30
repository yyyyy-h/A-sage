package com.notesagent.chat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.notesagent.api.ApiException;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
final class ToolLedger {
    record Event(UUID id, String operation, String fingerprint, String phase) {}
    private final ObjectMapper mapper;

    ToolLedger(ObjectMapper mapper) { this.mapper = mapper; }

    static ApiException denied() {
        return new ApiException(409,"CALL_MISMATCH","工具调用与当前执行记录不符");
    }

    void begin(JdbcTemplate sql, AgentRuns.Run run, Event event) {
        var key = run.key();
        if (event.id()==null || !("read".equals(event.operation()) || "submit".equals(event.operation()))
                || event.fingerprint()==null || !event.fingerprint().matches("[0-9a-f]{64}")) throw denied();
        int created = sql.update("""
                insert into app.tool_calls(owner_id,kind,turn_id,call_id,attempt,operation,fingerprint,state)
                values (?,?,?,?,?,?,?,'RUNNING') on conflict do nothing
                """,key.owner(),key.kind(),key.id(),event.id(),run.attempts(),event.operation(),event.fingerprint());
        if (created != 1) throw denied();
    }

    void validate(JdbcTemplate sql, AgentRuns.Run run, UUID id, String command) {
        var k = run.key();
        if (!Boolean.TRUE.equals(sql.queryForObject("""
                select exists(select 1 from app.tool_calls
                where owner_id=? and kind=? and turn_id=? and call_id=? and attempt=?
                and operation='submit' and state='RUNNING' and fingerprint=encode(sha256(convert_to(?, 'UTF8')), 'hex'))
                """,Boolean.class,k.owner(),k.kind(),k.id(),id,run.attempts(),command))) throw denied();
    }

    // Called inside the same transaction as the workspace change and its undo log.
    void receipt(JdbcTemplate sql, AgentRuns.Run run, UUID id, String command, Map<String,Object> result) {
        var key = run.key();
        int changed = sql.update("""
                update app.tool_calls set receipt=cast(? as jsonb),state=?,finished=clock_timestamp()
                where owner_id=? and kind=? and turn_id=? and call_id=? and attempt=?
                and operation='submit' and state='RUNNING' and fingerprint=encode(sha256(convert_to(?, 'UTF8')), 'hex')
                """,mapper.valueToTree(result).toString(),failed(result) ? "FAILED" : "SUCCEEDED",
                key.owner(),key.kind(),key.id(),id,run.attempts(),command);
        if (changed != 1) throw denied();
    }

    private boolean failed(Map<String,Object> result) {
        return java.util.Set.of("REJECTED","ROLLED_BACK","PARTIAL","FAILED").contains(result.get("status"));
    }

    JsonNode transition(JdbcTemplate sql, AgentRuns.Run run, Event e) {
        var k = run.key();
        if ("begin".equals(e.phase())) {
            begin(sql,run,e);
        } else {
            // A lost ACK can arrive after commit. Preserve that receipt and the time of uncertainty.
            String update = switch (e.phase()) {
                case "unknown" -> "uncertain_at=coalesce(uncertain_at,clock_timestamp()), state=case when state='RUNNING' then 'UNKNOWN' else state end";
                case "reconcile" -> "state='FAILED',finished=clock_timestamp()";
                case "done" -> "state='SUCCEEDED',finished=clock_timestamp()";
                case "failed" -> "state='FAILED',finished=clock_timestamp()";
                default -> throw denied();
            };
            String guard = switch (e.phase()) {
                case "unknown" -> "";
                case "reconcile" -> " and state='UNKNOWN'";
                default -> " and state='RUNNING' and operation='read'";
            };
            sql.update("update app.tool_calls set " + update +
                    " where owner_id=? and kind=? and turn_id=? and call_id=? and attempt=?"+guard,
                    k.owner(),k.kind(),k.id(),e.id(),run.attempts());
        }
        var rows = sql.query("""
                select state,receipt::text from app.tool_calls
                where owner_id=? and kind=? and turn_id=? and call_id=? and attempt=?
                """,(rs,i) -> {
            var value = mapper.createObjectNode().put("state",rs.getString(1));
            if (rs.getString(2)!=null) {
                try { value.set("result",mapper.readTree(rs.getString(2))); }
                catch (java.io.IOException ex) { throw new IllegalStateException(ex); }
            }
            return value;
        },k.owner(),k.kind(),k.id(),e.id(),run.attempts());
        if (rows.isEmpty()) throw denied();
        return rows.getFirst();
    }

    // Holding the run lock fences late commits. No receipt means no local transaction committed.
    void closeOutstanding(JdbcTemplate sql, AgentRuns.Run run) {
        var k = run.key();
        sql.update("""
                update app.tool_calls set state='FAILED', uncertain_at=coalesce(uncertain_at,clock_timestamp()),
                    finished=clock_timestamp()
                where owner_id=? and kind=? and turn_id=? and attempt<=? and state in ('RUNNING','UNKNOWN')
                """,k.owner(),k.kind(),k.id(),run.attempts());
    }
}
