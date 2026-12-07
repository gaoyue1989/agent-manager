package io.agentmanager.framework.service.storage;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import io.agentmanager.framework.config.SkillStorageProperties;
import io.minio.BucketExistsArgs;
import io.minio.GetObjectArgs;
import io.minio.ListObjectsArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.RemoveObjectArgs;
import io.minio.Result;
import io.minio.messages.Item;

@Service
@ConditionalOnProperty(prefix = "agent.skills.storage", name = "type", havingValue = "s3")
public class S3SkillStore {

    private static final Logger log = LoggerFactory.getLogger(S3SkillStore.class);
    private static final String META_EXECUTABLE = "executable";
    private static final long CONNECT_TIMEOUT_MS = 10_000L;
    private static final long IO_TIMEOUT_MS = 30_000L;

    private final MinioClient client;
    private final String bucket;
    private final String prefix;

    @Autowired
    public S3SkillStore(SkillStorageProperties props) {
        this(
            buildValidatedClient(props),
            requireNonBlank(props.s3Bucket(), "SKILL_STORAGE_S3_BUCKET"),
            requireNonBlank(props.normalizedPrefix(), "SKILL_STORAGE_S3_PREFIX"),
            true
        );
    }

    public S3SkillStore(MinioClient client, String bucket, String prefix, boolean verifyBucket) {
        this.client = client;
        this.bucket = bucket;
        this.prefix = SkillStorageProperties.normalizePrefix(prefix);
        if (verifyBucket) {
            try {
                if (!client.bucketExists(BucketExistsArgs.builder().bucket(this.bucket).build())) {
                    throw new IllegalStateException("S3 skill bucket does not exist: " + this.bucket);
                }
            } catch (Exception e) {
                throw new IllegalStateException("S3 skill store init failed: " + e.getMessage(), e);
            }
        }
        log.info("S3SkillStore initialized (bucket={}, prefix={})", this.bucket, this.prefix);
    }

    private static MinioClient buildValidatedClient(SkillStorageProperties props) {
        String endpoint = requireNonBlank(props.s3Endpoint(), "SKILL_STORAGE_S3_ENDPOINT");
        String accessKey = requireNonBlank(props.s3AccessKey(), "SKILL_STORAGE_S3_ACCESS_KEY");
        String secretKey = requireNonBlank(props.s3SecretKey(), "SKILL_STORAGE_S3_SECRET_KEY");
        var builder = MinioClient.builder()
            .endpoint(endpoint)
            .credentials(accessKey, secretKey);
        String region = props.normalizedRegion();
        if (!region.isEmpty()) {
            builder.region(region);
        }
        MinioClient built = builder.build();
        built.setTimeout(CONNECT_TIMEOUT_MS, IO_TIMEOUT_MS, IO_TIMEOUT_MS);
        return built;
    }

    private static String requireNonBlank(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("Missing required S3 skill storage configuration: " + name);
        }
        return value.trim();
    }

    public Set<String> listSkillDirs() throws IOException {
        var dirs = new LinkedHashSet<String>();
        String rootPrefix = objectPrefix("");
        for (String rel : listRelativeKeys(rootPrefix)) {
            int slash = rel.indexOf('/');
            if (slash > 0) {
                String top = rel.substring(0, slash);
                if (!top.startsWith(".")) {
                    dirs.add(top);
                }
            }
        }
        return dirs;
    }

    public Set<String> uploadSkillDir(String skillDirName, Path localDir) throws IOException {
        if (!Files.isDirectory(localDir)) {
            throw new IOException("Local skill dir does not exist: " + localDir);
        }
        Path realRoot = localDir.toRealPath();
        List<Path> files;
        try (var walk = Files.walk(localDir)) {
            files = walk
                .filter(p -> !Files.isSymbolicLink(p) && Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS))
                .filter(p -> {
                    try {
                        return p.toRealPath().startsWith(realRoot);
                    } catch (IOException e) {
                        return false;
                    }
                })
                .sorted()
                .toList();
        }
        var uploaded = new LinkedHashSet<String>();
        for (Path file : files) {
            String rel = localDir.relativize(file).toString().replace('\\', '/');
            String key = objectPrefix(skillDirName + "/" + rel);
            Map<String, String> userMeta = new HashMap<>();
            if (isExecutable(file)) {
                userMeta.put(META_EXECUTABLE, "true");
            }
            long size = Files.size(file);
            try (InputStream in = Files.newInputStream(file)) {
                PutObjectArgs.Builder builder = PutObjectArgs.builder()
                    .bucket(bucket)
                    .object(key)
                    .stream(in, size, -1)
                    .contentType("application/octet-stream");
                if (!userMeta.isEmpty()) {
                    builder.userMetadata(userMeta);
                }
                client.putObject(builder.build());
                uploaded.add(rel);
            } catch (Exception e) {
                throw new IOException("S3 putObject failed (" + key + "): " + e.getMessage(), e);
            }
        }
        return uploaded;
    }

    public void deleteStaleSkillFiles(String skillDirName, Set<String> keepRelPaths) throws IOException {
        String dirPrefix = objectPrefix(skillDirName + "/");
        for (String rel : listRelativeKeys(dirPrefix)) {
            if (keepRelPaths.contains(rel)) {
                continue;
            }
            String key = dirPrefix + rel;
            try {
                client.removeObject(RemoveObjectArgs.builder().bucket(bucket).object(key).build());
            } catch (Exception e) {
                throw new IOException("S3 removeObject failed (" + key + "): " + e.getMessage(), e);
            }
        }
    }

    public void putSkillFile(String skillDirName, String relPath, byte[] bytes) throws IOException {
        String key = objectPrefix(skillDirName + "/" + relPath.replace('\\', '/'));
        try (var in = new java.io.ByteArrayInputStream(bytes)) {
            client.putObject(PutObjectArgs.builder()
                .bucket(bucket)
                .object(key)
                .stream(in, bytes.length, -1)
                .contentType("text/markdown; charset=utf-8")
                .build());
        } catch (Exception e) {
            throw new IOException("S3 putObject failed (" + key + "): " + e.getMessage(), e);
        }
    }

    public void deleteSkillDir(String skillDirName) throws IOException {
        String dirPrefix = objectPrefix(skillDirName + "/");
        for (String rel : listRelativeKeys(dirPrefix)) {
            String key = dirPrefix + rel;
            try {
                client.removeObject(RemoveObjectArgs.builder().bucket(bucket).object(key).build());
            } catch (Exception e) {
                throw new IOException("S3 removeObject failed (" + key + "): " + e.getMessage(), e);
            }
        }
    }

    public void downloadAllSkills(Path targetDir, long revision) throws IOException {
        Files.createDirectories(targetDir);
        String rootPrefix = objectPrefix("");
        Path normalizedRoot = targetDir.toAbsolutePath().normalize();
        FileTime deterministicMtime = FileTime.fromMillis(Math.max(0L, revision) * 1000L);
        for (String rel : listRelativeKeys(rootPrefix)) {
            if (rel.isEmpty() || rel.endsWith("/") || isUnsafeRelativePath(rel)) {
                continue;
            }
            Path dest = normalizedRoot.resolve(rel).normalize();
            if (!dest.startsWith(normalizedRoot)) {
                continue;
            }
            String key = rootPrefix + rel;
            Files.createDirectories(dest.getParent());
            boolean executable = false;
            try (var in = client.getObject(GetObjectArgs.builder().bucket(bucket).object(key).build())) {
                String execHeader = in.headers().get("x-amz-meta-" + META_EXECUTABLE);
                executable = "true".equalsIgnoreCase(execHeader);
                Files.copy(in, dest, StandardCopyOption.REPLACE_EXISTING);
            } catch (Exception e) {
                throw new IOException("S3 getObject failed (" + key + "): " + e.getMessage(), e);
            }
            if (executable) {
                applyExecutablePermission(dest);
            }
            Files.setLastModifiedTime(dest, deterministicMtime);
        }
    }

    private List<String> listRelativeKeys(String fullPrefix) throws IOException {
        var keys = new ArrayList<String>();
        try {
            Iterable<Result<Item>> results = client.listObjects(ListObjectsArgs.builder()
                .bucket(bucket)
                .prefix(fullPrefix)
                .recursive(true)
                .build());
            for (Result<Item> r : results) {
                Item item = r.get();
                if (item.isDir()) {
                    continue;
                }
                String name = item.objectName();
                if (name != null && name.startsWith(fullPrefix)) {
                    keys.add(name.substring(fullPrefix.length()));
                }
            }
        } catch (Exception e) {
            throw new IOException("S3 listObjects failed (" + fullPrefix + "): " + e.getMessage(), e);
        }
        return keys;
    }

    private String objectPrefix(String rel) {
        if (prefix.isEmpty()) {
            return rel;
        }
        return prefix + "/" + rel;
    }

    public boolean downloadSkillDir(String skillDirName, Path targetDir) throws IOException {
        String dirPrefix = objectPrefix(skillDirName + "/");
        List<String> rels = listRelativeKeys(dirPrefix);
        if (rels.isEmpty()) {
            return false;
        }
        Files.createDirectories(targetDir);
        Path normalizedRoot = targetDir.toAbsolutePath().normalize();
        boolean downloadedAny = false;
        for (String rel : rels) {
            if (rel.isEmpty() || rel.endsWith("/") || isUnsafeRelativePath(rel)) {
                continue;
            }
            Path dest = normalizedRoot.resolve(rel).normalize();
            if (!dest.startsWith(normalizedRoot)) {
                continue;
            }
            String key = dirPrefix + rel;
            Files.createDirectories(dest.getParent());
            boolean executable = false;
            try (var in = client.getObject(GetObjectArgs.builder().bucket(bucket).object(key).build())) {
                String execHeader = in.headers().get("x-amz-meta-" + META_EXECUTABLE);
                executable = "true".equalsIgnoreCase(execHeader);
                Files.copy(in, dest, StandardCopyOption.REPLACE_EXISTING);
            } catch (Exception e) {
                throw new IOException("S3 getObject failed (" + key + "): " + e.getMessage(), e);
            }
            if (executable) {
                applyExecutablePermission(dest);
            }
            downloadedAny = true;
        }
        return downloadedAny;
    }

    static boolean isUnsafeRelativePath(String rel) {
        if (rel == null || rel.isEmpty() || rel.contains("\\") || rel.startsWith("/") || rel.startsWith(".")) {
            return true;
        }
        for (String seg : rel.split("/", -1)) {
            if (".".equals(seg) || "..".equals(seg) || seg.isEmpty()) {
                return true;
            }
        }
        return false;
    }

    private static boolean isExecutable(Path file) {
        try {
            return Files.getPosixFilePermissions(file).contains(PosixFilePermission.OWNER_EXECUTE);
        } catch (IOException | UnsupportedOperationException e) {
            return false;
        }
    }

    private static void applyExecutablePermission(Path file) {
        try {
            Set<PosixFilePermission> perms = EnumSet.copyOf(Files.getPosixFilePermissions(file));
            perms.add(PosixFilePermission.OWNER_EXECUTE);
            Files.setPosixFilePermissions(file, perms);
        } catch (IOException | UnsupportedOperationException ignored) {
        }
    }
}
