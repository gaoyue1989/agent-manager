package io.agentmanager.framework.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.agentmanager.framework.config.SkillStorageProperties;
import io.agentmanager.framework.sandbox.opensandbox.PackageSourceFingerprint;
import io.agentmanager.framework.service.storage.S3SkillStore;

class S3SkillManifestPublishTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void packDeterministicSkillDirProducesIdenticalHashAcrossRuns(@TempDir Path tmp) throws Exception {
        Path skillA = tmp.resolve("skill-a");
        Files.createDirectories(skillA.resolve("assets"));
        Files.writeString(skillA.resolve("SKILL.md"), "---\nname: skill-a\n---\nhello");
        Files.write(skillA.resolve("assets/logo.bin"), new byte[] {1, 2, 3, 4});

        var first = S3SkillStore.packDeterministicSkillDir(skillA);
        Thread.sleep(20);
        var second = S3SkillStore.packDeterministicSkillDir(skillA);

        assertEquals(first.sha256(), second.sha256());
        assertEquals(first.size(), second.size());
        assertTrue(first.sha256().matches("[0-9a-f]{64}"));
    }

    @Test
    void publishManifestSkipsDisabledSkillsAndExistingBundles(@TempDir Path tmp) throws Exception {
        Path skillsDir = tmp.resolve("skills");
        Path stagingDir = tmp.resolve("staging");
        Path tmpRoot = tmp.resolve("tmp");
        Files.createDirectories(skillsDir.resolve("alpha"));
        Files.createDirectories(skillsDir.resolve("beta"));
        Files.writeString(skillsDir.resolve("alpha/SKILL.md"), "---\nname: alpha\n---\nalpha body");
        Files.writeString(skillsDir.resolve("beta/SKILL.md"), "---\nname: beta\n---\nbeta body");

        var alphaArtifact = S3SkillStore.packDeterministicSkillDir(skillsDir.resolve("alpha"));

        var s3Store = mock(S3SkillStore.class);
        when(s3Store.serviceName()).thenReturn("oaf-release-agent");
        when(s3Store.bundleExists(alphaArtifact.sha256())).thenReturn(true);

        var props = new SkillStorageProperties("s3", stagingDir.toString(), "v1",
            "http://minio:9000", "ak", "sk", "bucket", "oaf-skills/oaf-release-agent",
            30000L, "merge", "us-east-1");
        var syncService = new S3SkillSyncService(s3Store, null, io.agentmanager.framework.config.DbTableNames.unprefixed(), props, skillsDir, stagingDir, tmpRoot, null);
        syncService.setDisabledSkillsSupplier(() -> Set.of("beta"));

        syncService.publishManifest(7L);

        verify(s3Store, never()).putBundle(anyString(), any());
        var manifestCap = ArgumentCaptor.forClass(byte[].class);
        verify(s3Store).putManifest(manifestCap.capture());

        @SuppressWarnings("unchecked")
        Map<String, Object> manifest = MAPPER.readValue(
            new String(manifestCap.getValue(), StandardCharsets.UTF_8), Map.class);
        assertEquals(1, manifest.get("schemaVersion"));
        assertEquals("oaf-release-agent", manifest.get("serviceName"));
        assertEquals(7, ((Number) manifest.get("version")).intValue());
        assertEquals(
            PackageSourceFingerprint.digest(skillsDir, List.of("disabled|beta")),
            manifest.get("fingerprint")
        );
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> skills = (List<Map<String, Object>>) manifest.get("skills");
        assertEquals(1, skills.size());
        assertEquals("alpha", skills.get(0).get("name"));
        assertEquals(alphaArtifact.sha256(), skills.get(0).get("sha256"));
    }

    @Test
    void reservedPathsAreFilteredFromSkillDirs() {
        assertFalse(S3SkillStore.isReservedRelativePath("alpha/SKILL.md"));
        assertTrue(S3SkillStore.isReservedRelativePath("_bundles/abc.tar.gz"));
        assertTrue(S3SkillStore.isReservedRelativePath("_manifest.json"));
        assertTrue(S3SkillStore.isReservedRelativePath(".hidden/file"));
    }
}
