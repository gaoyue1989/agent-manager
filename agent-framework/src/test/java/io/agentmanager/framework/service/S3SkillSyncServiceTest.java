package io.agentmanager.framework.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermission;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;

import io.agentmanager.framework.config.AgentManagerProperties;
import io.agentmanager.framework.config.DbTableNames;
import io.agentmanager.framework.config.SkillStorageProperties;
import io.agentmanager.framework.sandbox.opensandbox.PackageSourceFingerprint;
import io.agentmanager.framework.sandbox.opensandbox.SkillBundleService;
import io.agentmanager.framework.service.storage.S3SkillStore;

class S3SkillSyncServiceTest {

    @TempDir
    Path tempDir;

    @Test
    void propertiesDefaultsAndNormalization() {
        var local = new SkillStorageProperties("local", "/oaf-skills-staging", "", "", "", "", "agent-files", "", 5000L, "merge");
        assertFalse(local.isS3());
        assertFalse(local.isOverwritePolicy());
        assertEquals("agent-files", local.syncKey());

        var s3 = new SkillStorageProperties("s3", "/oaf-skills-staging", "v1", "http://s3:9000", "ak", "sk", "bucket-a", "/oaf-skills/svc-1/", 3000L, "merge");
        assertTrue(s3.isS3());
        assertEquals("oaf-skills/svc-1", s3.normalizedPrefix());
        assertEquals("bucket-a/oaf-skills/svc-1", s3.syncKey());
    }

    @Test
    void multiReplicaSyncAndStrategyBUpgrade() throws Exception {
        var fakeS3 = new InMemoryS3SkillStore();
        var fakeDb = new InMemorySyncDb();
        var bundleA = mock(SkillBundleService.class);
        var bundleB = mock(SkillBundleService.class);

        Path stagingV1 = tempDir.resolve("staging-v1");
        writeSkill(stagingV1, "alpha", "---\nname: alpha\ndescription: v1\n---\nalpha-v1", true);
        writeSkill(stagingV1, "beta", "---\nname: beta\ndescription: v1\n---\nbeta-v1", false);

        Path configA = tempDir.resolve("pod-a-config");
        Path wsA = tempDir.resolve("pod-a-ws");
        Path configB = tempDir.resolve("pod-b-config");
        Path wsB = tempDir.resolve("pod-b-ws");

        var propsV1 = new SkillStorageProperties("s3", stagingV1.toString(), "v1", "", "", "", "bucket", "svc-1", 5000L, "merge");
        var syncA = new S3SkillSyncService(fakeS3, fakeDb.dataSource(), DbTableNames.of("p1_"), propsV1,
            configA.resolve("skills"), stagingV1, providerOf(bundleA));
        var syncB = new S3SkillSyncService(fakeS3, fakeDb.dataSource(), DbTableNames.of("p1_"), propsV1,
            configB.resolve("skills"), stagingV1, providerOf(bundleB));

        syncA.syncOnStartup();
        syncB.syncOnStartup();

        assertEquals(1L, syncA.appliedRevision());
        assertEquals(1L, syncB.appliedRevision());
        assertEquals(
            PackageSourceFingerprint.of(configA.resolve("skills")),
            PackageSourceFingerprint.of(configB.resolve("skills"))
        );
        assertEquals(1000L, Files.getLastModifiedTime(configA.resolve("skills/alpha/SKILL.md")).toMillis());
        assertTrue(Files.getPosixFilePermissions(configB.resolve("skills/alpha/scripts/run.sh"))
            .contains(PosixFilePermission.OWNER_EXECUTE));

        String fpBeforeEqualLenEdit = PackageSourceFingerprint.of(configA.resolve("skills"));
        var agentPropsA = new AgentManagerProperties(null, null, null, configA.toString(), wsA.toString(), null, null, null, null, null);
        var agentPropsB = new AgentManagerProperties(null, null, null, configB.toString(), wsB.toString(), null, null, null, null, null);
        var manageA = new SkillManageService(agentPropsA, fakeDb.dataSource(), null, DbTableNames.of("p1_"), syncA);
        var manageB = new SkillManageService(agentPropsB, fakeDb.dataSource(), null, DbTableNames.of("p1_"), syncB);

        assertFalse(manageA.isReadOnly());
        assertTrue(manageA.isToggleWritable());

        assertFalse(manageA.toggleSkill("alpha"));
        assertFalse(Files.exists(configA.resolve("skills/.skill-states.json")));
        assertTrue(manageB.getDisabledSet().contains("alpha"));

        manageA.writeSkillContent("alpha", "---\nname: alpha\ndescription: v2\n---\nalpha-v2");
        assertFalse(fpBeforeEqualLenEdit.equals(PackageSourceFingerprint.of(configA.resolve("skills"))));
        manageA.writeSkillContent("alpha", "---\nname: alpha\ndescription: runtime\n---\nalpha-runtime");
        syncB.pollAndSync();
        assertEquals("---\nname: alpha\ndescription: runtime\n---\nalpha-runtime", manageB.readSkillContent("alpha"));
        verify(bundleB, org.mockito.Mockito.atLeastOnce()).invalidateVersionCache();

        byte[] gammaZip = createSkillZip("gamma", "---\nname: gamma\ndescription: uploaded\n---\ngamma-body");
        assertEquals("gamma", manageA.uploadSkill(new ByteArrayInputStream(gammaZip), "gamma.zip"));
        syncB.pollAndSync();
        assertTrue(Files.isRegularFile(configB.resolve("skills/gamma/SKILL.md")));

        assertTrue(manageA.deleteSkill("beta"));
        syncB.pollAndSync();
        assertFalse(Files.exists(configB.resolve("skills/beta")));

        Path stagingV2 = tempDir.resolve("staging-v2");
        writeSkill(stagingV2, "alpha", "---\nname: alpha\ndescription: v2\n---\nalpha-v2-should-not-overwrite", false);
        writeSkill(stagingV2, "beta", "---\nname: beta\ndescription: v2\n---\nbeta-v2-should-not-resurrect", false);
        writeSkill(stagingV2, "delta", "---\nname: delta\ndescription: v2\n---\ndelta-v2-new", false);

        Path configC = tempDir.resolve("pod-c-config");
        var propsV2 = new SkillStorageProperties("s3", stagingV2.toString(), "v2", "", "", "", "bucket", "svc-1", 5000L, "merge");
        var syncC = new S3SkillSyncService(fakeS3, fakeDb.dataSource(), DbTableNames.of("p1_"), propsV2,
            configC.resolve("skills"), stagingV2, providerOf(null));
        syncC.syncOnStartup();

        assertEquals("---\nname: alpha\ndescription: runtime\n---\nalpha-runtime",
            Files.readString(configC.resolve("skills/alpha/SKILL.md")));
        assertFalse(Files.exists(configC.resolve("skills/beta")));
        assertTrue(Files.isRegularFile(configC.resolve("skills/gamma/SKILL.md")));
        assertTrue(Files.isRegularFile(configC.resolve("skills/delta/SKILL.md")));

        byte[] betaReuploadZip = createSkillZip("beta", "---\nname: beta\ndescription: reuploaded\n---\nbeta-back");
        var agentPropsC = new AgentManagerProperties(null, null, null, configC.toString(), tempDir.resolve("ws-c").toString(), null, null, null, null, null);
        var manageC = new SkillManageService(agentPropsC, fakeDb.dataSource(), null, DbTableNames.of("p1_"), syncC);
        assertEquals("beta", manageC.uploadSkill(new ByteArrayInputStream(betaReuploadZip), "beta.zip"));
        assertTrue(Files.isRegularFile(configC.resolve("skills/beta/SKILL.md")));
    }

    @Test
    void emptyS3CreatesSkillsDirAndPollFailureIsFailSoft() throws Exception {
        var fakeS3 = new InMemoryS3SkillStore();
        var fakeDb = new InMemorySyncDb();
        Path configDir = tempDir.resolve("empty-pod");
        var props = new SkillStorageProperties("s3", "", "v1", "", "", "", "bucket", "empty-svc", 5000L, "merge");
        var sync = new S3SkillSyncService(fakeS3, fakeDb.dataSource(), DbTableNames.unprefixed(), props,
            configDir.resolve("skills"), null, providerOf(null));

        sync.syncOnStartup();
        assertTrue(Files.isDirectory(configDir.resolve("skills")));
        assertEquals(0L, sync.appliedRevision());

        fakeS3.failDownloads = true;
        fakeDb.bumpRevision("bucket/empty-svc", 5L);
        sync.pollAndSync();
        assertEquals(0L, sync.appliedRevision());
    }

    @Test
    void s3SkillStoreRejectsBlankRequiredConfig() {
        var missingEndpoint = new SkillStorageProperties("s3", "/oaf-skills-staging", "v1", "", "ak", "sk", "bucket", "p", 5000L, "merge");
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, () -> new S3SkillStore(missingEndpoint));
        var missingAk = new SkillStorageProperties("s3", "/oaf-skills-staging", "v1", "http://127.0.0.1:9000", "", "sk", "bucket", "p", 5000L, "merge");
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, () -> new S3SkillStore(missingAk));
        var missingPrefix = new SkillStorageProperties("s3", "/oaf-skills-staging", "v1", "http://127.0.0.1:9000", "ak", "sk", "bucket", "", 5000L, "merge");
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, () -> new S3SkillStore(missingPrefix));
    }

    @Test
    void stagingWithBlankPackageVersionFailsFast() throws Exception {
        var fakeS3 = new InMemoryS3SkillStore();
        var fakeDb = new InMemorySyncDb();
        Path staging = tempDir.resolve("staging-no-ver");
        writeSkill(staging, "alpha", "---\nname: alpha\ndescription: v1\n---\nbody", false);
        var props = new SkillStorageProperties("s3", staging.toString(), "", "", "", "", "bucket", "svc-nv", 0L, "merge");
        var sync = new S3SkillSyncService(fakeS3, fakeDb.dataSource(), DbTableNames.unprefixed(), props,
            tempDir.resolve("cfg-nv/skills"), staging, providerOf(null));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, sync::syncOnStartup);
    }

    @Test
    void overwritePolicyReplacesRemoteSkillsAndClearsTombstones() throws Exception {
        var fakeS3 = new InMemoryS3SkillStore();
        var fakeDb = new InMemorySyncDb();
        Path stagingV1 = tempDir.resolve("ow-v1");
        writeSkill(stagingV1, "alpha", "---\nname: alpha\ndescription: v1\n---\nalpha-v1", false);
        Path cfgA = tempDir.resolve("ow-cfg-a");
        var propsV1 = new SkillStorageProperties("s3", stagingV1.toString(), "v1", "", "", "", "bucket", "ow-svc", 0L, "overwrite");
        var syncA = new S3SkillSyncService(fakeS3, fakeDb.dataSource(), DbTableNames.unprefixed(), propsV1,
            cfgA.resolve("skills"), stagingV1, providerOf(null));
        syncA.syncOnStartup();
        syncA.writeSkillContent("alpha", "---\nname: alpha\ndescription: rt\n---\nalpha-rt");
        syncA.deleteSkill("alpha", "alpha");

        Path stagingV2 = tempDir.resolve("ow-v2");
        writeSkill(stagingV2, "alpha", "---\nname: alpha\ndescription: v2\n---\nalpha-v2", false);
        Path cfgB = tempDir.resolve("ow-cfg-b");
        var propsV2 = new SkillStorageProperties("s3", stagingV2.toString(), "v2", "", "", "", "bucket", "ow-svc", 0L, "overwrite");
        var syncB = new S3SkillSyncService(fakeS3, fakeDb.dataSource(), DbTableNames.unprefixed(), propsV2,
            cfgB.resolve("skills"), stagingV2, providerOf(null));
        syncB.syncOnStartup();

        assertEquals("---\nname: alpha\ndescription: v2\n---\nalpha-v2",
            Files.readString(cfgB.resolve("skills/alpha/SKILL.md")));
        assertEquals("[]", fakeDb.deletedSkillsJson("bucket/ow-svc"));
    }

    @Test
    void fingerprintAndSdkRepositoryIgnoreHiddenSyncTempDir() throws Exception {
        Path skillsDir = tempDir.resolve("hidden-check/skills");
        writeSkill(skillsDir, "alpha", "---\nname: alpha\ndescription: demo\n---\nbody", false);
        Files.writeString(skillsDir.resolve("alpha/.env.example"), "K=V\n", StandardCharsets.UTF_8);

        String fpBefore = io.agentmanager.framework.sandbox.opensandbox.PackageSourceFingerprint.of(skillsDir);

        Path hiddenSync = skillsDir.resolve(".sync-99-abcdef12");
        writeSkill(hiddenSync, "beta", "---\nname: beta\ndescription: temp\n---\ntemp", false);

        String fpDuring = io.agentmanager.framework.sandbox.opensandbox.PackageSourceFingerprint.of(skillsDir);
        assertEquals(fpBefore, fpDuring);

        var repo = new io.agentscope.core.skill.repository.FileSystemSkillRepository(skillsDir, false);
        assertEquals(java.util.List.of("alpha"), repo.getAllSkillNames());
    }

    @Test
    void pollAndSyncSurvivesErrorThrowable() throws Exception {
        var fakeS3 = new InMemoryS3SkillStore();
        var fakeDb = new InMemorySyncDb();
        Path cfg = tempDir.resolve("err-cfg");
        var props = new SkillStorageProperties("s3", "", "v1", "", "", "", "bucket", "err-svc", 0L, "merge");
        var sync = new S3SkillSyncService(fakeS3, fakeDb.dataSource(), DbTableNames.unprefixed(), props,
            cfg.resolve("skills"), null, providerOf(null));
        sync.syncOnStartup();

        DataSource flakyDs = mock(DataSource.class);
        when(flakyDs.getConnection()).thenThrow(new NoClassDefFoundError("simulated"));
        var flakySync = new S3SkillSyncService(fakeS3, flakyDs, DbTableNames.unprefixed(), props,
            cfg.resolve("skills"), null, providerOf(null));
        var bootstrappedField = S3SkillSyncService.class.getDeclaredField("bootstrapped");
        bootstrappedField.setAccessible(true);
        ((java.util.concurrent.atomic.AtomicBoolean) bootstrappedField.get(flakySync)).set(true);
        org.junit.jupiter.api.Assertions.assertDoesNotThrow(flakySync::pollAndSync);
    }

    @Test
    void startupCleansStaleSyncDirs() throws Exception {
        var fakeS3 = new InMemoryS3SkillStore();
        var fakeDb = new InMemorySyncDb();
        Path skillsDir = tempDir.resolve("stale-cfg/skills");
        Path stale = skillsDir.resolve(".sync-12-deadbeef");
        writeSkill(stale, "leftover", "---\nname: leftover\ndescription: x\n---\nx", false);
        assertTrue(Files.isDirectory(stale));

        var props = new SkillStorageProperties("s3", "", "v1", "", "", "", "bucket", "stale-svc", 0L, "merge");
        var sync = new S3SkillSyncService(fakeS3, fakeDb.dataSource(), DbTableNames.unprefixed(), props,
            skillsDir, null, providerOf(null));
        sync.syncOnStartup();

        assertFalse(Files.exists(stale));
    }

    // ========== uploadSkillsBatch（S3 批量上传服务端）==========

    @Test
    void uploadSkillsBatchUploadsBundlesDeletesReplacedDirsAndBumpsManifest() throws Exception {
        var fakeS3 = new ManifestCapableStore();
        var fakeDb = new InMemorySyncDb();
        Path skillsDir = tempDir.resolve("batch-cfg/skills");
        Path extractRoot = tempDir.resolve("batch-extract/delta");
        writeSkill(extractRoot, "delta", "---\nname: delta\ndescription: uploaded\n---\ndelta-body", false);
        // 上一代遗留的旧目录对象（被本次批量替换）
        fakeS3.putSkillFile("Old_Dir", "SKILL.md", "old".getBytes(StandardCharsets.UTF_8));

        var props = new SkillStorageProperties("s3", "", "v1", "", "", "", "bucket", "batch-svc", 0L, "merge");
        var sync = new S3SkillSyncService(fakeS3, fakeDb.dataSource(), DbTableNames.unprefixed(), props,
            skillsDir, null, providerOf(null));

        long newRev = sync.uploadSkillsBatch(List.of(
            new S3SkillSyncService.BatchSkillEntry("delta", extractRoot.resolve("delta"),
                List.of("Old_Dir"))));

        assertEquals(1L, newRev, "行锁内 revision 必须递增 1");
        assertEquals(1L, sync.appliedRevision());
        assertTrue(fakeS3.objects.containsKey("delta/SKILL.md"), "新技能 bundle 目录对象必须上传");
        assertTrue(fakeS3.objects.keySet().stream().noneMatch(k -> k.startsWith("Old_Dir/")),
            "被替换旧目录的对象必须删除: " + fakeS3.objects.keySet());
        // 提交后 sync：新 revision 的 delta 已同步到本地 skillsDir
        assertTrue(Files.isRegularFile(skillsDir.resolve("delta/SKILL.md")), "提交后必须回灌本地目录");
        // manifest 写出：version/fingerprint/skills 名单
        assertNotNull(fakeS3.lastManifestBytes, "提交后必须发布 manifest");
        @SuppressWarnings("unchecked")
        Map<String, Object> manifest = new com.fasterxml.jackson.databind.ObjectMapper()
            .readValue(fakeS3.lastManifestBytes, Map.class);
        assertEquals(1, ((Number) manifest.get("version")).intValue());
        @SuppressWarnings("unchecked")
        var skills = (List<Map<String, Object>>) manifest.get("skills");
        assertEquals(List.of("delta"), skills.stream().map(m -> m.get("name")).toList());
        assertEquals(PackageSourceFingerprint.digest(skillsDir, List.of()), manifest.get("fingerprint"));
        // 新 bundle 内容对象上传（sha256 键）
        var sha = io.agentmanager.framework.service.storage.S3SkillStore
            .packDeterministicSkillDir(skillsDir.resolve("delta")).sha256();
        assertTrue(fakeS3.bundles.containsKey(sha), "bundle 内容对象必须上传: " + fakeS3.bundles.keySet());
    }

    @Test
    void uploadSkillsBatchSurvivesManifestPublishFailureAsFailSoft() throws Exception {
        // publish 失败 fail-soft：已提交 revision 与已上传 bundle 不回滚，仅置 manifestDirty
        //（下一拍 pollAndSync 对账重发布）
        var fakeS3 = new ManifestCapableStore();
        fakeS3.failManifestPut = true;
        var fakeDb = new InMemorySyncDb();
        Path skillsDir = tempDir.resolve("batch-fail-cfg/skills");
        Path extractRoot = tempDir.resolve("batch-fail-extract/solo");
        writeSkill(extractRoot, "solo", "---\nname: solo\ndescription: x\n---\nsolo-body", false);

        var props = new SkillStorageProperties("s3", "", "v1", "", "", "", "bucket", "batch-fail-svc", 0L, "merge");
        var sync = new S3SkillSyncService(fakeS3, fakeDb.dataSource(), DbTableNames.unprefixed(), props,
            skillsDir, null, providerOf(null));

        long newRev = sync.uploadSkillsBatch(List.of(
            new S3SkillSyncService.BatchSkillEntry("solo", extractRoot.resolve("solo"), List.of())));

        assertEquals(1L, newRev);
        assertEquals(1L, sync.appliedRevision(), "已提交 revision 不得因 publish 失败回滚");
        assertTrue(fakeS3.objects.containsKey("solo/SKILL.md"), "已上传 bundle 对象不得回滚");
        assertTrue(fakeS3.bundles.size() >= 1, "bundle 内容对象保持已上传");
        var dirtyField = S3SkillSyncService.class.getDeclaredField("manifestDirty");
        dirtyField.setAccessible(true);
        assertTrue(((java.util.concurrent.atomic.AtomicBoolean) dirtyField.get(sync)).get(),
            "publish 失败必须置 manifestDirty（fail-soft 语义）");
        assertNull(fakeS3.lastManifestBytes, "manifest 发布失败后不得留下成功假象");
    }

    private static void writeSkill(Path root, String name, String skillMd, boolean withExecScript) throws IOException {
        Path dir = root.resolve(name);
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("SKILL.md"), skillMd, StandardCharsets.UTF_8);
        if (withExecScript) {
            Path script = dir.resolve("scripts/run.sh");
            Files.createDirectories(script.getParent());
            Files.writeString(script, "#!/bin/sh\necho ok\n", StandardCharsets.UTF_8);
            Files.setPosixFilePermissions(script, EnumSet.of(
                PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE,
                PosixFilePermission.OWNER_EXECUTE
            ));
        }
    }

    private static byte[] createSkillZip(String dirName, String skillMd) throws IOException {
        var baos = new ByteArrayOutputStream();
        try (var zos = new ZipOutputStream(baos)) {
            zos.putNextEntry(new ZipEntry(dirName + "/SKILL.md"));
            zos.write(skillMd.getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        return baos.toByteArray();
    }

    @SuppressWarnings("unchecked")
    private static ObjectProvider<SkillBundleService> providerOf(SkillBundleService svc) {
        ObjectProvider<SkillBundleService> p = mock(ObjectProvider.class);
        when(p.getIfAvailable()).thenReturn(svc);
        return p;
    }

    private static class InMemoryS3SkillStore extends S3SkillStore {
        private final Map<String, StoredObject> objects = new ConcurrentHashMap<>();
        boolean failDownloads = false;

        InMemoryS3SkillStore() {
            super(mock(io.minio.MinioClient.class), "bucket", "prefix", false);
        }

        @Override
        public Set<String> listSkillDirs() {
            var dirs = new LinkedHashSet<String>();
            for (String key : objects.keySet()) {
                int slash = key.indexOf('/');
                if (slash > 0) {
                    dirs.add(key.substring(0, slash));
                }
            }
            return dirs;
        }

        @Override
        public Set<String> uploadSkillDir(String skillDirName, Path localDir) throws IOException {
            var uploaded = new LinkedHashSet<String>();
            try (var walk = Files.walk(localDir)) {
                for (Path file : walk.filter(Files::isRegularFile).toList()) {
                    String rel = localDir.relativize(file).toString().replace('\\', '/');
                    boolean exec = Files.getPosixFilePermissions(file).contains(PosixFilePermission.OWNER_EXECUTE);
                    objects.put(skillDirName + "/" + rel, new StoredObject(Files.readAllBytes(file), exec));
                    uploaded.add(rel);
                }
            }
            return uploaded;
        }

        @Override
        public void deleteStaleSkillFiles(String skillDirName, Set<String> keepRelPaths) {
            String p = skillDirName + "/";
            objects.keySet().removeIf(k -> k.startsWith(p) && !keepRelPaths.contains(k.substring(p.length())));
        }

        @Override
        public void putSkillFile(String skillDirName, String relPath, byte[] bytes) {
            objects.put(skillDirName + "/" + relPath, new StoredObject(bytes, false));
        }

        @Override
        public void deleteSkillDir(String skillDirName) {
            String p = skillDirName + "/";
            objects.keySet().removeIf(k -> k.startsWith(p));
        }

        @Override
        public boolean downloadSkillDir(String skillDirName, Path targetDir) throws IOException {
            String p = skillDirName + "/";
            boolean any = false;
            for (var entry : objects.entrySet()) {
                if (!entry.getKey().startsWith(p)) {
                    continue;
                }
                String rel = entry.getKey().substring(p.length());
                Path dest = targetDir.resolve(rel);
                Files.createDirectories(dest.getParent());
                Files.write(dest, entry.getValue().bytes());
                if (entry.getValue().executable()) {
                    Files.setPosixFilePermissions(dest, EnumSet.of(
                        PosixFilePermission.OWNER_READ,
                        PosixFilePermission.OWNER_WRITE,
                        PosixFilePermission.OWNER_EXECUTE
                    ));
                }
                any = true;
            }
            return any;
        }

        @Override
        public void downloadAllSkills(Path targetDir, long revision) throws IOException {
            if (failDownloads) {
                throw new IOException("simulated S3 outage");
            }
            Files.createDirectories(targetDir);
            FileTime mtime = FileTime.fromMillis(Math.max(0L, revision) * 1000L);
            for (var entry : objects.entrySet()) {
                Path dest = targetDir.resolve(entry.getKey());
                Files.createDirectories(dest.getParent());
                Files.write(dest, entry.getValue().bytes());
                if (entry.getValue().executable()) {
                    Files.setPosixFilePermissions(dest, EnumSet.of(
                        PosixFilePermission.OWNER_READ,
                        PosixFilePermission.OWNER_WRITE,
                        PosixFilePermission.OWNER_EXECUTE
                    ));
                }
                Files.setLastModifiedTime(dest, mtime);
            }
        }

        private record StoredObject(byte[] bytes, boolean executable) {}
    }

    /**
     * uploadSkillsBatch 用 fake：在技能目录对象之外补 bundle 内容对象表与 manifest 捕获。
     * bundle/manifest 与技能对象分表——技能对象的 downloadAllSkills 语义保持纯净
     * （bundle/manifest 键不落入本地回灌目录）。
     */
    private static class ManifestCapableStore extends S3SkillStore {
        final Map<String, StoredObject> objects = new ConcurrentHashMap<>();
        final Map<String, byte[]> bundles = new ConcurrentHashMap<>();
        volatile byte[] lastManifestBytes;
        volatile boolean failManifestPut = false;

        ManifestCapableStore() {
            super(mock(io.minio.MinioClient.class), "bucket", "batch-svc", false);
        }

        private record StoredObject(byte[] bytes, boolean executable) {}

        @Override
        public Set<String> uploadSkillDir(String skillDirName, Path localDir) throws IOException {
            var uploaded = new LinkedHashSet<String>();
            try (var walk = Files.walk(localDir)) {
                for (Path file : walk.filter(Files::isRegularFile).toList()) {
                    String rel = localDir.relativize(file).toString().replace('\\', '/');
                    objects.put(skillDirName + "/" + rel, new StoredObject(Files.readAllBytes(file), false));
                    uploaded.add(rel);
                }
            }
            return uploaded;
        }

        @Override
        public void deleteStaleSkillFiles(String skillDirName, Set<String> keepRelPaths) {
            String p = skillDirName + "/";
            objects.keySet().removeIf(k -> k.startsWith(p) && !keepRelPaths.contains(k.substring(p.length())));
        }

        @Override
        public void putSkillFile(String skillDirName, String relPath, byte[] bytes) {
            objects.put(skillDirName + "/" + relPath, new StoredObject(bytes, false));
        }

        @Override
        public void deleteSkillDir(String skillDirName) {
            String p = skillDirName + "/";
            objects.keySet().removeIf(k -> k.startsWith(p));
        }

        @Override
        public boolean downloadSkillDir(String skillDirName, Path targetDir) throws IOException {
            String p = skillDirName + "/";
            boolean any = false;
            for (var entry : objects.entrySet()) {
                if (!entry.getKey().startsWith(p)) {
                    continue;
                }
                Path dest = targetDir.resolve(entry.getKey().substring(p.length()));
                Files.createDirectories(dest.getParent());
                Files.write(dest, entry.getValue().bytes());
                any = true;
            }
            return any;
        }

        @Override
        public void downloadAllSkills(Path targetDir, long revision) throws IOException {
            Files.createDirectories(targetDir);
            FileTime mtime = FileTime.fromMillis(Math.max(0L, revision) * 1000L);
            for (var entry : objects.entrySet()) {
                Path dest = targetDir.resolve(entry.getKey());
                Files.createDirectories(dest.getParent());
                Files.write(dest, entry.getValue().bytes());
                Files.setLastModifiedTime(dest, mtime);
            }
        }

        @Override
        public boolean bundleExists(String sha256) {
            return bundles.containsKey(sha256);
        }

        @Override
        public void putBundle(String sha256, byte[] tarGzBytes) {
            bundles.put(sha256, tarGzBytes);
        }

        @Override
        public void putManifest(byte[] jsonBytes) throws IOException {
            if (failManifestPut) {
                throw new IOException("simulated manifest publish outage");
            }
            lastManifestBytes = jsonBytes;
        }
    }

    private static final class InMemorySyncDb {
        private final Map<String, Row> syncRows = new LinkedHashMap<>();
        private final Map<String, Set<String>> skillStateRows = new ConcurrentHashMap<>();

        void bumpRevision(String key, long rev) {
            syncRows.computeIfAbsent(key, k -> new Row()).skillRevision = rev;
        }

        DataSource dataSource() throws Exception {
            DataSource ds = mock(DataSource.class);
            when(ds.getConnection()).thenAnswer(inv -> {
                Connection conn = mock(Connection.class);
                when(conn.getAutoCommit()).thenReturn(true);
                when(conn.prepareStatement(anyString())).thenAnswer(pi -> {
                    String sql = pi.getArgument(0, String.class);
                    PreparedStatement ps = mock(PreparedStatement.class);
                    Object[] params = new Object[8];
                    doAnswer(a -> {
                        params[a.getArgument(0, Integer.class)] = a.getArgument(1, String.class);
                        return null;
                    }).when(ps).setString(anyInt(), anyString());
                    doAnswer(a -> {
                        params[a.getArgument(0, Integer.class)] = a.getArgument(1, Long.class);
                        return null;
                    }).when(ps).setLong(anyInt(), anyLong());

                    if (sql.contains("global_skill_sync")) {
                        if (sql.startsWith("INSERT INTO")) {
                            when(ps.executeUpdate()).thenAnswer(u -> {
                                syncRows.putIfAbsent((String) params[1], new Row());
                                return 1;
                            });
                        } else if (sql.startsWith("SELECT package_version")) {
                            when(ps.executeQuery()).thenAnswer(q -> {
                                Row row = syncRows.get((String) params[1]);
                                ResultSet rs = mock(ResultSet.class);
                                when(rs.next()).thenReturn(row != null, false);
                                if (row != null) {
                                    when(rs.getString(1)).thenReturn(row.packageVersion);
                                    when(rs.getLong(2)).thenReturn(row.skillRevision);
                                    when(rs.getString(3)).thenReturn(row.deletedSkillsJson);
                                }
                                return rs;
                            });
                        } else if (sql.startsWith("SELECT skill_revision")) {
                            when(ps.executeQuery()).thenAnswer(q -> {
                                Row row = syncRows.get((String) params[1]);
                                ResultSet rs = mock(ResultSet.class);
                                when(rs.next()).thenReturn(row != null, false);
                                if (row != null) {
                                    when(rs.getLong(1)).thenReturn(row.skillRevision);
                                }
                                return rs;
                            });
                        } else if (sql.startsWith("UPDATE")) {
                            when(ps.executeUpdate()).thenAnswer(u -> {
                                Row row = syncRows.computeIfAbsent((String) params[4], k -> new Row());
                                row.packageVersion = (String) params[1];
                                row.skillRevision = (Long) params[2];
                                row.deletedSkillsJson = (String) params[3];
                                return 1;
                            });
                        }
                    } else if (sql.contains("skill_state")) {
                        if (sql.startsWith("SELECT")) {
                            when(ps.executeQuery()).thenAnswer(q -> {
                                var list = new java.util.ArrayList<>(skillStateRows.getOrDefault((String) params[1], Set.of()));
                                var cursor = new int[]{-1};
                                ResultSet rs = mock(ResultSet.class);
                                when(rs.next()).thenAnswer(n -> ++cursor[0] < list.size());
                                when(rs.getString(1)).thenAnswer(g -> list.get(cursor[0]));
                                return rs;
                            });
                        } else if (sql.startsWith("DELETE")) {
                            when(ps.executeUpdate()).thenAnswer(u -> {
                                var set = skillStateRows.get((String) params[1]);
                                if (set == null) return 0;
                                int removed = 0;
                                if (params[2] != null && set.remove(params[2])) removed++;
                                if (params[3] != null && set.remove(params[3])) removed++;
                                return removed;
                            });
                        } else if (sql.startsWith("INSERT")) {
                            when(ps.executeUpdate()).thenAnswer(u -> {
                                skillStateRows.computeIfAbsent((String) params[1], k -> ConcurrentHashMap.newKeySet())
                                    .add((String) params[2]);
                                return 1;
                            });
                        }
                    }
                    return ps;
                });
                return conn;
            });
            return ds;
        }

        String deletedSkillsJson(String key) {
            Row row = syncRows.get(key);
            return row != null ? row.deletedSkillsJson : null;
        }

        long skillRevision(String key) {
            Row row = syncRows.get(key);
            return row != null ? row.skillRevision : 0L;
        }

        private static final class Row {
            String packageVersion = "";
            long skillRevision = 0L;
            String deletedSkillsJson = "[]";
        }
    }

    @Test
    void publishManifestShouldPrepareOutsideDbRowLock() throws Exception {
        var events = new java.util.ArrayList<String>();
        var fakeS3 = new ManifestCapableStore() {
            @Override
            public void putBundle(String sha256, byte[] tarGzBytes) {
                events.add("putBundle");
                super.putBundle(sha256, tarGzBytes);
            }

            @Override
            public void putManifest(byte[] json) throws IOException {
                events.add("putManifest");
                super.putManifest(json);
            }
        };
        var fakeDb = new InMemorySyncDb();
        var rawDs = fakeDb.dataSource();
        var trackingDs = mock(DataSource.class);
        when(trackingDs.getConnection()).thenAnswer(inv -> {
            events.add("getConnection");
            return rawDs.getConnection();
        });

        Path skillsDir = tempDir.resolve("skills-two-phase");
        Path s1 = skillsDir.resolve("alpha");
        Files.createDirectories(s1);
        Files.writeString(s1.resolve("SKILL.md"), "---\nname: alpha\n---\n# alpha");

        var storageProps = new SkillStorageProperties(
            "s3", tempDir.resolve("staging").toString(), "v1", "http://s3:9000", "ak", "sk", "bucket", "prefix", 5000L, "merge");
        var svc = new S3SkillSyncService(fakeS3, trackingDs, DbTableNames.unprefixed(), storageProps,
            skillsDir, tempDir.resolve("staging"), providerOf(mock(SkillBundleService.class)));
        svc.setDisabledSkillsSupplier(() -> {
            events.add("disabledSupplier");
            return Set.of();
        });

        svc.publishManifest(1L);

        int idxDisabled = events.indexOf("disabledSupplier");
        int idxBundle = events.indexOf("putBundle");
        int idxConn = events.indexOf("getConnection");
        int idxManifest = events.indexOf("putManifest");
        assertTrue(idxDisabled >= 0 && idxBundle >= 0 && idxConn >= 0 && idxManifest >= 0, "events=" + events);
        assertTrue(idxDisabled < idxConn, "disabledSupplier must run before DB lock: " + events);
        assertTrue(idxBundle < idxConn, "putBundle must run before DB lock: " + events);
        assertTrue(idxConn < idxManifest, "putManifest must run under DB lock: " + events);
    }

    @Test
    void uploadSkillsBatchShouldNotDeleteOtherEntryCanonicalName() throws Exception {
        var fakeS3 = new InMemoryS3SkillStore();
        var fakeDb = new InMemorySyncDb();
        Path skillsDir = tempDir.resolve("skills-batch-guard");
        Files.createDirectories(skillsDir);
        Path srcA = tempDir.resolve("src-a");
        Path srcB = tempDir.resolve("src-b");
        Files.createDirectories(srcA);
        Files.createDirectories(srcB);
        Files.writeString(srcA.resolve("SKILL.md"), "---\nname: dir-a\n---\n# a");
        Files.writeString(srcB.resolve("SKILL.md"), "---\nname: skill-b\n---\n# b");

        var storageProps = new SkillStorageProperties(
            "s3", tempDir.resolve("staging-b").toString(), "v1", "http://s3:9000", "ak", "sk", "bucket", "prefix-b", 5000L, "merge");
        var svc = new S3SkillSyncService(fakeS3, fakeDb.dataSource(), DbTableNames.unprefixed(), storageProps,
            skillsDir, tempDir.resolve("staging-b"), providerOf(mock(SkillBundleService.class)));
        svc.uploadSkillsBatch(List.of(
            new S3SkillSyncService.BatchSkillEntry("dir-a", srcA, List.of("dir-a")),
            new S3SkillSyncService.BatchSkillEntry("skill-b", srcB, List.of("dir-a"))
        ));

        assertTrue(fakeS3.objects.keySet().stream().anyMatch(k -> k.endsWith("dir-a/SKILL.md")));
        assertTrue(fakeS3.objects.keySet().stream().anyMatch(k -> k.endsWith("skill-b/SKILL.md")));
    }

    // ========== dirtyGeneration 代数机制（共享 PVC 技能清单丢失更新修复）==========

    /** putManifest 计数（manifest 丢失更新回归的观测点） */
    private static class CountingManifestStore extends ManifestCapableStore {
        final java.util.concurrent.atomic.AtomicInteger manifestPuts =
            new java.util.concurrent.atomic.AtomicInteger();

        @Override
        public void putManifest(byte[] jsonBytes) throws IOException {
            manifestPuts.incrementAndGet();
            super.putManifest(jsonBytes);
        }
    }

    private static java.util.concurrent.atomic.AtomicBoolean dirtyFlagOf(S3SkillSyncService sync)
            throws NoSuchFieldException, IllegalAccessException {
        var dirtyField = S3SkillSyncService.class.getDeclaredField("manifestDirty");
        dirtyField.setAccessible(true);
        return (java.util.concurrent.atomic.AtomicBoolean) dirtyField.get(sync);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> parseManifest(byte[] bytes) throws IOException {
        return new com.fasterxml.jackson.databind.ObjectMapper().readValue(bytes, Map.class);
    }

    /**
     * 并发脏写命中 prepare 窗口 → 代数失配 → 本次发布必须整体丢弃：
     * 不写 manifest、不推进 appliedRevision、不递增 DB skillRevision，且保持 dirty
     *（否则另一副本的并发变更被本次旧快照覆盖 = 丢失更新）。
     */
    @Test
    void pollAndSyncShouldDiscardReconcileWhenDirtyGenerationChangesDuringPrepare() throws Exception {
        var fakeS3 = new CountingManifestStore();
        var fakeDb = new InMemorySyncDb();
        Path skillsDir = tempDir.resolve("dirty-race/skills");
        var props = new SkillStorageProperties("s3", "", "v1", "", "", "", "bucket", "dirty-race-svc", 0L, "merge");
        var sync = new S3SkillSyncService(fakeS3, fakeDb.dataSource(), DbTableNames.unprefixed(), props,
            skillsDir, null, providerOf(null));
        sync.syncOnStartup();
        assertEquals(1, fakeS3.manifestPuts.get(), "启动期无并发应完成一次发布");
        writeSkill(skillsDir, "alpha", "---\nname: alpha\n---\nalpha body", false);

        // 上一拍发布失败置脏（reconcile 触发前提），随后 supplier 在 prepare 窗口内被调
        //（dirtyGeneration 捕获之后）再次 markManifestDirty——确定性复现并发脏写 → 代数失配
        sync.markManifestDirty();
        sync.setDisabledSkillsSupplier(() -> {
            sync.markManifestDirty();
            return Set.of();
        });

        sync.pollAndSync();

        assertEquals(1, fakeS3.manifestPuts.get(),
            "代数失配必须丢弃本次发布，不得再写 manifest");
        assertEquals(0, ((Number) parseManifest(fakeS3.lastManifestBytes).get("version")).intValue(),
            "manifest 仍应为启动期的 version 0");
        assertTrue(dirtyFlagOf(sync).get(),
            "代数失配后必须保持 dirty（下一拍对账重发布，不得静默丢脏）");
        assertEquals(0L, sync.appliedRevision(), "丢弃路径不得推进 appliedRevision");
        assertEquals(0L, fakeDb.skillRevision("bucket/dirty-race-svc"),
            "丢弃路径不得递增 DB skillRevision");
    }

    /**
     * 无并发脏写 → 干净重发布：revision 推进（skillRevision+1）、manifest 落新版本、脏位清除。
     */
    @Test
    void pollAndSyncShouldRepublishAndClearDirtyWhenNoConcurrentChange() throws Exception {
        var fakeS3 = new CountingManifestStore();
        var fakeDb = new InMemorySyncDb();
        Path skillsDir = tempDir.resolve("dirty-clean/skills");
        var props = new SkillStorageProperties("s3", "", "v1", "", "", "", "bucket", "dirty-clean-svc", 0L, "merge");
        var sync = new S3SkillSyncService(fakeS3, fakeDb.dataSource(), DbTableNames.unprefixed(), props,
            skillsDir, null, providerOf(null));
        sync.syncOnStartup();
        assertEquals(1, fakeS3.manifestPuts.get());
        writeSkill(skillsDir, "alpha", "---\nname: alpha\n---\nalpha body", false);

        sync.markManifestDirty();
        sync.pollAndSync();

        assertEquals(2, fakeS3.manifestPuts.get(), "无并发脏写时必须完成重发布");
        assertEquals(1, ((Number) parseManifest(fakeS3.lastManifestBytes).get("version")).intValue(),
            "重发布版本应为 DB skillRevision+1");
        assertEquals(1L, sync.appliedRevision(), "重发布推进 appliedRevision 到新版本");
        assertEquals(1L, fakeDb.skillRevision("bucket/dirty-clean-svc"),
            "DB skillRevision 同步递增");
        assertFalse(dirtyFlagOf(sync).get(), "发布完成后必须清脏");
    }
}
