package io.agentmanager.framework.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties(prefix = "agent")
public record AgentManagerProperties(
    LLMConfig llm,
    ServerConfig server,
    CheckpointConfig checkpoint,
    @DefaultValue("/config") String configDir,
    @DefaultValue("") String workspaceDir,
    CleanupConfig cleanup,
    FileConfig file,
    SseConfig sse,
    HarnessConfig harness,
    AgentProtocolSettings agentProtocol
) {

    /**
     * 显式绑定构造器：record 新增 agentProtocol 组件后出现两个构造器（下方保留一个
     * 兼容旧按位构造的兼容构造器），Spring Boot 的属性 Binder 在多构造器时要求以
     * {@code @ConstructorBinding} 指定绑定入口，缺注解会在启动期绑定失败。
     */
    @ConstructorBinding
    public AgentManagerProperties {
    }

    /**
     * 兼容旧 9 参构造器（不参与属性绑定，仅供既有测试按位置传参构造，
     * 与 HistoryConfig javadoc 记载的「加组件波及全部按位构造测试」问题同源）：
     * 协议配置缺省为默认值（enabled=false，存量行为零变化）。
     */
    public AgentManagerProperties(
        LLMConfig llm,
        ServerConfig server,
        CheckpointConfig checkpoint,
        String configDir,
        String workspaceDir,
        CleanupConfig cleanup,
        FileConfig file,
        SseConfig sse,
        HarnessConfig harness
    ) {
        this(llm, server, checkpoint, configDir, workspaceDir, cleanup, file, sse, harness,
            AgentProtocolSettings.defaults());
    }

    /**
     * 工作区基目录：AGENT_WORKSPACE_DIR 优先；未配置时回落到 configDir。
     * 平台部署场景下 configDir 为只读的 OAF 包挂载点，工作区须落在独立可写卷。
     */
    public String resolvedWorkspaceBaseDir() {
        if (workspaceDir != null && !workspaceDir.isBlank()) {
            return workspaceDir;
        }
        return resolvedConfigDir();
    }

    /**
     * writeBounded spool 目录（s3 后端未知长度流先落盘计数再单 PUT，issue #345）：
     * 显式配置优先，回落 {@code {workspaceBase}/tmp/file-transfer}。
     * <b>不用 /tmp</b>——业务 Pod /tmp 不可写实测（Permission denied），workspace 卷可写。
     */
    public String resolvedSpoolDir() {
        var configured = file().spoolDir();
        if (configured != null && !configured.isBlank()) {
            return configured;
        }
        return java.nio.file.Path.of(resolvedWorkspaceBaseDir(), "tmp", "file-transfer").toString();
    }

    /** 解析后的配置目录：显式配置优先；未配置则按 OS 选默认值（Linux /config；Windows %LOCALAPPDATA%/agent-framework/config） */
    public String resolvedConfigDir() {
        if (configDir != null && !configDir.isBlank()) {
            return configDir;
        }
        // 未配置时按 OS 选默认路径
        if (System.getProperty("os.name", "").toLowerCase().contains("win")) {
            var localAppData = System.getenv("LOCALAPPDATA");
            if (localAppData != null && !localAppData.isBlank()) {
                return localAppData + "\\agent-framework\\config";
            }
            var userProfile = System.getenv("USERPROFILE");
            if (userProfile != null && !userProfile.isBlank()) {
                return userProfile + "\\AppData\\Local\\agent-framework\\config";
            }
            return "C:\\agent-framework\\config";
        }
        return "/config";
    }

    public record LLMConfig(
        @DefaultValue("") String apiKey,
        @DefaultValue("") String modelId,
        @DefaultValue("") String baseUrl,
        @DefaultValue("openai") String provider,
        @DefaultValue("0.7") double temperature,
        @DefaultValue("4096") int maxTokens,
        @DefaultValue("120") int timeout,
        @DefaultValue("true") boolean enableThinking,
        @DefaultValue("0") int contextLength,
        /** 推理强度（reasoning_effort）；空 = 不下发，由端点默认行为决定（方言映射见 ChatModelFactory） */
        @DefaultValue("") String reasoningEffort,
        /** 频率惩罚；null = 不下发。绑定空串时 Spring 转为 null（env 未配置即不下发） */
        Double frequencyPenalty,
        @DefaultValue("without_tools") String structuredOutputMode
    ) {
        @ConstructorBinding
        public LLMConfig {
            structuredOutputMode = StructuredOutputMode.resolve(structuredOutputMode).wireValue();
        }

        public LLMConfig(
            String apiKey,
            String modelId,
            String baseUrl,
            String provider,
            double temperature,
            int maxTokens,
            int timeout,
            boolean enableThinking,
            int contextLength,
            String reasoningEffort,
            Double frequencyPenalty
        ) {
            this(apiKey, modelId, baseUrl, provider, temperature, maxTokens, timeout,
                enableThinking, contextLength, reasoningEffort, frequencyPenalty,
                StructuredOutputMode.WITHOUT_TOOLS.wireValue());
        }
    }

    public record ServerConfig(
        @DefaultValue("0.0.0.0") String host,
        @DefaultValue("8100") int port
    ) {}

    public record CheckpointConfig(
        @DefaultValue("jdbc:mysql://127.0.0.1:3307/agent_manager_test") String jdbcUrl,
        @DefaultValue("agent_manager") String username,
        @DefaultValue("Agent@Manager2026") String password,
        @DefaultValue("") String dbName,
        @DefaultValue("") String tablePrefix
    ) {
        @ConstructorBinding
        public CheckpointConfig {
            tablePrefix = tablePrefix == null ? "" : tablePrefix;
        }

        public CheckpointConfig(String jdbcUrl, String username, String password, String dbName) {
            this(jdbcUrl, username, password, dbName, "");
        }
        /**
         * 实际使用的数据库名：显式配置 CHECKPOINT_DB_NAME 时优先；
         * 未配置则从 CHECKPOINT_JDBC_URL 自动解析（去 query 参数，取最后一个 '/' 之后），
         * 保证 agent_state 与 agent_fs 始终落在同一数据库。
         */
        public String resolvedDbName() {
            if (dbName != null && !dbName.isBlank()) {
                return dbName;
            }
            var url = jdbcUrl;
            int q = url.indexOf('?');
            if (q != -1) {
                url = url.substring(0, q);
            }
            int scheme = url.indexOf("://");
            int slash = url.lastIndexOf('/');
            // 仅当 '/' 出现在协议之后 (host:port/db 结构) 才视为库名
            if (scheme != -1 && slash > scheme + 2 && slash < url.length() - 1) {
                return url.substring(slash + 1);
            }
            return "agent_manager_test";
        }
    }

    /**
     * 清理与租约配置（无状态单次流架构，见 stateless-single-stream-plan O2/O3）。
     * 环境变量前缀：AGENT_CLEANUP_*（如 AGENT_CLEANUP_CONFIRM_TTL_MINUTES）。
     * 下方 canonical 构造的 {@code @ConstructorBinding} 必须保留：存在 5 参兼容构造时
     * 嵌套 record 双构造让 Binder 无法选择绑定入口，会静默回退全默认值——本组 env
     * （confirm TTL、turn 租约 TTL/续租、audit/session retention、skillCacheGc、
     * sandboxBindingRetentionDays，即 AGENT_CLEANUP_* 与
     * AGENT_CLEANUP_SANDBOX_BINDING_RETENTION_DAYS 全家）全部永不生效
     * （与顶层 record 同因，2026-11-06 实测先例）。
     */
    public record CleanupConfig(
        /** confirm_context 有效时长（分钟），默认 30 */
        @DefaultValue("30") int confirmTtlMinutes,
        /** turn_lease 租约 TTL（秒），默认 60 */
        @DefaultValue("60") int turnLeaseTtlSeconds,
        /** turn 续租间隔（秒），默认 20 */
        @DefaultValue("20") int turnLeaseRenewSeconds,
        /** 工具审计日志保留天数，默认 30 */
        @DefaultValue("30") int auditRetentionDays,
        /** agent_state/agent_fs 会话记录保留天数，默认 30 */
        @DefaultValue("30") int sessionRetentionDays,
        /**
         * 宿主 {@code .skills-cache} 过期 scope 目录 GC 开关（默认 true）。
         * SDK MarketplaceStager 只回收当前 scope 内的孤儿，跨 scope 目录永不清理——本项按龄清扫，
         * 防止宿主工作区随会话数无限膨胀（工作区为 Pod 本地缓存，可安全回收、下轮重新 stage）。
         */
        @DefaultValue("true") boolean skillCacheGcEnabled,
        /** 宿主 {@code .skills-cache} scope 目录保留天数（默认 2；≤0 视为关闭） */
        @DefaultValue("2") int skillCacheRetentionDays,
        /**
         * 宿主 {@code .skills-cache} 容量上限（MB，默认 5120=5GB；≤0 视为关闭，P1 护栏）。
         * 按龄保留期是时间护栏，会话量大时 2 天窗口内仍可能写满宿主盘（66MB/会话 scope）——
         * 超限时 GC 按「子树最新 mtime 最旧优先」逐目录删除直至回落限内，与保留期规则叠加。
         */
        @DefaultValue("5120") int skillCacheMaxTotalMb,
        /**
         * 沙箱绑定行保留天数（{@code AGENT_CLEANUP_SANDBOX_BINDING_RETENTION_DAYS}，默认 7，
         * sandbox-pool-opensandbox-design §4.1.2）：expires_at 过期超窗的绑定行必然已被服务端
         * GC，删除无需 probe；受影响用户 binding_count 锚行锁内重算，空锚行一并删除
         */
        @DefaultValue("7") int sandboxBindingRetentionDays
    ) {
        /** 绑定入口消歧（见 record javadoc）：嵌套 record 双构造必须以 @ConstructorBinding 指定
         * （2026-11-06 丢失绑定事故的根因形状；Binder 回归测试兜底。评审曾提议移除本构造器，
         * 但 src/test 存在 16 处调用方——非死代码，维持现状） */
        @ConstructorBinding
        public CleanupConfig {
        }

        /** 兼容构造器（测试侧 5 参简写调用方）：技能缓存 GC 取默认（启用 / 保留 2 天 / 上限 5GB），沙箱绑定保留取默认 7 天 */
        public CleanupConfig(int confirmTtlMinutes, int turnLeaseTtlSeconds, int turnLeaseRenewSeconds,
                             int auditRetentionDays, int sessionRetentionDays) {
            this(confirmTtlMinutes, turnLeaseTtlSeconds, turnLeaseRenewSeconds, auditRetentionDays,
                sessionRetentionDays, true, 2, 5120, 7);
        }
    }

    /**
     * 文件上传/下载配置（file-upload-download-plan 设计文档）。
     * 环境变量：FILE_* / FILE_STORAGE_*（见 application.yml 绑定）。
     */
    public record FileConfig(
        /** 上传端点开关（false 时 403） */
        @DefaultValue("true") boolean uploadEnabled,
        /**
         * 单文件大小上限（MB）。
         * 守护不变量（issue #345）：必须保持 < presentMaxMb——非沙箱无 Shell（文件源只有
         * ≤本上限的上传件与 write_file 的 LLM 输出），present 的 byte[] 整读才是安全的；
         * 本上限反超 present 上限会让「再 present 大上传件」复现先读后拒的 OOM 路径。
         */
        @DefaultValue("20") int uploadMaxMb,
        /** 每 user_key pending 未消费文件数上限（软限制） */
        @DefaultValue("20") int uploadMaxPending,
        /** MIME 白名单（逗号分隔，支持 * 通配） */
        @DefaultValue(FileConfig.DEFAULT_UPLOAD_ALLOWED_MIME) String uploadAllowedMime,
        /** 图片内联单文件大小上限（MB），超限降级路径提示 */
        @DefaultValue("5") int imageMaxMb,
        /** 图片内联总字节预算（MB），多图叠加超限降级路径提示 */
        @DefaultValue("15") int imageInlineTotalMb,
        /**
         * present_file 工具产出文件大小上限（MB）。
         * 守护不变量（issue #345）：必须保持 > uploadMaxMb（依据见 uploadMaxMb 注释）。
         * 提顶仅需配置变更（writeBounded 已使交付通道堆占用恒定），另议。
         */
        @DefaultValue("50") int presentMaxMb,
        /** 下载端点开关（false 时 403） */
        @DefaultValue("true") boolean downloadEnabled,
        /** upload 文件保留天数（P2 清理） */
        @DefaultValue("7") int retentionDays,
        /** 存储后端类型：local / s3 */
        @DefaultValue("local") String storageType,
        /** local 后端根目录（K8s 下挂 platform-data PVC subPath files/） */
        @DefaultValue("/data/files") String storageLocalDir,
        /** s3 后端 endpoint（MinIO/Ceph RGW/OSS S3 网关） */
        @DefaultValue("") String storageS3Endpoint,
        /** s3 后端 accessKey（敏感，.env.secrets） */
        @DefaultValue("") String storageS3AccessKey,
        /** s3 后端 secretKey（敏感，.env.secrets） */
        @DefaultValue("") String storageS3SecretKey,
        /** s3 后端 bucket */
        @DefaultValue("agent-files") String storageS3Bucket,
        /** present_url 外部交付物 URL 前缀白名单（逗号分隔，防 SSRF；空=禁用外部交付） */
        @DefaultValue("") String externalUrlPrefixes,
        /** writeBounded spool 目录（s3 后端落盘计数用；空=回落 {workspaceBase}/tmp/file-transfer） */
        @DefaultValue("") String spoolDir,
        @DefaultValue("true") boolean autoPresentOutputs,
        @DefaultValue("outputs") String autoPresentOutputsDir,
        @DefaultValue("10") int autoPresentMaxFilesPerTurn,
        @DefaultValue("") String storageS3Prefix,
        @DefaultValue("") String storageS3Region
    ) {

        /**
         * 显式绑定入口：FileConfig 出现两个构造器（下方兼容旧按位构造）后，Spring Boot 的
         * Binder 要求以 {@code @ConstructorBinding} 指定绑定入口（与外层 record 同款处理），
         * 缺注解会在绑定期 NoSuchElement（S3EnvBindingTest 锁住该链路）。
         */
        @ConstructorBinding
        public FileConfig {
        }

        /**
         * 兼容旧 16 参构造器（仅供既有测试按位置传参构造，与外层 AgentManagerProperties
         * 9 参兼容构造器同源——「加组件波及全部按位构造测试」，HistoryConfig javadoc 记载）：
         * spoolDir 缺省空（resolvedSpoolDir 回落 workspaceBase 默认）。
         */
        public FileConfig(
            boolean uploadEnabled, int uploadMaxMb, int uploadMaxPending, String uploadAllowedMime,
            int imageMaxMb, int imageInlineTotalMb, int presentMaxMb, boolean downloadEnabled,
            int retentionDays, String storageType, String storageLocalDir,
            String storageS3Endpoint, String storageS3AccessKey, String storageS3SecretKey,
            String storageS3Bucket, String externalUrlPrefixes
        ) {
            this(uploadEnabled, uploadMaxMb, uploadMaxPending, uploadAllowedMime,
                imageMaxMb, imageInlineTotalMb, presentMaxMb, downloadEnabled,
                retentionDays, storageType, storageLocalDir,
                storageS3Endpoint, storageS3AccessKey, storageS3SecretKey,
                storageS3Bucket, externalUrlPrefixes, "", true, "outputs", 10, "", "");
        }

        public FileConfig(
            boolean uploadEnabled, int uploadMaxMb, int uploadMaxPending, String uploadAllowedMime,
            int imageMaxMb, int imageInlineTotalMb, int presentMaxMb, boolean downloadEnabled,
            int retentionDays, String storageType, String storageLocalDir,
            String storageS3Endpoint, String storageS3AccessKey, String storageS3SecretKey,
            String storageS3Bucket, String externalUrlPrefixes, String spoolDir
        ) {
            this(uploadEnabled, uploadMaxMb, uploadMaxPending, uploadAllowedMime,
                imageMaxMb, imageInlineTotalMb, presentMaxMb, downloadEnabled,
                retentionDays, storageType, storageLocalDir,
                storageS3Endpoint, storageS3AccessKey, storageS3SecretKey,
                storageS3Bucket, externalUrlPrefixes, spoolDir, true, "outputs", 10, "", "");
        }

        public FileConfig(
            boolean uploadEnabled, int uploadMaxMb, int uploadMaxPending, String uploadAllowedMime,
            int imageMaxMb, int imageInlineTotalMb, int presentMaxMb, boolean downloadEnabled,
            int retentionDays, String storageType, String storageLocalDir,
            String storageS3Endpoint, String storageS3AccessKey, String storageS3SecretKey,
            String storageS3Bucket, String externalUrlPrefixes, String spoolDir,
            boolean autoPresentOutputs, String autoPresentOutputsDir, int autoPresentMaxFilesPerTurn
        ) {
            this(uploadEnabled, uploadMaxMb, uploadMaxPending, uploadAllowedMime,
                imageMaxMb, imageInlineTotalMb, presentMaxMb, downloadEnabled,
                retentionDays, storageType, storageLocalDir,
                storageS3Endpoint, storageS3AccessKey, storageS3SecretKey,
                storageS3Bucket, externalUrlPrefixes, spoolDir,
                autoPresentOutputs, autoPresentOutputsDir, autoPresentMaxFilesPerTurn, "", "");
        }

        public String normalizedStorageS3Prefix() {
            return SkillStorageProperties.normalizePrefix(storageS3Prefix);
        }

        public String normalizedStorageS3Region() {
            return storageS3Region == null ? "" : storageS3Region.trim();
        }

        /** 解析外部交付 URL 白名单为列表（去空白、去尾斜杠、忽略空项） */
        public java.util.List<String> externalUrlPrefixList() {
            if (externalUrlPrefixes == null || externalUrlPrefixes.isBlank()) {
                return java.util.List.of();
            }
            return java.util.Arrays.stream(externalUrlPrefixes.split(","))
                .map(String::trim)
                .map(s -> s.replaceAll("/+$", ""))
                .filter(s -> !s.isEmpty())
                .toList();
        }
        /**
         * 默认 MIME 白名单：图片/文本/PDF/Office 之外放行 zip（OAF 配置包经 📎 上传后注入
         * 工作区，助手凭路径调 upload_package 发布）；x-zip-compressed 兼容 Windows 浏览器。
         * 与 application.yml 的 FILE_UPLOAD_ALLOWED_MIME env 默认值保持同步。
         */
        public static final String DEFAULT_UPLOAD_ALLOWED_MIME =
            "image/*,text/plain,text/markdown,text/csv,text/html,"
                + "multipart/related,application/x-mimearchive,application/pdf,"
                + "application/vnd.openxmlformats-officedocument.*,application/vnd.ms-*,"
                + "application/msword,application/zip,application/x-zip-compressed";

        /** 解析后的存储目录：显式配置优先；未配置则按 OS 选默认值 */
        public String resolvedStorageLocalDir() {
            if (storageLocalDir != null && !storageLocalDir.isBlank()) {
                return storageLocalDir;
            }
            // 跨平台默认值
            if (System.getProperty("os.name", "").toLowerCase().contains("win")) {
                var localAppData = System.getenv("LOCALAPPDATA");
                if (localAppData != null && !localAppData.isBlank()) {
                    return localAppData + "\\agent-framework\\files";
                }
                var userProfile = System.getenv("USERPROFILE");
                if (userProfile != null && !userProfile.isBlank()) {
                    return userProfile + "\\AppData\\Local\\agent-framework\\files";
                }
                return "C:\\agent-framework\\files";
            }
            return "/data/files";
        }
    }

    /**
     * Harness 运行时配置：ReAct 推理、LLM HTTP 超时、Memory、Compaction、HikariCP 连接池。
     * 环境变量前缀：AGENT_*（如 AGENT_REACT_MAX_ITERS），绑定见 application.yml agent.harness.* 节。
     * 默认值与参数化前的硬编码值一致，仅暴露可调性、不改变现有行为。
     */
    public record HarnessConfig(
        // ReAct 推理
        /** ReAct 推理最大轮次（SDK 默认 10，长流程需放宽） */
        @DefaultValue("20") int maxIters,
        // LLM API HTTP 超时（秒）
        /** LLM API 连接超时（秒） */
        @DefaultValue("30") int httpConnectTimeoutSeconds,
        /** LLM API 读超时（秒，长推理场景需更长） */
        @DefaultValue("180") int httpReadTimeoutSeconds,
        /** LLM API 写超时（秒） */
        @DefaultValue("30") int httpWriteTimeoutSeconds,
        // Memory
        /** 记忆总开关（AGENT_MEMORY_ENABLED）：false 时完全不装配记忆（hooks + 工具 + 沙箱门控） */
        @DefaultValue("true") boolean memoryEnabled,
        /** 记忆刷写节流间隔（分钟） */
        @DefaultValue("10") int memoryFlushThrottleMinutes,
        /** 记忆整合最大 token 数 */
        @DefaultValue("8000") int memoryConsolidationMaxTokens,
        /** 记忆整合最小间隔（分钟） */
        @DefaultValue("60") int memoryConsolidationMinGapMinutes,
        // Compaction
        /** 触发压缩的消息数阈值（与 token 阈值任一命中即压缩，0 = 关闭消息数触发） */
        @DefaultValue("30") int compactionTriggerMessages,
        /**
         * 触发压缩的 token 估算阈值（0 = 动态模式：模型上下文窗口 - reserved，
         * 模型未上报窗口时回退 SDK 默认 160k；>0 = 固定阈值）。
         * 用于 MCP 等单次返回大量内容的场景，避免 1~2 次调用就撑爆上下文。
         */
        @DefaultValue("80000") int compactionTriggerTokens,
        /** 动态 token 触发时预留给压缩请求（摘要 prompt + 输出）的窗口，仅 triggerTokens=0 生效 */
        @DefaultValue("20000") int compactionReservedTokens,
        /** 压缩后保留的消息数 */
        @DefaultValue("10") int compactionKeepMessages,
        /** 压缩前先刷写记忆 */
        @DefaultValue("true") boolean compactionFlushBeforeCompact,
        /** 压缩前先卸载大工具结果 */
        @DefaultValue("true") boolean compactionOffloadBeforeCompact,
        @DefaultValue("240000") String compactionSoftCapTokens,
        @DefaultValue("") String compactionModelId,
        @DefaultValue("") String compactionSummaryPrompt,
        @DefaultValue("true") boolean toolEvictionEnabled,
        @DefaultValue("80000") int toolEvictionMaxChars,
        @DefaultValue("2000") int toolEvictionPreviewChars,
        @DefaultValue("true") boolean planModeEnabled,
        @DefaultValue("true") boolean skillManageEnabled,
        @DefaultValue("false") boolean webSearchEnabled,
        // HikariCP
        /** DB 连接池最大连接数 */
        @DefaultValue("10") int dbPoolMaxSize,
        /** DB 连接池最小空闲连接 */
        @DefaultValue("2") int dbPoolMinIdle,
        /** DB 连接超时（毫秒） */
        @DefaultValue("30000") long dbPoolConnectionTimeoutMs,
        /** DB 空闲超时（毫秒） */
        @DefaultValue("600000") long dbPoolIdleTimeoutMs,
        /** DB 连接最大生命周期（毫秒） */
        @DefaultValue("1800000") long dbPoolMaxLifetimeMs,
        @DefaultValue("3") int modelMaxAttempts,
        @DefaultValue("2000") long modelRetryInitialBackoffMs,
        @DefaultValue("30000") long modelRetryMaxBackoffMs,
        @DefaultValue("") String httpVersion
    ) {
        @ConstructorBinding
        public HarnessConfig {
            httpVersion = httpVersion == null ? "" : httpVersion;
        }

        public HarnessConfig(
            int maxIters,
            int httpConnectTimeoutSeconds,
            int httpReadTimeoutSeconds,
            int httpWriteTimeoutSeconds,
            boolean memoryEnabled,
            int memoryFlushThrottleMinutes,
            int memoryConsolidationMaxTokens,
            int memoryConsolidationMinGapMinutes,
            int compactionTriggerMessages,
            int compactionTriggerTokens,
            int compactionReservedTokens,
            int compactionKeepMessages,
            boolean compactionFlushBeforeCompact,
            boolean compactionOffloadBeforeCompact,
            String compactionSoftCapTokens,
            String compactionModelId,
            String compactionSummaryPrompt,
            boolean toolEvictionEnabled,
            int toolEvictionMaxChars,
            int toolEvictionPreviewChars,
            boolean planModeEnabled,
            boolean skillManageEnabled,
            boolean webSearchEnabled,
            int dbPoolMaxSize,
            int dbPoolMinIdle,
            long dbPoolConnectionTimeoutMs,
            long dbPoolIdleTimeoutMs,
            long dbPoolMaxLifetimeMs
        ) {
            this(maxIters, httpConnectTimeoutSeconds, httpReadTimeoutSeconds, httpWriteTimeoutSeconds,
                memoryEnabled, memoryFlushThrottleMinutes, memoryConsolidationMaxTokens, memoryConsolidationMinGapMinutes,
                compactionTriggerMessages, compactionTriggerTokens, compactionReservedTokens, compactionKeepMessages,
                compactionFlushBeforeCompact, compactionOffloadBeforeCompact, compactionSoftCapTokens,
                compactionModelId, compactionSummaryPrompt, toolEvictionEnabled, toolEvictionMaxChars,
                toolEvictionPreviewChars, planModeEnabled, skillManageEnabled, webSearchEnabled,
                dbPoolMaxSize, dbPoolMinIdle, dbPoolConnectionTimeoutMs, dbPoolIdleTimeoutMs, dbPoolMaxLifetimeMs,
                3, 2000L, 30000L, "");
        }

        /** 代码默认值兜底：配置节缺失（如测试直接构造 props）时使用 */
        public static HarnessConfig defaults() {
            return new HarnessConfig(20, 30, 180, 30, true, 10, 8000, 60,
                30, 80000, 20000, 10, true, true, "240000", "", "",
                true, 80000, 2000, true, true, false,
                10, 2, 30000L, 600000L, 1800000L,
                3, 2000L, 30000L, "");
        }
    }

    /**
     * SSE 可靠传输配置（durable-sse-plan §3.3）。
     * 环境变量前缀：AGENT_SSE_*（如 AGENT_SSE_HEARTBEAT_SECONDS）
     */
    public record SseConfig(
            /** 心跳间隔（秒），默认 20。防止 Nginx/CDN 60s 读超时 */
            @DefaultValue("20") int heartbeatSeconds,
            /** EventBus Sinks 过期清理延迟（分钟），默认 5 */
            @DefaultValue("5") int sinksEvictionMinutes,
            /** EventBus Sinks 缓冲区大小，默认 256 */
            @DefaultValue("256") int sinksBufferSize,
            /** 观察者游标轮询间隔（毫秒），默认 300 */
            @DefaultValue("300") int tailPollMs
    ) {}

    /**
     * Agent Protocol（远程子 agent 服务端）配置组，绑定 agent.agent-protocol.*
     * （环境变量 AGENT_PROTOCOL_* / AGENT_REMOTE_*，见 travel-fulfillment
     * agent-protocol 设计 §6.2/§7/§8 member）。
     *
     * <p>自带 {@code @ConfigurationProperties} 注解：本 record 经 AgentProtocolConfig 的
     * {@code @EnableConfigurationProperties} 独立注册（协议关闭时也绑定，供状态透出），
     * 注册器要求被注册类型自身携带该注解。
     *
     * <p>默认 enabled=false：协议端点（/tasks*）不注册、AgentProtocolAuthFilter 不装配，
     * 存量服务零影响（验收断言 8）。
     *
     * <p>remoteConfirmTtlHours / remotePollSeconds / remoteHeadersJson 为 lead 端与
     * RemoteConfirmBridge（桥组件，后续里程碑）预留的语义槽位，member 侧当前只透出与落库。
     */
    @ConfigurationProperties(prefix = "agent.agent-protocol")
    public record AgentProtocolSettings(
        /** 协议总开关（AGENT_PROTOCOL_ENABLED），默认关闭 */
        @DefaultValue("false") boolean enabled,
        /** 服务间认证 token（AGENT_PROTOCOL_AUTH_TOKEN）：enabled=true 时必填，缺失启动即失败（fail-fast） */
        @DefaultValue("") String authToken,
        /** 本地 FS TaskStore 路径（AGENT_PROTOCOL_TASK_STORE）；agent_fs bean override 生效时不使用（§7 退化路径） */
        @DefaultValue("") String taskStore,
        /** 终态 TaskRecord 保留天数（AGENT_PROTOCOL_TASK_RETENTION_DAYS），默认 7 */
        @DefaultValue("7") int retentionDays,
        /** 远程确认挂起独立 TTL 小时数（AGENT_REMOTE_CONFIRM_TTL_HOURS，lead/Bridge 用），默认 24 */
        @DefaultValue("24") int remoteConfirmTtlHours,
        /** 远程任务快照轮询周期秒（AGENT_REMOTE_POLL_SECONDS，lead/Bridge 用），默认 5 */
        @DefaultValue("5") int remotePollSeconds,
        /** 远程子 agent 声明 headers JSON（AGENT_REMOTE_HEADERS_JSON，lead 用），member 侧不消费 */
        @DefaultValue("") String remoteHeadersJson,
        /** 远程 spawn 强制同步等待（AGENT_REMOTE_SPAWN_SYNC_WAIT，lead 用）：注入 SDK force_sync 属性，spawn 阻塞等子任务完成、结果确定性回流（设计 §16 实测发现）。默认开 */
        @DefaultValue("true") boolean remoteSpawnSyncWait,
        /** 强制同步等待秒数（AGENT_REMOTE_SPAWN_SYNC_WAIT_SECONDS），默认 120 */
        @DefaultValue("120") int remoteSpawnSyncWaitSeconds,
        /** 协议事件总线实现（AGENT_PROTOCOL_EVENT_BUS）：redis | memory，默认 redis——
         *  Redis 缺失/异常 fail-soft 降级内存（多副本设计 §18.3） */
        @DefaultValue("redis") String eventBus
    ) {
        /** 代码默认值兜底：配置节缺失或兼容构造器（测试直接构造）时使用 */
        public static AgentProtocolSettings defaults() {
            return new AgentProtocolSettings(false, "", "", 7, 24, 5, "", true, 120, "redis");
        }
    }
}
