package io.agentmanager.framework.controller;

import java.io.IOException;
import java.io.InputStream;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import io.agentmanager.framework.config.AgentManagerProperties;
import io.agentmanager.framework.service.FileAssetStore;
import io.agentmanager.framework.service.SessionUserStore;
import io.agentmanager.framework.service.storage.FileStorage;

/**
 * 文件上传/下载端点（file-upload-download-plan §5/§9）。
 *
 * <p>POST /files/upload —— multipart 上传：校验 → 先写存储后端（原子）→ 落元数据
 * （先存储后落库，落库失败回滚存储对象，防孤儿，§5.3）。
 *
 * <p>GET /files/{fileId} —— 下载/预览：file_asset 元数据查行 + FileStorage 流式转发；
 * 无鉴权（平台无认证，UUID 不可枚举即授权，§9 已确认）。
 */
@RestController
@RequestMapping("/files")
public class FileController {

    private static final Logger log = LoggerFactory.getLogger(FileController.class);

    /** 存储 key 前缀时间格式：upload/202509/{uuid}-{sanitizedFileName} */
    private static final DateTimeFormatter KEY_MONTH = DateTimeFormatter.ofPattern("yyyyMM");
    /** fileId 格式：UUID（用于 download 端点入参校验） */
    private static final java.util.regex.Pattern FILE_ID_PATTERN =
        java.util.regex.Pattern.compile("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$",
            java.util.regex.Pattern.CASE_INSENSITIVE);

    private final FileStorage fileStorage;
    private final FileAssetStore fileAssetStore;
    private final SessionUserStore sessionUserStore;
    private final AgentManagerProperties props;

    public FileController(FileStorage fileStorage, FileAssetStore fileAssetStore,
                          SessionUserStore sessionUserStore, AgentManagerProperties props) {
        this.fileStorage = fileStorage;
        this.fileAssetStore = fileAssetStore;
        this.sessionUserStore = sessionUserStore;
        this.props = props;
    }

    /**
     * multipart 文件上传。
     *
     * @param file      单文件（v1）
     * @param userId    可选，默认 "debug-user"（与 chat 一致；沙箱注入命名空间）
     * @param sessionId 可选，上传时绑定会话（blank 归 null 交 bind-at-use；非空经归属校验，
     *                  issue #411）
     */
    @PostMapping("/upload")
    public ResponseEntity<Map<String, Object>> upload(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "userId", required = false) String userId,
            @RequestParam(value = "sessionId", required = false) String sessionId,
            @RequestHeader(value = "X-User-Id", required = false) String headerUserId) {
        var cfg = props.file();
        if (!cfg.uploadEnabled()) {
            return err(HttpStatus.FORBIDDEN, "upload_disabled", "file upload is disabled");
        }
        if (file == null || file.isEmpty()) {
            return err(HttpStatus.BAD_REQUEST, "no_file_uploaded", "file is required");
        }
        // 文件名 sanitize（basename 截断、去反斜杠、UTF-8 ≤255 字节）
        var rawName = file.getOriginalFilename();
        var fileName = sanitizeFileName(rawName);
        if (fileName == null || fileName.isBlank()) {
            return err(HttpStatus.BAD_REQUEST, "invalid_file_name", "invalid file name: " + rawName);
        }
        // MIME 白名单
        var mime = file.getContentType();
        if (mime == null || mime.isBlank() || !mimeAllowed(mime, cfg.uploadAllowedMime())) {
            return err(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "unsupported_file_type", "unsupported mime: " + mime);
        }
        // 扩展名与 MIME 交叉校验：防止攻击者伪造 Content-Type 绕过白名单
        if (!extensionConsistentWithMime(fileName, mime)) {
            return err(HttpStatus.BAD_REQUEST, "extension_mime_mismatch",
                "file extension does not match declared mime type: " + fileName + " vs " + mime);
        }
        // 大小上限
        long maxBytes = cfg.uploadMaxMb() * 1024L * 1024L;
        if (file.getSize() > maxBytes) {
            return err(HttpStatus.PAYLOAD_TOO_LARGE, "file_too_large",
                "file exceeds " + cfg.uploadMaxMb() + "MB limit");
        }
        var key = io.agentmanager.framework.service.SessionAccessGuard.normalizeRequester(
            resolveUserKey(userId, headerUserId));

        // 会话归属校验 + 归一（issue #411）：向他人会话投递文件 = 沙箱注入面越权，upload 侧
        // 必须前置拦截。① 已映射会话（session_user 有行且 owner ≠ 请求者）→ 404，对齐
        // SessionAccessGuard「不泄露会话存在性」惯例（chat 的 thread_not_found 同款语义）；
        // 无映射行放行（上传先于首聊是真实流，chat 侧 bind-at-use 认领），异 user 行由注入侧
        // listPending user_key 双条件兜底。② sessionId 归一：blank 归 null（未绑定，交
        // bind-at-use，消空串 session_id 永久孤儿）；非空经 PathSafe.sanitize 对齐 chat 的
        // finalSessionId 命名空间（消 'acme-agent:thread-1' 冒号经 chat sanitize 后永不匹配）
        String normalizedSessionId = null;
        if (sessionId != null && !sessionId.isBlank()) {
            normalizedSessionId = io.agentmanager.framework.util.PathSafe.sanitize(sessionId);
            if (!io.agentmanager.framework.service.SessionAccessGuard.ownedBy(
                    sessionUserStore, normalizedSessionId, key)) {
                log.info("[upload] reject foreign session: sessionId={}, userKey={}",
                    normalizedSessionId, key);
                return err(HttpStatus.NOT_FOUND, "session_not_found",
                    "session '" + normalizedSessionId + "' not found");
            }
        }

        // 数量上限（软限制：并发上传可能少量超发）
        int pending = fileAssetStore.countPending(key);
        if (pending >= cfg.uploadMaxPending()) {
            return err(HttpStatus.TOO_MANY_REQUESTS, "too_many_pending_files",
                "pending files exceed " + cfg.uploadMaxPending());
        }

        // 先写存储后端（原子）→ 落元数据 → 失败回滚（§5.3）
        var id = UUID.randomUUID().toString();
        var storageKey = buildStorageKey("upload", fileName);
        try {
            fileStorage.write(storageKey, file.getInputStream(), file.getSize(), mime);
        } catch (IOException e) {
            log.warn("upload storage write failed ({}): {}", fileName, e.getMessage());
            return err(HttpStatus.INTERNAL_SERVER_ERROR, "storage_write_failed", e.getMessage());
        }
        // 状态机统一（issue #345）：两种模式 upload 一律 pending——实际交付时才置 injected
        // （沙箱=acquire 注入后，非沙箱=chat 写盘后 UploadWorkspaceInjector#injectToWorkspace）。
        // 旧「非沙箱上传即 injected」在文件尚未落盘时就宣告交付，状态失真且使 pending 超期
        // 清理永远漏掉未发送的上传件
        try {
            fileAssetStore.insert(new FileAssetStore.FileAsset(
                id, key, normalizedSessionId, null, fileName, null, mime, file.getSize(),
                props.file().storageType(), storageKey, "upload", "pending",
                java.time.LocalDateTime.now()));
        } catch (Exception e) {
            // 落库失败 → best-effort 回滚存储对象（孤儿清扫兜底，P2）
            try {
                fileStorage.delete(storageKey);
            } catch (IOException ex) {
                log.warn("rollback storage object failed ({}): {}", storageKey, ex.getMessage());
            }
            return err(HttpStatus.INTERNAL_SERVER_ERROR, "metadata_write_failed", e.getMessage());
        }

        var resp = new LinkedHashMap<String, Object>();
        resp.put("file_id", id);
        resp.put("file_name", fileName);
        resp.put("mime_type", mime);
        resp.put("size", file.getSize());
        return ResponseEntity.ok(resp);
    }

    public ResponseEntity<StreamingResponseBody> download(String fileId, int inline) {
        return download(fileId, inline, null);
    }

    @GetMapping("/{fileId}")
    public ResponseEntity<StreamingResponseBody> download(
            @PathVariable String fileId,
            @RequestParam(value = "inline", required = false, defaultValue = "0") int inline,
            @RequestHeader(value = "Range", required = false) String rangeHeader) {
        var cfg = props.file();
        if (!cfg.downloadEnabled()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        // fileId 格式校验：应为 UUID（防路径注入/遍历）
        if (!FILE_ID_PATTERN.matcher(fileId).matches()) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).build();
        }
        var meta = fileAssetStore.get(fileId);
        if (meta.isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        var asset = meta.get();
        // 外部交付物（storage_type=external）：服务端代理拉取——实时 file_ready 与历史回放
        // 统一走 /files/{id} 单一 URL，前端无需感知外部地址；白名单收敛防 SSRF
        if ("external".equals(asset.storageType())) {
            return proxyExternal(asset, inline);
        }
        try {
            if (!fileStorage.exists(asset.storageKey())) {
                log.warn("download: storage object missing for file {}", fileId);
                return ResponseEntity.status(HttpStatus.BAD_GATEWAY).build();
            }
        } catch (IOException e) {
            log.warn("download: storage probe failed for {}: {}", fileId, e.getMessage());
            return ResponseEntity.status(HttpStatus.BAD_GATEWAY).build();
        }

        var headers = new HttpHeaders();
        headers.setContentType(safeParseMediaType(asset.mimeType()));
        headers.set(HttpHeaders.ACCEPT_RANGES, "bytes");
        boolean forceInline = inline == 1 && isInlinePreviewable(asset.mimeType());
        String disposition = forceInline ? "inline" : "attachment";
        headers.set(HttpHeaders.CONTENT_DISPOSITION, disposition
            + "; filename*=UTF-8''" + urlEncode(asset.fileName()));
        headers.set("X-Content-Type-Options", "nosniff");
        if (forceInline && needsCspSandbox(asset.mimeType())) {
            headers.set("Content-Security-Policy", "sandbox");
        }

        var key = asset.storageKey();
        long totalSize = asset.size();
        if (rangeHeader != null && !rangeHeader.isBlank()) {
            var outcome = evaluateSingleByteRange(rangeHeader, totalSize);
            if (outcome.status() == RangeStatus.UNSATISFIABLE) {
                var rangeErrHeaders = new HttpHeaders();
                rangeErrHeaders.set(HttpHeaders.ACCEPT_RANGES, "bytes");
                rangeErrHeaders.set(HttpHeaders.CONTENT_RANGE, "bytes */" + totalSize);
                return ResponseEntity.status(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE)
                    .headers(rangeErrHeaders).build();
            }
            if (outcome.status() == RangeStatus.VALID) {
                long start = outcome.start();
                long end = outcome.end();
                long length = end - start + 1;
                headers.setContentLength(length);
                headers.set(HttpHeaders.CONTENT_RANGE, "bytes " + start + "-" + end + "/" + totalSize);
                StreamingResponseBody rangedBody = out -> {
                    try (InputStream in = fileStorage.read(key)) {
                        in.skipNBytes(start);
                        copyBounded(in, out, length);
                    }
                };
                return ResponseEntity.status(HttpStatus.PARTIAL_CONTENT).headers(headers).body(rangedBody);
            }
        }

        headers.setContentLength(totalSize);
        StreamingResponseBody body = out -> {
            try (InputStream in = fileStorage.read(key)) {
                in.transferTo(out);
            }
        };
        return ResponseEntity.ok().headers(headers).body(body);
    }

    /**
     * 可执行/可嵌脚本文档类型（issue #224）：即使 {@code ?inline=1} 预览，也必须以
     * CSP sandbox 交付——不透明源 + 禁脚本，保留无脚本渲染能力（html/mhtml 归档件
     * 与 SVG 的预览需求）。text/html 与 mhtml 两别名为 2026-10-22 上传白名单新放行；
     * image/svg+xml 为存量同类暴露（SVG 顶层导航即执行脚本），一并纳入。
     */
    private static final int RANGE_COPY_BUFFER_BYTES = 8192;

    private static boolean needsCspSandbox(String mime) {
        if (mime == null) {
            return false;
        }
        String m = mime.toLowerCase(Locale.ROOT);
        return m.startsWith("text/html")
            || m.startsWith("text/xml")
            || m.startsWith("application/xml")
            || m.contains("+xml")
            || m.startsWith("multipart/related")
            || m.equals("application/x-mimearchive")
            || m.startsWith("image/svg");
    }

    private static boolean isInlinePreviewable(String mime) {
        if (mime == null) {
            return false;
        }
        String m = mime.toLowerCase(Locale.ROOT);
        return m.startsWith("image/")
            || m.startsWith("text/")
            || m.startsWith("application/pdf")
            || m.startsWith("application/json")
            || m.startsWith("application/xml");
    }

    enum RangeStatus { VALID, UNSATISFIABLE, IGNORE }

    record RangeOutcome(RangeStatus status, long start, long end) {}

    private static MediaType safeParseMediaType(String rawMime) {
        if (rawMime == null || rawMime.isBlank()) {
            return MediaType.APPLICATION_OCTET_STREAM;
        }
        try {
            return MediaType.parseMediaType(rawMime);
        } catch (Exception e) {
            return MediaType.APPLICATION_OCTET_STREAM;
        }
    }

    private static boolean isAsciiDigits(String s) {
        if (s == null || s.isEmpty()) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return true;
    }

    static RangeOutcome evaluateSingleByteRange(String header, long totalSize) {
        if (header == null || header.isBlank() || header.contains(",")) {
            return new RangeOutcome(RangeStatus.IGNORE, 0, 0);
        }
        var trimmed = header.trim();
        if (!trimmed.toLowerCase(Locale.ROOT).startsWith("bytes=")) {
            return new RangeOutcome(RangeStatus.IGNORE, 0, 0);
        }
        var spec = trimmed.substring("bytes=".length()).trim();
        int dash = spec.indexOf('-');
        if (dash < 0 || spec.indexOf('-', dash + 1) >= 0) {
            return new RangeOutcome(RangeStatus.IGNORE, 0, 0);
        }
        var startStr = spec.substring(0, dash).trim();
        var endStr = spec.substring(dash + 1).trim();
        if (startStr.isEmpty() && endStr.isEmpty()) {
            return new RangeOutcome(RangeStatus.IGNORE, 0, 0);
        }
        if (!startStr.isEmpty() && !isAsciiDigits(startStr)) {
            return new RangeOutcome(RangeStatus.IGNORE, 0, 0);
        }
        if (!endStr.isEmpty() && !isAsciiDigits(endStr)) {
            return new RangeOutcome(RangeStatus.IGNORE, 0, 0);
        }
        if (totalSize <= 0) {
            return new RangeOutcome(RangeStatus.UNSATISFIABLE, 0, 0);
        }
        try {
            long start;
            long end;
            if (startStr.isEmpty()) {
                long suffix = Long.parseLong(endStr);
                if (suffix <= 0) {
                    return new RangeOutcome(RangeStatus.UNSATISFIABLE, 0, 0);
                }
                start = Math.max(0L, totalSize - suffix);
                end = totalSize - 1;
            } else {
                start = Long.parseLong(startStr);
                if (start >= totalSize) {
                    return new RangeOutcome(RangeStatus.UNSATISFIABLE, 0, 0);
                }
                if (endStr.isEmpty()) {
                    end = totalSize - 1;
                } else {
                    long parsedEnd = Long.parseLong(endStr);
                    if (parsedEnd < start) {
                        return new RangeOutcome(RangeStatus.IGNORE, 0, 0);
                    }
                    end = Math.min(parsedEnd, totalSize - 1);
                }
            }
            return new RangeOutcome(RangeStatus.VALID, start, end);
        } catch (NumberFormatException e) {
            return new RangeOutcome(RangeStatus.IGNORE, 0, 0);
        }
    }

    public static long[] parseSingleByteRange(String header, long totalSize) {
        var outcome = evaluateSingleByteRange(header, totalSize);
        if (outcome.status() != RangeStatus.VALID) {
            return null;
        }
        return new long[] { outcome.start(), outcome.end() };
    }

    private static void copyBounded(InputStream in, java.io.OutputStream out, long length) throws IOException {
        long remaining = length;
        byte[] buf = new byte[RANGE_COPY_BUFFER_BYTES];
        while (remaining > 0) {
            int read = in.read(buf, 0, (int) Math.min(buf.length, remaining));
            if (read == -1) {
                throw new java.io.EOFException("unexpected EOF before range length satisfied");
            }
            out.write(buf, 0, read);
            remaining -= read;
        }
    }

    /** 外部交付物代理下载客户端（连接池共享；超时收敛防慢端点拖死容器线程；重定向禁自动跟随） */
    private static final java.net.http.HttpClient EXTERNAL_CLIENT = java.net.http.HttpClient.newBuilder()
        .connectTimeout(java.time.Duration.ofSeconds(5))
        .followRedirects(java.net.http.HttpClient.Redirect.NEVER)
        .build();

    /** 外部代理重定向逐跳上限（issue #483：每跳 Location 均重过白名单，循环收敛） */
    private static final int EXTERNAL_MAX_REDIRECTS = 5;

    /**
     * 外部交付物代理：GET storage_key 指向的 http(s) URL 并流式转发。
     * URL 来源为 present_url 工具登记（LLM 可控），必须经 FILE_EXTERNAL_URL_PREFIXES
     * 白名单裁决（解析+规范化逐段比较，ExternalUrlGuard）后才发起请求（SSRF 收敛）；
     * 重定向不自动跟随——每跳 Location resolve 后重过白名单，跳白名单外即 403、
     * 循环超上限 502；上游非 2xx 返回 502。
     */
    private ResponseEntity<StreamingResponseBody> proxyExternal(FileAssetStore.FileAsset asset, int inline) {
        var prefixes = props.file().externalUrlPrefixList();
        var current = io.agentmanager.framework.util.ExternalUrlGuard.allowlisted(io.agentmanager.framework.service.FileDeliveryService.extractExternalUrl(asset.storageKey()), prefixes);
        if (current == null) {
            log.warn("download: external url not allowlisted for file {}: {}", asset.id(), asset.storageKey());
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        java.net.http.HttpResponse<InputStream> upstream;
        for (int hops = 0; ; hops++) {
            try {
                var request = java.net.http.HttpRequest.newBuilder(current)
                    .timeout(java.time.Duration.ofSeconds(60))
                    .GET()
                    .build();
                upstream = EXTERNAL_CLIENT.send(request, java.net.http.HttpResponse.BodyHandlers.ofInputStream());
            } catch (Exception e) {
                log.warn("download: external fetch failed for file {}: {}", asset.id(), e.getMessage());
                return ResponseEntity.status(HttpStatus.BAD_GATEWAY).build();
            }
            if (upstream.statusCode() / 100 != 3) {
                break;
            }
            try (var body = upstream.body()) {
                if (hops >= EXTERNAL_MAX_REDIRECTS) {
                    log.warn("download: external redirect loop for file {}", asset.id());
                    return ResponseEntity.status(HttpStatus.BAD_GATEWAY).build();
                }
                var location = upstream.headers().firstValue("Location").orElse(null);
                if (location == null || location.isBlank()) {
                    log.warn("download: external redirect without location for file {}", asset.id());
                    return ResponseEntity.status(HttpStatus.BAD_GATEWAY).build();
                }
                var next = io.agentmanager.framework.util.ExternalUrlGuard
                    .allowlisted(current.resolve(location).toString(), prefixes);
                if (next == null) {
                    log.warn("download: external redirect escapes allowlist for file {}: {}",
                        asset.id(), location);
                    return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
                }
                current = next;
            } catch (IOException | IllegalArgumentException e) {
                log.warn("download: external redirect handling failed for file {}: {}",
                    asset.id(), e.getMessage());
                return ResponseEntity.status(HttpStatus.BAD_GATEWAY).build();
            }
        }
        if (upstream.statusCode() / 100 != 2) {
            try {
                upstream.body().close();
            } catch (IOException ignored) {
                // 关闭失败无需处理
            }
            log.warn("download: external upstream {} for file {}", upstream.statusCode(), asset.id());
            return ResponseEntity.status(HttpStatus.BAD_GATEWAY).build();
        }
        var headers = new HttpHeaders();
        var contentType = upstream.headers().firstValue("Content-Type").orElse(asset.mimeType());
        try {
            headers.setContentType(MediaType.parseMediaType(contentType));
        } catch (Exception e) {
            headers.setContentType(MediaType.APPLICATION_OCTET_STREAM);
        }
        upstream.headers().firstValue("Content-Length").map(Long::parseLong)
            .ifPresent(headers::setContentLength);
        boolean forceInline = inline == 1 && isInlinePreviewable(contentType);
        headers.set(HttpHeaders.CONTENT_DISPOSITION, (forceInline ? "inline" : "attachment")
            + "; filename*=UTF-8''" + urlEncode(asset.fileName()));
        headers.set("X-Content-Type-Options", "nosniff");
        if (forceInline && needsCspSandbox(contentType)) {
            // 与本地存储路径同款：可执行文档内联时隔离为不透明源并禁脚本（issue #224）
            headers.set("Content-Security-Policy", "sandbox");
        }
        var body = upstream.body();
        StreamingResponseBody stream = out -> {
            try (InputStream in = body) {
                in.transferTo(out);
            }
        };
        return ResponseEntity.ok().headers(headers).body(stream);
    }

    /** userId 规范化：网关 Header 优先，空值降级 "debug-user"（与 chat 一致） */
    private static String resolveUserKey(String userId, String headerUserId) {
        if (headerUserId != null && !headerUserId.isBlank()) {
            return headerUserId;
        }
        return (userId == null || userId.isBlank()) ? "debug-user" : userId;
    }

    /**
     * 文件名 sanitize（对齐 DeerFlow normalize_filename）：
     * 取 basename、去反斜杠、UTF-8 ≤255 字节、精准逆变客户端引号转义（%22 → "）。
     */
    static String sanitizeFileName(String name) {
        if (name == null || name.isBlank()) {
            return null;
        }
        var base = name.replace('\\', '/');
        int slash = base.lastIndexOf('/');
        if (slash >= 0) {
            base = base.substring(slash + 1);
        }
        // 去除控制字符与路径分隔残留
        base = base.replaceAll("[\\p{Cntrl}]", "_");
        // 精准逆变客户端转义：浏览器/curl 按 WHATWG 规范把文件名中的 " 转义为 %22
        // （Content-Disposition quoted-string 无法原样表示引号），此处还原真实名——
        // 存储/提示/UI 附件卡与用户认知一致。仅解码 %22 一种序列：其它 %XX 一律不
        // 解析（客户端本就不转义它们，原样即保真；且防 %2F 路径注入）。字面含 %22
        // 的罕见名会被还原为引号——客户端转义时两种原名已同形不可区分，取高频侧正确
        base = base.replace("%22", "\"");
        if (base.isBlank() || ".".equals(base) || "..".equals(base)) {
            return null;
        }
        return io.agentmanager.framework.util.FileNameBudget.truncatePreservingExtension(base);
    }

    /**
     * 扩展名与 MIME 一致性校验（防伪造 Content-Type 绕过白名单）。
     * 原则：扩展名必须在 MIME 类型对应的扩展名集合内，否则拒绝。
     * 对于无法映射的扩展名，仅允许 application/octet-stream（通用二进制）。
     */
    static boolean extensionConsistentWithMime(String fileName, String mime) {
        var dot = fileName.lastIndexOf('.');
        if (dot < 0 || dot == fileName.length() - 1) {
            // 无扩展名：仅允许 application/octet-stream 等通用类型
            return "application/octet-stream".equals(mime);
        }
        var ext = fileName.substring(dot + 1).toLowerCase(Locale.ROOT);
        var expected = MIME_TO_EXTENSIONS.get(mime.toLowerCase(Locale.ROOT));
        if (expected != null) {
            return expected.contains(ext);
        }
        // 未知 MIME 类型但扩展名可识别 → 拒绝（白名单已筛选，此处兜底）
        // 已知扩展名但 MIME 不在映射中 → 也拒绝（如 .exe 声明为 image/png）
        return KNOWN_DANGEROUS_EXTENSIONS.contains(ext) ? false : true;
    }

    /** MIME → 允许的扩展名集合（与白名单对齐） */
    private static final java.util.Map<String, java.util.Set<String>> MIME_TO_EXTENSIONS = java.util.Map.ofEntries(
        // image/*
        java.util.Map.entry("image/png", java.util.Set.of("png", "apng")),
        java.util.Map.entry("image/jpeg", java.util.Set.of("jpg", "jpeg", "jfif")),
        java.util.Map.entry("image/gif", java.util.Set.of("gif")),
        java.util.Map.entry("image/webp", java.util.Set.of("webp")),
        java.util.Map.entry("image/svg+xml", java.util.Set.of("svg")),
        java.util.Map.entry("image/bmp", java.util.Set.of("bmp")),
        java.util.Map.entry("image/x-icon", java.util.Set.of("ico")),
        java.util.Map.entry("image/tiff", java.util.Set.of("tif", "tiff")),
        // text/*
        java.util.Map.entry("text/plain", java.util.Set.of("txt", "md", "log", "csv", "tsv")),
        java.util.Map.entry("text/markdown", java.util.Set.of("md", "markdown")),
        java.util.Map.entry("text/csv", java.util.Set.of("csv", "tsv")),
        java.util.Map.entry("text/html", java.util.Set.of("html", "htm")),
        java.util.Map.entry("text/css", java.util.Set.of("css")),
        // MHTML 单文件网页：multipart/related 为 RFC 2557 注册类型，x-mimearchive 为浏览器惯用别名
        java.util.Map.entry("multipart/related", java.util.Set.of("mht", "mhtml")),
        java.util.Map.entry("application/x-mimearchive", java.util.Set.of("mht", "mhtml")),
        // application/*
        java.util.Map.entry("application/pdf", java.util.Set.of("pdf")),
        java.util.Map.entry("application/json", java.util.Set.of("json")),
        java.util.Map.entry("application/zip", java.util.Set.of("zip")),
        java.util.Map.entry("application/gzip", java.util.Set.of("gz", "gzip", "tgz")),
        java.util.Map.entry("application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            java.util.Set.of("docx")),
        java.util.Map.entry("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            java.util.Set.of("xlsx")),
        java.util.Map.entry("application/vnd.openxmlformats-officedocument.presentationml.presentation",
            java.util.Set.of("pptx")),
        java.util.Map.entry("application/vnd.ms-excel", java.util.Set.of("xls")),
        java.util.Map.entry("application/vnd.ms-powerpoint", java.util.Set.of("ppt")),
        // 旧版 Word：标准 MIME 是 application/msword；application/vnd.ms-word 为非标准别名，一并保留兼容
        java.util.Map.entry("application/msword", java.util.Set.of("doc")),
        java.util.Map.entry("application/vnd.ms-word", java.util.Set.of("doc")),
        java.util.Map.entry("application/xml", java.util.Set.of("xml")),
        java.util.Map.entry("application/javascript", java.util.Set.of("js", "mjs")),
        java.util.Map.entry("application/octet-stream", java.util.Set.of("bin", "dat", "pkg", "dmg"))
    );

    /** 已知危险扩展名：即使 MIME 声明为安全类型也不允许 */
    private static final java.util.Set<String> KNOWN_DANGEROUS_EXTENSIONS = java.util.Set.of(
        "exe", "bat", "cmd", "ps1", "vbs", "js", "wsf", "msi", "scr", "com",
        "dll", "sys", "reg", "inf", "hta", "cpl", "msp", "mst"
    );

    /** MIME 白名单匹配：逗号分隔，支持 * 通配（如 image/*、application/vnd.openxmlformats-officedocument.*） */
    static boolean mimeAllowed(String mime, String allowedList) {
        if (allowedList == null || allowedList.isBlank()) {
            return false;
        }
        var lower = mime.toLowerCase(Locale.ROOT);
        for (var item : allowedList.split(",")) {
            var pat = item.trim().toLowerCase(Locale.ROOT);
            if (pat.isEmpty()) {
                continue;
            }
            if (pat.endsWith("*")) {
                // 通配形态 xxx/*：前缀保留结尾斜杠（image/、...officedocument.）
                var prefix = pat.substring(0, pat.length() - 1);
                if (lower.startsWith(prefix)) {
                    return true;
                }
            } else if (pat.equals(lower)) {
                return true;
            }
        }
        return false;
    }

    /** 存储 key：{origin}/{yyyyMM}/{uuid}-{sanitizedFileName}（§4.2） */
    static String buildStorageKey(String origin, String fileName) {
        var month = java.time.LocalDate.now().format(KEY_MONTH);
        return origin + "/" + month + "/" + UUID.randomUUID() + "-" + fileName;
    }

    /** 文件名 URL 编码（RFC 5987 filename*） */
    private static String urlEncode(String name) {
        try {
            return java.net.URLEncoder.encode(name, java.nio.charset.StandardCharsets.UTF_8)
                .replace("+", "%20");
        } catch (Exception e) {
            return "file";
        }
    }

    private static ResponseEntity<Map<String, Object>> err(HttpStatus status, String code, String message) {
        var body = new LinkedHashMap<String, Object>();
        body.put("error", code);
        body.put("message", message);
        return ResponseEntity.status(status).body(body);
    }
}