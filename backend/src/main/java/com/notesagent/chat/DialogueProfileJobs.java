package com.notesagent.chat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.notesagent.tenant.TenantAwareJdbc;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Tracks analysis independently of the response and ties each result to a saved user message. */
@Repository
public class DialogueProfileJobs {
    static final int MAX_ATTEMPTS = 5;
    private static final Set<String> REASONS = Set.of("limit", "format", "duplicate", "current_quote", "basis",
            "revision", "supporting_quote");
    private static final String SOURCE = """
            select conversation_id, content, created_at
            from app.profile_messages
            where owner_id = ? and id = ? and role = 'you' and meta->>'sourceNoteId' is null
            """;
    record Job(UUID owner, UUID message, LocalDate observedOn, UUID lease, int attempts) {}
    record Turn(String id, String role, String text) {}
    record Input(String text, UUID sourceMessageId, List<Turn> recent, List<Map<String, String>> profileSources,
                 List<Map<String, Object>> userMemory, List<Map<String, Object>> recentStatus) {}
    private record Source(UUID conversation, String text, Instant createdAt) {}

    private final JdbcTemplate jdbc;
    private final TenantAwareJdbc tenant;
    private final UserMemory memory;
    private final MemoryWriter writer;
    private final ObjectMapper mapper;

    public DialogueProfileJobs(JdbcTemplate jdbc, TenantAwareJdbc tenant, UserMemory memory, MemoryWriter writer, ObjectMapper mapper) {
        this.writer = writer;
        this.jdbc = jdbc;
        this.tenant = tenant;
        this.memory = memory;
        this.mapper = mapper;
    }

    public record History(int available, int pending, int processed, int saved, int failed) {}

    private static final String ELIGIBLE = """
            with eligible as (
                select m.id, m.created_at, m.content as words, false as chief
                from app.profile_messages m
                where m.owner_id=? and m.role='you' and m.meta->>'sourceNoteId' is null
                  and not exists (select 1 from app.dialogue_profile_jobs j where j.message_id=m.id)
                  and not exists (select 1 from app.user_memory u where u.owner_id=m.owner_id
                      and (u.source_message_id=m.id or m.id=any(u.supporting_messages)))
                union all
                select id, created_at, words, true from app.profile_history_chief where owner_id=?
            )
            select * from eligible where created_at < ? and char_length(btrim(words)) between 2 and 20000
            """;

    public History history(UUID owner, java.time.ZoneId zone, boolean start) {
        var cutoff = Timestamp.from(LocalDate.now(zone).atStartOfDay(zone).toInstant());
        return tenant.inTenant(owner, sql -> {
            if (start) {
                MemoryWriter.lockProfile(sql, owner);
                sql.update("""
                        update app.dialogue_profile_jobs set outcome='pending', failure_code=null, attempts=0,
                            next_attempt=clock_timestamp(), finished_at=null, diagnostics='{}'
                        where owner_id=? and historical and (outcome='failed'
                            or (outcome='skipped' and failure_code='account_key_required'))
                        """, owner);
                sql.update("""
                        insert into app.profile_message_ids(owner_id,chief_id,answer_length)
                        select ?,id,char_length(words) from app.profile_history_chief
                        where owner_id=? and created_at < ? and char_length(btrim(words)) between 2 and 20000
                        on conflict(owner_id,chief_id) do nothing
                        """,owner,owner,cutoff);
                sql.update("""
                        insert into app.dialogue_profile_jobs(message_id,owner_id,observed_on,historical,queued_at)
                        select id,?,(created_at at time zone ?)::date,true,created_at from (
                        """ + ELIGIBLE + """
                        ) src where not chief order by created_at,id on conflict(message_id) do nothing
                        """,owner,zone.getId(),owner,owner,cutoff);
            }
            return sql.queryForObject("""
                    select (select count(*) from (
                    """ + ELIGIBLE + """
                    ) src), count(*) filter(where outcome='pending'), count(*) filter(where outcome<>'pending'),
                    count(*) filter(where outcome='saved'),count(*) filter(where outcome='failed' or (outcome='skipped' and failure_code='account_key_required'))
                    from app.dialogue_profile_jobs where owner_id=? and historical
                    """,(r,i)->new History(r.getInt(1),r.getInt(2),r.getInt(3),r.getInt(4),r.getInt(5)),
                    owner,owner,cutoff,owner);
        });
    }

    public void enqueue(UUID owner, UUID message, LocalDate observedOn) {
        if (message == null) return;
        tenant.inTenant(owner, sql -> enqueue(sql, owner, message, observedOn));
    }

    void enqueueChief(UUID owner, UUID turn, LocalDate observedOn, String text) {
        // In review replies the saved display also contains the assistant's question.
        boolean review = text.startsWith("【复盘回应 ") && text.indexOf("】") == 42;
        String words = review ? text.substring(43) : text;
        if (words.strip().length() < 2) return;
        tenant.inTenant(owner, sql -> {
            sql.update("""
                    insert into app.profile_message_ids(owner_id,chief_id,answer_length)
                    select owner_id,id,char_length(?) from app.chief_memory_evidence
                    where owner_id=? and id=? and right(question,char_length(?))=?
                      and ((? and review_evidence_id is not null) or (not ? and question=?))
                    on conflict(owner_id,chief_id) do nothing
                    """,words,owner,turn,words,words,review,review,words);
            var ids = sql.queryForList("select id from app.profile_message_ids where owner_id=? and chief_id=?",
                    UUID.class,owner,turn);
            return ids.isEmpty() ? 0 : enqueue(sql,owner,ids.getFirst(),observedOn);
        });
    }

    private static int enqueue(JdbcTemplate sql, UUID owner, UUID message, LocalDate observedOn) {
        return sql.update("""
                insert into app.dialogue_profile_jobs(message_id, owner_id, observed_on)
                select id, owner_id, ? from app.profile_messages
                where owner_id = ? and id = ? and role = 'you' and meta->>'sourceNoteId' is null
                    and char_length(btrim(content)) >= 2
                on conflict (message_id) do nothing
                """, observedOn, owner, message);
    }

    Optional<Job> claim() {
        return jdbc.query("select * from app.claim_dialogue_profile()", (row, index) -> new Job(
                row.getObject("owner_id", UUID.class), row.getObject("message_id", UUID.class),
                row.getObject("observed_on", LocalDate.class), row.getObject("lease_id", UUID.class),
                row.getInt("attempts"))).stream().findFirst();
    }

    Optional<Input> read(Job job) {
        return tenant.readInTenant(job.owner(), sql -> source(sql, job, false).map(anchor -> {
            var recent = sql.query("""
                    select id, role, left(content, 2000) as excerpt from app.profile_messages
                    where owner_id = ? and conversation_id is not distinct from ? and role in ('you', 'agent')
                        and (created_at, id) < (?, ?) and meta->>'sourceNoteId' is null
                        and btrim(content) <> ''
                    order by created_at desc, id desc limit 12
                    """, (row, index) -> new Turn(row.getString("id"), row.getString("role"), row.getString("excerpt")),
                    job.owner(), anchor.conversation(), Timestamp.from(anchor.createdAt()), job.message());
            var profile = memory.snapshot(job.owner(), job.observedOn(), ContextBuilder.Audience.PROFILE, anchor.text());
            return new Input(anchor.text(), job.message(), recent.reversed(),
                    memory.profileSources(job.owner(), anchor.conversation(), job.message()),
                    profile.observations(), profile.status());
        }));
    }

    void complete(Job job, Input input, JsonNode result) {
        JsonNode signals = result.path("memorySignals");
        JsonNode diagnostics = result.path("diagnostics");
        int proposed = count(diagnostics, "proposed");
        int accepted = count(diagnostics, "accepted");
        int rejected = count(diagnostics, "rejected");
        if (!signals.isArray() || accepted > 4 || signals.size() != accepted || proposed - accepted != rejected) {
            throw new IllegalArgumentException("Invalid profile analysis result");
        }
        var safe = mapper.createObjectNode().put("proposed", proposed).put("accepted", accepted).put("rejected", rejected);
        var reasons = safe.putObject("reasons");
        for (String code : REASONS) {
            JsonNode reason = diagnostics.path("reasons").path(code);
            if (reason.isIntegralNumber() && reason.canConvertToInt() && reason.intValue() > 0
                    && reason.intValue() <= rejected) reasons.put(code, reason.intValue());
        }

        tenant.inTenant(job.owner(), sql -> {
            // Delete cascades lock the source before the job. Keep that lock order while saving.
            Optional<Source> anchor = source(sql, job, true);
            if (!currentLease(sql, job)) return null;
            if (anchor.isEmpty() || !anchor.get().text().equals(input.text())) {
                finish(sql, job, "skipped", "source_changed", "{}");
                return null;
            }
            boolean history = Boolean.TRUE.equals(sql.queryForObject(
                    "select historical from app.dialogue_profile_jobs where owner_id=? and message_id=?",
                    Boolean.class,job.owner(),job.message()));
            var decisions=safe.putArray("decisions");
            String status=result.path("reviewStatus").asText();
            safe.put("reviewStatus",Set.of("completed","failed","not_needed").contains(status)?status:"unknown");
            int applied = 0;
            var reviewed = new java.util.HashSet<Integer>();
            if (result.path("stableIndices").isArray()) {
                for (var index : result.path("stableIndices")) if (index.isInt()) reviewed.add(index.intValue());
            }
            for (int i = 0; i < signals.size(); i++) {
                var signal = signals.get(i);
                if (history) {
                    if ("recent".equals(signal.path("kind").asText()) || signal.hasNonNull("revises")) {
                        decisions.addObject().put("outcome","skipped").put("reason",
                                signal.hasNonNull("revises")?"historical_revision":"historical_recent");
                        continue;
                    }
                    // Historical instructions cannot authorize a present-day confirmation.
                    if (signal.isObject()) signal = ((com.fasterxml.jackson.databind.node.ObjectNode)signal).deepCopy().put("explicit",false);
                }
                boolean stable = reviewed.contains(i);
                for (var item : signal.path("inference").path("supporting")) {
                    stable &= input.profileSources().stream().anyMatch(src ->
                            src.get("id").equals(item.path("messageId").asText())
                            && src.get("text").contains(item.path("quote").asText()));
                }
                var decision=writer.decide(job.owner(), job.message(), input.text(), job.observedOn(), signal, stable);
                decisions.addObject().put("outcome",decision.outcome()).put("reason",decision.reason());
                applied += decision.applied();
            }
            safe.put("applied", applied);
            String outcome = applied > 0 ? "saved" : proposed == 0 ? "empty" : accepted == 0 ? "filtered" : "unapplied";
            finish(sql, job, outcome, null, safe.toString());
            return null;
        });
    }

    void skip(Job job, String reason) {
        tenant.inTenant(job.owner(), sql -> finish(sql, job, "skipped", reason, "{}"));
    }

    void retry(Job job, String reason) {
        if (job.attempts() >= MAX_ATTEMPTS) {
            tenant.inTenant(job.owner(), sql -> finish(sql, job, "failed", reason, "{}"));
            return;
        }
        long delay = 10L << job.attempts();
        tenant.inTenant(job.owner(), sql -> sql.update("""
                update app.dialogue_profile_jobs
                set lease_id = null, lease_until = null, next_attempt = clock_timestamp() + ? * interval '1 second',
                    failure_code = ?
                where owner_id = ? and message_id = ? and lease_id = ? and outcome = 'pending'
                """, delay, reason, job.owner(), job.message(), job.lease()));
    }

    private static Optional<Source> source(JdbcTemplate sql, Job job, boolean lock) {
        if (lock) {
            sql.queryForList("""
                    select id from app.conversation_messages where owner_id=? and id=? for share
                    """, UUID.class,job.owner(),job.message());
            sql.queryForList("""
                    select t.id from app.chief_of_staff_turns t join app.profile_message_ids p
                      on p.owner_id=t.owner_id and p.chief_id=t.id
                    where p.owner_id=? and p.id=? for share of t
                    """, UUID.class,job.owner(),job.message());
        }
        return sql.query(SOURCE, (row, index) -> new Source(
                        row.getObject("conversation_id", UUID.class), row.getString("content"),
                        row.getTimestamp("created_at").toInstant()), job.owner(), job.message())
                .stream().findFirst();
    }

    private static boolean currentLease(JdbcTemplate sql, Job job) {
        return !sql.queryForList("""
                select message_id from app.dialogue_profile_jobs
                where owner_id = ? and message_id = ? and lease_id = ? and outcome = 'pending'
                    and lease_until > clock_timestamp()
                for update
                """, UUID.class, job.owner(), job.message(), job.lease()).isEmpty();
    }

    private static int finish(JdbcTemplate sql, Job job, String outcome, String failure, String diagnostics) {
        return sql.update("""
                update app.dialogue_profile_jobs
                set outcome = ?, diagnostics = cast(? as jsonb), failure_code = ?,
                    finished_at = clock_timestamp(), lease_id = null, lease_until = null
                where owner_id = ? and message_id = ? and lease_id = ? and outcome = 'pending'
                """, outcome, diagnostics, failure, job.owner(), job.message(), job.lease());
    }

    private static int count(JsonNode diagnostics, String field) {
        JsonNode value = diagnostics.path(field);
        if (!value.isIntegralNumber() || !value.canConvertToInt() || value.intValue() < 0) {
            throw new IllegalArgumentException("Invalid profile analysis diagnostics");
        }
        return value.intValue();
    }
}
