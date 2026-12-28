package com.notesagent.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.notesagent.chat.ConversationService;
import com.notesagent.chat.DialogueService;
import com.notesagent.chat.DialogueTurns;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 多会话接口：对话列表、消息追加与读取。 */
@RestController
@RequestMapping("/api/conversations")
public class ConversationController {

    public record CreateRequest(@Size(max = 40) String title, UUID noteId, @Size(max = 4000) String excerpt) {
    }

    public record AppendRequest(
            @NotBlank String role,
            @NotBlank @Size(max = 20000) String content,
            Map<String, Object> meta) {
    }

    public record DialogueRequest(UUID conversationId, UUID sourceMessageId,
                                  @NotBlank @Size(max = 5000) String text,
                                  @Size(max = 80) String timeZone, @jakarta.validation.Valid DialogueService.NodeModel nodeModel) {
    }

    public record RenameRequest(@NotBlank @Size(max = 40) String title) {
    }

    private final ConversationService conversations;
    private final ObjectMapper mapper = new ObjectMapper();
    private final DialogueService dialogue;
    private final DialogueTurns turns;

    public ConversationController(ConversationService conversations, DialogueService dialogue, DialogueTurns turns) {
        this.conversations = conversations;
        this.dialogue = dialogue;
        this.turns = turns;
    }

    @PostMapping("/respond")
    public Map<String, Object> respond(@jakarta.validation.Valid @RequestBody DialogueRequest request) {
        return dialogue.respond(request.conversationId(), request.text(), request.timeZone(), request.nodeModel());
    }


    @PostMapping(value = "/respond/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamDialogue(@jakarta.validation.Valid @RequestBody DialogueRequest request) {
        if (request.conversationId() != null && request.sourceMessageId() != null) {
            return turns.stream(request.conversationId(), request.sourceMessageId(),
                    request.timeZone(), request.nodeModel());
        }
        return dialogue.stream(request.conversationId(), request.text(), request.timeZone(), request.nodeModel());
    }

    @GetMapping("/respond/traces/{requestId}")
    public com.fasterxml.jackson.databind.JsonNode dialogueTrace(@PathVariable UUID requestId) {
        return dialogue.trace(requestId);
    }

    @GetMapping
    public Map<String, Object> list() {
        return conversations.list();
    }

    @PostMapping
    public Map<String, Object> create(@jakarta.validation.Valid @RequestBody(required = false) CreateRequest request) {
        return request == null ? conversations.create(null, null, null)
                : conversations.create(request.title(), request.noteId(), request.excerpt());
    }

    @GetMapping("/{id}")
    public Map<String, Object> detail(@PathVariable UUID id) {
        return conversations.detail(id);
    }

    @GetMapping("/{id}/messages")
    public Map<String, Object> messages(@PathVariable UUID id) {
        var tasks = turns.tasks(id, ConversationService.MESSAGE_LIMIT);
        var result = new java.util.LinkedHashMap<>(conversations.messages(id));
        if (!tasks.isEmpty()) result.put("tasks", tasks);
        return result;
    }

    @PostMapping("/{id}/messages")
    public Map<String, Object> append(@PathVariable UUID id,
                                      @jakarta.validation.Valid @RequestBody AppendRequest request) {
        String meta = null;
        if (request.meta() != null) {
            try {
                meta = mapper.writeValueAsString(request.meta());
            } catch (Exception e) {
                meta = null;
            }
        }
        return conversations.append(id, request.role(), request.content(), meta);
    }

    @PatchMapping("/{id}")
    public Map<String, Object> rename(@PathVariable UUID id,
                                      @jakarta.validation.Valid @RequestBody RenameRequest request) {
        return conversations.rename(id, request.title());
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> delete(@PathVariable UUID id) {
        conversations.delete(id);
        return ResponseEntity.noContent().build();
    }
}
