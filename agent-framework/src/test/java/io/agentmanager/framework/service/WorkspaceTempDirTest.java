package io.agentmanager.framework.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.agentmanager.framework.config.AgentManagerProperties;

class WorkspaceTempDirTest {

    @TempDir
    Path tempDir;

    @Test
    void verifyZipArchiveIntegrityUsesProvidedTempRootWithoutResidue() throws Exception {
        Path tmpRoot = tempDir.resolve("workspace/tmp");
        var baos = new ByteArrayOutputStream();
        try (var zos = new ZipOutputStream(baos)) {
            zos.putNextEntry(new ZipEntry("demo/SKILL.md"));
            zos.write("---\nname: demo\ndescription: d\n---\nbody".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }

        SkillZipSupport.verifyZipArchiveIntegrity(baos.toByteArray(), tmpRoot);

        assertTrue(Files.isDirectory(tmpRoot));
        try (var files = Files.list(tmpRoot)) {
            assertEquals(0, files.count());
        }
    }

    @Test
    void skillManageServiceTempRootResolvesUnderWorkspaceBase() {
        Path configDir = tempDir.resolve("config");
        Path workspaceDir = tempDir.resolve("workspace");
        var props = new AgentManagerProperties(
            new AgentManagerProperties.LLMConfig("sk", "gpt-4", "http://localhost", "openai", 0.3, 4096, 60, false, 0, "", null),
            new AgentManagerProperties.ServerConfig("0.0.0.0", 8100),
            new AgentManagerProperties.CheckpointConfig("jdbc:mysql://localhost/t", "u", "p", "t"),
            configDir.toString(),
            workspaceDir.toString(),
            new AgentManagerProperties.CleanupConfig(30, 60, 20, 30, 7),
            new AgentManagerProperties.FileConfig(true, 20, 20, "image/*,text/plain", 5, 15, 50, true, 7,
                "local", "/data/files", "", "", "", "agent-files", ""),
            new AgentManagerProperties.SseConfig(20, 5, 256, 300),
            AgentManagerProperties.HarnessConfig.defaults()
        );
        var svc = new SkillManageService(props);
        assertEquals(workspaceDir.resolve("tmp"), svc.getTempRootDir());
    }
}
