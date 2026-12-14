package io.agentmanager.framework.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.agentmanager.framework.config.AgentManagerProperties;

/**
 * SkillManageService 测试：zip 上传/解压、删除、启停状态管理。
 */
class SkillManageServiceTest {

    @TempDir
    Path tempDir;

    private Path skillsDir;
    private AgentManagerProperties props;

    @BeforeEach
    void setUp() throws IOException {
        skillsDir = tempDir.resolve("skills");
        Files.createDirectories(skillsDir);
        props = new AgentManagerProperties(
            new AgentManagerProperties.LLMConfig("sk-test", "gpt-4", "https://api.openai.com/v1", "openai", 0.7, 4096, 120, true, 0, "", null),
            new AgentManagerProperties.ServerConfig("0.0.0.0", 8100),
            new AgentManagerProperties.CheckpointConfig("jdbc:mysql://localhost:3306/test", "user", "pass", "test"),
            tempDir.toString(),
            "",
            new AgentManagerProperties.CleanupConfig(30, 60, 20, 30, 7),
            new AgentManagerProperties.FileConfig(true, 20, 20, "image/*,text/plain,application/zip", 5, 15, 50, true, 7, "local", "", "", "", "", "agent-files", ""),
            new AgentManagerProperties.SseConfig(20, 5, 256, 300),
            AgentManagerProperties.HarnessConfig.defaults()
        );
    }

    private SkillManageService createService() {
        return new SkillManageService(props);
    }

    // ========== 上传测试 ==========

    @Test
    void uploadFlatZipShouldExtractCorrectly() throws IOException {
        // 扁平结构：zip 根目录包含 SKILL.md
        var zipBytes = createFlatZip("test-skill", "A test skill", "1.0.0");
        var service = createService();
        var name = service.uploadSkill(new ByteArrayInputStream(zipBytes), "test-skill.zip");

        assertEquals("test-skill", name);
        assertTrue(Files.isDirectory(skillsDir.resolve("test-skill")));
        assertTrue(Files.isRegularFile(skillsDir.resolve("test-skill").resolve("SKILL.md")));
    }

    @Test
    void uploadWrappedZipShouldExtractCorrectly() throws IOException {
        // 包裹结构：zip 内一层子目录包含 SKILL.md
        var zipBytes = createWrappedZip("my-skill", "Wrapped skill", "2.0.0");
        var service = createService();
        var name = service.uploadSkill(new ByteArrayInputStream(zipBytes), "my-skill.zip");

        assertEquals("my-skill", name);
        assertTrue(Files.isRegularFile(skillsDir.resolve("my-skill").resolve("SKILL.md")));
    }

    @Test
    void uploadMultiLevelWrappedZipShouldExtractCorrectly() throws IOException {
        // 多层包裹：用户对整个文件夹压缩，zip 内含多级父目录（outer/inner/SKILL.md）
        var baos = new java.io.ByteArrayOutputStream();
        try (var zos = new ZipOutputStream(baos)) {
            zos.putNextEntry(new ZipEntry("outer/"));
            zos.closeEntry();
            zos.putNextEntry(new ZipEntry("outer/inner/SKILL.md"));
            zos.write("---\nname: deep-skill\n---\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            zos.closeEntry();
            zos.putNextEntry(new ZipEntry("outer/inner/scripts/a.sh"));
            zos.write("echo a".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        var service = createService();
        var name = service.uploadSkill(new ByteArrayInputStream(baos.toByteArray()), "deep.zip");

        assertEquals("deep-skill", name);
        assertTrue(Files.isRegularFile(skillsDir.resolve("deep-skill").resolve("SKILL.md")));
        assertTrue(Files.isRegularFile(skillsDir.resolve("deep-skill").resolve("scripts").resolve("a.sh")),
            "多层包裹下的资源文件也要落到技能根");
    }

    @Test
    void uploadZipWithoutSkillMdShouldFail() throws IOException {
        // 没有 SKILL.md → 报错
        var zipBytes = createZipWithoutSkillMd();
        var service = createService();
        var ex = org.junit.jupiter.api.Assertions.assertThrows(
            IllegalArgumentException.class,
            () -> service.uploadSkill(new ByteArrayInputStream(zipBytes), "bad.zip")
        );
        assertTrue(ex.getMessage().contains("SKILL.md"));
    }

    @Test
    void uploadZipWithGbkSkillMdShouldTranscodeToUtf8() throws IOException {
        // SKILL.md 为 GBK（Windows 记事本 ANSI）→ 解压阶段自动转成 UTF-8 安装，技能名正常解析
        var baos = new java.io.ByteArrayOutputStream();
        var original = "---\nname: gbk-skill\ndescription: 中文编码测试\n---\n正文";
        try (var zos = new ZipOutputStream(baos)) {
            var gbkMd = original.getBytes(java.nio.charset.Charset.forName("GBK"));
            zos.putNextEntry(new ZipEntry("SKILL.md"));
            zos.write(gbkMd);
            zos.closeEntry();
        }
        var service = createService();
        var name = service.uploadSkill(new ByteArrayInputStream(baos.toByteArray()), "gbk.zip");

        assertEquals("gbk-skill", name, "GBK frontmatter 的技能名应正常解析");
        var installed = skillsDir.resolve("gbk-skill").resolve("SKILL.md");
        assertEquals(original, Files.readString(installed, java.nio.charset.StandardCharsets.UTF_8),
            "GBK SKILL.md 必须转成 UTF-8 落盘");
        assertEquals("中文编码测试", readDescription(service, "gbk-skill"));
    }

    @Test
    void uploadShouldOverwriteExistingSkill() throws IOException {
        var service = createService();
        // 先上传 v1
        var zipV1 = createFlatZip("overwrite-test", "Version 1", "1.0.0");
        service.uploadSkill(new ByteArrayInputStream(zipV1), "test.zip");
        assertEquals("Version 1", readDescription(service, "overwrite-test"));

        // 再上传 v2 覆盖
        var zipV2 = createFlatZip("overwrite-test", "Version 2", "2.0.0");
        service.uploadSkill(new ByteArrayInputStream(zipV2), "test.zip");
        assertEquals("Version 2", readDescription(service, "overwrite-test"));
    }

    // ========== 批量上传测试 ==========

    @Test
    void uploadSkillsBatchRejectsDuplicateNamesWithoutMutatingSkillsDir() throws IOException {
        // all-or-nothing：批量内重复名在校验循环即抛（本地模式的复制发生在循环全部通过后），
        // skillsDir 不得残留半套产物
        var service = createService();
        var zipA = createFlatZip("dup-skill", "A", "1.0.0");
        var zipB = createFlatZip("dup-skill", "B", "2.0.0");

        var ex = org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
            () -> service.uploadSkillsBatch(List.of(
                new SkillManageService.UploadedZip(new ByteArrayInputStream(zipA), "a.zip"),
                new SkillManageService.UploadedZip(new ByteArrayInputStream(zipB), "b.zip"))));

        assertTrue(ex.getMessage().contains("重复"), ex.getMessage());
        try (var stream = Files.list(skillsDir)) {
            assertTrue(stream.filter(Files::isDirectory).findAny().isEmpty(),
                "校验失败不得在 skillsDir 落盘任何技能目录");
        }
    }

    @Test
    void uploadSkillsBatchRejectsReservedNames() throws IOException {
        // 保留顶层名（_bundles/_manifest.json 等）与单包上传同一红线
        var service = createService();
        var reserved = createFlatZip("_bundles", "reserved", "1.0.0");

        var ex = org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
            () -> service.uploadSkillsBatch(List.of(
                new SkillManageService.UploadedZip(new ByteArrayInputStream(reserved), "reserved.zip"))));

        assertTrue(ex.getMessage().contains("保留"), ex.getMessage());
        try (var stream = Files.list(skillsDir)) {
            assertTrue(stream.filter(Files::isDirectory).findAny().isEmpty(),
                "保留名校验失败不得在 skillsDir 落盘");
        }
    }

    @Test
    void uploadSkillsBatchReplacesExistingCanonicalDirAndKeepsUnrelated() throws IOException {
        // 覆盖语义：存量目录 frontmatter 规范名与新技能名撞名 → 旧目录删除、新目录落盘；
        // 无关存量目录不得被动
        var service = createService();
        Files.createDirectories(skillsDir.resolve("Old_Case"));
        Files.writeString(skillsDir.resolve("Old_Case").resolve("SKILL.md"),
            "---\nname: replace-me\n---\nold content", java.nio.charset.StandardCharsets.UTF_8);
        Files.createDirectories(skillsDir.resolve("other-skill"));
        Files.writeString(skillsDir.resolve("other-skill").resolve("SKILL.md"),
            "---\nname: other-skill\n---\nkeep me", java.nio.charset.StandardCharsets.UTF_8);

        var zip = createFlatZip("replace-me", "New content", "2.0.0");
        var result = service.uploadSkillsBatch(List.of(
            new SkillManageService.UploadedZip(new ByteArrayInputStream(zip), "replace-me.zip")));

        assertEquals(List.of("replace-me"), result.names());
        assertEquals(0L, result.revision(), "本地（非 S3）模式 revision 恒 0");
        assertFalse(Files.exists(skillsDir.resolve("Old_Case")), "规范名撞名的存量目录必须被替换删除");
        assertTrue(Files.isRegularFile(skillsDir.resolve("replace-me").resolve("SKILL.md")));
        assertTrue(Files.isDirectory(skillsDir.resolve("other-skill")), "无关存量目录不得被动");
    }

    // ========== 删除测试 ==========

    @Test
    void deleteExistingSkillShouldSucceed() throws IOException {
        var service = createService();
        var zipBytes = createFlatZip("del-me", "To delete", "1.0.0");
        service.uploadSkill(new ByteArrayInputStream(zipBytes), "del.zip");

        assertTrue(service.deleteSkill("del-me"));
        assertFalse(Files.exists(skillsDir.resolve("del-me")));
    }

    @Test
    void deleteNonexistentSkillShouldReturnFalse() throws IOException {
        var service = createService();
        assertFalse(service.deleteSkill("ghost"));
    }

    /**
     * 删除失败（如 /config 为只读挂载、权限不足）必须显式抛 IOException，
     * 不得静默吞掉后谎报成功（止血方案：调用方须能区分「真删了」与「没删掉」）。
     */
    @Test
    void deleteShouldThrowWhenDirectoryCannotBeRemoved() throws IOException {
        org.junit.jupiter.api.Assumptions.assumeTrue(
            FileSystems.getDefault().supportedFileAttributeViews().contains("posix"),
            "需要 POSIX 权限支持才能模拟不可删除目录");
        // root 不受 POSIX 权限位约束（仍可删除只读目录内容），无法构造删除失败场景；
        // 非 root 的 CI runner 正常执行本用例。
        org.junit.jupiter.api.Assumptions.assumeFalse(
            "root".equals(System.getProperty("user.name")),
            "root 绕过 POSIX 权限，无法模拟不可删除目录");
        var service = createService();
        service.uploadSkill(new ByteArrayInputStream(createFlatZip("locked", "x", "1.0.0")), "locked.zip");

        var dir = skillsDir.resolve("locked");
        var original = Files.getPosixFilePermissions(dir);
        // 去掉目录写权限：其下文件删除失败，目录因非空也无法删除
        Files.setPosixFilePermissions(dir,
            EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_EXECUTE));
        try {
            var ex = org.junit.jupiter.api.Assertions.assertThrows(
                IOException.class, () -> service.deleteSkill("locked"));
            assertTrue(ex.getMessage().contains("仍存在"), ex.getMessage());
            assertTrue(Files.exists(dir), "删除失败时目录必须保留，不得谎报已删");
        } finally {
            Files.setPosixFilePermissions(dir, original);
        }
    }

    // ========== 启停测试 ==========

    @Test
    void toggleShouldSwitchState() throws IOException {
        var service = createService();
        var zipBytes = createFlatZip("toggle-test", "Toggle", "1.0.0");
        service.uploadSkill(new ByteArrayInputStream(zipBytes), "toggle.zip");

        // 初始启用
        assertFalse(service.isDisabled("toggle-test"));

        // 禁用
        boolean enabled = service.toggleSkill("toggle-test");
        assertFalse(enabled);
        assertTrue(service.isDisabled("toggle-test"));

        // 再启用
        enabled = service.toggleSkill("toggle-test");
        assertTrue(enabled);
        assertFalse(service.isDisabled("toggle-test"));
    }

    @Test
    void toggleNonexistentShouldThrow() throws IOException {
        var service = createService();
        org.junit.jupiter.api.Assertions.assertThrows(
            IllegalArgumentException.class,
            () -> service.toggleSkill("no-such-skill")
        );
    }

    @Test
    void disabledSetShouldPersist() throws IOException {
        var service = createService();
        var zipBytes = createFlatZip("persist-test", "Persist", "1.0.0");
        service.uploadSkill(new ByteArrayInputStream(zipBytes), "persist.zip");
        service.toggleSkill("persist-test"); // disable

        // 新 service 实例应该读取到持久化状态
        var service2 = new SkillManageService(props);
        assertTrue(service2.isDisabled("persist-test"));
    }

    // ========== 读取/修改 SKILL.md ==========

    @Test
    void readAndWriteSkillContent() throws IOException {
        var service = createService();
        var zipBytes = createFlatZip("edit-test", "Editable", "1.0.0");
        service.uploadSkill(new ByteArrayInputStream(zipBytes), "edit.zip");

        var content = service.readSkillContent("edit-test");
        assertNotNull(content);
        assertTrue(content.contains("Editable"));

        service.writeSkillContent("edit-test", "---\nname: edit-test\ndescription: Updated\n---\n# Updated\n");
        var updated = service.readSkillContent("edit-test");
        assertTrue(updated.contains("Updated"));
    }

    @Test
    void readNonexistentContentShouldThrow() throws IOException {
        var service = createService();
        org.junit.jupiter.api.Assertions.assertThrows(
            IllegalArgumentException.class,
            () -> service.readSkillContent("ghost")
        );
    }

    // ========== 列出目录 ==========

    @Test
    void listSkillDirsShouldReturnAll() throws IOException {
        var service = createService();
        service.uploadSkill(new ByteArrayInputStream(createFlatZip("a", "A", "1.0.0")), "a.zip");
        service.uploadSkill(new ByteArrayInputStream(createFlatZip("b", "B", "1.0.0")), "b.zip");

        var dirs = service.listSkillDirs();
        assertEquals(2, dirs.size());
        assertTrue(dirs.contains("a"));
        assertTrue(dirs.contains("b"));
    }

    // ========== 下载（导出 zip） ==========

    @Test
    void exportSkillZipShouldIncludeNestedFilesAndPreserveBytes() throws IOException {
        var service = createService();
        var skillDir = skillsDir.resolve("dl-test");
        Files.createDirectories(skillDir.resolve("scripts"));
        Files.writeString(skillDir.resolve("SKILL.md"), "---\nname: dl-test\n---\n# dl-test\n");
        Files.writeString(skillDir.resolve("scripts/run.sh"), "echo hi\n");
        var binary = new byte[] {0, 1, 2, 3, (byte) 0xFF, (byte) 0x80};
        Files.write(skillDir.resolve("scripts/asset.bin"), binary);

        var zip = service.exportSkillZip("dl-test");
        assertTrue(zip.isPresent());

        var entries = readZipEntries(zip.get());
        assertEquals(3, entries.size());
        assertTrue(entries.containsKey("SKILL.md"));
        assertTrue(entries.get("scripts/run.sh").length > 0);
        org.junit.jupiter.api.Assertions.assertArrayEquals(binary, entries.get("scripts/asset.bin"));
    }

    @Test
    void exportNonexistentSkillShouldReturnEmpty() throws IOException {
        var service = createService();
        assertTrue(service.exportSkillZip("ghost").isEmpty());
    }

    // ========== 规范名寻址（issue #480：目录名 ≠ frontmatter name） ==========

    @Test
    void canonicalNameShouldToggleWhenDirNameDiffers() throws IOException {
        var service = createService();
        writeMismatchedSkill("my-dir-name", "my-frontmatter-name");

        assertFalse(service.toggleSkill("my-frontmatter-name"));
        assertTrue(service.getDisabledSet().contains("my-frontmatter-name"));
        assertFalse(service.getDisabledSet().contains("my-dir-name"));
        assertTrue(service.isDisabled("my-frontmatter-name"));

        assertTrue(service.toggleSkill("my-frontmatter-name"));
        assertTrue(service.getDisabledSet().isEmpty());
    }

    @Test
    void legacyDirNameToggleShouldNormalizeToCanonicalName() throws IOException {
        var service = createService();
        writeMismatchedSkill("my-dir-name", "my-frontmatter-name");

        assertFalse(service.toggleSkill("my-dir-name"));
        assertTrue(service.getDisabledSet().contains("my-frontmatter-name"));
        assertFalse(service.getDisabledSet().contains("my-dir-name"));
        assertTrue(service.toggleSkill("my-dir-name"));
        assertTrue(service.getDisabledSet().isEmpty());
    }

    @Test
    void legacyDirNameStateFileEntriesShouldNormalizeOnRead() throws IOException {
        var service = createService();
        writeMismatchedSkill("my-dir-name", "my-frontmatter-name");
        Files.writeString(skillsDir.resolve(".skill-states.json"), "[\"my-dir-name\"]");

        assertEquals(java.util.Set.of("my-frontmatter-name"), service.getDisabledSet());
        assertTrue(service.isDisabled("my-frontmatter-name"));
        assertTrue(service.isDisabled("my-dir-name"));
    }

    @Test
    void readSkillContentShouldResolveByCanonicalName() throws IOException {
        var service = createService();
        writeMismatchedSkill("my-dir-name", "my-frontmatter-name");

        var content = service.readSkillContent("my-frontmatter-name");
        assertTrue(content.contains("my-frontmatter-name"));
    }

    @Test
    void writeSkillContentShouldResolveByCanonicalName() throws IOException {
        var service = createService();
        writeMismatchedSkill("my-dir-name", "my-frontmatter-name");

        service.writeSkillContent("my-frontmatter-name",
            "---\nname: my-frontmatter-name\ndescription: Rewritten\n---\n# Rewritten\n");

        var onDisk = Files.readString(skillsDir.resolve("my-dir-name").resolve("SKILL.md"));
        assertTrue(onDisk.contains("Rewritten"));
    }

    @Test
    void exportSkillZipShouldResolveByCanonicalName() throws IOException {
        var service = createService();
        writeMismatchedSkill("my-dir-name", "my-frontmatter-name");

        assertTrue(service.exportSkillZip("my-frontmatter-name").isPresent());
        assertTrue(service.exportSkillZip("my-dir-name").isPresent());
    }

    @Test
    void deleteSkillShouldResolveByCanonicalNameAndClearState() throws IOException {
        var service = createService();
        writeMismatchedSkill("my-dir-name", "my-frontmatter-name");
        service.toggleSkill("my-dir-name");

        assertTrue(service.deleteSkill("my-frontmatter-name"));
        assertFalse(Files.exists(skillsDir.resolve("my-dir-name")));
        assertTrue(service.getDisabledSet().isEmpty());
    }

    @Test
    void chineseParenthesesCanonicalNameShouldResolveAllOperations() throws IOException {
        var service = createService();
        writeMismatchedSkill("公文检查_内部_", "公文检查（内部）");

        assertTrue(service.readSkillContent("公文检查（内部）").contains("公文检查（内部）"));

        assertFalse(service.toggleSkill("公文检查（内部）"));
        assertTrue(service.getDisabledSet().contains("公文检查（内部）"));
        assertTrue(service.isDisabled("公文检查（内部）"));

        assertTrue(service.deleteSkill("公文检查（内部）"));
        assertFalse(Files.exists(skillsDir.resolve("公文检查_内部_")));
        assertTrue(service.getDisabledSet().isEmpty());
    }

    @Test
    void uploadSkillWithChineseParenthesesShouldKeepDirNameEqualToName() throws IOException {
        var service = createService();
        var zipBytes = createFlatZip("公文检查（内部）", "Chinese name", "1.0.0");

        var name = service.uploadSkill(new ByteArrayInputStream(zipBytes), "gongwen.zip");

        assertEquals("公文检查（内部）", name);
        assertTrue(Files.isDirectory(skillsDir.resolve("公文检查（内部）")));
        assertTrue(service.deleteSkill("公文检查（内部）"));
    }

    @Test
    void duplicateCanonicalNameShouldResolveByDirNameOrder() throws IOException {
        // issue #504 统一裁决：同规范名重复目录按目录名字典序首个命中（与 bundle 打包
        // 同口径，与文件系统扫描序无关；写入顺序与字典序相反以区分两种裁决）
        // ——#513 遗留的「扫描序首个」歧义在此收口
        var service = createService();
        writeMismatchedSkill("skill-old", "dup-skill");
        writeMismatchedSkill("skill-new", "dup-skill");

        assertTrue(service.deleteSkill("dup-skill"));

        assertFalse(Files.exists(skillsDir.resolve("skill-new")), "字典序首个（skill-new）被寻址命中并删除");
        assertTrue(Files.exists(skillsDir.resolve("skill-old")), "冲突目录保持不动");
    }

    @Test
    void resolveShouldRejectPathTraversal() throws IOException {
        var service = createService();
        Files.createDirectories(tempDir.resolve("outside"));
        Files.writeString(tempDir.resolve("outside").resolve("SKILL.md"), "x");

        org.junit.jupiter.api.Assertions.assertThrows(
            IllegalArgumentException.class, () -> service.deleteSkill("../outside"));
        assertTrue(Files.exists(tempDir.resolve("outside")));
        org.junit.jupiter.api.Assertions.assertThrows(
            IllegalArgumentException.class, () -> service.toggleSkill("../outside"));
        org.junit.jupiter.api.Assertions.assertThrows(
            IllegalArgumentException.class, () -> service.readSkillContent("../outside"));
    }

    private void writeMismatchedSkill(String dirName, String frontmatterName) throws IOException {
        var dir = skillsDir.resolve(dirName);
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("SKILL.md"),
            "---\nname: " + frontmatterName + "\ndescription: mismatched\n---\n# " + frontmatterName + "\n");
    }

    // ========== 工具方法 ==========

    private static Map<String, byte[]> readZipEntries(byte[] zipBytes) throws IOException {
        var out = new java.util.LinkedHashMap<String, byte[]>();
        try (var zis = new java.util.zip.ZipInputStream(new ByteArrayInputStream(zipBytes))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                if (!entry.isDirectory()) {
                    out.put(entry.getName(), zis.readAllBytes());
                }
                zis.closeEntry();
            }
        }
        return out;
    }

    private String readDescription(SkillManageService service, String name) throws IOException {
        var content = service.readSkillContent(name);
        // 简单提取 description 行
        for (var line : content.split("\n")) {
            if (line.trim().startsWith("description:")) {
                return line.substring("description:".length()).trim();
            }
        }
        return null;
    }

    private byte[] createFlatZip(String name, String description, String version) throws IOException {
        var baos = new java.io.ByteArrayOutputStream();
        try (var zos = new ZipOutputStream(baos)) {
            var skillMd = "---\nname: " + name + "\ndescription: " + description + "\nversion: " + version + "\n---\n\n# " + name + "\n";
            zos.putNextEntry(new ZipEntry("SKILL.md"));
            zos.write(skillMd.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        return baos.toByteArray();
    }

    private byte[] createWrappedZip(String name, String description, String version) throws IOException {
        var baos = new java.io.ByteArrayOutputStream();
        try (var zos = new ZipOutputStream(baos)) {
            var skillMd = "---\nname: " + name + "\ndescription: " + description + "\nversion: " + version + "\n---\n\n# " + name + "\n";
            zos.putNextEntry(new ZipEntry(name + "/SKILL.md"));
            zos.write(skillMd.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        return baos.toByteArray();
    }

    private byte[] createZipWithoutSkillMd() throws IOException {
        var baos = new java.io.ByteArrayOutputStream();
        try (var zos = new ZipOutputStream(baos)) {
            zos.putNextEntry(new ZipEntry("readme.txt"));
            zos.write("No SKILL.md here".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        return baos.toByteArray();
    }

    @Test
    void resolveSkillDirShouldPreferCanonicalNameIndexOverPhysicalDirName() throws Exception {
        var dirA = skillsDir.resolve("dirA");
        var dirFoo = skillsDir.resolve("foo");
        Files.createDirectories(dirA);
        Files.createDirectories(dirFoo);
        Files.writeString(dirA.resolve("SKILL.md"), "---\nname: foo\ndescription: real foo\n---\nCONTENT-OF-FOO");
        Files.writeString(dirFoo.resolve("SKILL.md"), "---\nname: bar\ndescription: real bar\n---\nCONTENT-OF-BAR");

        var service = createService();
        assertTrue(service.readSkillContent("foo").contains("CONTENT-OF-FOO"));
        assertTrue(service.readSkillContent("bar").contains("CONTENT-OF-BAR"));

        service.deleteSkill("foo");
        assertFalse(Files.exists(dirA));
        assertTrue(Files.exists(dirFoo));
    }

    @Test
    void toggleSkillShouldNotRemapCanonicalNameToCollidingPhysicalDir621() throws Exception {
        var dirA = skillsDir.resolve("dirA");
        Files.createDirectories(dirA);
        Files.writeString(dirA.resolve("SKILL.md"), "---\nname: foo\ndescription: A\n---\n# Foo\n");
        var dirFoo = skillsDir.resolve("foo");
        Files.createDirectories(dirFoo);
        Files.writeString(dirFoo.resolve("SKILL.md"), "---\nname: bar\ndescription: B\n---\n# Bar\n");

        var service = createService();
        service.toggleSkill("foo");
        var disabled = service.getDisabledSet();
        assertTrue(disabled.contains("foo"), "foo must be disabled");
        assertFalse(disabled.contains("bar"), "bar must not be disabled");
    }

    @Test
    void resolveSkillDirShouldMatchCanonicalDirIndexOnDuplicateCanonicalName629() throws Exception {
        var dirA = skillsDir.resolve("a-dir");
        Files.createDirectories(dirA);
        Files.writeString(dirA.resolve("SKILL.md"), "---\nname: dup-skill\ndescription: A\n---\nCONTENT-A\n");
        var dirDup = skillsDir.resolve("dup-skill");
        Files.createDirectories(dirDup);
        Files.writeString(dirDup.resolve("SKILL.md"), "---\nname: dup-skill\ndescription: D\n---\nCONTENT-DUP\n");

        var service = createService();
        var content = service.readSkillContent("dup-skill");
        assertTrue(content.contains("CONTENT-A"), "must resolve lexicographically first canonical dir a-dir, got: " + content);
    }

    @Test
    void toggleSkillPersistsToSharedDbAcrossReplicasWhenSkillsDirIsReadOnly829() throws Exception {
        var skillDir = skillsDir.resolve("sys-skill");
        Files.createDirectories(skillDir);
        Files.writeString(skillDir.resolve("SKILL.md"), "---\nname: sys-skill\ndescription: sys\n---\n# Sys\n");
        var wsPodA = tempDir.resolve("pod-a-empty");
        var wsPodB = tempDir.resolve("pod-b-empty");
        Files.createDirectories(wsPodA);
        Files.createDirectories(wsPodB);

        var sharedRows = new java.util.concurrent.ConcurrentHashMap<String, java.util.Set<String>>();
        javax.sql.DataSource sharedDs = org.mockito.Mockito.mock(javax.sql.DataSource.class);
        org.mockito.Mockito.when(sharedDs.getConnection()).thenAnswer(inv -> {
            var conn = org.mockito.Mockito.mock(java.sql.Connection.class);
            var stmt = org.mockito.Mockito.mock(java.sql.Statement.class);
            org.mockito.Mockito.when(conn.createStatement()).thenReturn(stmt);
            org.mockito.Mockito.when(conn.prepareStatement(org.mockito.ArgumentMatchers.anyString())).thenAnswer(pi -> {
                String sql = pi.getArgument(0, String.class);
                var ps = org.mockito.Mockito.mock(java.sql.PreparedStatement.class);
                var params = new String[4];
                org.mockito.Mockito.doAnswer(a -> {
                    params[a.getArgument(0, Integer.class)] = a.getArgument(1, String.class);
                    return null;
                }).when(ps).setString(org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.anyString());
                if (sql.startsWith("SELECT")) {
                    org.mockito.Mockito.when(ps.executeQuery()).thenAnswer(qi -> {
                        var list = new java.util.ArrayList<>(sharedRows.getOrDefault(params[1], java.util.Set.of()));
                        var cursor = new int[]{-1};
                        var rs = org.mockito.Mockito.mock(java.sql.ResultSet.class);
                        org.mockito.Mockito.when(rs.next()).thenAnswer(ni -> ++cursor[0] < list.size());
                        org.mockito.Mockito.when(rs.getString(1)).thenAnswer(gi -> list.get(cursor[0]));
                        return rs;
                    });
                } else if (sql.startsWith("DELETE")) {
                    org.mockito.Mockito.when(ps.executeUpdate()).thenAnswer(di -> {
                        var set = sharedRows.get(params[1]);
                        if (set == null) return 0;
                        int removed = 0;
                        if (params[2] != null && set.remove(params[2])) removed++;
                        if (params[3] != null && set.remove(params[3])) removed++;
                        return removed;
                    });
                } else if (sql.startsWith("INSERT")) {
                    org.mockito.Mockito.when(ps.executeUpdate()).thenAnswer(bi -> {
                        sharedRows.computeIfAbsent(params[1], k -> java.util.concurrent.ConcurrentHashMap.newKeySet()).add(params[2]);
                        return 1;
                    });
                }
                return ps;
            });
            return conn;
        });

        var propsA = new AgentManagerProperties(null, null, null, tempDir.toString(), wsPodA.toString(), null, null, null, null, null);
        var propsB = new AgentManagerProperties(null, null, null, tempDir.toString(), wsPodB.toString(), null, null, null, null, null);
        var podA = new SkillManageService(propsA, sharedDs, null) {
            @Override
            public boolean isSkillsDirWritable() {
                return false;
            }
        };
        var podB = new SkillManageService(propsB, sharedDs, null) {
            @Override
            public boolean isSkillsDirWritable() {
                return false;
            }
        };

        assertTrue(podA.isReadOnly());
        assertTrue(podA.isToggleWritable());
        assertFalse(podA.toggleSkill("sys-skill"));
        assertFalse(Files.exists(wsPodA.resolve(".skill-states.json")));
        assertFalse(Files.exists(wsPodB.resolve(".skill-states.json")));
        assertFalse(Files.exists(skillsDir.resolve(".skill-states.json")));
        assertTrue(podB.getDisabledSet().contains("sys-skill"));
        assertTrue(podB.toggleSkill("sys-skill"));
        assertFalse(podA.getDisabledSet().contains("sys-skill"));

        var noDbPod = new SkillManageService(propsA, null, null) {
            @Override
            public boolean isSkillsDirWritable() {
                return false;
            }
        };
        assertFalse(noDbPod.isToggleWritable());
        org.junit.jupiter.api.Assertions.assertThrows(IOException.class, () -> noDbPod.toggleSkill("sys-skill"));
    }

    @Test
    void toggleSkillSurvivesS3ManifestBumpFailure() throws Exception {
        var skillDir = skillsDir.resolve("sys-skill");
        Files.createDirectories(skillDir);
        Files.writeString(skillDir.resolve("SKILL.md"), "---\nname: sys-skill\ndescription: sys\n---\n# Sys\n");

        var sharedRows = new java.util.concurrent.ConcurrentHashMap<String, java.util.Set<String>>();
        javax.sql.DataSource sharedDs = org.mockito.Mockito.mock(javax.sql.DataSource.class);
        org.mockito.Mockito.when(sharedDs.getConnection()).thenAnswer(inv -> {
            var conn = org.mockito.Mockito.mock(java.sql.Connection.class);
            var stmt = org.mockito.Mockito.mock(java.sql.Statement.class);
            org.mockito.Mockito.when(conn.createStatement()).thenReturn(stmt);
            org.mockito.Mockito.when(conn.prepareStatement(org.mockito.ArgumentMatchers.anyString())).thenAnswer(pi -> {
                String sql = pi.getArgument(0, String.class);
                var ps = org.mockito.Mockito.mock(java.sql.PreparedStatement.class);
                var params = new String[4];
                org.mockito.Mockito.doAnswer(a -> {
                    params[a.getArgument(0, Integer.class)] = a.getArgument(1, String.class);
                    return null;
                }).when(ps).setString(org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.anyString());
                if (sql.startsWith("SELECT")) {
                    org.mockito.Mockito.when(ps.executeQuery()).thenAnswer(qi -> {
                        var list = new java.util.ArrayList<>(sharedRows.getOrDefault(params[1], java.util.Set.of()));
                        var cursor = new int[]{-1};
                        var rs = org.mockito.Mockito.mock(java.sql.ResultSet.class);
                        org.mockito.Mockito.when(rs.next()).thenAnswer(ni -> ++cursor[0] < list.size());
                        org.mockito.Mockito.when(rs.getString(1)).thenAnswer(gi -> list.get(cursor[0]));
                        return rs;
                    });
                } else if (sql.startsWith("DELETE")) {
                    org.mockito.Mockito.when(ps.executeUpdate()).thenAnswer(di -> {
                        var set = sharedRows.get(params[1]);
                        if (set == null) return 0;
                        int removed = 0;
                        if (params[2] != null && set.remove(params[2])) removed++;
                        if (params[3] != null && set.remove(params[3])) removed++;
                        return removed;
                    });
                } else if (sql.startsWith("INSERT")) {
                    org.mockito.Mockito.when(ps.executeUpdate()).thenAnswer(bi -> {
                        sharedRows.computeIfAbsent(params[1], k -> java.util.concurrent.ConcurrentHashMap.newKeySet()).add(params[2]);
                        return 1;
                    });
                }
                return ps;
            });
            return conn;
        });

        var s3 = org.mockito.Mockito.mock(S3SkillSyncService.class);
        org.mockito.Mockito.doThrow(new java.io.IOException("s3 unavailable"))
            .when(s3).bumpRevisionAndPublishManifest();

        var service = new SkillManageService(props, sharedDs, null,
            io.agentmanager.framework.config.DbTableNames.unprefixed(), s3);

        assertFalse(service.toggleSkill("sys-skill"), "空库首次 toggle：DELETE 0 行 → INSERT disabled → 返回 false");
        org.mockito.Mockito.verify(s3, org.mockito.Mockito.times(1)).bumpRevisionAndPublishManifest();
        org.mockito.Mockito.verify(s3).markManifestDirty();
        assertFalse(Files.exists(skillsDir.resolve(".skill-states.json")), "S3/DB 模式不得回落写本地状态文件");
    }

    @Test
    void uploadSkillsBatchShouldRejectCrossEntryDirsToReplaceConflict() throws Exception {
        var existingDir = skillsDir.resolve("dir-a");
        Files.createDirectories(existingDir);
        Files.writeString(existingDir.resolve("SKILL.md"), "---\nname: skill-b\n---\n# old b");

        var zipA = buildSimpleSkillZip("dir-a", "dir-a");
        var zipB = buildSimpleSkillZip("skill-b", "skill-b");

        var svc = createService();
        var ex = org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () ->
            svc.uploadSkillsBatch(List.of(
                new SkillManageService.UploadedZip(new ByteArrayInputStream(zipA), "a.zip"),
                new SkillManageService.UploadedZip(new ByteArrayInputStream(zipB), "b.zip")
            ))
        );
        assertTrue(ex.getMessage().contains("目录替换冲突"));
    }

    @Test
    void cleanupStaleTempEntriesShouldReapOnlyOldPrefixedEntries() throws Exception {
        var svc = createService();
        var tmpRoot = svc.getTempRootDir();
        Files.createDirectories(tmpRoot);

        var staleBatch = Files.createTempDirectory(tmpRoot, "skill-batch-");
        var staleUpload = Files.createTempDirectory(tmpRoot, "skill-upload-");
        var staleRollback = Files.createTempDirectory(tmpRoot, "s3-skill-rollback-");
        var freshBatch = Files.createTempDirectory(tmpRoot, "skill-batch-");
        var unrelated = Files.createTempDirectory(tmpRoot, "keep-me-");

        var oldTime = java.nio.file.attribute.FileTime.from(java.time.Instant.now().minus(java.time.Duration.ofHours(5)));
        Files.setLastModifiedTime(staleBatch, oldTime);
        Files.setLastModifiedTime(staleUpload, oldTime);
        Files.setLastModifiedTime(staleRollback, oldTime);
        Files.setLastModifiedTime(unrelated, oldTime);

        int removed = svc.cleanupStaleTempEntries(java.time.Duration.ofHours(2));
        assertEquals(3, removed);
        assertFalse(Files.exists(staleBatch));
        assertFalse(Files.exists(staleUpload));
        assertFalse(Files.exists(staleRollback));
        assertTrue(Files.exists(freshBatch));
        assertTrue(Files.exists(unrelated));
    }

    private static byte[] buildSimpleSkillZip(String folder, String frontmatterName) throws IOException {
        var baos = new java.io.ByteArrayOutputStream();
        try (var zos = new ZipOutputStream(baos)) {
            zos.putNextEntry(new ZipEntry(folder + "/SKILL.md"));
            zos.write(("---\nname: " + frontmatterName + "\n---\n# skill").getBytes(java.nio.charset.StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        return baos.toByteArray();
    }
}
