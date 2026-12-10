package com.notesagent.api;

import com.notesagent.chat.ChiefDayPlans;
import com.notesagent.tenant.TenantContext;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.LocalDate;
import java.util.UUID;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/workspace/day-plans/{day}")
public class ChiefDayPlanController {
    private final ChiefDayPlans plans;

    public ChiefDayPlanController(ChiefDayPlans plans) {
        this.plans = plans;
    }

    public record Save(@NotNull UUID revision, @NotNull ChiefDayPlans.Contents contents) {}
    public record Revision(@NotNull UUID revision) {}
    public record Generate(@Size(max = 4000) String instruction) {}

    @GetMapping
    public ChiefDayPlans.DayView get(@PathVariable LocalDate day, @RequestParam String zone) {
        return plans.get(TenantContext.require(), day, zone);
    }

    @PostMapping("/generate")
    public ChiefDayPlans.DayView generate(@PathVariable LocalDate day, @RequestParam String zone,
                                          @Valid @RequestBody Generate input) {
        return plans.generate(TenantContext.require(), day, zone, input.instruction());
    }

    @PutMapping
    public ChiefDayPlans.DayView save(@PathVariable LocalDate day, @RequestParam String zone, @Valid @RequestBody Save input) {
        return plans.save(TenantContext.require(), day, zone, input.revision(), input.contents());
    }

    @PostMapping("/apply")
    public ChiefDayPlans.DayView apply(@PathVariable LocalDate day, @RequestParam String zone,
                                        @Valid @RequestBody Revision input) {
        return plans.apply(TenantContext.require(), day, zone, input.revision());
    }
}
