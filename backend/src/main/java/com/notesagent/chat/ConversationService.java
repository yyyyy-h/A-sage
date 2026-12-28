package com.notesagent.chat;

import com.notesagent.api.ApiException;
import com.notesagent.notes.NoteService;
import com.notesagent.tenant.TenantContext;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Service;

/** 多会话：列表、新建、追加消息、重命名、删除。 */
@Service
public class ConversationService {

    private static final int MAX_TITLE = 40;
    private static final int LIST_LIMIT = 100;
    public static final int MESSAGE_LIMIT = 500;

    private final ConversationRepository repo;

    private final NoteService notes;

    public ConversationService(ConversationRepository repo, NoteService notes) {
        this.repo = repo;
        this.notes = notes;
    }

    public Map<String, Object> create(String title, UUID noteId, String excerpt) {
        UUID ownerId = TenantContext.require();
        UUID id = UUID.randomUUID();
        String t = (title == null || title.isBlank()) ? "新对话" : title.trim();
        if (noteId == null && excerpt == null) {
            repo.insert(ownerId, id, truncate(t));
        } else {
            if (noteId == null || excerpt == null || excerpt.isBlank()) {
                throw new ApiException(400, "INVALID_NOTE_SOURCE", "请选择笔记正文");
            }
            var note = notes.get(noteId);
            if (!"active".equals(note.status())) {
                throw new ApiException(404, "NOTE_NOT_FOUND", "笔记不存在");
            }
            t = "讨论：" + note.title();
            repo.insertFromNote(ownerId, id, truncate(t), noteId, excerpt.strip());
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", id.toString());
        body.put("title", truncate(t));
        return body;
    }

    public Map<String, Object> list() {
        UUID ownerId = TenantContext.require();
        List<Map<String, Object>> items = repo.list(ownerId, LIST_LIMIT).stream()
                .map(c -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", c.id().toString());
                    m.put("title", c.title());
                    m.put("updatedAt", c.updatedAt());
                    m.put("messageCount", c.messageCount());
                    return m;
                })
                .toList();
        return Map.of("items", items, "total", items.size());
    }

    /** 对话详情和原笔记引用。 */
    public Map<String, Object> detail(UUID conversationId) {
        UUID ownerId = TenantContext.require();
        String title = repo.title(ownerId, conversationId)
                .orElseThrow(() -> new ApiException(404, "CONVERSATION_NOT_FOUND", "对话不存在"));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", conversationId.toString());
        body.put("title", title);
        body.put("noteSource", repo.noteSource(ownerId, conversationId).orElse(null));
        return body;
    }

    public Map<String, Object> messages(UUID conversationId) {
        UUID ownerId = TenantContext.require();
        repo.title(ownerId, conversationId)
                .orElseThrow(() -> new ApiException(404, "CONVERSATION_NOT_FOUND", "对话不存在"));
        List<Map<String, Object>> items = repo.messages(ownerId, conversationId, MESSAGE_LIMIT).stream()
                .map(m -> {
                    Map<String, Object> out = new LinkedHashMap<>();
                    out.put("id", m.id().toString());
                    out.put("role", m.role());
                    out.put("content", m.content());
                    out.put("meta", m.meta());
                    out.put("createdAt", m.createdAt());
                    return out;
                })
                .toList();
        return Map.of("items", items, "total", items.size());
    }

    /** 追加一条消息；对话标题会在第一条用户消息时自动生成。 */
    public Map<String, Object> append(UUID conversationId, String role, String content, String metaJson) {
        UUID ownerId = TenantContext.require();
        String currentTitle = repo.title(ownerId, conversationId)
                .orElseThrow(() -> new ApiException(404, "CONVERSATION_NOT_FOUND", "对话不存在"));

        String normalizedRole = switch (role == null ? "" : role) {
            case "you", "agent", "system", "plan" -> role;
            default -> throw new ApiException(400, "BAD_ROLE", "未知的消息角色: " + role);
        };
        if (content == null || content.isBlank()) {
            throw new ApiException(400, "EMPTY_MESSAGE", "消息内容不能为空");
        }

        UUID id = UUID.randomUUID();
        repo.appendMessage(ownerId, conversationId, id, normalizedRole, content, metaJson);

        // 默认标题 + 第一条用户消息 → 用它当标题
        if ("新对话".equals(currentTitle) && "you".equals(normalizedRole)) {
            repo.rename(ownerId, conversationId, truncate(content.trim()));
        }
        return Map.of("id", id.toString());
    }

    public Map<String, Object> rename(UUID conversationId, String title) {
        UUID ownerId = TenantContext.require();
        repo.title(ownerId, conversationId)
                .orElseThrow(() -> new ApiException(404, "CONVERSATION_NOT_FOUND", "对话不存在"));
        if (title == null || title.isBlank()) {
            throw new ApiException(400, "EMPTY_TITLE", "标题不能为空");
        }
        repo.rename(ownerId, conversationId, truncate(title.trim()));
        return Map.of("id", conversationId.toString(), "title", truncate(title.trim()));
    }

    public void delete(UUID conversationId) {
        UUID ownerId = TenantContext.require();
        if (!repo.delete(ownerId, conversationId)) {
            throw new ApiException(404, "CONVERSATION_NOT_FOUND", "对话不存在");
        }
    }

    private static String truncate(String s) {
        return s.length() <= MAX_TITLE ? s : s.substring(0, MAX_TITLE);
    }
}
