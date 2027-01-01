package dev.releaselens;

import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ResponseBody;

@Controller
class ConsoleController {
    private final String grafanaUrl;

    private final String tempoDatasourceUid;

    ConsoleController(@Value("${releaselens.grafana-url}") String grafanaUrl,
            @Value("${releaselens.grafana-tempo-uid}") String tempoDatasourceUid) {
        this.grafanaUrl = grafanaUrl;
        this.tempoDatasourceUid = tempoDatasourceUid;
    }

    @GetMapping("/api/v1/console/settings")
    @ResponseBody
    Map<String, String> settings() {
        return Map.of("grafanaUrl", grafanaUrl, "tempoDatasourceUid", tempoDatasourceUid);
    }

    @GetMapping({"/", "/console", "/console/"})
    String console() {
        return "redirect:/console/index.html";
    }
}
