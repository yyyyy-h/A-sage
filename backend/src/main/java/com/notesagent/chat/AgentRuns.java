package com.notesagent.chat;

import static com.notesagent.agent.AgentBudget.LIMITS;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.notesagent.api.ApiException;
import com.notesagent.tenant.TenantAwareJdbc;
import java.io.IOException;
import com.fasterxml.jackson.databind.JsonNode;
import com.notesagent.tenant.TenantContext;
import org.springframework.beans.factory.ObjectProvider;
import java.util.concurrent.ConcurrentHashMap;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

@RestController
public final class AgentRuns {
    interface Handler {
        String kind();
        void resume(Run run, TurnHarness emitter) throws IOException;
    }

    private final ObjectProvider<Handler> handlers;
    private final ConcurrentHashMap<UUID,Run> live = new ConcurrentHashMap<>();

    interface Work<T> { T get() throws IOException; }

    <T> T track(Run run, Work<T> operation) throws IOException {
        live.put(run.lease(),run);
        try {
            return operation.get();
        } finally {
            live.remove(run.lease());
        }
    }

    @org.springframework.scheduling.annotation.Scheduled(fixedDelay=5000, initialDelay=5000)
    public void recoverExpired() {
        live.values().forEach(this::renew);
        for (Key key : expired()) {
            Thread.startVirtualThread(() -> {
                TenantContext.set(key.owner());
                try {
                    var handler = handlers.stream().filter(h -> h.kind().equals(key.kind())).findFirst();
                    if (handler.isEmpty()) return;
                    Run run = claim(key);
                    if (run != null) handler.get().resume(run,TurnHarness.background(mapper));
                } catch (Exception e) {
                    org.slf4j.LoggerFactory.getLogger(getClass()).warn("Recovery failed {} {}",key.kind(),e.getClass().getSimpleName());
                } finally {
                    TenantContext.clear();
                }
            });
        }
    }

    record Key(UUID owner, UUID id, String kind) {}
    record Run(Key key, UUID lease, JsonNode request, JsonNode commands, int attempts, boolean stale, String graphState) {
        String graphHeader() { return lease + "/" + (graphState == null ? "" : graphState); }
        boolean exhausted() { return stale || attempts > 3; }
    }

    private final TenantAwareJdbc db;
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    final ToolLedger ledger;

    AgentRuns(TenantAwareJdbc db, JdbcTemplate jdbc, ObjectMapper mapper, ObjectProvider<Handler> handlers, ToolLedger ledger) {
        this.ledger = ledger;
        this.handlers = handlers;
        this.db = db;
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    Run begin(Key key, Object request, ApiException busy) {
        var lease = UUID.randomUUID();
        JsonNode json = mapper.valueToTree(request);
        int created = db.inTenant(key.owner(), sql -> sql.update("""
                insert into app.agent_runs(owner_id,turn_id,kind,lease,request)
                values (?,?,?,?,cast(? as jsonb)) on conflict do nothing
                """, key.owner(), key.id(), key.kind(), lease, json.toString()));
        if (created != 1) throw busy;
        return new Run(key, lease, json, mapper.createArrayNode(), 1, false, null);
    }

    boolean active(UUID owner, UUID id, String kind) {
        return db.readInTenant(owner, sql -> sql.queryForObject(
                "select exists(select 1 from app.agent_runs where owner_id=? and kind=? and (?::uuid is null or turn_id=?))",
                Boolean.class, owner, kind, id, id));
    }

    List<Key> expired() {
        return jdbc.query("select * from app.expired_agent_runs()", (rs,i) ->
                new Key(rs.getObject(1,UUID.class), rs.getObject(2,UUID.class),rs.getString(3)));
    }

    Run claim(Key key) {
        UUID token = UUID.randomUUID();
        return db.inTenant(key.owner(), sql -> {
            Run claimed = sql.query("""
                update app.agent_runs set lease=?, attempts=attempts+1, expires=clock_timestamp()+interval '30 seconds'
                where owner_id=? and turn_id=? and kind=? and expires < clock_timestamp()
                returning request,commands,attempts,started < clock_timestamp()-interval '15 minutes', graph_state::text
                """, (rs,i) -> {
            try {
                return new Run(key, token, mapper.readTree(rs.getString(1)),
                        mapper.readTree(rs.getString(2)),
                        rs.getInt(3),rs.getBoolean(4),rs.getString(5));
            } catch (IOException invalid) { throw new IllegalStateException(invalid); }
        }, token,key.owner(),key.id(),key.kind()).stream().findFirst().orElse(null);
            if (claimed != null) ledger.closeOutstanding(sql,claimed);
            return claimed;
        });
    }

    @PostMapping("/internal/workspace/tool-call")
    public JsonNode toolCall(@RequestHeader("X-Graph-Lease") UUID lease, @RequestBody ToolLedger.Event event) {
        Run run = live.get(lease);
        if (run == null || event.phase()==null) throw ToolLedger.denied();
        return db.inTenant(run.key.owner(),sql -> {
            lock(sql,run);
            return ledger.transition(sql,run,event);
        });
    }

    record GraphState(Integer reads, Integer writes, Boolean retry, Integer rounds, Integer calls,
                      Integer retries, Integer stalls, Long until) {
        GraphState(Integer reads, Integer writes, Boolean retry) {
            this(reads,writes,retry,LIMITS.rounds(),LIMITS.calls(),retry ? LIMITS.retries() : 0,0,null);
        }
        void validate() {
            if (reads==null || writes==null || retry==null || reads<0 || reads>LIMITS.reads()
                    || writes<0 || writes>LIMITS.writes() || rounds==null || rounds<0 || rounds>LIMITS.rounds()
                    || calls==null || calls<0 || calls>LIMITS.calls() || retries==null || retries<0
                    || retries>LIMITS.retries() || stalls==null || stalls<0 || stalls>LIMITS.stalls())
                throw new ApiException(400,"INVALID_STATE","无效的执行状态");
        }
    }

    record Trace(String stage, String label, int elapsedMs, GraphState budget) {}

    @PostMapping("/internal/workspace/trace")
    public void trace(@RequestHeader("X-Graph-Lease") UUID lease, @RequestBody Trace event) {
        Run run = live.get(lease);
        if (run == null || event.budget()==null || event.elapsedMs()<0 || event.label()==null
                || !event.label().matches("[a-zA-Z_]{0,32}") || event.stage()==null ||
                !event.stage().matches("decide|read|submit|retry|recover|unknown|reconciled|done|empty|failed|finish|limit|timeout|stalled|duplicate"))
            throw ToolLedger.denied();
        event.budget().validate();
        db.inTenant(run.key.owner(),sql -> {
            lock(sql,run);
            // A crash during a model call or tool must not restore its consumed quota.
            if (java.util.Set.of("decide","retry","read","submit").contains(event.stage()))
                saveGraph(lease,event.budget());
            return sql.update("""
                    insert into app.agent_trace(owner_id,kind,turn_id,attempt,stage,label,elapsed_ms,budget)
                    values (?,?,?,?,?,?,?,cast(? as jsonb))
                    """,run.key.owner(),run.key.kind(),run.key.id(),run.attempts(),event.stage(),event.label(),
                    event.elapsedMs(),mapper.valueToTree(event.budget()).toString());
        });
    }

    @GetMapping("/api/workspace/trace/{kind}/{id}")
    public java.util.Map<String,Object> traceHistory(@PathVariable String kind, @PathVariable UUID id) {
        UUID owner = TenantContext.require();
        var events = db.readInTenant(owner,sql -> sql.query("""
                select seq,attempt,stage,label,elapsed_ms,budget::text from app.agent_trace
                where owner_id=? and kind=? and turn_id=? order by seq
                """,(rs,i) -> {
            try {
                return java.util.Map.of("seq",rs.getLong(1),"attempt",rs.getInt(2),"stage",rs.getString(3),
                        "label",rs.getString(4),"elapsedMs",rs.getInt(5),"budget",mapper.readTree(rs.getString(6)));
            } catch (IOException ex) { throw new IllegalStateException(ex); }
        },owner,kind,id));
        return java.util.Map.of("limits",LIMITS,"events",events);
    }

    @PostMapping("/internal/workspace/checkpoint")
    public void saveGraph(@RequestHeader("X-Graph-Lease") UUID lease, @RequestBody GraphState state) {
        Run run = live.get(lease);
        if (run == null) throw new ApiException(403,"STALE_RUN","执行已结束");
        state.validate();
        db.inTenant(run.key.owner(),sql -> {
            int changed = sql.update("""
                    update app.agent_runs set graph_state=cast(? as jsonb)
                    where owner_id=? and kind=? and turn_id=? and lease=?
                    and (graph_state is null or (
                        (graph_state->>'reads')::int >= ? and (graph_state->>'writes')::int >= ?
                        and ((graph_state->>'until') is null or (graph_state->>'until')::bigint >= ?)
                        and coalesce((graph_state->>'rounds')::int,?)>=?
                        and coalesce((graph_state->>'calls')::int,?)>=?
                        and coalesce((graph_state->>'retries')::int,?)>=?
                        and ((graph_state->>'retry')::boolean or not ?)))
                    """,mapper.valueToTree(state).toString(),run.key.owner(),run.key.kind(),run.key.id(),
                    lease,state.reads,state.writes,state.until,state.rounds,state.rounds,state.calls,state.calls,state.retries,state.retries,state.retry);
            if (changed != 1) throw new ApiException(409,"STALE_RUN","执行状态已更新");
            return null;
        });
    }

    void renew(Run run) {
        db.inTenant(run.key.owner(), sql -> sql.update("""
                update app.agent_runs set expires=clock_timestamp()+interval '30 seconds'
                where owner_id=? and turn_id=? and kind=? and lease=?
                """,run.key.owner(),run.key.id(),run.key.kind(),run.lease));
    }

    void lock(JdbcTemplate sql, Run run) {
        sql.queryForObject("select lease from app.agent_runs where owner_id=? and turn_id=? and kind=? and lease=? for update",
                UUID.class, run.key.owner(),run.key.id(),run.key.kind(),run.lease);
    }

    void checkpoint(JdbcTemplate sql, Run run, String json) {
        if (sql.update("""
                update app.agent_runs set commands=commands || jsonb_build_array(cast(? as jsonb))
                where owner_id=? and turn_id=? and kind=? and lease=?
                """,json,run.key.owner(),run.key.id(),run.key.kind(),run.lease) != 1) throw new IllegalStateException("Lost lease");
    }

    void finish(JdbcTemplate sql, Run run) {
        int removed = sql.update("delete from app.agent_runs where owner_id=? and turn_id=? and kind=? and lease=?",
                run.key.owner(),run.key.id(),run.key.kind(),run.lease);
        if (removed == 1) ledger.closeOutstanding(sql,run);
    }

    void finish(Run run) {
        db.inTenant(run.key.owner(), sql -> { finish(sql,run); return null; });
    }
}
