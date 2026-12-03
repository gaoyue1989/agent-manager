package io.agentmanager.framework.controller;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(value = DebugAguiController.class, properties = "agent.agui.enabled=true")
class DebugAguiControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Test
    void debugAguiPageShouldReturnHtml() throws Exception {
        mockMvc.perform(get("/debug-agui/"))
            .andExpect(status().isOk())
            .andExpect(content().contentTypeCompatibleWith("text/html"))
            .andExpect(content().string(org.hamcrest.Matchers.containsString("AG-UI")));
    }

    @Test
    void noTrailingSlashShouldRedirectRelative() throws Exception {
        mockMvc.perform(get("/debug-agui"))
            .andExpect(status().isFound())
            .andExpect(redirectedUrl("debug-agui/"));
    }

    @Test
    void forwardedPrefixShouldBePreservedInRedirect() throws Exception {
        mockMvc.perform(get("/debug-agui").header("X-Forwarded-Prefix", "/agent/release-agent"))
            .andExpect(status().isFound())
            .andExpect(header().string("Location", "/agent/release-agent/debug-agui/"));
    }

    @Test
    void maliciousForwardedPrefixShouldFallBackToRelativeRedirect() throws Exception {
        for (var evil : new String[] {"//evil.com", "/\\evil.com", "/\t/evil.com", "http://evil.com"}) {
            mockMvc.perform(get("/debug-agui").header("X-Forwarded-Prefix", evil))
                .andExpect(status().isFound())
                .andExpect(header().string("Location", "debug-agui/"));
        }
    }
}
