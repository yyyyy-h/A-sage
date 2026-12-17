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

/** Tracks analysis independently of the response and ties each result to a saved learner message. */
@Repository
public class DialogueProfileJobs {
    static final int MAX_ATTEMPTS = 5;
    private static final Set<String> REASONS = Set.of("limit", "format", "current_quote", "basis",
            "revision", "supporting_quote");
    private static final String SOURCE = """
            select conversation_id, content, created_at
            from app.conversation_messages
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
    private final ObjectMapper mapper;

    public DialogueProfileJobs(JdbcTemplate jdbc, TenantAwareJdbc tenant, UserMemory memory, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.tenant = tenant;
        this.memory = memory;
        this.mapper = mapper;
    }

    public void enqueue(UUID owner, UUID message, LocalDate observedOn) {
        if (message == null) return;
        tenant.inTenant(owner, sql -> sql.update("""
                insert into app.dialogue_profile_jobs(message_id, owner_id, observed_on)
                select id, owner_id, ? from app.conversation_messages
                where owner_id = ? and id = ? and role = 'you' and meta->>'sourceNoteId' is null
                    and char_length(btrim(content)) >= 2
                on conflict (message_id) do nothing
                """, observedOn, owner, message));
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
                    select id, role, left(content, 2000) as excerpt from app.conversation_messages
                    where owner_id = ? and conversation_id = ? and role in ('you', 'agent')
                        and (created_at, id) < (?, ?) and meta->>'sourceNoteId' is null
                        and btrim(content) <> ''
                    order by created_at desc, id desc limit 12
                    """, (row, index) -> new Turn(row.getString("id"), row.getString("role"), row.getString("excerpt")),
                    job.owner(), anchor.conversation(), Timestamp.from(anchor.createdAt()), job.message());
            var available = memory.available(job.owner(), job.observedOn());
            var stable = available.stream().filter(entry -> !"recent".equals(entry.kind())).limit(40);
            var statuses = available.stream().filter(entry -> "recent".equals(entry.kind())).limit(8);
            return new Input(anchor.text(), job.message(), recent.reversed(),
                    memory.profileSources(job.owner(), anchor.conversation(), job.message()),
                    stable.map(UserMemory::graphEntry).toList(), statuses.map(UserMemory::graphEntry).toList());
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
            int applied = 0;
            for (JsonNode signal : signals) {
                applied += memory.recordSignal(job.owner(), job.message(), input.text(), job.observedOn(), signal);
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
        return sql.query(SOURCE + (lock ? " for share" : ""), (row, index) -> new Source(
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
