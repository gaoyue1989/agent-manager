package io.agentmanager.framework.service;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

import javax.sql.DataSource;
import io.agentmanager.framework.config.DbTableNames;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import io.agentmanager.framework.model.OafConfig;
import io.agentscope.core.skill.util.MarkdownSkillParser;

/**
 * 用户技能（L4）管理服务：agent_fs KV 中 {@code agents/{agent}/users/{uid}/skills} 的
 * 读写/删除/下发，叠加包内（L2，{@code /config/skills}）基线视图。
 *
 * <p>存储层职责划分：
 * <ul>
 *   <li>L4（个人覆盖）：{@link WorkspaceReader}（KV 命名空间与 SDK 完全一致）</li>
 *   <li>L2（包内基线）：{@link SkillManageService#getSkillsDir()}，删除个人覆盖后回落的那一层</li>
 *   <li>用户索引：agent_fs 表聚合（调试页下拉用）</li>
 * </ul>
 *
 * <p>命名空间分隔符为 0x1F（JdbcStore 编码），SQL LIKE 匹配前必须转义 {@code % / _}，
 * 否则 OAF 名中的通配符会错配（agent 名不受限，可能含下划线）。
 *
 * <p>生效范围：非沙箱档推理直接读 agent_fs 的 L4（同名 L4 覆盖 L2）；沙箱档会话读容器内
 * {@code /workspace/skills} 副本，管理面写入由「会话开始物化 L4」
 * （{@link WorkspaceReader#materializeUserSkills}，经 SandboxUserKeyMiddleware 在每次 acquire
 * 后投影进容器）在该用户下一个 turn 生效。
 * 沙箱回写侧的两道仲裁（均落在技能目录的 {@code .} 元数据键上，回写命中即跳过同名技能）：
 * 删除写 {@code /{name}/.deleted}（防删除被静默还原）、写入写 {@code /{name}/.admin-override}
 * （防管理面写入被同代容器内旧副本改回）。
 */
@Service
public class UserSkillService {
    private static final Logger log = LoggerFactory.getLogger(UserSkillService.class);

    /** 单个技能文本文件内容上限（写入 KV 的单文件大小；1MB；图片等资源文件不落 KV，不受此限） */
    public static final int MAX_CONTENT_BYTES = 1024 * 1024;
    /** 单技能所有文件的总字节上限（防单技能物化/回写过大；20MB） */
    public static final long MAX_SKILL_TOTAL_BYTES = 20L * 1024 * 1024;
    /** 从包内下发时的文件数上限（防一次写入过多 KV 对象） */
    public static final int MAX_SYNC_FILES = 200;
    /** zip 上传压缩包体积上限（10MB）；解压后总大小由 {@link SkillZipSupport#MAX_EXTRACTED_BYTES} 兜底 */
    public static final long MAX_ZIP_BYTES = 10L * 1024 * 1024;
    /**
     * KV key {@code /{技能名}/{相对路径}} 的字符上限：agent_fs.item_key 为 VARCHAR(255)，
     * 减去 key 里两个 “/” 后为 253；技能名（≤128）与相对路径（≤256）各自合法但组合超限时，
     * 必须在入口 400 拦下，否则会落到 KV 写入失败（500）。
     */
    public static final int MAX_SKILL_KEY_LENGTH = 253;
    /** 用户索引的用户数上限（按 namespace_path 计，超出即截断） */
    private static final int USER_INDEX_SCAN_LIMIT = 5000;
    /** 用户索引的回读行数上限（防单个用户技能文件极多时把内存打爆；触顶同样标记截断） */
    private static final int USER_INDEX_ROW_LIMIT = 100_000;

    private final WorkspaceReader workspaceReader;
    private final SkillManageService skillManageService;
    private final DataSource dataSource;
    private final DbTableNames tableNames;
    private final String agentName;

    public UserSkillService(WorkspaceReader workspaceReader,
                            SkillManageService skillManageService,
                            DataSource dataSource,
                            OafConfig oafConfig) {
        this(workspaceReader, skillManageService, dataSource, oafConfig, DbTableNames.unprefixed());
    }

    @org.springframework.beans.factory.annotation.Autowired
    public UserSkillService(WorkspaceReader workspaceReader,
                            SkillManageService skillManageService,
                            DataSource dataSource,
                            OafConfig oafConfig,
                            @org.springframework.beans.factory.annotation.Autowired(required = false) DbTableNames tableNames) {
        this.tableNames = tableNames != null ? tableNames : DbTableNames.unprefixed();
        this.workspaceReader = workspaceReader;
        this.skillManageService = skillManageService;
        this.dataSource = dataSource;
        this.agentName = oafConfig != null ? oafConfig.name() : null;
    }

    /** 单文件超限（映射 413） */
    public static class ContentTooLargeException extends RuntimeException {
        public ContentTooLargeException(String message) {
            super(message);
        }
    }

    /**
     * 上传的技能名与包内（L2）公共技能冲突（映射 409）。
     *
     * <p>只有「包内有同名 + 该用户尚无该技能的 L4 覆盖」才拒：已存在个人覆盖时的同名上传是
     * 「更新已有个人技能」（{@code action=updated}），必须放行，否则历史数据与重新上传都会被卡死。
     */
    public static class SkillNameConflictException extends RuntimeException {
        private final String skillName;

        public SkillNameConflictException(String skillName) {
            super("技能名 '" + skillName + "' 与包内公共技能重名，请修改技能名（SKILL.md frontmatter 的 name"
                + " 或 zip 内目录名）后重新上传；如需基于公共技能定制，请先用「从包内下发」再编辑");
            this.skillName = skillName;
        }

        public String skillName() {
            return skillName;
        }
    }

    // ==================== 实体 ====================

    /** 用户索引项（调试页下拉/清单） */
    public record UserSkillUser(String userId, int skillCount, String updatedAt) {}

    /**
     * 用户索引结果：{@code truncated=true} 表示触顶截断（索引不全，调试页需提示），
     * 与实际返回的用户数一起下发，避免静默返回子集。
     */
    public record UserSkillIndex(List<UserSkillUser> users, boolean truncated) {}

    /**
     * 技能摘要（L4 视角）。
     *
     * @param hasPackageBaseline 删除后会回落到包内同名技能
     * @param adminOverride      带管理面写入栅栏
     * @param description        SKILL.md frontmatter 的 description（解析失败为空串）
     * @param enabled            启停状态（false = 管理面已禁用，对外不可用）
     * @param updatedAt          更新时间（该技能现有 KV 键最晚的 {@code updated_at}；
     *                           格式 {@code yyyy-MM-dd HH:mm:ss.SSS}，取不到为空串）
     */
    public record UserSkillSummary(String name, List<String> files, long bytes, long version,
                                   boolean hasPackageBaseline, boolean adminOverride,
                                   String description, boolean enabled, String updatedAt) {}

    /** 管理面删除标记（tombstone）视图项：该用户该技能已被管理面删除，但标记仍在 KV 中 */
    public record UserSkillTombstone(String name, String deletedAt) {}

    /**
     * 技能文件内容视图。
     *
     * <p>{@code source} / {@code hasUserOverride} / {@code version} / {@code files} 四者同源，
     * 都描述“本次返回内容所在的那一层”：
     * <ul>
     *   <li>{@code source=user}：内容来自 L4 KV，version 为该文件 KV 版本，files 为 L4 文件清单</li>
     *   <li>{@code source=package}：内容来自包内基线，version=0，files 为包内文件清单
     *       （不再出现“L4 文件表 + package/false/0”的自相矛盾响应）</li>
     * </ul>
     *
     * <p>{@code userOverrideExists} 单独说明该用户在本技能上是否已有个人覆盖（KV 里有 SKILL.md）：
     * {@code source=package} 且该值为 true 时表示“用户确实有个人覆盖，但请求的这个文件只在包内”。
     */
    public record UserSkillContent(String userId, String name, String content, String source,
                                   boolean hasUserOverride, long version, List<String> files,
                                   boolean userOverrideExists) {}

    /** 写入结果：action = created | updated */
    public record WriteOutcome(String action, long version) {}

    /**
     * 从包内下发的执行结果。
     *
     * <p>{@code files}= 已下发（个人版本）的文件；{@code skipped}= 包内存在但无法下发
     * （图片/二进制等，UTF-8 与 GBK 都解不出文本）而被显式跳过的文件。
     */
    public record SyncOutcome(List<String> files, List<String> skipped) {}

    /**
     * zip 上传结果：name 为从包内解析出的技能名，action = created | updated。
     * {@code skipped} 为未落库的非文本文件（图片/二进制等，KV 只存字符串），调用方须随响应下发。
     */
    public record ZipUploadOutcome(String name, String action, List<String> files,
                                   List<String> skipped, long version) {}

    /**
     * 预校验问题项。
     *
     * @param code    机器可读错误码（与安装失败原因一一对应）
     * @param path    包内相对路径（包级问题为空串）
     * @param message 用户可读描述
     * @param fix     修改方式
     */
    public record SkillIssue(String code, String path, String message, String fix) {}

    /**
     * 预校验文件项。
     *
     * @param path   包内相对路径（以技能根为基准）
     * @param size   文件字节数
     * @param status ok（会写入 L4）/ skipped（二进制，安装时跳过）/ ignored（隐藏/元数据，安装时忽略）/
     *               invalid（触发校验错误，不会写入）
     */
    public record SkillFileEntry(String path, long size, String status) {}

    /**
     * Skill 安装包预校验报告（只读，不写 agent_fs）。
     *
     * @param valid     true = 安装会成功（errors 为空）
     * @param name      安装时使用的技能名（包在解析阶段即失败时为 null）
     * @param action    created（新建）| updated（覆盖已有个人技能）；解析失败时为 null
     * @param skillRoot 技能根目录在 zip 内的相对路径（扁平包为 "."）
     * @param errors    必然导致安装失败的问题
     * @param warnings  可安装但需注意的问题（二进制被跳过、外层目录被剥离等）
     * @param files     包内文件清单与安装处置
     * @param skipped   安装时会被跳过的非文本文件
     */
    public record SkillValidationReport(boolean valid, String name, String action, String skillRoot,
                                        List<SkillIssue> errors, List<SkillIssue> warnings,
                                        List<SkillFileEntry> files, List<String> skipped) {}

    /** 预校验与上传共用的目录扫描结果 */
    private record ScannedDirectory(Map<String, String> textFiles, Set<String> packagePaths,
                                    List<String> skipped, List<SkillFileEntry> files,
                                    List<SkillIssue> errors, List<SkillIssue> warnings) {}

    /** 预校验与上传共用的包解析结果；apply 前必须 valid */
    private record SkillPlan(String name, String action, String skillRoot, ScannedDirectory scan,
                             List<SkillIssue> errors, List<SkillIssue> warnings) {
        boolean valid() {
            return errors.isEmpty();
        }
    }

    // ==================== 名称校验（集中一处维护，禁止路径穿越） ====================
    // 两条硬约束，违反其一就会“写成功但 SDK 读不到”或直接 500：
    //   1) 控制字符（含 0x1F 命名空间分隔符）不得进入命名空间/拼段——JdbcStore.namespacePath
    //      对含 0x1F 的段抛 IllegalArgumentException，必须拦在入口成 400；
    //   2) 用户标识必须与 PathSafe.sanitize 等价（sanitize 是幂等键）：WorkspaceReader 按
    //      清洗后的 userId 拼 KV 命名空间，框架 RemoteFilesystemSpec 用的却是原始 userId，
    //      两者不一致时个人覆盖会落在 SDK 永远读不到的命名空间。

    /** 控制字符（0x00-0x1F 与 0x7F）检测 */
    private static boolean hasControlChar(String value) {
        for (var i = 0; i < value.length(); i++) {
            var c = value.charAt(i);
            if (c < 0x20 || c == 0x7F) {
                return true;
            }
        }
        return false;
    }

    /** 技能名合法性：禁止 .. / \ 与 . / _ 开头（元数据目录约定）、控制字符，长度受限 */
    public static boolean isValidSkillName(String name) {
        if (name == null || name.isBlank() || name.length() > 128 || name.startsWith("_")) {
            return false;
        }
        return SkillZipSupport.isShellSafeSegment(name);
    }

    public static boolean isDeletableSkillName(String name) {
        if (name == null || name.isBlank() || name.length() > 128
                || name.startsWith("_") || name.startsWith(".") || name.contains("..")) {
            return false;
        }
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c < 0x20 || c == 0x7F || c == '/' || c == '\\') {
                return false;
            }
        }
        return true;
    }

    /** 用户标识合法性：sanitize 幂等（命名空间与 SDK 一致）、禁路径穿越、长度受限 */
    public static boolean isValidUserId(String userId) {
        if (userId == null || userId.isBlank() || userId.length() > 128 || hasControlChar(userId)) {
            return false;
        }
        // 前导 "_" 不拦：框架匿名用户标识即 "_default"（RemoteFilesystemSpec.anonymousUserId）
        if (userId.contains("..") || userId.contains("/") || userId.contains("\\")
                || userId.startsWith(".")) {
            return false;
        }
        // 清洗后不等价 → KV 命名空间与框架实际使用的 userId 不同，写进去也读不到
        return userId.equals(io.agentmanager.framework.util.PathSafe.sanitize(userId));
    }

    /** 技能内相对文件路径合法性：允许子目录，逐段禁止 ..、. / _ 开头（元数据）与控制字符 */
    public static boolean isValidSkillFilePath(String relPath) {
        if (relPath == null || relPath.isBlank() || relPath.length() > 256
                || hasControlChar(relPath) || relPath.startsWith("/")) {
            return false;
        }
        for (var segment : relPath.replace('\\', '/').split("/")) {
            if (segment.isBlank() || segment.equals(".") || segment.equals("..")
                    || segment.startsWith(".") || segment.startsWith("_")) {
                return false;
            }
        }
        return true;
    }

    /**
     * 技能名 + 技能内相对路径的<b>组合</b>合法性：两者各自合法不代表拼出的 KV key 合法——
     * key 为 {@code /{name}/{rel}}（多两个 “/”），受 {@code agent_fs.item_key VARCHAR(255)} 限制，
     * 故要求 {@code len(name) + len(rel) <= 253}，否则必须在入口 400 而不是落到 KV 写入 500。
     */
    public static boolean isValidSkillIdentity(String name, String relPath) {
        if (!isValidSkillName(name) || !isValidSkillFilePath(relPath)) {
            return false;
        }
        return name.length() + relPath.length() <= MAX_SKILL_KEY_LENGTH;
    }

    // ==================== 用户索引（agent_fs 聚合） ====================

    /**
     * 列出存在 L4 技能覆盖的 userId（按本 agent 命名空间过滤）。
     *
     * <p>命名空间形态：{@code agents<US>{agent}<US>users<US>{uid}<US>skills<US>}（US = 0x1F）。
     *
     * <p>聚合下推到 SQL：外层按（namespace_path, item_key）稳定排序，内层先按 namespace_path
     * 分组取前 {@link #USER_INDEX_SCAN_LIMIT} 个用户（“上限按用户计”而不是按文件行计，
     * 否则文件多的用户会把后面的用户挤出索引）。触顶时 {@code truncated=true}（不静默截断），
     * 并丢弃可能只取到一半的最后一个用户。
     *
     * <p><b>查询失败（SQL/连接不可用）抛 {@link IllegalStateException}</b>，与
     * {@link #readSkill}/{@link #deleteSkill} 同口径——不把「索引存储不可用」降级成
     * 「200 + 空列表」，否则 DB 抖动时调用方（调试页/运维脚本）会把它当成「没有任何用户有个人技能」。
     *
     * @throws IllegalStateException 索引查询失败
     */
    public UserSkillIndex listUsers() {
        var result = new ArrayList<UserSkillUser>();
        if (agentName == null || agentName.isBlank()) {
            return new UserSkillIndex(result, false);
        }
        // namespace_path 前缀：agents<US>{agent}<US>users<US>（LIKE 通配符已转义）
        var prefix = "agents\u001F" + escapeLike(agentName) + "\u001Fusers\u001F";
        var sql = "SELECT f.namespace_path, f.item_key, f.updated_at FROM " + tableNames.agentFs() + " f "
            + "JOIN (SELECT namespace_path FROM " + tableNames.agentFs() + " WHERE namespace_path LIKE ? ESCAPE '\\\\' "
            + "GROUP BY namespace_path ORDER BY namespace_path LIMIT ?) u "
            + "ON u.namespace_path = f.namespace_path "
            + "ORDER BY f.namespace_path, f.item_key LIMIT ?";
        // userId → 技能名集合 / 最近更新时间（保持 SQL 的稳定顺序，便于确定性截断）
        var skillNames = new LinkedHashMap<String, Set<String>>();
        var updatedAt = new LinkedHashMap<String, Long>();
        boolean truncated = false;
        try (Connection conn = dataSource.getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, prefix + "%");
            stmt.setInt(2, USER_INDEX_SCAN_LIMIT + 1);
            stmt.setInt(3, USER_INDEX_ROW_LIMIT + 1);
            int rows = 0;
            try (var rs = stmt.executeQuery()) {
                while (rs.next()) {
                    rows++;
                    if (rows > USER_INDEX_ROW_LIMIT) {
                        // 行数触顶：最后一个用户可能只回读了一半，丢弃它（宁可少一个也不给错数）
                        truncated = true;
                        break;
                    }
                    var segments = rs.getString("namespace_path").split("\u001F");
                    // 严格校验段位：agents / {agent} / users / {uid} / skills
                    if (segments.length < 5 || !"agents".equals(segments[0])
                            || !agentName.equals(segments[1]) || !"users".equals(segments[2])
                            || !WorkspaceReader.SKILLS_DIR.equals(segments[4])) {
                        continue;
                    }
                    var userId = segments[3];
                    var skillName = skillNameOf(rs.getString("item_key"));
                    if (userId.isBlank() || skillName == null) {
                        continue;
                    }
                    skillNames.computeIfAbsent(userId, k -> new LinkedHashSet<>()).add(skillName);
                    updatedAt.merge(userId, rs.getLong("updated_at"), Math::max);
                }
            }
        } catch (Exception e) {
            log.warn("list_user_skills users failed: {}", e.getMessage());
            // 必须显式报错：降级成空列表会让「DB 不可用」看起来像「没有任何用户有个人技能」
            throw new IllegalStateException("用户技能索引查询失败: " + e.getMessage(), e);
        }
        if (skillNames.size() > USER_INDEX_SCAN_LIMIT) {
            // 用户数触顶：SQL 多取了 1 个用于判定，这里连同其数据一起丢弃
            truncated = true;
            var extra = new ArrayList<>(skillNames.keySet()).get(skillNames.size() - 1);
            skillNames.remove(extra);
            updatedAt.remove(extra);
        }
        if (truncated) {
            log.warn("list_user_skills users: 索引触顶截断（users>{} 或 rows>{}），返回 {} 个用户",
                USER_INDEX_SCAN_LIMIT, USER_INDEX_ROW_LIMIT, skillNames.size());
        }
        for (var entry : skillNames.entrySet()) {
            var updated = updatedAt.getOrDefault(entry.getKey(), 0L);
            result.add(new UserSkillUser(entry.getKey(), entry.getValue().size(),
                updated > 0 ? new java.sql.Timestamp(updated).toString() : ""));
        }
        return new UserSkillIndex(result, truncated);
    }

    /**
     * 从 item_key 提取技能名（仅认技能主文件 SKILL.md；兼容带/不带前导斜杠两种 key 形态），
     * 元数据目录（.archive/_drafts 等 . 或 _ 开头）不算技能。
     */
    private static String skillNameOf(String itemKey) {
        if (itemKey == null || itemKey.isBlank()) {
            return null;
        }
        var key = itemKey.startsWith("/") ? itemKey.substring(1) : itemKey;
        if (!key.endsWith("/" + WorkspaceReader.SKILL_FILE)) {
            return null;
        }
        var name = key.substring(0, key.length() - WorkspaceReader.SKILL_FILE.length() - 1);
        if (name.isBlank() || name.contains("/") || name.charAt(0) == '.' || name.charAt(0) == '_') {
            return null;
        }
        return name;
    }

    /** MySQL LIKE 通配符转义（配合 ESCAPE '\\'） */
    private static String escapeLike(String value) {
        return value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    // ==================== 技能列表 / 读取 ====================

    /**
     * 列出某用户的 L4 技能（含包内基线标记、管理面写入栅栏、描述、启停状态与更新时间）。
     *
     * <p>枚举失败（KV 搜索不可用）降级为空列表——管理面 /skills 视图的既有语义
     * （「命名空间不可用即无 L4」，由 UserSkillServiceTest 钉住）；物化/回写等正确性
     * 关键路径仍由 {@link WorkspaceReader#listUserSkills} 的抛错契约保护。
     */
    public List<UserSkillSummary> listSkills(String userId) {
        Map<String, List<String>> skills;
        try {
            skills = workspaceReader.listUserSkills(userId);
        } catch (IllegalStateException e) {
            log.warn("list_skills: enumerate failed for user {}, degrade to empty ({}): {}",
                userId, e.getClass().getSimpleName(), e.getMessage());
            return List.of();
        }
        var updatedAt = skillUpdatedAt(userId);
        var result = new ArrayList<UserSkillSummary>(skills.size());
        for (var entry : skills.entrySet()) {
            var name = entry.getKey();
            var files = entry.getValue();
            result.add(new UserSkillSummary(name, files, totalBytes(userId, name, files),
                workspaceReader.userSkillFileVersion(userId, name, WorkspaceReader.SKILL_FILE),
                hasPackageBaseline(name),
                workspaceReader.isUserSkillAdminOverride(userId, name),
                descriptionOf(userId, name),
                !workspaceReader.isUserSkillDisabled(userId, name),
                updatedAt.getOrDefault(name, "")));
        }
        return result;
    }

    /** 解析 L4 SKILL.md frontmatter 的 description（解析失败返回空串，不阻断列表） */
    private String descriptionOf(String userId, String name) {
        try {
            var content = workspaceReader.readUserSkillFile(userId, name, WorkspaceReader.SKILL_FILE);
            if (content == null) {
                return "";
            }
            var parsed = MarkdownSkillParser.parse(content);
            var meta = parsed != null ? parsed.getMetadata() : null;
            var desc = meta != null ? meta.get("description") : null;
            return desc != null ? String.valueOf(desc) : "";
        } catch (Exception e) {
            log.debug("description_of: parse {} for user {} failed: {}", name, userId, e.getMessage());
            return "";
        }
    }

    /**
     * 每个技能的更新时间：该技能现有 KV 键最晚的 {@code updated_at}。
     *
     * <p>{@code agent_fs} 无 {@code created_at} 列，故以「最后一次写入时间」作为更新时间。
     * 查询失败不阻断列表（返回空 map，时间仅作展示）。
     */
    private Map<String, String> skillUpdatedAt(String userId) {
        var result = new LinkedHashMap<String, String>();
        if (agentName == null || agentName.isBlank() || userId == null || userId.isBlank()) {
            return result;
        }
        var safeUser = io.agentmanager.framework.util.PathSafe.sanitize(userId);
        var namespace = "agents\u001F" + agentName + "\u001Fusers\u001F" + safeUser + "\u001Fskills";
        var sql = "SELECT item_key, updated_at FROM " + tableNames.agentFs() + " WHERE namespace_path = ?";
        var maxAt = new LinkedHashMap<String, Long>();
        try (Connection conn = dataSource.getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, namespace);
            try (var rs = stmt.executeQuery()) {
                while (rs.next()) {
                    var name = topSkillName(rs.getString("item_key"));
                    if (name == null) {
                        continue;
                    }
                    maxAt.merge(name, rs.getLong("updated_at"), Math::max);
                }
            }
        } catch (Exception e) {
            log.warn("skill_updated_at: query failed for user {}: {}", safeUser, e.getMessage());
            return result;
        }
        for (var entry : maxAt.entrySet()) {
            var ts = entry.getValue();
            result.put(entry.getKey(), ts > 0 ? new java.sql.Timestamp(ts).toString() : "");
        }
        return result;
    }

    /**
     * 从 item_key 提取顶层技能名（含资源文件）；<b>任一</b>路径段为元数据段（. / _ 开头，
     * 如 {@code /{name}/.disabled}、{@code .deleted}、{@code .admin-override}）返回 null——
     * 启停/删除/加栅栏等纯标记写入不得计入内容 updatedAt（oa-1110-repro-fixes-design §2.5）。
     */
    private static String topSkillName(String itemKey) {
        if (itemKey == null || itemKey.isBlank()) {
            return null;
        }
        var key = itemKey.startsWith("/") ? itemKey.substring(1) : itemKey;
        if (key.isBlank()) {
            return null;
        }
        for (var seg : key.split("/")) {
            if (seg.isBlank() || seg.charAt(0) == '.' || seg.charAt(0) == '_') {
                return null;
            }
        }
        var slash = key.indexOf('/');
        var name = slash >= 0 ? key.substring(0, slash) : key;
        return name.isBlank() ? null : name;
    }

    /**
     * 切换某用户个人技能的启停状态（管理面）。
     *
     * <p>仅对存在 L4 个人覆盖的技能可切换；禁用写 {@code /{name}/.disabled} 元数据标记，启用清除之。
     * 禁用后该技能对外不可用：管理面合并视图（{@code /skills/available}、{@code /Skill}）排除、沙箱物化与
     * 回写跳过；重新写入/下发会自动清除该标记（恢复启用）。
     *
     * @return 切换后的状态（true=启用, false=禁用）
     * @throws IllegalArgumentException 无效 userId/技能名，或该用户无此 L4 技能
     * @throws IllegalStateException    标记写/删失败（KV 不可用，必须显式报错）
     */
    public boolean toggleSkill(String userId, String name) {
        if (!isValidUserId(userId) || !isValidSkillName(name)) {
            throw new IllegalArgumentException("无效的用户标识或 Skill 名称");
        }
        if (!workspaceReader.hasUserSkill(userId, name)) {
            throw new IllegalArgumentException("用户 " + userId + " 无个人技能 '" + name + "'");
        }
        if (workspaceReader.isUserSkillDisabled(userId, name)) {
            if (!workspaceReader.clearUserSkillDisabled(userId, name)) {
                throw new IllegalStateException("启用失败：清除启停标记失败（KV " + namespaceHint() + "）");
            }
            log.info("toggle_skill: {} enabled for user {}", name, userId);
            return true;
        }
        if (!workspaceReader.markUserSkillDisabled(userId, name)) {
            throw new IllegalStateException("禁用失败：写入启停标记失败（KV " + namespaceHint() + "）");
        }
        log.info("toggle_skill: {} disabled for user {}", name, userId);
        return false;
    }

    /** 该用户某技能是否被管理面禁用 */
    public boolean isSkillDisabled(String userId, String name) {
        return workspaceReader.isUserSkillDisabled(userId, name);
    }

    /**
     * 列出该用户带管理面删除标记（tombstone）的技能。
     *
     * <p>删除后技能已不在 L4（{@link #listSkills} 看不到它），但标记仍在 KV 中，且会让沙箱回写
     * 跳过同名技能——不单独暴露，运维无法解释「用户在同代容器内重建同名技能却不落库」，
     * 也不知道该走「管理面重新写入 / 从包内下发」来清除标记。
     */
    public List<UserSkillTombstone> listTombstones(String userId) {
        if (userId == null || userId.isBlank()) {
            return List.of();
        }
        var result = new ArrayList<UserSkillTombstone>();
        for (var tombstone : workspaceReader.listUserSkillTombstones(userId)) {
            var at = tombstone.deletedAt();
            result.add(new UserSkillTombstone(tombstone.name(),
                at > 0 ? new java.sql.Timestamp(at).toString() : ""));
        }
        return result;
    }

    /** 技能目录下文件总字节数（UTF-8；读不到的忽略） */
    private long totalBytes(String userId, String name, List<String> files) {
        long total = 0;
        for (var rel : files) {
            var content = workspaceReader.readUserSkillFile(userId, name, rel);
            if (content != null) {
                total += content.getBytes(StandardCharsets.UTF_8).length;
            }
        }
        return total;
    }

    /**
     * 读取技能文件内容（L4 优先，无 L4 时回落包内基线）。
     *
     * <p>{@code files}/{@code version}/{@code hasUserOverride} 与 {@code source} 同源：
     * 回落包内基线的分支给的是<b>包内清单</b>（不是 L4 清单），避免同一响应里出现
     * “source=package / hasUserOverride=false / version=0 却带 L4 文件表”的自相矛盾
     * ——调试页据此回填内容，混用会把包内内容写成个人覆盖。
     * 该用户是否另有个人覆盖由 {@code userOverrideExists} 单独表达。
     *
     * @param relPath 技能内相对路径（空则 SKILL.md）
     * @return 内容视图；两侧都不存在返回 empty（调用方映射 404）
     */
    public Optional<UserSkillContent> readSkill(String userId, String name, String relPath) {
        if (userId == null || userId.isBlank() || name == null || name.isBlank()) {
            return Optional.empty();
        }
        var rel = (relPath == null || relPath.isBlank()) ? WorkspaceReader.SKILL_FILE : relPath;
        var userContent = workspaceReader.readUserSkillFile(userId, name, rel);
        var hasOverride = workspaceReader.hasUserSkill(userId, name);
        if (userContent != null) {
            var files = hasOverride
                ? new ArrayList<>(workspaceReader.listUserSkills(userId).getOrDefault(name, List.of()))
                : new ArrayList<>(packageSkillFiles(name));
            return Optional.of(new UserSkillContent(userId, name, userContent, "user", true,
                workspaceReader.userSkillFileVersion(userId, name, WorkspaceReader.SKILL_FILE), files, true));
        }
        var baseline = readPackageSkillFile(name, rel);
        if (baseline == null) {
            return Optional.empty();
        }
        return Optional.of(new UserSkillContent(userId, name, baseline, "package", false, 0L,
            packageSkillFiles(name), hasOverride));
    }

    /**
     * 导出某用户某技能的整目录为 zip（前端下载用）。
     *
     * <p>源与列表/读取同口径：该用户在本技能有 L4 个人覆盖则导出 L4，否则回落包内（L2）基线；
     * 两个源都不存在返回 empty（调用方映射 404）。文件均为 UTF-8 文本（L4/包内约定），
     * 逐文件读不到时跳过（不产出损坏 zip）。
     *
     * @return zip 字节；无此技能返回 empty
     * @throws IllegalArgumentException 无效 userId / 技能名
     * @throws IllegalStateException    读取或打包失败
     */
    public Optional<byte[]> exportSkillZip(String userId, String name) {
        if (!isValidUserId(userId) || !isValidSkillName(name)) {
            throw new IllegalArgumentException("无效的用户标识或 Skill 名称");
        }
        var hasOverride = workspaceReader.hasUserSkill(userId, name);
        var files = hasOverride
            ? new ArrayList<>(workspaceReader.listUserSkills(userId).getOrDefault(name, List.of()))
            : packageSkillFiles(name);
        if (files.isEmpty()) {
            return Optional.empty();
        }
        try {
            var baos = new java.io.ByteArrayOutputStream();
            try (var zos = new java.util.zip.ZipOutputStream(baos)) {
                for (var rel : files) {
                    var content = hasOverride
                        ? workspaceReader.readUserSkillFile(userId, name, rel)
                        : readPackageSkillFile(name, rel);
                    if (content == null) {
                        continue;
                    }
                    zos.putNextEntry(new java.util.zip.ZipEntry(rel));
                    zos.write(content.getBytes(StandardCharsets.UTF_8));
                    zos.closeEntry();
                }
            }
            return Optional.of(baos.toByteArray());
        } catch (IOException e) {
            throw new IllegalStateException("导出技能失败: " + e.getMessage());
        }
    }

    // ==================== 写入 / 删除 / 下发 ====================

    /**
     * 新建或覆盖某用户的技能主文件（SKILL.md）。
     *
     * <p>写完即置管理面写入栅栏（{@code /{name}/.admin-override}）：沙箱档同代容器内
     * {@code /workspace/skills} 的副本比本次写入旧，回写侧命中栅栏即跳过，避免下一次 call 结束时
     * 把管理面写入改回容器版本（与删除侧的 tombstone 对称）。
     *
     * @return created/updated + 版本号
     * @throws ContentTooLargeException 内容超 {@link #MAX_CONTENT_BYTES}（1MB）
     * @throws IllegalStateException    KV 写入失败（必须显式报错，不能静默）
     */
    public WriteOutcome writeSkill(String userId, String name, String content) {
        if (!isValidUserId(userId) || !isValidSkillName(name)) {
            throw new IllegalArgumentException("无效的用户标识或 Skill 名称");
        }
        if (content == null || content.isBlank()) {
            throw new IllegalArgumentException("内容不能为空");
        }
        if (content.getBytes(StandardCharsets.UTF_8).length > MAX_CONTENT_BYTES) {
            throw new ContentTooLargeException("SKILL.md 内容超过 "
                + (MAX_CONTENT_BYTES / 1024 / 1024) + "MB 限制，请精简后重试");
        }
        var existed = workspaceReader.hasUserSkill(userId, name);
        if (!workspaceReader.writeUserSkillFile(userId, name, WorkspaceReader.SKILL_FILE, content)) {
            throw new IllegalStateException("L4 技能写入失败（KV " + namespaceHint() + "）");
        }
        // 用户重新创建：清除删除标记，否则沙箱回写侧会一直跳过该技能
        if (!workspaceReader.clearUserSkillDeletion(userId, name)) {
            throw new IllegalStateException("L4 技能已写入但删除标记清除失败（KV " + namespaceHint() + "）");
        }
        // 重新写入即恢复启用（清除禁用标记，否则管理面合并视图仍会隐藏该技能）
        if (!workspaceReader.clearUserSkillDisabled(userId, name)) {
            throw new IllegalStateException("L4 技能已写入但启停标记清除失败（KV " + namespaceHint() + "）");
        }
        // 写侧栅栏：本次写入优先于同代容器内旧副本（清除失败必须显式上报，否则写入会被静默改回）
        if (!workspaceReader.markUserSkillAdminOverride(userId, name)) {
            throw new IllegalStateException("L4 技能已写入但管理面写入栅栏写入失败（KV "
                + namespaceHint() + "）");
        }
        var version = workspaceReader.userSkillFileVersion(userId, name, WorkspaceReader.SKILL_FILE);
        return new WriteOutcome(existed ? "updated" : "created", version);
    }

    /**
     * 删除某用户的 L4 覆盖（全部文件）→ 下一轮同用户回落包内基线。
     *
     * <p>删除同时写入 KV 删除标记（{@code /{name}/.deleted}）：沙箱回写（syncBack）据此跳过同名技能，
     * 否则同代容器内 /workspace/skills 的副本会在该用户下次 call 结束时被原样写回，删除被静默还原。
     * 用户在管理面重新写入（{@link #writeSkill}）或从包内下发（{@link #syncFromPackage}）会清除该标记。
     *
     * <p><b>标记无 TTL、也没有用户侧清除路径</b>：该用户之后在容器内用 skill_manage 重建同名技能
     * 会被回写侧一直跳过（KV 不落库、容器换代即丢）。这是有意的仲裁结果（否则删除会被容器内副本
     * 静默还原），故必须让运维看得见：删除响应带 {@code tombstone} 字段，{@link #listTombstones}
     * 在列表里暴露仍带标记的技能，清除方式只有「管理面重新写入」或「从包内下发」。
     *
     * <p>边界：只删个人覆盖，不动包内（L2）技能；沙箱档下容器内副本仍存活到容器换代
     * （管理面没有“KV → 容器”物化路径，本服务只保证 KV 侧删除生效）。
     *
     * @return 删除文件数；该用户无此 L4 技能返回 empty（调用方映射 404）
     * @throws IllegalStateException 删除失败
     */
    public Optional<Integer> deleteSkill(String userId, String name) {
        if (!isValidUserId(userId) || !isDeletableSkillName(name)) {
            throw new IllegalArgumentException("无效的用户标识或 Skill 名称");
        }
        if (!workspaceReader.hasUserSkill(userId, name)) {
            return Optional.empty();
        }
        var deleted = workspaceReader.deleteUserSkill(userId, name);
        if (deleted < 0) {
            throw new IllegalStateException("L4 技能删除失败（KV " + namespaceHint() + "）");
        }
        return Optional.of(deleted);
    }

    /**
     * 把包内（L2）同名技能整目录下发为该用户个人版本（含 scripts 等资源文件）。
     *
     * <p>语义是<b>以包内清单为准的全量替换</b>：包内已不存在的旧文件（如换版后删掉的 scripts）
     * 会被差集清理，保证个人目录与包内目录一致；任一环节失败都做 best-effort 回滚
     * （恢复旧内容、删除本次新建的键），不会留下“有 SKILL.md 缺资源”的半份覆盖。
     *
     * <p>文本 UTF-8 优先、GBK 自动转码；真正的二进制（图片等）显式跳过（KV 只存字符串，
     * 替换成 U+FFFD 等于下发即损坏数据），跳过清单随 {@link SyncOutcome#skipped()} 返回并打告警日志。
     * 单文件上限只约束落 KV 的文本文件，资源文件不参与；整个技能的总字节上限对所有文件生效。
     *
     * @return 下发结果（files / skipped）；包内无此技能返回 empty（调用方映射 404）
     * @throws ContentTooLargeException 文本文件超 {@link #MAX_CONTENT_BYTES}（1MB）或
     *                                  单技能总大小超 {@link #MAX_SKILL_TOTAL_BYTES}（20MB）
     * @throws IllegalArgumentException 包内技能缺 SKILL.md / 文件数超限 / key 组合超长
     * @throws IllegalStateException    源目录不可读或 KV 写入失败
     */
    public Optional<SyncOutcome> syncFromPackage(String userId, String name) {
        if (!isValidUserId(userId) || !isValidSkillName(name)) {
            throw new IllegalArgumentException("无效的用户标识或 Skill 名称");
        }
        var sourceDir = skillManageService.resolveSkillDir(name);
        if (sourceDir == null || !Files.isDirectory(sourceDir)) {
            return Optional.empty();
        }
        return Optional.of(materializeFromDirectory(userId, name, sourceDir));
    }

    /**
     * zip 上传用户个人技能（覆盖同名 L4）。
     *
     * <p>流程：解压 zip 到临时目录 → 定位 SKILL.md（扁平：根目录；包裹：一层或多层子目录，
     * 用户常对整个文件夹压缩）→ 取技能名（frontmatter {@code name} 优先，回落包裹目录名 / zip 文件名）
     * → 以目录清单 <b>全量替换</b>该用户的 L4 版本（差集清理 + 失败 best-effort 回滚）。
     *
     * <p>与「从包内下发」({@link #syncFromPackage}) 的差异（产品决策）：
     * <ul>
     *   <li>同名技能直接<b>覆盖</b>（{@code action=created|updated}）。</li>
     * </ul>
     *
     * <p>编码口径与下发一致：文本按 UTF-8 优先、GBK 自动转码（Windows 记事本 ANSI/GBK 保存的
     * SKILL.md 可直接上传）；真正的二进制（图片等）<b>跳过并记入 {@code skipped}</b>，不再因此
     * 拒绝整个包（KV 只存字符串，硬拒绝会让带配图的技能完全传不上来）；两者都不是才拒绝。
     *
     * <p>压缩包体积上限 {@link #MAX_ZIP_BYTES}（10MB）由调用方（控制器）前置校验；
     * 解压后的条目数/总大小上限见 {@link SkillZipSupport}。单文件上限只约束文本文件，
     * 资源文件不参与，整个技能总大小仍受 {@link #MAX_SKILL_TOTAL_BYTES}（20MB）约束。
     *
     * @param zipStream   zip 输入流
     * @param zipFileName 原始文件名（无 frontmatter name 且非包裹结构时用作技能名）
     * @return 技能名 + created/updated + 文件清单 + 跳过清单 + 版本号
     * @throws IllegalArgumentException 缺 SKILL.md / SKILL.md 非 UTF-8 且非 GBK / 名称非法 /
     *                                  文件数超限 / key 组合超长
     * @throws SkillNameConflictException 解析出的技能名与包内（L2）公共技能重名，且该用户尚无
     *                                    该技能的 L4 个人覆盖（避免新建即静默覆盖公共技能）
     * @throws ContentTooLargeException 文本文件超 {@link #MAX_CONTENT_BYTES}（1MB）或
     *                                  单技能总大小超 {@link #MAX_SKILL_TOTAL_BYTES}（20MB）
     * @throws IllegalStateException    zip 解压或 KV 写入失败
     */
    public ZipUploadOutcome uploadSkillZip(String userId, InputStream zipStream, String zipFileName) {
        if (!isValidUserId(userId)) {
            throw new IllegalArgumentException("无效的用户标识");
        }
        var plan = planSkillZip(userId, zipStream, zipFileName);
        if (!plan.valid()) {
            var first = plan.errors().get(0);
            if ("name_conflicts_with_package".equals(first.code())) {
                throw new SkillNameConflictException(plan.name());
            }
            if ("content_too_large".equals(first.code())
                    || "skill_total_too_large".equals(first.code())) {
                throw new ContentTooLargeException(first.message());
            }
            throw new IllegalArgumentException(first.message());
        }
        var sync = applyScannedDirectory(userId, plan.name(), plan.scan());
        var version = workspaceReader.userSkillFileVersion(userId, plan.name(), WorkspaceReader.SKILL_FILE);
        log.info("upload_skill_zip: skill {} ({} files, {} skipped) → user {}",
            plan.name(), sync.files().size(), sync.skipped().size(), userId);
        return new ZipUploadOutcome(plan.name(), plan.action(), sync.files(), sync.skipped(), version);
    }

    /**
     * 预校验 zip 包（只读，不写 agent_fs）：返回与真实安装同口径的结构化报告。
     *
     * <p>解析、命名、包内重名判断、逐文件规则全部复用 {@link #planSkillZip}，
     * 与 {@link #uploadSkillZip} 共用同一份解析结果，安装规则变化时校验结果自动同步。
     *
     * @param userId 目标用户（用于判断是否覆盖已有 L4、是否与包内公共技能重名）
     * @return 报告；包级解析失败也通过 {@code errors} 返回（HTTP 仍为 200）
     */
    public SkillValidationReport validateSkillZip(String userId, InputStream zipStream, String zipFileName) {
        if (!isValidUserId(userId)) {
            throw new IllegalArgumentException("无效的用户标识");
        }
        var plan = planSkillZip(userId, zipStream, zipFileName);
        return new SkillValidationReport(plan.valid(), plan.name(), plan.action(), plan.skillRoot(),
            List.copyOf(plan.errors()), List.copyOf(plan.warnings()),
            List.copyOf(plan.scan().files()), List.copyOf(plan.scan().skipped()));
    }

    /**
     * 解析 zip 安装包（解压 → 定位 SKILL.md → 命名 → 包内重名 → 逐文件扫描），
     * 返回完整计划而不抛业务异常，供上传（失败即抛）与预校验（收集为报告）共用。
     */
    private SkillPlan planSkillZip(String userId, InputStream zipStream, String zipFileName) {
        Path tmpDir = null;
        try {
            var zipBytes = SkillZipSupport.readZip(zipStream, MAX_ZIP_BYTES);
            if (!SkillZipSupport.hasValidZipSignature(zipBytes)) {
                return failedPlan("invalid_zip", "",
                    "上传的文件不是 zip 格式（缺少 zip 文件头），无法按安装包解析",
                    "确认上传的是 .zip 压缩包；把文件夹重新压缩为 zip 后再试");
            }
            Path tmpRoot = skillManageService != null ? skillManageService.getTempRootDir() : null;
            SkillZipSupport.verifyZipArchiveIntegrity(zipBytes, tmpRoot);
            if (tmpRoot != null) {
                Files.createDirectories(tmpRoot);
                tmpDir = Files.createTempDirectory(tmpRoot, "user-skill-validate-");
            } else {
                tmpDir = Files.createTempDirectory("user-skill-validate-");
            }
            try {
                SkillZipSupport.extractZip(zipBytes, tmpDir);
            } catch (java.util.zip.ZipException | java.io.EOFException e) {
                return failedPlan("invalid_zip", "",
                    "zip 文件损坏或不完整，解压失败：" + e.getMessage(),
                    "用标准 zip 工具重新压缩（确认文件未损坏、下载完整）后重试");
            }
            var located = SkillZipSupport.locateSkillRoot(tmpDir);
            if (located == null) {
                return failedPlan("missing_skill_md", "SKILL.md",
                    "Zip 包中未找到 SKILL.md 文件",
                    "把技能主文件命名为 SKILL.md，放在包根目录或一层包裹目录内（最多 4 层）后重新压缩");
            }
            var relRoot = tmpDir.relativize(located.skillRoot()).toString().replace('\\', '/');
            var skillRoot = relRoot.isEmpty() ? "." : relRoot;
            var resolved = resolveUploadSkillName(located, tmpDir, zipFileName);
            var existed = workspaceReader.hasUserSkill(userId, resolved.name());
            var errors = new ArrayList<SkillIssue>();
            var warnings = new ArrayList<SkillIssue>();
            warnings.addAll(resolved.warnings());
            if (!".".equals(skillRoot)) {
                warnings.add(new SkillIssue("wrapped_layout", skillRoot,
                    "zip 内技能根目录为 " + skillRoot + "，安装时会剥离外层目录，以该目录为技能根",
                    "无需修改；也可直接压缩技能目录本身以减少包裹层"));
            }
            if (!existed && hasPackageBaseline(resolved.name())) {
                errors.add(new SkillIssue("name_conflicts_with_package", "SKILL.md",
                    "技能名 '" + resolved.name() + "' 与包内公共技能重名",
                    "修改 SKILL.md frontmatter 的 name 或 zip 内目录名（改名）后重新上传；"
                        + "如需基于公共技能定制，请先用「从包内下发」再编辑"));
            }
            var scan = scanDirectory(located.skillRoot(), resolved.name());
            errors.addAll(scan.errors());
            warnings.addAll(scan.warnings());
            return new SkillPlan(resolved.name(), existed ? "updated" : "created", skillRoot,
                scan, errors, warnings);
        } catch (SkillZipSupport.SkillZipException e) {
            var path = "skill_md_encoding".equals(e.code()) ? WorkspaceReader.SKILL_FILE : "";
            return failedPlan(e.code(), path, e.getMessage(), e.fix());
        } catch (IOException e) {
            throw new IllegalStateException("Zip 解压失败: " + e.getMessage());
        } finally {
            SkillZipSupport.deleteRecursive(tmpDir);
        }
    }

    private static SkillPlan failedPlan(String code, String path, String message, String fix) {
        var emptyScan = new ScannedDirectory(Map.of(), Set.of(), List.of(), List.of(), List.of(), List.of());
        return new SkillPlan(null, null, null, emptyScan,
            List.of(new SkillIssue(code, path, message, fix)), List.of());
    }

    private record ResolvedSkillName(String name, List<SkillIssue> warnings) {}

    private static ResolvedSkillName resolveUploadSkillName(SkillZipSupport.LocatedSkill located,
                                                            Path tmpDir, String zipFileName) throws IOException {
        var name = SkillZipSupport.extractSkillName(located.skillMd());
        if (name != null && !name.isBlank() && !SkillZipSupport.isShellSafeSegment(name)) {
            throw new SkillZipSupport.SkillZipException("skill_name_unsafe",
                "SKILL.md frontmatter name '" + name + "' 包含不支持的字符（空白、路径分隔符或 shell 元字符）",
                "把 name 改为只含字母/数字/中文/连字符的名称（如 my-skill），或删除 name 让其回落到目录名");
        }
        var warnings = new ArrayList<SkillIssue>();
        if (name == null || name.isBlank()) {
            name = !located.skillRoot().equals(tmpDir)
                ? located.skillRoot().getFileName().toString()
                : SkillZipSupport.stripExtension(zipFileName, "zip");
            warnings.add(new SkillIssue("name_fallback", "SKILL.md",
                "SKILL.md 未声明 frontmatter name，安装时将使用 '" + name + "' 作为技能名",
                "在 SKILL.md frontmatter 增加 name 字段（建议与技能目录同名）以避免名称随文件名变化"));
        }
        name = SkillZipSupport.sanitizeSkillName(name);
        if (name == null || name.isBlank() || !isValidSkillName(name)) {
            throw new SkillZipSupport.SkillZipException("skill_name_invalid",
                "无效的 Skill 名称（不能为空、不能以 . 或 _ 开头、长度需 ≤128）",
                "把 SKILL.md frontmatter 的 name 或 zip 内技能目录名改为字母/数字/中文/连字符组合（如 my-skill）");
        }
        return new ResolvedSkillName(name, warnings);
    }

    /**
     * 以某目录为准，把技能整目录物化为该用户的 L4 版本（{@link #syncFromPackage} 与
     * {@link #uploadSkillZip} 共用）。
     *
     * <p>语义是<b>以源目录清单为准的全量替换</b>：源目录已不存在的旧文件（如换版后删掉的 scripts）
     * 会被差集清理，保证个人目录与源目录一致；任一环节失败都做 best-effort 回滚
     * （恢复旧内容、删除本次新建的键），不会留下“有 SKILL.md 缺资源”的半份覆盖。
     *
     * <p>文本解码走 {@link SkillZipSupport#decodeText}（UTF-8 优先、GBK 自动转码，用户分不清
     * 两者）；真正的二进制/未知编码（图片等）跳过并记入 {@code skipped}——KV 只存字符串，
     * 强行落库会损坏数据；SKILL.md 本身解不出文本必须显式拒绝。单文件上限只校验文本文件
     * （落 KV 的实际字节），资源文件只计入技能总大小。
     *
     * @param sourceDir 含 SKILL.md 的源目录（包内技能目录 或 zip 解压根目录）
     */
    private SyncOutcome materializeFromDirectory(String userId, String name, Path sourceDir) {
        var scan = scanDirectory(sourceDir, name);
        if (!scan.errors().isEmpty()) {
            throw asUploadException(scan.errors().get(0));
        }
        return applyScannedDirectory(userId, name, scan);
    }

    private static RuntimeException asUploadException(SkillIssue issue) {
        if ("content_too_large".equals(issue.code()) || "skill_total_too_large".equals(issue.code())) {
            return new ContentTooLargeException(issue.message());
        }
        return new IllegalArgumentException(issue.message());
    }

    /**
     * 扫描技能目录：读取文本文件、收集 fatal 问题与告警，不写任何存储。
     *
     * <p>规则与旧上传实现逐条一致（路径/元数据过滤、KV key 长度、总大小、单文件大小、
     * 文件数、SKILL.md 编码），区别只在“失败即抛”改为“全部收集”——上传取首个错误抛出，
     * 预校验原样下发，二者不会漂移。
     */
    private ScannedDirectory scanDirectory(Path sourceDir, String name) {
        Map<String, String> textFiles = new LinkedHashMap<>();
        var packagePaths = new LinkedHashSet<String>();
        var skipped = new ArrayList<String>();
        var files = new ArrayList<SkillFileEntry>();
        var errors = new ArrayList<SkillIssue>();
        var warnings = new ArrayList<SkillIssue>();
        long totalBytes = 0;
        boolean totalTooLarge = false;
        boolean skillMdPresent = false;
        boolean skillMdBinary = false;
        try (Stream<Path> stream = Files.walk(sourceDir)) {
            for (var path : stream.filter(Files::isRegularFile)
                    .sorted(java.util.Comparator.comparing(
                        p -> sourceDir.relativize(p).toString().replace('\\', '/')))
                    .toList()) {
                var rel = sourceDir.relativize(path).toString().replace('\\', '/');
                if (WorkspaceReader.SKILL_FILE.equals(rel)) {
                    skillMdPresent = true;
                }
                if (!isValidSkillFilePath(rel) || isMetadataFile(rel)) {
                    files.add(new SkillFileEntry(rel, Files.size(path), "ignored"));
                    continue;
                }
                var bytes = Files.readAllBytes(path);
                var size = bytes.length;
                if (!isValidSkillIdentity(name, rel)) {
                    files.add(new SkillFileEntry(rel, size, "invalid"));
                    errors.add(new SkillIssue("skill_key_too_long", rel,
                        "技能名与文件路径合计超过 " + MAX_SKILL_KEY_LENGTH + " 字符，安装会因 KV key 超长失败",
                        "缩短技能名或该文件路径（当前 " + (name.length() + rel.length())
                            + " 字符，上限 " + MAX_SKILL_KEY_LENGTH + "）"));
                    continue;
                }
                packagePaths.add(rel);
                totalBytes += size;
                if (totalBytes > MAX_SKILL_TOTAL_BYTES && !totalTooLarge) {
                    totalTooLarge = true;
                    errors.add(new SkillIssue("skill_total_too_large", "",
                        "技能所有文件总大小超过 " + (MAX_SKILL_TOTAL_BYTES / 1024 / 1024) + "MB",
                        "删除无关资源或压缩图片/数据文件，使总大小不超过 "
                            + (MAX_SKILL_TOTAL_BYTES / 1024 / 1024) + "MB"));
                }
                var content = SkillZipSupport.decodeText(bytes);
                if (content == null) {
                    if (WorkspaceReader.SKILL_FILE.equals(rel)) {
                        skillMdBinary = true;
                        files.add(new SkillFileEntry(rel, size, "invalid"));
                        continue;
                    }
                    skipped.add(rel);
                    files.add(new SkillFileEntry(rel, size, "skipped"));
                    warnings.add(new SkillIssue("binary_file_skipped", rel,
                        "该文件不是文本（图片/二进制），安装时会被跳过，不会写入用户技能",
                        "如该文件是运行必需资源，请改为文本内联；否则可删除以减小包体"));
                    continue;
                }
                if (content.getBytes(StandardCharsets.UTF_8).length > MAX_CONTENT_BYTES) {
                    files.add(new SkillFileEntry(rel, size, "invalid"));
                    errors.add(new SkillIssue("content_too_large", rel,
                        "文本文件超过单文件 " + (MAX_CONTENT_BYTES / 1024 / 1024) + "MB 上限",
                        "精简该文件内容，或把大段资料拆成多个文件/外链"));
                    continue;
                }
                files.add(new SkillFileEntry(rel, size, "ok"));
                textFiles.put(rel, content);
            }
        } catch (IOException e) {
            throw new IllegalStateException("读取技能目录失败: " + e.getMessage());
        }
        if (skillMdBinary) {
            errors.add(new SkillIssue("skill_md_encoding", WorkspaceReader.SKILL_FILE,
                WorkspaceReader.SKILL_FILE + " 既不是 UTF-8 也不是 GBK 文本（二进制/未知编码文件不允许）",
                "用 UTF-8 或 GBK 文本格式重新保存 SKILL.md 后重新打包"));
        } else if (!textFiles.containsKey(WorkspaceReader.SKILL_FILE) && !skillMdPresent) {
            errors.add(new SkillIssue("missing_skill_md", WorkspaceReader.SKILL_FILE,
                "技能缺少 " + WorkspaceReader.SKILL_FILE,
                "在技能根目录放置 SKILL.md 主文件（含 frontmatter name/description）"));
        }
        if (textFiles.size() > MAX_SYNC_FILES) {
            errors.add(new SkillIssue("skill_files_too_many", "",
                "技能文本文件数量超过 " + MAX_SYNC_FILES + " 个，安装会因 KV 写入过多失败",
                "删除无关文件（依赖目录/示例数据），使文本文件不超过 " + MAX_SYNC_FILES + " 个"));
        }
        return new ScannedDirectory(textFiles, packagePaths, skipped, files, errors, warnings);
    }

    /** 把扫描结果物化为用户 L4 技能（全量替换 + 失败回滚）；调用方保证 {@code scan} 无 fatal 问题 */
    private SyncOutcome applyScannedDirectory(String userId, String name, ScannedDirectory scan) {
        Map<String, String> sourceFiles = new LinkedHashMap<>(scan.textFiles());

        // 物化前取 L4 现有文件的“相对路径 → 内容”快照：既用于差集清理，也用于失败回滚
        Map<String, String> previous = new LinkedHashMap<>();
        for (var rel : workspaceReader.listUserSkills(userId).getOrDefault(name, List.of())) {
            var old = workspaceReader.readUserSkillFile(userId, name, rel);
            if (old != null) {
                previous.put(rel, old);
            }
        }

        // SKILL.md 先写：主文件失败即整体失败（回滚后不留半份覆盖，无 SKILL.md 的目录不算技能）
        var orderedFiles = new LinkedHashMap<String, String>();
        var skillMd = sourceFiles.remove(WorkspaceReader.SKILL_FILE);
        orderedFiles.put(WorkspaceReader.SKILL_FILE, skillMd);
        orderedFiles.putAll(sourceFiles);
        var written = new ArrayList<String>();
        var removed = new ArrayList<String>();
        try {
            for (var entry : orderedFiles.entrySet()) {
                if (!workspaceReader.writeUserSkillFile(userId, name, entry.getKey(), entry.getValue())) {
                    throw new IllegalStateException("写入失败: " + entry.getKey() + "（KV " + namespaceHint() + "）");
                }
                written.add(entry.getKey());
            }
            // 差集清理：源目录已不存在的旧文件必须删掉，否则个人版本 ≠ 源目录（旧 scripts 仍被 L4 覆盖可见）
            for (var rel : previous.keySet()) {
                if (scan.packagePaths().contains(rel)) {
                    continue;
                }
                if (!workspaceReader.deleteUserSkillFile(userId, name, rel)) {
                    throw new IllegalStateException(
                        "清理源目录已不存在的旧文件失败: " + rel + "（KV " + namespaceHint() + "）");
                }
                removed.add(rel);
            }
        } catch (RuntimeException e) {
            rollbackSync(userId, name, previous, written, removed);
            throw e;
        }
        // 个人版本已重建：清除删除标记，否则沙箱回写侧会一直跳过该技能；并置管理面写入栅栏，
        // 避免同代容器内旧副本在下次 call 结束时把刚物化的版本改回容器版本
        if (!workspaceReader.clearUserSkillDeletion(userId, name)) {
            throw new IllegalStateException("物化成功但删除标记清除失败（KV " + namespaceHint() + "）");
        }
        if (!workspaceReader.markUserSkillAdminOverride(userId, name)) {
            throw new IllegalStateException("物化成功但管理面写入栅栏写入失败（KV " + namespaceHint() + "）");
        }
        // 重新物化即恢复启用（上传/下发后默认启用）
        if (!workspaceReader.clearUserSkillDisabled(userId, name)) {
            throw new IllegalStateException("物化成功但启停标记清除失败（KV " + namespaceHint() + "）");
        }
        log.info("materialize_skill: skill {} ({} files, {} skipped) → user {}",
            name, orderedFiles.size(), scan.skipped().size(), userId);
        return new SyncOutcome(new ArrayList<>(orderedFiles.keySet()), scan.skipped());
    }

    /**
     * 下发中途失败时的 best-effort 回滚：恢复旧内容、删除本次新建的键、还原被差集删掉的旧文件。
     * 回滚自身的失败只告警（原始异常才是要上报给调用方的原因），但逐键记录便于人工核对。
     */
    private void rollbackSync(String userId, String name, Map<String, String> previous,
                              List<String> written, List<String> removed) {
        for (var rel : written) {
            var old = previous.get(rel);
            try {
                if (old != null) {
                    if (!workspaceReader.writeUserSkillFile(userId, name, rel, old)) {
                        log.warn("sync_from_package rollback: 恢复 {} 失败（user {} skill {}）", rel, userId, name);
                    }
                } else if (!workspaceReader.deleteUserSkillFile(userId, name, rel)) {
                    log.warn("sync_from_package rollback: 删除新建键 {} 失败（user {} skill {}）", rel, userId, name);
                }
            } catch (Exception e) {
                log.warn("sync_from_package rollback: {} 回滚异常: {}", rel, e.getMessage());
            }
        }
        for (var rel : removed) {
            var old = previous.get(rel);
            if (old == null) {
                continue;
            }
            try {
                if (!workspaceReader.writeUserSkillFile(userId, name, rel, old)) {
                    log.warn("sync_from_package rollback: 还原被清理的 {} 失败（user {} skill {}）", rel, userId, name);
                }
            } catch (Exception e) {
                log.warn("sync_from_package rollback: {} 还原异常: {}", rel, e.getMessage());
            }
        }
        log.warn("sync_from_package rollback: user {} skill {} 已回滚 {} 个写入 / {} 个删除",
            userId, name, written.size(), removed.size());
    }


    // ==================== 包内（L2）基线 ====================

    /**
     * 包内是否存在同名技能（删除覆盖后会回落到的基线）。
     *
     * <p>判定口径与 {@link #syncFromPackage} / 框架技能判定一致：目录内必须有 SKILL.md。
     * 只判断目录存在会把“无 SKILL.md 的目录”标成有基线，删除后实际回落不到任何技能，
     * 调试页与删除提示都会与事实不符。
     */
    public boolean hasPackageBaseline(String name) {
        if (!isValidSkillName(name)) {
            return false;
        }
        var dir = skillManageService.resolveSkillDir(name);
        return dir != null && Files.isRegularFile(dir.resolve(WorkspaceReader.SKILL_FILE));
    }

    /** 包内技能的文件相对路径列表（无此技能返回空列表） */
    public List<String> packageSkillFiles(String name) {
        var files = new ArrayList<String>();
        if (!isValidSkillName(name)) {
            return files;
        }
        var dir = skillManageService.resolveSkillDir(name);
        if (dir == null || !Files.isDirectory(dir)) {
            return files;
        }
        try (Stream<Path> stream = Files.walk(dir)) {
            for (var path : stream.filter(Files::isRegularFile).toList()) {
                var rel = dir.relativize(path).toString().replace('\\', '/');
                if (isMetadataFile(rel)) {
                    continue;
                }
                files.add(rel);
            }
        } catch (IOException e) {
            log.warn("package_skill_files failed for {}: {}", name, e.getMessage());
        }
        java.util.Collections.sort(files);
        return files;
    }

    /** 读取包内技能文件内容；不存在返回 null（路径越界返回 null） */
    public String readPackageSkillFile(String name, String relPath) {
        if (!isValidSkillName(name) || !isValidSkillFilePath(relPath)) {
            return null;
        }
        var dir = skillManageService.resolveSkillDir(name);
        if (dir == null) {
            return null;
        }
        var root = dir.normalize();
        var target = root.resolve(relPath).normalize();
        if (!target.startsWith(root) || !Files.isRegularFile(target)) {
            return null;
        }
        try {
            // 文本 UTF-8 优先、GBK 兜底（兼容历史 GBK 包内技能）；二进制返回 null（调用方跳过）
            return SkillZipSupport.decodeText(Files.readAllBytes(target));
        } catch (IOException e) {
            log.warn("read_package_skill_file failed for {}/{}: {}", name, relPath, e.getMessage());
            return null;
        }
    }

    // ==================== 内部方法 ====================

    /** 元数据/隐藏文件：任一路径段以 . 或 _ 开头（.skill-states.json / .archive / _drafts） */
    private static boolean isMetadataFile(String relPath) {
        for (var segment : relPath.replace('\\', '/').split("/")) {
            if (segment.startsWith(".") || segment.startsWith("_")) {
                return true;
            }
        }
        return false;
    }

    /** 日志用命名空间提示（agent 名缺失时说明回落形态） */
    private String namespaceHint() {
        return (agentName == null || agentName.isBlank())
            ? "agents/{agent}/users/{uid}/skills，agent 名未配置→裸 userId"
            : "agents/" + agentName + "/users/{uid}/skills";
    }
}
