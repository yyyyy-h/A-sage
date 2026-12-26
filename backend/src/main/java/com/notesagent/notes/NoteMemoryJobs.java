package com.notesagent.notes;

import com.notesagent.tenant.TenantAwareJdbc;
import com.notesagent.chat.MemoryWriter;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class NoteMemoryJobs {
    public record Job(UUID owner, UUID note, UUID revision, int attempt) {}
    public record Previous(UUID id, String topic, String content, String observedOn) {}
    public record Input(String title, String body, String bodyFormat, String noteDate, String savedDate,
                        List<Previous> previous) {}
    private final JdbcTemplate jdbc;
    private final TenantAwareJdbc tenant;

    private final MemoryWriter writer;

    public NoteMemoryJobs(JdbcTemplate jdbc, TenantAwareJdbc tenant, MemoryWriter writer) {
        this.writer = writer;
        this.jdbc = jdbc;
        this.tenant = tenant;
    }

    public Optional<Job> claim() {
        // The database claims a lease across tenants. It returns only job identifiers, never note content.
        return jdbc.query("select * from app.claim_note_memory()", (row, index) -> new Job(
                row.getObject("owner_id", UUID.class), row.getObject("note_id", UUID.class),
                row.getObject("revision", UUID.class), row.getInt("attempts"))).stream().findFirst();
    }

    public Optional<Input> read(Job job) {
        return tenant.inTenant(job.owner(), sql -> sql.query("""
                select n.title, n.body, n.body_format, (n.created_at at time zone s.memory_zone)::date as note_date,
                       (n.updated_at at time zone s.memory_zone)::date as saved_date
                from app.notes n join app.note_memory_sources s on s.id = n.id and s.owner_id = n.owner_id
                where n.owner_id = ? and n.id = ? and s.memory_revision = ?
                """, (row, index) -> new Input(row.getString("title"), row.getString("body"), row.getString("body_format"),
                row.getString("note_date"), row.getString("saved_date"), List.of()),
                job.owner(), job.note(), job.revision()).stream().findFirst().map(note -> new Input(
                    note.title(), note.body(), note.bodyFormat(), note.noteDate(), note.savedDate(), sql.query("""
                    select m.id, substr(m.memory_key, 8) as topic, m.content, m.observed_on
                    from app.user_memory m join app.note_memory_sources s on s.id = m.origin_note_id and s.owner_id = m.owner_id
                    where m.owner_id = ? and m.origin_note_id <> ? and m.kind = 'recent' and m.state = 'confirmed'
                        and (m.note_revision is null or m.note_revision = s.memory_revision)
                        and m.expires_on >= cast(? as date)
                    order by m.observed_on desc, m.updated_at desc limit 24
                    """, (row, index) -> new Previous(row.getObject("id", UUID.class), row.getString("topic"),
                            row.getString("content"), row.getString("observed_on")),
                    job.owner(), job.note(), note.savedDate()))));
    }

    public void complete(Job job, List<MemoryWriter.NoteSignal> signals) {
        tenant.inTenant(job.owner(), sql -> {
            // Lock in the same order as a note save. A newer note version or a newer lease invalidates this result.
            boolean current = !sql.queryForList("""
                    select n.id from app.notes n join app.note_memory_sources s on s.id = n.id and s.owner_id = n.owner_id
                    where n.owner_id = ? and n.id = ? and s.memory_revision = ? for update of n
                    """, UUID.class, job.owner(), job.note(), job.revision()).isEmpty();
            int claimed = sql.update("""
                    delete from app.note_memory_jobs where owner_id = ? and note_id = ? and revision = ? and attempts = ?
                    """, job.owner(), job.note(), job.revision(), job.attempt());
            if (!current || claimed == 0) return null;
            writer.recordNotes(job.owner(), job.note(), job.revision(), signals);
            return null;
        });
    }

    public void retry(Job job) {
        long delay = Math.min(3600, 10L << Math.min(job.attempt(), 9));
        tenant.inTenant(job.owner(), sql -> sql.update("""
                update app.note_memory_jobs set next_attempt = clock_timestamp() + ? * interval '1 second'
                where owner_id = ? and note_id = ? and revision = ? and attempts = ?
                """, delay, job.owner(), job.note(), job.revision(), job.attempt()));
    }
}
