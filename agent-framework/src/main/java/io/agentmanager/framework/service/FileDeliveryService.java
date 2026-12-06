package io.agentmanager.framework.service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import io.agentmanager.framework.config.AgentManagerProperties;
import io.agentmanager.framework.util.ExternalUrlGuard;

@Service
public class FileDeliveryService {

    private static final Logger log = LoggerFactory.getLogger(FileDeliveryService.class);
    private static final int MAX_STORAGE_KEY_LEN = 512;
    private static final int MAX_MIME_LEN = 128;
    private static final Pattern SAFE_MIME_PATTERN = Pattern.compile("^[A-Za-z0-9!#$&^_.+-]+/[A-Za-z0-9!#$&^_.+-]+$");

    private final FileAssetStore fileAssetStore;
    private final AgentManagerProperties props;

    public FileDeliveryService(FileAssetStore fileAssetStore, AgentManagerProperties props) {
        this.fileAssetStore = fileAssetStore;
        this.props = props;
    }

    public boolean hasExternalUrlAllowlist() {
        return props != null && props.file() != null && !props.file().externalUrlPrefixList().isEmpty();
    }

    public Optional<FileAssetStore.FileAsset> registerExternalUrl(String userKey,
                                                                  String fileName,
                                                                  String url,
                                                                  String mimeType,
                                                                  Long size) {
        if (fileAssetStore == null || !hasExternalUrlAllowlist() || url == null || url.isBlank()) {
            return Optional.empty();
        }
        var normalized = ExternalUrlGuard.allowlisted(url.trim(), props.file().externalUrlPrefixList());
        if (normalized == null) {
            return Optional.empty();
        }
        var registered = normalized.toString();
        var owner = (userKey == null || userKey.isBlank()) ? "debug-user" : userKey;
        var scopedStorageKey = owner + "|" + registered;
        if (registered.length() > MAX_STORAGE_KEY_LEN || scopedStorageKey.length() > MAX_STORAGE_KEY_LEN) {
            log.warn("auto external url exceeds {} chars, skipping", MAX_STORAGE_KEY_LEN);
            return Optional.empty();
        }
        var existingScoped = fileAssetStore.findByStorage("external", scopedStorageKey);
        if (existingScoped.isPresent()) {
            return existingScoped;
        }
        var existing = fileAssetStore.findByStorage("external", registered);
        if (existing.isPresent()) {
            var found = existing.get();
            if (found.userKey() != null && found.userKey().equals(owner)) {
                return existing;
            }
        }
        var id = UUID.randomUUID().toString();
        var name = ExternalUrlArtifactExtractor.sanitizeDisplayName(fileName);
        if (name == null) {
            name = "download";
        }
        var mime = sanitizeMime(mimeType, name);
        long sz = size == null ? 0L : Math.max(0L, size);
        var asset = new FileAssetStore.FileAsset(
            id,
            owner,
            null,
            null,
            name,
            name,
            mime,
            sz,
            "external",
            scopedStorageKey,
            "generated",
            "injected",
            LocalDateTime.now()
        );
        try {
            fileAssetStore.insert(asset);
            return Optional.of(asset);
        } catch (Exception e) {
            var raced = fileAssetStore.findByStorage("external", scopedStorageKey);
            if (raced.isPresent()) {
                return raced;
            }
            log.warn("auto external url metadata write failed ({}): {}", registered, e.getMessage());
            return Optional.empty();
        }
    }

    public List<FileAssetStore.FileAsset> captureExternalUrls(String userKey, String rawToolResult) {
        if (fileAssetStore == null || !hasExternalUrlAllowlist() || rawToolResult == null || rawToolResult.isBlank()) {
            return List.of();
        }
        var candidates = ExternalUrlArtifactExtractor.extract(rawToolResult, props.file().externalUrlPrefixList());
        if (candidates.isEmpty()) {
            return List.of();
        }
        var assets = new ArrayList<FileAssetStore.FileAsset>(candidates.size());
        for (var c : candidates) {
            registerExternalUrl(userKey, c.fileName(), c.url(), c.mimeType(), c.size())
                .ifPresent(assets::add);
        }
        return assets;
    }

    public void bindToSessionIfUnowned(FileAssetStore.FileAsset asset, String sessionId, String replyId) {
        if (fileAssetStore == null || asset == null) {
            return;
        }
        if (asset.sessionId() == null || asset.sessionId().isBlank() || asset.sessionId().equals(sessionId)) {
            fileAssetStore.updateReplyId(asset.id(), replyId);
            fileAssetStore.updateSessionId(asset.id(), sessionId);
        }
    }

    public Map<String, Object> buildFileReadyPayload(FileAssetStore.FileAsset asset, String forwardedPrefix) {
        return buildFileReadyPayload(asset.id(), asset.fileName(), asset.mimeType(), asset.size(), forwardedPrefix);
    }

    public Map<String, Object> buildFileReadyPayload(String fileId, String fileName, String mimeType,
                                                     long size, String forwardedPrefix) {
        var payload = new LinkedHashMap<String, Object>();
        payload.put("type", "file_ready");
        payload.put("file_id", fileId);
        payload.put("file_name", fileName);
        payload.put("mime_type", mimeType);
        payload.put("size", size);
        payload.put("download_url", (forwardedPrefix == null ? "" : forwardedPrefix) + "/files/" + fileId);
        return payload;
    }

    public static String extractExternalUrl(String storageKey) {
        if (storageKey == null || storageKey.isBlank()) {
            return "";
        }
        if (storageKey.startsWith("http://") || storageKey.startsWith("https://")) {
            return storageKey;
        }
        int sep = storageKey.indexOf('|');
        return sep >= 0 ? storageKey.substring(sep + 1) : storageKey;
    }

    static String sanitizeMime(String mimeType, String fileName) {
        if (mimeType == null || mimeType.isBlank()) {
            return ExternalUrlArtifactExtractor.guessMime(fileName);
        }
        var trimmed = mimeType.trim();
        int semi = trimmed.indexOf(';');
        String base = semi >= 0 ? trimmed.substring(0, semi).trim() : trimmed;
        if (trimmed.length() > MAX_MIME_LEN || !SAFE_MIME_PATTERN.matcher(base).matches()
            || trimmed.indexOf('\r') >= 0 || trimmed.indexOf('\n') >= 0) {
            return ExternalUrlArtifactExtractor.guessMime(fileName);
        }
        return base;
    }
}
