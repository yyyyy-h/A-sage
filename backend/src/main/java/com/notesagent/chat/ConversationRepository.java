package com.notesagent.chat;

import com.notesagent.tenant.TenantAwareJdbc;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 会话与消息的读写（全部走 TenantAwareJdbc，RLS 生效）。 */
@Repository
public class ConversationRepository {

    public record Conversation(UUID id, String title, String updatedAt, int messageCount) {
    }

    public record Message(UUID id, String role, String content, String meta, String createdAt) {
    }

    public record NoteSource(UUID noteId, String title, String excerpt) {
    }

    private final TenantAwareJdbc tenantJdbc;

    public ConversationRepository(TenantAwareJdbc tenantJdbc) {
        this.tenantJdbc = tenantJdbc;
    }

    public void insert(UUID ownerId, UUID id, String title) {
        tenantJdbc.inTenant(ownerId, jdbc -> jdbc.update(
                "insert into app.conversations (id, owner_id, title) values (?, ?, ?)",
                id, ownerId, title));
    }

    public void insertFromNote(UUID ownerId, UUID id, String title, UUID noteId, String excerpt) {
        tenantJdbc.inTenant(ownerId, jdbc -> {
            jdbc.update("insert into app.conversations (id, owner_id, title) values (?, ?, ?)",
                    id, ownerId, title);
            jdbc.update("""
                    insert into app.conversation_messages (id, conversation_id, owner_id, role, content, meta)
                    values (?, ?, ?, 'you', ?, jsonb_build_object('sourceNoteId', cast(? as text)))
                    """, UUID.randomUUID(), id, ownerId, excerpt, noteId.toString());
            return null;
        });
    }

    public Optional<NoteSource> noteSource(UUID ownerId, UUID conversationId) {
        return tenantJdbc.inTenant(ownerId, jdbc -> jdbc.query("""
                        select n.id, n.title, m.content
                        from app.conversation_messages m
                        join app.notes n on n.id::text = m.meta->>'sourceNoteId' and n.owner_id = m.owner_id
                        where m.conversation_id = ? and m.owner_id = ? and n.status = 'active'
                        order by m.created_at, m.id limit 1
                        """, (rs, i) -> new NoteSource(rs.getObject("id", UUID.class),
                        rs.getString("title"), rs.getString("content")), conversationId, ownerId)
                .stream().findFirst());
    }

    public boolean cancelPlan(UUID ownerId, UUID conversationId, UUID messageId) {
        return tenantJdbc.inTenant(ownerId, jdbc -> jdbc.update("""
                update app.conversation_messages
                set meta = meta || jsonb_build_object('state', 'cancelled')
                where id = ? and conversation_id = ? and owner_id = ?
                  and role = 'plan' and meta->>'state' = 'pending'
                """, messageId, conversationId, ownerId)) == 1;
    }

    public record AcceptedPlan(UUID versionId, UUID sessionId, String json) {
    }

    public Optional<AcceptedPlan> acceptedPlan(UUID ownerId, UUID conversationId) {
        return tenantJdbc.inTenant(ownerId, jdbc -> jdbc.query("""
                select m.id, c.current_session_id, (m.meta->'plan')::text
                from app.conversations c
                join app.conversation_messages m on m.conversation_id = c.id and m.owner_id = c.owner_id
                where c.id = ? and c.owner_id = ? and m.role = 'plan' and m.meta->>'state' = 'done'
                  and m.meta->>'acceptedSessionId' = c.current_session_id::text
                  and jsonb_typeof(m.meta->'plan') = 'object'
                order by m.meta->>'acceptedAt' desc nulls last, m.created_at desc, m.id desc
                limit 1
                """, (rs, row) -> new AcceptedPlan(rs.getObject(1, UUID.class),
                        rs.getObject(2, UUID.class), rs.getString(3)), conversationId, ownerId).stream().findFirst());
    }

    public List<Conversation> list(UUID ownerId, int limit) {
        return tenantJdbc.inTenant(ownerId, jdbc -> jdbc.query(
                "select c.id, c.title, c.updated_at, "
                        + " (select count(*) from app.conversation_messages m where m.conversation_id = c.id) as n "
                        + "from app.conversations c where c.owner_id = ? "
                        + "order by c.updated_at desc limit ?",
                (rs, i) -> new Conversation(
                        rs.getObject("id", UUID.class),
                        rs.getString("title"),
                        rs.getTimestamp("updated_at").toInstant().toString(),
                        rs.getInt("n")),
                ownerId, limit));
    }

    public Optional<String> title(UUID ownerId, UUID id) {
        return tenantJdbc.inTenant(ownerId, jdbc -> jdbc.query(
                        "select title from app.conversations where id = ? and owner_id = ?",
                        (rs, i) -> rs.getString("title"), id, ownerId)
                .stream().findFirst());
    }

    public void rename(UUID ownerId, UUID id, String title) {
        tenantJdbc.inTenant(ownerId, jdbc -> jdbc.update(
                "update app.conversations set title = ?, updated_at = now() "
                        + "where id = ? and owner_id = ?",
                title, id, ownerId));
    }

    public boolean delete(UUID ownerId, UUID id) {
        return tenantJdbc.inTenant(ownerId, jdbc -> jdbc.update(
                "delete from app.conversations where id = ? and owner_id = ?", id, ownerId)) == 1;
    }

    public void appendMessage(UUID ownerId, UUID conversationId, UUID id, String role,
                              String content, String metaJson) {
        tenantJdbc.inTenant(ownerId, jdbc -> {
            insertMessage(jdbc, ownerId, conversationId, id, role, content, metaJson);
            return null;
        });
    }

    public boolean appendDialogueMessage(UUID ownerId, UUID conversationId, UUID expectedCheckpoint,
                                         UUID id, String content, String metaJson) {
        return appendDialogueMessage(ownerId, conversationId, expectedCheckpoint, id, content, () -> metaJson);
    }

    public boolean appendDialogueMessage(UUID ownerId, UUID conversationId, UUID expectedCheckpoint,
                                         UUID id, String content, java.util.function.Supplier<String> metadata) {
        return tenantJdbc.inTenant(ownerId, jdbc -> {
            if (!matchesDialogueCheckpoint(jdbc, ownerId, conversationId, expectedCheckpoint)) return false;
            insertMessage(jdbc, ownerId, conversationId, id, "agent", content, metadata.get());
            return true;
        });
    }

    private boolean matchesDialogueCheckpoint(JdbcTemplate jdbc, UUID ownerId, UUID conversationId,
                                             UUID expectedCheckpoint) {
        if (jdbc.query("select id from app.conversations where id = ? and owner_id = ? for update",
                (rs, i) -> rs.getObject(1, UUID.class), conversationId, ownerId).isEmpty()) return false;
        UUID current = jdbc.query("""
                    select id from app.conversation_messages
                    where conversation_id = ? and owner_id = ?
                      and ((role = 'agent' and jsonb_typeof(meta->'discussion') = 'object')
                        or (role = 'plan' and meta->>'state' = 'done'))
                    order by created_at desc, id desc limit 1
                    """, (rs, i) -> rs.getObject(1, UUID.class), conversationId, ownerId)
                .stream().findFirst().orElse(null);
        return Objects.equals(current, expectedCheckpoint);
    }

    private void insertMessage(JdbcTemplate jdbc, UUID ownerId, UUID conversationId, UUID id, String role,
                               String content, String metaJson) {
        jdbc.update("""
                insert into app.conversation_messages (id, conversation_id, owner_id, role, content, meta)
                values (?, ?, ?, ?, ?, cast(? as jsonb))
                """, id, conversationId, ownerId, role, content, metaJson);
        jdbc.update("update app.conversations set updated_at = now() where id = ? and owner_id = ?",
                conversationId, ownerId);
    }

    public List<Message> messages(UUID ownerId, UUID conversationId, int limit) {
        return tenantJdbc.inTenant(ownerId, jdbc -> jdbc.query(
                """
                select id, role, content, meta::text as meta, created_at from (
                    select id, role, content, meta, created_at from app.conversation_messages
                    where conversation_id = ? and owner_id = ?
                    order by created_at desc, id desc limit ?
                ) recent order by created_at, id
                """,
                (rs, i) -> new Message(
                        rs.getObject("id", UUID.class),
                        rs.getString("role"),
                        rs.getString("content"),
                        rs.getString("meta"),
                        rs.getTimestamp("created_at").toInstant().toString()),
                conversationId, ownerId, limit));
    }

    public List<Message> messagesBefore(UUID ownerId, UUID conversationId, UUID messageId, int limit) {
        return tenantJdbc.inTenant(ownerId, jdbc -> jdbc.query("""
                select id, role, content, meta::text, created_at from (
                    select m.id, m.role, m.content, m.meta, m.created_at
                    from app.conversation_messages anchor
                    join app.conversation_messages m
                        on m.owner_id = anchor.owner_id and m.conversation_id = anchor.conversation_id
                    where anchor.id = ? and anchor.owner_id = ? and anchor.conversation_id = ?
                        and anchor.role = 'you' and m.role in ('agent', 'you')
                        and (m.created_at, m.id) < (anchor.created_at, anchor.id)
                    order by m.created_at desc, m.id desc limit ?
                ) preceding order by created_at, id
                """, (rs, i) -> new Message(rs.getObject("id", UUID.class), rs.getString("role"),
                        rs.getString("content"), rs.getString("meta"),
                        rs.getTimestamp("created_at").toInstant().toString()),
                messageId, ownerId, conversationId, limit));
    }

    /** Transport guard for dialogue. The Python Harness applies the model-token budget. */
    public List<Message> messagesForDialogue(UUID ownerId, UUID conversationId) {
        return modelHistory(ownerId, conversationId, null);
    }

    public List<Message> messagesForLesson(UUID ownerId, UUID conversationId, UUID termId) {
        return modelHistory(ownerId, conversationId, termId);
    }

    private List<Message> modelHistory(UUID ownerId, UUID conversationId, UUID lessonTerm) {
        return tenantJdbc.inTenant(ownerId, jdbc -> jdbc.query("""
                select id, role, content, meta::text as meta, created_at from (
                    select id, role, content, meta, created_at,
                           sum(octet_length(content) + coalesce(octet_length(meta::text), 0) + 64)
                               over (order by created_at desc, id desc) as bytes
                    from app.conversation_messages
                    where conversation_id = ? and owner_id = ? and role in ('you', 'agent', 'plan')
                      and (cast(? as uuid) is null or (task_note is null and task_result->>'action' is distinct from 'note'
                            and meta->>'lessonTermId' is distinct from cast(? as text)))
                ) history
                where bytes <= ?
                order by created_at, id
                """,
                (rs, i) -> new Message(rs.getObject("id", UUID.class), rs.getString("role"),
                        rs.getString("content"), rs.getString("meta"),
                        rs.getTimestamp("created_at").toInstant().toString()),
                conversationId, ownerId, lessonTerm, lessonTerm, 16 * 1024 * 1024));
    }

    public Optional<String> lessonExplanation(UUID ownerId, UUID conversationId, UUID termId) {
        return tenantJdbc.inTenant(ownerId, jdbc -> jdbc.query("""
                select content from app.conversation_messages
                where owner_id = ? and conversation_id = ? and role = 'agent'
                  and meta->>'lessonTermId' = ?
                order by created_at desc, id desc limit 1
                """, (rs, row) -> rs.getString(1), ownerId, conversationId, termId.toString())
                .stream().findFirst());
    }
}
