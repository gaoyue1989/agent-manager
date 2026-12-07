package io.agentmanager.framework.service.storage;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import io.agentmanager.framework.config.AgentManagerProperties;
import io.agentmanager.framework.config.SkillStorageProperties;
import io.minio.BucketExistsArgs;
import io.minio.GetObjectArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.RemoveObjectArgs;
import io.minio.StatObjectArgs;
import io.minio.errors.ErrorResponseException;

/**
 * S3 兼容存储后端（MinIO SDK，适配 MinIO/Ceph RGW/阿里 OSS S3 网关）。
 *
 * <p>putObject 天然原子（对象级），getObject 流式读取，removeObject 不存在时报
 * NoSuchKey —— 统一转为"不存在"语义（exists=false / delete 幂等）。
 */
@Service
@ConditionalOnProperty(prefix = "agent.file", name = "storage-type", havingValue = "s3")
public class S3FileStorage implements FileStorage {

    private static final Logger log = LoggerFactory.getLogger(S3FileStorage.class);

    private final MinioClient client;
    private final String bucket;
    private final String prefix;
    private final Path spoolDir;

    @Autowired
    public S3FileStorage(AgentManagerProperties props) {
        var c = props.file();
        this.bucket = c.storageS3Bucket();
        this.prefix = c.normalizedStorageS3Prefix();
        this.spoolDir = Path.of(props.resolvedSpoolDir());
        var clientBuilder = MinioClient.builder()
            .endpoint(c.storageS3Endpoint())
            .credentials(c.storageS3AccessKey(), c.storageS3SecretKey());
        String region = c.normalizedStorageS3Region();
        if (!region.isEmpty()) {
            clientBuilder.region(region);
        }
        this.client = clientBuilder.build();
        try {
            if (!client.bucketExists(BucketExistsArgs.builder().bucket(bucket).build())) {
                throw new IllegalStateException("S3 bucket does not exist: " + bucket);
            }
        } catch (Exception e) {
            throw new IllegalStateException("S3 storage init failed: " + e.getMessage(), e);
        }
        log.info("S3FileStorage bucket: {}, prefix: {}, spoolDir: {}", bucket, prefix, spoolDir);
    }

    S3FileStorage(MinioClient client, String bucket, String prefix, Path spoolDir, boolean verifyBucket) {
        this.client = client;
        this.bucket = bucket;
        this.prefix = SkillStorageProperties.normalizePrefix(prefix);
        this.spoolDir = spoolDir;
        if (verifyBucket) {
            try {
                if (!client.bucketExists(BucketExistsArgs.builder().bucket(this.bucket).build())) {
                    throw new IllegalStateException("S3 bucket does not exist: " + this.bucket);
                }
            } catch (Exception e) {
                throw new IllegalStateException("S3 storage init failed: " + e.getMessage(), e);
            }
        }
        log.info("S3FileStorage bucket: {}, prefix: {}, spoolDir: {}", this.bucket, this.prefix, this.spoolDir);
    }

    String objectKey(String key) {
        String normalizedKey = key == null ? "" : key.replace('\\', '/');
        while (normalizedKey.startsWith("/")) {
            normalizedKey = normalizedKey.substring(1);
        }
        return prefix.isEmpty() ? normalizedKey : prefix + "/" + normalizedKey;
    }

    @Override
    public void write(String key, InputStream in, long size, String contentType) throws IOException {
        String object = objectKey(key);
        try {
            client.putObject(PutObjectArgs.builder()
                .bucket(bucket)
                .object(object)
                .stream(in, size, -1)
                .contentType(contentType != null ? contentType : "application/octet-stream")
                .build());
        } catch (Exception e) {
            throw new IOException("S3 putObject failed: " + object + ": " + e.getMessage(), e);
        }
    }

    @Override
    public long writeBounded(String key, InputStream in, long maxBytes, String contentType) throws IOException {
        String object = objectKey(key);
        var spool = spoolDir.resolve(UUID.randomUUID() + ".spool");
        long written = 0;
        try (in) {
            Files.createDirectories(spool.getParent());
            try (var out = Files.newOutputStream(spool)) {
                byte[] buf = new byte[64 * 1024];
                int r;
                while ((r = in.read(buf)) != -1) {
                    written += r;
                    if (written > maxBytes) {
                        throw new StorageOverflowException(maxBytes, written);
                    }
                    out.write(buf, 0, r);
                }
            }
            try (var spooled = Files.newInputStream(spool)) {
                client.putObject(PutObjectArgs.builder()
                    .bucket(bucket)
                    .object(object)
                    .stream(spooled, written, -1)
                    .contentType(contentType != null ? contentType : "application/octet-stream")
                    .build());
            }
            return written;
        } catch (StorageOverflowException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("S3 writeBounded failed: " + object + ": " + e.getMessage(), e);
        } finally {
            try {
                Files.deleteIfExists(spool);
            } catch (Exception cleanup) {
                log.warn("S3 writeBounded spool cleanup failed ({}): {}", spool, cleanup.getMessage());
            }
        }
    }

    @Override
    public InputStream read(String key) throws IOException {
        String object = objectKey(key);
        try {
            return client.getObject(GetObjectArgs.builder().bucket(bucket).object(object).build());
        } catch (Exception e) {
            throw new IOException("S3 getObject failed: " + object + ": " + e.getMessage(), e);
        }
    }

    @Override
    public boolean exists(String key) throws IOException {
        String object = objectKey(key);
        try {
            client.statObject(StatObjectArgs.builder().bucket(bucket).object(object).build());
            return true;
        } catch (ErrorResponseException e) {
            return false;
        } catch (Exception e) {
            throw new IOException("S3 statObject failed: " + object + ": " + e.getMessage(), e);
        }
    }

    @Override
    public void delete(String key) throws IOException {
        String object = objectKey(key);
        try {
            client.removeObject(RemoveObjectArgs.builder().bucket(bucket).object(object).build());
        } catch (Exception e) {
            throw new IOException("S3 removeObject failed: " + object + ": " + e.getMessage(), e);
        }
    }
}
