package com.notesagent.api;

import com.notesagent.auth.AccountModelKeys;
import com.notesagent.chat.UserMemory;
import com.notesagent.chat.ProfileRelabel;
import com.notesagent.chat.ProfileReflection;
import com.notesagent.chat.DialogueProfileJobs;
import com.notesagent.chat.RecentSituation;
import com.notesagent.tenant.TenantContext;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.LocalDate;
import java.util.Map;
import java.util.UUID;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/user-memory")
public class UserMemoryController {
    public record EntryRequest(@NotNull @Pattern(regexp = "preference|constraint|interest|tendency|recent") String kind,
                               @NotBlank @Size(max = 500) String content,
                               @NotNull LocalDate observedOn, UUID sourceNoteId, UUID expectedMessage,
                               UUID previous, @Size(max = 500) String previousContent) {}
    public record NotebookAccess(boolean enabled) {}
    public record NoteAccess(Boolean enabled) {}
    private final UserMemory memory;

    private final RecentSituation situation;

    private final DialogueProfileJobs jobs;
    private final AccountModelKeys keys;
    private final ProfileRelabel relabel;
    private final ProfileReflection reflection;

    @PostMapping("/reflection")
    public Map<String,Object> reflect() {
        reflection.review(TenantContext.require());
        return settings();
    }

    @PutMapping("/reflection")
    public Map<String,Object> automaticReflection(@RequestBody @Valid NotebookAccess request) {
        reflection.enable(TenantContext.require(),request.enabled());
        return settings();
    }

    @DeleteMapping("/reflection/{id}")
    public Map<String,Object> dismissComparison(@PathVariable UUID id) {
        reflection.dismiss(TenantContext.require(),id);
        return settings();
    }

    @PostMapping("/dimensions/reclassify")
    public ProfileRelabel.Batch reclassify() {
        return relabel.run(TenantContext.require());
    }

    @RequestMapping(value="/history", method={RequestMethod.GET,RequestMethod.POST})
    public DialogueProfileJobs.History history(@RequestParam String zone, jakarta.servlet.http.HttpServletRequest request) {
        try {
            var owner = TenantContext.require();
            boolean start = "POST".equals(request.getMethod());
            if (start) {
                var key = keys.status(owner);
                if (!key.available() || !key.enabled()) {
                    throw new ApiException(403, "ACCOUNT_KEY_REQUIRED", "请先在用户中心配置并启用模型密钥。");
                }
            }
            return jobs.history(owner, java.time.ZoneId.of(zone), start);
        } catch (java.time.DateTimeException invalidZone) {
            throw new ApiException(400,"INVALID_TIME_ZONE","无法识别当前时区");
        }
    }

    public UserMemoryController(UserMemory memory, RecentSituation situation, DialogueProfileJobs jobs, AccountModelKeys keys, ProfileRelabel relabel, ProfileReflection reflection) {
        this.reflection = reflection;
        this.relabel = relabel;
        this.keys = keys;
        this.jobs = jobs;
        this.situation = situation;
        this.memory = memory;
    }

    @PostMapping("/situation")
    public RecentSituation.View situation(@RequestParam String zone, @RequestParam(defaultValue = "false") boolean refresh) {
        try {
            var timeZone = java.time.ZoneId.of(zone);
            return situation.read(TenantContext.require(), LocalDate.now(timeZone), timeZone, null, refresh);
        } catch (java.time.DateTimeException invalidZone) {
            throw new ApiException(400, "INVALID_TIME_ZONE", "无法识别当前时区");
        }
    }

    @GetMapping
    public Map<String, Object> settings() {
        return memory.settings(TenantContext.require());
    }

    @PostMapping
    public Map<String, Object> create(@Valid @RequestBody EntryRequest request) {
        return save(null, request);
    }

    @PutMapping("/{id}")
    public Map<String, Object> update(@PathVariable UUID id, @Valid @RequestBody EntryRequest request) {
        return save(id, request);
    }

    private Map<String, Object> save(UUID id, EntryRequest request) {
        memory.save(TenantContext.require(), id, request.kind(), request.content(), request.observedOn(), request.sourceNoteId(),
                request.expectedMessage(), request.previous(), request.previousContent());
        return settings();
    }

    @PostMapping("/{id}/keep-previous")
    public Map<String,Object> keepPrevious(@PathVariable UUID id, @RequestParam UUID message, @RequestParam UUID previous) {
        memory.keepPrevious(TenantContext.require(), id, message, previous);
        return settings();
    }

    @DeleteMapping("/{id}")
    public Map<String, Object> remove(@PathVariable UUID id) {
        memory.remove(TenantContext.require(), id);
        return settings();
    }

    @PutMapping("/notebooks/{id}")
    public Map<String, Object> notebook(@PathVariable UUID id, @RequestBody NotebookAccess access) {
        memory.setNotebook(TenantContext.require(), id, access.enabled());
        return settings();
    }

    @PutMapping("/notes/{id}")
    public Map<String, Object> note(@PathVariable UUID id, @RequestBody NoteAccess access) {
        memory.setNote(TenantContext.require(), id, access.enabled());
        return Map.of("ok", true);
    }

    @PutMapping("/notebooks/{id}/automatic")
    public Map<String, Object> automaticNotebook(@PathVariable UUID id, @RequestBody NotebookAccess access) {
        memory.setAutomaticNotebook(TenantContext.require(), id, access.enabled());
        return settings();
    }

    @PutMapping("/notes/{id}/automatic")
    public Map<String, Object> automaticNote(@PathVariable UUID id, @RequestBody NotebookAccess access) {
        memory.pauseAutomaticNote(TenantContext.require(), id, !access.enabled());
        return Map.of("ok", true);
    }
}
