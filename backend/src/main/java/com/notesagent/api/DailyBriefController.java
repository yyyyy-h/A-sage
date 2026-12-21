package com.notesagent.api;

import com.notesagent.chat.ChiefOfStaff;
import com.notesagent.chat.DailyBrief;
import com.notesagent.tenant.TenantContext;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.UUID;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/workspace/brief")
public class DailyBriefController {
    private final ChiefOfStaff chief;
    private final DailyBrief briefs;
    public DailyBriefController(ChiefOfStaff chief, DailyBrief briefs) {
        this.chief=chief;
        this.briefs=briefs;
    }
    @GetMapping
    public DailyBrief.Brief read(@RequestParam ZoneId zone) {
        return chief.brief(TenantContext.require(),zone.getId(),false);
    }
    @PostMapping
    public DailyBrief.Brief analyze(@RequestParam ZoneId zone,@RequestParam(defaultValue="false") boolean automatic) {
        var owner=TenantContext.require();
        boolean first=briefs.claim(owner,LocalDate.now(zone));
        return chief.brief(owner,zone.getId(),first || !automatic);
    }
    @PutMapping("/{id}")
    public DailyBrief.Brief correct(@PathVariable UUID id,@RequestParam ZoneId zone,
                                    @RequestParam LocalDate day,@RequestParam String level) {
        if (!LocalDate.now(zone).equals(day)) throw new ApiException(409,"DAY_CHANGED","日期已变化，请刷新简报");
        var owner=TenantContext.require();
        briefs.correct(owner,day,id,level);
        return chief.brief(owner,zone.getId(),false);
    }
}
