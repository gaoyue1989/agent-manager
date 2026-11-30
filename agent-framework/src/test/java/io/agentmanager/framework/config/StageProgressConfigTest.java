package io.agentmanager.framework.config;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class StageProgressConfigTest {

    @EnableConfigurationProperties(StageProgressConfig.class)
    static class EnableStageProgress {}

    private final ApplicationContextRunner runner =
        new ApplicationContextRunner().withUserConfiguration(EnableStageProgress.class);

    @Test
    void enabledFollowsPropertyAndDefaultsToTrue() {
        runner.withPropertyValues("agent.stage-progress.enabled=false").run(ctx -> {
            var props = ctx.getBean(StageProgressConfig.class);
            assertNotNull(props);
            assertFalse(props.enabled());
        });
        runner.run(ctx -> {
            var props = ctx.getBean(StageProgressConfig.class);
            assertNotNull(props);
            assertTrue(props.enabled());
        });
    }
}
