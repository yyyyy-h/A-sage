package com.notesagent.api;

import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

@Controller
public class AppPageController {
    @GetMapping({"/{page:chat|notes|library|graph|review|terms|profile|tasks|calendar|chief-of-staff}", "/{page:chat|notes|library|graph|review|terms|profile|tasks|calendar|chief-of-staff}/",
            "/{page:chat|notes|library}/{id:[a-zA-Z0-9_-]+}", "/{page:chat|notes|library}/{id:[a-zA-Z0-9_-]+}/"})
    public String appPage() {
        return "forward:/index.html";
    }
}
