package io.agentmanager.framework.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.test.util.ReflectionTestUtils;

import io.agentmanager.framework.config.AgentManagerProperties;
import io.agentmanager.framework.config.AgentScopeConfig;
import io.agentmanager.framework.config.OafConfigHolder;
import io.agentmanager.framework.model.OafConfig;
import io.agentmanager.framework.service.HarnessAgentFactory;
import io.agentmanager.framework.service.InternalToolRegistry;
import io.agentmanager.framework.service.McpToolRegistrar;
import io.agentmanager.framework.service.RemoteConfirmBridge;
import io.agentmanager.framework.service.SessionToolScopeService;
import io.agentmanager.framework.service.SkillManageService;
import io.agentmanager.framework.service.UserSkillService;
import io.agentmanager.framework.service.WorkspaceInitializer;

/**
 * 插件装配语义集成测试：BFPP 注册的手工单例必须被 {@code List<CustomTool>} 注入解析到——
 * 这是 HarnessAgentFactory（启动 + OAF reload 整包重建）与 InternalToolRegistry（/tools）
 * 两处消费方零改动共享插件工具的机制保证（tool-plugin-extension-plan §3.3/§3.4）。
 */
class ToolPluginAssemblyTest {

    private static final String SERVICES_PATH = "META-INF/services/io.agentmanager.framework.tool.ToolPlugin";
    private static final String ECHO_PLUGIN = "io.agentmanager.framework.tool.pluginfix.EchoPlugin";
    private static final String LIFECYCLE_PLUGIN = "io.agentmanager.framework.tool.pluginfix.LifecyclePlugin";

    @TempDir
    Path tmp;

    @BeforeEach
    void setUp() throws IOException {
        var pluginsDir = Files.createDirectories(tmp.resolve("plugins"));
        buildPluginJar(pluginsDir, "echo-tool.jar", ECHO_PLUGIN);
        System.setProperty(ToolPluginBootstrapper.PLUGINS_DIR_ENV, pluginsDir.toString());
        io.agentmanager.framework.tool.pluginfix.LifecyclePlugin.closed = false;
    }

    @AfterEach
    void tearDown() {
        System.clearProperty(ToolPluginBootstrapper.PLUGINS_DIR_ENV);
        io.agentmanager.framework.tool.pluginfix.LifecyclePlugin.closed = false;
    }

    @Test
    void pluginToolsShouldFlowIntoCustomToolListInjection() {
        new ApplicationContextRunner()
            .withUserConfiguration(BootstrapperImport.class, ConsumerConfig.class)
            .run(ctx -> {
                if (ctx.getStartupFailure() != null) {
                    throw new AssertionError("上下文启动失败", ctx.getStartupFailure());
                }
                assertEquals(Set.of("echo_query"),
                    ctx.getBean(InternalToolRegistry.class).runtimeCustomToolNames(),
                    "List<CustomTool> 注入应含且仅含插件工具");
            });
    }

    @Test
    void pluginToolsShouldReachRealConsumersAlongsideFrameworkTools() {
        new ApplicationContextRunner()
            .withUserConfiguration(BootstrapperImport.class, ConsumerConfig.class)
            .withBean(BusinessTools.class)
            .withBean(FileTools.class, () -> mock(FileTools.class))
            .withBean(AgentManagerProperties.class, () -> new AgentManagerProperties(
                new AgentManagerProperties.LLMConfig(
                    "k", "m", "http://localhost", "openai", 0.7, 4096, 120, true, 0, "", null),
                new AgentManagerProperties.ServerConfig("0.0.0.0", 8100),
                new AgentManagerProperties.CheckpointConfig(
                    "jdbc:mysql://localhost:3306/cp", "u", "p", "cp"),
                "/config", "", new AgentManagerProperties.CleanupConfig(30, 60, 20, 30, 7),
                new AgentManagerProperties.FileConfig(true, 20, 20,
                    "image/*,text/plain,text/markdown,text/csv,application/pdf",
                    5, 15, 50, true, 7, "local", "/data/files", "", "", "", "agent-files", ""),
                new AgentManagerProperties.SseConfig(20, 5, 256, 300), AgentManagerProperties.HarnessConfig.defaults()))
            .withBean(WorkspaceInitializer.class, () -> mock(WorkspaceInitializer.class))
            .withBean(McpToolRegistrar.class, () -> mock(McpToolRegistrar.class))
            .withBean(RemoteConfirmBridge.class, () -> mock(RemoteConfirmBridge.class))
            .withBean(UserSkillService.class, () -> mock(UserSkillService.class))
            .withBean(SkillManageService.class, () -> mock(SkillManageService.class))
            .withBean(SessionToolScopeService.class, () -> mock(SessionToolScopeService.class))
            .withBean(HarnessAgentFactory.class)
            .run(ctx -> {
                if (ctx.getStartupFailure() != null) {
                    throw new AssertionError("上下文启动失败", ctx.getStartupFailure());
                }
                var businessTools = ctx.getBean(BusinessTools.class);
                var fileTools = ctx.getBean(FileTools.class);
                var factoryTools = (List<?>) ReflectionTestUtils.getField(
                    ctx.getBean(HarnessAgentFactory.class), "customTools");
                assertEquals(
                    Set.of(businessTools.getClass().getName(), fileTools.getClass().getName(), ECHO_PLUGIN),
                    Set.copyOf(factoryTools.stream().map(t -> t.getClass().getName()).toList()),
                    "HarnessAgentFactory 构造注入应含框架工具与插件工具");

                var expectedNames = new HashSet<>(InternalToolRegistry.extractToolNames(businessTools));
                expectedNames.addAll(InternalToolRegistry.extractToolNames(fileTools));
                expectedNames.add("echo_query");
                assertEquals(expectedNames,
                    ctx.getBean(InternalToolRegistry.class).runtimeCustomToolNames(),
                    "InternalToolRegistry 应含框架工具与插件工具");
            });
    }

    /**
     * close() 生命周期回归（CR P1）：BFPP bean 提前实例化早于 CommonAnnotationBeanPostProcessor
     * 登记，@PreDestroy 不会被调；Bootstrapper 由此实现 DisposableBean——上下文关闭
     * （ApplicationContextRunner run() 结束即 close）后插件 close() 必须已被回调。
     */
    @Test
    void pluginCloseShouldRunOnContextClose() throws IOException {
        var pluginsDir = Path.of(System.getProperty(ToolPluginBootstrapper.PLUGINS_DIR_ENV));
        buildPluginJar(pluginsDir, "lifecycle.jar", LIFECYCLE_PLUGIN);
        Files.delete(pluginsDir.resolve("echo-tool.jar"));

        new ApplicationContextRunner()
            .withUserConfiguration(BootstrapperImport.class)
            .run(ctx -> {
                if (ctx.getStartupFailure() != null) {
                    throw new AssertionError("上下文启动失败", ctx.getStartupFailure());
                }
            });
        assertTrue(io.agentmanager.framework.tool.pluginfix.LifecyclePlugin.closed,
            "上下文关闭后插件 close() 应回调（DisposableBean 路径）");
    }

    @Configuration
    static class ConsumerConfig {

        @Bean
        OafConfigHolder oafConfigHolder() {
            return new OafConfigHolder(mock(OafConfig.class));
        }

        @Bean
        InternalToolRegistry internalToolRegistry(OafConfigHolder oafConfigHolder, List<CustomTool> customTools) {
            return new AgentScopeConfig().internalToolRegistry(oafConfigHolder, customTools);
        }
    }

    /** 以 @Import 注册 BFPP bean（等价于组件扫描发现） */
    @Configuration
    @Import(ToolPluginBootstrapper.class)
    static class BootstrapperImport {
    }

    private void buildPluginJar(Path pluginsDir, String jarName, String providerClass) throws IOException {
        var jar = pluginsDir.resolve(jarName);
        try (var jos = new JarOutputStream(Files.newOutputStream(jar))) {
            jos.putNextEntry(new JarEntry(SERVICES_PATH));
            jos.write(providerClass.getBytes(StandardCharsets.UTF_8));
            jos.closeEntry();
            var resource = providerClass.replace('.', '/') + ".class";
            try (InputStream in = getClass().getClassLoader().getResourceAsStream(resource)) {
                if (in == null) {
                    throw new IllegalStateException("测试类资源缺失: " + resource);
                }
                jos.putNextEntry(new JarEntry(resource));
                in.transferTo(jos);
                jos.closeEntry();
            }
        }
    }
}
