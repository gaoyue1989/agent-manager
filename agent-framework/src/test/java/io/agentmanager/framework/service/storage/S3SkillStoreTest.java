package io.agentmanager.framework.service.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import io.minio.GetObjectArgs;
import io.minio.GetObjectResponse;
import io.minio.ListObjectsArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.RemoveObjectArgs;
import io.minio.Result;
import io.minio.messages.Item;
import okhttp3.Headers;

class S3SkillStoreTest {

    @TempDir
    Path tempDir;

    @Test
    void uploadAndDeleteStaleAndDownloadWithPermissionsAndPathGuard() throws Exception {
        MinioClient client = mock(MinioClient.class);
        var store = new S3SkillStore(client, "agent-files", "/oaf-skills/svc-1/", false);

        Path localSkill = tempDir.resolve("alpha");
        Files.createDirectories(localSkill.resolve("scripts"));
        Files.writeString(localSkill.resolve("SKILL.md"), "---\nname: alpha\n---\nbody", StandardCharsets.UTF_8);
        Path script = localSkill.resolve("scripts/run.sh");
        Files.writeString(script, "#!/bin/sh\necho ok\n", StandardCharsets.UTF_8);
        Files.setPosixFilePermissions(script, EnumSet.of(
            PosixFilePermission.OWNER_READ,
            PosixFilePermission.OWNER_WRITE,
            PosixFilePermission.OWNER_EXECUTE
        ));

        Set<String> uploaded = store.uploadSkillDir("alpha", localSkill);
        assertEquals(Set.of("SKILL.md", "scripts/run.sh"), uploaded);

        var putCaptor = ArgumentCaptor.forClass(PutObjectArgs.class);
        verify(client, org.mockito.Mockito.times(2)).putObject(putCaptor.capture());
        var scriptPut = putCaptor.getAllValues().stream()
            .filter(a -> a.object().equals("oaf-skills/svc-1/alpha/scripts/run.sh"))
            .findFirst().orElseThrow();
        assertTrue(scriptPut.userMetadata().entries().stream()
            .anyMatch(e -> e.getKey().equalsIgnoreCase("x-amz-meta-executable") && "true".equals(e.getValue())));

        Item staleItem = mock(Item.class);
        when(staleItem.isDir()).thenReturn(false);
        when(staleItem.objectName()).thenReturn("oaf-skills/svc-1/alpha/old.txt");
        Item keptItem = mock(Item.class);
        when(keptItem.isDir()).thenReturn(false);
        when(keptItem.objectName()).thenReturn("oaf-skills/svc-1/alpha/SKILL.md");
        when(client.listObjects(any(ListObjectsArgs.class)))
            .thenReturn(List.of(new Result<>(staleItem), new Result<>(keptItem)));

        store.deleteStaleSkillFiles("alpha", Set.of("SKILL.md"));
        var rmCaptor = ArgumentCaptor.forClass(RemoveObjectArgs.class);
        verify(client).removeObject(rmCaptor.capture());
        assertEquals("oaf-skills/svc-1/alpha/old.txt", rmCaptor.getValue().object());

        Item goodSkill = mock(Item.class);
        when(goodSkill.isDir()).thenReturn(false);
        when(goodSkill.objectName()).thenReturn("oaf-skills/svc-1/alpha/scripts/run.sh");
        Item dotFile = mock(Item.class);
        when(dotFile.isDir()).thenReturn(false);
        when(dotFile.objectName()).thenReturn("oaf-skills/svc-1/alpha/.env.example");
        Item evilTraversal = mock(Item.class);
        when(evilTraversal.isDir()).thenReturn(false);
        when(evilTraversal.objectName()).thenReturn("oaf-skills/svc-1/../escape.txt");
        when(client.listObjects(any(ListObjectsArgs.class)))
            .thenReturn(List.of(new Result<>(goodSkill), new Result<>(dotFile), new Result<>(evilTraversal)));

        when(client.getObject(any(GetObjectArgs.class))).thenAnswer(inv -> {
            GetObjectArgs args = inv.getArgument(0);
            if (args.object().endsWith("run.sh")) {
                return new GetObjectResponse(
                    Headers.of("x-amz-meta-executable", "true"),
                    "agent-files", null, args.object(),
                    new ByteArrayInputStream("#!/bin/sh\necho ok\n".getBytes(StandardCharsets.UTF_8)));
            }
            return new GetObjectResponse(
                Headers.of(),
                "agent-files", null, args.object(),
                new ByteArrayInputStream("FOO=bar\n".getBytes(StandardCharsets.UTF_8)));
        });

        Path dest = tempDir.resolve("downloaded");
        store.downloadAllSkills(dest, 7L);

        assertTrue(Files.isRegularFile(dest.resolve("alpha/scripts/run.sh")));
        assertTrue(Files.getPosixFilePermissions(dest.resolve("alpha/scripts/run.sh"))
            .contains(PosixFilePermission.OWNER_EXECUTE));
        assertFalse(Files.getPosixFilePermissions(dest.resolve("alpha/scripts/run.sh"))
            .contains(PosixFilePermission.OTHERS_EXECUTE));
        assertEquals(7000L, Files.getLastModifiedTime(dest.resolve("alpha/scripts/run.sh")).toMillis());
        assertTrue(Files.isRegularFile(dest.resolve("alpha/.env.example")));
        assertFalse(Files.exists(tempDir.resolve("escape.txt")));
    }
}
