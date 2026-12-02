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

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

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
    private final ConcurrentHashMap<String, TurnSnapshot> activeTurns = new ConcurrentHashMap<>();

    public SandboxOutputAutoPresenter(FileAssetStore fileAssetStore,
                                      FileStorage fileStorage,
                                      AgentManagerProperties props) {
        this.fileAssetStore = fileAssetStore;
        this.fileStorage = fileStorage;
        this.props = props;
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
        var before = sandbox.snapshotOutputsDir(resolvedOutputsDir());
        activeTurns.putIfAbsent(sessionId, new TurnSnapshot(
            sandbox, before, ConcurrentHashMap.newKeySet(), now));
    }

    public void markPresented(String sessionId, String relPath) {
        if (sessionId == null || sessionId.isBlank() || relPath == null || relPath.isBlank()) {
            return;
        }
        var snap = activeTurns.get(sessionId);
        if (snap != null) {
            snap.presentedPaths().add(normalizeRelPath(relPath));
        }
    }

    public void clearTurn(String sessionId) {
        if (sessionId != null) {
            activeTurns.remove(sessionId);
        }
    }

    public List<FileAssetStore.FileAsset> collectUnpresentedOutputs(String sessionId, String userKey) {
        if (sessionId == null || sessionId.isBlank()) {
            return List.of();
        }
        var snapshot = activeTurns.remove(sessionId);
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
        if (statSize >= 0 && statSize > maxBytes) {
            log.info("auto-present: stat fast-reject ({}, {} bytes > {} cap)", relPath, statSize, maxBytes);
            return null;
        }
        var mime = ExternalUrlArtifactExtractor.guessMime(relPath);
        var id = UUID.randomUUID().toString();
        var displayName = FileNameBudget.truncatePreservingExtension(basename(relPath));
        var storageKey = "generated/" + LocalDate.now().format(KEY_MONTH) + "/" + id + "-" + displayName;
        long size;
        try (var in = sandbox.openWorkspaceStream(relPath)) {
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
        try {
            fileAssetStore.insert(asset);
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

    private static String basename(String path) {
        var p = path.replace('\\', '/');
        int slash = p.lastIndexOf('/');
        return slash >= 0 ? p.substring(slash + 1) : p;
    }
}
