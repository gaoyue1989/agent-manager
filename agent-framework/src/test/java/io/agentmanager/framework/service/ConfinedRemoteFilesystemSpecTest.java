package io.agentmanager.framework.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.harness.agent.IsolationScope;
import io.agentscope.harness.agent.filesystem.AbstractFilesystem;
import io.agentscope.harness.agent.filesystem.CompositeFilesystem;
import io.agentscope.harness.agent.filesystem.remote.store.InMemoryStore;
import io.agentscope.harness.agent.tool.FilesystemTool;
import io.agentscope.harness.agent.workspace.WorkspacePathNormalizer;

class ConfinedRemoteFilesystemSpecTest {

    @TempDir
    Path tempDir;

    private Path workspace;
    private Path externalSecret;
    private AbstractFilesystem fs;
    private FilesystemTool tool;
    private RuntimeContext userACtx;
    private RuntimeContext userBCtx;

    @BeforeEach
    void setUp() throws Exception {
        workspace = tempDir.resolve("workspace");
        Files.createDirectories(workspace.resolve("user-a/uploads"));
        Files.createDirectories(workspace.resolve("user-b/uploads"));
        Files.writeString(workspace.resolve("user-a/uploads/own.txt"), "hello-from-user-a");
        Files.writeString(workspace.resolve("user-b/uploads/secret.txt"), "top-secret-user-b");

        externalSecret = tempDir.resolve("external-data/uploaded/secret.txt");
        Files.createDirectories(externalSecret.getParent());
        Files.writeString(externalSecret, "global-storage-secret");

        var spec = new ConfinedRemoteFilesystemSpec(new InMemoryStore())
                .isolationScope(IsolationScope.USER);
        fs = spec.toFilesystem(workspace, "test-agent", IsolationScope.USER.toNamespaceFactory());
        var normalizer = WorkspacePathNormalizer.of(workspace.toAbsolutePath().toString());
        tool = new FilesystemTool(fs, normalizer);

        userACtx = RuntimeContext.builder().userId("user-a").sessionId("sess-a").build();
        userBCtx = RuntimeContext.builder().userId("user-b").sessionId("sess-b").build();
    }

    @Test
    void returnsCompositeFilesystemForRemoteModeCompatibility() {
        assertInstanceOf(CompositeFilesystem.class, fs);
    }

    @Test
    void blocksRelativeTraversalToSiblingUserAcrossAllTools() {
        String readRes = tool.readFile(userACtx, "../user-b/uploads/secret.txt", null, null);
        assertTrue(readRes.startsWith("Error:"), readRes);
        assertFalse(readRes.contains("top-secret-user-b"));

        String deepRead = tool.readFile(userACtx, "uploads/../../user-b/uploads/secret.txt", null, null);
        assertTrue(deepRead.startsWith("Error:"), deepRead);

        String lsRes = tool.listFiles(userACtx, "..");
        assertTrue(lsRes.startsWith("Error:"), lsRes);
        assertFalse(lsRes.contains("user-b"));

        String globRes = tool.globFiles(userACtx, "**/*", "..", null);
        assertTrue(globRes.startsWith("Error:"), globRes);
        assertFalse(globRes.contains("secret.txt"));

        String grepRes = tool.grepFiles(userACtx, "top-secret", "..", null, null);
        assertTrue(grepRes.startsWith("Error:"), grepRes);
        assertFalse(grepRes.contains("top-secret-user-b"));

        String writeRes = tool.writeFile(userACtx, "../user-b/uploads/pwned.txt", "tampered");
        assertTrue(writeRes.startsWith("Error:"), writeRes);
        assertFalse(Files.exists(workspace.resolve("user-b/uploads/pwned.txt")));

        String editRes = tool.editFile(userACtx, "../user-b/uploads/secret.txt", "top-secret", "pwned", false);
        assertTrue(editRes.startsWith("Error:"), editRes);
    }

    @Test
    void blocksArbitraryAbsolutePathsIncludingExternalStorageAndSiblingWorkspace() {
        String externalRead = tool.readFile(userACtx, externalSecret.toAbsolutePath().toString(), null, null);
        assertTrue(externalRead.startsWith("Error:"), externalRead);
        assertFalse(externalRead.contains("global-storage-secret"));

        String externalLs = tool.listFiles(userACtx, externalSecret.getParent().toAbsolutePath().toString());
        assertTrue(externalLs.startsWith("Error:"), externalLs);

        String etcRead = tool.readFile(userACtx, "/etc/hostname", null, null);
        assertTrue(etcRead.startsWith("Error:"), etcRead);

        String doubleSlashSibling =
                "/" + workspace.toAbsolutePath() + "/user-b/uploads/secret.txt";
        String siblingAbsRead = tool.readFile(userACtx, doubleSlashSibling, null, null);
        assertTrue(siblingAbsRead.startsWith("Error:"), siblingAbsRead);
        assertFalse(siblingAbsRead.contains("top-secret-user-b"));

        String externalWrite = tool.writeFile(
                userACtx, tempDir.resolve("escaped.txt").toAbsolutePath().toString(), "x");
        assertTrue(externalWrite.startsWith("Error:"), externalWrite);
        assertFalse(Files.exists(tempDir.resolve("escaped.txt")));
    }

    @Test
    void anchorsRootListingGlobAndGrepToCallerNamespace() {
        String lsDot = tool.listFiles(userACtx, ".");
        assertTrue(lsDot.contains("uploads/"), lsDot);
        assertFalse(lsDot.contains("user-b"), lsDot);
        assertFalse(lsDot.contains("etc/"), lsDot);

        String lsSlash = tool.listFiles(userACtx, "/");
        assertTrue(lsSlash.contains("uploads/"), lsSlash);
        assertFalse(lsSlash.contains("user-b"), lsSlash);
        assertFalse(lsSlash.contains("etc/"), lsSlash);

        String grepDot = tool.grepFiles(userACtx, "top-secret", ".", null, null);
        assertFalse(grepDot.contains("top-secret-user-b"), grepDot);

        String grepSlash = tool.grepFiles(userACtx, "top-secret", "/", null, null);
        assertFalse(grepSlash.contains("top-secret-user-b"), grepSlash);

        String grepNull = tool.grepFiles(userACtx, "top-secret", null, null, null);
        assertFalse(grepNull.contains("top-secret-user-b"), grepNull);

        String grepOwn = tool.grepFiles(userACtx, "hello-from-user-a", ".", null, null);
        assertTrue(grepOwn.contains("hello-from-user-a"), grepOwn);

        String globRoot = tool.globFiles(userACtx, "**/*", ".", null);
        assertTrue(globRoot.contains("own.txt"), globRoot);
        assertFalse(globRoot.contains("secret.txt"), globRoot);
    }

    @Test
    void blocksSymlinkEscapeToSiblingUserOrExternalFile() throws Exception {
        Path linkToSibling = workspace.resolve("user-a/uploads/link-sibling.txt");
        Files.createSymbolicLink(linkToSibling, workspace.resolve("user-b/uploads/secret.txt"));

        String readSiblingLink = tool.readFile(userACtx, "uploads/link-sibling.txt", null, null);
        assertTrue(readSiblingLink.startsWith("Error:"), readSiblingLink);
        assertFalse(readSiblingLink.contains("top-secret-user-b"));

        Path linkToExternal = workspace.resolve("user-a/uploads/link-ext.txt");
        Files.createSymbolicLink(linkToExternal, externalSecret);

        String readExternalLink = tool.readFile(userACtx, "uploads/link-ext.txt", null, null);
        assertTrue(readExternalLink.startsWith("Error:"), readExternalLink);
        assertFalse(readExternalLink.contains("global-storage-secret"));
    }

    @Test
    void allowsLegitimateOwnWorkspaceAndRemoteKvOperations() {
        assertEquals("hello-from-user-a", tool.readFile(userACtx, "uploads/own.txt", null, null));
        assertEquals("hello-from-user-a", tool.readFile(userACtx, "./uploads/own.txt", null, null));
        assertEquals("hello-from-user-a", tool.readFile(userACtx, "uploads/../uploads/own.txt", null, null));

        String written = tool.writeFile(userACtx, "outputs/report.md", "draft-v1");
        assertFalse(written.startsWith("Error:"), written);
        assertEquals("draft-v1", tool.readFile(userACtx, "outputs/report.md", null, null));

        String edited = tool.editFile(userACtx, "outputs/report.md", "draft-v1", "final-v2", false);
        assertFalse(edited.startsWith("Error:"), edited);
        assertEquals("final-v2", tool.readFile(userACtx, "outputs/report.md", null, null));

        assertFalse(tool.writeFile(userACtx, "memory/a.md", "mem-a").startsWith("Error:"));
        assertEquals("mem-a", tool.readFile(userACtx, "memory/a.md", null, null));
        assertTrue(tool.readFile(userBCtx, "memory/a.md", null, null).startsWith("Error:"));
    }

    @Test
    void blocksDotEmptyAndReservedNamespaceSegments() {
        RuntimeContext dotCtx = RuntimeContext.builder().userId(".").build();
        String lsDot = tool.listFiles(dotCtx, ".");
        assertFalse(lsDot.contains("user-a"), lsDot);
        assertFalse(lsDot.contains("user-b"), lsDot);
        assertTrue(tool.readFile(dotCtx, "user-b/uploads/secret.txt", null, null).startsWith("Error:"));
        assertTrue(tool.writeFile(dotCtx, "user-b/uploads/pwned.txt", "x").startsWith("Error:"));

        RuntimeContext emptyCtx = RuntimeContext.builder().build();
        assertTrue(tool.readFile(emptyCtx, "user-b/uploads/secret.txt", null, null).startsWith("Error:"));

        RuntimeContext skillsCtx = RuntimeContext.builder().userId("skills").build();
        assertTrue(tool.writeFile(skillsCtx, "evil/SKILL.md", "bad").startsWith("Error:"));
    }

    @Test
    void blocksExactFileRouteSubpathAndSymlinkEscape() throws Exception {
        String r1 = tool.readFile(userACtx, "AGENTS.md/user-b/uploads/secret.txt", null, null);
        assertTrue(r1.startsWith("Error:"), r1);
        assertFalse(r1.contains("top-secret-user-b"));

        String r2 = tool.readFile(userACtx, "MEMORY.md/user-b/uploads/secret.txt", null, null);
        assertTrue(r2.startsWith("Error:"), r2);
        assertFalse(r2.contains("top-secret-user-b"));

        String r3 = tool.readFile(userACtx, "tools.json/user-b/uploads/secret.txt", null, null);
        assertTrue(r3.startsWith("Error:"), r3);
        assertFalse(r3.contains("top-secret-user-b"));

        String g1 = tool.grepFiles(userACtx, "top-secret", "AGENTS.md/", null, null);
        assertFalse(g1.contains("top-secret-user-b"), g1);

        Path linkAgents = workspace.resolve("AGENTS.md");
        Files.deleteIfExists(linkAgents);
        Files.createSymbolicLink(linkAgents, externalSecret);
        String r4 = tool.readFile(userACtx, "AGENTS.md", null, null);
        assertTrue(r4.startsWith("Error:"), r4);
        assertFalse(r4.contains("global-storage-secret"));
    }

    @Test
    void exactFileRouteGrepDoesNotScanWorkspaceAndMatchesOnlyExactFile() throws Exception {
        Files.writeString(workspace.resolve("AGENTS.md"), "# Agent\nNormal prompt\n");
        Files.writeString(workspace.resolve("tools.json"), "{}\n");
        String gAgents = tool.grepFiles(userACtx, "top-secret", "AGENTS.md", null, null);
        assertFalse(gAgents.contains("top-secret-user-b"), gAgents);
        String gTools = tool.grepFiles(userACtx, "top-secret", "tools.json", null, null);
        assertFalse(gTools.contains("top-secret-user-b"), gTools);
        String gDot = tool.grepFiles(userACtx, "top-secret", ".", null, null);
        assertFalse(gDot.contains("top-secret-user-b"), gDot);
        String gMatch = tool.grepFiles(userACtx, "Normal prompt", "AGENTS.md", null, null);
        assertTrue(gMatch.contains("Normal prompt"), gMatch);
    }

    @Test
    void blocksDotPrefixAndReservedSegmentsAndFileAnchors() throws Exception {
        Files.writeString(workspace.resolve(".agents.sha256"), "deadbeef1234567890");
        Files.createDirectories(workspace.resolve(".skills-cache/victim/private-skill"));
        Files.writeString(workspace.resolve(".skills-cache/victim/private-skill/SKILL.md"), "PRIVATE-SKILL");

        RuntimeContext shaCtx = RuntimeContext.builder().userId(".agents.sha256").build();
        assertTrue(tool.readFile(shaCtx, ".", null, null).startsWith("Error:"));
        assertFalse(tool.grepFiles(shaCtx, "top-secret", ".", null, null).contains("top-secret-user-b"));

        RuntimeContext cacheCtx = RuntimeContext.builder().userId(".skills-cache").build();
        assertTrue(tool.readFile(cacheCtx, "victim/private-skill/SKILL.md", null, null).startsWith("Error:"));
        assertTrue(tool.writeFile(cacheCtx, "victim/evil.txt", "x").startsWith("Error:"));

        RuntimeContext rulesCtx = RuntimeContext.builder().userId("rules").build();
        assertTrue(tool.writeFile(rulesCtx, "x.md", "x").startsWith("Error:"));

        RuntimeContext ltrCtx = RuntimeContext.builder().userId("large_tool_results").build();
        assertTrue(tool.writeFile(ltrCtx, "x.txt", "x").startsWith("Error:"));

        Files.writeString(workspace.resolve("file-as-anchor"), "plain-file");
        RuntimeContext fileAnchorCtx = RuntimeContext.builder().userId("file-as-anchor").build();
        assertTrue(tool.readFile(fileAnchorCtx, ".", null, null).startsWith("Error:"));
    }

    @Test
    void exactFileGuardPreservesMixedBatchOrderOnUploadAndDownload() throws Exception {
        Files.writeString(workspace.resolve("AGENTS.md"), "# Agent");
        var fs = new ConfinedRemoteFilesystemSpec(new io.agentscope.harness.agent.filesystem.remote.store.InMemoryStore())
                .isolationScope(IsolationScope.USER)
                .toFilesystem(workspace, "test-agent", null);

        var up = fs.uploadFiles(userACtx, java.util.List.of(
                java.util.Map.entry("AGENTS.md", "v1".getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                java.util.Map.entry("AGENTS.md/bad", "v2".getBytes(java.nio.charset.StandardCharsets.UTF_8))));
        assertEquals(2, up.size());
        assertTrue(up.get(0).isSuccess());
        assertFalse(up.get(1).isSuccess());

        var down = fs.downloadFiles(userACtx, java.util.List.of("AGENTS.md", "AGENTS.md/bad"));
        assertEquals(2, down.size());
        assertTrue(down.get(0).isSuccess());
        assertFalse(down.get(1).isSuccess());
    }

    @Test
    void exactFileGuardBlocksWriteDeleteMoveUploadWhenWorkspaceFileIsExternalSymlink() throws Exception {
        Path linkAgents = workspace.resolve("AGENTS.md");
        Files.deleteIfExists(linkAgents);
        Files.createSymbolicLink(linkAgents, externalSecret);

        var fs = new ConfinedRemoteFilesystemSpec(new io.agentscope.harness.agent.filesystem.remote.store.InMemoryStore())
                .isolationScope(IsolationScope.USER)
                .toFilesystem(workspace, "test-agent", null);

        assertFalse(fs.write(userACtx, "AGENTS.md", "x").isSuccess());
        assertFalse(fs.delete(userACtx, "AGENTS.md").isSuccess());
        assertFalse(fs.move(userACtx, "AGENTS.md", "AGENTS.md").isSuccess());
        var up = fs.uploadFiles(userACtx, java.util.List.of(
                java.util.Map.entry("AGENTS.md", "v1".getBytes(java.nio.charset.StandardCharsets.UTF_8))));
        assertEquals(1, up.size());
        assertFalse(up.get(0).isSuccess());
    }
}
