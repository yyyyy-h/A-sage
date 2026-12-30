package com.notesagent.api;

import com.notesagent.chat.ChiefOfStaffChat;
import com.notesagent.tenant.TenantContext;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
@RequestMapping("/api/workspace/chief-chat")
public class ChiefOfStaffChatController {
    private final ChiefOfStaffChat chat;

    public ChiefOfStaffChatController(ChiefOfStaffChat chat) {
        this.chat = chat;
    }

    public record Message(@NotNull UUID id, @NotBlank @Size(max = 4000) String text,
                          UUID suggestionId, @NotNull LocalDate today, LocalDate planDay, @Size(max = 80) String zone, boolean updatePlan, boolean applyPlan, UUID proposalId, UUID undoId,
                          @Size(max = 6) List<@NotNull UUID> attachmentIds) {}

    @GetMapping
    public List<ChiefOfStaffChat.Turn> history() {
        return chat.history(TenantContext.require());
    }

    @GetMapping("/{id}")
    public ChiefOfStaffChat.Recovery recover(@PathVariable UUID id) {
        return chat.recover(TenantContext.require(), id);
    }

    @PostMapping(produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter send(@Valid @RequestBody Message input) {
        return chat.stream(TenantContext.require(), input.id(), input.text(), input.suggestionId(), input.today(), input.planDay(), input.zone(), input.updatePlan(), input.applyPlan(), input.proposalId(), input.undoId(),
                input.attachmentIds() == null ? List.of() : input.attachmentIds());
    }
}
