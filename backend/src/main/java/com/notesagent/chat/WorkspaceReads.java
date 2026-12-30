package com.notesagent.chat;

import static com.notesagent.agent.AgentBudget.LIMITS;

import com.notesagent.agent.ToolHarness;
import com.notesagent.api.ApiException;
import com.notesagent.tenant.TenantAwareJdbc;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.web.bind.annotation.*;

/** A random handle lives only while one authenticated turn is awaiting its model. */
@RestController
public class WorkspaceReads {
    private final TenantAwareJdbc db;
    private final Map<UUID, Lease> active = new ConcurrentHashMap<>();

    private final UserMemory memory;

    public WorkspaceReads(TenantAwareJdbc db, UserMemory memory) {
        this.db = db;
        this.memory = memory;
    }

    final class Lease implements AutoCloseable {
        java.util.Set<String> seen = new java.util.LinkedHashSet<>();
        private volatile boolean onDemand;
        void seed(Map<String,Object> input) {
            onDemand = MemoryPolicy.Scope.ON_DEMAND.name().equals(input.get("memoryScope"));
            seen = EvidenceRefs.annotate(input);
        }

        volatile java.util.function.Function<java.time.LocalDate, ChiefDayPlans.DayView> daySnapshot;
        final UUID key = UUID.randomUUID();
        final UUID owner;
        final ToolHarness tools;
        final AtomicInteger remaining;
        final long start = System.nanoTime();

        final ZoneId zone;
        final UUID current;
        final boolean dialogue;

        Lease(UUID owner, ToolHarness tools, ZoneId zone, UUID current, boolean dialogue) {
            this.zone = zone;
            this.current = current;
            this.dialogue = dialogue;
            this.remaining = new AtomicInteger(LIMITS.reads());
            this.owner = owner;
            this.tools = tools;
        }

        final UUID writeKey = UUID.randomUUID();
        volatile java.util.function.BiFunction<String, UUID, Map<String,Object>> submit;
        volatile int completed;
        final Map<Integer, Submission> submissions = new java.util.HashMap<>();
        record Submission(UUID id, String command, Map<String,Object> result) {}

        @Override public synchronized void close() { active.remove(key, this); submit = null; }
    }

    Lease dialogue(UUID owner, ZoneId zone, UUID current) {
        return register(new Lease(owner, new ToolHarness(ToolHarness.Scope.DIALOGUE), zone, current, true));
    }

    Lease open(UUID owner, ToolHarness tools, ZoneId zone) {
        return register(new Lease(owner, tools, zone, null, false));
    }

    private Lease register(Lease lease) {
        active.put(lease.key, lease);
        return lease;
    }

    @PostMapping("/internal/workspace/submit")
    public Map<String,Object> submit(@RequestHeader("X-Workspace-Read") UUID key,
                                     @RequestHeader("X-Workspace-Write") UUID writeKey,
                                     @RequestHeader("X-Owner-Id") UUID owner,
                                     @RequestHeader(value="X-Workspace-Step", required=false) Integer step,
                                     @RequestHeader(value="X-Tool-Call", required=false) UUID callId,
                                     @RequestBody String command) {
        var lease = active.get(key);
        if (lease == null || lease.dialogue || !lease.owner.equals(owner) || !lease.writeKey.equals(writeKey))
            throw new ApiException(403, "WRITE_DENIED", "本轮未授权操作");
        synchronized (lease) {
            var action = lease.submit;
            if (action == null || System.nanoTime() - lease.start >= LIMITS.seconds() * 1_000_000_000L)
                throw new ApiException(403, "WRITE_DENIED", "操作已结束或过期");
            int index = step == null ? 1 : step;
            var prior = lease.submissions.get(index);
            if (step != null && prior != null && java.util.Objects.equals(prior.id(),callId) && prior.command().equals(command)) return prior.result();
            if (index != lease.completed + lease.submissions.size() + 1 || index > LIMITS.writes() || command.length() > 48000)
                throw new ApiException(403, "WRITE_DENIED", "操作序号无效或超过预算");
            if (index > lease.completed + 1 && !"APPLIED".equals(lease.submissions.get(index - 1).result().get("status")))
                throw new ApiException(403, "WRITE_DENIED", "需要先处理上一步结果");
            try {
                var result = action.apply(command,callId);
                lease.submissions.put(index, new Lease.Submission(callId,command, result));
                return result;
            } catch (RuntimeException failure) {
                lease.submit = null;
                throw failure;
            }
        }
    }

    @PostMapping("/internal/workspace/read")
    public Map<String,Object> read(@RequestHeader("X-Workspace-Read") UUID key,
                                   @RequestHeader("X-Owner-Id") UUID owner,
                                   @RequestBody WorkspaceAction action) {
        if (!action.query()) throw new ApiException(403, "READ_DENIED", "只允许查询");
        try {
            action.validate();
        } catch (IllegalArgumentException invalid) {
            throw new ApiException(400, "INVALID_QUERY", "请核对查询条件");
        }
        var lease = require(key, owner, true);
        var matches = lease.tools.read(ToolHarness.Tool.WORKSPACE_QUERY,
                () -> db.readInTenant(owner, sql -> action.matches(sql, owner)));
        String result = action.describeMatches(matches);
        // Bind the exact draft revision and calendar seen during this turn to the proposal.
        if (lease.daySnapshot != null && action.action().equals("eventList") && action.from() != null
                && (action.to() == null || action.to().equals(action.from())) && action.title() == null) {
            var view = lease.daySnapshot.apply(action.from());
            if (view != null) return Map.of("result", result, "count", matches.size(), "planningDay", action.from(), "dayView", view);
        }
        return Map.of("result", result, "count", matches.size());
    }

    private Lease require(UUID key, UUID owner, boolean workspace) {
        var lease = active.get(key);
        if (lease == null || !lease.owner.equals(owner) || (workspace && lease.dialogue)
                || System.nanoTime() - lease.start >= LIMITS.seconds() * 1_000_000_000L
                || lease.remaining.getAndDecrement() <= 0)
            throw new ApiException(403, "READ_DENIED", "当前查询未获授权");
        return lease;
    }

    public record Search(String source, String text) {}

    @PostMapping("/internal/workspace/context")
    public List<Map<String,Object>> search(@RequestHeader("X-Workspace-Read") UUID key,
                                          @RequestHeader("X-Owner-Id") UUID owner,
                                          @RequestBody Search query) {
        var lease = require(key, owner, false);
        String text = query.text() == null ? "" : query.text().strip();
        if (text.length() < 2 || text.length() > 100 || query.source() == null)
            throw new ApiException(400, "INVALID_QUERY", "请输入 2 至 100 个字符的关键词");
        var rows = lease.tools.read(ToolHarness.Tool.CONTEXT, () -> switch (query.source()) {
            case "overview" -> {
                if (!lease.onDemand || !List.of("profile", "recent").contains(text))
                    throw new ApiException(400, "INVALID_QUERY", "本轮未开放该概览");
                yield memory.searchConfirmed(owner, java.time.LocalDate.now(lease.zone), text, query.source());
            }
            case "memory", "long_term", "recent", "contrast" ->
                    memory.searchConfirmed(owner, java.time.LocalDate.now(lease.zone), text, query.source());
            case "notes", "history" -> excerpts(lease, query.source(), text);
            default -> throw new ApiException(400, "INVALID_SOURCE", "不支持的检索来源");
        });
        String kind = switch (query.source()) {
            case "history" -> lease.dialogue ? "dialogue" : "chief";
            case "notes" -> "note";
            default -> "memory";
        };
        return EvidenceRefs.retrieved(rows, kind, lease.seen);
    }

    private List<Map<String,Object>> excerpts(Lease lease, String source, String text) {
        String records = "notes".equals(source) ? """
                select n.id, n.updated_at as stamp, left(n.title, 150) as title, n.body as body
                from app.notes n left join app.notebooks b on b.owner_id=n.owner_id and b.id=n.notebook_id
                where n.owner_id=? and
                """ + ChiefOfStaff.NOTE_ACCESS : lease.dialogue ? """
                select m.id,m.created_at as stamp,'普通对话' as title,m.content as body
                from app.conversation_messages m join app.conversations c on c.owner_id=m.owner_id and c.id=m.conversation_id
                where m.owner_id=? and m.role='you' and m.meta->>'sourceNoteId' is null
                  and c.current_session_id is null and m.created_at < coalesce(
                    (select created_at from app.conversation_messages where id=? and owner_id=m.owner_id),now())
                """ : """
                select id,created_at as stamp,'幕僚长对话' as title,question as body
                from app.chief_memory_evidence where owner_id=? and review_evidence_id is null
                """;
        String statement = """
                with records as (
                """ + records + """
                ), hits as (
                    select *,strpos(lower(body),lower(?)) as pos from records
                )
                select id, (stamp at time zone ?)::date as day,title,
                    substring(body from greatest(1,pos-120) for 480) as excerpt
                from hits where pos>0 or (? and strpos(lower(title),lower(?))>0)
                order by stamp desc,id limit 6
                """;
        var args = new java.util.ArrayList<Object>();
        args.add(lease.owner);
        if (lease.dialogue && "history".equals(source)) args.add(lease.current);
        args.add(text);
        args.add(lease.zone.getId());
        args.add("notes".equals(source));
        args.add(text);
        return db.readInTenant(lease.owner, sql -> sql.queryForList(statement, args.toArray()));
    }
}
