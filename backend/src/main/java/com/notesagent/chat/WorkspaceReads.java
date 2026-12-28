package com.notesagent.chat;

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

        final UUID key = UUID.randomUUID();
        final UUID owner;
        final ToolHarness tools;
        final AtomicInteger remaining = new AtomicInteger(4);
        final long start = System.nanoTime();

        final ZoneId zone;
        final UUID current;
        final boolean dialogue;

        Lease(UUID owner, ToolHarness tools, ZoneId zone, UUID current, boolean dialogue) {
            this.zone = zone;
            this.current = current;
            this.dialogue = dialogue;
            this.owner = owner;
            this.tools = tools;
        }

        @Override public void close() { active.remove(key, this); }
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

    @PostMapping("/internal/workspace/read")
    public Map<String,String> read(@RequestHeader("X-Workspace-Read") UUID key,
                                   @RequestHeader("X-Owner-Id") UUID owner,
                                   @RequestBody WorkspaceAction action) {
        if (!action.query()) throw new ApiException(403, "READ_DENIED", "只允许查询");
        try {
            action.validate();
        } catch (IllegalArgumentException invalid) {
            throw new ApiException(400, "INVALID_QUERY", "请核对查询条件");
        }
        var lease = require(key, owner, true);
        String result = lease.tools.read(ToolHarness.Tool.WORKSPACE_QUERY,
                () -> db.readInTenant(owner, sql -> action.list(sql, owner)));
        return Map.of("result", result);
    }

    private Lease require(UUID key, UUID owner, boolean workspace) {
        var lease = active.get(key);
        if (lease == null || !lease.owner.equals(owner) || (workspace && lease.dialogue)
                || System.nanoTime() - lease.start >= 150_000_000_000L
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
