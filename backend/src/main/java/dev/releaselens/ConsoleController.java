package dev.releaselens;

import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

@Controller
class ConsoleController {
    @GetMapping({"/", "/console", "/console/"})
    String console() {
        return "redirect:/console/index.html";
    }
}
