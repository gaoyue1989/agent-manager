package io.agentmanager.framework.service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.yaml.snakeyaml.Yaml;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.agentmanager.framework.connector.ConnectorDefinition;
import io.agentmanager.framework.connector.ConnectorException;
import io.agentmanager.framework.connector.ConnectorMcpServerSpec;
import io.agentmanager.framework.connector.DynamicCompositeMcpClient;
import io.agentmanager.framework.connector.DynamicMcpTool;
import io.agentmanager.framework.mcp.ChatRequestHeaders;
import io.agentmanager.framework.mcp.DirectReturnMcpTool;
import io.agentmanager.framework.mcp.McpUserHeaderCustomizer;
import io.agentmanager.framework.mcp.ReconnectableMcpClientWrapper;
import io.agentmanager.framework.mcp.UserHeaderRule;
import io.agentmanager.framework.mcp.UserScopedMcpClientWrapper;
import io.agentmanager.framework.model.OafConfig;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.tool.mcp.McpClientBuilder;
import io.agentscope.core.tool.mcp.McpClientWrapper;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientSseClientTransport;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.client.transport.ServerParameters;
import io.modelcontextprotocol.client.transport.StdioClientTransport;
import io.modelcontextprotocol.spec.McpSchema;

/**
 * AgentScope 原生 MCP 工具注册。
 * 从 OAF mcp-configs/{server}/config.yaml 读取连接配置，
 * 使用 McpClientBuilder 构建并注册到 Toolkit。
 *
 * 工具命名遵循官方规范 mcp__{server}__{tool}，避免跨 server 同名冲突。
 * 支持 ActiveMCP.json 的 selectedTools 子集过滤（enabled:false 的工具不注册）。
 *
 * MCP Apps 扩展（阶段一）：
 * - config.yaml ui 段静态声明（ui.tools / ui.app_only / ui.csp）
 * - Tool._meta.ui.resourceUri 自动发现兜底（0.17.0 Tool.meta() 可读）
 * - app_only 工具不注册 Toolkit，但记录 ToolInfo（供代理校验 + /tools 标记）
 * - buildSyncClient() 构建独立 McpSyncClient 供 McpResourceProxy 使用
 */
@Service
public class McpToolRegistrar {
    private static final Logger log = LoggerFactory.getLogger(McpToolRegistrar.class);

    /** 支持的权限行为值（permissions.tools 声明） */
    private static final Set<String> PERMISSION_BEHAVIORS = Set.of("allow", "ask", "deny");

    /** reload 路径对 MCP 网络 IO（listTools/关闭连接）的单步阻塞上限（秒），防 server 挂起占住 reload 监视器 */
    static final long RELOAD_BLOCK_TIMEOUT_SECONDS = 10;

    /** ui:// 资源 scheme 前缀 */
    public static final String UI_SCHEME = "ui://";

    private final Path configDir;
    private final ObjectMapper mapper = new ObjectMapper();

    /** 已注册工具缓存: serverName + ":" + toolName -> ToolInfo（key 用原始工具名） */
    private final Map<String, ToolInfo> registeredTools = new ConcurrentHashMap<>();

    /** UI 映射缓存: serverName -> UiMapping（config.yaml ui 段解析结果） */
    private final Map<String, UiMapping> uiMappings = new ConcurrentHashMap<>();

    /** 工具权限行为缓存: serverName -> (toolName -> allow|ask|deny)（registerAll 时装载） */
    private final Map<String, Map<String, String>> toolPermissions = new ConcurrentHashMap<>();

    /** 只读 server 缓存: serverName -> read_only（registerAll 时装载） */
    private final Map<String, Boolean> readOnlyServers = new ConcurrentHashMap<>();
    /** 启动严格模式缓存: serverName -> required（config.yaml startup.required，默认 false=容错跳过） */
    private final Map<String, Boolean> startupRequired = new ConcurrentHashMap<>();

    /**
     * userHeaders 规则缓存: serverName -> UserHeaderRule（捕获名单来源，mcp-chat-header-forward-design §6.1）。
     * 装载点与 uiMappings 等同生命周期：registerOne 独立重读
     * config.yaml 装载，clearServer 移除。不得在 buildClient 里登记——reload swap-on-success
     * 顺序是 swap→clear→registerOne，build 时放入会被紧跟的 clearServer 抹掉且不再重装。
     */
    private final Map<String, UserHeaderRule> userHeaderRules = new ConcurrentHashMap<>();

    /** destructiveHint 缓存: serverName:toolName -> destructiveHint（buildToolInfo 时记录） */
    private final Map<String, Boolean> destructiveHints = new ConcurrentHashMap<>();

    /** 已注册连接跟踪: serverName -> McpClientWrapper（registerOne 成功后记录，reload 关闭旧连接用） */
    private final Map<String, McpClientWrapper> registeredWrappers = new ConcurrentHashMap<>();

    /**
     * 共享连接缓存: serverName -> ReconnectableMcpClientWrapper（per-session agent 隔离的配套层）。
     * 缓存可换芯句柄而非裸连接（issue #348 断联恢复）：单例 agent 与全部会话的 toolkit
     * 注册的都是同一句柄实例，服务端重启后看门狗对句柄 swap 换芯即全员自愈，免重注册。
     * 句柄是无状态引用（initialize 幂等、底层 McpAsyncClient 线程安全，字节码核对），
     * 多个 toolkit 注册同一句柄安全——一次物理连接服务 N 个会话实例。
     * 生命周期：只增不主动关；注册失败句柄毒化留缓存（sharedClient/看门狗原地换芯，
     * issue #417），仅 closed 终态句柄移出缓存；
     * {@link #evictSharedWrappers()}（reload build 前）清缓存后旧句柄仅被旧 toolkit 引用，
     * 由既有 reload 清理路径关闭。
     */
    private final Map<String, McpClientWrapper> sharedWrappers = new ConcurrentHashMap<>();

    /** per-server 换芯在途标记（防同 server 并发重建；看门狗与后续调用方共用此去重） */
    private final Map<String, java.util.concurrent.atomic.AtomicBoolean> rebuildInFlight = new ConcurrentHashMap<>();

    /**
     * 合成 server（issue #415，openviking-memory-integration-design §7）：server 名 → 声明与
     * 连接工厂。合成 server 不由 frontmatter mcpServers 声明/撤销（唯一入口是
     * OVK_MCP_SHARED_CONTEXT env 变更 + rollout——新 Pod 全新 registrar，注册表随 Pod
     * 生命周期，天然无跨世代残留），连接由程序化工厂构建（外部服务地址来自 env，无法走
     * 文件声明）。看门狗探测/换芯/补偿与 A 路径 reload 的「声明已删除」豁免均以此表为
     * 单一真相源。env 派生的可重建元数据（等同 rebuildInFlight 簿记，Pod 内存允许）；
     * 多副本各自持连接与「共享连接池 per-Pod」既有语义一致。
     *
     * <p>生命周期：registerSyntheticClient 无条件登记（注册失败毒化句柄但保留工厂，
     * 看门狗换芯/补偿复活）；{@link #evictSharedWrappers()}（B 路径 build 前）不清本表
     * ——build 失败回滚窗口内旧 agent 的合成句柄仍可被看门狗自愈，与 declared 的
     * compensate 兜底对称；同名未声明时工厂闭包 env 派生、世代间等价，残留无害。
     * 名字被 frontmatter 转为声明时由 reloadAgent 代际收口移除（{@link
     * #removeSyntheticServers}）——guard 只挡新注入，残留共存会使注册表优先分流
     * 串台 declared 连接，必须显式清理。
     */
    record SyntheticServer(OafConfig.McpServerConfig config, Supplier<McpClientWrapper> factory) {}

    private final Map<String, SyntheticServer> syntheticRegistry = new ConcurrentHashMap<>();

    private final Object dynamicLock = new Object();
    private final Map<String, McpClientWrapper> dynamicClients = new ConcurrentHashMap<>();
    private final java.util.WeakHashMap<Toolkit, Map<String, String>> dynamicToolkitChecksums = new java.util.WeakHashMap<>();
    private final java.util.WeakHashMap<Toolkit, Map<String, List<String>>> dynamicToolkitTools = new java.util.WeakHashMap<>();
    private final Map<String, String> dynamicToolToServer = new ConcurrentHashMap<>();
    private final Map<String, ToolInfo> dynamicToolInfos = new ConcurrentHashMap<>();
    private final Set<String> dynamicServers = ConcurrentHashMap.newKeySet();

    private final io.agentmanager.framework.config.OafConfigHolder oafConfigHolder;

    @org.springframework.beans.factory.annotation.Autowired
    public McpToolRegistrar(io.agentmanager.framework.config.AgentManagerProperties props,
                            io.agentmanager.framework.config.OafConfigHolder oafConfigHolder) {
        this.configDir = Path.of(props.resolvedConfigDir());
        this.oafConfigHolder = oafConfigHolder;
    }

    public McpToolRegistrar(io.agentmanager.framework.config.AgentManagerProperties props) {
        this(props, null);
    }

    private Set<String> currentDeniedTools() {
        if (oafConfigHolder == null) {
            return Set.of();
        }
        var oaf = oafConfigHolder.get();
        if (oaf == null || oaf.deniedTools() == null || oaf.deniedTools().isEmpty()) {
            return Set.of();
        }
        var denied = new LinkedHashSet<String>();
        for (var tool : oaf.deniedTools()) {
            if (tool != null && !tool.isBlank()) {
                denied.add(tool.trim());
            }
        }
        return Set.copyOf(denied);
    }

    /**
     * 注册所有 MCP 服务器到 Toolkit。
     * 支持 config.yaml 的 permissions.read_only 强制只读（服务端未标注 readOnlyHint 时兜底）。
     * 支持 ActiveMCP.json 的 selectedTools 子集过滤。
     * 支持 config.yaml ui.app_only 声明（app_only 工具不注册，对 LLM 隐藏）。
     *
     * @param toolkit    目标 Toolkit
     * @param oafConfig  OAF 配置
     */
    public void registerAll(Toolkit toolkit, OafConfig oafConfig) {
        var servers = oafConfig.mcpServers();
        log.info("[MCP] starting registration: {} servers configured", servers.size());
        for (var mcp : servers) {
            registerOne(toolkit, mcp);
        }
    }

    /**
     * 共享连接入口：命中缓存直接复用；毒化句柄（注册失败标记，issue #417）先原地换芯
     * 再复用（{@link #rebuildSharedWrapper} per-server 单飞，失败留缓存走 fail-soft，
     * 下会话/看门狗重试）；closed 终态句柄移出缓存走全新构建；未命中构建并缓存
     * （并发同 server 只建一次）。包内开放（看门狗 compensate 复用同一构建/缓存/竞态语义）。
     * 注册失败路径（registerOne/registerSyntheticClient catch）只毒化不驱逐不 close——
     * 句柄可能正被存量会话 toolkit 引用，驱逐会脱管（看门狗自愈断链）且被后续
     * registeredWrappers.put 强杀（issue #417）。
     */
    McpClientWrapper sharedClient(OafConfig.McpServerConfig mcp) {
        var existing = sharedWrappers.get(mcp.server());
        if (existing instanceof ReconnectableMcpClientWrapper reconnectable) {
            if (reconnectable.isClosed()) {
                sharedWrappers.remove(mcp.server(), existing);
            } else if (reconnectable.poisoned()) {
                if (rebuildSharedWrapper(mcp.server(), mcp)) {
                    log.info("[MCP] poisoned shared client for '{}' rebuilt in place", mcp.server());
                }
            }
        }
        if (existing != null && sharedWrappers.get(mcp.server()) == existing) {
            log.info("[MCP] reusing shared client for server '{}'", mcp.server());
            return existing;
        }
        var built = buildClient(mcp);
        if (built == null) {
            return null;
        }
        var prev = sharedWrappers.putIfAbsent(mcp.server(), built);
        if (prev != null) {
            // 并发构建竞态：用先到者，后到者立即关闭（尚未被任何 toolkit 引用，close 安全）
            closeQuietly(built);
            return prev;
        }
        return built;
    }

    /** 清空共享连接缓存（reload build 前调用）：旧 wrapper 仅被旧 toolkit 引用，随旧实例清理路径关闭 */
    public void evictSharedWrappers() {
        var n = sharedWrappers.size();
        sharedWrappers.clear();
        if (n > 0) {
            log.info("[MCP] shared client cache evicted: {} wrapper(s) released to old toolkits", n);
        }
    }

    /**
     * 定向驱逐并关闭单个共享句柄（server 从 OAF 声明中移除时用，issue #348）。
     * CAS 语义：仅当缓存中仍是该 server 现存句柄时驱逐；句柄可能仍被存量会话
     * toolkit 引用，close 是刻意的——声明已删除，其连接应当下线。
     */
    public boolean evictSharedWrapper(String serverName) {
        var handle = sharedWrappers.remove(serverName);
        if (handle == null) {
            return false;
        }
        closeQuietly(handle);
        log.info("[MCP] shared client for server '{}' evicted and closed (declaration removed)", serverName);
        return true;
    }

    /** B 路径 reload 收尾：显式关闭旧世代句柄（clearServer 已 remove 跟踪，按引用直接关）。 */
    public void closeWrapperQuietly(McpClientWrapper wrapper) {
        closeQuietly(wrapper);
    }

    /**
     * 合成 MCP server 注册（openviking-memory-integration-design §7：OVK_MCP_SHARED_CONTEXT
     * 的唯一调用方是 HarnessAgentFactory）。与 registerOne 的差异在两处连接面——
     * ① 连接来源：声明式 config.yaml（connection 节）vs 程序化工厂（OpenViking /mcp +
     * 服务身份 Bearer，外部服务地址由平台注入 env 提供，无法走文件声明）；② server 级
     * 声明缓存按"无声明"缺省装载，但工具权限仍从包内
     * {@code mcp-configs/{server}/config.yaml} 的 permissions.tools 装载（permissions-only，
     * 与全部 MCP server 同源，openviking-memory-integration-design §7「permissions 全套
     * 复用」）。其余对齐 registerOne：句柄 {@code Reconnectable(UserScoped(base))} 进共享
     * 缓存（看门狗可换芯）、标准路径注册（mcp__{server}__ 前缀）、fail-soft（失败仅告警
     * 返回 null）。
     *
     * <p>注册失败句柄毒化留缓存（工厂保留在合成注册表，看门狗换芯/下周期补偿复活）；
     * frontmatter 已声明同名 server 时不应调用本方法（HarnessAgentFactory 注入守卫，
     * declared 声明优先）。
     *
     * @param baseFactory base 连接工厂，产物 = 已做 UserScoped 装饰的 base 连接（与
     *                    declared 路径 {@link #buildBaseClient} 产物形态对称）；注册与
     *                    rebuildSharedWrapper 换芯共用同一工厂，杜绝换芯后装饰丢失
     * @return 注册的 server 名（失败返回 null）
     */
    public String registerSyntheticClient(Toolkit toolkit, OafConfig.McpServerConfig mcp,
                                          Supplier<McpClientWrapper> baseFactory) {
        uiMappings.put(mcp.server(), UiMapping.empty());
        toolPermissions.put(mcp.server(), loadToolPermissions(mcp));
        userHeaderRules.put(mcp.server(), UserHeaderRule.EMPTY);
        readOnlyServers.put(mcp.server(), false);
        startupRequired.put(mcp.server(), false);
        // 注册表无条件登记（含注册失败路径）：看门狗探测/补偿的单一真相源
        syntheticRegistry.put(mcp.server(), new SyntheticServer(mcp, baseFactory));
        McpClientWrapper base;
        McpClientWrapper wrapper;
        try {
            base = baseFactory.get();
            if (base == null) {
                log.warn("[MCP] synthetic server '{}' base client build returned empty, skipped (fail-soft)",
                    mcp.server());
                return null;
            }
            wrapper = new ReconnectableMcpClientWrapper(mcp.server(), base);
        } catch (Exception e) {
            log.warn("[MCP] synthetic server '{}' base client build failed, skipped (fail-soft): {}",
                mcp.server(), e.getMessage());
            return null;
        }
        boolean settled = false;
        for (int attempt = 0; attempt < 4; attempt++) {
            var prev = sharedWrappers.putIfAbsent(mcp.server(), wrapper);
            if (prev == null) {
                settled = true;
                break;
            }
            if (prev instanceof ReconnectableMcpClientWrapper dead && dead.isClosed()) {
                if (sharedWrappers.replace(mcp.server(), prev, wrapper)) {
                    log.info("[MCP] synthetic server '{}' closed shared handle replaced with fresh build",
                        mcp.server());
                    settled = true;
                    break;
                }
                continue;
            }
            if (prev instanceof ReconnectableMcpClientWrapper reconnectable && reconnectable.poisoned()) {
                closeQuietly(wrapper);
                if (rebuildSharedWrapper(mcp.server(), mcp)) {
                    log.info("[MCP] synthetic server '{}' poisoned shared handle rebuilt in place", mcp.server());
                }
                wrapper = prev;
                settled = true;
                break;
            }
            log.info("[MCP] synthetic server '{}' already has a shared handle, reusing (rejected wrapper closed)",
                mcp.server());
            closeQuietly(wrapper);
            wrapper = prev;
            settled = true;
            break;
        }
        if (!settled) {
            closeQuietly(wrapper);
            var current = sharedWrappers.get(mcp.server());
            if (current == null || (current instanceof ReconnectableMcpClientWrapper dead && dead.isClosed())) {
                log.warn("[MCP] synthetic server '{}' CAS retry exhausted without live shared handle, skipped (fail-soft)",
                    mcp.server());
                return null;
            }
            if (current instanceof ReconnectableMcpClientWrapper reconnectable && reconnectable.poisoned()) {
                rebuildSharedWrapper(mcp.server(), mcp);
            }
            wrapper = current;
        }
        // 毒化比对基准快照（issue #493）：注册期间看门狗换芯后，旧连接的迟到失败不得毒化新 delegate
        var poisonTarget = wrapper instanceof ReconnectableMcpClientWrapper r ? r.delegate() : null;
        try {
            var deniedTools = currentDeniedTools();
            if (!deniedTools.isEmpty()) {
                registerFiltered(toolkit, wrapper, mcp.server(), null, UiMapping.empty(), false, Set.of(), deniedTools);
            } else {
                registerStandard(toolkit, wrapper, mcp.server());
                recordRegisteredTools(wrapper, mcp.server());
            }
            registeredWrappers.put(mcp.server(), wrapper);
            if (wrapper instanceof ReconnectableMcpClientWrapper reconnectable) {
                reconnectable.clearPoisonIfSame(poisonTarget);
            }
            log.info("[MCP] synthetic client registered: {} ({})", mcp.server(), wrapper);
            return mcp.server();
        } catch (Exception e) {
            // 驱逐改毒化（issue #417，同 registerOne）：句柄留缓存原地换芯，不再驱逐脱管
            // /泄漏（#353 同型的 fresh 孤儿随毒化语义消失——留缓存的句柄由看门狗换芯接管）
            if (wrapper instanceof ReconnectableMcpClientWrapper reconnectable) {
                if (reconnectable.isClosed()) {
                    sharedWrappers.remove(mcp.server(), wrapper);
                } else if (reconnectable.markPoisonedIfSame(poisonTarget)) {
                    log.warn("[MCP] synthetic server '{}' registration failed, poisoned shared client for in-place rebuild: {}",
                        mcp.server(), e.getMessage());
                } else {
                    log.warn("[MCP] synthetic server '{}' registration failed on superseded delegate, poison skipped: {}",
                        mcp.server(), e.getMessage());
                }
            }
            log.warn("[MCP] synthetic server '{}' registration failed, skipped (fail-soft): {}",
                mcp.server(), e.getMessage());
            return null;
        }
    }

    /**
     * 仅构建可换芯句柄入共享缓存、不注册工具（看门狗 compensate 的 agent==null 分支，
     * issue #415）：纯会话隔离模式无单例 agent 可补注册，新会话 build 经
     * {@link #registerSyntheticClient} 的 putIfAbsent 复用该句柄。构建失败只告警返回
     * false（看门狗下一周期重试）；缓存已有句柄时直接复用（新构建即刻关闭，竞态败者
     * close 先例）。
     *
     * @return true 表示句柄已在缓存（新建或复用）
     */
    boolean cacheSyntheticClient(OafConfig.McpServerConfig mcp, Supplier<McpClientWrapper> baseFactory) {
        if (sharedWrappers.containsKey(mcp.server())) {
            return true;
        }
        McpClientWrapper wrapper;
        try {
            var base = baseFactory.get();
            if (base == null) {
                log.warn("[MCP] synthetic server '{}' base client build returned empty (cache-only)",
                    mcp.server());
                return false;
            }
            wrapper = new ReconnectableMcpClientWrapper(mcp.server(), base);
        } catch (Exception e) {
            log.warn("[MCP] synthetic server '{}' base client build failed (cache-only): {}",
                mcp.server(), e.getMessage());
            return false;
        }
        var prev = sharedWrappers.putIfAbsent(mcp.server(), wrapper);
        if (prev != null) {
            closeQuietly(wrapper);
        }
        return true;
    }

    /** 合成 server 注册表只读视图（看门狗探测名单与补偿分流、A 路径 reload 豁免判据） */
    Map<String, SyntheticServer> syntheticServers() {
        return Collections.unmodifiableMap(syntheticRegistry);
    }

    /**
     * 移除命中 declaredNames 的合成注册表项（代际收口，issue #415 评审 g1）：上一代合成
     * 注入的名在本代 frontmatter 同名声明时，注入守卫只跳过注入、不清理残留——残项与
     * declared server 同名共存会让 rebuildSharedWrapper/compensate 的注册表优先分流用
     * viking 工厂静默换掉 declared config.yaml 连接、probeAll 同名双探测。调用点在
     * reloadAgent 新代成功建立之后（swap + 会话工厂更新后）：该名此后完全归属 declared
     * 链路（重建/补偿/探测全走 declared）；build 失败回滚不达此点，注册表残留保留，
     * 回滚窗口内旧 agent 的合成句柄仍有看门狗自愈（评审 P2，与 evictSharedWrappers
     * 不清本表同一决策）。A 路径 reloadMcpAll 不调本方法（mcpServers 声明在 frontmatter，
     * A 路径不可能引入同名声明）。
     *
     * <p>只清注册表、不驱逐共享缓存：清理点该名的缓存已是新代 declared 句柄（registerAll
     * 刚注册），gen1 合成句柄由旧代收尾路径关闭——驱逐缓存反而误杀 declared 连接。
     *
     * @return 实际移除的残留项名（无残留为空）
     */
    List<String> removeSyntheticServers(Collection<String> declaredNames) {
        var removed = new ArrayList<String>();
        for (var name : declaredNames) {
            if (syntheticRegistry.remove(name) != null) {
                removed.add(name);
                log.info("[MCP] synthetic server '{}' removed from registry (now declared in frontmatter, "
                    + "name belongs to declared chain)", name);
            }
        }
        return removed;
    }

    /**
     * 注册单个 MCP server 到 Toolkit（registerAll 循环体提取，供运行时 reload 复用）。
     * 语义与启动期注册完全一致：ui/权限/只读/required 配置即时装载，
     * fail-soft（连接失败仅告警跳过），startup.required=true 时抛异常；
     * 注册失败句柄毒化留缓存原地换芯（自愈口，issue #348/#417）。
     *
     * @return 本次注册的 server 名（构建失败返回 null）
     */
    public String registerOne(Toolkit toolkit, OafConfig.McpServerConfig mcp) {
        var uiMapping = loadUiMapping(mcp);
        uiMappings.put(mcp.server(), uiMapping);
        toolPermissions.put(mcp.server(), loadToolPermissions(mcp));
        readOnlyServers.put(mcp.server(), isReadOnlyConfigured(mcp));
        startupRequired.put(mcp.server(), isStartupRequired(mcp));
        userHeaderRules.put(mcp.server(), loadUserHeaderRule(mcp));
        var wrapper = sharedClient(mcp);
        if (wrapper == null) {
            log.warn("[MCP] skipped server '{}': client build failed", mcp.server());
            return null;
        }
        // 毒化比对基准快照（issue #493）：注册期间看门狗换芯后，旧连接的迟到失败不得毒化新 delegate
        var poisonTarget = wrapper instanceof ReconnectableMcpClientWrapper r ? r.delegate() : null;
        // MCP 是外部依赖：默认 fail-soft（连接失败仅告警并跳过该 server 的工具，
        // 不阻断 agent 启动）；config.yaml 声明 startup.required=true 时才严格失败
        try {
            // 加载 ActiveMCP.json 配置（enabled 子集过滤）
            var activeMcpConfig = loadActiveMcpConfig(mcp);
            boolean forceReadOnly = Boolean.TRUE.equals(readOnlyServers.get(mcp.server()));
            boolean hasAppOnly = !uiMapping.appOnly().isEmpty();
            var directReturn = loadDirectReturnTools(mcp);
            var deniedTools = currentDeniedTools();
            if (forceReadOnly || activeMcpConfig != null || hasAppOnly || !directReturn.isEmpty() || !deniedTools.isEmpty()) {
                // 手动注册路径（支持 app_only/子集过滤/direct_return）。readOnlyHint 只跟随
                // permissions.read_only，否则会短路 ask 权限（D6）。
                registerFiltered(toolkit, wrapper, mcp.server(), activeMcpConfig, uiMapping,
                    forceReadOnly, directReturn, deniedTools);
            } else {
                registerStandard(toolkit, wrapper, mcp.server());
                // 标准注册：记录已注册工具信息
                recordRegisteredTools(wrapper, mcp.server(), uiMapping);
            }
            var prev = registeredWrappers.put(mcp.server(), wrapper);
            if (prev != null && prev != wrapper && sharedWrappers.get(mcp.server()) != prev) {
                // 重注册路径（reload 换连接）：旧专属连接已由调用方 clearServer 关闭，
                // 此处兜底防泄漏。prev 属共享缓存（含毒化句柄，issue #417：其仍可能被存量
                // 会话持有且生命周期归缓存）时不得 close——close 会强杀存活句柄
                closeQuietly(prev);
            }
            if (wrapper instanceof ReconnectableMcpClientWrapper reconnectable) {
                reconnectable.clearPoisonIfSame(poisonTarget);
            }
            log.info("MCP client registered: {} ({})", mcp.server(), wrapper);
            return mcp.server();
        } catch (Exception e) {
            // 注册失败的句柄处置（issue #417 修订 #348 P0 驱逐语义）：驱逐出缓存会让存量
            // 会话句柄脱管——看门狗不再探测（恢复后丢工具且永不自愈），且后续
            // registeredWrappers.put 的 closeQuietly(prev) 会把存活句柄强杀。改为毒化标记：
            // 句柄留缓存原地换芯（sharedClient/看门狗对毒化句柄 swap 新连接，#348 的自愈
            // 语义经换芯达成）。毒化带 delegate 版本防混淆（issue #493）：仅当前 delegate
            // 仍是注册开始时的快照才毒化——换芯后的健康新芯不被旧连接迟到失败误标；
            // fresh 与复用句柄同型处理（复用句柄失败同样可能是死连接毒化）；仅 closed
            // 终态句柄（无法再换芯）移出缓存防无限复用死对象
            if (wrapper instanceof ReconnectableMcpClientWrapper reconnectable) {
                if (reconnectable.isClosed()) {
                    sharedWrappers.remove(mcp.server(), wrapper);
                } else if (reconnectable.markPoisonedIfSame(poisonTarget)) {
                    log.warn("[MCP] server '{}' registration failed, poisoned shared client for in-place rebuild: {}",
                        mcp.server(), e.getMessage());
                } else {
                    log.warn("[MCP] server '{}' registration failed on superseded delegate, poison skipped: {}",
                        mcp.server(), e.getMessage());
                }
            }
            if (Boolean.TRUE.equals(startupRequired.get(mcp.server()))) {
                log.error("[MCP] server '{}' declared startup.required=true but registration failed", mcp.server(), e);
                throw new IllegalStateException(
                    "MCP server '" + mcp.server() + "' declared startup.required=true but registration failed",
                    e);
            }
            log.warn("[MCP] server '{}' unreachable at startup, skipped (agent starts without its tools): {}",
                mcp.server(), e.getMessage());
            return null;
        }
    }

    /**
     * 从 Toolkit 与全部 server 级缓存中摘除指定 server（reload 前置步骤）。
     *
     * <p>SDK 语义（字节码核对）：toolkit.removeMcpClient 只覆盖标准路径注册的连接
     * （McpClientManager.mcpClients 命中才摘工具+close）；registerFiltered 手动路径注册的
     * McpTool 不在其登记里，且 registerAgentTool 的 mcpClientName=null 永不匹配其过滤条件。
     * 因此本方法对两条路径统一兜底：按 registeredTools 中该 server 的注册名
     * （mcp__{server}__{tool}，两路径同口径）逐个 toolkit.removeTool（幂等），
     * 并显式关闭被跟踪的旧 wrapper（防连接/stdio 子进程泄漏）。
     *
     * <p>共享句柄例外（issue #410，#490 修订判定）：sharedWrappers 缓存持有该 server 的
     * 句柄时，该连接是全体 toolkit（单例+存量会话）正在使用的活连接，且 SDK
     * mcpClients 条目仍指向它（首次 clearServer 刻意留存，注册失败滞留态 tracked 为空
     * 也改写不了 SDK 条目）——SDK removeMcpClient 会无条件弹出条目并经
     * Mono.fromRunnable(wrapper::close) 关闭它，ReconnectableMcpClientWrapper.close()
     * 永久置 closed（拒绝后续 swap），刚换芯/在用的连接被误杀（#490：Reload #1 失败
     * 滞留 → Reload #2 换芯清毒化 → clearServer 查 tracked 为空误判专属连接透传 SDK）。
     * 故 ② 以「缓存持有句柄」为豁免判据、③ 以「tracked 非缓存现任」为关闭判据，
     * 工具摘除由 ① 按注册名完成；A 路径 reload 随后 registerOne 复用同一句柄重注册
     * （SDK mcpClients 为 put 覆盖写，条目留存指向同一实例，无害）。句柄的下线由
     * 定向驱逐（evictSharedWrapper）负责。
     *
     * @return true 表示该 server 此前已注册
     */
    public boolean clearServer(Toolkit toolkit, String serverName) {
        if (serverName == null || serverName.isBlank()) {
            return false;
        }
        var oldWrapper = registeredWrappers.remove(serverName);
        var had = oldWrapper != null;
        // ② 判据（缓存管理即豁免）：缓存句柄含毒化滞留态（tracked 为空），SDK 条目仍指向它，透传即误杀
        boolean cacheManaged = sharedWrappers.get(serverName) != null;
        // ① 手动路径兜底：按注册名逐个摘除（标准路径注册名同形态，removeTool 幂等）
        var registeredNames = registeredTools.entrySet().stream()
            .filter(e -> e.getKey().startsWith(serverName + ":"))
            .map(e -> e.getValue().displayName())
            .toList();
        if (toolkit != null) {
            for (var registeredName : registeredNames) {
                try {
                    toolkit.removeTool(registeredName);
                } catch (Exception e) {
                    log.warn("[MCP] removeTool '{}' failed (continuing cleanup): {}", registeredName, e.getMessage());
                }
            }
        }
        // ② 标准路径：SDK 摘工具并关闭其登记的连接（手动路径未登记，无效果但不报错）。
        //    缓存管理的句柄跳过（issue #410/#490）：SDK removeMcpClient 会无条件 close 弹出
        //    条目并永久置 closed，误杀单例+存量会话正在使用的活连接
        if (toolkit != null && !cacheManaged) {
            try {
                toolkit.removeMcpClient(serverName).block(java.time.Duration.ofSeconds(RELOAD_BLOCK_TIMEOUT_SECONDS));
            } catch (Exception e) {
                log.warn("[MCP] removeMcpClient '{}' failed (continuing cleanup): {}", serverName, e.getMessage());
            }
        }
        // ③ 显式关闭被跟踪的旧 wrapper（两条路径统一，兜 SDK 未覆盖的手动路径连接）。
        //    缓存现任句柄除外（issue #348/#410）：句柄生命周期归 sharedWrappers 缓存统一管理，
        //    A 路径 reload「摘旧注册→registerOne 重注册」复用同一句柄，此处 close 会
        //    误杀全部存量会话的连接；句柄的下线由定向驱逐（evictSharedWrapper）负责
        if (oldWrapper != null && sharedWrappers.get(serverName) != oldWrapper) {
            closeQuietly(oldWrapper);
        }
        registeredTools.keySet().removeIf(key -> key.startsWith(serverName + ":"));
        destructiveHints.keySet().removeIf(key -> key.startsWith(serverName + ":"));
        uiMappings.remove(serverName);
        toolPermissions.remove(serverName);
        readOnlyServers.remove(serverName);
        startupRequired.remove(serverName);
        userHeaderRules.remove(serverName);
        return had;
    }

    /**
     * 装载并登记 userHeaders 规则（捕获名单来源；无 config.yaml / 无 userHeaders 节时为
     * EMPTY，与 uiMappings 等既有 server 级缓存同生命周期）。
     */
    private UserHeaderRule loadUserHeaderRule(OafConfig.McpServerConfig mcp) {
        var data = loadConfigYaml(mcp);
        if (data == null) {
            return UserHeaderRule.EMPTY;
        }
        var rule = parseUserHeaders(data, mcp.server());
        return rule != null ? rule : UserHeaderRule.EMPTY;
    }

    /**
     * 全部已注册 server 声明的透传头名并集（config.yaml userHeaders 的 reqHeader: 取值源；
     * 已 lowercase、已过解析期 denylist）。chat / confirm / AGUI 入口捕获名单的唯一来源。
     * headers 与 arguments 两节均可声明 reqHeader:*（mcp-header-arguments-injection-design
     * §5.2），取值源同款、求并去重。必须从本缓存取——禁止每请求重读 config.yaml
     * （文件 IO + YAML 解析才是真开销）。
     */
    public Set<String> getForwardHeaderNames() {
        var names = new LinkedHashSet<String>();
        for (var rule : userHeaderRules.values()) {
            collectForwardNames(rule.headers(), names);
            collectForwardNames(rule.arguments(), names);
        }
        return names;
    }

    /** 单节映射的 reqHeader:* 头名收集（headers / arguments 两节共用） */
    private static void collectForwardNames(Map<String, String> mappings, Set<String> names) {
        for (var metaKey : mappings.values()) {
            if (metaKey.startsWith(ChatRequestHeaders.META_KEY_PREFIX)) {
                names.add(metaKey.substring(ChatRequestHeaders.META_KEY_PREFIX.length()));
            }
        }
    }

    /** 解析 config.yaml 的 startup.required（缺省 false=容错） */
    boolean isStartupRequired(OafConfig.McpServerConfig mcp) {
        var data = loadConfigYaml(mcp);
        if (data == null) {
            return false;
        }
        var startup = data.get("startup");
        return startup instanceof Map<?, ?> sm && Boolean.TRUE.equals(sm.get("required"));
    }

    private static void closeQuietly(io.agentscope.core.tool.mcp.McpClientWrapper wrapper) {
        try {
            wrapper.close();
        } catch (Exception ignore) {
            // 尽力而为
        }
    }

    /**
     * 加载 ActiveMCP.json 配置。
     * package-private：便于单元测试。
     *
     * @return toolName -> enabled 的映射；无 ActiveMCP.json 或解析失败返回 null（不限制）
     */
    Map<String, Boolean> loadActiveMcpConfig(OafConfig.McpServerConfig mcp) {
        var mcpDir = resolveMcpDir(mcp);
        var activeMcp = mcpDir.resolve("ActiveMCP.json");
        if (!activeMcp.toFile().exists()) {
            return null; // 无配置，不限制
        }
        try {
            var node = mapper.readTree(activeMcp.toFile());
            var result = new LinkedHashMap<String, Boolean>();
            if (node.has("selectedTools")) {
                for (var toolNode : node.get("selectedTools")) {
                    var name = toolNode.get("name").asText();
                    var enabled = !toolNode.has("enabled") || toolNode.get("enabled").asBoolean(true);
                    result.put(name, enabled);
                }
            }
            log.info("Loaded ActiveMCP.json for {}: {} tools configured", mcp.server(), result.size());
            return result;
        } catch (Exception e) {
            log.warn("Failed to load ActiveMCP.json for {}: {}", mcp.server(), e.getMessage());
            return null;
        }
    }

    /**
     * 解析 MCP 配置目录：优先 configDir，回退 server 名。
     */
    private Path resolveMcpDir(OafConfig.McpServerConfig mcp) {
        var mcpDir = configDir.resolve(
            mcp.configDir() == null || mcp.configDir().isEmpty() ? mcp.server() : mcp.configDir());
        if (!mcpDir.toFile().exists()) {
            mcpDir = configDir.resolve(mcp.server());
        }
        return mcpDir;
    }

    /**
     * 记录标准注册（非强制只读）的 MCP 工具到缓存。
     * package-private：供 collectPermissionRules 聚合规则；也可用于单元测试预置注册结果。
     */
    void recordRegisteredTools(McpClientWrapper wrapper, String serverName) {
        recordRegisteredTools(wrapper, serverName, UiMapping.empty());
    }

    /**
     * 记录标准注册（非强制只读）的 MCP 工具到缓存，并应用 UI 映射（config 声明优先，自动发现兜底）。
     */
    void recordRegisteredTools(McpClientWrapper wrapper, String serverName, UiMapping uiMapping) {
        try {
            var tools = wrapper.listTools().block(java.time.Duration.ofSeconds(RELOAD_BLOCK_TIMEOUT_SECONDS));
            if (tools == null) {
                log.warn("MCP {} listTools returned null, tools not recorded", serverName);
                return;
            }
            for (var tool : tools) {
                var info = buildToolInfo(serverName, tool, uiMapping, false);
                registeredTools.put(serverName + ":" + tool.name(), info);
            }
            // app_only 工具不注册 Toolkit（对 LLM 隐藏），但必须记录 ToolInfo（供代理校验 + /tools 标记）
            recordAppOnlyTools(serverName, uiMapping, tools);
            log.info("Recorded {} MCP tools for server {}", tools.size(), serverName);
        } catch (Exception e) {
            log.warn("Failed to record MCP tools for {}: {}", serverName, e.getMessage());
        }
    }

    /**
     * 记录 app_only 工具（config.yaml ui.app_only 声明）：
     * 不注册进 Toolkit，但记录 ToolInfo（含 uiResourceUri），供代理校验 + /tools 标记。
     * 若工具同时出现在 server listTools 中（如 visibility:["app"] 仍列出的），以声明为准覆盖。
     */
    private void recordAppOnlyTools(String serverName, UiMapping uiMapping, List<McpSchema.Tool> serverTools) {
        for (var entry : uiMapping.appOnly().entrySet()) {
            var toolName = entry.getKey();
            var uri = entry.getValue();
            var serverTool = serverTools.stream()
                .filter(t -> t.name().equals(toolName))
                .findFirst().orElse(null);
            var description = serverTool != null && serverTool.description() != null
                ? serverTool.description() : "";
            if (serverTool != null) {
                destructiveHints.put(serverName + ":" + toolName,
                    serverTool.annotations() != null && Boolean.TRUE.equals(serverTool.annotations().destructiveHint()));
            }
            var info = new ToolInfo(toolName, mcpNamePrefix(serverName) + toolName,
                description, serverName, uri, "config", true, false);
            registeredTools.put(serverName + ":" + toolName, info);
            log.info("MCP app-only tool '{}' recorded (display: {}, not registered to Toolkit)",
                toolName, info.displayName());
        }
    }

    /**
     * 构造 ToolInfo：config.yaml ui 声明优先，其次 Tool._meta.ui.resourceUri 自动发现（0.17.0 meta() 可读）。
     * app_only 由调用方决定（普通工具注册路径不可能是 app_only）。
     */
    private ToolInfo buildToolInfo(String serverName, McpSchema.Tool tool, UiMapping uiMapping,
                                   boolean directReturn) {
        var displayName = mcpNamePrefix(serverName) + tool.name();
        var description = tool.description() != null ? tool.description() : "";
        // 记录 destructiveHint（read_only server 的 UI 调用拒绝写工具用）
        destructiveHints.put(serverName + ":" + tool.name(),
            tool.annotations() != null && Boolean.TRUE.equals(tool.annotations().destructiveHint()));
        var declared = uiMapping.tools().get(tool.name());
        if (declared != null) {
            return new ToolInfo(tool.name(), displayName, description, serverName, declared, "config", false,
                directReturn);
        }
        var discovered = discoverUiResourceUri(tool);
        if (discovered != null) {
            log.info("MCP tool '{}' ui auto-discovered from _meta.ui: {}", tool.name(), discovered);
            return new ToolInfo(tool.name(), displayName, description, serverName, discovered, "auto", false,
                directReturn);
        }
        return new ToolInfo(tool.name(), displayName, description, serverName, null, null, false, directReturn);
    }

    /**
     * 从 Tool._meta.ui.resourceUri 自动发现 UI 资源（0.17.0 Tool.meta() 可读 _meta）。
     *
     * @return ui:// 资源 URI；无 UI 元数据或格式不符返回 null
     */
    public static String discoverUiResourceUri(McpSchema.Tool tool) {
        if (tool == null || tool.meta() == null) {
            return null;
        }
        Object ui = tool.meta().get("ui");
        if (!(ui instanceof Map<?, ?> uiMap)) {
            return null;
        }
        Object resourceUri = uiMap.get("resourceUri");
        if (!(resourceUri instanceof String s) || !s.startsWith(UI_SCHEME)) {
            return null;
        }
        return s;
    }

    /**
     * 解析 config.yaml 的 ui 段（MCP Apps 静态声明）。
     * package-private：不触发连接，便于单元测试。
     *
     * 格式：
     * ui:
     *   tools: { toolName: "ui://server/mcp-app.html", ... }   # 有 UI 的普通工具
     *   app_only: { toolName: "ui://server/mcp-app.html", ... } # 仅卡片可调，对 LLM 隐藏
     *   csp:
     *     connect_domains: ["https://api.example.com"]
     *     resource_domains: ["https://cdn.example.com"]
     *
     * @return 解析结果；无 ui 段或加载失败返回 UiMapping.empty()
     */
    @SuppressWarnings("unchecked")
    public UiMapping loadUiMapping(OafConfig.McpServerConfig mcp) {
        var data = loadConfigYaml(mcp);
        if (data == null) {
            return UiMapping.empty();
        }
        var rawUi = data.get("ui");
        if (!(rawUi instanceof Map<?, ?> uiMap)) {
            return UiMapping.empty();
        }
        var tools = parseUiToolMap(mcp, uiMap.get("tools"), "ui.tools");
        var appOnly = parseUiToolMap(mcp, uiMap.get("app_only"), "ui.app_only");
        var csp = parseCsp(mcp, uiMap.get("csp"));
        log.info("MCP {} ui config loaded: {} declared, {} app-only, csp={}",
            mcp.server(), tools.size(), appOnly.size(), csp);
        return new UiMapping(tools, appOnly, csp);
    }

    /** 解析 ui.tools / ui.app_only 的 工具名 -> ui:// URI 映射；格式非法项告警跳过 */
    private Map<String, String> parseUiToolMap(OafConfig.McpServerConfig mcp, Object raw, String section) {
        if (!(raw instanceof Map<?, ?> map)) {
            return Map.of();
        }
        var result = new LinkedHashMap<String, String>();
        for (var entry : map.entrySet()) {
            if (!(entry.getKey() instanceof String name) || !(entry.getValue() instanceof String uri)) {
                log.warn("MCP {}: invalid {} entry ignored: {}={}", mcp.server(), section, entry.getKey(), entry.getValue());
                continue;
            }
            if (!uri.startsWith(UI_SCHEME)) {
                log.warn("MCP {}: {} entry '{}' must use ui:// scheme, ignored: {}", mcp.server(), section, name, uri);
                continue;
            }
            result.put(name, uri);
        }
        return result;
    }

    /** 解析 ui.csp 白名单（connect_domains / resource_domains） */
    private UiCsp parseCsp(OafConfig.McpServerConfig mcp, Object raw) {
        if (!(raw instanceof Map<?, ?> map)) {
            return UiCsp.empty();
        }
        var connectDomains = parseDomainList(mcp, map.get("connect_domains"), "ui.csp.connect_domains");
        var resourceDomains = parseDomainList(mcp, map.get("resource_domains"), "ui.csp.resource_domains");
        return new UiCsp(connectDomains, resourceDomains);
    }

    private List<String> parseDomainList(OafConfig.McpServerConfig mcp, Object raw, String section) {
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        var result = new ArrayList<String>();
        for (var item : list) {
            if (item instanceof String s && !s.isBlank()) {
                result.add(s);
            } else {
                log.warn("MCP {}: invalid {} entry ignored: {}", mcp.server(), section, item);
            }
        }
        return List.copyOf(result);
    }

    /**
     * 按名称查询已注册连接（reload 判断 server 是否在线用）。
     */
    public McpClientWrapper getRegisteredWrapper(String serverName) {
        return registeredWrappers.get(serverName);
    }

    /** 当前已注册（含 fail-soft 记录）的 server 名集合。 */
    public java.util.Set<String> getRegisteredServerNames() {
        return java.util.Set.copyOf(registeredWrappers.keySet());
    }

    /**
     * 查询共享连接缓存中的可换芯句柄（看门狗探测入口，issue #348）。
     * 注册失败句柄毒化留缓存（closed 终态除外，issue #417），null 即「无共享连接」
     * ——由 compensate 补建。
     */
    McpClientWrapper sharedWrapper(String serverName) {
        return sharedWrappers.get(serverName);
    }

    /**
     * 共享连接原地换芯（issue #348 断联恢复核心）：构建全新底层连接 → initialize 握手
     * 成功 → 对缓存句柄 swap。所有 toolkit 持有同一句柄实例，换芯后存量会话、单例 agent
     * 与后续新会话的下一步调用自动走新连接，无需任何重注册。
     *
     * <p>per-server 单飞：同一 server 并发失败只做一次重建，其余调用方直接拿到失败
     * 返回（工具报错由模型下一轮自然重试，届时连接已换芯）。build/握手失败不换芯、
     * 不驱逐旧句柄（它已死，留着只是占位；下一轮探测/调用重试重建）。
     *
     * @return true 表示已成功换芯（调用方应联动失效 McpResourceProxy 的独立懒连接）
     */
    boolean rebuildSharedWrapper(String serverName, OafConfig.McpServerConfig mcp) {
        var flag = rebuildInFlight.computeIfAbsent(serverName, k -> new java.util.concurrent.atomic.AtomicBoolean());
        if (!flag.compareAndSet(false, true)) {
            return false;
        }
        try {
            var handle = sharedWrappers.get(serverName);
            if (!(handle instanceof ReconnectableMcpClientWrapper reconnectable)) {
                return false;
            }
            // 合成 server 走注册表工厂（无 config.yaml connection 节可回退），产物已含
            // UserScoped 装饰、与注册路径同源（形态恒一致，评审 P1）；declared server
            // 主路径维持 buildBaseClient 不变
            McpClientWrapper base;
            var synthetic = syntheticRegistry.get(serverName);
            if (synthetic != null) {
                try {
                    base = synthetic.factory().get();
                } catch (Exception e) {
                    log.warn("[MCP] synthetic server '{}' rebuild build failed, keeping dead handle: {}",
                        serverName, e.getMessage());
                    return false;
                }
            } else {
                base = buildBaseClient(mcp);
            }
            if (base == null) {
                log.warn("[MCP] server '{}' rebuild build failed, keeping dead handle", serverName);
                return false;
            }
            try {
                base.initialize().block(java.time.Duration.ofSeconds(RELOAD_BLOCK_TIMEOUT_SECONDS));
            } catch (Exception e) {
                closeQuietly(base);
                log.warn("[MCP] server '{}' rebuild initialize failed, keeping dead handle: {}",
                    serverName, e.getMessage());
                return false;
            }
            if (!reconnectable.swap(base)) {
                closeQuietly(base);
                log.warn("[MCP] server '{}' handle rejected swap (closed or stale), dropped fresh connection",
                    serverName);
                return false;
            }
            log.info("[MCP] server '{}' shared connection rebuilt in place ({})", serverName, base);
            return true;
        } finally {
            flag.set(false);
        }
    }

    /**
     * 查询某 server 的 UI 映射（registerAll 时已缓存）。
     */
    public UiMapping getUiMapping(String serverName) {
        return uiMappings.getOrDefault(serverName, UiMapping.empty());
    }

    /** 查询某 server 是否 permissions.read_only（registerAll 时缓存；未缓存时回读 config.yaml） */
    public boolean isServerReadOnly(String serverName) {
        var cached = readOnlyServers.get(serverName);
        if (cached != null) {
            return cached;
        }
        // 未缓存（如单测直接调用）：按 server 名回读 config.yaml
        return isReadOnlyConfigured(new OafConfig.McpServerConfig("", serverName, "", serverName, true));
    }

    /** 查询某 server 工具的权限行为（allow|ask|deny）；未声明返回 allow */
    public String getToolPermission(String serverName, String toolName) {
        return toolPermissions.getOrDefault(serverName, Map.of())
            .getOrDefault(toolName, "allow");
    }

    /** 查询某 server 工具是否 destructiveHint（proxy 拒绝写工具用）；未记录返回 false */
    public boolean isDestructiveHint(String serverName, String toolName) {
        return Boolean.TRUE.equals(destructiveHints.get(serverName + ":" + toolName));
    }

    /** 是否 app_only 工具（/tools 标记与代理校验用） */
    public boolean isAppOnly(String serverName, String toolName) {
        return getToolsByServer(serverName).stream()
            .anyMatch(t -> t.name().equals(toolName) && t.appOnly());
    }

    /**
     * 查询某 server 全部已声明/发现的 ui:// 资源 URI 集合（代理校验 uri ∈ 声明集合用）。
     */
    public Set<String> getUiResourceUris(String serverName) {
        return getToolsByServer(serverName).stream()
            .map(ToolInfo::uiResourceUri)
            .filter(uri -> uri != null && !uri.isBlank())
            .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    /**
     * 按工具名查询随工具配置下发的调用元数据（TOOL_CALL_START 帧扩展用）：ui:// 资源引用与
     * 是否直返（config.yaml direct_return）。入参接受两种形态：注册名
     * （mcp__{server}__{tool}，SSE 事件携带的模型侧名）或远端裸名（代理等 wire 面）。
     * 跨 server 同名工具（裸名相同）时：带 UI 者的 uiResourceUri 相同且全部同名工具的
     * 直返标记一致 → 可正常携带；否则不携带（安全降级为普通工具行，并记 WARN 提示管理员消歧）。
     *
     * @return {uiResourceUri, uiServer, directReturn}；无 UI、非直返或歧义冲突返回 null
     */
    public ToolCallMeta resolveToolCallMeta(String toolName) {
        var matches = registeredTools.values().stream()
            .filter(i -> i.name().equals(toolName) || i.displayName().equals(toolName))
            .toList();
        if (matches.isEmpty()) {
            return null;
        }
        var withUi = matches.stream().filter(i -> i.uiResourceUri() != null).toList();
        var distinctUris = withUi.stream().map(ToolInfo::uiResourceUri).distinct().toList();
        boolean directReturn = matches.get(0).directReturn();
        if (distinctUris.size() > 1 || matches.stream().anyMatch(i -> i.directReturn() != directReturn)) {
            log.warn("MCP tool '{}' has conflicting uiResourceUri/direct_return across servers ({}), "
                + "call metadata omitted", toolName, distinctUris);
            return null;
        }
        if (withUi.isEmpty() && !directReturn) {
            return null;
        }
        return new ToolCallMeta(distinctUris.isEmpty() ? null : distinctUris.get(0),
            withUi.isEmpty() ? null : withUi.get(0).serverName(), directReturn);
    }

    public record ToolCallMeta(String uiResourceUri, String uiServer, boolean directReturn) {}

    public boolean isDirectReturn(String toolName) {
        var meta = resolveToolCallMeta(toolName);
        return meta != null && meta.directReturn();
    }

    /**
     * 按裸名查询已注册工具（app_only 工具亦在内）。
     * 跨 server 同名工具时返回第一个（调用方用 server 限定场景不受影响）。
     */
    public ToolInfo getToolByName(String toolName) {
        return registeredTools.values().stream()
            .filter(i -> i.name().equals(toolName))
            .findFirst().orElse(null);
    }

    /**
     * 读取 config.yaml 的 permissions.read_only 配置。
     * package-private：不触发连接，便于单元测试。
     */
    @SuppressWarnings("unchecked")
    boolean isReadOnlyConfigured(OafConfig.McpServerConfig mcp) {
        var data = loadConfigYaml(mcp);
        if (data == null) {
            return false;
        }
        var perms = (Map<String, Object>) data.get("permissions");
        return perms != null && Boolean.TRUE.equals(perms.get("read_only"));
    }

    /**
     * 读取 config.yaml 的 permissions.tools 工具级三态权限（裸名 → allow|ask|deny）。
     * package-private：不触发连接，便于单元测试。
     *
     * @return 裸名 → 行为的映射；无 permissions.tools 或加载失败返回空 Map
     */
    @SuppressWarnings("unchecked")
    Map<String, String> loadToolPermissions(OafConfig.McpServerConfig mcp) {
        var data = loadConfigYaml(mcp);
        if (data == null) {
            return Collections.emptyMap();
        }
        var perms = (Map<String, Object>) data.get("permissions");
        if (perms == null) {
            return Collections.emptyMap();
        }
        var rawTools = perms.get("tools");
        if (!(rawTools instanceof Map<?, ?> toolsMap)) {
            return Collections.emptyMap();
        }
        var result = new LinkedHashMap<String, String>();
        for (var entry : toolsMap.entrySet()) {
            if (!(entry.getKey() instanceof String name) || !(entry.getValue() instanceof String behavior)) {
                log.warn("MCP {}: invalid permissions.tools entry ignored: {}={}",
                    mcp.server(), entry.getKey(), entry.getValue());
                continue;
            }
            if (!PERMISSION_BEHAVIORS.contains(behavior)) {
                log.warn("MCP {}: unknown permission behavior '{}' for tool '{}' (expected allow|ask|deny), ignored",
                    mcp.server(), behavior, name);
                continue;
            }
            result.put(name, behavior);
        }
        return result;
    }

    Set<String> loadDirectReturnTools(OafConfig.McpServerConfig mcp) {
        var data = loadConfigYaml(mcp);
        if (data == null || !(data.get("direct_return") instanceof Map<?, ?> section)) {
            return Set.of();
        }
        if (!(section.get("tools") instanceof List<?> declared)) {
            log.warn("MCP {}: direct_return.tools must be a list of tool names, ignored: {}",
                mcp.server(), section.get("tools"));
            return Set.of();
        }
        var result = new LinkedHashSet<String>();
        for (var item : declared) {
            if (item instanceof String name && !name.isBlank()) {
                result.add(name);
            } else {
                log.warn("MCP {}: invalid direct_return.tools entry ignored: {}", mcp.server(), item);
            }
        }
        return Collections.unmodifiableSet(result);
    }

    /**
     * 聚合全部 MCP server 的工具权限规则 + 已注册 MCP 工具名集合（ALLOW 兜底用）。
     * 权限装配数据源（AgentScopeConfig 阶段一调用）：
     * - mode：来自 frontmatter config.permission.mode（OafConfig.runtimeConfig().permissionMode()），
     *   非法值回退 DEFAULT 并告警
     * - tools：各 server permissions.tools 显式声明（config 用远端裸名，仅保留已注册工具；
     *   未注册声明告警忽略），输出键翻译为注册名 mcp__{server}__{tool}——权限引擎按
     *   模型侧工具名精确匹配（PermissionEngine.rulesFor = map.get(name)）；合成 server
     *   （issue #415）的 permissions 在注册时已装载进缓存，同款翻译
     * - mcpNames：本次实际注册的 MCP 工具注册名集合（含 ActiveMCP 子集过滤后的结果）
     *
     * @return {mode, tools, mcpNames}
     */
    public PermissionRuleResult collectPermissionRules(OafConfig oafConfig) {
        var mode = resolvePermissionMode(oafConfig);
        var tools = new LinkedHashMap<String, String>();
        for (var mcp : oafConfig.mcpServers()) {
            collectServerToolPermissions(mcp.server(), loadToolPermissions(mcp), tools);
        }
        // 合成 server（issue #415）：权限在 registerSyntheticClient 时已从包内
        // mcp-configs/{server}/config.yaml permissions.tools（permissions-only）装载进缓存，
        // 翻译/判存/冲突告警与 declared 同款。同名已转 frontmatter 声明的跳过（规则唯一
        // 来自 declared 现读）——代际残留清理由 reloadAgent 收口负责（removeSyntheticServers），
        // 残留存续期间（回滚窗口）本跳过防陈旧缓存值覆盖 declared 规则
        var declaredNames = oafConfig.mcpServers().stream()
            .map(OafConfig.McpServerConfig::server)
            .collect(Collectors.toSet());
        for (var server : syntheticRegistry.keySet()) {
            if (declaredNames.contains(server)) {
                continue;
            }
            collectServerToolPermissions(server, toolPermissions.getOrDefault(server, Map.of()), tools);
        }
        var mcpNames = new LinkedHashSet<String>();
        for (var info : registeredTools.values()) {
            mcpNames.add(info.displayName());
        }
        return new PermissionRuleResult(mode, tools, mcpNames);
    }

    /** 单 server 权限声明 → 注册名规则翻译（declared 与合成 server 循环共用） */
    private void collectServerToolPermissions(String serverName, Map<String, String> permissions,
                                              Map<String, String> tools) {
        for (var entry : permissions.entrySet()) {
            var name = entry.getKey();
            var info = registeredTools.get(serverName + ":" + name);
            if (info == null) {
                log.warn("MCP {}: permission declared for '{}' but tool not registered (ActiveMCP filtered or server offline), ignored",
                    serverName, name);
                continue;
            }
            var prev = tools.put(info.displayName(), entry.getValue());
            if (prev != null && !prev.equals(entry.getValue())) {
                log.warn("MCP tool '{}' declared with conflicting behaviors across servers ({} vs {}), using '{}'",
                    name, prev, entry.getValue(), entry.getValue());
            }
        }
    }

    /** 解析 frontmatter config.permission.mode → PermissionMode；非法值回退 DEFAULT 并告警 */
    private io.agentscope.core.permission.PermissionMode resolvePermissionMode(OafConfig oafConfig) {
        var raw = oafConfig.runtimeConfig().permissionMode();
        try {
            return io.agentscope.core.permission.PermissionMode.valueOf(raw.toUpperCase());
        } catch (IllegalArgumentException e) {
            log.warn("Unknown permission.mode '{}' (expected default|accept_edits|explore|bypass|dont_ask), falling back to DEFAULT", raw);
            return io.agentscope.core.permission.PermissionMode.DEFAULT;
        }
    }

    /** 工具权限聚合结果。 */
    public record PermissionRuleResult(
        io.agentscope.core.permission.PermissionMode mode,
        Map<String, String> tools,
        Set<String> mcpNames
    ) {}

    /**
     * 会话级可控（非 app_only）MCP 工具注册名集（session-tool-list-design §4.1）。
     * registeredTools 派生：两条注册路径同一登记点（标准路径 registerStandard /
     * 手动路径 registerFiltered），注册名 = mcp__{server}__{tool} 模型侧可见名；
     * app_only 工具不注册 Toolkit，故排除后与模型侧实际可见 MCP 工具集同口径。
     * reload / clearServer 即时反映。ToolFilterMiddleware 分类与 /tools sessionTools
     * 汇总共用（单一事实源）。
     */
    public Set<String> getSessionControllableToolNames() {
        var names = new LinkedHashSet<String>();
        for (var info : registeredTools.values()) {
            if (!info.appOnly()) {
                names.add(info.displayName());
            }
        }
        return names;
    }

    /**
     * 远端裸名 → 注册名集（session-tool-list-design §2.1 裸名别名解析用）：
     * 同名工具跨 server 注册时返回全部条目（调用方无法区分，收敛语义取并集）。
     * 线性扫描 registeredTools。未注册/被静态摘除的名返回空集。
     */
    public List<String> registeredNamesForWireName(String wireName) {
        if (wireName == null || wireName.isBlank()) {
            return List.of();
        }
        var names = new ArrayList<String>();
        for (var info : registeredTools.values()) {
            if (!info.appOnly() && info.name().equals(wireName)) {
                names.add(info.displayName());
            }
        }
        return names;
    }

    /**
     * 任意形态工具名 → 注册名（mcp__{server}__{tool}）：注册名原样返回，远端裸名
     * 翻译为注册名（同名跨 server 取先注册者），未知名原样返回。供 SDK 事件里的
     * wire 形态名（如恢复段 ToolResultEndEvent）归一到模型侧口径。
     */
    public String displayNameFor(String name) {
        if (name == null || name.isBlank()) {
            return name;
        }
        for (var info : registeredTools.values()) {
            if (info.displayName().equals(name)) {
                return name;
            }
        }
        for (var info : registeredTools.values()) {
            if (info.name().equals(name)) {
                return info.displayName();
            }
        }
        return name;
    }

    /** 包内测试桥接：直接登记 ToolInfo（SessionToolScopeServiceTest 用，免起 MCP 连接） */
    void putToolInfoForTest(ToolInfo info) {
        registeredTools.put(info.serverName() + ":" + info.name(), info);
    }

    /**
     * 强制只读注册：服务端未标注 readOnlyHint 时，通过 config.yaml 兜底。
     * 遍历 MCP 工具，手动构造 readOnly=true 的 McpTool 注册到 Toolkit。
     * 支持 ActiveMCP.json 子集过滤：enabled=false 的工具不注册。
     * 支持 ui.app_only 声明：app_only 工具不注册（对 LLM 隐藏），仅记录 ToolInfo。
     *
     * @param activeMcpConfig ActiveMCP.json 的 toolName -> enabled 映射；null 表示不限制
     * @param uiMapping       config.yaml ui 段解析结果（app_only 过滤 + UI 元数据）
     */
    private void registerReadOnly(Toolkit toolkit, McpClientWrapper wrapper, String serverName,
                                  Map<String, Boolean> activeMcpConfig, UiMapping uiMapping) {
        registerFiltered(toolkit, wrapper, serverName, activeMcpConfig, uiMapping, true, Set.of(), currentDeniedTools());
    }

    /** MCP 工具模型侧可见名前缀（{@code mcp__{server}__}，wire 名保持远端裸名） */
    static String mcpNamePrefix(String serverName) {
        return "mcp__" + serverName + "__";
    }

    private void registerStandard(Toolkit toolkit, McpClientWrapper wrapper, String serverName) {
        wrapper.initialize().block(java.time.Duration.ofSeconds(RELOAD_BLOCK_TIMEOUT_SECONDS));
        toolkit.registration()
            .mcpClient(wrapper)
            .mcpToolNamePrefix(mcpNamePrefix(serverName))
            .apply();
    }

    /**
     * 手动注册路径（支持 app_only 过滤 + ActiveMCP 子集过滤）。
     *
     * <p><b>readOnly 语义必须与触发原因一致</b>（2026-09-19 修复，e2e-ci-plan §11.3 D6）：
     * 此前 app_only / ActiveMCP 声明也会走本路径并强制 {@code readOnly=true}，而只读工具在
     * SDK 侧绕过权限系统（HITL ask 被短路，confirm 卡不再出现）。现由调用方显式传入
     * {@code readOnlyHint}：只有 config.yaml 的 {@code permissions.read_only} 才是真只读，
     * app_only 与子集过滤只是"从 LLM 工具集里摘掉某些工具"，不影响其余工具的权限评估。
     */
    private void registerFiltered(Toolkit toolkit, McpClientWrapper wrapper, String serverName,
                                  Map<String, Boolean> activeMcpConfig, UiMapping uiMapping,
                                  boolean readOnlyHint, Set<String> directReturn, Set<String> deniedTools) {
        wrapper.initialize().block(java.time.Duration.ofSeconds(RELOAD_BLOCK_TIMEOUT_SECONDS));
        var tools = wrapper.listTools().block(java.time.Duration.ofSeconds(RELOAD_BLOCK_TIMEOUT_SECONDS));
        if (tools == null) {
            log.warn("MCP {} listTools returned null", serverName);
            return;
        }
        var directRegistered = new LinkedHashSet<String>();
        for (var tool : tools) {
            // app_only 工具：不注册 Toolkit，仅记录 ToolInfo（对 LLM 隐藏）
            if (uiMapping.appOnly().containsKey(tool.name())) {
                log.info("MCP tool '{}' skipped (app_only, hidden from LLM)", tool.name());
                continue;
            }
            // ActiveMCP 过滤：enabled=false 的工具不注册
            if (activeMcpConfig != null) {
                if (activeMcpConfig.containsKey(tool.name()) && !activeMcpConfig.get(tool.name())) {
                    log.info("MCP tool '{}' skipped (ActiveMCP enabled=false)", tool.name());
                    continue;
                }
            }
            var fullName = mcpNamePrefix(serverName) + tool.name();
            if (deniedTools != null && deniedTools.contains(fullName)) {
                log.info("MCP tool '{}' skipped (excluded by deniedTools)", fullName);
                continue;
            }
            // 双名注册：模型侧可见名 = mcp__{server}__{tool}（跨 server 同名可区分），
            // callAsync 经 remoteToolName 用远端裸名执行（上游 #3080 双名构造器）
            var mcpTool = new io.agentscope.core.tool.mcp.McpTool(
                fullName,
                tool.name(),
                tool.description() != null ? tool.description() : "",
                io.agentscope.core.tool.mcp.McpTool.convertMcpSchemaToParameters(
                    tool.inputSchema(), java.util.Collections.emptySet()),
                tool.outputSchema() != null ? new java.util.concurrent.ConcurrentHashMap<>(tool.outputSchema()) : null,
                wrapper,
                null,
                serverName,
                readOnlyHint
            );
            boolean direct = directReturn.contains(tool.name());
            toolkit.registerTool(direct ? new DirectReturnMcpTool(mcpTool) : mcpTool);
            if (direct) {
                directRegistered.add(tool.name());
            }
            registeredTools.put(serverName + ":" + tool.name(),
                buildToolInfo(serverName, tool, uiMapping, direct));
            log.info("MCP tool '{}' registered as '{}' ({}{})", tool.name(),
                mcpNamePrefix(serverName) + tool.name(), readOnlyHint ? "read-only" : "permission-evaluated",
                direct ? ", direct_return" : "");
        }
        for (var name : directReturn) {
            if (!directRegistered.contains(name)) {
                log.warn("MCP {}: direct_return for '{}' has no effect (tool not registered: app_only, "
                    + "disabled by ActiveMCP, or not offered by the server)", serverName, name);
            }
        }
        // app_only 工具记录 ToolInfo（供代理校验 + /tools 标记）
        recordAppOnlyTools(serverName, uiMapping, tools);
    }

    /** 测试桥接：暴露 private registerReadOnly 供单元测试验证 app_only 过滤与 destructiveHint 记录 */
    void registerReadOnlyForTest(Toolkit toolkit, McpClientWrapper wrapper, String serverName,
                                 Map<String, Boolean> activeMcpConfig, UiMapping uiMapping) {
        registerReadOnly(toolkit, wrapper, serverName, activeMcpConfig, uiMapping);
    }

    /** 测试桥接：按显式 readOnlyHint / directReturn 走手动注册路径（验证 D6 与直返注册） */
    void registerFilteredForTest(Toolkit toolkit, McpClientWrapper wrapper, String serverName,
                                 Map<String, Boolean> activeMcpConfig, UiMapping uiMapping,
                                 boolean readOnlyHint, Set<String> directReturn) {
        registerFiltered(toolkit, wrapper, serverName, activeMcpConfig, uiMapping, readOnlyHint, directReturn, currentDeniedTools());
    }

    /** 测试桥接：以桩 wrapper 直接置注册跟踪（模拟 registerOne 成功后的缓存状态）。 */
    void registerOneForTest(Toolkit toolkit, OafConfig.McpServerConfig mcp) {
        uiMappings.put(mcp.server(), loadUiMapping(mcp));
        toolPermissions.put(mcp.server(), loadToolPermissions(mcp));
        userHeaderRules.put(mcp.server(), loadUserHeaderRule(mcp));
        registeredWrappers.put(mcp.server(), dummyWrapper(mcp.server()));
    }

    /** 测试桩 wrapper：不发起任何连接，仅供注册跟踪/清理逻辑验证。 */
    private static McpClientWrapper dummyWrapper(String serverName) {
        return new McpClientWrapper(serverName) {
            @Override
            public reactor.core.publisher.Mono<Void> initialize() {
                return reactor.core.publisher.Mono.empty();
            }

            @Override
            public reactor.core.publisher.Mono<List<io.modelcontextprotocol.spec.McpSchema.Tool>> listTools() {
                return reactor.core.publisher.Mono.just(List.of());
            }

            @Override
            public reactor.core.publisher.Mono<io.modelcontextprotocol.spec.McpSchema.CallToolResult> callTool(
                    String name, Map<String, Object> arguments) {
                return reactor.core.publisher.Mono.error(new UnsupportedOperationException("stub"));
            }

            @Override
            public reactor.core.publisher.Mono<io.modelcontextprotocol.spec.McpSchema.CallToolResult> callTool(
                    String name, Map<String, Object> arguments, Map<String, Object> meta) {
                return reactor.core.publisher.Mono.error(new UnsupportedOperationException("stub"));
            }

            @Override
            public void close() {
                // stub 无资源
            }
        };
    }

    /** 测试桥接：预置工具权限行为缓存（模拟 registerAll 装载） */
    void setToolPermissionsForTest(String serverName, Map<String, String> perms) {
        toolPermissions.put(serverName, perms);
    }

    /** 测试桥接：预置只读 server 缓存（模拟 registerAll 装载） */
    void setReadOnlyForTest(String serverName, boolean readOnly) {
        readOnlyServers.put(serverName, readOnly);
    }

    /** 测试桥接：标记 destructiveHint（模拟 buildToolInfo 记录） */
    void markDestructiveHintForTest(String serverName, String toolName) {
        destructiveHints.put(serverName + ":" + toolName, true);
    }

    /**
     * 从 config.yaml 读取原始 Map。
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> loadConfigYaml(OafConfig.McpServerConfig mcp) {
        var mcpDir = resolveMcpDir(mcp);
        var configYaml = mcpDir.resolve("config.yaml");
        if (!configYaml.toFile().exists()) {
            return null;
        }
        try {
            var yaml = new Yaml();
            return (Map<String, Object>) yaml.load(Files.newInputStream(configYaml));
        } catch (Exception e) {
            log.error("Failed to load config.yaml for {}: {}", mcp.server(), e.getMessage());
            return null;
        }
    }

    /**
     * 从 config.yaml 构建共享连接句柄（可换芯，issue #348）。
     * 构建/握手由 {@link #buildBaseClient} 完成，此处仅负责句柄包装——
     * 所有 toolkit 注册的都是句柄实例，断联恢复靠句柄换芯而非重注册。
     *
     * @return 可换芯句柄；config.yaml 缺失/格式错误或构建失败返回 null
     */
    McpClientWrapper buildClient(OafConfig.McpServerConfig mcp) {
        var base = buildBaseClient(mcp);
        return base == null ? null : new ReconnectableMcpClientWrapper(mcp.server(), base);
    }

    /**
     * 从 config.yaml 构建裸 MCP 连接（UserScoped 装饰器，含静态凭据发现 + _meta 剥离）。
     * 支持 sse / streamableHttp / stdio 三种传输。
     * package-private：构建本身不发起连接，便于单元测试（测试覆写此方法注入桩连接）。
     */
    @SuppressWarnings("unchecked")
    McpClientWrapper buildBaseClient(OafConfig.McpServerConfig mcp) {
        var mcpDir = resolveMcpDir(mcp);
        var configYaml = mcpDir.resolve("config.yaml");
        if (!configYaml.toFile().exists()) {
            log.warn("MCP config.yaml not found for {} at {}", mcp.server(), configYaml);
            return null;
        }

        try {
            var yaml = new Yaml();
            var data = (Map<String, Object>) yaml.load(Files.newInputStream(configYaml));
            if (data == null || !data.containsKey("connection")) {
                log.warn("MCP config.yaml for {} missing 'connection' section", mcp.server());
                return null;
            }
            var conn = (Map<String, Object>) data.get("connection");
            var type = (String) conn.getOrDefault("type", "sse");

            var builder = McpClientBuilder.create(mcp.server());

            switch (type) {
                case "stdio" -> {
                    var command = (String) conn.get("command");
                    var args = (List<String>) conn.getOrDefault("args", List.of());
                    builder.stdioTransport(command, args.toArray(new String[0]));
                    log.info("MCP {} stdio: {} {}", mcp.server(), command, args);
                }
                case "streamableHttp", "http" -> {
                    builder.streamableHttpTransport((String) conn.get("url"));
                    log.info("MCP {} streamableHttp: {}", mcp.server(), conn.get("url"));
                }
                default -> { // sse
                    builder.sseTransport((String) conn.get("url"));
                    log.info("MCP {} sse: {}", mcp.server(), conn.get("url"));
                }
            }

            // 认证（可选）
            if (data.containsKey("auth")) {
                var auth = (Map<String, Object>) data.get("auth");
                var token = (String) auth.get("token");
                if (token != null && !token.isBlank()) {
                    builder.header("Authorization", "Bearer " + resolveEnv(token));
                }
            }

            // 用户级 header 注入（userHeaders 节）+ reqHeader: 透传剥离：所有传输一律装饰
            // （含 stdio：EMPTY rule 仅做 _meta 剥离、无 header 注入，issue #225——HTTP server
            // 声明的透传凭据随 per-turn 全 server 共享 McpMeta 同样会漏进 stdio 的 _meta。
            // 常驻化，mcp-chat-header-forward-design §6.4——剥离是全 server 的 _meta 卫生行为，
            // 不依赖 userHeaders 是否声明；判据是传输类型而非 rule 非空）
            UserHeaderRule userHeaderRule = null;
            if ("stdio".equals(type)) {
                if (data.containsKey("userHeaders")) {
                    log.warn("MCP {} declares userHeaders but uses 'stdio' transport; "
                        + "user-scoped headers/arguments only apply to HTTP transports - ignored",
                        mcp.server());
                }
            } else {
                userHeaderRule = parseUserHeaders(data, mcp.server());
                builder.httpRequestCustomizer(McpUserHeaderCustomizer.userHeader());
            }

            // buildAsync：per-call header 依赖 Reactor Context 传播（sync 客户端 block() 桥接会断链）
            var wrapper = builder.buildAsync().block();
            if (wrapper == null) {
                log.warn("MCP client build returned empty for {}", mcp.server());
                return null;
            }
            if (userHeaderRule != null) {
                log.info("MCP {} user-scoped headers enabled: {} header(s), {} argument(s), on-missing={}",
                    mcp.server(), userHeaderRule.headers().size(), userHeaderRule.arguments().size(),
                    userHeaderRule.denyOnMissing() ? "deny" : "passthrough");
            }
            return new UserScopedMcpClientWrapper(wrapper,
                userHeaderRule != null ? userHeaderRule : UserHeaderRule.EMPTY);
        } catch (Exception e) {
            log.error("Failed to build MCP client for {}: {}", mcp.server(), e.getMessage());
            return null;
        }
    }

    /**
     * 解析 config.yaml 的 userHeaders 节。
     *
     * 格式：
     * userHeaders:
     *   headers: { X-User-Id: userId, ... }   # header 名 → McpMeta entries key（HTTP header 通道）
     *   arguments: { taskId: reqHeader:taskid, ... }  # 工具参数名 → McpMeta entries key（参数注入通道）
     *   on-missing: deny | passthrough        # 缺省 deny（fail-closed），仅作用于 headers 通道
     *
     * 两节取值源同款（userId / reqHeader:<小写头名>），可只声明其一
     * （mcp-header-arguments-injection-design §4）。
     *
     * package-private：不发起连接，便于单元测试。
     *
     * @return 解析结果；无 userHeaders 节 / 两节均无有效映射时返回 null
     */
    UserHeaderRule parseUserHeaders(Map<String, Object> data, String serverName) {
        if (!(data.get("userHeaders") instanceof Map<?, ?> uh)) {
            return null;
        }
        var headers = parseUserHeaderMappings(uh.get("headers"), "userHeaders.headers", serverName);
        var arguments = parseUserHeaderMappings(uh.get("arguments"), "userHeaders.arguments", serverName);
        if (headers == null && arguments == null) {
            log.warn("MCP {}: userHeaders has no valid headers/arguments mappings, ignored", serverName);
            return null;
        }
        var onMissing = uh.get("on-missing");
        boolean denyOnMissing = true; // 缺省 deny（fail-closed）
        if (onMissing instanceof String s) {
            denyOnMissing = !"passthrough".equals(s);
            if (denyOnMissing && !"deny".equals(s)) {
                log.warn("MCP {}: unknown userHeaders.on-missing '{}', fallback to deny", serverName, s);
            }
        } else if (onMissing != null) {
            log.warn("MCP {}: invalid userHeaders.on-missing '{}', fallback to deny", serverName, onMissing);
        }
        var redactRaw = uh.get("redact-trace-arguments");
        boolean redactTraceArguments = false;
        if (redactRaw instanceof Boolean b) {
            redactTraceArguments = b;
        } else if (redactRaw != null) {
            log.warn("MCP {}: invalid userHeaders.redact-trace-arguments '{}', fallback to false",
                serverName, redactRaw);
        }
        return new UserHeaderRule(
            headers != null ? Map.copyOf(headers) : Map.of(),
            arguments != null ? Map.copyOf(arguments) : Map.of(),
            denyOnMissing,
            redactTraceArguments);
    }

    /**
     * 解析 userHeaders 下单个映射节（headers / arguments）。
     *
     * <p>键 = header 名 / 工具参数名（原样大小写保留——参数名匹配的是下游 schema，大小写
     * 敏感）；值 = McpMeta entries key，{@code reqHeader:<头名>} 取值源前缀后段强制
     * lowercase 归一（保证与捕获键确定匹配）、平台 denylist 命中即剔除
     * （mcp-chat-header-forward-design §5 同款语义，两节共用）。
     *
     * @return 解析结果；节缺省 / 非映射 / 全部条目非法时返回 null
     */
    private static Map<String, String> parseUserHeaderMappings(Object section, String sectionName,
                                                               String serverName) {
        if (!(section instanceof Map<?, ?> rawMappings)) {
            return null;
        }
        var parsed = new LinkedHashMap<String, String>();
        for (var entry : rawMappings.entrySet()) {
            if (!(entry.getKey() instanceof String name) || name.isBlank()
                || !(entry.getValue() instanceof String metaKey) || metaKey.isBlank()) {
                log.warn("MCP {}: invalid {} entry ignored: {}={}",
                    serverName, sectionName, entry.getKey(), entry.getValue());
                continue;
            }
            // reqHeader: 取值源（chat 请求透传头）：空名按 invalid entry 丢弃
            //（恒 deny 的坏映射 + 名单混入空串）
            if (metaKey.startsWith(ChatRequestHeaders.META_KEY_PREFIX)) {
                var declared = metaKey.substring(ChatRequestHeaders.META_KEY_PREFIX.length());
                if (declared.isBlank()) {
                    log.warn("MCP {}: invalid {} entry ignored: {}={}",
                        serverName, sectionName, name, metaKey);
                    continue;
                }
                var lowerName = declared.toLowerCase();
                if (!lowerName.equals(declared)) {
                    log.info("MCP {}: reqHeader value '{}' normalized to lowercase '{}'",
                        serverName, metaKey, ChatRequestHeaders.META_KEY_PREFIX + lowerName);
                }
                if (ChatRequestHeaders.isDenied(lowerName)) {
                    log.warn("MCP {}: forwarded header '{}' is denied by platform policy, mapping ignored",
                        serverName, lowerName);
                    continue;
                }
                metaKey = ChatRequestHeaders.META_KEY_PREFIX + lowerName;
            }
            parsed.put(name, metaKey);
        }
        return parsed.isEmpty() ? null : parsed;
    }

    /** 支持 ${ENV_VAR} 语法。 */
    private String resolveEnv(String value) {
        if (value.startsWith("${") && value.endsWith("}")) {
            var envName = value.substring(2, value.length() - 1);
            var envVal = System.getenv(envName);
            if (envVal != null) {
                return envVal;
            }
            log.warn("Env var {} not set, using empty value", envName);
            return "";
        }
        return value;
    }

    /**
     * 构建独立连接的 SDK 原生 McpSyncClient（供 McpResourceProxy 资源代理使用）。
     * 与 buildClient（agentscope McpClientBuilder）独立，同一 config.yaml 连接配置。
     * 0.17.0 构建方式：McpClient.sync(transport).build()（无 McpSyncClient.builder()）。
     * package-private：不发起连接（懒连接由调用方控制），便于单元测试。
     *
     * @return 未配置/构建失败返回 null
     */
    @SuppressWarnings("unchecked")
    McpSyncClient buildSyncClient(OafConfig.McpServerConfig mcp) {
        var mcpDir = resolveMcpDir(mcp);
        var configYaml = mcpDir.resolve("config.yaml");
        if (!configYaml.toFile().exists()) {
            log.warn("MCP config.yaml not found for {} at {}", mcp.server(), configYaml);
            return null;
        }
        try {
            var yaml = new Yaml();
            var data = (Map<String, Object>) yaml.load(Files.newInputStream(configYaml));
            if (data == null || !data.containsKey("connection")) {
                log.warn("MCP config.yaml for {} missing 'connection' section", mcp.server());
                return null;
            }
            var conn = (Map<String, Object>) data.get("connection");
            var type = (String) conn.getOrDefault("type", "sse");

            // 认证（可选）：Authorization header 注入（仅在 HTTP 类 transport 生效，stdio 不支持 header）
            final var authHeader = extractAuthHeader(data);

            // 构建 transport（支持与 buildClient 相同的三种传输）
            io.modelcontextprotocol.spec.McpClientTransport transport;
            if ("stdio".equals(type)) {
                var command = (String) conn.get("command");
                var args = (List<String>) conn.getOrDefault("args", List.of());
                var params = ServerParameters.builder(command).args(args).build();
                transport = new StdioClientTransport(params, io.modelcontextprotocol.json.McpJsonMapper.getDefault());
            } else if ("streamableHttp".equals(type) || "http".equals(type)) {
                var endpoint = (String) conn.get("url");
                var builder = HttpClientStreamableHttpTransport.builder(endpoint);
                if (authHeader != null) {
                    builder = builder.customizeRequest(req -> req.header("Authorization", authHeader));
                }
                transport = builder.build();
            } else {
                var builder = HttpClientSseClientTransport.builder((String) conn.get("url"));
                if (authHeader != null) {
                    builder = builder.customizeRequest(req -> req.header("Authorization", authHeader));
                }
                transport = builder.build();
            }

            return McpClient.sync(transport).build();
        } catch (Exception e) {
            log.error("Failed to build sync MCP client for {}: {}", mcp.server(), e.getMessage());
            return null;
        }
    }

    /** 从 config.yaml 提取 Authorization header 值；未配置 auth.token 返回 null */
    @SuppressWarnings("unchecked")
    private String extractAuthHeader(Map<String, Object> data) {
        if (!data.containsKey("auth")) {
            return null;
        }
        var auth = (Map<String, Object>) data.get("auth");
        var token = (String) auth.get("token");
        if (token == null || token.isBlank()) {
            return null;
        }
        return "Bearer " + resolveEnv(token);
    }

    public String registerDynamicConnector(Toolkit toolkit, ConnectorDefinition definition,
                                           Map<String, String> credentials) {
        return registerDynamicConnector(toolkit, definition, credentials, null);
    }

    String registerDynamicConnector(Toolkit toolkit, ConnectorDefinition definition,
                                    Map<String, String> credentials,
                                    java.util.function.Function<ConnectorMcpServerSpec, McpClientWrapper> clientFactory) {
        if (toolkit == null) {
            throw new ConnectorException("connector_unavailable", "连接器初始化失败: 运行时尚未就绪");
        }
        var serverName = definition.serverName();
        synchronized (dynamicLock) {
            var checksumMap = dynamicToolkitChecksums.computeIfAbsent(toolkit, k -> new LinkedHashMap<>());
            if (definition.checksum().equals(checksumMap.get(serverName))) {
                return serverName;
            }
            cleanupDynamicServer(toolkit, serverName);
            var wrapperKey = serverName + "@" + definition.checksum();
            var composite = dynamicClients.get(wrapperKey);
            if (composite == null) {
                composite = buildDynamicComposite(serverName, definition, credentials, clientFactory);
                dynamicClients.put(wrapperKey, composite);
            }
            var serverTools = ((DynamicCompositeMcpClient) composite).listServerTools();
            var mergedPermissions = new LinkedHashMap<String, String>();
            var mergedRule = mergeDynamicUserHeaders(definition);
            boolean allReadOnly = !definition.servers().isEmpty();
            for (var server : definition.servers()) {
                allReadOnly = allReadOnly && server.readOnly();
                mergedPermissions.putAll(server.toolPermissions());
            }
            var registeredInToolkit = new ArrayList<String>();
            try {
                for (var entry : serverTools) {
                    var serverSpec = entry.spec();
                    for (var tool : entry.tools()) {
                        if (serverSpec.enabledTools() != null && !serverSpec.enabledTools().contains(tool.name())) {
                            continue;
                        }
                        if (serverSpec.disabledTools().contains(tool.name())) {
                            continue;
                        }
                        var fullName = mcpNamePrefix(serverName) + tool.name();
                        var behavior = serverSpec.toolPermissions().getOrDefault(tool.name(), "allow");
                        var dynamicTool = new DynamicMcpTool(
                            fullName,
                            tool.name(),
                            tool.description() != null ? tool.description() : "",
                            io.agentscope.core.tool.mcp.McpTool.convertMcpSchemaToParameters(
                                tool.inputSchema(), java.util.Collections.emptySet()),
                            tool.outputSchema() != null
                                ? new ConcurrentHashMap<>(tool.outputSchema()) : null,
                            composite,
                            serverName,
                            serverSpec.readOnly(),
                            behavior);
                        boolean direct = serverSpec.directReturn().contains(tool.name());
                        toolkit.registerTool(direct ? new DirectReturnMcpTool(dynamicTool) : dynamicTool);
                        registeredInToolkit.add(fullName);
                        var uiUri = discoverUiResourceUri(tool);
                        var info = new ToolInfo(tool.name(), fullName,
                            tool.description() != null ? tool.description() : "",
                            serverName, uiUri, uiUri != null ? "auto" : null, false, direct);
                        registeredTools.put(serverName + ":" + tool.name(), info);
                        destructiveHints.put(serverName + ":" + tool.name(),
                            tool.annotations() != null && Boolean.TRUE.equals(tool.annotations().destructiveHint()));
                        dynamicToolToServer.put(fullName, serverName);
                        dynamicToolInfos.put(fullName, info);
                    }
                }
                toolPermissions.put(serverName, Map.copyOf(mergedPermissions));
                readOnlyServers.put(serverName, allReadOnly);
                userHeaderRules.put(serverName, mergedRule);
                dynamicServers.add(serverName);
                checksumMap.put(serverName, definition.checksum());
                var toolsMap = dynamicToolkitTools.computeIfAbsent(toolkit, k -> new LinkedHashMap<>());
                toolsMap.put(serverName, List.copyOf(registeredInToolkit));
                return serverName;
            } catch (ConnectorException e) {
                rollbackDynamicTools(toolkit, registeredInToolkit, serverName);
                throw e;
            } catch (RuntimeException e) {
                rollbackDynamicTools(toolkit, registeredInToolkit, serverName);
                throw new ConnectorException("connector_unavailable", "连接器初始化失败: " + e.getClass().getSimpleName(), e);
            }
        }
    }

    private McpClientWrapper buildDynamicComposite(String serverName, ConnectorDefinition definition,
                                                   Map<String, String> credentials,
                                                   java.util.function.Function<ConnectorMcpServerSpec, McpClientWrapper> clientFactory) {
        var delegates = new ArrayList<DynamicCompositeMcpClient.ServerDelegate>();
        int index = 0;
        for (var server : definition.servers()) {
            McpClientWrapper base;
            if (clientFactory != null) {
                base = clientFactory.apply(server);
            } else {
                base = buildDynamicServerClient(serverName + "#" + index, server, credentials);
            }
            if (base == null) {
                throw new ConnectorException("connector_unavailable", "连接器初始化失败");
            }
            var rule = server.userHeaders() != null ? server.userHeaders() : UserHeaderRule.EMPTY;
            delegates.add(DynamicCompositeMcpClient.delegate(server,
                new UserScopedMcpClientWrapper(base, rule)));
            index++;
        }
        return new DynamicCompositeMcpClient(serverName, delegates);
    }

    private McpClientWrapper buildDynamicServerClient(String clientName, ConnectorMcpServerSpec server,
                                                      Map<String, String> credentials) {
        var headers = resolveDynamicHeaders(server, credentials);
        var builder = McpClientBuilder.create(clientName);
        if ("sse".equals(server.transport())) {
            builder.sseTransport(server.url());
        } else {
            builder.streamableHttpTransport(server.url());
        }
        if (!headers.isEmpty()) {
            builder.headers(headers);
        }
        builder.httpRequestCustomizer(McpUserHeaderCustomizer.userHeader());
        var wrapper = builder.buildAsync().block();
        if (wrapper == null) {
            throw new ConnectorException("connector_unavailable", "连接器初始化失败");
        }
        return wrapper;
    }

    private static Map<String, String> resolveDynamicHeaders(ConnectorMcpServerSpec server,
                                                             Map<String, String> credentials) {
        var headers = new LinkedHashMap<String, String>();
        var pattern = java.util.regex.Pattern.compile("\\$\\{([^}]+)}");
        for (var entry : server.headers().entrySet()) {
            var matcher = pattern.matcher(entry.getValue());
            var sb = new StringBuilder();
            while (matcher.find()) {
                var name = matcher.group(1);
                var value = credentials != null ? credentials.get(name) : null;
                if (value == null) {
                    throw new ConnectorException("connector_rejected", "连接器解析失败: 缺少凭证 " + name);
                }
                matcher.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement(value));
            }
            matcher.appendTail(sb);
            headers.put(entry.getKey(), sb.toString());
        }
        var auth = server.auth();
        if (auth != null) {
            var value = credentials != null ? credentials.get(auth.credentialKey()) : null;
            if (value == null) {
                throw new ConnectorException("connector_rejected", "连接器解析失败: 缺少凭证 " + auth.credentialKey());
            }
            headers.put(auth.headerName(), (auth.prefix() == null ? "" : auth.prefix()) + value);
        }
        return headers;
    }

    private static UserHeaderRule mergeDynamicUserHeaders(ConnectorDefinition definition) {
        var headers = new LinkedHashMap<String, String>();
        var arguments = new LinkedHashMap<String, String>();
        boolean deny = false;
        boolean redact = false;
        boolean any = false;
        for (var server : definition.servers()) {
            var rule = server.userHeaders();
            if (rule == null) {
                continue;
            }
            if (!rule.headers().isEmpty() || !rule.arguments().isEmpty()) {
                any = true;
                headers.putAll(rule.headers());
                arguments.putAll(rule.arguments());
                deny = deny || rule.denyOnMissing();
                redact = redact || rule.redactTraceArguments();
            }
        }
        return any ? new UserHeaderRule(Map.copyOf(headers), Map.copyOf(arguments), deny, redact) : UserHeaderRule.EMPTY;
    }

    private void cleanupDynamicServer(Toolkit toolkit, String serverName) {
        var previousTools = dynamicToolkitTools.get(toolkit) != null
            ? dynamicToolkitTools.get(toolkit).remove(serverName) : null;
        if (previousTools != null) {
            for (var fullName : previousTools) {
                try {
                    toolkit.removeTool(fullName);
                } catch (RuntimeException ignored) {
                }
                dynamicToolToServer.remove(fullName);
                dynamicToolInfos.remove(fullName);
            }
        }
        if (dynamicToolkitChecksums.get(toolkit) != null) {
            dynamicToolkitChecksums.get(toolkit).remove(serverName);
        }
        var keys = new ArrayList<String>();
        for (var entry : registeredTools.entrySet()) {
            if (entry.getKey().startsWith(serverName + ":")) {
                keys.add(entry.getKey());
            }
        }
        keys.forEach(registeredTools::remove);
        var displayKeys = new ArrayList<String>();
        for (var entry : dynamicToolToServer.entrySet()) {
            if (serverName.equals(entry.getValue())) {
                displayKeys.add(entry.getKey());
            }
        }
        displayKeys.forEach(name -> {
            dynamicToolToServer.remove(name);
            dynamicToolInfos.remove(name);
        });
        destructiveHints.keySet().removeIf(key -> key.startsWith(serverName + ":"));
        toolPermissions.remove(serverName);
        readOnlyServers.remove(serverName);
        userHeaderRules.remove(serverName);
    }

    private void rollbackDynamicTools(Toolkit toolkit, List<String> registeredInToolkit, String serverName) {
        for (var fullName : registeredInToolkit) {
            try {
                toolkit.removeTool(fullName);
            } catch (RuntimeException ignored) {
            }
            dynamicToolToServer.remove(fullName);
            dynamicToolInfos.remove(fullName);
        }
        registeredTools.keySet().removeIf(key -> key.startsWith(serverName + ":"));
        destructiveHints.keySet().removeIf(key -> key.startsWith(serverName + ":"));
        toolPermissions.remove(serverName);
        readOnlyServers.remove(serverName);
        userHeaderRules.remove(serverName);
        var toolsMap = dynamicToolkitTools.get(toolkit);
        if (toolsMap != null) {
            toolsMap.remove(serverName);
        }
    }

    public boolean isDynamicTool(String toolName) {
        return toolName != null && dynamicToolToServer.containsKey(toolName);
    }

    public List<ToolInfo> getDynamicTools() {
        return new ArrayList<>(dynamicToolInfos.values());
    }

    /**
     * 按 server 名称查询已注册的 MCP 工具。
     */
    public List<ToolInfo> getToolsByServer(String serverName) {
        if (serverName == null || serverName.isBlank()) {
            return List.of();
        }
        var prefix = serverName + ":";
        return registeredTools.entrySet().stream()
            .filter(e -> e.getKey().startsWith(prefix))
            .map(Map.Entry::getValue)
            .toList();
    }

    /**
     * 获取所有已注册的 MCP 工具。
     */
    public List<ToolInfo> getAllRegisteredTools() {
        return new ArrayList<>(registeredTools.values());
    }

    /**
     * 已注册 MCP 工具信息。
     *
     * @param name          远端裸名（如 get_weather）
     * @param displayName   API 展示名（如 mcp__travel__get_weather）
     * @param description   工具描述
     * @param serverName    MCP 服务器名
     * @param uiResourceUri UI 资源 URI（"ui://..."），无 UI 为 null
     * @param uiSource      UI 元数据来源："config"（config.yaml 声明）/ "auto"（_meta.ui 自动发现）；无 UI 为 null
     * @param appOnly       是否 app_only 工具（仅卡片可调，对 LLM 隐藏）
     * @param directReturn  是否直返工具（config.yaml direct_return.tools；执行成功后结果原样作为本轮最终输出并终止本轮）
     */
    public record ToolInfo(
        String name,
        String displayName,
        String description,
        String serverName,
        String uiResourceUri,
        String uiSource,
        boolean appOnly,
        boolean directReturn
    ) {
        /** 无 UI 元数据的旧构造（保持兼容） */
        public ToolInfo(String name, String displayName, String description, String serverName) {
            this(name, displayName, description, serverName, null, null, false, false);
        }
    }

    /**
     * config.yaml ui 段解析结果（MCP Apps 静态声明）。
     *
     * @param tools    普通工具的 UI 声明（工具名 → ui:// URI）
     * @param appOnly  app_only 工具声明（工具名 → ui:// URI，不注册 Toolkit，仅卡片可调）
     * @param csp      CSP 白名单静态声明（connect_domains / resource_domains）
     */
    public record UiMapping(
        Map<String, String> tools,
        Map<String, String> appOnly,
        UiCsp csp
    ) {
        public static UiMapping empty() {
            return new UiMapping(Map.of(), Map.of(), UiCsp.empty());
        }
    }

    /**
     * CSP 白名单静态声明（host 只允许收紧，见 4.4）。
     *
     * @param connectDomains  connect-src 允许的外联域（默认仅同源代理）
     * @param resourceDomains 资源加载允许的外联域（img/media/script 等）
     */
    public record UiCsp(
        List<String> connectDomains,
        List<String> resourceDomains
    ) {
        public static UiCsp empty() {
            return new UiCsp(List.of(), List.of());
        }
    }
}
