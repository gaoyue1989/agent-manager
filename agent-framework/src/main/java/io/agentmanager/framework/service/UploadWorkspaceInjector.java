package io.agentmanager.framework.service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import io.agentmanager.framework.config.AgentManagerProperties;
import io.agentmanager.framework.service.storage.FileStorage;

/**
 * 上传文件 → 工作区注入（file-upload-download-plan §6）。
 *
 * <p>非沙箱模式：文件系统根为 <code>{workspace}/.agentscope/workspace/{sessionId}/</code>
 * （SDK 按会话隔离的本地目录 + SQLite 索引，实测 write_file/read_file 落于此），
 * chat 请求处理时（sendStream 前）把上传字节写入该目录
 * <code>uploads/{唯一化文件名}</code>，并回写 file_asset.workspace_path。
 *
 * <p>沙箱模式：不在此注入（无沙箱句柄），由 OpenSandbox.doExec 首执行前
 * 经 execd files API 注入（见 §6.2 与 OpenSandbox.injectPendingUploadsIfNeeded）。
 */
@Service
public class UploadWorkspaceInjector {

    private static final Logger log = LoggerFactory.getLogger(UploadWorkspaceInjector.class);

    private final FileStorage fileStorage;
    private final FileAssetStore fileAssetStore;
    private final AgentManagerProperties props;

    public UploadWorkspaceInjector(FileStorage fileStorage,
                                   FileAssetStore fileAssetStore,
                                   AgentManagerProperties props) {
        this.fileStorage = fileStorage;
        this.fileAssetStore = fileAssetStore;
        this.props = props;
    }

    /**
     * 非沙箱模式下将文件注入会话工作区 uploads/ 目录（本地磁盘）。
     *
     * <p>路径取 {@link #assignWorkspacePaths} 预分配的 workspace_path（同一分配真相源）；
     * 状态机 injected 幂等跳过（同 fileId 重复引用不重写）。pending 行目标已在磁盘存在时
     * （agent 手写同名防覆盖），按 DB 行集 ∪ 目录现状重分配并回写——本调用先行于提示构造，
     * 改名对提示可见，不产生路径漂移。
     *
     * @param workspaceKey SDK 隔离 key（Channel 链路 = sessionId，实测文件根 {root}/{sessionId}/）
     * @return 实际工作区路径（含唯一化后缀）；文件不存在/读取失败返回 null（调用方降级）
     */
    public String injectToWorkspace(String fileId, String workspaceKey) {
        final Path root;
        try {
            root = workspaceRoot(workspaceKey);
        } catch (SecurityException e) {
            log.warn("inject: rejected workspaceKey '{}': {}", workspaceKey, e.getMessage());
            return null;
        }
        var meta = fileAssetStore.get(fileId);
        if (meta.isEmpty()) {
            log.warn("inject: file_asset {} not found", fileId);
            return null;
        }
        var asset = meta.get();
        if ("injected".equals(asset.status()) && asset.workspacePath() != null) {
            var existing = root.resolve(asset.workspacePath()).toAbsolutePath().normalize();
            if (!existing.startsWith(root)) {
                log.warn("inject: workspacePath escapes root for {}", fileId);
                return null;
            }
            if (Files.exists(existing)) {
                return asset.workspacePath();
            }
            log.warn("inject: workspace file missing for injected asset {} ({}), re-materializing",
                fileId, asset.workspacePath());
        }
        byte[] bytes;
        try (var in = fileStorage.read(asset.storageKey())) {
            bytes = in.readAllBytes();
        } catch (IOException e) {
            log.warn("inject: storage read failed for {}: {}", fileId, e.getMessage());
            return null;
        }
        var wsPath = asset.workspacePath() != null ? asset.workspacePath()
            : allocateWorkspacePath(new java.util.HashSet<>(fileAssetStore.listWorkspacePaths(workspaceKey)),
                asset.fileName());
        var target = root.resolve(wsPath).toAbsolutePath().normalize();
        if (!target.startsWith(root)) {
            log.warn("inject: target path escapes root for {}", fileId);
            return null;
        }
        if (Files.exists(target)) {
            var taken = new java.util.HashSet<>(fileAssetStore.listWorkspacePaths(workspaceKey));
            try (var stream = Files.list(root.resolve("uploads"))) {
                stream.map(p -> "uploads/" + p.getFileName().toString()).forEach(taken::add);
            } catch (IOException e) {
                log.warn("inject: uploads dir probe failed ({}), rename against DB set only", e.getMessage());
            }
            wsPath = allocateWorkspacePath(taken, asset.fileName());
            target = root.resolve(wsPath);
        }
        try {
            Files.createDirectories(target.getParent());
            Files.write(target, bytes);
            if (!wsPath.equals(asset.workspacePath())) {
                fileAssetStore.updateWorkspacePath(fileId, wsPath);
            }
            fileAssetStore.markInjected(java.util.List.of(fileId));
            log.info("inject: uploaded {} → {}", asset.fileName(), wsPath);
            return wsPath;
        } catch (Exception e) {
            log.warn("inject: workspace write failed for {}: {}", fileId, e.getMessage());
            return null;
        }
    }

    /** SDK 会话文件系统根：{workspace}/.agentscope/workspace/{sessionId} */
    java.nio.file.Path workspaceRoot(String workspaceKey) {
        if (workspaceKey == null || workspaceKey.isBlank()
                || workspaceKey.contains("/")
                || workspaceKey.contains("\\")
                || workspaceKey.contains("..")
                || workspaceKey.indexOf('\0') >= 0) {
            throw new SecurityException("Invalid workspace key");
        }
        var sanitized = io.agentmanager.framework.util.PathSafe.sanitize(workspaceKey);
        if (ConfinedRemoteFilesystemSpec.isReservedTopLevelSegment(sanitized)) {
            throw new SecurityException("Reserved workspace key");
        }
        var base = Path.of(props.resolvedWorkspaceBaseDir(), ".agentscope", "workspace")
            .toAbsolutePath().normalize();
        var resolved = base.resolve(sanitized).toAbsolutePath().normalize();
        if (resolved.getParent() == null || !resolved.getParent().equals(base)) {
            throw new SecurityException("Workspace key escapes workspace root");
        }
        if (Files.exists(resolved, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                && (Files.isSymbolicLink(resolved) || !Files.isDirectory(resolved))) {
            throw new SecurityException("Workspace root must be a directory");
        }
        return resolved;
    }



    /**
     * 唯一化工作区相对路径（uploads/{name}，同名追加 _1/_2，DeerFlow claim_unique_filename
     * 同款；上界 1000 兜底 UUID 防同名风暴死循环）。纯函数：撞名判定只看 taken 集合，
     * 调用方负责组装集合来源（file_asset 历史注入路径 / 会话目录 ls / 本批次已分配）。
     */
    public static String allocateWorkspacePath(java.util.Collection<String> taken, String fileName) {
        var base = "uploads/" + fileName;
        if (!taken.contains(base)) {
            return base;
        }
        int dot = fileName.lastIndexOf('.');
        var stem = dot > 0 ? fileName.substring(0, dot) : fileName;
        var ext = dot > 0 ? fileName.substring(dot) : "";
        for (int i = 1; i <= 1000; i++) {
            var candidate = "uploads/" + stem + "_" + i + ext;
            if (!taken.contains(candidate)) {
                return candidate;
            }
        }
        log.warn("inject: too many conflicting names for {}, using UUID fallback", fileName);
        return "uploads/" + stem + "_" + java.util.UUID.randomUUID().toString().substring(0, 8) + ext;
    }

    /**
     * 上传文件绑定 + 路径预分配（chat 请求路径、提示构造之前的 SSOT 入口，issue #345）：
     * <ol>
     *   <li>归属校验：上传记录 userKey 与当前 chat 用户不一致 → 跳过+warn（他人文件不可引用）</li>
     *   <li>bind-at-use：session_id 为 NULL 的行（上传后从未被引用）首次引用即绑定本会话；
     *       已绑定异 session → 跳过+warn（所有权=首引用会话，前端附件芯片随会话切换清空，
     *       仅 API 直传可触发）</li>
     *   <li>路径分配：workspace_path 为 NULL 的行按占用集合（同 session 的 DB 行集 +
     *       本批次已分配）唯一化分配并立即回写（分配即预留）</li>
     * </ol>
     *
     * <p>分配必须先行于提示构造：提示文本在请求时刻冻结，而沙箱注入发生在 acquire
     * （晚于提示构造）——若把撞名改名留给注入时刻，提示路径与磁盘实际路径漂移，agent
     * 按提示读文件必 file_not_found（2026-11-14 真机实测复现）。预留后注入对已分配路径
     * 原样写入（OpenSandbox.injectPendingUploads），提示路径=注入路径由 workspace_path
     * 单一真相源保证。同 session turn 由 TurnLeaseGuard 串行，并发分配天然无竞态。
     *
     * @return 本会话可注入的 fileId 列表（跳过项不出现，调用方据此注入/构造提示）
     */
    public java.util.List<String> assignWorkspacePaths(java.util.List<String> fileIds,
                                                       String userKey, String sessionId) {
        var bound = new java.util.ArrayList<String>();
        if (fileIds == null || fileIds.isEmpty()) {
            return bound;
        }
        var taken = new java.util.HashSet<>(fileAssetStore.listWorkspacePaths(sessionId));
        for (var fileId : fileIds) {
            var meta = fileAssetStore.get(fileId);
            if (meta.isEmpty()) {
                log.warn("assign: file_asset {} not found, skip", fileId);
                continue;
            }
            var asset = meta.get();
            if (userKey == null || userKey.isBlank() || !userKey.equals(asset.userKey())) {
                log.warn("assign: file {} owner {} != chat user {}, skip", fileId, asset.userKey(), userKey);
                continue;
            }
            if (asset.sessionId() != null && !asset.sessionId().equals(sessionId)) {
                log.warn("assign: file {} bound to session {} != chat session {}, skip (first-reference ownership)",
                    fileId, asset.sessionId(), sessionId);
                continue;
            }
            if (asset.sessionId() == null && !fileAssetStore.bindSession(fileId, sessionId)) {
                log.warn("assign: file {} lost bind race (bound to another session), skip", fileId);
                continue;
            }
            if (asset.workspacePath() == null) {
                var wsPath = allocateWorkspacePath(taken, asset.fileName());
                fileAssetStore.updateWorkspacePath(fileId, wsPath);
                taken.add(wsPath);
                log.info("assign: uploaded {} → {} (session {})", asset.fileName(), wsPath, sessionId);
            }
            bound.add(fileId);
        }
        return bound;
    }

    /**
     * 用户消息 metadata 中记录上传文件 id 列表的键。
     *
     * <p>发送时（ChatStreamController）写入用户 Msg.metadata，随 agent_state / 归档轨一起
     * 持久化；history 读取时据此把上传文件卡片精确挂回对应的用户消息
     * （非会话级，见 ThreadController.attachUploadedFiles）。老会话无此记录则不显示上传卡片。
     */
    public static final String METADATA_FILE_IDS = "file_ids";

    /**
     * 上传文件路径提示区块的起始标记。
     *
     * <p>append（{@link #buildContentBlocks}）与 strip（{@link #stripUploadHints}）必须用
     * 同一常量——分叉会让剥离漂移。区块由框架自动追加进用户消息 content，仅供模型读取文件，
     * 不属于用户输入；history 展示时据此剥离，提问气泡里只剩用户自己敲的内容。
     */
    public static final String UPLOAD_SECTION_MARKER = "\n\n---\n## Uploaded Files\n";

    /**
     * 剥离框架追加的上传文件路径提示区块，还原为「用户自己敲的内容」（history 展示用，
     * 不改动模型上下文）。无标记时原样返回（null/空安全）。
     */
    public static String stripUploadHints(String text) {
        if (text == null || text.isEmpty()) {
            return text == null ? "" : text;
        }
        var idx = text.indexOf(UPLOAD_SECTION_MARKER);
        // 多文本块拼接（extractContentText）会在标记前留一个换行，一并去掉再展示
        return idx >= 0 ? text.substring(0, idx).stripTrailing() : text;
    }

    /**
     * 构造用户消息 ContentBlock 列表（file-upload-download-plan §7.2）：
     * 图片（≤FILE_IMAGE_MAX_MB 且总预算内）→ ImageBlock(Base64Source) 内联；
     * 其余 → 路径提示文本。
     *
     * @return 追加块 + 路径提示块（供 ChatStreamController 拼装 Msg）
     */
    public List<io.agentscope.core.message.ContentBlock> buildContentBlocks(
            List<String> fileIds, String message, String userKey) {
        var cfg = props.file();
        var blocks = new ArrayList<io.agentscope.core.message.ContentBlock>();
        if (message != null && !message.isBlank()) {
            blocks.add(io.agentscope.core.message.TextBlock.builder().text(message).build());
        }
        long imageInlineBytes = 0;
        long maxSingle = cfg.imageMaxMb() * 1024L * 1024L;
        long totalBudget = cfg.imageInlineTotalMb() * 1024L * 1024L;
        var pathHints = new ArrayList<String>();
        if (fileIds != null) {
            for (var fileId : fileIds) {
                var meta = fileAssetStore.get(fileId);
                if (meta.isEmpty()) {
                    log.warn("buildContent: file_asset {} not found, skip", fileId);
                    continue;
                }
                var asset = meta.get();
                String mime = asset.mimeType();
                if (mime != null && mime.startsWith("image/")
                        && asset.size() <= maxSingle
                        && imageInlineBytes + asset.size() <= totalBudget) {
                    byte[] bytes = readAll(asset);
                    if (bytes != null) {
                        blocks.add(io.agentscope.core.message.ImageBlock.builder()
                            .source(io.agentscope.core.message.Base64Source.builder()
                                .mediaType(mime)
                                .data(Base64.getEncoder().encodeToString(bytes))
                                .build())
                            .build());
                        imageInlineBytes += asset.size();
                        continue;
                    }
                    // 读取失败 → 降级路径提示（不阻断消息构造）
                }
                var wsPath = asset.workspacePath() != null ? asset.workspacePath()
                    : "uploads/" + asset.fileName();
                pathHints.add(wsPath);
            }
        }
        if (!pathHints.isEmpty()) {
            blocks.add(io.agentscope.core.message.TextBlock.builder().text(
                UPLOAD_SECTION_MARKER
                    + "用户上传了文件（工作区相对路径）：\n- " + String.join("\n- ", pathHints)
                    + "\n请用 read_file / list_files 工具或沙箱脚本处理这些文件；read_file 的路径可原样使用，"
                    + "如用 shell，路径含空格、引号等特殊字符时务必用双引号包裹（裸引用含引号的路径必语法错误）。")
                .build());
        }
        return blocks;
    }

    /** 从存储后端读全部字节（失败返回 null 由调用方降级） */
    private byte[] readAll(FileAssetStore.FileAsset asset) {
        try (var in = fileStorage.read(asset.storageKey())) {
            return in.readAllBytes();
        } catch (IOException e) {
            log.warn("buildContent: storage read failed for {}: {}", asset.id(), e.getMessage());
            return null;
        }
    }
}