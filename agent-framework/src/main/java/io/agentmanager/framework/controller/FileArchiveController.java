package io.agentmanager.framework.controller;

import java.io.IOException;
import java.io.InputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import io.agentmanager.framework.config.AgentManagerProperties;
import io.agentmanager.framework.service.FileAssetStore;
import io.agentmanager.framework.service.SessionAccessGuard;
import io.agentmanager.framework.service.SessionUserStore;
import io.agentmanager.framework.service.storage.FileStorage;
import io.agentmanager.framework.util.FileNameBudget;
import io.agentmanager.framework.util.PathSafe;

@RestController
@RequestMapping("/threads")
public class FileArchiveController {

    private static final Logger log = LoggerFactory.getLogger(FileArchiveController.class);
    private static final int MAX_ARCHIVE_FILES = 50;
    private static final long MAX_ARCHIVE_FILE_BYTES = 50L * 1024L * 1024L;
    private static final long MAX_ARCHIVE_TOTAL_BYTES = 100L * 1024L * 1024L;
    private static final int COPY_BUFFER_BYTES = 8192;
    private static final int MAX_SCOPE_LABEL_LEN = 48;
    private static final int MAX_DEDUP_ATTEMPTS = 10000;
    private static final Set<String> WINDOWS_RESERVED_NAMES = Set.of(
        "con", "prn", "aux", "nul",
        "com1", "com2", "com3", "com4", "com5", "com6", "com7", "com8", "com9",
        "lpt1", "lpt2", "lpt3", "lpt4", "lpt5", "lpt6", "lpt7", "lpt8", "lpt9"
    );

    private final FileAssetStore fileAssetStore;
    private final FileStorage fileStorage;
    private final SessionUserStore sessionUserStore;
    private final AgentManagerProperties props;

    public FileArchiveController(FileAssetStore fileAssetStore,
                                 FileStorage fileStorage,
                                 SessionUserStore sessionUserStore,
                                 AgentManagerProperties props) {
        this.fileAssetStore = fileAssetStore;
        this.fileStorage = fileStorage;
        this.sessionUserStore = sessionUserStore;
        this.props = props;
    }

    @GetMapping("/{sessionId}/files/archive")
    public ResponseEntity<StreamingResponseBody> downloadArchive(
            @PathVariable String sessionId,
            @RequestParam(value = "replyId", required = false) String replyId,
            @RequestHeader(value = "X-User-Id", required = false) String headerUserId) {
        if (props != null && props.file() != null && !props.file().downloadEnabled()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        if (sessionId == null || sessionId.isBlank()) {
            return ResponseEntity.badRequest().build();
        }
        var safeSessionId = PathSafe.sanitize(sessionId);
        if ("unknown".equals(safeSessionId) && !"unknown".equals(sessionId.trim())) {
            return ResponseEntity.badRequest().build();
        }
        if (!SessionAccessGuard.ownedBy(sessionUserStore, safeSessionId, headerUserId)) {
            return ResponseEntity.notFound().build();
        }
        List<FileAssetStore.FileAsset> assets;
        try {
            assets = (replyId != null && !replyId.isBlank())
                ? fileAssetStore.listGeneratedByReply(safeSessionId, replyId.trim())
                : fileAssetStore.listGeneratedBySession(safeSessionId);
        } catch (RuntimeException e) {
            log.warn("archive: failed to query generated assets for {}: {}", safeSessionId, e.getMessage());
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
        }
        if (assets.isEmpty()) {
            return ResponseEntity.notFound().build();
        }

        var candidates = new ArrayList<FileAssetStore.FileAsset>();
        long totalBytes = 0L;
        for (var asset : assets) {
            if ("external".equals(asset.storageType())
                    || asset.storageKey() == null || asset.storageKey().isBlank()) {
                continue;
            }
            try {
                if (!fileStorage.exists(asset.storageKey())) {
                    continue;
                }
            } catch (IOException e) {
                log.warn("archive: storage probe failed for {}: {}", asset.id(), e.getMessage());
                continue;
            }
            if (asset.size() > MAX_ARCHIVE_FILE_BYTES) {
                return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE).build();
            }
            candidates.add(asset);
            if (candidates.size() > MAX_ARCHIVE_FILES) {
                return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE).build();
            }
            totalBytes += Math.max(0L, asset.size());
            if (totalBytes > MAX_ARCHIVE_TOTAL_BYTES) {
                return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE).build();
            }
        }
        if (candidates.isEmpty()) {
            return ResponseEntity.notFound().build();
        }

        var scopeLabel = (replyId != null && !replyId.isBlank())
            ? sanitizeEntryBase(replyId.trim())
            : sanitizeEntryBase(safeSessionId);
        var zipName = "artifacts-" + scopeLabel + ".zip";
        var headers = new HttpHeaders();
        headers.setContentType(MediaType.parseMediaType("application/zip"));
        headers.set(HttpHeaders.CONTENT_DISPOSITION,
            "attachment; filename*=UTF-8''" + urlEncode(zipName));
        headers.set("X-Content-Type-Options", "nosniff");

        StreamingResponseBody body = out -> {
            var usedNames = new HashSet<String>();
            long writtenTotal = 0L;
            var buf = new byte[COPY_BUFFER_BYTES];
            var zos = new ZipOutputStream(out, StandardCharsets.UTF_8);
            for (var asset : candidates) {
                try (InputStream in = fileStorage.read(asset.storageKey())) {
                    var entryName = deduplicateName(sanitizeEntryName(asset.fileName()), usedNames);
                    zos.putNextEntry(new ZipEntry(entryName));
                    long entryWritten = 0L;
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        entryWritten += n;
                        writtenTotal += n;
                        if (entryWritten > MAX_ARCHIVE_FILE_BYTES || writtenTotal > MAX_ARCHIVE_TOTAL_BYTES) {
                            throw new IOException("archive size limit exceeded during streaming");
                        }
                        zos.write(buf, 0, n);
                    }
                    zos.closeEntry();
                }
            }
            zos.finish();
            zos.flush();
        };
        return ResponseEntity.ok().headers(headers).body(body);
    }

    static String sanitizeEntryName(String raw) {
        if (raw == null || raw.isBlank()) {
            return "file";
        }
        var p = raw.replace('\\', '/');
        int slash = p.lastIndexOf('/');
        if (slash >= 0) {
            p = p.substring(slash + 1);
        }
        p = p.replaceAll("[\\p{Cntrl}<>:\"|?*]", "_").trim();
        while (p.endsWith(".") || p.endsWith(" ")) {
            p = p.substring(0, p.length() - 1);
        }
        if (p.isBlank() || ".".equals(p) || "..".equals(p)) {
            return "file";
        }
        int dot = p.indexOf('.');
        var stem = (dot >= 0 ? p.substring(0, dot) : p).trim().toLowerCase(Locale.ROOT);
        if (WINDOWS_RESERVED_NAMES.contains(stem)) {
            p = "_" + p;
        }
        return FileNameBudget.truncatePreservingExtension(p);
    }

    private static String sanitizeEntryBase(String raw) {
        var cleaned = raw.replaceAll("[^A-Za-z0-9._-]", "_");
        if (cleaned.length() > MAX_SCOPE_LABEL_LEN) {
            cleaned = cleaned.substring(0, MAX_SCOPE_LABEL_LEN);
        }
        return cleaned.isBlank() ? "bundle" : cleaned;
    }

    static String deduplicateName(String name, Set<String> usedLower) {
        if (usedLower.add(name.toLowerCase(Locale.ROOT))) {
            return name;
        }
        int dot = name.lastIndexOf('.');
        var base = dot > 0 ? name.substring(0, dot) : name;
        var ext = dot > 0 ? name.substring(dot) : "";
        for (int i = 1; i < MAX_DEDUP_ATTEMPTS; i++) {
            var candidate = FileNameBudget.truncatePreservingExtension(base + " (" + i + ")" + ext);
            if (usedLower.add(candidate.toLowerCase(Locale.ROOT))) {
                return candidate;
            }
        }
        return FileNameBudget.truncatePreservingExtension(base + "-" + System.nanoTime() + ext);
    }

    private static String urlEncode(String name) {
        return URLEncoder.encode(name, StandardCharsets.UTF_8).replace("+", "%20");
    }
}
