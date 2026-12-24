package io.agentmanager.framework.service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import io.agentmanager.framework.redis.RedisConnectionFacade;

import io.agentmanager.framework.config.AgentManagerProperties;
import io.agentmanager.framework.sandbox.opensandbox.OpenSandbox;
import io.agentmanager.framework.service.storage.FileStorage;
import io.agentmanager.framework.service.storage.StorageOverflowException;
import io.agentmanager.framework.util.FileNameBudget;

@Service
public class SandboxOutputAutoPresenter {

    private static final Logger log = LoggerFactory.getLogger(SandboxOutputAutoPresenter.class);
    private static final DateTimeFormatter KEY_MONTH = DateTimeFormatter.ofPattern("yyyyMM");
    private static final int MAX_ACTIVE_TURNS = 256;
    private static final long TURN_SNAPSHOT_TTL_MS = 30L * 60L * 1000L;
    private static final long TURN_SNAPSHOT_TTL_SEC = 30L * 60L;
    private static final String REDIS_KEY_PREFIX = "sandbox:auto-present:";
    private static final ObjectMapper JSON = new ObjectMapper();

    public record PersistedTurnSnapshot(
        Map<String, OpenSandbox.OutputFileStamp> before,
        List<String> presentedPaths,
        long recordedAtMs
    ) {
    }

    public record TurnSnapshot(
        OpenSandbox sandbox,
        Map<String, OpenSandbox.OutputFileStamp> before,
        Set<String> presentedPaths,
        long recordedAtMs
    ) {
    }

    private final FileAssetStore fileAssetStore;
    private final FileStorage fileStorage;
    private final AgentManagerProperties props;
    private final RedisConnectionFacade redisFacade;
    private final ConcurrentHashMap<String, TurnSnapshot> activeTurns = new ConcurrentHashMap<>();

    public SandboxOutputAutoPresenter(FileAssetStore fileAssetStore,
                                      FileStorage fileStorage,
                                      AgentManagerProperties props) {
        this(fileAssetStore, fileStorage, props, null);
    }

    @Autowired
    public SandboxOutputAutoPresenter(FileAssetStore fileAssetStore,
                                      FileStorage fileStorage,
                                      AgentManagerProperties props,
                                      @Autowired(required = false) RedisConnectionFacade redisFacade) {
        this.fileAssetStore = fileAssetStore;
        this.fileStorage = fileStorage;
        this.props = props;
        this.redisFacade = redisFacade;
    }

    public boolean enabled() {
        return props != null && props.file() != null && props.file().autoPresentOutputs();
    }

    public void recordTurnStart(String sessionId, OpenSandbox sandbox) {
        if (!enabled() || sessionId == null || sessionId.isBlank() || sandbox == null) {
            return;
        }
        long now = System.currentTimeMillis();
        evictExpiredOrOverflow(now);
        var existing = activeTurns.get(sessionId);
        if (existing != null && (now - existing.recordedAtMs()) < TURN_SNAPSHOT_TTL_MS) {
            if (existing.sandbox() != sandbox) {
                activeTurns.put(sessionId, new TurnSnapshot(
                    sandbox, existing.before(), existing.presentedPaths(), now));
            }
            return;
        }
        var fromRedis = loadFromRedis(sessionId);
        if (fromRedis != null && (now - fromRedis.recordedAtMs()) < TURN_SNAPSHOT_TTL_MS) {
            var presented = ConcurrentHashMap.<String>newKeySet();
            if (fromRedis.presentedPaths() != null) {
                presented.addAll(fromRedis.presentedPaths());
            }
            var beforeMap = fromRedis.before() != null ? fromRedis.before() : Map.<String, OpenSandbox.OutputFileStamp>of();
            activeTurns.put(sessionId, new TurnSnapshot(sandbox, beforeMap, presented, fromRedis.recordedAtMs()));
            return;
        }
        var before = sandbox.snapshotOutputsDir(resolvedOutputsDir());
        var snap = new TurnSnapshot(sandbox, before, ConcurrentHashMap.newKeySet(), now);
        activeTurns.putIfAbsent(sessionId, snap);
        saveToRedis(sessionId, snap);
    }

    public void markPresented(String sessionId, String relPath) {
        if (sessionId == null || sessionId.isBlank() || relPath == null || relPath.isBlank()) {
            return;
        }
        var normalized = normalizeRelPath(relPath);
        var snap = activeTurns.get(sessionId);
        if (snap != null) {
            snap.presentedPaths().add(normalized);
            saveToRedis(sessionId, snap);
            return;
        }
        var fromRedis = loadFromRedis(sessionId);
        if (fromRedis != null) {
            var presented = new java.util.LinkedHashSet<String>();
            if (fromRedis.presentedPaths() != null) {
                presented.addAll(fromRedis.presentedPaths());
            }
            presented.add(normalized);
            savePersistedToRedis(sessionId, new PersistedTurnSnapshot(
                fromRedis.before(), new ArrayList<>(presented), fromRedis.recordedAtMs()));
        }
    }

    public void clearTurn(String sessionId) {
        if (sessionId != null) {
            activeTurns.remove(sessionId);
            deleteFromRedis(sessionId);
        }
    }

    public List<FileAssetStore.FileAsset> collectUnpresentedOutputs(String sessionId, String userKey) {
        if (sessionId == null || sessionId.isBlank()) {
            return List.of();
        }
        var snapshot = activeTurns.remove(sessionId);
        deleteFromRedis(sessionId);
        if (snapshot == null || !enabled() || fileAssetStore == null || fileStorage == null) {
            return List.of();
        }
        var sandbox = snapshot.sandbox();
        var owner = (userKey == null || userKey.isBlank()) ? "debug-user" : userKey;
        var boundKey = sandbox.getUserKey();
        if (boundKey == null || boundKey.isBlank() || !boundKey.equals(owner)) {
            return List.of();
        }
        var after = sandbox.snapshotOutputsDir(resolvedOutputsDir());
        if (after.isEmpty()) {
            return List.of();
        }
        var before = snapshot.before();
        var presented = snapshot.presentedPaths();
        var candidates = new ArrayList<Map.Entry<String, OpenSandbox.OutputFileStamp>>();
        for (var entry : after.entrySet()) {
            var relPath = entry.getKey();
            var stamp = entry.getValue();
            if (stamp.size() <= 0 || presented.contains(normalizeRelPath(relPath))) {
                continue;
            }
            var prev = before.get(relPath);
            if (prev == null || prev.size() != stamp.size() || prev.mtimeSeconds() != stamp.mtimeSeconds()) {
                candidates.add(entry);
            }
        }
        if (candidates.isEmpty()) {
            return List.of();
        }
        candidates.sort(Comparator.comparingLong((Map.Entry<String, OpenSandbox.OutputFileStamp> e) -> e.getValue().mtimeSeconds())
            .thenComparing(Map.Entry::getKey));
        int cap = Math.max(1, props.file().autoPresentMaxFilesPerTurn());
        int limit = Math.min(cap, candidates.size());
        long maxBytes = props.file().presentMaxMb() * 1024L * 1024L;
        var delivered = new ArrayList<FileAssetStore.FileAsset>(limit);
        for (int i = 0; i < limit; i++) {
            var relPath = candidates.get(i).getKey();
            var asset = persistSandboxFile(sandbox, owner, relPath, maxBytes);
            if (asset != null) {
                presented.add(normalizeRelPath(relPath));
                delivered.add(asset);
            }
        }
        return delivered;
    }

    private FileAssetStore.FileAsset persistSandboxFile(OpenSandbox sandbox, String userKey,
                                                        String relPath, long maxBytes) {
        long statSize = sandbox.statWorkspaceFile(relPath);
        if (statSize == OpenSandbox.STAT_SYMLINK) {
            log.warn("auto-present: rejecting symlink ({})", relPath);
            return null;
        }
        if (statSize >= 0 && statSize > maxBytes) {
            log.info("auto-present: stat fast-reject ({}, {} bytes > {} cap)", relPath, statSize, maxBytes);
            return null;
        }
        var mime = ExternalUrlArtifactExtractor.guessMime(relPath);
        var id = UUID.randomUUID().toString();
        var displayName = FileNameBudget.truncatePreservingExtension(basename(relPath));
        var storageKey = "generated/" + LocalDate.now().format(KEY_MONTH) + "/" + id + "-" + displayName;
        long size;
        java.security.MessageDigest digest;
        try {
            digest = java.security.MessageDigest.getInstance("SHA-256");
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
        try (var in = new java.security.DigestInputStream(sandbox.openWorkspaceStream(relPath), digest)) {
            size = fileStorage.writeBounded(storageKey, in, maxBytes, mime);
        } catch (StorageOverflowException e) {
            log.info("auto-present: bounded write aborted ({}): {}", relPath, e.getMessage());
            return null;
        } catch (Exception e) {
            log.warn("auto-present: sandbox stream read/write failed ({}): {}", relPath, e.getMessage());
            return null;
        }
        if (size <= 0) {
            try {
                fileStorage.delete(storageKey);
            } catch (Exception ignored) {
            }
            return null;
        }
        var asset = new FileAssetStore.FileAsset(
            id, userKey, null, null, displayName, relPath, mime, size,
            props.file().storageType(), storageKey, "generated", "injected", LocalDateTime.now()
        );
        String contentHash = java.util.HexFormat.of().formatHex(digest.digest());
        try {
            fileAssetStore.insert(asset, contentHash, 1);
            log.info("auto-present: registered {} ({} bytes, mime={})", relPath, size, mime);
            return asset;
        } catch (Exception e) {
            try {
                fileStorage.delete(storageKey);
            } catch (Exception ex) {
                log.warn("auto-present: rollback storage failed ({}): {}", storageKey, ex.getMessage());
            }
            log.warn("auto-present: metadata write failed ({}): {}", relPath, e.getMessage());
            return null;
        }
    }

    private void evictExpiredOrOverflow(long now) {
        activeTurns.entrySet().removeIf(e -> (now - e.getValue().recordedAtMs()) >= TURN_SNAPSHOT_TTL_MS);
        while (activeTurns.size() >= MAX_ACTIVE_TURNS) {
            String oldestKey = null;
            long oldestTs = Long.MAX_VALUE;
            for (var e : activeTurns.entrySet()) {
                if (e.getValue().recordedAtMs() < oldestTs) {
                    oldestTs = e.getValue().recordedAtMs();
                    oldestKey = e.getKey();
                }
            }
            if (oldestKey == null) {
                break;
            }
            activeTurns.remove(oldestKey);
        }
    }

    private String resolvedOutputsDir() {
        var dir = props.file().autoPresentOutputsDir();
        return (dir == null || dir.isBlank()) ? "outputs" : dir.trim();
    }

    private static String normalizeRelPath(String path) {
        var p = path.replace('\\', '/').trim();
        if (p.startsWith("/workspace/")) {
            p = p.substring("/workspace/".length());
        }
        while (p.startsWith("/")) {
            p = p.substring(1);
        }
        return p;
    }

    private void saveToRedis(String sessionId, TurnSnapshot snap) {
        savePersistedToRedis(sessionId, new PersistedTurnSnapshot(
            snap.before(), new ArrayList<>(snap.presentedPaths()), snap.recordedAtMs()));
    }

    private void savePersistedToRedis(String sessionId, PersistedTurnSnapshot persisted) {
        if (redisFacade == null) {
            return;
        }
        try {
            var cmds = redisFacade.sync();
            if (cmds != null) {
                cmds.setex(redisFacade.key(REDIS_KEY_PREFIX + sessionId), TURN_SNAPSHOT_TTL_SEC, JSON.writeValueAsString(persisted));
            }
        } catch (Exception e) {
            log.debug("auto-present: redis save failed (sid={}): {}", sessionId, e.getMessage());
        }
    }

    private PersistedTurnSnapshot loadFromRedis(String sessionId) {
        if (redisFacade == null) {
            return null;
        }
        try {
            var cmds = redisFacade.sync();
            if (cmds == null) {
                return null;
            }
            String raw = cmds.get(redisFacade.key(REDIS_KEY_PREFIX + sessionId));
            if (raw == null || raw.isBlank()) {
                return null;
            }
            return JSON.readValue(raw, PersistedTurnSnapshot.class);
        } catch (Exception e) {
            log.debug("auto-present: redis load failed (sid={}): {}", sessionId, e.getMessage());
            return null;
        }
    }

    private void deleteFromRedis(String sessionId) {
        if (redisFacade == null) {
            return;
        }
        try {
            var cmds = redisFacade.sync();
            if (cmds != null) {
                cmds.del(redisFacade.key(REDIS_KEY_PREFIX + sessionId));
            }
        } catch (Exception e) {
            log.debug("auto-present: redis delete failed (sid={}): {}", sessionId, e.getMessage());
        }
    }

    private static String basename(String path) {
        var p = path.replace('\\', '/');
        int slash = p.lastIndexOf('/');
        return slash >= 0 ? p.substring(slash + 1) : p;
    }
}
