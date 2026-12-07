package io.agentmanager.framework.service.storage;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import io.agentmanager.framework.config.AgentManagerProperties;
import io.agentmanager.framework.config.SkillStorageProperties;
import io.minio.BucketExistsArgs;
import io.minio.GetObjectArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.RemoveObjectArgs;
import io.minio.StatObjectArgs;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * S3FileStorage.writeBounded 单测（issue #345 P3 交付通道 OOM 加固）：未知长度流先 spool
 * 落盘计数——越限抛 StorageOverflowException 且无 PUT、spool 无论成败必删、成功后按精确
 * size 单 PUT。S3FileStorageIT 依赖真实 S3（S3_IT 环境变量）默认跳过，本测试以
 * mockConstruction(MinioClient) 覆盖构造器 bucketExists 后在进程内验证 writeBounded 契约。
 */
class S3FileStorageTest {

    @TempDir
    Path spoolDir;

    private AgentManagerProperties props() {
        return propsWithPrefix("");
    }

    private AgentManagerProperties propsWithPrefix(String prefix) {
        return new AgentManagerProperties(
            new AgentManagerProperties.LLMConfig("sk-test", "gpt-4", "https://api.openai.com/v1", "openai", 0.7, 4096, 120, true, 0, "", null),
            new AgentManagerProperties.ServerConfig("0.0.0.0", 8100),
            new AgentManagerProperties.CheckpointConfig("jdbc:mysql://localhost:3306/test", "user", "pass", "test"),
            "/config",
            "",
            new AgentManagerProperties.CleanupConfig(30, 60, 20, 30, 7),
            new AgentManagerProperties.FileConfig(true, 20, 20, "image/*,text/plain", 5, 15, 50, true, 7,
                "s3", "/data/files", "http://localhost:9000", "ak-test", "sk-test", "agent-files", "",
                spoolDir.toString(), true, "outputs", 10, prefix, ""),
            new AgentManagerProperties.SseConfig(20, 5, 256, 300),
            AgentManagerProperties.HarnessConfig.defaults()
        );
    }

    @Test
    void writeBoundedShouldAbortOnOverflowWithoutPutAndWithoutSpoolResidue() throws Exception {
        try (var mocked = mockConstruction(MinioClient.class,
                (mock, ctx) -> when(mock.bucketExists(any(BucketExistsArgs.class))).thenReturn(true))) {
            var storage = new S3FileStorage(props());
            var client = mocked.constructed().get(0);

            var content = new byte[2048];
            Arrays.fill(content, (byte) 7);
            var e = assertThrows(StorageOverflowException.class,
                () -> storage.writeBounded("generated/over.bin", new ByteArrayInputStream(content), 1024, null),
                "越限抛 StorageOverflowException");
            assertEquals(1024, e.maxBytes());
            assertTrue(e.actualBytes() > 1024, "actualBytes 应反映已读字节");

            verify(client, never()).putObject(any(PutObjectArgs.class));
            try (var files = Files.list(spoolDir)) {
                assertEquals(0, files.count(), "spool 无残留");
            }
        }
    }

    @Test
    void writeBoundedShouldSpoolThenSinglePutExactSizeAndCleanup() throws Exception {
        try (var mocked = mockConstruction(MinioClient.class,
                (mock, ctx) -> when(mock.bucketExists(any(BucketExistsArgs.class))).thenReturn(true))) {
            var storage = new S3FileStorage(props());
            var client = mocked.constructed().get(0);
            var putContent = new byte[][]{null};
            doAnswer(inv -> {
                var args = inv.getArgument(0, PutObjectArgs.class);
                putContent[0] = args.stream().readAllBytes();
                return null;
            }).when(client).putObject(any(PutObjectArgs.class));

            var content = "bounded-content".getBytes(StandardCharsets.UTF_8);
            long written = storage.writeBounded("generated/x.bin",
                new ByteArrayInputStream(content), 1024, "text/plain");

            assertEquals(content.length, written, "返回落盘字节数");
            var captor = ArgumentCaptor.forClass(PutObjectArgs.class);
            verify(client, times(1)).putObject(captor.capture());
            var args = captor.getValue();
            assertEquals("generated/x.bin", args.object());
            assertEquals(content.length, args.objectSize(), "单 PUT 按精确 size（≤cap）");
            assertEquals("text/plain", args.contentType());
            assertArrayEquals(content, putContent[0], "PUT 内容与源流逐位一致");
            try (var files = Files.list(spoolDir)) {
                assertEquals(0, files.count(), "成功后 spool 已删");
            }
        }
    }

    @Test
    void writeBoundedShouldSpoolIntoFlatFileForKeyWithSlashes() throws Exception {
        try (var mocked = mockConstruction(MinioClient.class,
                (mock, ctx) -> when(mock.bucketExists(any(BucketExistsArgs.class))).thenReturn(true))) {
            var storage = new S3FileStorage(props());
            var client = mocked.constructed().get(0);

            var content = "x".getBytes(StandardCharsets.UTF_8);
            assertEquals(1, storage.writeBounded("a/b/c.txt",
                new ByteArrayInputStream(content), 10, null));

            assertTrue(Files.notExists(spoolDir.resolve("a")),
                "spool 文件必须平铺在 spoolDir 根，不得按 key 建子目录");
            verify(client, times(1)).putObject(any(PutObjectArgs.class));
            try (var files = Files.list(spoolDir)) {
                assertEquals(0, files.count(), "spool 无残留");
            }
        }
    }

    @Test
    void prefixIsPrependedToAllS3ObjectOperations() throws Exception {
        var client = mock(MinioClient.class);
        var storage = new S3FileStorage(client, "shared-bucket", "/oaf-files/demo-agent/", spoolDir, false);
        var content = "hello".getBytes(StandardCharsets.UTF_8);

        storage.write("upload/202612/a.txt", new ByteArrayInputStream(content), content.length, "text/plain");
        storage.writeBounded("/generated/202612/b.txt", new ByteArrayInputStream(content), 100, "text/plain");
        storage.read("upload/202612/a.txt");
        storage.exists("upload/202612/a.txt");
        storage.delete("upload/202612/a.txt");

        var putCaptor = ArgumentCaptor.forClass(PutObjectArgs.class);
        verify(client, times(2)).putObject(putCaptor.capture());
        assertEquals("oaf-files/demo-agent/upload/202612/a.txt", putCaptor.getAllValues().get(0).object());
        assertEquals("oaf-files/demo-agent/generated/202612/b.txt", putCaptor.getAllValues().get(1).object());

        var getCaptor = ArgumentCaptor.forClass(GetObjectArgs.class);
        verify(client).getObject(getCaptor.capture());
        assertEquals("oaf-files/demo-agent/upload/202612/a.txt", getCaptor.getValue().object());

        var statCaptor = ArgumentCaptor.forClass(StatObjectArgs.class);
        verify(client).statObject(statCaptor.capture());
        assertEquals("oaf-files/demo-agent/upload/202612/a.txt", statCaptor.getValue().object());

        var removeCaptor = ArgumentCaptor.forClass(RemoveObjectArgs.class);
        verify(client).removeObject(removeCaptor.capture());
        assertEquals("oaf-files/demo-agent/upload/202612/a.txt", removeCaptor.getValue().object());
    }

    @Test
    void prefixGuardRejectsOverlappingPrefixesOnSharedBucket() {
        var file = propsWithPrefix("oaf-files/demo").file();
        var same = new SkillStorageProperties("s3", "/staging", "v1", "http://localhost:9000", "ak", "sk", "agent-files", "oaf-files/demo", 5000, "merge");
        var nested = new SkillStorageProperties("s3", "/staging", "v1", "http://localhost:9000", "ak", "sk", "agent-files", "oaf-files/demo/skills", 5000, "merge");
        var parent = new SkillStorageProperties("s3", "/staging", "v1", "http://localhost:9000", "ak", "sk", "agent-files", "oaf-files", 5000, "merge");
        var disjoint = new SkillStorageProperties("s3", "/staging", "v1", "http://localhost:9000", "ak", "sk", "agent-files", "oaf-skills/demo", 5000, "merge");
        var otherBucket = new SkillStorageProperties("s3", "/staging", "v1", "http://localhost:9000", "ak", "sk", "other-bucket", "oaf-files/demo", 5000, "merge");

        assertThrows(IllegalStateException.class, () -> S3StoragePrefixGuard.validate(file, same));
        assertThrows(IllegalStateException.class, () -> S3StoragePrefixGuard.validate(file, nested));
        assertThrows(IllegalStateException.class, () -> S3StoragePrefixGuard.validate(file, parent));
        assertDoesNotThrow(() -> S3StoragePrefixGuard.validate(file, disjoint));
        assertDoesNotThrow(() -> S3StoragePrefixGuard.validate(file, otherBucket));

        var rootFile = propsWithPrefix("").file();
        var rootCollide = new SkillStorageProperties("s3", "/staging", "v1", "http://localhost:9000", "ak", "sk", "agent-files", "upload/demo", 5000, "merge");
        assertThrows(IllegalStateException.class, () -> S3StoragePrefixGuard.validate(rootFile, rootCollide));
        assertDoesNotThrow(() -> S3StoragePrefixGuard.validate(rootFile, disjoint));
    }

    @Test
    void regionConfigIsPassedThroughWithoutError() throws Exception {
        var propsWithRegion = new AgentManagerProperties(
            new AgentManagerProperties.LLMConfig("sk-test", "gpt-4", "https://api.openai.com/v1", "openai", 0.7, 4096, 120, true, 0, "", null),
            new AgentManagerProperties.ServerConfig("0.0.0.0", 8100),
            new AgentManagerProperties.CheckpointConfig("jdbc:mysql://localhost:3306/test", "user", "pass", "test"),
            "/config",
            "",
            new AgentManagerProperties.CleanupConfig(30, 60, 20, 30, 7),
            new AgentManagerProperties.FileConfig(true, 20, 20, "image/*,text/plain", 5, 15, 50, true, 7,
                "s3", "/data/files", "http://localhost:9000", "ak-test", "sk-test", "agent-files", "",
                spoolDir.toString(), true, "outputs", 10, "oaf-files/demo", "us-east-1"),
            new AgentManagerProperties.SseConfig(20, 5, 256, 300),
            AgentManagerProperties.HarnessConfig.defaults()
        );
        try (var mocked = mockConstruction(MinioClient.class,
                (mock, ctx) -> when(mock.bucketExists(any(BucketExistsArgs.class))).thenReturn(true))) {
            var storage = new S3FileStorage(propsWithRegion);
            assertEquals("oaf-files/demo/upload/a.txt", storage.objectKey("upload/a.txt"));
        }
        var skillProps = new SkillStorageProperties("s3", "/staging", "v1",
            "http://localhost:9000", "ak", "sk", "agent-files", "oaf-skills/demo", 5000, "merge", " us-east-1 ");
        assertEquals("us-east-1", skillProps.normalizedRegion());
    }
}
