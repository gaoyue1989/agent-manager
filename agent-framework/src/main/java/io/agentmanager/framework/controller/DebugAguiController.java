package io.agentmanager.framework.controller;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

import org.springframework.core.io.ClassPathResource;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import io.agentmanager.framework.util.ExternalUrlSupport;

@RestController
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(
    name = "agent.debug.agui-enabled", havingValue = "true")
@RequestMapping("/debug-agui")
public class DebugAguiController {

    @GetMapping
    public void redirectToSlash(jakarta.servlet.http.HttpServletRequest req,
                                jakarta.servlet.http.HttpServletResponse resp) throws IOException {
        var prefix = ExternalUrlSupport.safeLocationPrefix(req);
        if (prefix != null) {
            resp.setHeader("Location", prefix + "/debug-agui/");
            resp.setStatus(302);
        } else {
            resp.sendRedirect("debug-agui/");
        }
    }

    @GetMapping(value = {"/"}, produces = MediaType.TEXT_HTML_VALUE)
    public ResponseEntity<String> debugAguiPage() {
        try {
            var resource = new ClassPathResource("static/debug-agui/index.html");
            if (!resource.exists()) {
                return ResponseEntity.notFound().build();
            }
            var content = new String(resource.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            return ResponseEntity.ok().contentType(MediaType.TEXT_HTML).body(content);
        } catch (IOException e) {
            return ResponseEntity.notFound().build();
        }
    }
}
