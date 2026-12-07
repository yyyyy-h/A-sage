package com.notesagent.chat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.notesagent.api.ApiException;
import com.notesagent.tenant.TenantAwareJdbc;
import com.notesagent.notes.Note;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Repository;

@Repository
public class UserMemory {
    private static final Set<String> KINDS = Set.of("preference", "constraint", "interest", "tendency", "recent");
    private static final String VISIBLE = """
            and (m.source_note_id is null or exists (
                select 1 from app.notes n left join app.notebooks b on b.id = n.notebook_id and b.owner_id = n.owner_id
                where n.id = m.source_note_id and n.owner_id = m.owner_id
                    and n.deleted_at is null and n.status = 'active'
                    and coalesce(n.personal_context, b.use_for_personal_context, false)
            ))
            and (m.note_revision is null or exists (
                select 1 from app.note_memory_sources s where s.id = m.source_note_id and s.owner_id = m.owner_id
                    and s.memory_revision = m.note_revision
            ))
            and (m.profile_topic is null or profile.has_all_quotes)
            """;
    private static final String SUPERSEDED = """
            (m.note_revision is not null and exists (select 1 from app.user_memory newer
                join app.note_memory_sources source on source.id = newer.origin_note_id and source.owner_id = newer.owner_id
                where newer.owner_id = m.owner_id and newer.supersedes = m.id and newer.state = 'confirmed'
                    and newer.kind = 'recent'
                    and (newer.note_revision is null or newer.note_revision = source.memory_revision)))
            """;
    private static final String SELECT = """
            select m.id, m.kind, m.content, m.state, m.observed_on, m.source_note_id, m.source_message_id,
                m.evidence, n.title as note_title, msg.conversation_id, m.expires_on, m.note_revision,
                m.note_revision is not null as automatic, m.profile_topic, profile.quotes,
            """ + SUPERSEDED + " as superseded " + """
            from app.user_memory m left join app.notes n on n.id = m.source_note_id and n.owner_id = m.owner_id
            left join app.conversation_messages msg on msg.id = m.source_message_id and msg.owner_id = m.owner_id
            left join lateral (
                select count(*) > 0 and count(*) = jsonb_array_length(m.profile_evidence) as has_all_quotes,
                    jsonb_agg(jsonb_build_object('messageId', source.id, 'conversationId', source.conversation_id,
                        'createdAt', source.created_at, 'quote', item.value->>'quote',
                        'precedingReply', (select case when previous.role='agent' then left(previous.content,400) end from app.conversation_messages previous
                            where previous.owner_id=source.owner_id and previous.conversation_id=source.conversation_id
                                and (previous.created_at, previous.id)<(source.created_at, source.id)
                            order by previous.created_at desc, previous.id desc limit 1)) order by item.ordinality) as quotes
                from jsonb_array_elements(m.profile_evidence) with ordinality as item(value, ordinality)
                join app.conversation_messages source on source.id = cast(item.value->>'messageId' as uuid)
                    and source.owner_id = m.owner_id and source.role = 'you'
                    and source.meta->>'sourceNoteId' is null
                    and strpos(source.content, item.value->>'quote') > 0
                where m.profile_topic is not null
            ) profile on m.profile_topic is not null
            where m.owner_id = ? and m.state <> 'dismissed'
                and (m.evidence is null or m.source_message_id is not null or m.origin_note_id is not null)
            """;
    public record Entry(UUID id, String kind, String content, String state, LocalDate observedOn,
                        UUID sourceNoteId, String sourceNoteTitle, UUID sourceMessageId, UUID conversationId, String evidence,
                        LocalDate expiresOn, boolean automatic, boolean superseded,
                        String profileTopic, JsonNode profileSources,
                        @com.fasterxml.jackson.annotation.JsonIgnore UUID noteRevision) {}

    private final TenantAwareJdbc db;
    private final ObjectMapper mapper;
    private final ProfileRecall recall;

    public UserMemory(TenantAwareJdbc db, ObjectMapper mapper, ProfileRecall recall) {
        this.db = db;
        this.mapper = mapper;
        this.recall = recall;
    }

    public List<Entry> relevant(UUID owner, LocalDate today, String question) {
        return recall.rank(owner, question, available(owner, today));
    }

    public void addNodeContext(Map<String, Object> body, List<Entry> ranked) {
        var stable = ranked.stream().filter(e -> !"recent".equals(e.kind())).toList();
        var recent = ranked.stream().filter(e -> "recent".equals(e.kind())).toList();
        body.put("userMemory", stable.stream().limit(40).map(UserMemory::graphEntry).toList());
        body.put("recentStatus", recent.stream().limit(8).map(UserMemory::graphEntry).toList());
        if (stable.size() > 40 || recent.size() > 8) {
            body.put("profilePool", ranked.stream().map(UserMemory::graphEntry).toList());
        }
    }

    private List<Entry> available(UUID owner, LocalDate today) {
        return db.readInTenant(owner, sql -> sql.query(SELECT + VISIBLE + """
                and (m.state = 'confirmed' or (m.state = 'candidate' and m.source_message_id is not null
                    and (m.kind = 'recent' or m.profile_topic is not null)))
                and (m.kind <> 'recent' or (not
                """ + SUPERSEDED + """
                    and coalesce(cast(? as date), current_date) between m.observed_on and coalesce(m.expires_on, m.observed_on + 14)))
                order by m.observed_on desc, m.updated_at desc, m.id
                """, this::read, owner, today));
    }

    public Map<String, Object> settings(UUID owner) {
        return Map.of("entries", db.inTenant(owner, sql -> sql.query(SELECT + VISIBLE
                        + " order by m.updated_at desc, m.id", this::read, owner)),
                "notebookIds", db.inTenant(owner, sql -> sql.query("""
                        select id from app.notebooks where owner_id = ? and use_for_personal_context order by id
                        """, (r, i) -> r.getObject(1, UUID.class), owner)),
                "automaticNotebookIds", db.inTenant(owner, sql -> sql.query("""
                        select id from app.notebooks where owner_id = ? and auto_update_memory order by id
                        """, (r, i) -> r.getObject(1, UUID.class), owner)));
    }

    public List<Entry> confirmed(UUID owner) {
        return db.inTenant(owner, sql -> sql.query(SELECT + VISIBLE + """
                and m.state = 'confirmed' and m.kind <> 'recent'
                order by m.observed_on desc, m.updated_at desc, m.id limit 40
                """, this::read, owner));
    }

    public List<Entry> confirmedRecent(UUID owner, LocalDate today) {
        return db.inTenant(owner, sql -> sql.query(SELECT + VISIBLE + """
                and m.state = 'confirmed' and m.kind = 'recent' and not
                """ + SUPERSEDED + """
                and m.observed_on <= coalesce(cast(? as date), timezone(coalesce(n.memory_zone, 'UTC'), now())::date)
                and coalesce(m.expires_on, m.observed_on + 14) >=
                    coalesce(cast(? as date), timezone(coalesce(n.memory_zone, 'UTC'), now())::date)
                order by m.observed_on desc, m.updated_at desc, m.id limit 40
                """, this::read, owner, today, today));
    }

    public List<Map<String, Object>> recentContext(UUID owner, LocalDate today) {
        return confirmedRecent(owner, today).stream().limit(8).map(UserMemory::agentContext).toList();
    }

    public static Map<String, Object> agentContext(Entry entry) {
        var item = new java.util.LinkedHashMap<String, Object>();
        item.put("kind", entry.kind());
        if ("candidate".equals(entry.state())) item.put("preliminary", true);
        item.put("content", entry.content());
        item.put("observedOn", entry.observedOn().toString());
        if (entry.expiresOn() != null) item.put("expiresOn", entry.expiresOn().toString());
        if (entry.sourceNoteId() != null) {
            item.put("noteId", entry.sourceNoteId());
            item.put("noteTitle", entry.sourceNoteTitle());
        }
        return item;
    }

    public static Map<String, Object> graphEntry(Entry entry) {
        var item = agentContext(entry);
        item.put("memoryId", entry.id());
        if (entry.sourceMessageId() != null) item.put("messageId", entry.sourceMessageId());
        if (entry.noteRevision() != null) item.put("sourceVersion", entry.noteRevision());
        if (entry.profileTopic() != null) {
            item.put("profileTopic", entry.profileTopic());
            var conversations = new java.util.HashSet<String>();
            if (entry.profileSources() != null) entry.profileSources().forEach(q -> conversations.add(q.path("conversationId").asText()));
            item.put("evidenceConversationCount", conversations.size());
        }
        return item;
    }

    public List<Map<String, String>> profileSources(UUID owner, UUID conversation, UUID message) {
        return db.readInTenant(owner, sql -> sql.query("""
                with anchor as (
                    select id, created_at from app.conversation_messages
                    where id = ? and owner_id = ? and conversation_id = ?
                )
                select id, excerpt from (
                    (select m.id, left(m.content, 800) as excerpt, m.created_at, 0 as priority
                     from app.conversation_messages m cross join anchor a
                     where m.owner_id = ? and m.conversation_id = ? and m.role = 'you'
                        and (m.created_at, m.id) < (a.created_at, a.id)
                        and m.meta->>'sourceNoteId' is null and length(trim(m.content)) >= 2
                     order by m.created_at desc, m.id desc limit 8)
                    union all
                    (select m.id, left(m.content, 800), m.created_at, 1
                     from app.conversation_messages m cross join anchor a
                     where m.owner_id = ? and m.conversation_id <> ? and m.role = 'you'
                        and (m.created_at, m.id) < (a.created_at, a.id)
                        and m.meta->>'sourceNoteId' is null and length(trim(m.content)) >= 2
                     order by m.created_at desc, m.id desc limit 4)
                ) evidence order by priority, created_at desc, id desc
                """, (r, i) -> Map.of("id", r.getString("id"), "text", r.getString("excerpt")),
                message, owner, conversation, owner, conversation, owner, conversation));
    }

    public List<Map<String, Object>> nodeRecentContext(UUID owner, LocalDate today) {
        return confirmedRecent(owner, today).stream().limit(8).map(UserMemory::graphEntry).toList();
    }

    public List<Map<String, Object>> graphContext(UUID owner) {
        return java.util.stream.Stream.concat(confirmed(owner).stream(), confirmedRecent(owner, null).stream())
                .map(UserMemory::graphEntry).toList();
    }

    public boolean hasPersonalNotebooks(UUID owner) {
        return db.inTenant(owner, sql -> sql.queryForObject("""
                select exists(select 1 from app.notebooks where owner_id = ? and use_for_personal_context)
                    or exists(select 1 from app.notes where owner_id = ? and personal_context = true
                        and deleted_at is null and status = 'active')
                """, Boolean.class, owner, owner));
    }

    public boolean allowsPersonalNote(Note note) {
        return Boolean.TRUE.equals(db.inTenant(note.ownerId(), sql -> sql.queryForObject("""
                select exists(select 1 from app.notes n left join app.notebooks b on b.id = n.notebook_id
                    and b.owner_id = n.owner_id
                    where n.id = ? and n.owner_id = ? and n.deleted_at is null and n.status = 'active'
                    and coalesce(n.personal_context, b.use_for_personal_context, false))
                """, Boolean.class, note.id(), note.ownerId())));
    }

    public void setNote(UUID owner, UUID note, Boolean enabled) {
        if (db.inTenant(owner, sql -> sql.update("""
                update app.notes set personal_context = ? where id = ? and owner_id = ?
                    and deleted_at is null and status = 'active'
                """, enabled, note, owner)) == 0) throw missing();
    }

    public void setNotebook(UUID owner, UUID notebook, boolean enabled) {
        if (db.inTenant(owner, sql -> sql.update("""
                update app.notebooks set use_for_personal_context = ? where id = ? and owner_id = ?
                """, enabled, notebook, owner)) == 0) throw missing();
    }

    public void setAutomaticNotebook(UUID owner, UUID notebook, boolean enabled) {
        if (db.inTenant(owner, sql -> sql.update("""
                update app.notebooks set auto_update_memory = ? where owner_id = ? and id = ?
                """, enabled, owner, notebook)) == 0) throw missing();
    }

    public void pauseAutomaticNote(UUID owner, UUID note, boolean paused) {
        if (db.inTenant(owner, sql -> sql.update("""
                update app.notes set auto_memory_paused = ? where owner_id = ? and id = ? and deleted_at is null
                """, paused, owner, note)) == 0) throw missing();
    }

    public void save(UUID owner, UUID id, String kind, String content, LocalDate observedOn, UUID note) {
        db.inTenant(owner, sql -> {
            if (id != null) {
                lockProfile(sql, owner);
                if (sql.query(SELECT + " and m.id = ? and (m.profile_topic is null or profile.has_all_quotes)",
                        this::read, owner, id).isEmpty()) throw missing();
            }
            if (note != null && !Boolean.TRUE.equals(sql.queryForObject("""
                    select exists(select 1 from app.notes n left join app.notebooks b on b.id = n.notebook_id
                        and b.owner_id = n.owner_id
                        where n.id = ? and n.owner_id = ? and n.deleted_at is null and n.status = 'active'
                        and coalesce(n.personal_context, b.use_for_personal_context, false))
                    """, Boolean.class, note, owner))) throw missing();
            if (id == null) {
                sql.update("""
                        insert into app.user_memory(id,owner_id,kind,content,state,observed_on,source_note_id)
                        values (?,?,?,?,'confirmed',?,?)
                        """, UUID.randomUUID(), owner, kind, content.strip(), observedOn, note);
            } else if (sql.update("""
                    update app.user_memory set kind = ?, content = ?, state = 'confirmed', observed_on = ?,
                        source_note_id = ?, note_revision = null,
                        expires_on = case when ? <> 'recent' then null when observed_on = ? then expires_on
                            when origin_note_id is not null then cast(? as date) + 6 else null end,
                        updated_at = now()
                    where id = ? and owner_id = ? and state <> 'dismissed'
                    """, kind, content.strip(), observedOn, note, kind, observedOn, observedOn, id, owner) == 0) throw missing();
            if (id != null) {
                sql.update("""
                        update app.user_memory older set state = 'dismissed', evidence = null,
                            profile_evidence = '[]'::jsonb, updated_at = now()
                        from app.user_memory selected
                        where selected.id = ? and selected.owner_id = ? and selected.profile_topic is not null
                            and older.owner_id = selected.owner_id and older.profile_topic = selected.profile_topic
                            and older.state = 'confirmed' and older.id <> selected.id
                        """, id, owner);
            }
            return null;
        });
    }

    public void remove(UUID owner, UUID id) {
        if (db.inTenant(owner, sql -> sql.update("""
                update app.user_memory set state = 'dismissed',
                    profile_evidence = '[]'::jsonb,
                    evidence = case when origin_note_id is null then null else evidence end, updated_at = now()
                where id = ? and owner_id = ? and state <> 'dismissed'
                """, id, owner)) == 0) throw missing();
    }

    public void recordReplySignals(UUID owner, UUID message, String text, LocalDate today, JsonNode reply) {
        recordSignal(owner, message, text, today, reply.path("memorySignal"));
        for (var signal : reply.path("memorySignals")) recordSignal(owner, message, text, today, signal);
    }

    public void recordSignal(UUID owner, UUID message, String text, LocalDate today, JsonNode signal) {
        String kind = signal.path("kind").asText();
        String content = signal.path("content").asText().strip();
        String evidence = signal.path("evidence").asText().strip();
        if (message == null || !KINDS.contains(kind) || content.isEmpty() || content.length() > 500
                || evidence.length() < 2 || evidence.length() > 240 || !text.contains(evidence)) return;
        if ("recent".equals(kind) && signal.path("revises").isTextual()) {
            UUID previous = UUID.fromString(signal.path("revises").asText());
            db.inTenant(owner, sql -> sql.update("""
                    update app.user_memory set content=?, evidence=?, source_message_id=?, observed_on=?,
                        expires_on=?, state=?, updated_at=now()
                    where id=? and owner_id=? and kind='recent' and state='candidate' and observed_on<=?
                    and not exists(select 1 from app.user_memory other where other.owner_id=? and other.kind='recent'
                        and other.source_message_id is not null and lower(other.content)=lower(?) and other.id<>?)
                    """, content, evidence, message, today, today.plusDays(6),
                    "self_statement".equals(signal.path("basis").asText()) ? "confirmed" : "candidate",
                    previous, owner, today, owner, content, previous));
            return;
        }
        if (signal.path("inference").isObject()) {
            if ("tendency".equals(kind)) recordInference(owner, message, today, content, evidence, signal.path("inference"));
            return;
        }
        boolean recent = "recent".equals(kind);
        boolean selfReport = recent && "self_statement".equals(signal.path("basis").asText());
        String state = selfReport || signal.path("explicit").asBoolean() ? "confirmed" : "candidate";
        db.inTenant(owner, sql -> sql.update("""
                insert into app.user_memory as m
                    (id,owner_id,kind,content,state,observed_on,source_message_id,evidence,supporting_messages,expires_on)
                values (?,?,?,?,?,?,?,?,array[cast(? as uuid)],?)
                on conflict (owner_id, kind, lower(content))
                    where source_message_id is not null and profile_topic is null do update set
                    supporting_messages = case when cardinality(m.supporting_messages) < 2
                          then array_append(m.supporting_messages, excluded.source_message_id) else m.supporting_messages end,
                    state = excluded.state, observed_on = excluded.observed_on, expires_on = excluded.expires_on,
                    source_message_id = excluded.source_message_id, evidence = excluded.evidence, updated_at = now()
                where (m.state = 'candidate' or (m.kind = 'recent' and m.state = 'confirmed'
                    and excluded.state = 'confirmed' and excluded.observed_on >= m.observed_on))
                    and excluded.source_message_id <> m.source_message_id
                    and not (excluded.source_message_id = any(m.supporting_messages))
                """, UUID.randomUUID(), owner, kind, content, state, today, message, evidence, message, recent ? today.plusDays(6) : null));
    }

    private void recordInference(UUID owner, UUID message, LocalDate today, String content, String evidence, JsonNode signal) {
        String topic = signal.path("topic").asText().strip().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
        var supporting = signal.path("supporting");
        if (topic.length() < 2 || topic.length() > 80 || !supporting.isArray() || supporting.size() > 2) return;
        var quotes = new LinkedHashMap<UUID, String>();
        quotes.put(message, evidence);
        for (var item : supporting) {
            String quote = item.path("quote").asText().strip();
            if (quote.length() < 2 || quote.length() > 240) return;
            try {
                if (quotes.putIfAbsent(UUID.fromString(item.path("messageId").asText()), quote) != null
                        || quotes.values().stream().filter(quote::equals).count() > 1) return;
            } catch (IllegalArgumentException invalidId) {
                return;
            }
        }
        db.inTenant(owner, sql -> {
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
            if (!Boolean.TRUE.equals(grounded)) return null;
            sql.update("""
                    insert into app.user_memory as m (id, owner_id, kind, content, state, observed_on,
                        source_message_id, supporting_messages, profile_topic, profile_evidence)
                    select ?, ?, 'tendency', ?, 'candidate', ?, ?, array(
                        select cast(item->>'messageId' as uuid) from jsonb_array_elements(cast(? as jsonb)) item
                    ), ?, cast(? as jsonb)
                    where not exists (
                        select 1 from app.user_memory prior
                        where prior.owner_id = ? and prior.kind = 'tendency' and (lower(prior.content) = lower(?) or (prior.profile_topic = ? and prior.state = 'dismissed'))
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
                    """, UUID.randomUUID(), owner, content, today, message, sourceJson, topic, sourceJson, owner, content, topic);
            return null;
        });
    }

    private static void lockProfile(org.springframework.jdbc.core.JdbcTemplate sql, UUID owner) {
        sql.query("select pg_advisory_xact_lock(hashtextextended(?, 90312))", (r, i) -> 0, owner.toString());
    }

    private Entry read(ResultSet row, int index) throws SQLException {
        String quotes = row.getString("quotes");
        JsonNode sources = null;
        if (quotes != null) {
            try {
                sources = mapper.readTree(quotes);
            } catch (com.fasterxml.jackson.core.JsonProcessingException invalidQuotes) {
                throw new SQLException("Could not read profile evidence", invalidQuotes);
            }
        }
        return new Entry(row.getObject("id", UUID.class), row.getString("kind"), row.getString("content"),
                row.getString("state"), row.getObject("observed_on", LocalDate.class),
                row.getObject("source_note_id", UUID.class), row.getString("note_title"),
                row.getObject("source_message_id", UUID.class), row.getObject("conversation_id", UUID.class),
                row.getString("evidence"), row.getObject("expires_on", LocalDate.class),
                row.getBoolean("automatic"), row.getBoolean("superseded"), row.getString("profile_topic"), sources,
                row.getObject("note_revision", UUID.class));
    }

    private static ApiException missing() {
        return new ApiException(404, "MEMORY_SOURCE_NOT_FOUND", "记忆或来源不存在");
    }
}
