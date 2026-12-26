package com.notesagent.chat;

import com.notesagent.auth.AccountModelKeys;
import com.notesagent.tenant.TenantAwareJdbc;
import jakarta.annotation.PreDestroy;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

/** Recheck live sources before every reuse. Only derived observations are cached, never a second profile. */
@Service
public class RecentSituation {
    record Source(UUID id, String kind, LocalDate day, String text) {
        String ref() { return EvidenceRefs.key(kind, id); }
        Map<String,String> payload() {
            return Map.of("kind", kind, "day", day.toString(), "text", text, "sourceRef", ref());
        }
    }
    record Ref(int index, String quote) {}
    record Insight(String kind, String text, List<Ref> evidence) {}
    record Result(List<Insight> items) {}
    public record Evidence(String kind, LocalDate day, String quote, @com.fasterxml.jackson.annotation.JsonIgnore String ref) {}
    public record Item(String kind, String text, List<Evidence> evidence) {}
    public record View(String state, Instant updatedAt, List<Item> items) {}
    private record Cached(String fingerprint, View view) {}

    private final TenantAwareJdbc db;
    private final AccountModelKeys keys;
    private final RestClient agent;
    private final boolean enabled;
    private final Set<UUID> running = ConcurrentHashMap.newKeySet();
    private final Map<UUID, Cached> cache = Collections.synchronizedMap(new LinkedHashMap<>(128, .75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<UUID, Cached> entry) { return size() > 256; }
    });
    private final ExecutorService worker = new ThreadPoolExecutor(2, 2, 30, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(32), Thread.ofPlatform().daemon().name("profile-situation-", 0).factory());

    public RecentSituation(TenantAwareJdbc db, AccountModelKeys keys, @Value("${agent.base-url}") String baseUrl,
                           @Value("${agent.timeout-seconds:60}") int timeout, @Value("${agent.enabled:false}") boolean enabled) {
        this.db = db;
        this.enabled = enabled;
        this.keys = keys;
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(3));
        factory.setReadTimeout(Duration.ofSeconds(2L * timeout + 5));
        agent = RestClient.builder().requestFactory(factory).baseUrl(baseUrl).build();
    }

    @PreDestroy void close() { worker.shutdownNow(); }

    List<Source> sources(UUID owner, LocalDate today, ZoneId zone) {
        var start = today.minusDays(6);
        var end = today.plusDays(1);
        return db.readInTenant(owner, sql -> sql.query("""
            with bounds as (select ?::uuid uid, ?::date lo, ?::date hi, ?::text tz),
            evidence as (
              (select n.id, 'note' kind, (n.updated_at at time zone tz)::date as observed_day,
                      left(n.title,150)||' · '||left(n.body,2400) body
               from bounds, app.notes n left join app.notebooks b on b.id=n.notebook_id and b.owner_id=n.owner_id
               where n.owner_id=uid and n.deleted_at is null and n.status='active'
                 and coalesce(n.personal_context,b.use_for_personal_context,false)
                 and (n.updated_at at time zone tz)::date >= lo and (n.updated_at at time zone tz)::date < hi
               order by n.updated_at desc,n.id limit 12)
              union all
              (select m.id,'dialogue',(m.created_at at time zone tz)::date,left(m.content,800)
               from bounds,app.conversation_messages m where m.owner_id=uid and m.role='you'
                 and m.meta->>'sourceNoteId' is null and length(trim(m.content))>=2
                 and (m.created_at at time zone tz)::date>=lo and (m.created_at at time zone tz)::date<hi
               order by m.created_at desc,m.id limit 32)
              union all
              (select c.id,'chief',(c.created_at at time zone tz)::date,left(c.question,800)
               from bounds,app.chief_memory_evidence c where c.owner_id=uid and length(trim(c.question))>=2
                 and (c.created_at at time zone tz)::date>=lo and (c.created_at at time zone tz)::date<hi
               order by c.created_at desc,c.id limit 12)
              union all
              (select e.id,'calendar',e.starts_at::date,concat(e.title,' ',e.starts_at,'–',e.ends_at,
                    ' 反馈：',coalesce(e.outcome,'未记录'),' 实际分钟：',coalesce(e.actual_minutes::text,'未知'))
               from bounds,app.workspace_events e where e.owner_id=uid and e.starts_at>=lo and e.starts_at<hi+7
               order by (e.outcome is null),abs(e.starts_at::date-(hi-1)),e.starts_at,e.id limit 40)
              union all
              (select e.id,'change',(h.recorded_at at time zone tz)::date,
                     concat(e.title,' 从 ',h.snapshot->>'before',' 调整到 ',h.snapshot->>'after')
               from bounds,app.planning_history h join app.workspace_events e
                 on e.owner_id=h.owner_id and e.id::text=h.snapshot->>'id'
               where h.owner_id=uid and h.kind='edit' and (h.recorded_at at time zone tz)::date>=lo
                 and (h.recorded_at at time zone tz)::date<hi
               order by h.recorded_at desc,e.id limit 16)
              union all
              select r.evidence_id,'reflection',r.day,left(r.reflection,1600)
              from bounds,app.daily_reviews r where r.owner_id=uid and r.day>=lo and r.day<hi
                and not r.dismissed and trim(r.reflection)<>''
            ) select * from evidence order by observed_day desc,kind,id,body
            """, (rs,i) -> new Source(rs.getObject(1, UUID.class), rs.getString(2),
                rs.getObject(3, LocalDate.class), rs.getString(4)), owner,start,end,zone.getId()));
    }

    static String fingerprint(LocalDate day, List<Source> sources) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            digest.update(day.toString().getBytes(StandardCharsets.UTF_8));
            for (var source : sources) {
                digest.update(source.toString().getBytes(StandardCharsets.UTF_8));
                digest.update((byte) 0);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    public View read(UUID owner, LocalDate today, ZoneId zone, UUID current, boolean force) {
        if (!enabled) return new View("unavailable", null, List.of());
        var sources = sources(owner, today, zone);
        if (sources.isEmpty()) {
            cache.remove(owner);
            return new View("empty", null, List.of());
        }
        var hash = fingerprint(today, sources);
        // While refreshing, a poll must not see a previous success or cached failure.
        if (running.contains(owner)) return new View("updating", null, List.of());
        var cached = cache.get(owner);
        var now = Instant.now();
        boolean matches = cached != null && hash.equals(cached.fingerprint());
        if (matches && !force && ("ready".equals(cached.view().state())
                || cached.view().updatedAt().isAfter(now.minusSeconds(120)))) return cached.view();
        // A new question can use the immediately preceding snapshot while its replacement is built.
        boolean previous = current != null && cached != null && "ready".equals(cached.view().state())
                && cached.fingerprint().equals(fingerprint(today, sources.stream()
                .filter(s -> !"dialogue".equals(s.kind()) || !current.equals(s.id())).toList()));
        if (!force && current != null && cached != null && cached.view().updatedAt().isAfter(now.minusSeconds(300))) {
            return previous ? cached.view() : new View("pending", null, List.of());
        }
        if (running.add(owner)) {
            try {
                worker.execute(() -> refresh(owner, today, zone, hash));
            } catch (RejectedExecutionException e) {
                running.remove(owner);
                return new View("unavailable", null, List.of());
            }
        }
        if (previous) return cached.view();
        return new View("updating", null, List.of());
    }

    private void refresh(UUID owner, LocalDate day, ZoneId zone, String hash) {
        try {
            var rows = sources(owner, day, zone);
            if (!hash.equals(fingerprint(day, rows))) return;
            var result = agent.post().uri("/internal/profile-analysis/situation")
                    .headers(h -> keys.forward(h, owner)).body(Map.of(
                            "today", day.toString(), "sources", rows.stream().map(Source::payload).toList()))
                    .retrieve().body(Result.class);
            var items = result.items().stream().map(item -> new Item(item.kind(), item.text(),
                    item.evidence().stream().map(ref -> {
                        var row = rows.get(ref.index());
                        if (!row.text().contains(ref.quote())) throw new IllegalArgumentException();
                        return new Evidence(row.kind(), row.day(), ref.quote(), row.ref());
                    }).toList())).toList();
            if (hash.equals(fingerprint(day, sources(owner, day, zone)))) {
                cache.put(owner, new Cached(hash, new View("ready", Instant.now(), items)));
            }
        } catch (RuntimeException failure) {
            int status = failure instanceof org.springframework.web.client.RestClientResponseException http
                    ? http.getStatusCode().value() : 0;
            org.slf4j.LoggerFactory.getLogger(getClass()).warn("近况整理失败，类型 {}，上游状态 {}",
                    failure.getClass().getSimpleName(), status);
            String state = status == 422 ? "invalidInput" :
                    failure instanceof com.notesagent.api.ApiException api && "ACCOUNT_KEY_REQUIRED".equals(api.code())
                            ? "missingKey" : "unavailable";
            cache.put(owner, new Cached(hash, new View(state, Instant.now(), List.of())));
        } finally { running.remove(owner); }
    }

    void contribute(Map<String,Object> input, UUID owner, LocalDate day, ZoneId zone, UUID current) {
        try {
            var view = read(owner, day, zone, current, false);
            if (!view.items().isEmpty()) input.put("situation", view.items().stream()
                    .map(i -> Map.of("kind", i.kind(), "text", i.text(),
                            "evidenceRefs", i.evidence().stream().map(Evidence::ref).distinct().toList())).toList());
        } catch (RuntimeException unavailable) {
            // The live turn can proceed without this optional snapshot.
        }
    }
}
