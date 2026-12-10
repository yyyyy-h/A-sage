package com.notesagent.api;

import com.notesagent.chat.ChiefOfStaff;
import com.notesagent.tenant.TenantContext;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/workspace/task-suggestions")
public class WorkspaceSuggestionController {
    private final ChiefOfStaff agent;

    public WorkspaceSuggestionController(ChiefOfStaff agent) {
        this.agent = agent;
    }

    @GetMapping
    public List<ChiefOfStaff.Suggestion> list() {
        return agent.pending(TenantContext.require());
    }

    @PostMapping("/analyze")
    public ChiefOfStaff.Analysis analyze(@RequestParam LocalDate today) {
        return agent.analyze(TenantContext.require(), today);
    }

    @PostMapping("/{id}/accept")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void accept(@PathVariable UUID id) {
        agent.resolve(TenantContext.require(), id, true);
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void dismiss(@PathVariable UUID id) {
        agent.resolve(TenantContext.require(), id, false);
    }
}
