package com.notesagent.chat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.notesagent.api.ApiException;
import com.notesagent.tenant.TenantAwareJdbc;
import com.notesagent.notes.Note;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Repository;

@Repository
public class UserMemory {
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
    private static final String BASE = """
            select m.id, m.kind, m.content, case when a.approved then 'confirmed' else m.state end as state, m.updated_at, m.observed_on, m.source_note_id, m.source_message_id,
                m.evidence, n.title as note_title, msg.conversation_id, m.expires_on, m.note_revision,
                m.note_revision is not null as automatic, m.profile_topic, m.dimensions, profile.quotes, case when a.approved then 'pattern' else m.confirmation_source end as confirmation_source, m.replaced_by, m.replaced_at,
            """ + SUPERSEDED + " as superseded " + """
            from app.user_memory m
            left join app.live_profile_assessments a on m.state='candidate' and a.memory_id=m.id and a.owner_id=m.owner_id
            left join app.notes n on n.id = m.source_note_id and n.owner_id = m.owner_id
            left join app.profile_messages msg on msg.id = m.source_message_id and msg.owner_id = m.owner_id
            left join lateral (
                select count(*) > 0 and count(*) = jsonb_array_length(m.profile_evidence) as has_all_quotes,
                    jsonb_agg(jsonb_build_object('messageId', source.id, 'conversationId', source.conversation_id,
                        'createdAt', source.created_at, 'quote', item.value->>'quote',
                        'matchesClaim', coalesce(m.kind = 'tendency' and item.value->>'claimHash' =
                            encode(sha256(convert_to(m.content, 'UTF8')), 'hex'), false),
                        'precedingReply', (select case when previous.role='agent' then left(previous.content,400) end from app.conversation_messages previous
                            where previous.owner_id=source.owner_id and previous.conversation_id=source.conversation_id
                                and (previous.created_at, previous.id)<(source.created_at, source.id)
                            order by previous.created_at desc, previous.id desc limit 1)) order by item.ordinality) as quotes
                from jsonb_array_elements(m.profile_evidence) with ordinality as item(value, ordinality)
                join app.profile_messages source on source.id = cast(item.value->>'messageId' as uuid)
                    and source.owner_id = m.owner_id and source.role = 'you'
                    and source.meta->>'sourceNoteId' is null
                    and strpos(source.content, item.value->>'quote') > 0
                where m.profile_topic is not null
            ) profile on m.profile_topic is not null
            where m.owner_id = ? and m.state <> 'dismissed'
                and (m.evidence is null or m.source_message_id is not null or m.origin_note_id is not null)
                and (m.source_message_id is null or msg.id is not null)
            """;
    private static final String SELECT = BASE + " and m.replaced_by is null ";
    public record Entry(UUID id, String kind, String content, String state, LocalDate observedOn,
                        UUID sourceNoteId, String sourceNoteTitle, UUID sourceMessageId, UUID conversationId, String evidence,
                        LocalDate expiresOn, boolean automatic, boolean superseded,
                        String profileTopic, JsonNode profileSources,
                        @com.fasterxml.jackson.annotation.JsonIgnore UUID noteRevision, String confirmationSource, JsonNode dimensions) {
        public Entry(UUID id, String kind, String content, String state, LocalDate observedOn,
                        UUID sourceNoteId, String sourceNoteTitle, UUID sourceMessageId, UUID conversationId, String evidence,
                        LocalDate expiresOn, boolean automatic, boolean superseded,
                        String profileTopic, JsonNode profileSources,
                        UUID noteRevision, String confirmationSource) {
            this(id,kind,content,state,observedOn,sourceNoteId,sourceNoteTitle,sourceMessageId,conversationId,
                    evidence,expiresOn,automatic,superseded,profileTopic,profileSources,noteRevision,confirmationSource,null);
        }
        @com.fasterxml.jackson.annotation.JsonProperty("knowledge")
        public String knowledge() {
            if ("candidate".equals(state)) return profileTopic != null ? "inference" : "clue";
            if ("pattern".equals(confirmationSource)) return "observed_pattern";
            if ("user".equals(confirmationSource)) return "user_confirmed";
            if ("note".equals(confirmationSource) || automatic) return "note_observation";
            if ("dialogue".equals(confirmationSource)) return profileTopic == null ? "dialogue_observation" : "observed_pattern";
            return "legacy";
        }
    }

    private final TenantAwareJdbc db;
    private final ObjectMapper mapper;
    private final ProfileRecall recall;
    private final RecentSituation situation;

    public void addSituation(Map<String,Object> input, UUID owner, LocalDate day, java.time.ZoneId zone, UUID current) {
        situation.contribute(input, owner, day, zone, current);
        EvidenceRefs.annotate(input);
    }

    public UserMemory(TenantAwareJdbc db, ObjectMapper mapper, ProfileRecall recall, RecentSituation situation) {
        this.situation = situation;
        this.db = db;
        this.mapper = mapper;
        this.recall = recall;
    }

    ContextBuilder.Snapshot snapshot(UUID owner, LocalDate day, ContextBuilder.Audience audience, String query) {
        if (audience == ContextBuilder.Audience.PROFILE)
            return snapshot(owner, day, audience, query, ContextBuilder.Task.OVERVIEW);
        return selected(owner, day, audience, recall.policy.select(query, ""));
    }

    ContextBuilder.Snapshot snapshot(UUID owner, LocalDate day, ContextBuilder.Audience audience,
                                     String query, ContextBuilder.Task task) {
        return selected(owner, day, audience, new MemoryPolicy.Selection(task, query, null));
    }

    ContextBuilder.Snapshot selected(UUID owner, LocalDate day, ContextBuilder.Audience audience,
                                     MemoryPolicy.Selection selection) {
        var task = selection.task();
        if (task == ContextBuilder.Task.KNOWLEDGE)
            return new ContextBuilder.Snapshot(List.of(), List.of(), false, java.util.Set.of(), Map.of(), Map.of());
        var pool = ProfileConflict.current(available(owner, day).stream()
                .filter(row -> MemoryLifetime.active(row, day)).toList());
        return assemble(recall, owner, day, audience, selection, pool).markUncertain(uncertain(owner,pool));
    }

    static ContextBuilder.Snapshot assemble(ProfileRecall recall, UUID owner, LocalDate day,
                                             ContextBuilder.Audience audience, MemoryPolicy.Selection selection,
                                             List<Entry> pool) {
        var task = selection.task();
        var visible = pool.stream().filter(entry -> ContextBuilder.eligible(audience, day, entry)).toList();
        var changes = ProfileConflict.changes(pool);
        String query = selection.lookup();
        if (task == ContextBuilder.Task.KNOWLEDGE) return ContextBuilder.build(audience, day, List.of(), Map.of(), task);
        if (audience == ContextBuilder.Audience.PROFILE)
            return ContextBuilder.build(audience, day, ProfileRecall.lexical(query, visible), changes, task, query);

        // Size after authorization and deduplication. Keep the original rows for pending-change propagation.
        boolean full = MemoryPolicy.fits(ContextBuilder.distinct(visible), audience);
        List<Entry> ranked;
        if (full) {
            ranked = ProfileRecall.lexical(query, visible);
            task = ContextBuilder.Task.OVERVIEW;
        } else {
            // An uncertain intent can still have a useful query vector. If the provider is
            // unavailable, retain the scoped pool for local ranking instead of dropping unmatched rows.
            ranked = task == ContextBuilder.Task.COMPACT && selection.vector() == null
                    ? ProfileRecall.lexical(query, visible) : recall.rank(owner, query, visible, selection.vector());
            if (task == ContextBuilder.Task.COMPACT) task = ContextBuilder.Task.CHAT;
        }
        ranked = ProfileRecall.contextual(query, day, ranked);
        return ContextBuilder.build(audience, day, ranked, changes, task, query).withCoverage(visible, changes);
    }

    MemoryPolicy.Selection select(String query, String previous) {
        return recall.policy.select(query, previous);
    }

    MemoryPolicy.Scope addConversationContext(Map<String, Object> body, UUID owner, LocalDate day, String query, String previous) {
        boolean hasRecent;
        var selection = select(query, previous);
        var scope = selection.scope();
        body.put("memoryScope", scope.name());
        if (!scope.preload()) {
            body.put("personalNotesAvailable", scope.allowsReads() && hasPersonalNotebooks(owner));
            return scope;
        }
        var context = selected(owner, day, ContextBuilder.Audience.DIALOGUE, selection);
        context.forDialogue(body);
        if (selection.task() != ContextBuilder.Task.CHAT) {
            var rules = db.readInTenant(owner, sql -> PlanningReview.ruleValues(PlanningReview.rules(sql, owner)));
            if (!rules.isEmpty()) body.put("planningRules", rules);
        }
        hasRecent = context.hasConfirmedRecent();
        body.put("personalNotesAvailable", hasRecent || hasPersonalNotebooks(owner));
        return MemoryPolicy.Scope.PERSONAL;
    }

    public List<Entry> relevant(UUID owner, LocalDate today, String question) {
        return recall.rank(owner, question, available(owner, today));
    }


    List<Map<String,Object>> searchConfirmed(UUID owner, LocalDate day, String text) {
        return searchConfirmed(owner, day, text, "memory");
    }

    List<Map<String,Object>> searchConfirmed(UUID owner, LocalDate day, String text, String source) {
        String needle = ContextBuilder.comparisonKey(text);
        if (needle.isBlank()) return List.of();
        var pool = ProfileConflict.current(available(owner, day).stream()
                .filter(row -> MemoryLifetime.active(row, day)).toList());
        var changes = ProfileConflict.changes(pool);
        var visible = pool.stream()
                .filter(e -> ContextBuilder.eligible(ContextBuilder.Audience.CHIEF, day, e)).toList();
        var pending = new java.util.HashSet<>(ContextBuilder.pendingIds(visible, changes));
        pending.addAll(uncertain(owner,visible));
        var matches = matches(needle, source, visible);
        var unique = ContextBuilder.distinct(matches);
        // Contrast lookup has reserved slots for counterexamples.
        return ("contrast".equals(source) ? unique :
                MemoryLifetime.order(unique, day, ContextBuilder.Task.CHAT)).stream()
                .limit(6).map(row -> {
                    var item = agentContext(row);
                    if (pending.contains(row.id())) item.put("needsCheck", true);
                    if (row.profileTopic() != null) item.put("profileTopic", row.profileTopic());
                    var gap = ProfileUnderstanding.topicGap(row, unique, pending);
                    if (gap != null) item.put("possibleGap", gap);
                    return item;
                }).toList();
    }

    static List<Entry> matches(String needle, String source, List<Entry> visible) {
        return switch (source) {
            case "memory" -> ProfileRecall.search(needle, visible);
            case "overview" -> !List.of("recent", "profile").contains(needle) ? List.of() : visible.stream()
                    .filter(row -> "recent".equals(needle) == "recent".equals(row.kind()))
                    .sorted(java.util.Comparator.comparing(Entry::observedOn).reversed()).toList();
            case "long_term", "recent" -> ProfileRecall.compact(needle, visible.stream()
                    .filter(row -> "recent".equals(source) == "recent".equals(row.kind())).toList());
            case "contrast" -> MemoryContrast.lookup(needle, visible);
            default -> throw new IllegalArgumentException("Invalid memory source");
        };
    }

    private List<Entry> available(UUID owner, LocalDate today) {
        return db.readInTenant(owner, sql -> sql.query(SELECT + VISIBLE + """
                and (a.approved or m.state = 'confirmed' or (m.state = 'candidate' and m.source_message_id is not null
                    and (m.kind = 'recent' or m.profile_topic is not null)))
                and (m.kind <> 'recent' or (not
                """ + SUPERSEDED + """
                    and coalesce(cast(? as date), current_date) between m.observed_on and coalesce(m.expires_on, m.observed_on + 14)))
                order by m.observed_on desc, m.updated_at desc, m.id
                """, this::read, owner, today));
    }

    public record Previous(UUID id, String content, LocalDate observedOn) {}

    private static final String UNLABELLED = SELECT + VISIBLE + """
            and m.kind <> 'recent' and m.state in ('candidate','confirmed') and m.dimensions is null
            and not
            """ + SUPERSEDED;

    record Unlabelled(UUID id, String content, String topic, java.time.Instant version) {}

    List<Unlabelled> unlabelled(UUID owner) {
        return db.readInTenant(owner, sql -> sql.query(UNLABELLED + " order by m.id limit 16",
                (r,i) -> new Unlabelled(r.getObject("id", UUID.class), r.getString("content"),
                        r.getString("profile_topic"), r.getTimestamp("updated_at").toInstant()), owner));
    }

    int labelVisible(UUID owner, List<Unlabelled> rows, List<JsonNode> labels) {
        return db.inTenant(owner, sql -> {
            MemoryWriter.lockProfile(sql, owner);
            int saved = 0;
            for (int i=0; i<rows.size(); i++) {
                var row = rows.get(i);
                saved += sql.update("""
                        update app.user_memory set dimensions=cast(? as jsonb)
                        where owner_id=? and id=? and dimensions is null and updated_at=? and content=?
                          and exists (
                        """ + UNLABELLED + " and m.id=?)", labels.get(i).toString(),owner,row.id(),
                        java.sql.Timestamp.from(row.version()),row.content(),owner,row.id());
            }
            return saved;
        });
    }

    public Map<String, Object> settings(UUID owner) {
        var history = new java.util.HashMap<UUID, List<Previous>>();
        var entries = db.readInTenant(owner, sql -> sql.query(BASE + VISIBLE
                + " order by m.updated_at desc, m.id", (row, index) -> {
                    UUID successor = row.getObject("replaced_by", UUID.class);
                    if (successor == null) return read(row, index);
                    history.computeIfAbsent(successor, ignored -> new java.util.ArrayList<>())
                            .add(new Previous(row.getObject("id", UUID.class), row.getString("content"),
                                    row.getObject("observed_on", LocalDate.class)));
                    return null;
                }, owner)).stream().filter(java.util.Objects::nonNull).toList();
        // A hidden or removed successor breaks the history chain, including in the API response.
        var versions = new java.util.HashMap<UUID, List<Previous>>();
        for (var entry : entries) {
            if (!history.containsKey(entry.id())) continue;
            var chain = new java.util.ArrayList<Previous>();
            var queue = new java.util.ArrayDeque<UUID>();
            queue.add(entry.id());
            while (!queue.isEmpty()) {
                var older = history.remove(queue.remove());
                if (older == null) continue;
                chain.addAll(older);
                older.forEach(item -> queue.add(item.id()));
            }
            versions.put(entry.id(), chain);
        }
        var changes = ProfileConflict.changes(entries);
        var reflection = db.readInTenant(owner,sql -> sql.queryForList("""
                select enabled,checked_at as "checkedAt",failed from app.profile_reflection where owner_id=?
                """,owner));
        var support = db.readInTenant(owner, sql -> sql.queryForList("""
                select a.memory_id as "memoryId", a.approved, x.source,
                       (x.happened at time zone 'Asia/Shanghai')::date as day,
                       left(x.detail,240) as excerpt, r->>'group' as episode
                from app.live_profile_assessments a cross join lateral jsonb_array_elements(a.refs) r
                join app.profile_experiences x on x.owner_id=a.owner_id and x.source=r->>'source'
                    and x.ref=(r->>'ref')::uuid
                where a.owner_id=? order by x.happened
                """,owner)).stream().filter(row -> entries.stream().anyMatch(e -> e.id().equals(row.get("memoryId")))).toList();
        return Map.of("support",support,"reflection",reflection.isEmpty()? Map.of("enabled",false):reflection.getFirst(),
                "comparisons",comparisons(owner,entries),"entries", entries, "versions", versions, "changes", changes,
                "pendingDimensions", entries.stream().filter(e -> e.dimensions()==null && !e.superseded()
                        && !"recent".equals(e.kind()) && java.util.Set.of("confirmed","candidate").contains(e.state())).count(),
                "profileIndex", ProfileDimensions.build(entries, changes),
                "notebookIds", db.inTenant(owner, sql -> sql.query("""
                        select id from app.notebooks where owner_id = ? and use_for_personal_context order by id
                        """, (r, i) -> r.getObject(1, UUID.class), owner)),
                "automaticNotebookIds", db.inTenant(owner, sql -> sql.query("""
                        select id from app.notebooks where owner_id = ? and auto_update_memory order by id
                        """, (r, i) -> r.getObject(1, UUID.class), owner)));
    }

    private static final String CONFIRMED = SELECT + VISIBLE + " and m.state = 'confirmed' ";
    private static final String LATEST = " order by m.observed_on desc, m.updated_at desc, m.id limit 40";
    private static final String STABLE = SELECT + VISIBLE + " and (m.state='confirmed' or a.approved) " + " and m.kind <> 'recent'" + LATEST;
    private static final String RECENT = CONFIRMED + " and m.kind = 'recent' and not " + SUPERSEDED + """
            and coalesce(cast(? as date), timezone(coalesce(n.memory_zone, 'UTC'), now())::date)
                between m.observed_on and coalesce(m.expires_on, m.observed_on + 14)
            """ + LATEST;

    List<Entry> reflectionCandidates(UUID owner) {
        return db.readInTenant(owner, sql -> sql.query(SELECT + VISIBLE + """
                and m.state='candidate' and m.kind<>'recent'
                order by m.observed_on desc,m.id limit 40
                """, this::read, owner));
    }

    List<Entry> reflectionSources(UUID owner) {
        return db.readInTenant(owner, sql -> sql.query(CONFIRMED
                + " and m.kind <> 'recent' order by m.observed_on desc,m.updated_at desc,m.id limit 80",
                this::read, owner));
    }

    record Comparison(UUID id,UUID earlier,UUID later,String kind) {}

    private List<Comparison> comparisons(UUID owner, List<Entry> entries) {
        var ids = entries.stream().filter(e -> "confirmed".equals(e.state()) && !e.superseded())
                .map(Entry::id).collect(java.util.stream.Collectors.toSet());
        if (ids.size()<2) return List.of();
        return db.readInTenant(owner,sql -> sql.query("""
                select id,earlier,later,kind from app.profile_counterexamples
                where owner_id=? and not dismissed order by id
                """,(r,i)->new Comparison(r.getObject(1,UUID.class),r.getObject(2,UUID.class),
                    r.getObject(3,UUID.class),r.getString(4)),owner)).stream()
                .filter(pair -> ids.contains(pair.earlier()) && ids.contains(pair.later())).toList();
    }

    private java.util.Set<UUID> uncertain(UUID owner,List<Entry> entries) {
        var ids = new java.util.HashSet<UUID>();
        for (var pair : comparisons(owner,entries)) {
            ids.add(pair.earlier());
            ids.add(pair.later());
        }
        return ids;
    }

    List<Entry> portraitSources(UUID owner) {
        var rows = db.readInTenant(owner, sql -> sql.query(SELECT + VISIBLE
                + " and m.kind <> 'recent' order by m.updated_at desc, m.id", this::read, owner));
        var disputed = new java.util.HashSet<>(ProfileConflict.changes(rows).values());
        return rows.stream().filter(e -> "confirmed".equals(e.state()) && !e.superseded()
                && !disputed.contains(e.id())).toList();
    }

    public List<Entry> confirmed(UUID owner) {
        return db.inTenant(owner, sql -> sql.query(STABLE, this::read, owner));
    }

    public List<Entry> confirmedRecent(UUID owner, LocalDate today) {
        return db.inTenant(owner, sql -> sql.query(RECENT, this::read, owner, today));
    }

    public static Map<String, Object> agentContext(Entry entry) {
        var item = new java.util.LinkedHashMap<String, Object>();
        item.put("kind", entry.kind());
        item.put("knowledge", entry.knowledge());
        var refs = EvidenceRefs.of(entry);
        if (!refs.isEmpty()) item.put("evidenceRefs", refs);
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
                    select id, created_at from app.profile_messages
                    where id = ? and owner_id = ? and conversation_id is not distinct from ?
                )
                select id, excerpt from (
                    (select m.id, left(m.content, 800) as excerpt, m.created_at, 0 as priority
                     from app.profile_messages m cross join anchor a
                     where m.owner_id = ? and m.conversation_id is not distinct from ? and m.role = 'you'
                        and (m.created_at, m.id) < (a.created_at, a.id)
                        and m.meta->>'sourceNoteId' is null and length(trim(m.content)) >= 2
                     order by m.created_at desc, m.id desc limit 8)
                    union all
                    (select m.id, left(m.content, 800), m.created_at, 1
                     from app.profile_messages m cross join anchor a
                     where m.owner_id = ? and m.conversation_id is distinct from ? and m.role = 'you'
                        and (m.created_at, m.id) < (a.created_at, a.id)
                        and m.meta->>'sourceNoteId' is null and length(trim(m.content)) >= 2
                     order by m.created_at desc, m.id desc limit 4)
                ) evidence order by priority, created_at desc, id desc
                """, (r, i) -> Map.of("id", r.getString("id"), "text", r.getString("excerpt")),
                message, owner, conversation, owner, conversation, owner, conversation));
    }

    public List<Map<String, Object>> graphContext(UUID owner) {
        // One database snapshot, independent limits and note-local dates for the graph.
        // Cross-source observations stay live only while all dependencies are visible.
        String graphStable = CONFIRMED + " and m.kind <> 'recent'" + LATEST;
        String query = "select * from ((" + graphStable + ") union all (" + RECENT + ")) visible "
                + "order by (kind = 'recent'), observed_on desc, updated_at desc, id";
        return db.inTenant(owner, sql -> sql.query(query, (row, i) -> graphEntry(read(row, i)), owner, owner, null));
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

    public void keepPrevious(UUID owner, UUID candidate, UUID message, UUID previous) {
        db.inTenant(owner, sql -> {
            MemoryWriter.lockProfile(sql, owner);
            var rows = sql.query(SELECT + VISIBLE + " and m.profile_topic is not null", this::read, owner);
            if (!previous.equals(ProfileConflict.changes(rows).get(candidate)) || sql.update("""
                    delete from app.user_memory where owner_id=? and id=? and state='candidate'
                      and profile_topic is not null and source_message_id=?
                    """, owner, candidate, message) != 1) throw changed();
            return null;
        });
    }

    private static ApiException changed() {
        return new ApiException(409, "MEMORY_CHANGED", "判断已更新，请刷新后重新核对。");
    }

    public void save(UUID owner, UUID id, String kind, String content, LocalDate observedOn, UUID note) {
        save(owner, id, kind, content, observedOn, note, null, null, null);
    }

    public void save(UUID owner, UUID id, String kind, String content, LocalDate observedOn, UUID note, UUID expectedMessage,
                     UUID previous, String previousContent) {
        db.inTenant(owner, sql -> {
            if (id != null) {
                MemoryWriter.lockProfile(sql, owner);
                if (previous != null) {
                    var visible = sql.query(SELECT + VISIBLE + " and m.profile_topic is not null", this::read, owner);
                    if (expectedMessage == null || !previous.equals(ProfileConflict.changes(visible).get(id))
                            || visible.stream().noneMatch(e -> previous.equals(e.id()) && e.content().equals(previousContent)))
                        throw changed();
                }
                var rows = sql.query(SELECT + VISIBLE + " and m.id = ?", this::read, owner, id);
                if (rows.isEmpty()) throw missing();
                if (expectedMessage != null && (!expectedMessage.equals(rows.getFirst().sourceMessageId())
                        || !"candidate".equals(rows.getFirst().state()))) throw changed();
            }
            if (note != null && !Boolean.TRUE.equals(sql.queryForObject("""
                    select exists(select 1 from app.notes n left join app.notebooks b on b.id = n.notebook_id
                        and b.owner_id = n.owner_id
                        where n.id = ? and n.owner_id = ? and n.deleted_at is null and n.status = 'active'
                        and coalesce(n.personal_context, b.use_for_personal_context, false))
                    """, Boolean.class, note, owner))) throw missing();
            if (id == null) {
                sql.update("""
                        insert into app.user_memory(id,owner_id,kind,content,state,observed_on,source_note_id,confirmation_source)
                        values (?,?,?,?,'confirmed',?,?,'user')
                        """, UUID.randomUUID(), owner, kind, content.strip(), observedOn, note);
            } else if (sql.update("""
                    update app.user_memory set kind = ?, content = ?, state = 'confirmed', observed_on = ?,
                        source_note_id = ?, note_revision = null, confirmation_source = 'user',
                        dimensions = case when content=? and kind=? then dimensions end,
                        expires_on = case when ? <> 'recent' then null when observed_on = ? then expires_on
                            when origin_note_id is not null then cast(? as date) + 6 else null end,
                        updated_at = now()
                    where id = ? and owner_id = ? and state <> 'dismissed' and replaced_by is null
                    """, kind, content.strip(), observedOn, note, content.strip(), kind, kind, observedOn, observedOn, id, owner) == 0) throw missing();
            if (id != null) {
                sql.update("""
                        update app.user_memory older set replaced_by = selected.id, replaced_at = now(),
                            updated_at = now()
                        from app.user_memory selected
                        where selected.id = ? and selected.owner_id = ? and selected.profile_topic is not null
                            and older.owner_id = selected.owner_id
                            and (older.profile_topic = selected.profile_topic or older.id = ?)
                            and older.state = 'confirmed' and older.replaced_by is null and older.id <> selected.id
                        """, id, owner, previous);
            }
            return null;
        });
    }

    public void remove(UUID owner, UUID id) {
        if (db.inTenant(owner, sql -> {
            MemoryWriter.lockProfile(sql, owner);
            return sql.update("""
                update app.user_memory set state = 'dismissed',
                    profile_evidence = '[]'::jsonb,
                    evidence = case when origin_note_id is null then null else evidence end, updated_at = now()
                where id = ? and owner_id = ? and state <> 'dismissed' and replaced_by is null
                """, id, owner);
        }) == 0) throw missing();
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
                row.getObject("note_revision", UUID.class), row.getString("confirmation_source"),
                parseDimensions(row.getString("dimensions")));
    }

    private JsonNode parseDimensions(String value) throws SQLException {
        if (value == null) return null;
        try {
            return mapper.readTree(value);
        } catch (com.fasterxml.jackson.core.JsonProcessingException error) {
            throw new SQLException("Invalid memory dimensions", error);
        }
    }

    private static ApiException missing() {
        return new ApiException(404, "MEMORY_SOURCE_NOT_FOUND", "记忆或来源不存在");
    }
}
