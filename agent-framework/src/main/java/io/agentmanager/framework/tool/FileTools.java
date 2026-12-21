package io.agentmanager.framework.tool;

import java.util.Base64;
import java.util.UUID;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.agentmanager.framework.config.AgentManagerProperties;
import io.agentmanager.framework.service.SandboxRuntime;
import io.agentmanager.framework.service.SessionKeyResolver;
import io.agentmanager.framework.sandbox.opensandbox.OpenSandbox;
import io.agentmanager.framework.service.FileAssetStore;
import io.agentmanager.framework.service.WorkspaceReader;
import io.agentmanager.framework.service.storage.FileStorage;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.harness.agent.sandbox.SandboxAcquireResult;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;

/**
 * 文件产出登记工具（file-upload-download-plan §8.1）。
 *
 * <p>Agent 将处理后生成的报表/图片/文档经本工具登记到平台：字节落存储后端 +
 * file_asset 元数据行（origin=generated），随后 SSE 层合成 file_ready 帧供前端下载。
 *
 * <p>文件读取策略：
 * <ul>
 *   <li>非沙箱模式（{@link SandboxAwareFileTools} 之外的注册形态）：file_path 为
 *       工作区相对路径，从 KV（agent_fs）读取，兼容 file_content_base64 显式传入</li>
 *   <li>沙箱模式：{@link SandboxAwareFileTools} 覆写 presentFile，
 *       仅经 execd files API 从当前沙箱工作区直读（file_path 相对路径）。
 *       不提供 file_content_base64 回退——大文件 base64 需 LLM 在 tool call 参数里
 *       复述全文，超输出上限即截断，工具报错后 file_ready 静默丢失</li>
 * </ul>
 */
public class FileTools implements io.agentmanager.framework.tool.CustomTool {

    private static final Logger log = LoggerFactory.getLogger(FileTools.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_PRESENT_FILES_BATCH = 20;

    private final FileAssetStore fileAssetStore;
    private final FileStorage fileStorage;
    private final AgentManagerProperties props;
    private final SandboxRuntime sandboxRuntime;
    private final WorkspaceReader workspaceReader;
    /** 业务规范键解析（issue #52）：沙箱归属校验须与 SandboxUserKeyMiddleware 同源反查真实用户 */
    private final SessionKeyResolver sessionKeyResolver;

    public FileTools(FileAssetStore fileAssetStore,
                     FileStorage fileStorage,
                     AgentManagerProperties props,
                     SandboxRuntime sandboxRuntime,
                     WorkspaceReader workspaceReader) {
        this(fileAssetStore, fileStorage, props, sandboxRuntime, workspaceReader, null);
    }

    public FileTools(FileAssetStore fileAssetStore,
                     FileStorage fileStorage,
                     AgentManagerProperties props,
                     SandboxRuntime sandboxRuntime,
                     WorkspaceReader workspaceReader,
                     SessionKeyResolver sessionKeyResolver) {
        this.fileAssetStore = fileAssetStore;
        this.fileStorage = fileStorage;
        this.props = props;
        this.sandboxRuntime = sandboxRuntime;
        this.workspaceReader = workspaceReader;
        this.sessionKeyResolver = sessionKeyResolver;
    }

    /**
     * 解析沙箱归属校验键：经 SessionKeyResolver 反查真实用户（与 SandboxUserKeyMiddleware
     * 同源，issue #52）。沙箱实例绑定的是规范用户键——若此处用 RuntimeContext 原值（Channel
     * 链路下是网关 peer=前端 sessionId），归属比对恒不等 → 沙箱直读被误拒、file_ready 丢失。
     * 反查不可用/未命中时回落原值（userId 优先，空则 sessionId，兜底 debug-user）。
     */
    private String resolveUserKey(RuntimeContext ctx) {
        if (sessionKeyResolver != null && ctx != null) {
            var real = sessionKeyResolver.realUserId(ctx);
            if (real != null && !real.isBlank()) {
                return real;
            }
        }
        if (ctx != null && ctx.getUserId() != null && !ctx.getUserId().isBlank()) {
            return ctx.getUserId();
        }
        if (ctx != null && ctx.getSessionId() != null && !ctx.getSessionId().isBlank()) {
            return ctx.getSessionId();
        }
        return "debug-user";
    }

    private String resolveSessionId(RuntimeContext ctx) {
        if (sessionKeyResolver != null && ctx != null) {
            var canonical = sessionKeyResolver.canonicalSessionId(ctx);
            if (canonical != null && !canonical.isBlank()) {
                return canonical;
            }
        }
        return null;
    }

    private static java.security.MessageDigest sha256Digest() {
        try {
            return java.security.MessageDigest.getInstance("SHA-256");
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static String sha256Hex(byte[] bytes) {
        return java.util.HexFormat.of().formatHex(sha256Digest().digest(bytes));
    }

    @Tool(
        name = "present_file",
        description = "Register a file produced in the workspace (report/image/document/zip package) to the platform "
            + "so the user can download it. MUST be called for any generated output file. "
            + "Provide file_path (workspace-relative, e.g. outputs/report.txt or /workspace/outputs/x.png); "
            + "the file content is read directly from the workspace by the platform. "
            + "Returns JSON with file_id/file_name/mime_type/size.",
        concurrencySafe = true)
    public String presentFile(
            RuntimeContext ctx,
            @ToolParam(name = "file_path", description = "Workspace path of the file to present")
                    String filePath,
            @ToolParam(name = "file_content_base64", description = "Base64-encoded file content (optional; non-sandbox only)",
                    required = false) String fileContentBase64) {
        // 1. 路径校验：必须位于工作区内（沙箱 /workspace/ 前缀；非沙箱相对路径防 ../）
        var norm = normalizeWorkspacePath(filePath);
        if (norm == null) {
            return err("invalid path: " + filePath + " (must be inside workspace)");
        }
        var userKey = resolveUserKey(ctx);
        long maxBytes = props.file().presentMaxMb() * 1024L * 1024L;
        // 2. MIME 推断（扩展名兜底）与存储 key 前置（三分支共用）。文件名经 FileNameBudget
        //    截断（issue #499，与上传侧 #425 同一真相源）：storageKey 末段 {id36}-{name} 经
        //    LocalFileStorage 原子写再拼 .{uuid8}.tmp，超预算即 File name too long；
        //    file_name 与 storageKey 段同源派生（对外交付名 = 截断名，上传侧同语义）
        var mime = guessMime(norm);
        var id = UUID.randomUUID().toString();
        var displayName = io.agentmanager.framework.util.FileNameBudget
            .truncatePreservingExtension(basename(norm));
        var storageKey = "generated/" + java.time.LocalDate.now().format(
            java.time.format.DateTimeFormatter.ofPattern("yyyyMM")) + "/" + id + "-" + displayName;
        long size;
        String contentHash;
        if (fileContentBase64 != null && !fileContentBase64.isBlank()) {
            if (sandboxRuntime.enabled()) {
                return err("file_content_base64 is not supported in sandbox mode; "
                    + "the platform reads the file directly from the sandbox workspace via file_path");
            }
            byte[] bytes;
            try {
                bytes = Base64.getDecoder().decode(fileContentBase64);
            } catch (IllegalArgumentException e) {
                return err("file_content_base64 is not valid base64");
            }
            if (bytes.length > maxBytes) {
                return err("file exceeds " + props.file().presentMaxMb() + "MB limit (" + bytes.length + " bytes)");
            }
            contentHash = sha256Hex(bytes);
            try {
                fileStorage.write(storageKey, new java.io.ByteArrayInputStream(bytes), bytes.length, mime);
            } catch (Exception e) {
                log.warn("present_file: storage write failed: {}", e.getMessage());
                return err("storage write failed: " + e.getMessage());
            }
            size = bytes.length;
        } else if (sandboxRuntime.enabled()) {
            var acquire = ctx != null ? ctx.get(SandboxAcquireResult.class) : null;
            var sandbox = acquire != null && acquire.getSandbox() instanceof OpenSandbox osb ? osb : null;
            var boundKey = sandbox != null ? sandbox.getUserKey() : null;
            if (sandbox == null || boundKey == null || boundKey.isBlank() || !boundKey.equals(userKey)) {
                return err("sandbox mode: file not readable in sandbox workspace: " + norm
                    + " (make sure the file exists under /workspace; check the path with list_files)");
            }
            long statSize = sandbox.statWorkspaceFile(norm);
            if (statSize == OpenSandbox.STAT_SYMLINK) {
                log.warn("present_file: symlink rejected ({})", norm);
                return err("sandbox mode: symbolic links are not allowed: " + norm);
            }
            if (statSize >= 0 && statSize > maxBytes) {
                log.info("present_file: stat fast-reject ({}, stat {} bytes, cap {} bytes)", norm, statSize, maxBytes);
                return err("file exceeds " + props.file().presentMaxMb() + "MB limit (stat " + statSize + " bytes)");
            }
            java.io.InputStream in;
            try {
                in = sandbox.openWorkspaceStream(norm);
            } catch (Exception e) {
                return err("sandbox mode: file not readable in sandbox workspace: " + norm
                    + " (make sure the file exists under /workspace; check the path with list_files)");
            }
            var digest = sha256Digest();
            try (var din = new java.security.DigestInputStream(in, digest)) {
                size = fileStorage.writeBounded(storageKey, din, maxBytes, mime);
            } catch (io.agentmanager.framework.service.storage.StorageOverflowException e) {
                log.info("present_file: bounded write aborted ({}): {}", norm, e.getMessage());
                return err("file exceeds " + props.file().presentMaxMb() + "MB limit ("
                    + e.actualBytes() + "+ bytes)");
            } catch (Exception e) {
                log.warn("present_file: storage write failed: {}", e.getMessage());
                return err("storage write failed: " + e.getMessage());
            }
            contentHash = java.util.HexFormat.of().formatHex(digest.digest());
        } else {
            byte[] bytes = readFromWorkspace(ctx, norm);
            if (bytes == null) {
                return err("file not readable in workspace: " + norm);
            }
            if (bytes.length > maxBytes) {
                return err("file exceeds " + props.file().presentMaxMb() + "MB limit (" + bytes.length + " bytes)");
            }
            contentHash = sha256Hex(bytes);
            try {
                fileStorage.write(storageKey, new java.io.ByteArrayInputStream(bytes), bytes.length, mime);
            } catch (Exception e) {
                log.warn("present_file: storage write failed: {}", e.getMessage());
                return err("storage write failed: " + e.getMessage());
            }
            size = bytes.length;
        }
        String sessionId = resolveSessionId(ctx);
        FileAssetStore.VersionedAsset prev = null;
        if (sessionId != null) {
            var prevOpt = fileAssetStore.findLatestGeneratedByPath(sessionId, norm);
            if (prevOpt != null && prevOpt.isPresent()) {
                prev = prevOpt.get();
                boolean sameContent = (contentHash != null && prev.contentHash() != null
                    && contentHash.equals(prev.contentHash()))
                    || (prev.contentHash() == null && prev.asset().size() == size);
                if (sameContent) {
                    try {
                        fileStorage.delete(storageKey);
                    } catch (Exception ex) {
                        log.warn("present_file: duplicate storage cleanup failed: {}", ex.getMessage());
                    }
                    var existing = prev.asset();
                    return resultJson(existing.id(), existing.fileName(), existing.mimeType(), existing.size());
                }
            }
        }
        int nextVersion = prev != null ? Math.max(1, prev.version()) + 1 : 1;
        try {
            var asset = new FileAssetStore.FileAsset(
                id, userKey, sessionId, null,
                displayName, norm, mime, size,
                props.file().storageType(), storageKey, "generated", "injected",
                java.time.LocalDateTime.now());
            if (prev != null) {
                fileAssetStore.insert(asset, contentHash, nextVersion);
                fileAssetStore.supersede(prev.asset().id(), id);
            } else {
                fileAssetStore.insert(asset, contentHash, 1);
            }
        } catch (Exception e) {
            try {
                fileStorage.delete(storageKey);
            } catch (Exception ex) {
                log.warn("present_file: rollback storage failed: {}", ex.getMessage());
            }
            return err("metadata write failed: " + e.getMessage());
        }
        log.info("present_file: registered {} ({} bytes, mime={})", norm, size, mime);
        return resultJson(id, displayName, mime, size);
    }

    /**
     * 外部交付物登记工具（与 present_file 同构的 file_ready 卡片链路，见
     * docs/design/oaf-tools-extraction-design.md）。
     *
     * <p>产物本体在外部系统（如平台 create_oaf_zip 返回的包 download_url），本工具只登记
     * file_asset（storage_type=external，storage_key=URL），不写文件存储后端；卡片实时
     * file_ready 与历史回放统一走 GET /files/{id} 的服务端代理下载（前缀白名单防 SSRF）。
     */
    @Tool(
        name = "present_url",
        description = "Register an EXTERNAL resource (an http(s) URL produced by another system, "
            + "e.g. the download_url returned by the create_oaf_zip platform tool) as a "
            + "user-downloadable deliverable card. MUST be called to deliver any externally-hosted "
            + "artifact; the card appears immediately and in session history replay. "
            + "The url must match the configured external prefix allowlist. "
            + "Returns JSON with file_id/file_name/mime_type/size.",
        concurrencySafe = true)
    public String presentUrl(
        RuntimeContext ctx,
        @ToolParam(name = "file_name", description = "Display/download file name, e.g. weather-agent.zip")
                String fileName,
        @ToolParam(name = "url", description = "External http(s) URL of the artifact (e.g. download_url from create_oaf_zip)")
                String url,
        @ToolParam(name = "mime_type", description = "MIME type (optional, default application/octet-stream)",
                required = false) String mimeType,
        @ToolParam(name = "size", description = "Artifact size in bytes if known (optional)",
                required = false) Long size) {
        var prefixes = props.file().externalUrlPrefixList();
        if (prefixes.isEmpty()) {
            return err("present_url unavailable: no external URL prefixes configured (FILE_EXTERNAL_URL_PREFIXES)");
        }
        if (url == null || url.isBlank()) {
            return err("url is required");
        }
        var u = url.trim();
        var lower = u.toLowerCase(java.util.Locale.ROOT);
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
            return err("url must be http(s): " + u);
        }
        // 前缀白名单（SSRF 收敛，issue #483）：解析+规范化后逐段裁决，拒绝穿越/编码穿越变体
        var normalized = io.agentmanager.framework.util.ExternalUrlGuard.allowlisted(u, prefixes);
        if (normalized == null) {
            return err("url not in configured external prefixes: " + u);
        }
        var registered = normalized.toString();
        var name = io.agentmanager.framework.service.ExternalUrlArtifactExtractor.sanitizeDisplayName(fileName);
        if (name == null) {
            return err("invalid file_name: " + fileName);
        }
        var userKey = resolveUserKey(ctx);
        var mime = mimeType == null || mimeType.isBlank() ? "application/octet-stream" : mimeType.trim();
        long sz = size == null ? 0L : size;
        // 幂等复用：uk_storage(storage_type, storage_key) 全局唯一，同 URL 重复交付复用既有 file_id
        //（file_ready 合成时会回写最新 reply_id/session_id，卡片关联跟随最近一次交付）
        var id = UUID.randomUUID().toString();
        try {
            fileAssetStore.insert(new FileAssetStore.FileAsset(
                id, userKey, null, null, name, name, mime, sz,
                "external", registered, "generated", "injected", java.time.LocalDateTime.now()));
        } catch (Exception e) {
            var existing = fileAssetStore.findByStorage("external", registered);
            if (existing.isPresent()) {
                id = existing.get().id();
            } else {
                return err("metadata write failed: " + e.getMessage());
            }
        }
        log.info("present_url: registered {} -> {}", name, registered);
        return resultJson(id, name, mime, sz);
    }

    @Tool(
        name = "present_files",
        description = "Register multiple files produced in the workspace at once so the user can download them. "
            + "Provide file_paths (list of workspace-relative paths, max 20). "
            + "Returns JSON with files[] and errors[].",
        concurrencySafe = true)
    public String presentFiles(
            RuntimeContext ctx,
            @ToolParam(name = "file_paths", description = "List of workspace paths to present (max 20)")
                    java.util.List<String> filePaths) {
        if (filePaths == null || filePaths.isEmpty()) {
            return err("file_paths is required");
        }
        if (filePaths.size() > MAX_PRESENT_FILES_BATCH) {
            return err("file_paths exceeds " + MAX_PRESENT_FILES_BATCH + " files limit");
        }
        var unique = new java.util.LinkedHashSet<String>();
        var errors = new java.util.ArrayList<java.util.Map<String, Object>>();
        for (var p : filePaths) {
            if (p == null || p.isBlank()) {
                continue;
            }
            var norm = normalizeWorkspacePath(p.trim());
            if (norm == null) {
                var shortPath = p.length() > 200 ? p.substring(0, 200) + "..." : p;
                var errItem = new java.util.LinkedHashMap<String, Object>();
                errItem.put("file_path", shortPath);
                errItem.put("error", "invalid path: " + shortPath + " (must be inside workspace)");
                errors.add(errItem);
            } else {
                unique.add(norm);
            }
        }
        if (unique.isEmpty() && errors.isEmpty()) {
            return err("file_paths is empty");
        }
        if (unique.size() > MAX_PRESENT_FILES_BATCH) {
            return err("file_paths exceeds " + MAX_PRESENT_FILES_BATCH + " files limit");
        }
        var files = new java.util.ArrayList<java.util.Map<String, Object>>();
        for (var p : unique) {
            var res = presentFile(ctx, p, null);
            try {
                var node = JSON.readTree(res);
                if (node != null && node.has("file_id")) {
                    var item = new java.util.LinkedHashMap<String, Object>();
                    item.put("file_id", node.get("file_id").asText());
                    item.put("file_name", node.get("file_name").asText());
                    item.put("mime_type", node.has("mime_type") ? node.get("mime_type").asText() : null);
                    item.put("size", node.has("size") ? node.get("size").asLong() : 0L);
                    files.add(item);
                } else {
                    var errItem = new java.util.LinkedHashMap<String, Object>();
                    errItem.put("file_path", p);
                    errItem.put("error", node != null && node.has("error") ? node.get("error").asText() : res);
                    errors.add(errItem);
                }
            } catch (Exception e) {
                var errItem = new java.util.LinkedHashMap<String, Object>();
                errItem.put("file_path", p);
                errItem.put("error", e.getMessage());
                errors.add(errItem);
            }
        }
        var out = new java.util.LinkedHashMap<String, Object>();
        out.put("files", files);
        if (!errors.isEmpty()) {
            out.put("errors", errors);
        }
        return toJson(out);
    }

    private static String resultJson(String id, String name, String mime, long size) {
        var m = new java.util.LinkedHashMap<String, Object>();
        m.put("file_id", id);
        m.put("file_name", name);
        m.put("mime_type", mime);
        m.put("size", size);
        return toJson(m);
    }

    private static String toJson(java.util.Map<String, Object> fields) {
        try {
            return JSON.writeValueAsString(fields);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("json serialization failed", e);
        }
    }

    /**
     * 路径规范化：拒绝 ../ 逃逸；统一返回工作区相对路径（无前导 /workspace）。
     *
     * <p>剥 /workspace/ 前缀后不得再是绝对路径（issue #424）：/workspace//etc/passwd
     * 剥前缀得 /etc/passwd，放行即绕过工作区约束——沙箱 execd files API 按绝对路径
     * 可读容器任意文件，越出禁 shell / shell HITL 策略的边界。
     */
    private String normalizeWorkspacePath(String filePath) {
        if (filePath == null || filePath.isBlank()) {
            return null;
        }
        var p = filePath.replace('\\', '/');
        if (p.startsWith("/workspace/")) {
            p = p.substring("/workspace/".length());
        } else if (p.startsWith("/")) {
            // 非 /workspace 绝对路径 → 拒绝
            return null;
        }
        if (p.isBlank() || p.startsWith("/") || p.contains("..") || p.contains("/../")) {
            return null;
        }
        return p;
    }

    /**
     * 非沙箱模式：从 KV 工作区读文件。
     *
     * <p><b>命名空间键裁决（issue #408 / #473）</b>：单一可信键——
     * SessionKeyResolver.realUserId(ctx)（session_user 反查的真实用户；chat/A2A 入口的
     * ownedBy 前置校验 + 认领语义保证反查结果恒为请求者本人）。仅当解析器缺失（直调/测试
     * 桩形态）或反查返回 null（DB fail-soft）时回退 ctx.getUserId()（入口已裁决的
     * 「头 > body > debug-user」身份）。<b>RuntimeContext 原值禁止作为候选</b>：
     * Channel 链路 ctx.userId 是网关 peer = 客户端可控的前端 sessionId（设为他人 userId
     * 即命中其命名空间），ctx.sessionId 在 A2A 链路是请求体原值——两者逐个尝试即跨用户
     * 读取通道（#473 攻击面），候选集语义本身已删除。
     *
     * <p>历史上此处的 kv_sync_key（rel_path 全局唯一、无用户维度）与 file_asset 按文件名
     * 反查会把<b>其他用户</b>的 userKey 带进候选，使任一已认证用户猜中常见路径即可读取
     * 他人文件——两条全局反查已随 #408 删除（登记与查询通道一并移除，见 V18）。
     */
    private byte[] readFromWorkspace(RuntimeContext ctx, String relPath) {
        if (ctx == null) {
            return null;
        }
        String key = null;
        if (sessionKeyResolver != null) {
            key = sessionKeyResolver.realUserId(ctx);
        }
        if (key == null || key.isBlank()) {
            key = ctx.getUserId();
        }
        if (key == null || key.isBlank()) {
            return null;
        }
        return workspaceReader.readWorkspaceFile(key, relPath);
    }

    private String guessMime(String path) {
        return io.agentmanager.framework.service.ExternalUrlArtifactExtractor.guessMime(path);
    }

    private static String basename(String path) {
        var p = path.replace('\\', '/');
        int slash = p.lastIndexOf('/');
        return slash >= 0 ? p.substring(slash + 1) : p;
    }

    private static String err(String msg) {
        return toJson(java.util.Map.of("error", msg));
    }

    /**
     * 沙箱部署专用注册形态：{@code present_file} 无 {@code file_content_base64} 参数，
     * 仅经 execd files API 从沙箱工作区直读。
     *
     * <p>为什么不复用基类方法签名：工具 JSON schema 由 {@code @ToolParam} 注解在注册期
     * 静态生成（Toolkit 反射 getDeclaredMethods），而沙箱开关注定于部署级
     * （{@code SandboxRuntime} 启动时三层裁决、进程内不变）——由
     * {@code AgentScopeConfig#fileTools} 按模式二选一注册。
     *
     * <p>移除该参数的原因：base64 回退要求 LLM 在 tool call 参数里复述文件全文
     * （1MB 文件 ≈ 1.37MB base64 文本），必然超过输出 token 上限被截断，解码失败后
     * 工具返回 error，file_ready 合成静默跳过——用户视角即「大文件生成完没有下载卡片」。
     * 沙箱直读不经 LLM，无此上限。
     */
    public static class SandboxAwareFileTools extends FileTools {

        public SandboxAwareFileTools(FileAssetStore fileAssetStore,
                                            FileStorage fileStorage,
                                            AgentManagerProperties props,
                                            SandboxRuntime sandboxRuntime,
                                            WorkspaceReader workspaceReader,
                                            SessionKeyResolver sessionKeyResolver) {
            super(fileAssetStore, fileStorage, props, sandboxRuntime, workspaceReader,
                sessionKeyResolver);
        }

        @Tool(
            name = "present_file",
            description = "Register a file produced in the sandbox workspace (report/image/document/zip package) "
                + "to the platform so the user can download it. MUST be called for any generated output file. "
                + "Provide file_path (workspace-relative, e.g. outputs/report.pptx or /workspace/outputs/x.png); "
                + "the file content is read directly from the sandbox workspace by the platform "
                + "(no content parameter needed, works for large binaries). "
                + "Returns JSON with file_id/file_name/mime_type/size.",
            concurrencySafe = true)
        public String presentFile(
                RuntimeContext ctx,
                @ToolParam(name = "file_path", description = "Workspace path of the file to present")
                        String filePath) {
            return super.presentFile(ctx, filePath, null);
        }

        @Tool(
            name = "present_files",
            description = "Register multiple files produced in the sandbox workspace at once so the user can download them. "
                + "Provide file_paths (list of workspace-relative paths, max 20). "
                + "Returns JSON with files[] and errors[].",
            concurrencySafe = true)
        public String presentFiles(
                RuntimeContext ctx,
                @ToolParam(name = "file_paths", description = "List of workspace paths to present (max 20)")
                        java.util.List<String> filePaths) {
            return super.presentFiles(ctx, filePaths);
        }

        /**
         * Toolkit.registerTool 反射只扫 getDeclaredMethods（不含继承），present_url 必须
         * 在子类重新声明，否则沙箱部署丢失该工具（与 present_file 同构的纯透传）。
         */
        @Tool(
            name = "present_url",
            description = "Register an EXTERNAL resource (an http(s) URL produced by another system, "
                + "e.g. the download_url returned by the create_oaf_zip platform tool) as a "
                + "user-downloadable deliverable card. MUST be called to deliver any externally-hosted "
                + "artifact; the card appears immediately and in session history replay. "
                + "The url must match the configured external prefix allowlist. "
                + "Returns JSON with file_id/file_name/mime_type/size.",
            concurrencySafe = true)
        public String presentUrl(
                RuntimeContext ctx,
                @ToolParam(name = "file_name", description = "Display/download file name, e.g. weather-agent.zip")
                        String fileName,
                @ToolParam(name = "url", description = "External http(s) URL of the artifact (e.g. download_url from create_oaf_zip)")
                        String url,
                @ToolParam(name = "mime_type", description = "MIME type (optional, default application/octet-stream)",
                        required = false) String mimeType,
                @ToolParam(name = "size", description = "Artifact size in bytes if known (optional)",
                        required = false) Long size) {
            // 同签名覆写：仅为让 getDeclaredMethods 能看到（注册透传，语义全在父类）
            return super.presentUrl(ctx, fileName, url, mimeType, size);
        }
    }
}