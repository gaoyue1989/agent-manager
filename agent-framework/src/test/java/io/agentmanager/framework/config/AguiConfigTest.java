package io.agentmanager.framework.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import io.agentmanager.framework.controller.AguiEventCodec;
import io.agentmanager.framework.controller.AguiRunController;
import io.agentmanager.framework.service.AgentRuntimeService;
import io.agentmanager.framework.service.McpToolRegistrar;
import io.agentmanager.framework.service.SessionEventBus;
import io.agentmanager.framework.service.SessionEventTailer;
import io.agentmanager.framework.service.SessionUserStore;
import io.agentmanager.framework.service.SkillInjectionService;
import io.agentmanager.framework.service.ToolAuditStore;
import io.agentmanager.framework.service.TurnLeaseStore;

class AguiConfigTest {

    @Configuration
    static class ControllerDeps {
        @Bean
        AgentManagerProperties agentManagerProperties() {
            return new AgentManagerProperties(
                mock(AgentManagerProperties.LLMConfig.class),
                mock(AgentManagerProperties.ServerConfig.class),
                mock(AgentManagerProperties.CheckpointConfig.class),
                "/test", "",
                mock(AgentManagerProperties.CleanupConfig.class),
                mock(AgentManagerProperties.FileConfig.class),
                new AgentManagerProperties.SseConfig(20, 5, 256, 300),
                AgentManagerProperties.HarnessConfig.defaults());
        }

        @Bean AgentRuntimeService runtimeService() { return mock(AgentRuntimeService.class); }
        @Bean TurnLeaseStore turnLeaseStore() { return mock(TurnLeaseStore.class); }
        @Bean SessionEventBus eventBus() { return mock(SessionEventBus.class); }
        @Bean SessionEventTailer tailer() { return mock(SessionEventTailer.class); }
        @Bean SessionUserStore sessionUserStore() { return mock(SessionUserStore.class); }
        @Bean SkillInjectionService skillInjectionService() { return mock(SkillInjectionService.class); }
        @Bean ToolAuditStore toolAuditStore() { return mock(ToolAuditStore.class); }
        @Bean McpToolRegistrar mcpToolRegistrar() { return mock(McpToolRegistrar.class); }
    }

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
        .withConfiguration(AutoConfigurations.of(AguiConfig.class))
        .withUserConfiguration(ControllerDeps.class, AguiRunController.class);

    @Test
    void defaultShouldAssembleCodecAndController() {
        runner.run(ctx -> {
            assertThat(ctx).hasSingleBean(AguiRunController.class);
            assertThat(ctx).hasSingleBean(AguiEventCodec.class);
            assertThat(ctx).hasSingleBean(AguiProperties.class);
            assertThat(ctx.getBean(AguiProperties.class).enabled()).isTrue();
        });
    }

    @Test
    void disabledShouldAssembleNothing() {
        runner.withPropertyValues("agent.agui.enabled=false").run(ctx -> {
            assertThat(ctx).doesNotHaveBean(AguiRunController.class);
            assertThat(ctx).doesNotHaveBean(AguiEventCodec.class);
            assertThat(ctx).doesNotHaveBean(AguiProperties.class);
        });
    }
}
