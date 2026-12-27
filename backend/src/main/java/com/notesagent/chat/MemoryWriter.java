package com.notesagent.chat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.notesagent.tenant.TenantAwareJdbc;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Repository;

/** Automatic memory writes join the source job transaction after its lease and revision checks. */
@Repository
public class MemoryWriter {
    private static final Set<String> KINDS = Set.of("preference", "constraint", "interest", "tendency", "recent");
    private final TenantAwareJdbc db;
    private final ObjectMapper mapper;

    public MemoryWriter(TenantAwareJdbc db, ObjectMapper mapper) {
        this.db = db;
        this.mapper = mapper;
    }

    public record NoteSignal(String kind, String topic, String content, String evidence, LocalDate observedOn,
                         LocalDate expiresOn, UUID supersedes) {}

    @org.springframework.transaction.annotation.Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public void recordNotes(UUID owner, UUID note, UUID revision, List<NoteSignal> signals) {
        if (signals.isEmpty()) return;
        db.inTenant(owner, sql -> {
            for (var signal : signals) {
                String key = signal.kind() + ":" + signal.topic();
                sql.update("""
                        insert into app.user_memory as m (id, owner_id, kind, content, state, observed_on, source_note_id,
                            evidence, origin_note_id, memory_key, note_revision, expires_on, supersedes, confirmation_source)
                        select ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, (
                            select prior.id from app.user_memory prior join app.note_memory_sources s
                                on s.id = prior.origin_note_id and s.owner_id = prior.owner_id
                            join app.notes source on source.id = prior.origin_note_id and source.owner_id = prior.owner_id
                            join app.notes current_note on current_note.id = ? and current_note.owner_id = prior.owner_id
                            where prior.id = ? and prior.owner_id = ? and prior.state = 'confirmed' and prior.kind = 'recent'
                                and prior.memory_key = ? and prior.origin_note_id <> current_note.id
                                and (prior.observed_on, source.created_at) < (cast(? as date), current_note.created_at)
                                and prior.note_revision = s.memory_revision
                        ), 'note' where not exists (
                            select 1 from app.user_memory user_choice where user_choice.owner_id = ?
                                and user_choice.origin_note_id = ? and user_choice.kind = ? and user_choice.evidence = ?
                                and (user_choice.note_revision is null or user_choice.state = 'dismissed')
                        )
                        on conflict (owner_id, origin_note_id, memory_key) do update set content = excluded.content,
                            observed_on = excluded.observed_on, evidence = excluded.evidence,
                            note_revision = excluded.note_revision, expires_on = excluded.expires_on,
                            supersedes = excluded.supersedes, updated_at = now()
                        where m.note_revision is not null and m.state <> 'dismissed'
                        """, UUID.randomUUID(), owner, signal.kind(), signal.content(),
                        "recent".equals(signal.kind()) ? "confirmed" : "candidate", signal.observedOn(), note,
                        signal.evidence(), note, key, revision, signal.expiresOn(), note,
                        signal.supersedes(), owner, key, signal.observedOn(), owner, note,
                        signal.kind(), signal.evidence());
            }
            return null;
        });
    }

    int recordSignal(UUID owner, UUID message, String text, LocalDate today, JsonNode signal) {
        String kind = signal.path("kind").asText();
        String content = signal.path("content").asText().strip();
        String evidence = signal.path("evidence").asText().strip();
        if (message == null || !KINDS.contains(kind) || content.isEmpty() || content.length() > 500
                || evidence.length() < 2 || evidence.length() > 240 || !text.contains(evidence)) return 0;
        if ("recent".equals(kind) && signal.path("revises").isTextual()) {
            UUID previous = UUID.fromString(signal.path("revises").asText());
            return db.inTenant(owner, sql -> sql.update("""
                    update app.user_memory set content=?, evidence=?, source_message_id=?, observed_on=?,
                        expires_on=?, state=?, confirmation_source='dialogue', updated_at=now()
                    where id=? and owner_id=? and kind='recent' and state='candidate' and observed_on<=?
                    and not exists(select 1 from app.user_memory other where other.owner_id=? and other.kind='recent'
                        and other.source_message_id is not null and lower(other.content)=lower(?) and other.id<>?)
                    """, content, evidence, message, today, today.plusDays(6),
                    "self_statement".equals(signal.path("basis").asText()) ? "confirmed" : "candidate",
                    previous, owner, today, owner, content, previous));
        }
        if (signal.path("inference").isObject()) {
            return "tendency".equals(kind) ? recordInference(owner, message, today, content, evidence, signal.path("inference")) : 0;
        }
        boolean recent = "recent".equals(kind);
        boolean selfReport = recent && "self_statement".equals(signal.path("basis").asText());
        String state = selfReport || signal.path("explicit").asBoolean() ? "confirmed" : "candidate";
        return db.inTenant(owner, sql -> sql.update("""
                insert into app.user_memory as m
                    (id,owner_id,kind,content,state,observed_on,source_message_id,evidence,supporting_messages,expires_on,confirmation_source)
                values (?,?,?,?,?,?,?,?,array[cast(? as uuid)],?,'dialogue')
                on conflict (owner_id, kind, lower(content))
                    where source_message_id is not null and profile_topic is null do update set
                    supporting_messages = case when cardinality(m.supporting_messages) < 2
                          then array_append(m.supporting_messages, excluded.source_message_id) else m.supporting_messages end,
                    state = excluded.state, confirmation_source = excluded.confirmation_source, observed_on = excluded.observed_on, expires_on = excluded.expires_on,
                    source_message_id = excluded.source_message_id, evidence = excluded.evidence, updated_at = now()
                where m.confirmation_source is distinct from 'user' and excluded.observed_on >= m.observed_on
                    and (m.state = 'candidate' or (m.kind = 'recent' and m.state = 'confirmed'
                    and excluded.state = 'confirmed'))
                    and excluded.source_message_id <> m.source_message_id
                    and not (excluded.source_message_id = any(m.supporting_messages))
                """, UUID.randomUUID(), owner, kind, content, state, today, message, evidence, message, recent ? today.plusDays(6) : null));
    }

    private int recordInference(UUID owner, UUID message, LocalDate today, String content, String evidence, JsonNode signal) {
        String topic = signal.path("topic").asText().strip().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
        var supporting = signal.path("supporting");
        if (topic.length() < 2 || topic.length() > 80 || !supporting.isArray() || supporting.size() > 2) return 0;
        var quotes = new LinkedHashMap<UUID, String>();
        quotes.put(message, evidence);
        for (var item : supporting) {
            String quote = item.path("quote").asText().strip();
            if (quote.length() < 2 || quote.length() > 240) return 0;
            try {
                if (quotes.putIfAbsent(UUID.fromString(item.path("messageId").asText()), quote) != null
                        || quotes.values().stream().filter(quote::equals).count() > 1) return 0;
            } catch (IllegalArgumentException invalidId) {
                return 0;
            }
        }
        return db.inTenant(owner, sql -> {
            lockProfile(sql, owner);
            var sources = quotes.entrySet().stream().map(item -> Map.of(
                    "messageId", item.getKey().toString(), "quote", item.getValue())).toList();
            String sourceJson = mapper.valueToTree(sources).toString();
            Boolean grounded = sql.queryForObject("""
                    select count(*) = ?
                    from jsonb_array_elements(cast(? as jsonb)) item
                    join app.conversation_messages msg on msg.id = cast(item->>'messageId' as uuid)
                    where msg.owner_id = ? and msg.role = 'you' and msg.meta->>'sourceNoteId' is null
                        and strpos(msg.content, item->>'quote') > 0
                    """, Boolean.class, quotes.size(), sourceJson, owner);
            if (!Boolean.TRUE.equals(grounded)) return 0;
            return sql.update("""
                    insert into app.user_memory as m (id, owner_id, kind, content, state, observed_on,
                        source_message_id, supporting_messages, profile_topic, profile_evidence)
                    select ?, ?, 'tendency', ?, 'candidate', ?, ?, array(
                        select cast(item->>'messageId' as uuid) from jsonb_array_elements(cast(? as jsonb)) item
                    ), ?, (select jsonb_agg(item || jsonb_build_object(
                        'claimHash', encode(sha256(convert_to(cast(? as text), 'UTF8')), 'hex')) order by ord)
                        from jsonb_array_elements(cast(? as jsonb)) with ordinality as evidence(item, ord))
                    where not exists (
                        select 1 from app.user_memory prior
                        where prior.owner_id = ? and prior.replaced_by is null
                            and ((prior.kind = 'tendency' and lower(prior.content) = lower(?)) or (prior.profile_topic = ? and prior.state = 'dismissed')
                                or (prior.profile_topic = ? and prior.state = 'confirmed' and prior.observed_on > ?))
                            and prior.state <> 'candidate'
                    )
                    on conflict (owner_id, profile_topic) where profile_topic is not null and state = 'candidate'
                    do update set content = excluded.content, observed_on = excluded.observed_on,
                        source_message_id = excluded.source_message_id, supporting_messages = excluded.supporting_messages,
                        profile_evidence = (select coalesce(jsonb_agg(value order by ord), '[]'::jsonb) from (
                            select distinct on (value->>'messageId') value, ord from
                              jsonb_array_elements(excluded.profile_evidence || m.profile_evidence)
                              with ordinality as evidence(value,ord)
                            where exists(select 1 from app.conversation_messages src where src.id=(value->>'messageId')::uuid
                                and src.owner_id=m.owner_id and strpos(src.content,value->>'quote')>0)
                            order by value->>'messageId', ord
                        ) retained), updated_at = now()
                    where not (excluded.source_message_id = any(m.supporting_messages))
                        and excluded.observed_on >= m.observed_on
                    """, UUID.randomUUID(), owner, content, today, message, sourceJson, topic, content, sourceJson, owner, content, topic, topic, today);
        });
    }

    static void lockProfile(org.springframework.jdbc.core.JdbcTemplate sql, UUID owner) {
        sql.query("select pg_advisory_xact_lock(hashtextextended(?, 90312))", (r, i) -> 0, owner.toString());
    }
}
