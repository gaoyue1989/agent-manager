package io.agentmanager.framework.service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

import javax.sql.DataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.DependsOn;
import org.springframework.stereotype.Service;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.agentmanager.framework.config.AgentManagerProperties;
import io.agentmanager.framework.config.DbTableNames;
import io.agentmanager.framework.config.SkillStorageProperties;
import io.agentmanager.framework.sandbox.opensandbox.PackageSourceFingerprint;
import io.agentmanager.framework.sandbox.opensandbox.SkillBundleService;
import io.agentmanager.framework.sandbox.opensandbox.SkillBundleService;
import io.agentmanager.framework.service.storage.S3SkillStore;
import jakarta.annotation.PreDestroy;

@Service
@DependsOn("flywayInitializer")
@ConditionalOnProperty(prefix = "agent.skills.storage", name = "type", havingValue = "s3")
public class S3SkillSyncService {

    private static final Logger log = LoggerFactory.getLogger(S3SkillSyncService.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final S3SkillStore s3Store;
    private final DataSource dataSource;
    private final DbTableNames tableNames;
    private final SkillStorageProperties storageProps;
    private final Path skillsDir;
    private final Path stagingDir;
    private final Path tmpRoot;
    private final ObjectProvider<SkillBundleService> bundleServiceProvider;
    @FunctionalInterface
    public interface DisabledSkillsSupplier {
        Set<String> get() throws IOException;
    }

    private final AtomicLong appliedRevision = new AtomicLong(-1L);
    private final AtomicLong publishedManifestRevision = new AtomicLong(-1L);
    private final AtomicBoolean manifestDirty = new AtomicBoolean(false);
    private final AtomicLong dirtyGeneration = new AtomicLong(0L);
    private final AtomicBoolean bootstrapped = new AtomicBoolean(false);
    private final ReentrantLock localSyncLock = new ReentrantLock();
    private volatile ScheduledExecutorService pollExecutor;
    private volatile DisabledSkillsSupplier disabledSkillsSupplier;

    @Autowired
    public S3SkillSyncService(
            S3SkillStore s3Store,
            DataSource dataSource,
            DbTableNames tableNames,
            SkillStorageProperties storageProps,
            AgentManagerProperties agentProps,
            ObjectProvider<SkillBundleService> bundleServiceProvider) {
        this(
            s3Store,
            dataSource,
            tableNames,
            storageProps,
            Path.of(agentProps.resolvedConfigDir()).resolve("skills"),
            storageProps.stagingDir() != null && !storageProps.stagingDir().isBlank()
                ? Path.of(storageProps.stagingDir()) : null,
            Path.of(agentProps.resolvedWorkspaceBaseDir()).resolve("tmp"),
            bundleServiceProvider
        );
    }

    public S3SkillSyncService(
            S3SkillStore s3Store,
            DataSource dataSource,
            DbTableNames tableNames,
            SkillStorageProperties storageProps,
            Path skillsDir,
            Path stagingDir,
            ObjectProvider<SkillBundleService> bundleServiceProvider) {
        this(s3Store, dataSource, tableNames, storageProps, skillsDir, stagingDir, null, bundleServiceProvider);
    }

    public S3SkillSyncService(
            S3SkillStore s3Store,
            DataSource dataSource,
            DbTableNames tableNames,
            SkillStorageProperties storageProps,
            Path skillsDir,
            Path stagingDir,
            Path tmpRoot,
            ObjectProvider<SkillBundleService> bundleServiceProvider) {
        this.s3Store = s3Store;
        this.dataSource = dataSource;
        this.tableNames = tableNames != null ? tableNames : DbTableNames.unprefixed();
        this.storageProps = storageProps;
        this.skillsDir = skillsDir;
        this.stagingDir = stagingDir;
        this.tmpRoot = tmpRoot;
        this.bundleServiceProvider = bundleServiceProvider;
    }

    public void setDisabledSkillsSupplier(DisabledSkillsSupplier supplier) {
        this.disabledSkillsSupplier = supplier;
    }

    public void markManifestDirty() {
        dirtyGeneration.incrementAndGet();
        manifestDirty.set(true);
    }

    public void syncOnStartup() {
        if (!bootstrapped.compareAndSet(false, true)) {
            return;
        }
        try {
            cleanupStaleSyncDirs();
            long rev = seedPackageSkillsIfNewVersion();
            syncFromS3ToLocal(rev, false);
            publishManifestFailSoft(rev);
            startBackgroundPolling();
            log.info("S3SkillSyncService startup sync complete (syncKey={}, revision={})",
                storageProps.syncKey(), rev);
        } catch (Exception e) {
            bootstrapped.set(false);
            throw new IllegalStateException("S3 skill startup sync failed: " + e.getMessage(), e);
        }
    }

    private void cleanupStaleSyncDirs() {
        if (!Files.isDirectory(skillsDir)) {
            return;
        }
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(skillsDir, ".sync-*")) {
            for (Path entry : stream) {
                if (Files.isDirectory(entry)) {
                    SkillZipSupport.deleteRecursive(entry);
                }
            }
        } catch (IOException e) {
            log.warn("S3SkillSyncService failed to clean stale .sync-* dirs: {}", e.getMessage());
        }
    }

    private void startBackgroundPolling() {
        long intervalMs = storageProps.syncIntervalMs();
        if (intervalMs <= 0) {
            log.warn("S3SkillSyncService background polling disabled because SKILL_SYNC_INTERVAL_MS={} (<= 0)", intervalMs);
            return;
        }
        if (pollExecutor != null) {
            return;
        }
        ScheduledExecutorService exec = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "s3-skill-sync");
            t.setDaemon(true);
            return t;
        });
        exec.scheduleWithFixedDelay(this::pollAndSync, intervalMs, intervalMs, TimeUnit.MILLISECONDS);
        this.pollExecutor = exec;
    }

    @PreDestroy
    public void shutdown() {
        ScheduledExecutorService exec = this.pollExecutor;
        if (exec != null) {
            exec.shutdown();
            try {
                if (!exec.awaitTermination(5, TimeUnit.SECONDS)) {
                    exec.shutdownNow();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                exec.shutdownNow();
            }
        }
    }

    public void pollAndSync() {
        if (!bootstrapped.get()) {
            return;
        }
        try {
            long remoteRev = queryRevision();
            if (remoteRev > appliedRevision.get()) {
                syncFromS3ToLocal(remoteRev);
                log.info("S3SkillSyncService synced skills to revision {}", remoteRev);
            }
            if (manifestDirty.get()) {
                long currentRev = appliedRevision.get();
                if (currentRev >= remoteRev && currentRev >= 0) {
                    reconcileDirtyManifest(currentRev);
                }
            }
        } catch (Exception e) {
            log.warn("S3SkillSyncService poll failed (keeping current revision {}): {}",
                appliedRevision.get(), e.getMessage());
        } catch (Throwable t) {
            log.error("S3SkillSyncService poll encountered fatal error (keeping current revision {}): {}",
                appliedRevision.get(), t.getMessage(), t);
        }
    }

    public long appliedRevision() {
        return appliedRevision.get();
    }

    public record BatchSkillEntry(String canonicalName, Path extractedSkillRoot, List<String> dirsToReplace) {
    }

    public long uploadSkillsBatch(List<BatchSkillEntry> entries) throws IOException {
        if (entries == null || entries.isEmpty()) {
            return appliedRevision.get();
        }
        var affected = new LinkedHashSet<String>();
        var allCanonicalNames = new LinkedHashSet<String>();
        for (var entry : entries) {
            affected.add(entry.canonicalName());
            allCanonicalNames.add(entry.canonicalName());
            if (entry.dirsToReplace() != null) {
                affected.addAll(entry.dirsToReplace());
            }
        }
        long newRev = withRowLockAndRollback(affected, state -> {
            for (var entry : entries) {
                Set<String> uploaded = s3Store.uploadSkillDir(entry.canonicalName(), entry.extractedSkillRoot());
                s3Store.deleteStaleSkillFiles(entry.canonicalName(), uploaded);
                if (entry.dirsToReplace() != null) {
                    for (String dir : entry.dirsToReplace()) {
                        if (!entry.canonicalName().equals(dir) && !allCanonicalNames.contains(dir)) {
                            s3Store.deleteSkillDir(dir);
                        }
                    }
                }
                state.deletedSkills.remove(entry.canonicalName());
                if (entry.dirsToReplace() != null) {
                    for (String dir : entry.dirsToReplace()) {
                        state.deletedSkills.remove(dir);
                    }
                }
            }
            state.skillRevision += 1;
            return state.skillRevision;
        });
        syncAndPublishPostCommit(newRev);
        return newRev;
    }

    public long bumpRevisionAndPublishManifest() throws IOException {
        long newRev = withRowLock(state -> {
            state.skillRevision += 1;
            return state.skillRevision;
        });
        syncAndPublishPostCommit(newRev);
        return newRev;
    }

    private void syncAndPublishPostCommit(long newRev) {
        if (syncPostCommitFailSoft(newRev)) {
            publishManifestFailSoft(newRev);
        } else {
            markManifestDirty();
        }
    }

    private record PreparedManifest(
            List<Map<String, Object>> skills,
            String fingerprint,
            long capturedAppliedRevision,
            long capturedDirtyGeneration) {
    }

    private void reconcileDirtyManifest(long currentRev) throws IOException {
        PreparedManifest prepared = prepareManifestOutsideLock();
        if (prepared == null) {
            return;
        }
        if (dataSource != null) {
            withRowLock(state -> {
                long applied = appliedRevision.get();
                if ((prepared.capturedAppliedRevision() >= 0 && prepared.capturedAppliedRevision() < state.skillRevision)
                        || (applied >= 0 && applied < state.skillRevision)
                        || applied != prepared.capturedAppliedRevision()
                        || dirtyGeneration.get() != prepared.capturedDirtyGeneration()) {
                    manifestDirty.set(true);
                    return state.skillRevision;
                }
                state.skillRevision += 1;
                appliedRevision.accumulateAndGet(state.skillRevision, Math::max);
                writeManifestJson(state.skillRevision, prepared);
                publishedManifestRevision.accumulateAndGet(state.skillRevision, Math::max);
                if (dirtyGeneration.get() == prepared.capturedDirtyGeneration()) {
                    manifestDirty.set(false);
                }
                return state.skillRevision;
            });
            return;
        }
        if (dirtyGeneration.get() != prepared.capturedDirtyGeneration()) {
            manifestDirty.set(true);
            return;
        }
        long nextVer = Math.max(currentRev, publishedManifestRevision.get()) + 1;
        writeManifestJson(nextVer, prepared);
        publishedManifestRevision.accumulateAndGet(nextVer, Math::max);
        if (dirtyGeneration.get() == prepared.capturedDirtyGeneration()) {
            manifestDirty.set(false);
        }
    }

    public void publishManifest(long revision) throws IOException {
        PreparedManifest prepared = prepareManifestOutsideLock();
        if (prepared == null) {
            return;
        }
        if (dataSource != null) {
            withRowLock(state -> {
                if (revision < state.skillRevision) {
                    log.info("S3SkillSyncService skipping stale manifest publish (requested={}, current={})",
                        revision, state.skillRevision);
                    return state.skillRevision;
                }
                long applied = appliedRevision.get();
                if ((prepared.capturedAppliedRevision() >= 0 && prepared.capturedAppliedRevision() < state.skillRevision)
                        || (applied >= 0 && applied < state.skillRevision)
                        || applied != prepared.capturedAppliedRevision()
                        || dirtyGeneration.get() != prepared.capturedDirtyGeneration()) {
                    manifestDirty.set(true);
                    return state.skillRevision;
                }
                writeManifestJson(state.skillRevision, prepared);
                publishedManifestRevision.accumulateAndGet(state.skillRevision, Math::max);
                if (dirtyGeneration.get() == prepared.capturedDirtyGeneration()) {
                    manifestDirty.set(false);
                }
                return state.skillRevision;
            });
            return;
        }
        writeManifestJson(revision, prepared);
        publishedManifestRevision.accumulateAndGet(revision, Math::max);
        if (dirtyGeneration.get() == prepared.capturedDirtyGeneration()) {
            manifestDirty.set(false);
        }
    }

    private PreparedManifest prepareManifestOutsideLock() throws IOException {
        localSyncLock.lock();
        try {
            long capturedDirtyGen = dirtyGeneration.get();
            long capturedApplied = appliedRevision.get();
            if (!Files.isDirectory(skillsDir)) {
                return null;
            }
            Set<String> disabled = Set.of();
            var supplier = this.disabledSkillsSupplier;
            if (supplier != null) {
                try {
                    var s = supplier.get();
                    if (s != null) {
                        disabled = s;
                    }
                } catch (IOException e) {
                    throw e;
                } catch (Exception e) {
                    throw new IOException("Failed to read disabled skills: " + e.getMessage(), e);
                }
            }
            var dirs = new ArrayList<>(listNonHiddenSubdirs(skillsDir));
            java.util.Collections.sort(dirs);
            var manifestSkills = new ArrayList<Map<String, Object>>();
            for (String dirName : dirs) {
                if (S3SkillStore.isReservedTopLevel(dirName)) {
                    continue;
                }
                Path dir = skillsDir.resolve(dirName);
                if (!Files.isDirectory(dir)) {
                    continue;
                }
                String canonical = SkillZipSupport.canonicalSkillName(dir);
                if (canonical == null || canonical.isBlank()) {
                    canonical = dirName;
                }
                if (disabled.contains(canonical) || disabled.contains(dirName)) {
                    continue;
                }
                var artifact = S3SkillStore.packDeterministicSkillDir(dir);
                if (!s3Store.bundleExists(artifact.sha256())) {
                    s3Store.putBundle(artifact.sha256(), artifact.tarGzBytes());
                }
                var item = new LinkedHashMap<String, Object>();
                item.put("name", canonical);
                item.put("dir", dirName);
                item.put("sha256", artifact.sha256());
                item.put("size", artifact.size());
                manifestSkills.add(item);
            }
            var overlay = disabled.stream().sorted().map(n -> "disabled|" + n).toList();
            String fingerprint = PackageSourceFingerprint.digest(skillsDir, overlay);
            return new PreparedManifest(manifestSkills, fingerprint, capturedApplied, capturedDirtyGen);
        } finally {
            localSyncLock.unlock();
        }
    }

    private void writeManifestJson(long revision, PreparedManifest prepared) throws IOException {
        var manifest = new LinkedHashMap<String, Object>();
        manifest.put("schemaVersion", 1);
        manifest.put("serviceName", s3Store.serviceName());
        manifest.put("version", revision);
        if (prepared.fingerprint() != null && !prepared.fingerprint().isBlank()
                && !prepared.fingerprint().startsWith(SkillBundleService.ERROR_VERSION_PREFIX)) {
            manifest.put("fingerprint", prepared.fingerprint());
        }
        manifest.put("updatedAt", java.time.Instant.now().toString());
        manifest.put("skills", prepared.skills());
        byte[] json = MAPPER.writerWithDefaultPrettyPrinter().writeValueAsBytes(manifest);
        s3Store.putManifest(json);
    }

    private void publishManifestFailSoft(long revision) {
        try {
            publishManifest(revision);
        } catch (Exception e) {
            markManifestDirty();
            log.warn("S3SkillSyncService publishManifest failed for revision {}: {}", revision, e.getMessage());
        }
    }

    public void uploadSkill(String canonicalName, Path extractedSkillRoot, List<String> dirsToReplace) throws IOException {
        var affected = new LinkedHashSet<String>();
        affected.add(canonicalName);
        if (dirsToReplace != null) {
            affected.addAll(dirsToReplace);
        }
        long newRev = withRowLockAndRollback(affected, state -> {
            Set<String> uploaded = s3Store.uploadSkillDir(canonicalName, extractedSkillRoot);
            s3Store.deleteStaleSkillFiles(canonicalName, uploaded);
            if (dirsToReplace != null) {
                for (String dir : dirsToReplace) {
                    if (!canonicalName.equals(dir)) {
                        s3Store.deleteSkillDir(dir);
                    }
                }
            }
            state.deletedSkills.remove(canonicalName);
            if (dirsToReplace != null) {
                for (String dir : dirsToReplace) {
                    state.deletedSkills.remove(dir);
                }
            }
            state.skillRevision += 1;
            return state.skillRevision;
        });
        syncAndPublishPostCommit(newRev);
    }

    public void deleteSkill(String dirName, String canonicalName) throws IOException {
        var affected = new LinkedHashSet<String>();
        if (dirName != null && !dirName.isBlank()) {
            affected.add(dirName);
        }
        if (canonicalName != null && !canonicalName.isBlank()) {
            affected.add(canonicalName);
        }
        long newRev = withRowLockAndRollback(affected, state -> {
            s3Store.deleteSkillDir(dirName);
            if (canonicalName != null && !canonicalName.equals(dirName)) {
                s3Store.deleteSkillDir(canonicalName);
            }
            if (canonicalName != null && !canonicalName.isBlank()) {
                state.deletedSkills.add(canonicalName);
            }
            if (dirName != null && !dirName.isBlank()) {
                state.deletedSkills.add(dirName);
            }
            state.skillRevision += 1;
            return state.skillRevision;
        });
        syncAndPublishPostCommit(newRev);
    }

    public void writeSkillContent(String dirName, String content) throws IOException {
        long newRev = withRowLockAndRollback(List.of(dirName), state -> {
            s3Store.putSkillFile(dirName, "SKILL.md", content.getBytes(StandardCharsets.UTF_8));
            state.skillRevision += 1;
            return state.skillRevision;
        });
        syncAndPublishPostCommit(newRev);
    }

    private boolean syncPostCommitFailSoft(long newRev) {
        try {
            syncFromS3ToLocal(newRev);
            return appliedRevision.get() >= newRev;
        } catch (IOException e) {
            log.warn("Post-commit local skill sync failed for revision {} (will converge on next poll): {}",
                newRev, e.getMessage());
            return false;
        }
    }

    private long seedPackageSkillsIfNewVersion() throws IOException {
        String pkgVersion = storageProps.packageVersion() != null ? storageProps.packageVersion().trim() : "";
        List<Path> stagedDirs = listStagedSkillDirs();
        if (!stagedDirs.isEmpty() && pkgVersion.isEmpty()) {
            throw new IllegalStateException(
                "OAF_PACKAGE_VERSION must be set when S3 skill staging directory contains skills: " + stagingDir);
        }
        return withRowLock(state -> {
            if (pkgVersion.isEmpty() || pkgVersion.equals(state.packageVersion)) {
                return state.skillRevision;
            }
            if (!state.packageVersion.isEmpty() && isOlderPackageVersion(pkgVersion, state.packageVersion)) {
                log.warn("Skipping S3 skill seed for older package version {} (current remote version: {})",
                    pkgVersion, state.packageVersion);
                return state.skillRevision;
            }
            Set<String> remoteDirs = s3Store.listSkillDirs();
            boolean changed = false;
            if (storageProps.isOverwritePolicy()) {
                for (String remote : remoteDirs) {
                    s3Store.deleteSkillDir(remote);
                    changed = true;
                }
                state.deletedSkills.clear();
                for (Path dir : stagedDirs) {
                    String name = dir.getFileName().toString();
                    s3Store.uploadSkillDir(name, dir);
                    changed = true;
                }
            } else if (!stagedDirs.isEmpty()) {
                for (Path dir : stagedDirs) {
                    String dirName = dir.getFileName().toString();
                    String canonical = SkillZipSupport.canonicalSkillName(dir);
                    if (remoteDirs.contains(dirName) || remoteDirs.contains(canonical)) {
                        continue;
                    }
                    if (state.deletedSkills.contains(canonical) || state.deletedSkills.contains(dirName)) {
                        continue;
                    }
                    s3Store.uploadSkillDir(dirName, dir);
                    changed = true;
                }
            }
            state.packageVersion = pkgVersion;
            if (changed) {
                state.skillRevision += 1;
            }
            return state.skillRevision;
        });
    }

    static boolean isOlderPackageVersion(String candidate, String current) {
        if (candidate == null || current == null || candidate.isBlank() || current.isBlank()) {
            return false;
        }
        String c1 = stripLeadingV(candidate.trim());
        String c2 = stripLeadingV(current.trim());
        String[] p1 = c1.split("[._-]");
        String[] p2 = c2.split("[._-]");
        int len = Math.max(p1.length, p2.length);
        boolean sawNumeric = false;
        for (int i = 0; i < len; i++) {
            String a = i < p1.length ? p1[i] : "0";
            String b = i < p2.length ? p2[i] : "0";
            boolean aNum = a.matches("\\d+");
            boolean bNum = b.matches("\\d+");
            if (aNum && bNum) {
                sawNumeric = true;
                int cmp = new java.math.BigInteger(a).compareTo(new java.math.BigInteger(b));
                if (cmp != 0) {
                    return cmp < 0;
                }
            } else if (sawNumeric) {
                int cmp = a.compareToIgnoreCase(b);
                if (cmp != 0) {
                    return cmp < 0;
                }
            } else {
                return false;
            }
        }
        return false;
    }

    private static String stripLeadingV(String s) {
        if (s.length() > 1 && (s.charAt(0) == 'v' || s.charAt(0) == 'V') && Character.isDigit(s.charAt(1))) {
            return s.substring(1);
        }
        return s;
    }

    private List<Path> listStagedSkillDirs() throws IOException {
        if (stagingDir == null || !Files.isDirectory(stagingDir)) {
            return List.of();
        }
        try (var stream = Files.list(stagingDir)) {
            return stream
                .filter(Files::isDirectory)
                .filter(p -> !p.getFileName().toString().startsWith("."))
                .sorted()
                .toList();
        }
    }

    private void syncFromS3ToLocal(long targetRevision) throws IOException {
        syncFromS3ToLocal(targetRevision, true);
    }

    private void syncFromS3ToLocal(long targetRevision, boolean invalidateBundleCache) throws IOException {
        localSyncLock.lock();
        Path tmpDir = null;
        try {
            if (appliedRevision.get() >= targetRevision) {
                return;
            }
            Files.createDirectories(skillsDir);
            long effectiveRev = targetRevision;
            IOException lastDownloadErr = null;
            for (int attempt = 0; attempt < 3; attempt++) {
                if (tmpDir != null) {
                    SkillZipSupport.deleteRecursive(tmpDir);
                }
                tmpDir = skillsDir.resolve(".sync-" + effectiveRev + "-" + UUID.randomUUID().toString().substring(0, 8));
                Files.createDirectories(tmpDir);
                try {
                    s3Store.downloadAllSkills(tmpDir, effectiveRev);
                    lastDownloadErr = null;
                    break;
                } catch (IOException e) {
                    lastDownloadErr = e;
                    try {
                        long latest = queryRevision();
                        if (latest > effectiveRev) {
                            effectiveRev = latest;
                        }
                    } catch (SQLException ignored) {
                    }
                }
            }
            if (lastDownloadErr != null) {
                throw lastDownloadErr;
            }
            targetRevision = effectiveRev;

            Set<String> newNames = listNonHiddenSubdirs(tmpDir);
            Set<String> oldNames = listNonHiddenSubdirs(skillsDir);

            for (String oldName : oldNames) {
                if (!newNames.contains(oldName)) {
                    SkillZipSupport.deleteRecursive(skillsDir.resolve(oldName));
                }
            }

            for (String name : newNames) {
                Path src = tmpDir.resolve(name);
                Path dest = skillsDir.resolve(name);
                Path backup = null;
                if (Files.exists(dest)) {
                    backup = tmpDir.resolve(".old-" + name);
                    moveOrCopy(dest, backup);
                }
                try {
                    moveOrCopy(src, dest);
                } catch (IOException e) {
                    if (backup != null && Files.exists(backup)) {
                        try {
                            moveOrCopy(backup, dest);
                        } catch (IOException ignored) {
                        }
                    }
                    throw e;
                }
                if (backup != null) {
                    SkillZipSupport.deleteRecursive(backup);
                }
            }

            appliedRevision.accumulateAndGet(targetRevision, Math::max);
            if (invalidateBundleCache && bundleServiceProvider != null) {
                SkillBundleService bundleService = bundleServiceProvider.getIfAvailable();
                if (bundleService != null) {
                    bundleService.invalidateVersionCache();
                }
            }
        } finally {
            if (tmpDir != null) {
                SkillZipSupport.deleteRecursive(tmpDir);
            }
            localSyncLock.unlock();
        }
    }

    long queryRevision() throws SQLException {
        String sql = "SELECT skill_revision FROM " + tableNames.globalSkillSync() + " WHERE sync_key = ?";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, storageProps.syncKey());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0L;
            }
        }
    }

    private long withRowLockAndRollback(java.util.Collection<String> affectedDirs, LockedAction action) throws IOException {
        return withRowLockInternal(affectedDirs, action);
    }

    private long withRowLock(LockedAction action) throws IOException {
        return withRowLockInternal(List.of(), action);
    }

    private long withRowLockInternal(java.util.Collection<String> affectedDirs, LockedAction action) throws IOException {
        String key = storageProps.syncKey();
        String table = tableNames.globalSkillSync();
        try (Connection conn = dataSource.getConnection()) {
            boolean prevAuto = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                try (PreparedStatement ins = conn.prepareStatement(
                        "INSERT INTO " + table
                        + " (sync_key, package_version, skill_revision, deleted_skills_json) VALUES (?, '', 0, '[]')"
                        + " ON DUPLICATE KEY UPDATE sync_key = sync_key")) {
                    ins.setString(1, key);
                    ins.executeUpdate();
                }
                SyncState state = new SyncState();
                try (PreparedStatement sel = conn.prepareStatement(
                        "SELECT package_version, skill_revision, deleted_skills_json FROM " + table
                        + " WHERE sync_key = ? FOR UPDATE")) {
                    sel.setString(1, key);
                    try (ResultSet rs = sel.executeQuery()) {
                        if (rs.next()) {
                            state.packageVersion = rs.getString(1) != null ? rs.getString(1) : "";
                            state.skillRevision = rs.getLong(2);
                            state.deletedSkills = parseDeletedSkills(rs.getString(3));
                        }
                    }
                }
                Path snapshotRoot = null;
                var existedBefore = new java.util.LinkedHashMap<String, Boolean>();
                boolean actionStarted = false;
                try {
                if (affectedDirs != null && !affectedDirs.isEmpty()) {
                    if (tmpRoot != null) {
                        Files.createDirectories(tmpRoot);
                        snapshotRoot = Files.createTempDirectory(tmpRoot, "s3-skill-rollback-");
                    } else {
                        snapshotRoot = Files.createTempDirectory("s3-skill-rollback-");
                    }
                    for (String dir : affectedDirs) {
                        if (dir == null || dir.isBlank()) {
                            continue;
                        }
                        boolean existed = s3Store.downloadSkillDir(dir, snapshotRoot.resolve(dir));
                        existedBefore.put(dir, existed);
                    }
                }
                actionStarted = true;
                long result = action.run(state);
                try (PreparedStatement upd = conn.prepareStatement(
                        "UPDATE " + table
                        + " SET package_version = ?, skill_revision = ?, deleted_skills_json = ? WHERE sync_key = ?")) {
                    upd.setString(1, state.packageVersion);
                    upd.setLong(2, state.skillRevision);
                    upd.setString(3, serializeDeletedSkills(state.deletedSkills));
                    upd.setString(4, key);
                    upd.executeUpdate();
                }
                conn.commit();
                return result;
                } catch (Exception txErr) {
                    if (actionStarted && snapshotRoot != null) {
                        for (var entry : existedBefore.entrySet()) {
                            String dir = entry.getKey();
                            try {
                                if (entry.getValue()) {
                                    Path snap = snapshotRoot.resolve(dir);
                                    Set<String> restored = s3Store.uploadSkillDir(dir, snap);
                                    s3Store.deleteStaleSkillFiles(dir, restored);
                                } else {
                                    s3Store.deleteSkillDir(dir);
                                }
                            } catch (Exception rbErr) {
                                log.warn("S3 rollback failed for skill '{}': {}", dir, rbErr.getMessage());
                            }
                        }
                    }
                    throw txErr;
                } finally {
                    if (snapshotRoot != null) {
                        SkillZipSupport.deleteRecursive(snapshotRoot);
                    }
                }
            } catch (Exception e) {
                try {
                    conn.rollback();
                } catch (SQLException ignored) {
                }
                if (e instanceof IOException io) {
                    throw io;
                }
                throw new IOException("S3 skill sync transaction failed: " + e.getMessage(), e);
            } finally {
                try {
                    conn.setAutoCommit(prevAuto);
                } catch (SQLException ignored) {
                }
            }
        } catch (SQLException e) {
            throw new IOException("S3 skill sync DB connection failed: " + e.getMessage(), e);
        }
    }

    private static Set<String> listNonHiddenSubdirs(Path root) throws IOException {
        var names = new LinkedHashSet<String>();
        if (!Files.isDirectory(root)) {
            return names;
        }
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(root)) {
            for (Path p : stream) {
                String name = p.getFileName().toString();
                if (Files.isDirectory(p) && !name.startsWith(".")) {
                    names.add(name);
                }
            }
        }
        return names;
    }

    private static void moveOrCopy(Path src, Path dest) throws IOException {
        try {
            Files.move(src, dest, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            try {
                Files.move(src, dest, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException ex) {
                SkillZipSupport.copyRecursive(src, dest);
                SkillZipSupport.deleteRecursive(src);
            }
        }
    }

    private static Set<String> parseDeletedSkills(String json) {
        if (json == null || json.isBlank()) {
            return new LinkedHashSet<>();
        }
        try {
            var type = MAPPER.getTypeFactory().constructCollectionType(List.class, String.class);
            List<String> list = MAPPER.readValue(json, type);
            return new LinkedHashSet<>(list);
        } catch (Exception e) {
            return new LinkedHashSet<>();
        }
    }

    private static String serializeDeletedSkills(Set<String> deleted) throws IOException {
        return MAPPER.writeValueAsString(new ArrayList<>(deleted));
    }

    @FunctionalInterface
    private interface LockedAction {
        long run(SyncState state) throws IOException;
    }

    private static final class SyncState {
        String packageVersion = "";
        long skillRevision = 0L;
        Set<String> deletedSkills = new LinkedHashSet<>();
    }
}
