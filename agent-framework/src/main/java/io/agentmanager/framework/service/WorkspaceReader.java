package io.agentmanager.framework.service;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.harness.agent.DistributedStore;
import io.agentscope.harness.agent.filesystem.remote.RemoteFilesystem;
import io.agentscope.harness.agent.filesystem.remote.store.BaseStore;

/**
 * 运行时工作区文件读写：MEMORY.md / memory/ 的 KV 读取与沙箱注入；
 * 以及用户技能（L4，{@code agents/{agent}/users/{uid}/skills}）的 KV 读写。
 *
 * KV 命名空间与 RemoteFilesystemSpec(IsolationScope.USER) 一致：
 * 直接复用框架 RemoteFilesystem(baseStore, List.of(userId))，避免手工拼接 key。
 */
public class WorkspaceReader {
    private static final Logger log = LoggerFactory.getLogger(WorkspaceReader.class);

    /** 运行时文件路径（与回写范围对称） */
    public static final String MEMORY_FILE = "MEMORY.md";
    public static final String MEMORY_DIR = "memory";

    /** 沙箱物化：单技能文件数上限（与 UserSkillService.syncFromPackage 同口径） */
    private static final int MATERIALIZE_MAX_FILES = UserSkillService.MAX_SYNC_FILES;
    /** 沙箱物化：单文件字节上限（与技能 API 同口径，超限跳过不阻塞） */
    private static final int MATERIALIZE_MAX_FILE_BYTES = UserSkillService.MAX_CONTENT_BYTES;
    /** 沙箱物化：单技能总字节上限（与技能 API 同口径，超限跳过该技能） */
    private static final long MATERIALIZE_MAX_TOTAL_BYTES = UserSkillService.MAX_SKILL_TOTAL_BYTES;

    /** 用户技能（L4）KV 布局：技能名目录 + 技能主文件（与 SDK workspace-writable 仓库一致） */
    public static final String SKILLS_DIR = "skills";
    public static final String SKILL_FILE = "SKILL.md";

    /**
     * L4 技能 revision 键（技能命名空间根下 {@code /.revision}，值为最近一次实际写入的时间毫秒）：
     * 沙箱物化门控（SANDBOX_SKILL_REVISION_GATE）的比对依据——门控每 acquire 只需 1 次 get
     * 即可判断 KV 技能集是否变化，省掉全量 list+glob+逐文件读（实测 36.5ms → 0.30ms，
     * docs/design/sandbox-skill-sync-optimization-design.md §5）。
     * 键以 {@code .} 开头属元数据段：{@link #listUserSkills} 的 isMetadataSegment 过滤、
     * glob 按 {@code /{name}/**} 匹配，都不会把它当成技能文件。
     */
    public static final String SKILL_REVISION_KEY = "/.revision";

    /**
     * 元数据目录前缀：SDK 软删归档 {@code skills/.archive}、草稿 {@code skills/_drafts}
     * 均以 {@code .}/{@code _} 开头，SDK 侧（hasMetadataAncestor）同样跳过，枚举时必须一并过滤，
     * 否则会把归档/草稿当成用户技能。
     */
    private static boolean isMetadataSegment(String segment) {
        return segment != null && !segment.isEmpty()
            && (segment.charAt(0) == '.' || segment.charAt(0) == '_');
    }

    private final BaseStore baseStore;

    /**
     * agent 名称：框架 {@code RemoteFilesystemSpec(IsolationScope.USER)} 的 KV 命名空间首段
     * （实测结构 {@code agents/{agentName}/users/{userId}/...}）。Agent 侧读写必须与其一致，
     * 否则写进裸 userId 命名空间、读时却查不到（e2e-ci-plan §11.3 D3 的第二处断裂）。
     * 未配置（单测/无 OAF 场景）时回落裸 userId 命名空间，保持旧行为可用。
     */
    private final String agentName;

    /**
     * 记忆总开关（AGENT_MEMORY_ENABLED，构造传入）：false 时 {@link #readRuntimeFiles} 返回空集
     * ——沙箱注入链路拿不到记忆文件即天然 no-op，配合回写侧门控实现"沙箱不注入/回写记忆文件"。
     */
    private final boolean memoryEnabled;

    public WorkspaceReader(DistributedStore distributedStore) {
        this(distributedStore, null);
    }

    /** 兼容构造：未显式传记忆开关时默认开启（既有测试/调用点沿用，行为不变） */
    public WorkspaceReader(DistributedStore distributedStore, String agentName) {
        this(distributedStore, agentName, true);
    }

    public WorkspaceReader(DistributedStore distributedStore, String agentName, boolean memoryEnabled) {
        this.baseStore = distributedStore.baseStore();
        this.agentName = agentName;
        this.memoryEnabled = memoryEnabled;
    }

    /** 记忆总开关：false 时运行时记忆文件不注入、不回写 */
    public boolean isMemoryEnabled() {
        return memoryEnabled;
    }

    /** KV 命名空间段：有 agentName 时与框架一致（agents/{agentName}/users/{userId}），否则裸 userId */
    private List<String> namespaceFor(String safeUserKey) {
        if (agentName == null || agentName.isBlank()) {
            return List.of(safeUserKey);
        }
        return List.of("agents", agentName, "users", safeUserKey);
    }

    /**
     * 用户技能（L4）KV 命名空间：{@code agents/{agent}/users/{uid}/skills}。
     *
     * <p>与 SDK workspace-writable 技能仓库一致（DB 实测 namespace_path 以 skills 段结尾）；
     * item_key 带前导斜杠（{@code /{name}/SKILL.md}），与 {@link RemoteFilesystem#write} 原样
     * 落 key 的行为一致——本类所有技能路径都带前导斜杠，不带则静默读不到。
     */
    private List<String> skillNamespaceFor(String safeUserKey) {
        var ns = new ArrayList<>(namespaceFor(safeUserKey));
        ns.add(SKILLS_DIR);
        return ns;
    }

    /** 技能文件在 KV 中的 key：{@code /{name}/{relPath}}（前导斜杠，去除 relPath 上多余的斜杠） */
    private static String skillFileKey(String name, String relPath) {
        var rel = relPath == null ? "" : relPath;
        while (rel.startsWith("/")) {
            rel = rel.substring(1);
        }
        return "/" + name + "/" + rel;
    }

    /**
     * 归一化 ls/glob 返回的路径：去掉前导 “/”（read/delete 需要的相对形态）
     * 与尾部 “/”（ls 的目录项形如 {@code /demo-a/}）。
     */
    private static String stripSlash(String path) {
        if (path == null) {
            return null;
        }
        var normalized = path;
        while (normalized.startsWith("/")) {
            normalized = normalized.substring(1);
        }
        while (normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return normalized;
    }

    /**
     * 从 KV 读取某用户的运行时文件（MEMORY.md + memory/*.md）。
     * 返回相对路径 → 内容字节。
     *
     * <p><b>单次命名空间枚举（first-reasoning D2）</b>：历史实现为 1 read + 1 ls + 每文件
     * 1 read（26 文件 = 27 次往返，≈24MB），其中 ls 内部已是全命名空间扫描。本实现直接走
     * 一次 {@code baseStore.search} 大页枚举（分页直到取尽，内容随行返回），客户端按
     * {@code MEMORY.md} 精确 / {@code memory/一级.md} 前缀过滤——search 的
     * {@code namespace_path LIKE 'ns%'} 前缀会把 {@code /skills} 子命名空间行一并带出，
     * 必须过滤（枚举失败仍按旧行为 warn 后返回已读部分，不阻塞注入）。
     */
    public Map<String, byte[]> readRuntimeFiles(String userId) {
        // 记忆总开关关闭：直接返回空文件集（调用方 OpenSandbox.injectRuntimeFilesIfNeeded
        // 拿空集后天然 no-op，无需改动注入侧）
        if (!memoryEnabled) {
            log.debug("Memory disabled (AGENT_MEMORY_ENABLED=false), skip reading runtime files for user {}", userId);
            return Map.of();
        }
        Map<String, byte[]> files = new LinkedHashMap<>();
        var safeUserId = io.agentmanager.framework.util.PathSafe.sanitize(userId);
        try {
            for (var item : searchRuntimeItems(safeUserId)) {
                var rel = normalizeItemKey(item.key());
                // 不做元数据段过滤：旧 ls+read 路径对 memory/.hidden.md 等隐藏键照常注入，
                // isRuntimeFileKey 的形态判定已足够（skills 前缀噪声在 key 形态上被排除）
                if (!isRuntimeFileKey(rel)) {
                    continue;
                }
                var content = contentOf(item);
                if (content != null) {
                    files.put(rel, content.getBytes(StandardCharsets.UTF_8));
                }
            }
        } catch (Exception e) {
            log.warn("Failed to read runtime files for user {}: {}", userId, e.getMessage());
        }
        return files;
    }

    /**
     * 点查单个记忆文件（first-reasoning D1 读穿回落专用）。
     *
     * <p>必须用 {@code baseStore.get} 主键点查而非 search：search 是
     * {@code namespace_path LIKE 'ns%'} 前缀扫描，会把 {@code /skills} 子命名空间整族行
     * （含内容）拖过 JDBC——读穿模式下每次记忆探针回落都走这里，扫描成本不可接受
     * （{@code OpenSandbox} 注释记载的「L4 大时 memory 命名空间扫描 ≈1.5s/call」即同源）。
     *
     * @param relPath 归一化相对路径（{@code MEMORY.md} 或 {@code memory/x.md}）
     * @return 内容；记忆关闭 / 用户未绑 / 文件不存在 / 读取异常返回 null
     */
    public String readMemoryFile(String userId, String relPath) {
        if (!memoryEnabled || userId == null || userId.isBlank()
                || relPath == null || relPath.isBlank() || !isRuntimeFileKey(relPath)) {
            return null;
        }
        var safeUserId = io.agentmanager.framework.util.PathSafe.sanitize(userId);
        var namespace = namespaceFor(safeUserId);
        // key 形态防御：框架 write 原样落 key，历史数据可能带/不带前导斜杠，两种形态都试
        for (var key : new String[]{"/" + relPath, relPath}) {
            try {
                var item = baseStore.get(namespace, key);
                var content = item == null ? null : contentOf(item);
                if (content != null) {
                    return content;
                }
            } catch (Exception e) {
                log.warn("read_memory_file: failed for user {} path {}: {}", safeUserId, relPath, e.getMessage());
                return null;
            }
        }
        return null;
    }

    /**
     * 列举某用户的运行时文件清单（first-reasoning D1 读穿 ls/glob 回落专用）。
     *
     * @return 相对路径 → 字节大小（仅 MEMORY.md 与 memory/ 一级 .md）
     */
    public Map<String, Integer> listRuntimeFiles(String userId) {
        Map<String, Integer> listing = new LinkedHashMap<>();
        if (!memoryEnabled || userId == null || userId.isBlank()) {
            return listing;
        }
        var safeUserId = io.agentmanager.framework.util.PathSafe.sanitize(userId);
        try {
            for (var item : searchRuntimeItems(safeUserId)) {
                var rel = normalizeItemKey(item.key());
                if (!isRuntimeFileKey(rel)) {
                    continue;
                }
                var content = contentOf(item);
                listing.put(rel, content == null ? 0 : content.getBytes(StandardCharsets.UTF_8).length);
            }
        } catch (Exception e) {
            log.warn("list_runtime_files: failed for user {}: {}", safeUserId, e.getMessage());
        }
        return listing;
    }

    /** 运行时命名空间全量分页枚举（search 内容随行返回；调用方自行过滤 skills 子命名空间行） */
    private List<io.agentscope.harness.agent.filesystem.remote.store.StoreItem> searchRuntimeItems(
            String safeUserId) {
        var namespace = namespaceFor(safeUserId);
        var items = new ArrayList<io.agentscope.harness.agent.filesystem.remote.store.StoreItem>();
        final int pageSize = 500;
        int offset = 0;
        while (true) {
            var page = baseStore.search(namespace, pageSize, offset);
            if (page == null || page.isEmpty()) {
                break;
            }
            items.addAll(page);
            if (page.size() < pageSize) {
                break;
            }
            offset += page.size();
        }
        return items;
    }

    /** 运行时文件键判定：{@code MEMORY.md} 精确 或 {@code memory/<leaf>.md}（一级，无子目录） */
    private static boolean isRuntimeFileKey(String rel) {
        if (rel == null || rel.isEmpty()) {
            return false;
        }
        if (MEMORY_FILE.equals(rel)) {
            return true;
        }
        return rel.startsWith(MEMORY_DIR + "/") && rel.endsWith(".md")
            && rel.indexOf('/', MEMORY_DIR.length() + 1) < 0;
    }

    /** KV key 归一化：去前导 "/"（search 返回 {@code /MEMORY.md} 形态，读侧统一相对形态） */
    private static String normalizeItemKey(String key) {
        if (key == null) {
            return "";
        }
        var normalized = key;
        while (normalized.startsWith("/")) {
            normalized = normalized.substring(1);
        }
        return normalized;
    }

    /** StoreItem 内容提取（value.content 字符串；缺失/非字符串返回 null） */
    private static String contentOf(io.agentscope.harness.agent.filesystem.remote.store.StoreItem item) {
        if (item == null || item.value() == null) {
            return null;
        }
        var content = item.value().get("content");
        return content instanceof String s ? s : null;
    }

    /** 取路径末段（{@code memory/x.md} → {@code x.md}；无斜杠原样返回） */
    private static String leafName(String path) {
        if (path == null) {
            return "";
        }
        int slash = path.lastIndexOf('/');
        return slash < 0 ? path : path.substring(slash + 1);
    }

    /**
     * 读取某用户 KV 工作区的任意文件（present_file 等工具用）。
     * 返回完整字节（≤ 单文件上限，调用方自行限制）；不存在/失败返回 null。
     */
    public byte[] readWorkspaceFile(String userKey, String relPath) {
        if (userKey == null || userKey.isBlank() || relPath == null || relPath.isBlank()) {
            return null;
        }
        try {
            var safeUserKey = io.agentmanager.framework.util.PathSafe.sanitize(userKey);
            var ctx = RuntimeContext.builder().userId(safeUserKey).build();
            var fs = new RemoteFilesystem(baseStore, namespaceFor(safeUserKey));
            var res = fs.read(ctx, relPath, 0, -1);
            if (res.isSuccess() && res.fileData() != null && res.fileData().content() != null) {
                return res.fileData().content().getBytes(StandardCharsets.UTF_8);
            }
            // 读失败时打出实际命名空间，便于定位写读 key 不一致（D3 排查沉淀）
            log.info("read_workspace_file: miss {} in namespace {} (success={}, err={})",
                relPath, namespaceFor(safeUserKey), res.isSuccess(),
                res.isSuccess() ? "-" : String.valueOf(res.error()));
            return null;
        } catch (Exception e) {
            log.warn("Failed to read workspace file {} for user {}: {}", relPath, userKey, e.getMessage());
            return null;
        }
    }

    /**
     * 将文件内容写入某用户 KV 工作区（供 write_file 同步回 KV 等场景使用）。
     *
     * <p>写入语义与 {@link RemoteFilesystem#write} 一致：文件不存在则创建，已存在则全量覆盖。
     *
     * @return true 写入成功；false 参数非法或写入失败
     */
    public boolean writeWorkspaceFile(String userKey, String relPath, String content) {
        if (userKey == null || userKey.isBlank() || relPath == null || relPath.isBlank() || content == null) {
            return false;
        }
        try {
            var safeUserKey = io.agentmanager.framework.util.PathSafe.sanitize(userKey);
            var ctx = RuntimeContext.builder().userId(safeUserKey).build();
            var fs = new RemoteFilesystem(baseStore, namespaceFor(safeUserKey));
            return writeKvFile(fs, ctx, relPath, content, "write_workspace_file", safeUserKey, false);
        } catch (Exception e) {
            log.warn("write_workspace_file: KV write failed for {} user {}: {}", relPath, userKey, e.getMessage());
            return false;
        }
    }

    /**
     * KV 文件写入公共实现（工作区文件与 L4 技能文件共用，避免危险逻辑二次拷贝）：
     * 文件不存在 → write 创建；已存在 → edit 全量替换。
     *
     * <p><b>空内容 / 内容相同必须短路</b>：SDK 的 edit 会对 old 做 countOccurrences 扫描，
     * 而 countOccurrences 在 needle 为空串时死循环（indexOf("", i) 恒返回 i，游标不前进
     * → CPU 100% 挂死，2026-09-09 e2e 实测 F5 用例即此路径）。所有 KV 写入路径都必须走这里。
     *
     * <p><b>但「KV 已有空内容 → 写入非空内容」不得短路</b>：write 对已存在 key 返回失败、
     * edit 又会踩上面的空 needle 死循环，故该分支必须 delete 后 write（版本号会重置）。
     * 曾把这一半并进短路：调用方拿到 true、KV 里却仍是空内容（静默丢写，容器换代后数据永久丢失）。
     *
     * @return true 写入成功（含“内容完全相同”的短路跳过）；false 写入失败
     */
    private boolean writeKvFile(RemoteFilesystem fs, RuntimeContext ctx, String relPath, String content,
                                String opTag, String safeUserKey, boolean skillScoped) {
        var read = fs.read(ctx, relPath, 0, -1);
        boolean success;
        if (read.isSuccess() && read.fileData() != null && read.fileData().content() != null) {
            var current = read.fileData().content();
            if (current.equals(content)) {
                log.info("{}: skip edit (content unchanged, {} chars) for user {}", opTag,
                    content.length(), safeUserKey);
                return true;
            }
            if (current.isEmpty()) {
                // KV 已有空内容且新内容非空 → delete + write（不能走 edit，空 old 会死循环）
                var delRes = fs.delete(ctx, relPath);
                if (!delRes.isSuccess()) {
                    log.warn("{}: KV delete-before-write failed for {} user {}: {}", opTag, relPath,
                        safeUserKey, delRes.error());
                    return false;
                }
                var writeRes = fs.write(ctx, relPath, content);
                success = writeRes.isSuccess();
                if (!success) {
                    log.warn("{}: KV write failed for {} user {}: {}", opTag, relPath, safeUserKey,
                        writeRes.error());
                }
            } else {
                // 文件已存在且内容不同 → edit 全量替换
                var editRes = fs.edit(ctx, relPath, current, content, false);
                success = editRes.isSuccess();
                if (!success) {
                    log.warn("{}: KV edit failed for {} user {}: {}", opTag, relPath, safeUserKey, editRes.error());
                }
            }
        } else {
            // 文件不存在 → write 创建
            var writeRes = fs.write(ctx, relPath, content);
            success = writeRes.isSuccess();
            if (!success) {
                log.warn("{}: KV write failed for {} user {}: {}", opTag, relPath, safeUserKey, writeRes.error());
            }
        }
        // 技能命名空间实际发生写入才推进 revision：工作区文件（MEMORY.md/memory/，非 skillScoped）
        // 与 revision 键自身（防自递归）都不 bump——否则记忆回写会误触发技能物化
        if (success && skillScoped && !SKILL_REVISION_KEY.equals(relPath)) {
            bumpUserSkillRevision(safeUserKey);
        }
        if (success) {
            log.info("{}: synced {} ({} chars) to KV for user {}", opTag, relPath, content.length(), safeUserKey);
        }
        return success;
    }

    /**
     * 读取 L4 技能 revision 当前值（{@link #SKILL_REVISION_KEY}）。
     *
     * @return 值；键不存在（该用户从无 L4 写入）或读取异常返回 null（门控按"未知→全量物化"处理）
     */
    public String readUserSkillRevision(String userId) {
        if (userId == null || userId.isBlank()) {
            return null;
        }
        var safeUserId = io.agentmanager.framework.util.PathSafe.sanitize(userId);
        var ctx = RuntimeContext.builder().userId(safeUserId).build();
        try {
            var fs = new RemoteFilesystem(baseStore, skillNamespaceFor(safeUserId));
            var res = fs.read(ctx, SKILL_REVISION_KEY, 0, -1);
            if (res.isSuccess() && res.fileData() != null) {
                return res.fileData().content();
            }
            return null;
        } catch (Exception e) {
            log.debug("read_user_skill_revision: failed for user {}: {}", safeUserId, e.getMessage());
            return null;
        }
    }

    /**
     * 推进 L4 技能 revision（L4 发生<b>实际写/删</b>后调用）。fail-soft：失败仅告警——
     * 漏 bump 的后果只是沙箱物化门控多跑一次全量（多付一次成本，不出正确性问题）。
     *
     * <p>单条 upsert 直写 KV：{@code fs.delete + fs.write} 会各做一次命名空间全量扫描
     * （每次删除触发的两处 bump 因此要多付 4 条 SQL 与两次全量载入），而 revision 只需值变化。
     * 值用 nanoTime——同毫秒内连续写入也要保证值变化，否则门控会把后续写入误判为"未变"。
     *
     * <p>bump 点收敛在 {@link #writeKvFile} 实际写入分支、{@link #deleteUserSkillFile}
     * 成功分支与 {@link #deleteUserSkill} 结尾（所有 L4 变更路径——管理面 PUT/DELETE/禁用/启用、
     * 包内下发、回写——都经这些漏斗，已逐一核对）。
     */
    private void bumpUserSkillRevision(String safeUserId) {
        try {
            baseStore.put(skillNamespaceFor(safeUserId), SKILL_REVISION_KEY,
                Map.of("content", String.valueOf(System.nanoTime()), "encoding", "utf-8"));
        } catch (Exception e) {
            log.warn("bump_user_skill_revision: failed for user {}: {}", safeUserId, e.getMessage());
        }
    }

    // ==================== 用户技能（L4）KV 读写 ====================
    // 布局（与 SDK workspace-writable 技能仓库一致，DB 实测）：
    //   namespace = agents/{agent}/users/{uid}/skills
    //   key       = /{技能名}/SKILL.md（前导斜杠；资源文件同规则，如 /{技能名}/scripts/a.sh）
    // 非沙箱档推理时框架合并 L2（包内 /config/skills）与 L4，同名 L4 覆盖 L2；沙箱档
    // （SANDBOX_ENABLED=true）会话读的是容器内 /workspace/skills 副本，管理面写进这里的 L4
    // 由 materializeUserSkills 在“会话开始”（每次 acquire 后）投影进容器生效——本层保证 KV 读写正确。
    // 两个元数据键（均以 . 开头，不算技能文件）承载回写仲裁：.deleted（管理面删除）与
    // .admin-override（管理面写入），sandbox 回写侧命中任一即跳过同名技能。

    /** 显式删除标记（tombstone）：技能目录下的元数据键，回写侧据此跳过同名技能 */
    private static final String DELETION_MARKER = ".deleted";

    /**
     * 管理面写入栅栏（admin override fence）：技能目录下的元数据键，管理面 PUT/下发时写入，
     * 回写侧据此跳过同名技能——否则同代容器内旧副本会在下一次 call 结束时把管理面写入改回容器版本
     * （DELETE 有 {@link #DELETION_MARKER} 防护，写入侧此前无对称防护）。
     */
    private static final String ADMIN_OVERRIDE_MARKER = ".admin-override";

    /**
     * 启停标记（disabled，键 {@code /{name}/.disabled}，值为写入时间毫秒）：管理面禁用该用户的
     * 个人技能后，技能不再对外提供（管理面合并视图排除、沙箱物化/回写跳过）。以 {@code .} 开头属
     * 元数据段，不计入技能文件；重新写入/下发（{@link #clearUserSkillDisabled}）即恢复启用。
     */
    private static final String DISABLED_MARKER = ".disabled";

    /**
     * 列出某用户 L4 技能：技能名 → 该技能下文件相对路径（含 SKILL.md，字典序）。
     *
     * <p>命名空间为空时按“无技能”处理，否则新用户会 500。仅保留含 SKILL.md 的目录
     * （与 SDK 技能判定一致），并过滤 {@code .archive}/{@code _drafts} 等元数据目录。
     *
     * <p><b>单次命名空间枚举（P1-4）</b>：历史实现为 ls + 每技能一次 glob，而 SDK 的 glob
     * 内部每次都做<b>全命名空间分页扫描</b>（含条目内容，RemoteFilesystem.searchAllItems）——
     * N 个技能即 N+1 次全量搬运（66MB/2000f 基准实测 20 技能 ≈44.5s，MySQL 流量 1.4GB）。
     * 本实现直接走一次 {@code baseStore.search} 大页枚举（分页直到取尽）后客户端按顶级
     * 段分组，与 SDK 同一数据源、同一过滤规则，成本从 O(N×全量) 降为 O(全量)。
     *
     * <p>枚举失败（search 抛异常）时抛 {@link IllegalStateException}：不得把“枚举失败”当成
     * “无技能”或“该技能只有 SKILL.md”返回，否则列表/字节数会偏小且删除会漏行。
     */
    public Map<String, List<String>> listUserSkills(String userId) {
        Map<String, List<String>> skills = new LinkedHashMap<>();
        if (userId == null || userId.isBlank()) {
            return skills;
        }
        var safeUserId = io.agentmanager.framework.util.PathSafe.sanitize(userId);
        // name → 有序文件集（枚举顺序即 KV 顺序，最终按字典序输出）
        Map<String, LinkedHashSet<String>> grouped = new LinkedHashMap<>();
        try {
            var namespace = skillNamespaceFor(safeUserId);
            final int pageSize = 500;
            int offset = 0;
            while (true) {
                List<io.agentscope.harness.agent.filesystem.remote.store.StoreItem> page =
                    baseStore.search(namespace, pageSize, offset);
                if (page == null || page.isEmpty()) {
                    break;
                }
                for (var item : page) {
                    collectSkillKey(item.key(), grouped);
                }
                if (page.size() < pageSize) {
                    break;
                }
                offset += page.size();
            }
        } catch (Exception e) {
            // 枚举失败不得降级：抛出去由调用方显式报错（列表漏文件 / 删除漏行都不可接受）
            log.warn("list_user_skills: failed for user {}: {}", safeUserId, e.getMessage());
            throw new IllegalStateException("枚举技能文件失败（KV 搜索不可信）: " + e.getMessage(), e);
        }
        for (var entry : grouped.entrySet()) {
            var files = new ArrayList<>(entry.getValue());
            Collections.sort(files);
            if (!files.contains(SKILL_FILE)) {
                continue; // 无 SKILL.md 不算技能（与 SDK 技能判定一致）
            }
            skills.put(entry.getKey(), files);
        }
        return skills;
    }

    /**
     * 把一个 KV key（{@code /{技能名}/{相对路径}}，兼容无前导斜杠）归入技能分组。
     * 过滤规则与 SDK glob 版一致：元数据段（{@code .} / {@code _} 开头，含 {@code /.revision}）
     * 不进任何技能；无相对路径的裸键（目录占位）忽略。
     */
    private static void collectSkillKey(String key, Map<String, LinkedHashSet<String>> grouped) {
        if (key == null || key.isBlank()) {
            return;
        }
        var normalized = key.startsWith("/") ? key.substring(1) : key;
        var slash = normalized.indexOf('/');
        if (slash <= 0) {
            return; // 裸键（无技能名/路径段）忽略
        }
        var name = normalized.substring(0, slash);
        var rel = normalized.substring(slash + 1);
        if (name.isBlank() || isMetadataSegment(name) || rel.isBlank() || isMetadataSegment(rel)) {
            return;
        }
        grouped.computeIfAbsent(name, k -> new LinkedHashSet<>()).add(rel);
    }

    /**
     * 列出单个 L4 技能下的文件相对路径（glob 递归）。
     *
     * <p><b>“枚举失败”与“无文件”必须区分</b>：glob 抛异常/返回失败时不得降级成“该技能只有
     * SKILL.md”——那会让列表漏文件、删除漏删 KV 行却按成功上报。此时若技能主文件确实存在，
     * 返回 <b>null</b>（调用方必须显式报错）；技能确实不存在（新建用户/空命名空间）返回空列表。
     *
     * @return 文件相对路径（字典序）；枚举不可信且技能存在时返回 null
     */
    private List<String> listSkillFiles(RemoteFilesystem fs, RuntimeContext ctx, String name) {
        var files = new ArrayList<String>();
        boolean enumerated = false;
        try {
            // glob 返回的是**完整 key**（带前导 “/” 与技能名前缀），需按前缀裁掉技能名
            var glob = fs.glob(ctx, "**/*", "/" + name);
            if (glob.isSuccess()) {
                enumerated = true;
                var prefix = name + "/";
                for (var info : glob.matches()) {
                    var rel = stripSlash(info.path());
                    if (rel == null || rel.isEmpty()) {
                        continue;
                    }
                    if (rel.startsWith(prefix)) {
                        rel = rel.substring(prefix.length());
                    }
                    if (rel.isEmpty() || isMetadataSegment(rel)) {
                        continue;
                    }
                    files.add(rel);
                }
            } else {
                log.warn("list_user_skills: glob unsuccessful for skill {}: {}", name, glob.error());
            }
        } catch (Exception e) {
            log.warn("list_user_skills: glob failed for skill {}: {}", name, e.getMessage());
        }
        if (enumerated) {
            if (!files.contains(SKILL_FILE)) {
                // glob 成功但漏了主文件（适配器口径差异）→ 直接探测补齐，不影响“枚举可信”的结论
                var read = fs.read(ctx, skillFileKey(name, SKILL_FILE), 0, -1);
                if (read.isSuccess() && read.fileData() != null && read.fileData().content() != null) {
                    files.add(SKILL_FILE);
                }
            }
            Collections.sort(files);
            return files;
        }
        // 枚举不可信 → 只探测技能主文件（read 为精确 key 查询，无回退）：
        // 存在则返回 null（枚举结果不可用于列表/删除），不存在按“无此技能”处理
        try {
            var read = fs.read(ctx, skillFileKey(name, SKILL_FILE), 0, -1);
            if (read.isSuccess() && read.fileData() != null && read.fileData().content() != null) {
                return null;
            }
            return files;
        } catch (Exception e) {
            log.warn("list_user_skills: probe {} failed for skill {}: {}", SKILL_FILE, name, e.getMessage());
            return null;
        }
    }

    /**
     * 读取 L4 技能文件内容（{@code relPath} 相对技能目录，如 SKILL.md / scripts/a.sh）。
     *
     * <p><b>“不存在”与“读失败”必须区分</b>：读失败（KV 不可用）抛 {@link IllegalStateException}，
     * 不得返回 null——否则管理面会把 DB 宕机静默报成“无此技能”（404），与写路径要求显式报错的设计不一致。
     *
     * @return 内容；文件不存在返回 null
     * @throws IllegalStateException KV 读取失败
     */
    public String readUserSkillFile(String userId, String name, String relPath) {
        if (userId == null || userId.isBlank() || name == null || name.isBlank()
                || relPath == null || relPath.isBlank()) {
            return null;
        }
        var safeUserId = io.agentmanager.framework.util.PathSafe.sanitize(userId);
        var ctx = RuntimeContext.builder().userId(safeUserId).build();
        try {
            var fs = new RemoteFilesystem(baseStore, skillNamespaceFor(safeUserId));
            var res = fs.read(ctx, skillFileKey(name, relPath), 0, -1);
            if (res.isSuccess() && res.fileData() != null && res.fileData().content() != null) {
                return res.fileData().content();
            }
            return null;
        } catch (Exception e) {
            log.warn("read_user_skill_file: failed for user {} skill {}: {}", safeUserId, name, e.getMessage());
            throw new IllegalStateException("L4 技能读取失败（KV 不可用）: " + name + "/" + relPath, e);
        }
    }

    /**
     * 写入 L4 技能文件（不存在创建 / 已存在全量覆盖），走 {@link #writeKvFile} 公共实现。
     *
     * @return true 写入成功；false 参数非法或写入失败（调用方必须向用户报错，不能静默）
     */
    public boolean writeUserSkillFile(String userId, String name, String relPath, String content) {
        if (userId == null || userId.isBlank() || name == null || name.isBlank()
                || relPath == null || relPath.isBlank() || content == null) {
            return false;
        }
        var safeUserId = io.agentmanager.framework.util.PathSafe.sanitize(userId);
        var ctx = RuntimeContext.builder().userId(safeUserId).build();
        try {
            var fs = new RemoteFilesystem(baseStore, skillNamespaceFor(safeUserId));
            return writeKvFile(fs, ctx, skillFileKey(name, relPath), content,
                "write_user_skill_file", safeUserId, true);
        } catch (Exception e) {
            log.warn("write_user_skill_file: failed for user {} skill {}: {}", safeUserId, name, e.getMessage());
            return false;
        }
    }

    /**
     * 读取 L4 技能文件版本号（BaseStore 每次写入自增；{@link RemoteFilesystem} 不返回 version）。
     *
     * @return 版本号；不存在返回 0
     */
    public long userSkillFileVersion(String userId, String name, String relPath) {
        if (userId == null || userId.isBlank() || name == null || name.isBlank()
                || relPath == null || relPath.isBlank()) {
            return 0L;
        }
        var safeUserId = io.agentmanager.framework.util.PathSafe.sanitize(userId);
        try {
            var item = baseStore.get(skillNamespaceFor(safeUserId), skillFileKey(name, relPath));
            return item != null ? item.version() : 0L;
        } catch (Exception e) {
            log.warn("user_skill_file_version: failed for user {} skill {}: {}", safeUserId, name, e.getMessage());
            return 0L;
        }
    }

    /** 判断某用户是否存在 L4 版本的技能主文件 */
    public boolean hasUserSkill(String userId, String name) {
        return readUserSkillFile(userId, name, SKILL_FILE) != null;
    }

    /**
     * 删除某用户 L4 技能的全部文件，成功后写入显式删除标记（{@code /{name}/.deleted}），
     * 供沙箱回写侧识别“用户已删除该技能”；同时清除管理面写入栅栏
     * （{@code /{name}/.admin-override}）——删除后由删除标记接管防护，残留栅栏会让人误以为
     * 管理面内容仍在保护期内。
     *
     * <p><b>点删而非逐文件 fs.delete</b>：{@link RemoteFilesystem#delete} 每次都会把整个技能
     * 命名空间（100 条/页）载入，再删命中 key。文件多时逐文件调用是 O(文件数 × 命名空间大小)
     * 的 SQL 与网络开销（线上 37 文件 5~8s），故枚举一次后直接按 key 点删，结尾统一 bump 一次
     * revision；删除标记在点删清单之外（{@link #listSkillFiles} 已过滤元数据段），不会被误删。
     *
     * @return 删除的文件数（不含删除标记）；失败返回 -1（-1 与 0 必须区分：0 = 无覆盖，-1 = 删除失败）
     */
    public int deleteUserSkill(String userId, String name) {
        if (userId == null || userId.isBlank() || name == null || name.isBlank()) {
            return -1;
        }
        var safeUserId = io.agentmanager.framework.util.PathSafe.sanitize(userId);
        var ctx = RuntimeContext.builder().userId(safeUserId).build();
        var namespace = skillNamespaceFor(safeUserId);
        try {
            var fs = new RemoteFilesystem(baseStore, namespace);
            var files = listSkillFiles(fs, ctx, name);
            if (files == null) {
                log.warn("delete_user_skill: 文件枚举失败，拒绝按“已全部删除”上报（user {} skill {}）",
                    safeUserId, name);
                return -1;
            }
            // 先写删除标记：回写侧据此刻跳过同名技能，避免“同代容器内副本把刚删除的覆盖写回（复活）”。
            // 中途失败时 KV 里仍是旧内容（重试删除即可），但回写不会把它覆盖成容器内的版本。
            if (!markUserSkillDeleted(userId, name)) {
                log.warn("delete_user_skill: 写删除标记失败（user {} skill {}）", safeUserId, name);
                return -1;
            }
            // 栅栏随删除一并清除（删除标记已接管防护）：清除失败只告警——回写仍被删除标记拦住，
            // 不会复活；残留栅栏只影响可见性提示，不值得把已完成的删除报成失败
            deleteUserSkillMarker(namespace, name, ADMIN_OVERRIDE_MARKER, safeUserId,
                "清除管理面写入栅栏失败，删除标记仍生效");
            // 启停标记同样随删除清理（删除后技能已不存在，残留 disabled 无意义）
            deleteUserSkillMarker(namespace, name, DISABLED_MARKER, safeUserId, "清除启停标记失败");
            int deleted = 0;
            for (var rel : files) {
                try {
                    baseStore.delete(namespace, skillFileKey(name, rel));
                } catch (Exception e) {
                    log.warn("delete_user_skill: delete {} failed for user {} skill {}: {}",
                        rel, safeUserId, name, e.getMessage());
                    return -1;
                }
                deleted++;
            }
            bumpUserSkillRevision(safeUserId);
            log.info("delete_user_skill: removed {} file(s) of skill {} for user {} (tombstone written)",
                deleted, name, safeUserId);
            return deleted;
        } catch (Exception e) {
            log.warn("delete_user_skill: failed for user {} skill {}: {}", safeUserId, name, e.getMessage());
            return -1;
        }
    }

    /** 删除技能目录下的元数据标记（不存在即 no-op）；失败只告警，不影响已完成的文件删除 */
    private void deleteUserSkillMarker(List<String> namespace, String name, String marker,
                                       String safeUserId, String failureReason) {
        try {
            baseStore.delete(namespace, skillFileKey(name, marker));
        } catch (Exception e) {
            log.warn("delete_user_skill: {}（user {} skill {}）: {}", failureReason, safeUserId, name, e.getMessage());
        }
    }

    /**
     * 删除 L4 技能下的单个文件（下发差集清理 / 回滚用）。
     *
     * @return true 删除成功；false 参数非法或删除失败（调用方必须显式报错）
     */
    public boolean deleteUserSkillFile(String userId, String name, String relPath) {
        if (userId == null || userId.isBlank() || name == null || name.isBlank()
                || relPath == null || relPath.isBlank()) {
            return false;
        }
        var safeUserId = io.agentmanager.framework.util.PathSafe.sanitize(userId);
        var ctx = RuntimeContext.builder().userId(safeUserId).build();
        try {
            var fs = new RemoteFilesystem(baseStore, skillNamespaceFor(safeUserId));
            var res = fs.delete(ctx, skillFileKey(name, relPath));
            if (!res.isSuccess()) {
                log.warn("delete_user_skill_file: {} failed for user {} skill {}: {}",
                    relPath, safeUserId, name, res.error());
                return false;
            }
            // L4 实际发生删除：推进 revision（漏 bump 的后果只是物化门控多跑一次全量）
            bumpUserSkillRevision(safeUserId);
            return true;
        } catch (Exception e) {
            log.warn("delete_user_skill_file: failed for user {} skill {} {}: {}",
                safeUserId, name, relPath, e.getMessage());
            return false;
        }
    }

    /**
     * 写显式删除标记（tombstone，键 {@code /{name}/.deleted}，值为写入时间毫秒）：管理面删除个人覆盖后，
     * 沙箱回写（syncBack）据此刻跳过同名技能，否则同代容器内副本会在下次 call 结束时把覆盖写回 KV
     * （表现：删除接口成功、紧接着 GET 也为包内基线，用户再发一条消息后覆盖“复活”）。
     *
     * <p>键以 {@code .} 开头属元数据段，不会被 {@link #listUserSkills} 当成技能文件。
     *
     * @return true 写入成功；false 参数非法或写入失败（调用方必须显式报错）
     */
    public boolean markUserSkillDeleted(String userId, String name) {
        return writeUserSkillFile(userId, name, DELETION_MARKER, String.valueOf(System.currentTimeMillis()));
    }

    /** 该用户该技能是否带显式删除标记（沙箱回写侧据此跳过写回） */
    public boolean isUserSkillDeleted(String userId, String name) {
        return readUserSkillFile(userId, name, DELETION_MARKER) != null;
    }

    /**
     * 写管理面写入栅栏（键 {@code /{name}/.admin-override}，值为写入时间毫秒）：管理面 PUT/下发
     * 覆盖该技能后，沙箱回写（syncBack）据此跳过同名技能——同代容器内 {@code /workspace/skills}
     * 的副本比管理面写入旧，照旧回写会把管理面内容改回容器版本（DELETE 侧有删除标记防护，
     * 这是与其对称的写侧仲裁）。
     *
     * <p>键以 {@code .} 开头属元数据段，不会被 {@link #listUserSkills} 当成技能文件，
     * 也不会被 {@link #deleteUserSkill} 的逐文件删除命中（清理由删除流程显式做）。
     *
     * @return true 写入成功；false 参数非法或写入失败（调用方必须显式报错）
     */
    public boolean markUserSkillAdminOverride(String userId, String name) {
        return writeUserSkillFile(userId, name, ADMIN_OVERRIDE_MARKER,
            String.valueOf(System.currentTimeMillis()));
    }

    /** 该用户该技能是否带管理面写入栅栏（沙箱回写侧据此跳过写回，保留管理面内容） */
    public boolean isUserSkillAdminOverride(String userId, String name) {
        return readUserSkillFile(userId, name, ADMIN_OVERRIDE_MARKER) != null;
    }

    /**
     * 清除管理面写入栅栏（管理面删除该技能时调用：删除后由删除标记接管防护，栅栏不再有意义）。
     *
     * @return true 已清除或本无栅栏；false 清除失败（调用方必须显式报错）
     */
    public boolean clearUserSkillAdminOverride(String userId, String name) {
        if (userId == null || userId.isBlank() || name == null || name.isBlank()) {
            return false;
        }
        if (!isUserSkillAdminOverride(userId, name)) {
            return true; // 无栅栏，无需清除
        }
        return deleteUserSkillFile(userId, name, ADMIN_OVERRIDE_MARKER);
    }

    /**
     * 写启停标记（键 {@code /{name}/.disabled}，值为写入时间毫秒）：管理面禁用该用户的个人技能。
     * 键以 {@code .} 开头属元数据段，不会被 {@link #listUserSkills} 当成技能文件。
     *
     * @return true 写入成功；false 参数非法或写入失败（调用方必须显式报错）
     */
    public boolean markUserSkillDisabled(String userId, String name) {
        return writeUserSkillFile(userId, name, DISABLED_MARKER, String.valueOf(System.currentTimeMillis()));
    }

    /** 该用户该技能是否被管理面禁用 */
    public boolean isUserSkillDisabled(String userId, String name) {
        return readUserSkillFile(userId, name, DISABLED_MARKER) != null;
    }

    /**
     * 清除启停标记（管理面启用 / 重新写入 / 下发该技能时调用）。
     *
     * @return true 已清除或本无标记；false 清除失败（调用方必须显式报错）
     */
    public boolean clearUserSkillDisabled(String userId, String name) {
        if (userId == null || userId.isBlank() || name == null || name.isBlank()) {
            return false;
        }
        if (!isUserSkillDisabled(userId, name)) {
            return true; // 无标记，无需清除
        }
        return deleteUserSkillFile(userId, name, DISABLED_MARKER);
    }

    /** 管理面删除标记视图项：技能名 + 标记写入时间（毫秒；值不可解析为 0） */
    public record Tombstone(String name, long deletedAt) {}

    /**
     * 枚举某用户带删除标记（tombstone）的技能：删除后该技能不再出现在 {@link #listUserSkills}
     * （目录里只剩元数据键），若不单独暴露，运维看不到「已删除、但标记仍在」的状态——该用户
     * 在同代容器内用 skill_manage 重建同名技能会被回写侧一直跳过（不落库）。
     *
     * <p>枚举方式与 {@link #listUserSkills} 一致（ls 顶层目录 + 精确 key 读标记）；
     * 标记读失败（KV 不可用）抛 {@link IllegalStateException}，不降级成「无标记」——
     * 否则调用方会把「有标记」显示成「无标记」，与读路径的显式报错口径一致。
     */
    public List<Tombstone> listUserSkillTombstones(String userId) {
        var result = new ArrayList<Tombstone>();
        if (userId == null || userId.isBlank()) {
            return result;
        }
        var safeUserId = io.agentmanager.framework.util.PathSafe.sanitize(userId);
        var ctx = RuntimeContext.builder().userId(safeUserId).build();
        var fs = new RemoteFilesystem(baseStore, skillNamespaceFor(safeUserId));
        List<io.agentscope.harness.agent.filesystem.model.FileInfo> entries;
        try {
            var ls = fs.ls(ctx, "/");
            if (!ls.isSuccess()) {
                return result; // 空命名空间（该用户从无 L4）按「无标记」处理，与 listUserSkills 同口径
            }
            entries = ls.entries();
        } catch (Exception e) {
            log.warn("list_user_skill_tombstones: failed for user {}: {}", safeUserId, e.getMessage());
            return result;
        }
        for (var info : entries) {
            var name = stripSlash(info.path());
            if (name == null || name.isBlank() || name.contains("/") || isMetadataSegment(name)) {
                continue;
            }
            var marker = readUserSkillFile(userId, name, DELETION_MARKER);
            if (marker != null) {
                result.add(new Tombstone(name, parseMarkerTime(marker)));
            }
        }
        return result;
    }

    /** 标记值解析为毫秒时间戳；不可解析（旧格式/异常写入）返回 0，不抛异常（时间只服务可见性） */
    private static long parseMarkerTime(String value) {
        if (value == null || value.isBlank()) {
            return 0L;
        }
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    /**
     * 清除显式删除标记（用户在管理面重新创建该技能时调用）。
     *
     * @return true 已清除或本无标记；false 清除失败（调用方必须显式报错）
     */
    public boolean clearUserSkillDeletion(String userId, String name) {
        if (userId == null || userId.isBlank() || name == null || name.isBlank()) {
            return false;
        }
        if (!isUserSkillDeleted(userId, name)) {
            return true; // 无标记，无需清除
        }
        return deleteUserSkillFile(userId, name, DELETION_MARKER);
    }

    /**
     * 将运行时文件注入沙箱 /workspace（SDK 文件 API）。
     * 静态模板（AGENTS.md/skills/ 等）由框架投影注入，不在此处理。
     */
    /**
     * 沙箱档「会话开始物化 L4」：把该用户的 L4 技能（含资源文件）写入容器
     * {@code /workspace/skills/{name}/{相对路径}}，使<b>管理面写入/从包内下发</b>在会话内可见。
     *
     * <p>背景：沙箱档会话读的是容器内副本，管理面只写 agent_fs KV（不回注容器）。本方法在每次
     * acquire（create/resume）后、agent 执行前调用，把 KV 的 L4 以<b>覆盖写</b>方式投影进容器。
     *
     * <p>KV 为权威：带 {@code .admin-override} 栅栏的技能照写（栅栏语义即“管理面内容优先”），
     * 带 {@code .deleted} 栅栏（管理面已删除）的技能跳过。只写不删——容器内 L2 投影或历史文件
     * 不动（避免误删包内基线；删除语义仍归管理面 + 容器换代）。
     *
     * @return 实际物化的技能数
     */
    public int materializeUserSkills(com.alibaba.opensandbox.sandbox.Sandbox osbSandbox, String userId) {
        return materializeUserSkills(osbSandbox, userId, null);
    }

    /**
     * 沙箱档「会话开始物化 L4」——合并单批写形态（first-reasoning D3）：
     * 全部技能合并为<b>一次</b> {@code files().write(entries)}（N 技能 N 次 execd 往返 → 1 次），
     * 合并失败回落逐技能写（保持旧行为的失败粒度：单技能失败不影响其余技能）。
     *
     * @param contentSink 写入成功后的内容回填（容器绝对路径 → 内容），供探针直供缓存使用；
     *                    可为 null（2 参版语义）。仅在对应 entries 真正写入成功后回调
     * @return 实际物化的技能数
     */
    public int materializeUserSkills(com.alibaba.opensandbox.sandbox.Sandbox osbSandbox, String userId,
                                     java.util.function.BiConsumer<String, String> contentSink) {
        if (osbSandbox == null || userId == null || userId.isBlank()) {
            return 0;
        }
        Map<String, SkillBundle> bundles;
        try {
            bundles = readUserSkillBundle(userId);
        } catch (Exception e) {
            // 列举失败不阻塞会话：容器内保留上一代副本或 L2 基线
            log.warn("materialize_user_skills: list failed for user {}: {}", userId, e.getMessage());
            return 0;
        }
        if (bundles.isEmpty()) {
            return 0;
        }
        // 技能名排序保证 entries 顺序稳定（KV 枚举顺序不承诺字典序）
        var names = bundles.keySet().stream().sorted().toList();
        var entriesBySkill = new LinkedHashMap<String,
            List<com.alibaba.opensandbox.sandbox.domain.models.execd.filesystem.WriteEntry>>();
        for (var name : names) {
            var bundle = bundles.get(name);
            if (name == null || name.isBlank() || bundle == null || bundle.files().isEmpty()) {
                continue;
            }
            // SKILL.md 门控（与 listUserSkills/SDK 技能判定一致）：无主文件的目录不算技能，
            // 纯资源目录不得物化进容器（对齐旧「枚举后逐技能物化」路径的过滤语义）
            if (!bundle.files().containsKey(SKILL_FILE)) {
                continue;
            }
            if (!UserSkillService.isValidSkillName(name)) {
                continue;
            }
            if (bundle.deleted()) {
                // 管理面已删除：不物化（容器内旧副本的清除留给容器换代，见设计文档 §6.2.4）
                log.debug("materialize_user_skills: {} has tombstone, skip", name);
                continue;
            }
            if (bundle.disabled()) {
                // 管理面已禁用：不物化进容器（技能对该用户整体不可用）
                log.debug("materialize_user_skills: {} disabled, skip", name);
                continue;
            }
            if (bundle.files().size() > MATERIALIZE_MAX_FILES) {
                log.warn("materialize_user_skills: {} 文件数 {} 超过上限 {}，跳过", name,
                    bundle.files().size(), MATERIALIZE_MAX_FILES);
                continue;
            }
            var entries = new ArrayList<com.alibaba.opensandbox.sandbox.domain.models.execd.filesystem.WriteEntry>();
            long totalBytes = 0;
            boolean tooLarge = false;
            for (var file : bundle.files().entrySet()) {
                var relPath = file.getKey();
                var content = file.getValue();
                if (relPath == null || relPath.isBlank() || content == null) {
                    continue;
                }
                var fileBytes = content.getBytes(StandardCharsets.UTF_8).length;
                if (fileBytes > MATERIALIZE_MAX_FILE_BYTES) {
                    log.warn("materialize_user_skills: {}/{} 超过 {} 字节上限，跳过", name, relPath,
                        MATERIALIZE_MAX_FILE_BYTES);
                    continue;
                }
                if (totalBytes + fileBytes > MATERIALIZE_MAX_TOTAL_BYTES) {
                    log.warn("materialize_user_skills: {} 总大小超过 {} 字节上限，跳过该技能", name,
                        MATERIALIZE_MAX_TOTAL_BYTES);
                    tooLarge = true;
                    break;
                }
                totalBytes += fileBytes;
                entries.add(com.alibaba.opensandbox.sandbox.domain.models.execd.filesystem.WriteEntry.builder()
                    .path("/workspace/" + SKILLS_DIR + "/" + name + "/" + relPath)
                    .data(content)
                    .mode(644)
                    .build());
            }
            if (tooLarge || entries.isEmpty()) {
                continue;
            }
            entriesBySkill.put(name, entries);
        }
        if (entriesBySkill.isEmpty()) {
            return 0;
        }
        var allEntries = new ArrayList<com.alibaba.opensandbox.sandbox.domain.models.execd.filesystem.WriteEntry>();
        entriesBySkill.values().forEach(allEntries::addAll);
        try {
            osbSandbox.files().write(allEntries);
            reportMaterialized(contentSink, allEntries);
            log.info("materialize_user_skills: {} ({} files, 1 batch write) materialized for user {}",
                entriesBySkill.keySet(), allEntries.size(), userId);
            return entriesBySkill.size();
        } catch (Exception e) {
            // 合并写失败回落逐技能写（失败粒度对齐旧行为；典型诱因：execd 单请求超限）
            log.warn("materialize_user_skills: batch write failed ({} files), falling back per skill: {}",
                allEntries.size(), e.getMessage());
        }
        int materialized = 0;
        for (var skillEntries : entriesBySkill.entrySet()) {
            try {
                osbSandbox.files().write(skillEntries.getValue());
                reportMaterialized(contentSink, skillEntries.getValue());
                materialized++;
            } catch (Exception e) {
                log.warn("materialize_user_skills: write {}/{} failed: {}",
                    userId, skillEntries.getKey(), e.getMessage());
            }
        }
        return materialized;
    }

    /** 物化写成功后的内容回填（探针直供缓存；sink 为 null 时 no-op） */
    private static void reportMaterialized(java.util.function.BiConsumer<String, String> contentSink,
                                           List<com.alibaba.opensandbox.sandbox.domain.models.execd.filesystem.WriteEntry> entries) {
        if (contentSink == null) {
            return;
        }
        for (var entry : entries) {
            if (entry.getPath() != null && entry.getData() instanceof String s) {
                contentSink.accept(entry.getPath(), s);
            }
        }
    }

    /**
     * 单次枚举读取某用户全部 L4 技能束：技能文件内容 + {@code .deleted}/​{@code .disabled} 栅栏
     * （first-reasoning D3）。历史路径为「1 次枚举 + 每技能 2 次栅栏 get + 每文件 1 次 read」
     * （4 技能/46 文件 = 55 次跨网往返），本实现一次 {@code baseStore.search} 全拿。
     *
     * <p><b>栅栏键不能走 {@code collectSkillKey} 的 {@code isMetadataSegment} 过滤</b>：
     * {@code .deleted}/{@code .disabled} 以 {@code .} 开头恰是被滤掉的元数据段，必须按
     * 「rel 段精确等于栅栏名」单独归类；其余 {@code .}/{@code _} 段（{@code .admin-override}、
     * {@code /.revision} 等）照常过滤。
     *
     * <p>枚举失败（search 抛异常）抛 {@link IllegalStateException}：与 {@link #listUserSkills}
     * 同口径，不得把「枚举失败」当成「无技能」（栅栏漏读会把已删技能重新物化进容器）。
     */
    public Map<String, SkillBundle> readUserSkillBundle(String userId) {
        Map<String, SkillBundle> bundles = new LinkedHashMap<>();
        if (userId == null || userId.isBlank()) {
            return bundles;
        }
        var safeUserId = io.agentmanager.framework.util.PathSafe.sanitize(userId);
        try {
            var namespace = skillNamespaceFor(safeUserId);
            final int pageSize = 500;
            int offset = 0;
            while (true) {
                List<io.agentscope.harness.agent.filesystem.remote.store.StoreItem> page =
                    baseStore.search(namespace, pageSize, offset);
                if (page == null || page.isEmpty()) {
                    break;
                }
                for (var item : page) {
                    collectSkillBundleKey(item, bundles);
                }
                if (page.size() < pageSize) {
                    break;
                }
                offset += page.size();
            }
        } catch (Exception e) {
            log.warn("read_user_skill_bundle: failed for user {}: {}", safeUserId, e.getMessage());
            throw new IllegalStateException("枚举技能束失败（KV 搜索不可信）: " + e.getMessage(), e);
        }
        // 技能文件按相对路径字典序（KV 枚举顺序不承诺排序，entries 顺序需稳定）
        bundles.values().forEach(b -> {
            var sorted = new java.util.TreeMap<>(b.files());
            b.files().clear();
            b.files().putAll(sorted);
        });
        return bundles;
    }

    /** 把一个 KV 行归入技能束（文件内容 / {@code .deleted} / {@code .disabled}），规则见 {@link #readUserSkillBundle} */
    private static void collectSkillBundleKey(io.agentscope.harness.agent.filesystem.remote.store.StoreItem item,
                                              Map<String, SkillBundle> bundles) {
        var key = item == null ? null : item.key();
        if (key == null || key.isBlank()) {
            return;
        }
        var normalized = key.startsWith("/") ? key.substring(1) : key;
        int slash = normalized.indexOf('/');
        if (slash <= 0) {
            return; // 裸键（无技能名/路径段）忽略
        }
        var name = normalized.substring(0, slash);
        var rel = normalized.substring(slash + 1);
        if (name.isBlank() || rel.isBlank() || isMetadataSegment(name)) {
            return;
        }
        var bundle = bundles.computeIfAbsent(name,
            k -> new SkillBundle(k, new LinkedHashMap<>(), false, false));
        if (DELETION_MARKER.equals(rel)) {
            bundle.deleted = true;
            return;
        }
        if (DISABLED_MARKER.equals(rel)) {
            bundle.disabled = true;
            return;
        }
        if (isMetadataSegment(rel)) {
            return; // .admin-override / .revision 等其余元数据键不当技能文件
        }
        var content = contentOf(item);
        if (content != null) {
            bundle.files().put(rel, content);
        }
    }

    /** 单技能束：文件内容（rel → content）+ 删除/禁用栅栏（readUserSkillBundle 产出） */
    public static final class SkillBundle {
        private final String name;
        private final Map<String, String> files;
        private boolean deleted;
        private boolean disabled;

        SkillBundle(String name, Map<String, String> files, boolean deleted, boolean disabled) {
            this.name = name;
            this.files = files;
            this.deleted = deleted;
            this.disabled = disabled;
        }

        public String name() {
            return name;
        }

        public Map<String, String> files() {
            return files;
        }

        public boolean deleted() {
            return deleted;
        }

        public boolean disabled() {
            return disabled;
        }
    }

    public void injectToSandbox(com.alibaba.opensandbox.sandbox.Sandbox osbSandbox,
                                Map<String, byte[]> files) {
        if (files.isEmpty()) {
            return;
        }
        var entries = files.entrySet().stream()
            .map(e -> com.alibaba.opensandbox.sandbox.domain.models.execd.filesystem.WriteEntry.builder()
                .path("/workspace/" + e.getKey())
                .data(new String(e.getValue(), StandardCharsets.UTF_8))
                .mode(644)
                .build())
            .toList();
        osbSandbox.files().write(entries);
        log.info("Injected {} runtime files into sandbox", entries.size());
    }
}
