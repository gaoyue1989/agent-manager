// OAF 包生成器（M3）：创建页表单 → AGENTS.md（frontmatter 派生）+ skills 复制 +
// mcp-configs 注入 → zip 登记 → 复用既有 Publish 发布。
// 决议 5：vendorKey 固定平台命名空间；agentKey/slug 由名称 slugify 同源派生；
// 生成 v1 即版本链起点。业务运行时契约以 agent-framework OafConfigLoader 为准：
// 子 agent 的 frontmatter YAML 键为 `agents`（含 endpoint 字段），非设计稿措辞的
// subAgents —— 生成包必须能被运行时解析（业务面零改动优先）。
package service

import (
	"bytes"
	"crypto/md5"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"log"
	"regexp"
	"strconv"
	"strings"
	"sync"
	"unicode/utf8"

	"gopkg.in/yaml.v3"

	"agent-manager/backend/internal/service/platformconfig"
	"agent-manager/backend/internal/store"
)

// platformVendorKey 平台命名空间（同 release-agent 先例）。
const platformVendorKey = "agentmanager"

// PlatformVendorKey 导出（console preview-name 响应使用）。
func PlatformVendorKey() string { return platformVendorKey }

// builtinPlatformMCPServer 内置虚拟连接器（M6 §2.2）：不落表，创建页注入选项，
// 生成包 mcp-configs/platform/config.yaml 按 release-agent 同款格式硬编码模板。
const builtinPlatformMCPServer = "platform"

// specProfileOf 规格档直译（决议 4，见 publish.go specProfiles）。

// ModelConnRef 创建表单的模型连接勾选。
type ModelConnRef struct {
	ConnectionID uint `json:"connectionId"`
	IsDefault    bool `json:"isDefault"`
}

// SkillRef 创建表单的 Skill 勾选。Skill 中心（2026-10-19）后主形态 = 技能资产引用：
// source="skill"（SkillID 必填；Version 可选 = 空 取该资产最新发布版）→ 生成包复制
// 技能版本 PVC 目录（skills/{skillID}/{version}/，随包自包含）。兼容形态保留：
// source="package"（历史：从 OAF 包勾选，PackageID 定位）| "l4"（运行时注入，不进包）。
type SkillRef struct {
	Name      string `json:"name"`
	Source    string `json:"source"`
	SkillID   uint   `json:"skillId,omitempty"`   // source=skill：技能资产 id
	Version   string `json:"version,omitempty"`   // source=skill：锁定版本（空=最新发布版）
	PackageID uint   `json:"packageId,omitempty"` // source=package（历史形态）
}

// SubAgentRef 创建表单的 SubAgent 行（远程形态带 endpoint）。
type SubAgentRef struct {
	Agent       string   `json:"agent"`
	Role        string   `json:"role"`
	Delegations []string `json:"delegations"`
	Endpoint    string   `json:"endpoint"` // 空=本地子代理（workspace subagents/*.md）
}

// McpServerRef 创建表单的 MCP 勾选（ConnectorID 引用工具管理连接器；Builtin=platform 内置）。
type McpServerRef struct {
	ConnectorID uint   `json:"connectorId"`
	Builtin     string `json:"builtin,omitempty"` // "platform"
}

// SandboxForm 创建/编辑表单的沙箱配置（demo §5 沙箱配置区块）。
// Enabled 指针区分「未提交」（nil，包不写声明、env 不注入）与「显式开/关」：
// 显式关必须落包声明 config.sandbox.enabled=false——否则运行时三层裁决会回退到
// 包内已有旧版本的 true（copy-on-write 沿用），用户关闭的意图失效。
type SandboxForm struct {
	Enabled    *bool  `json:"enabled"`
	Image      string `json:"image,omitempty"`          // 空 = 运行时默认镜像（不注入 env）
	TimeoutMin int    `json:"timeoutMinutes,omitempty"` // 0 = 不注入（运行时默认 60）
	MemoryMB   int    `json:"memoryMb,omitempty"`       // 0 = 不注入（运行时默认 1024）
	CPUCount   int    `json:"cpuCount,omitempty"`       // 0 = 不注入（运行时默认 1）
	// Pool 自动建池容量四值（显式开启沙箱时生效；未提交 = 缺省 {1,1,2,3}）。
	// 仅创建/导入模式使用；编辑模式不改池容量（运维侧沙箱管理页调整）。
	Pool *SandboxPoolForm `json:"pool,omitempty"`
}

// SandboxPoolForm 自动建池容量四值（指针区分未提交与显式 0）。
type SandboxPoolForm struct {
	PoolMin   *int32 `json:"poolMin"`
	BufferMin *int32 `json:"bufferMin"`
	BufferMax *int32 `json:"bufferMax"`
	PoolMax   *int32 `json:"poolMax"`
}

// sandboxOn 显式开启沙箱（三态判定：nil=未提交 / true=开 / false=显式关）。
func (f *SandboxForm) sandboxOn() bool {
	return f != nil && f.Enabled != nil && *f.Enabled
}

// poolCapacity 解析自动建池容量：未提交 = 缺省；提交须四值齐备且满足容量链。
func (f *SandboxForm) poolCapacity() (SandboxCapacitySpec, error) {
	if f == nil || f.Pool == nil {
		return autoSandboxPoolCapacity, nil
	}
	p := f.Pool
	if p.PoolMin == nil || p.BufferMin == nil || p.BufferMax == nil || p.PoolMax == nil {
		return SandboxCapacitySpec{}, fmt.Errorf("%w: sandbox.pool 须同时提供 poolMin/bufferMin/bufferMax/poolMax", ErrInvalidForm)
	}
	spec := SandboxCapacitySpec{PoolMin: *p.PoolMin, BufferMin: *p.BufferMin, BufferMax: *p.BufferMax, PoolMax: *p.PoolMax}
	if err := spec.validate(); err != nil {
		return SandboxCapacitySpec{}, err
	}
	return spec, nil
}

// MemoryForm 记忆供给配置（openviking-memory-integration-design §11.1，创建/编辑表单
// 「记忆配置」区块）：Provider 三态——""（跟随平台派生：平台启用即 openviking、未启用即
// local，不注入键）、"local"（显式退出）、"openviking"（显式接管）。OVK 开关 true 注入
// "true"、false 清除键（与未设置同语义，聚合状态表读缺省 false 一致）。注入键全为
// 服务 env 用户可设键（平台注入键 OPENVIKING_URL/ACCOUNT/OVK_ADMIN_KEY/USER_SEED 不在
// 表单面——由发布链路派生）。
type MemoryForm struct {
	Provider         string `json:"provider,omitempty"`
	SessionCommit    bool   `json:"sessionCommit"`
	KnowledgeImport  bool   `json:"knowledgeImport"`
	SharedSkills     bool   `json:"sharedSkills"`
	MCPSharedContext bool   `json:"mcpSharedContext"`
}

// memoryEnv 表单记忆配置 → 服务 env：返回 (注入键, 需清除键)。provider 空态清除
// 显式键（切回平台派生）；开关 false 清除（显式关 = 不设置）。清除语义仅表单管键。
func (m *MemoryForm) memoryEnv() (map[string]string, []string) {
	inject := map[string]string{}
	var clear []string
	if m == nil {
		return inject, clear
	}
	switch m.Provider {
	case MemoryProviderLocal, MemoryProviderOpenViking:
		inject[AgentMemoryProviderEnv] = m.Provider
	default:
		clear = append(clear, AgentMemoryProviderEnv) // 默认态：清显式值（切回平台派生）
	}
	for _, sw := range []struct {
		on  bool
		key string
	}{
		{m.SessionCommit, OvkSessionCommitEnv},
		{m.KnowledgeImport, OvkKnowledgeImportEnv},
		{m.SharedSkills, OvkSharedSkillsEnv},
		{m.MCPSharedContext, OvkMCPSharedCtxEnv},
	} {
		if sw.on {
			inject[sw.key] = "true"
		} else {
			clear = append(clear, sw.key)
		}
	}
	return inject, clear
}

// normalized 沙箱资源项边界校验：负值归零（不注入），上限护栏防误填。
func (s *SandboxForm) normalized() {
	if s.TimeoutMin < 0 {
		s.TimeoutMin = 0
	}
	if s.MemoryMB < 0 {
		s.MemoryMB = 0
	}
	if s.CPUCount < 0 {
		s.CPUCount = 0
	}
}

// AgentForm 创建/编辑共用表单（编辑无 mode，见 UpdateAgent）。
type AgentForm struct {
	Mode             string         `json:"mode"` // harness | import | adopt
	Name             string         `json:"name"`
	Description      string         `json:"description"`
	Image            string         `json:"image"`
	ModelConnections []ModelConnRef `json:"modelConnections"`
	Prompt           string         `json:"prompt"`
	Skills           []SkillRef     `json:"skills"`
	SubAgents        []SubAgentRef  `json:"subAgents"`
	McpServers       []McpServerRef `json:"mcpServers"`
	Sandbox          *SandboxForm   `json:"sandbox,omitempty"`
	Memory           *MemoryForm    `json:"memory,omitempty"`
	Spec             string         `json:"spec"`
	Replicas         int            `json:"replicas"`
	PublicEndpoint   *bool          `json:"publicEndpoint"`
	// RemoteAuth 集成凭证（endpoint → 认证头值）：仅进当次发布 Secret，不落表不落包（M7 §2.3）
	RemoteAuth map[string]string `json:"remoteAuth,omitempty"`
	// ImportPackageID import 模式：上传包 / 公共包派生来源
	ImportPackageID *uint `json:"importPackageId,omitempty"`
	// AdoptServiceID adopt 模式（纳管存量服务，仅平台 admin）：存量 service id
	AdoptServiceID *uint `json:"adoptServiceId,omitempty"`
}

var (
	agentKeyInvalidRe = regexp.MustCompile(`[^a-z0-9-]+`)
	agentKeyDashRe    = regexp.MustCompile(`-{2,}`)
)

// SlugifyAgentKey 名称 → agentKey（决议 5）：小写、非 [a-z0-9-] 转 -、压缩连续 -、
// 去首尾 -。中文字符全部剥离；结果为空时确定性回退 agent-{md5 前 6 位}——同名恒同 key，
// preview-name 预览与实际创建必然一致（随机回退会让两次派生不一致，部署实测发现）。
func SlugifyAgentKey(name string) string {
	lower := strings.ToLower(name)
	converted := agentKeyInvalidRe.ReplaceAllString(lower, "-")
	converted = agentKeyDashRe.ReplaceAllString(converted, "-")
	converted = strings.Trim(converted, "-")
	if converted == "" {
		sum := md5.Sum([]byte(name))
		return "agent-" + hex.EncodeToString(sum[:3])
	}
	if len(converted) > 63 {
		converted = strings.Trim(converted[:63], "-")
	}
	// OAF kebab 校验要求 ^[a-z] 开头：中文名剥离后仅剩数字（如 "部署-1792" → "1792"）
	// 会整包校验失败（部署实测）——数字开头补 agent- 前缀
	if len(converted) > 0 && converted[0] >= '0' && converted[0] <= '9' {
		converted = "agent-" + converted
	}
	return converted
}

// nextVersion 语义化版本递增（patch+1，>999 进位 minor；编辑链路 copy-on-write 用）。
func nextVersion(v string) string {
	var a, b, c int
	if _, err := fmt.Sscanf(v, "%d.%d.%d", &a, &b, &c); err != nil {
		return "1.0.1"
	}
	c++
	if c > 999 {
		c = 0
		b++
		if b > 999 {
			b = 0
			a++
		}
	}
	return fmt.Sprintf("%d.%d.%d", a, b, c)
}

// ---- frontmatter 生成（与 agent-framework OafConfigLoader 契约对齐）----

type fmModel struct {
	Provider string `yaml:"provider" json:"provider"`
	ModelID  string `yaml:"modelId" json:"modelId"`
}

type fmSkill struct {
	Name     string `yaml:"name" json:"name"`
	Source   string `yaml:"source" json:"source"`
	Version  string `yaml:"version" json:"version"`
	Required bool   `yaml:"required,omitempty" json:"required,omitempty"`
}

type fmSubAgent struct {
	Vendor      string   `yaml:"vendor,omitempty" json:"vendor,omitempty"`
	Agent       string   `yaml:"agent" json:"agent"`
	Version     string   `yaml:"version,omitempty" json:"version,omitempty"`
	Role        string   `yaml:"role,omitempty" json:"role,omitempty"`
	Delegations []string `yaml:"delegations,omitempty" json:"delegations,omitempty"`
	Required    bool     `yaml:"required,omitempty" json:"required,omitempty"`
	Endpoint    string   `yaml:"endpoint,omitempty" json:"endpoint,omitempty"` // 远程形态
}

type fmMCPServer struct {
	Vendor    string `yaml:"vendor" json:"vendor"`
	Server    string `yaml:"server" json:"server"`
	Version   string `yaml:"version" json:"version"`
	ConfigDir string `yaml:"configDir" json:"configDir"`
	Required  bool   `yaml:"required,omitempty" json:"required,omitempty"`
}

type fmRoot struct {
	Name        string        `yaml:"name"`
	VendorKey   string        `yaml:"vendorKey"`
	AgentKey    string        `yaml:"agentKey"`
	Version     string        `yaml:"version"`
	Slug        string        `yaml:"slug"`
	Description string        `yaml:"description"`
	Author      string        `yaml:"author"`
	License     string        `yaml:"license"`
	Model       *fmModel      `yaml:"model,omitempty"`
	Skills      []fmSkill     `yaml:"skills,omitempty"`
	Agents      []fmSubAgent  `yaml:"agents,omitempty"`
	MCPServers  []fmMCPServer `yaml:"mcpServers,omitempty"`
	// Config 仅承载沙箱声明（温度等运行参数经包编辑器维护，创建表单不管）
	Config *fmConfig `yaml:"config,omitempty"`
}

// fmConfig frontmatter config 段（对齐 OAF 规范 config.sandbox.enabled）。
type fmConfig struct {
	Sandbox *fmSandbox `yaml:"sandbox,omitempty" json:"sandbox,omitempty"`
}

type fmSandbox struct {
	Enabled bool `yaml:"enabled" json:"enabled"`
}

// buildAgentsMD 生成 AGENTS.md（frontmatter + 提示词正文，所见即所得不改写）。
func buildAgentsMD(fm fmRoot, prompt string) (string, error) {
	fm.VendorKey = platformVendorKey
	fm.Slug = fm.VendorKey + "/" + fm.AgentKey
	if fm.Author == "" {
		fm.Author = "@console"
	}
	if fm.License == "" {
		fm.License = "MIT"
	}
	head, err := yaml.Marshal(fm)
	if err != nil {
		return "", err
	}
	var b strings.Builder
	b.WriteString("---\n")
	b.Write(head)
	b.WriteString("---\n\n")
	b.WriteString(strings.TrimRight(prompt, "\n"))
	b.WriteString("\n")
	return b.String(), nil
}

// mcpConfigYAML 连接器行 → mcp-configs/<name>/config.yaml（M6 §2.3 字段契约）。
// mode=all 且未声明工具 → 不写 tools 段（运行时按未声明自动放行）。
// authType=bearer 时输出 auth.token 占位符：真实 token 走服务 Secret env
// （buildPublishEnv 注入 MCP_TOKEN_<NAME>），运行时 McpToolRegistrar 对 ${ENV}
// 占位符解析后带 Authorization: Bearer 连接（不落包明文，issue #139）。
func mcpConfigYAML(name, transport, endpoint string, timeoutSec int, toolScope, permissions, directReturn, authType string) string {
	if timeoutSec <= 0 {
		timeoutSec = 120
	}
	type block struct {
		Server     string `yaml:"server"`
		Vendor     string `yaml:"vendor"`
		Version    string `yaml:"version"`
		Connection struct {
			Type    string `yaml:"type"`
			URL     string `yaml:"url"`
			Timeout int    `yaml:"timeout"`
		} `yaml:"connection"`
		Auth *struct {
			Token string `yaml:"token"`
		} `yaml:"auth,omitempty"`
		Permissions struct {
			Tools map[string]string `yaml:"tools,omitempty"`
		} `yaml:"permissions,omitempty"`
		DirectReturn *struct {
			Tools []string `yaml:"tools"`
		} `yaml:"direct_return,omitempty"`
	}
	var b block
	b.Server = name
	b.Vendor = platformVendorKey
	b.Version = "1.0.0"
	b.Connection.Type = transport
	if b.Connection.Type == "" {
		b.Connection.Type = "streamable_http"
	}
	// OAF 运行时传输枚举为 streamableHttp（camel），连接器表单语义 streamable_http 同义转换
	if b.Connection.Type == "streamable_http" {
		b.Connection.Type = "streamableHttp"
	}
	b.Connection.URL = endpoint
	b.Connection.Timeout = timeoutSec
	if authType == "bearer" {
		b.Auth = &struct {
			Token string `yaml:"token"`
		}{Token: "${MCP_TOKEN_" + sanitizeEnvKey(name) + "}"}
	}
	var perm struct {
		Tools map[string]string `json:"tools"`
	}
	_ = yamlOrJSONUnmarshal(permissions, &perm)
	if len(perm.Tools) > 0 {
		b.Permissions.Tools = perm.Tools
	}
	var direct struct {
		Tools []string `json:"tools"`
	}
	_ = yamlOrJSONUnmarshal(directReturn, &direct)
	if len(direct.Tools) > 0 {
		b.DirectReturn = &struct {
			Tools []string `yaml:"tools"`
		}{Tools: direct.Tools}
	}
	var scope struct {
		Mode  string   `json:"mode"`
		Tools []string `json:"tools"`
	}
	_ = yamlOrJSONUnmarshal(toolScope, &scope)
	_ = scope // subset 模式由前端选项控制勾选范围，注入仍按 permissions 展开（M6 §2.3 降级口径）
	out, err := yaml.Marshal(b)
	if err != nil {
		return ""
	}
	return string(out)
}

func yamlOrJSONUnmarshal(raw string, v interface{}) error {
	if raw == "" {
		return nil
	}
	if err := yaml.Unmarshal([]byte(raw), v); err == nil {
		return nil
	}
	return jsonUnmarshalStrict(raw, v)
}

// builtinPlatformMCPConfig 内置 platform 连接器 config.yaml（release-agent 同款格式，
// endpoint 指向集群内 backend /mcp）。
func builtinPlatformMCPConfig() string {
	return `server: platform-publisher
vendor: agentmanager
version: "1.0.0"

connection:
  type: streamableHttp
  url: http://oaf-platform-backend.agent-platform.svc.cluster.local:8080/mcp
  timeout: 300

permissions:
  tools:
    list_images: allow
    list_packages: allow
    get_package_detail: allow
    list_services: allow
    get_service_status: allow
    check_oaf_package: allow
    create_oaf_zip: allow
    upload_package: allow
    register_service: allow
    publish_service: ask
    update_service_env: ask
    republish_service: ask
    unpublish_service: ask
    delete_service: ask
`
}

// BuiltinPlatformDecl 内置 platform 连接器的声明事实（server 名 + 工具三态策略）。
// builtinPlatformMCPConfig 模板是唯一真相源，此处为唯一派生入口（缓存一次解析）；
// 解析失败 fail-soft 返零值——消费方仅做只读展示。
type BuiltinPlatformDecl struct {
	Server string            `json:"server"`
	Tools  map[string]string `json:"tools"`
}

var builtinPlatformDeclOnce = sync.OnceValue(func() BuiltinPlatformDecl {
	var cfg struct {
		Server      string `yaml:"server"`
		Permissions struct {
			Tools map[string]string `yaml:"tools"`
		} `yaml:"permissions"`
	}
	if err := yaml.Unmarshal([]byte(builtinPlatformMCPConfig()), &cfg); err != nil {
		log.Printf("builtin platform mcp config parse failed: %v", err)
		return BuiltinPlatformDecl{}
	}
	if cfg.Permissions.Tools == nil {
		cfg.Permissions.Tools = map[string]string{}
	}
	return BuiltinPlatformDecl{Server: cfg.Server, Tools: cfg.Permissions.Tools}
})

func GetBuiltinPlatformDecl() BuiltinPlatformDecl { return builtinPlatformDeclOnce() }

// buildAgentFiles 表单 → 包文件集。
// base 非空时（编辑链路）以基础包文件为底（copy-on-write 沿用 SOUL.md 等补充文件），
// AGENTS.md / mcp-configs/ 按表单重新生成；skills 按勾选重建。
func (c *Core) buildAgentFiles(workspaceID uint, fm fmRoot, form *AgentForm, base map[string][]byte) (map[string][]byte, error) {
	agentsMD, err := buildAgentsMD(fm, form.Prompt)
	if err != nil {
		return nil, err
	}
	files := map[string][]byte{}
	for k, v := range base {
		files[k] = v
	}
	files["AGENTS.md"] = []byte(agentsMD)

	// skills：按勾选来源复制目录进生成包（copy-on-write 自包含）；
	// source=skill 从技能版本 PVC 目录复制（Skill 中心，2026-10-19）；source=package（历史）
	// 从被引用包复制；source=l4 不进包（运行时注入，frontmatter 不写）。
	// 清掉 base 里旧的 skills 目录（按新勾选重建）
	for p := range files {
		if strings.HasPrefix(p, "skills/") {
			delete(files, p)
		}
	}
	copiedSkill := map[string]bool{} // 同名技能只复制首个勾选的源目录（issue #173）
	for _, s := range form.Skills {
		if s.Source == "l4" || s.Name == "" {
			continue
		}
		if copiedSkill[s.Name] {
			continue // 同名技能后勾选的源不再覆盖（与 frontmatter 去重同口径）
		}
		var copied map[string][]byte
		switch s.Source {
		case "skill":
			src, err := c.copySkillAssetDir(workspaceID, s.SkillID, s.Version, s.Name)
			if err != nil {
				return nil, err
			}
			copied = src
		case "package":
			if s.PackageID == 0 {
				continue
			}
			srcPkg, err := c.Packages.Get(s.PackageID)
			if err != nil || (srcPkg.WorkspaceID != 0 && srcPkg.WorkspaceID != workspaceID) {
				return nil, fmt.Errorf("%w: skill source package %d not found", ErrInvalidForm, s.PackageID)
			}
			src, err := c.copySkillDir(srcPkg, s.Name)
			if err != nil {
				return nil, err
			}
			copied = src
		default:
			continue
		}
		copiedSkill[s.Name] = true
		for p, content := range copied {
			files[p] = content
		}
	}

	// mcp-configs：连接器行生成（bearer token 不落包，走发布 env → 服务 Secret）
	for p := range files {
		if strings.HasPrefix(p, "mcp-configs/") {
			delete(files, p)
		}
	}
	for _, ref := range form.McpServers {
		if ref.Builtin != builtinPlatformMCPServer && ref.ConnectorID == 0 {
			ref.Builtin = builtinPlatformMCPServer // 无 connectorId 视为内置（前端兼容）
		}
		if ref.Builtin == builtinPlatformMCPServer {
			files["mcp-configs/"+builtinPlatformMCPServer+"/config.yaml"] = []byte(builtinPlatformMCPConfig())
			continue
		}
		conn, err := c.GetMcpConnectorInWorkspace(workspaceID, ref.ConnectorID)
		if err != nil {
			return nil, fmt.Errorf("%w: mcp connector %d not found", ErrInvalidForm, ref.ConnectorID)
		}
		files["mcp-configs/"+conn.Name+"/config.yaml"] =
			[]byte(mcpConfigYAML(conn.Name, conn.Transport, conn.Endpoint, conn.TimeoutSec, conn.ToolScope, conn.Permissions, conn.DirectReturn, conn.AuthType))
	}
	return files, nil
}

// copySkillDir 从源包复制 skills/<name>/ 目录（Tree 递归 + ReadFile）。
func (c *Core) copySkillDir(src *store.OafPackage, name string) (map[string][]byte, error) {
	prefix := "skills/" + name + "/"
	tree, err := c.Packages.Tree(src)
	if err != nil {
		return nil, err
	}
	out := map[string][]byte{}
	var walk func(ents []store.FileEntry) error
	walk = func(ents []store.FileEntry) error {
		for _, e := range ents {
			if e.IsDir {
				if err := walk(e.Children); err != nil {
					return err
				}
				continue
			}
			if !strings.HasPrefix(e.Path, prefix) {
				continue
			}
			data, err := c.Packages.ReadFile(src, e.Path)
			if err != nil {
				return err
			}
			out[e.Path] = data
		}
		return nil
	}
	if err := walk(tree); err != nil {
		return nil, err
	}
	if len(out) == 0 {
		// 宽松：声明了但源包无目录 → 只写 frontmatter（warnings 管线会在包校验时提示）
		return out, nil
	}
	return out, nil
}

// deriveFrontmatter 表单 → frontmatter（决议 5 派生规则；编辑链路 name 允许改显示名）。
func (c *Core) deriveFrontmatter(workspaceID uint, form *AgentForm, agentKey, version string) fmRoot {
	fm := fmRoot{
		Name: form.Name, AgentKey: agentKey, Version: version,
		Description: form.Description,
	}
	if len(form.ModelConnections) > 0 {
		// model 段仅写默认连接 modelId（展示语义，key 永不落包，M3 §2.3）
		for i, ref := range form.ModelConnections {
			if ref.IsDefault || i == 0 {
				if conn, err := c.GetModelConnection(ref.ConnectionID); err == nil {
					fm.Model = &fmModel{Provider: conn.Provider, ModelID: conn.ModelID}
				}
				break
			}
		}
	}
	seenSkill := map[string]bool{}
	for _, s := range form.Skills {
		if s.Source == "l4" || s.Name == "" {
			continue
		}
		// 同名技能去重（issue #173）：同名只保留首个勾选——frontmatter skills 声明
		// 按名称解析，重复声明会静默覆盖（skills/ 目录后写覆盖先写），用户无法预期
		if seenSkill[s.Name] {
			continue
		}
		seenSkill[s.Name] = true
		v := s.Version
		if v == "" {
			if s.Source == "skill" && s.SkillID > 0 {
				// 技能资产引用未锁版本：frontmatter 记最新发布版（与复制目录取同版，快照一致）
				var latest store.SkillVersion
				if err := c.DB.Where("skill_id = ? AND status = ?", s.SkillID, SkillVerPublished).
					Order("id DESC").First(&latest).Error; err == nil {
					v = latest.Version
				}
			}
			if v == "" {
				v = "1.0.0"
			}
		}
		fm.Skills = append(fm.Skills, fmSkill{Name: s.Name, Source: "local", Version: v})
	}
	for _, sa := range form.SubAgents {
		if sa.Agent == "" {
			continue
		}
		fm.Agents = append(fm.Agents, fmSubAgent{
			Vendor: platformVendorKey, Agent: sa.Agent, Version: "1.0.0",
			Role: sa.Role, Delegations: sa.Delegations, Endpoint: sa.Endpoint,
		})
	}
	for _, ref := range form.McpServers {
		if ref.Builtin == builtinPlatformMCPServer {
			fm.MCPServers = append(fm.MCPServers, fmMCPServer{
				Vendor: platformVendorKey, Server: builtinPlatformMCPServer,
				Version: "1.0.0", ConfigDir: "mcp-configs/" + builtinPlatformMCPServer,
			})
			continue
		}
		if ref.ConnectorID == 0 {
			continue
		}
		if conn, err := c.GetMcpConnectorInWorkspace(workspaceID, ref.ConnectorID); err == nil {
			fm.MCPServers = append(fm.MCPServers, fmMCPServer{
				Vendor: platformVendorKey, Server: conn.Name,
				Version: "1.0.0", ConfigDir: "mcp-configs/" + conn.Name,
			})
		}
	}
	// 沙箱声明：仅显式提交（sandbox != nil 且 enabled != nil）时写入
	// config.sandbox.enabled——包声明只在 env 未显式设置时生效（SandboxRuntime 三层裁决）
	if form.Sandbox != nil && form.Sandbox.Enabled != nil {
		fm.Config = &fmConfig{Sandbox: &fmSandbox{Enabled: *form.Sandbox.Enabled}}
	}
	return fm
}

// validateModelConnections 勾选连接校验（M3 §2.5）：至少一条、全部 verified、
// isDefault 恰好一个（缺省取首个）。返回（默认连接, 全部勾选连接）。
func (c *Core) validateModelConnections(workspaceID uint, refs []ModelConnRef) (*store.ModelConnection, []*store.ModelConnection, error) {
	if len(refs) == 0 {
		return nil, nil, fmt.Errorf("%w: modelConnections is required", ErrInvalidForm)
	}
	conns := make([]*store.ModelConnection, 0, len(refs))
	for _, ref := range refs {
		conn, err := c.GetModelConnectionInWorkspace(workspaceID, ref.ConnectionID)
		if err != nil {
			return nil, nil, fmt.Errorf("%w: model connection %d not found", ErrInvalidForm, ref.ConnectionID)
		}
		if conn.Status != "verified" {
			return nil, nil, fmt.Errorf("%w: model connection %q is not verified", ErrInvalidForm, conn.Name)
		}
		conns = append(conns, conn)
	}
	def := conns[0]
	marked := 0
	for i, ref := range refs {
		if ref.IsDefault {
			def = conns[i]
			marked++
		}
	}
	if marked > 1 {
		return nil, nil, fmt.Errorf("%w: only one default model connection allowed", ErrInvalidForm)
	}
	return def, conns, nil
}

// buildPublishEnv 创建态发布 env（CreateAgent/CreateAgentImport）：平台默认配置全量预填
// + 表单管辖键覆盖（M3 §2.5）。编辑链路不走此函数——UpdateAgent 用 buildFormEnv +
// platformDefaultEnv 补位语义保用户显式值优先（issue #478）。
func (c *Core) buildPublishEnv(workspaceID uint, def *store.ModelConnection, form *AgentForm) (map[string]string, []string, error) {
	formEnv, secretKeys, err := c.buildFormEnv(workspaceID, def, form)
	if err != nil {
		return nil, nil, err
	}
	env := c.platformDefaultEnv(form)
	for k, v := range formEnv {
		env[k] = v
	}
	return env, secretKeys, nil
}

// platformDefaultEnv 平台默认配置预填（与发布向导「已预填平台默认配置」同语义，R3）：
// checkpoint/redis 等运行必需 env 自动带入。sandbox 分组键（SANDBOX_* / OPENSANDBOX_*）
// 只作用于开启沙箱的 Agent（issue #402/#489）：关闭/未声明时整组不预填——否则管理面
// 地址与 OPENSANDBOX_API_KEY 凭据落 CM/Secret/Pod，违背最小权限，且与 m10 B3
// 「关闭时无 SANDBOX_*」契约矛盾；开启时平台默认补空语义保留（表单值优先）。
// 编辑链路仅作缺省补位（UpdateAgent，issue #478：用户显式值优先，平台默认只填既有
// env 尚不存在的键）。
func (c *Core) platformDefaultEnv(form *AgentForm) map[string]string {
	env := map[string]string{}
	sandboxOn := form.Sandbox.sandboxOn()
	sandboxGroup := platformconfig.GroupKeys("sandbox")
	platformOnly := platformconfig.PlatformOnlyKeys()
	if defaults, err := c.GetPlatformDefaults(); err == nil {
		for k, v := range defaults {
			if v == "" {
				continue
			}
			if platformOnly[k] || platformOnlyTemplateKeys[k] {
				continue
			}
			if !sandboxOn && sandboxGroup[k] {
				continue
			}
			env[k] = v
		}
	}
	return env
}

// buildFormEnv 表单显式管辖键：默认连接 → LLM_* env + SecretKeys（M3 §2.5）；
// bearer 连接器 token → MCP_TOKEN_<NAME>；集成认证头 → AGENT_REMOTE_HEADERS_JSON；
// 沙箱表单资源项；记忆供给键。UpdateAgent 仅以这些键覆盖既有服务 env。
func (c *Core) buildFormEnv(workspaceID uint, def *store.ModelConnection, form *AgentForm) (map[string]string, []string, error) {
	env := map[string]string{}
	var secretKeys []string
	if def != nil {
		env["LLM_BASE_URL"] = def.BaseURL
		env["LLM_MODEL"] = def.ModelID
		// 旧键同步覆盖：agent-framework 系统默认模型读 LLM_MODEL_ID（部署实测：平台
		// defaults 里的旧 LLM_MODEL_ID 不覆盖会让系统模型与勾选连接不一致，对话 400）
		env["LLM_MODEL_ID"] = def.ModelID
		env["LLM_STRUCTURED_OUTPUT_MODE"] = store.NormalizeStructuredOutputMode(def.StructuredOutputMode)
		if def.APIKey != "" {
			env["LLM_API_KEY"] = def.APIKey
			secretKeys = append(secretKeys, "LLM_API_KEY")
		}
	}
	for _, ref := range form.McpServers {
		if ref.Builtin != "" || ref.ConnectorID == 0 {
			continue
		}
		conn, err := c.GetMcpConnectorInWorkspace(workspaceID, ref.ConnectorID)
		if err != nil {
			return nil, nil, fmt.Errorf("%w: mcp connector %d not found", ErrInvalidForm, ref.ConnectorID)
		}
		if conn.AuthType != "bearer" || conn.AuthToken == "" {
			continue
		}
		key := "MCP_TOKEN_" + sanitizeEnvKey(conn.Name)
		env[key] = conn.AuthToken
		secretKeys = append(secretKeys, key)
	}
	// 集成凭证：勾选的远程 SubAgent 对应集成关系的认证头键（M7 §2.3）；值不落表不落包
	if len(form.SubAgents) > 0 {
		integrations, err := c.ListIntegrations(workspaceID)
		if err == nil {
			headers := map[string]string{}
			for _, sa := range form.SubAgents {
				for _, it := range integrations.Relations {
					if it.EndpointURL == sa.Endpoint && it.AuthHeaderKey != "" {
						// 占位值：真实凭证由创建页「集成凭证」输入框提供（AgentForm.RemoteAuthValue）
						if v := form.remoteAuthFor(sa.Endpoint); v != "" {
							headers[it.AuthHeaderKey] = v
						}
					}
				}
			}
			if len(headers) > 0 {
				b, _ := jsonMarshal(headers)
				env["AGENT_REMOTE_HEADERS_JSON"] = string(b)
				secretKeys = append(secretKeys, "AGENT_REMOTE_HEADERS_JSON")
			}
		}
	}
	// 沙箱资源项（demo §5）：显式填写的 SANDBOX_* 覆盖平台默认值预填；
	// 全空/未提交不注入（运行时默认镜像与资源上限）。开关键不在此注入——
	// env 显式设置会永久压过包声明（platformconfig 模板排除 SANDBOX_ENABLED 同因）
	if form.Sandbox != nil && (form.Sandbox.Enabled == nil || *form.Sandbox.Enabled) {
		s := form.Sandbox
		s.normalized()
		if s.Image != "" {
			env["SANDBOX_IMAGE"] = s.Image
		}
		if s.TimeoutMin > 0 {
			env["SANDBOX_TIMEOUT_MINUTES"] = strconv.Itoa(s.TimeoutMin)
		}
		if s.MemoryMB > 0 {
			env["SANDBOX_MEMORY_MB"] = strconv.Itoa(s.MemoryMB)
		}
		if s.CPUCount > 0 {
			env["SANDBOX_CPU_COUNT"] = strconv.Itoa(s.CPUCount)
		}
	}
	// 记忆供给配置（表单管键）：provider 三态 + OVK 开关注入
	if memEnv, _ := form.Memory.memoryEnv(); len(memEnv) > 0 {
		for k, v := range memEnv {
			env[k] = v
		}
	}
	return env, secretKeys, nil
}

// env 键只允许 [A-Z0-9_]：连接器名的连字符必须转下划线
// （agentKeyInvalidRe 允许 '-'，直接复用会产出非法键 "MCP_TOKEN_BEARER-MCP-x"——e2e 实测）
var envKeySanitizeRe = regexp.MustCompile(`[^a-z0-9]+`)

func sanitizeEnvKey(name string) string {
	out := envKeySanitizeRe.ReplaceAllString(strings.ToLower(name), "_")
	return strings.ToUpper(strings.Trim(out, "_"))
}

// remoteAuthFor 集成凭证取值（AgentForm.RemoteAuth 为 endpoint→value 映射）。
func (f *AgentForm) remoteAuthFor(endpoint string) string {
	if f.RemoteAuth == nil {
		return ""
	}
	return f.RemoteAuth[endpoint]
}

// CreateAgent 创建并发布（M3 §2.2）：生成包 v1 → core.Publish → 下发登记 pending。
// 失败语义（issue #149/#150/#151）：表单校验前置（400 而非发布后的 502）；
// 包登记成功后的任何失败回删刚生成的包（不留孤儿数据）。
func (c *Core) CreateAgent(workspaceID, userID uint, form *AgentForm) (*store.ServiceEntity, *store.OafPackage, error) {
	if form.Mode == "" {
		form.Mode = "harness"
	}
	if strings.TrimSpace(form.Name) == "" {
		return nil, nil, fmt.Errorf("%w: name is required", ErrInvalidForm)
	}
	// 展示名按 services.display_name 列容量校验（128），中文等非 slug 字符不受
	// agentKey 59 字符预算约束（slugify 后兜底 md5 名）
	if utf8.RuneCountInString(strings.TrimSpace(form.Name)) > 128 {
		return nil, nil, fmt.Errorf("%w: name too long (max 128)", ErrInvalidForm)
	}
	if strings.TrimSpace(form.Description) == "" {
		// OAF 契约必填字段前置校验（issue #150：留空曾经发布链路报 502）
		return nil, nil, fmt.Errorf("%w: description is required", ErrInvalidForm)
	}
	if strings.TrimSpace(form.Prompt) == "" {
		return nil, nil, fmt.Errorf("%w: prompt is required", ErrInvalidForm)
	}
	if form.Replicas < 1 {
		form.Replicas = 1
	}
	// 自动建池容量前置校验（显式开启沙箱时）：非法容量 400，不产生包/服务
	poolOn := form.Sandbox.sandboxOn()
	var poolCap *SandboxCapacitySpec
	if poolOn {
		cap, err := form.Sandbox.poolCapacity()
		if err != nil {
			return nil, nil, err
		}
		poolCap = &cap
	}
	def, conns, err := c.validateModelConnections(workspaceID, form.ModelConnections)
	if err != nil {
		return nil, nil, err
	}
	// agentKey 派生（决议 5）：与 k8s short 名同源 slugify；k8s 名 = "oaf-" + agentKey，
	// 且还要派生 "{name}-svc"/"{name}-env-secret" 等子对象名（同为 DNS-1123 ≤63）→
	// agentKey ≤48（issue #149 复测残留：超长名先落库再被 K8s API 拒绝，残留记录）
	agentKey := SlugifyAgentKey(form.Name)
	if len(agentKey) > 48 {
		return nil, nil, fmt.Errorf("%w: name too long (max 48 characters after slugify)", ErrInvalidForm)
	}
	var cnt int64
	if err := c.DB.Model(&store.OafPackage{}).Where("slug = ? AND workspace_id = ?",
		platformVendorKey+"/"+agentKey, workspaceID).Count(&cnt).Error; err != nil {
		return nil, nil, err
	}
	if cnt > 0 {
		return nil, nil, fmt.Errorf("%w: duplicate_name (package slug exists in workspace)", ErrConflict)
	}
	fm := c.deriveFrontmatter(workspaceID, form, agentKey, "1.0.0")
	files, err := c.buildAgentFiles(workspaceID, fm, form, nil)
	if err != nil {
		return nil, nil, err
	}
	pkg, err := c.Packages.RegisterGenerated(workspaceID, files)
	if err != nil {
		return nil, nil, err
	}
	// 发布失败回删刚生成的包（DB 行 + PVC 文件；删除失败仅告警——孤儿包可手工清理）
	cleanupPkg := func() {
		if delErr := c.Packages.Delete(pkg.ID); delErr != nil {
			log.Printf("[agentgen] cleanup package %d after failed publish: %v", pkg.ID, delErr)
		}
	}
	env, secretKeys, err := c.buildPublishEnv(workspaceID, def, form)
	if err != nil {
		cleanupPkg()
		return nil, nil, err
	}
	image := form.Image
	if image == "" {
		image = c.Cfg.DefaultImage
	}
	svc, err := c.Publish(PublishRequest{
		PackageID: pkg.ID, Name: form.Name, Image: image,
		Env: env, SecretKeys: secretKeys,
		Replicas: int32(form.Replicas), Spec: form.Spec,
		PublicEndpoint: form.PublicEndpoint,
		WorkspaceID:    workspaceID, CreatedBy: userID,
		K8sNameBase:          agentKey, // 决议 5：k8s 名与 agentKey 同源（中文名 sanitize 后为兜底名）
		ProvisionSandboxPool: poolOn, SandboxPoolCapacity: poolCap,
	})
	if err != nil {
		cleanupPkg()
		return nil, nil, err
	}
	// 下发登记：全部勾选连接 pending，def 行 is_default 置 true（running 后 OnServiceRunning 回调逐条 deliver）
	if err := c.registerDeliveries(def, conns, svc.ID); err != nil {
		return svc, pkg, nil // 下发登记失败不阻断创建（usage 页可手动触发）
	}
	return svc, pkg, nil
}

// CreateAgentImport 导入模式（M3 §2.6）：公共包 copy-on-write 派生本空间副本（或
// 直接引用本空间已上传包）→ 复用 Publish 发布。form.Name 缺省取包名。
// env 与 harness 模式同语义（issue #161：曾不经 buildPublishEnv，包不带 DB/LLM env
// 时 Pod 用镜像内置账号连库 Access denied CrashLoopBackOff）：平台默认配置恒合并；
// 模型连接可选——勾选则校验并注入 LLM_*（不勾 = 包自带 env 的导入场景）。
func (c *Core) CreateAgentImport(workspaceID, userID uint, form *AgentForm, packageID uint) (*store.ServiceEntity, *store.OafPackage, error) {
	base, err := c.Packages.Get(packageID)
	if err != nil {
		return nil, nil, ErrNotFound
	}
	if base.WorkspaceID != workspaceID && base.WorkspaceID != 0 {
		return nil, nil, ErrNotFound // 非公共包且非本空间 → 不可见
	}
	// 自动建池容量前置校验（显式开启沙箱时；与 harness 模式同语义）
	poolOn := form.Sandbox.sandboxOn()
	var poolCap *SandboxCapacitySpec
	if poolOn {
		cap, err := form.Sandbox.poolCapacity()
		if err != nil {
			return nil, nil, err
		}
		poolCap = &cap
	}
	var def *store.ModelConnection
	var conns []*store.ModelConnection
	if len(form.ModelConnections) > 0 {
		if def, conns, err = c.validateModelConnections(workspaceID, form.ModelConnections); err != nil {
			return nil, nil, err
		}
	}
	env, secretKeys, err := c.buildPublishEnv(workspaceID, def, form)
	if err != nil {
		return nil, nil, err
	}
	pkg := base
	if base.WorkspaceID == 0 {
		// 公共包派生副本（决议 7：导入/派生在本空间包列表内进行，不影响原包）
		files, err := c.Packages.CollectBaseFiles(base)
		if err != nil {
			return nil, nil, err
		}
		// frontmatter version 递增避免同 slug+version 重复提示；slug 保持（空间内唯一即可）
		cfg, err := parseOAFConfig(string(files["AGENTS.md"]))
		if err != nil {
			return nil, nil, err
		}
		files["AGENTS.md"] = []byte(mustRewriteVersion(files["AGENTS.md"], nextVersion(cfg.Version)))
		pkg, err = c.Packages.RegisterGeneratedFrom(workspaceID, base, files, nextVersion(cfg.Version))
		if err != nil {
			return nil, nil, err
		}
	}
	image := form.Image
	if image == "" {
		image = c.Cfg.DefaultImage
	}
	svc, err := c.Publish(PublishRequest{
		PackageID: pkg.ID, Name: orStr(form.Name, pkg.Name), Image: image,
		Env: env, SecretKeys: secretKeys,
		Replicas: int32(form.Replicas), Spec: form.Spec, PublicEndpoint: form.PublicEndpoint,
		WorkspaceID: workspaceID, CreatedBy: userID,
		ProvisionSandboxPool: poolOn, SandboxPoolCapacity: poolCap,
	})
	if err != nil {
		// 派生副本发布失败回删（不留孤儿数据，同 CreateAgent 失败语义）；
		// 本空间已上传包是用户资产，不删
		if pkg.ID != base.ID {
			if delErr := c.Packages.Delete(pkg.ID); delErr != nil {
				log.Printf("[agentgen] cleanup derived package %d after failed import publish: %v", pkg.ID, delErr)
			}
		}
		return nil, pkg, err
	}
	// 下发登记：勾选了模型连接时同 harness 模式（失败不阻断创建，usage 页可手动触发）
	if len(conns) > 0 {
		_ = c.registerDeliveries(def, conns, svc.ID)
	}
	return svc, pkg, nil
}

// mustRewriteVersion 替换 frontmatter version 行（导入派生用，正文不动；失败返回原文）。
func mustRewriteVersion(agentsMD []byte, version string) string {
	out, err := rewriteAgentsMDVersion(agentsMD, version)
	if err != nil {
		return string(agentsMD)
	}
	return out
}

// rewriteAgentsMDVersion 替换 frontmatter 的 version 行（导入派生/包编辑器自动递增用，
// 正文不动）。只扫首个 frontmatter 段（避免误伤正文中的 version: 行），值兼容
// 引号/无引号两种形态——旧实现 SplitN("---") 重组会丢开界符、且只认带引号的
// version（testAgentsMD 等无引号包会静默不替换，issue #155 排障时发现）。
func rewriteAgentsMDVersion(agentsMD []byte, version string) (string, error) {
	s := string(agentsMD)
	const open = "---\n"
	if !strings.HasPrefix(s, open) {
		return s, fmt.Errorf("invalid AGENTS.md: missing YAML frontmatter")
	}
	headEnd := strings.Index(s[len(open):], "\n---")
	if headEnd < 0 {
		return s, fmt.Errorf("invalid AGENTS.md: unterminated YAML frontmatter")
	}
	head := s[:len(open)+headEnd]
	re := regexp.MustCompile(`(?m)^version:\s*(?:"[^"]*"|'[^']*'|\S+)\s*$`)
	if !re.MatchString(head) {
		return s, fmt.Errorf("invalid AGENTS.md: version line not found")
	}
	out := re.ReplaceAllString(head, "version: "+strconv.Quote(version))
	return out + s[len(open)+headEnd:], nil
}

// EditFormView 编辑页预填体（M3 §2.7）。
type EditFormView struct {
	Name             string         `json:"name"`
	K8sName          string         `json:"k8sName"`
	Description      string         `json:"description"`
	Image            string         `json:"image"`
	ModelConnections []ModelConnRef `json:"modelConnections"`
	Prompt           string         `json:"prompt"`
	Skills           []SkillRef     `json:"skills"`
	SubAgents        []SubAgentRef  `json:"subAgents"`
	McpServers       []McpServerRef `json:"mcpServers"`
	Sandbox          *SandboxForm   `json:"sandbox,omitempty"`
	Memory           *MemoryForm    `json:"memory,omitempty"`
	Spec             string         `json:"spec"`
	Replicas         int            `json:"replicas"`
	PublicEndpoint   bool           `json:"publicEndpoint"`
	Version          string         `json:"version"`
	PackageID        uint           `json:"packageId"`
}

// EditForm 组装编辑预填：当前包 AGENTS.md 解析 + services 行 + 下发关联。
func (c *Core) EditForm(workspaceID, serviceID uint) (*EditFormView, error) {
	svc, err := c.Get(serviceID)
	if err != nil {
		return nil, ErrNotFound
	}
	if svc.WorkspaceID != workspaceID {
		return nil, ErrNotFound
	}
	pkg, err := c.Packages.Get(svc.PackageID)
	if err != nil {
		return nil, err
	}
	agentsMD, err := c.Packages.ReadFile(pkg, "AGENTS.md")
	if err != nil {
		return nil, err
	}
	cfg, err := parseOAFConfig(string(agentsMD))
	if err != nil {
		return nil, err
	}
	view := &EditFormView{
		Name: svc.DisplayName, K8sName: svc.K8sName, Description: cfg.Description,
		Image: svc.Image, Spec: svc.Spec, Replicas: svc.Replicas,
		PublicEndpoint: svc.EndpointPublic(), Version: pkg.Version, PackageID: pkg.ID,
	}
	// 记忆配置回显（表单管键）：env 显式值 → 表单显式值（未设置 = 默认态 ""，保存清显式键）
	viewEnv := map[string]string{}
	_ = json.Unmarshal([]byte(svc.EnvJSON), &viewEnv)
	view.Memory = &MemoryForm{
		Provider:         viewEnv[AgentMemoryProviderEnv],
		SessionCommit:    viewEnv[OvkSessionCommitEnv] == "true",
		KnowledgeImport:  viewEnv[OvkKnowledgeImportEnv] == "true",
		SharedSkills:     viewEnv[OvkSharedSkillsEnv] == "true",
		MCPSharedContext: viewEnv[OvkMCPSharedCtxEnv] == "true",
	}
	view.Prompt = cfg.Instructions
	// 空间技能资产按名索引（回显 source=skill；停用资产也回显——已勾选状态是事实，
	// 保存时 copySkillAssetDir 会拒绝停用资产并提示）
	var wsSkills []store.Skill
	c.DB.Where("workspace_id = ?", workspaceID).Find(&wsSkills)
	skillAssets := map[string]store.Skill{}
	for _, s := range wsSkills {
		skillAssets[s.Name] = s
	}
	for _, s := range cfg.Skills {
		// frontmatter 声明来自创建链路（进包）。Skill 中心（2026-10-19）：包内技能名命中
		// 空间技能资产 → 回显 source=skill（编辑页版本下拉可换绑）；未命中（导入/存量包
		// 自带技能）回显 source=package 保持既有形态。
		if asset, ok := skillAssets[s.Name]; ok {
			hint := s.Version
			if hint == "" {
				var latest store.SkillVersion
				if err := c.DB.Where("skill_id = ? AND status = ?", asset.ID, SkillVerPublished).
					Order("id DESC").First(&latest).Error; err == nil {
					hint = latest.Version
				}
			}
			view.Skills = append(view.Skills, SkillRef{Name: s.Name, Source: "skill", SkillID: asset.ID, Version: hint})
			continue
		}
		view.Skills = append(view.Skills, SkillRef{Name: s.Name, Source: "package", PackageID: pkg.ID, Version: s.Version})
	}
	for _, a := range cfg.Agents {
		view.SubAgents = append(view.SubAgents, SubAgentRef{
			Agent: a.Agent, Role: a.Role, Delegations: a.Delegations, Endpoint: a.Endpoint,
		})
	}
	// mcpServers → 连接器反查（按空间内名称匹配；platform 内置特殊标记）
	for _, m := range cfg.MCPServers {
		if m.Server == builtinPlatformMCPServer || m.Server == "platform-publisher" && m.ConfigDir == "mcp-configs/"+builtinPlatformMCPServer {
			view.McpServers = append(view.McpServers, McpServerRef{Builtin: builtinPlatformMCPServer})
			continue
		}
		var conn store.McpConnector
		if err := c.DB.Where("workspace_id = ? AND name = ?", workspaceID, m.Server).First(&conn).Error; err == nil {
			view.McpServers = append(view.McpServers, McpServerRef{ConnectorID: conn.ID})
		}
	}
	// 模型连接勾选恢复：delivery 行 + is_default 持久标记（issue #387——不再按 env LLM_*
	// 字符串匹配，同 modelId+baseUrl 的其他连接回显不误标默认）
	deliveries, err := c.ListServiceDeliveries(serviceID)
	if err == nil {
		for _, d := range deliveries {
			view.ModelConnections = append(view.ModelConnections,
				ModelConnRef{ConnectionID: d.ConnectionID, IsDefault: d.IsDefault})
		}
		// env 有 LLM_MODEL 但无 delivery 行（存量手配）→ 不渲染连接勾选
	}
	if view.ModelConnections == nil {
		view.ModelConnections = []ModelConnRef{}
	}
	// 沙箱回显（demo §5）：包声明 + env SANDBOX_* 反解；均未声明时 enabled=nil
	// （前端展示「未声明」，保存仍可显式提交 true/false）
	sbx := &SandboxForm{}
	if cfg.Config != nil && cfg.Config.Sandbox != nil {
		enabled := cfg.Config.Sandbox.Enabled
		sbx.Enabled = &enabled
	}
	envPlain, _, err := c.partitionServiceEnv(svc)
	if err == nil {
		if v, ok := envPlain["SANDBOX_IMAGE"]; ok {
			sbx.Image = v
		}
		if v := envInt(envPlain["SANDBOX_TIMEOUT_MINUTES"]); v > 0 {
			sbx.TimeoutMin = v
		}
		if v := envInt(envPlain["SANDBOX_MEMORY_MB"]); v > 0 {
			sbx.MemoryMB = v
		}
		if v := envInt(envPlain["SANDBOX_CPU_COUNT"]); v > 0 {
			sbx.CPUCount = v
		}
		if sbx.Enabled == nil {
			if v, ok := envPlain["SANDBOX_ENABLED"]; ok {
				// 存量服务 env 显式设置过开关：回显为表单显式值（保存将落包声明，
				// env 值保持 sticky——UpdateAgent 只覆盖表单管的键）
				enabled := v == "true"
				sbx.Enabled = &enabled
			}
		}
	}
	view.Sandbox = sbx
	return view, nil
}

// UpdateAgent 编辑保存（M3 §2.7）：生成包新版本（copy-on-write）→ republish →
// 模型连接增量登记/清理。名称锁定：k8s short 名不可变；name 仅允许改显示名。
func (c *Core) UpdateAgent(workspaceID, userID, serviceID uint, form *AgentForm) (*store.ServiceEntity, *store.OafPackage, error) {
	svc, err := c.Get(serviceID)
	if err != nil {
		return nil, nil, ErrNotFound
	}
	if svc.WorkspaceID != workspaceID {
		return nil, nil, ErrNotFound
	}
	role, err := c.userWsRole(userID, workspaceID)
	if err != nil {
		return nil, nil, err
	}
	if err := RequireWsRole(role); err != nil {
		return nil, nil, err
	}
	if strings.TrimSpace(form.Prompt) == "" {
		return nil, nil, fmt.Errorf("%w: prompt is required", ErrInvalidForm)
	}
	if form.Replicas < 1 {
		form.Replicas = svc.Replicas
	}
	def, conns, err := c.validateModelConnections(workspaceID, form.ModelConnections)
	if err != nil {
		return nil, nil, err
	}
	base, err := c.Packages.Get(svc.PackageID)
	if err != nil {
		return nil, nil, err
	}
	// copy-on-write：以源包为底重建文件集（frontmatter version 递增）
	agentKey := packageAgentKey(base)
	if agentKey == "" {
		agentKey = SlugifyAgentKey(form.Name)
	}
	fm := c.deriveFrontmatter(workspaceID, form, agentKey, nextVersion(base.Version))
	baseFiles, err := c.Packages.CollectBaseFiles(base)
	if err != nil {
		return nil, nil, err
	}
	files, err := c.buildAgentFiles(workspaceID, fm, form, baseFiles)
	if err != nil {
		return nil, nil, err
	}
	newPkg := base
	changed, err := filesChanged(baseFiles, files)
	if err != nil {
		return nil, nil, err
	}
	if changed {
		newPkg, err = c.Packages.RegisterGeneratedFrom(workspaceID, base, files, fm.Version)
		if err != nil {
			return nil, nil, err
		}
	}
	// 模型链路：默认连接 env 更新（LLM_* 全量覆盖语义）+ 勾选集增量登记
	formEnv, secretKeys, err := c.buildFormEnv(workspaceID, def, form)
	if err != nil {
		return nil, nil, err
	}
	public := form.PublicEndpoint == nil || *form.PublicEndpoint
	newPkgID := newPkg.ID
	opt := RepublishOptions{
		PackageID:            &newPkgID,
		Replicas:             intPtr(form.Replicas),
		Spec:                 &form.Spec,
		PublicEndpoint:       &public,
		ProvisionSandboxPool: form.Sandbox.sandboxOn(),
		Actor:                userID,
		EnvTransform: func(oldPlain, oldSecret map[string]string) (map[string]string, []string) {
			merged := make(map[string]string, len(oldPlain)+len(formEnv))
			for k, v := range oldPlain {
				merged[k] = v
			}
			wasSandboxOn := false
			if v, ok := merged["SANDBOX_ENABLED"]; ok && strings.TrimSpace(v) != "" {
				wasSandboxOn = strings.EqualFold(strings.TrimSpace(v), "true")
			} else if v, ok := oldSecret["SANDBOX_ENABLED"]; ok && strings.TrimSpace(v) != "" {
				wasSandboxOn = strings.EqualFold(strings.TrimSpace(v), "true")
			} else if rawMD, ok := baseFiles["AGENTS.md"]; ok {
				if oldCfg, parseErr := parseOAFConfig(string(rawMD)); parseErr == nil && oldCfg.Config != nil && oldCfg.Config.Sandbox != nil {
					wasSandboxOn = oldCfg.Config.Sandbox.Enabled
				}
			}
			if !wasSandboxOn && form.Sandbox.sandboxOn() {
				sbxKeys := platformconfig.GroupKeys("sandbox")
				for k, v := range c.platformDefaultEnv(form) {
					if !sbxKeys[k] {
						continue
					}
					_, inPlain := merged[k]
					_, inSecret := oldSecret[k]
					if !inPlain && !inSecret {
						merged[k] = v
					}
				}
			}
			for k, v := range formEnv {
				merged[k] = v
			}
			if form.Sandbox != nil && form.Sandbox.Enabled != nil {
				delete(merged, "SANDBOX_ENABLED")
				if _, inSecret := oldSecret["SANDBOX_ENABLED"]; inSecret {
					merged["SANDBOX_ENABLED"] = ""
				}
				if !*form.Sandbox.Enabled {
					for k := range platformconfig.GroupKeys("sandbox") {
						delete(merged, k)
						if _, inSecret := oldSecret[k]; inSecret {
							merged[k] = ""
						}
					}
				}
			}
			if _, clearKeys := form.Memory.memoryEnv(); len(clearKeys) > 0 {
				for _, k := range clearKeys {
					delete(merged, k)
				}
			}
			return merged, secretKeys
		},
	}
	if form.Image != "" {
		opt.Image = &form.Image // 空 = 沿用现镜像（UpdateEnv/Republish 语义）
	}
	updated, err := c.Republish(serviceID, opt)
	if err != nil {
		return nil, newPkg, err
	}
	// 显示名同步新版本 frontmatter name（k8s 名不可变）
	if form.Name != "" && form.Name != svc.DisplayName {
		if err := c.DB.Model(&store.ServiceEntity{}).Where("id = ?", serviceID).
			Update("display_name", form.Name).Error; err != nil {
			return nil, newPkg, err
		}
		updated.DisplayName = form.Name
	}
	// 勾选集增量：重建 delivery 行 + def 行 is_default 归一（被移除的连接不自动删
	// Agent 侧 model_config，保守）
	_ = c.syncDeliveries(def, conns, serviceID)
	if updated.Status == store.StatusRunning {
		go func(id uint) {
			defer func() { _ = recover() }()
			c.DeliverPendingForService(id)
		}(serviceID)
	}
	return updated, newPkg, nil
}

// filesChanged 判定新文件集相对基础包是否有实际变化（无变化则不新建版本）。
func filesChanged(base, next map[string][]byte) (bool, error) {
	if len(base) != len(next) {
		return true, nil
	}
	for p, v := range next {
		old, ok := base[p]
		if !ok || !bytes.Equal(old, v) {
			return true, nil
		}
	}
	return false, nil
}

func intPtr(v int) *int32 { x := int32(v); return &x }

// copySkillAssetDir 从技能版本 PVC 目录复制 skills/<name>/（Skill 中心 source=skill 勾选；
// 2026-10-19）。skillID+version 定位 skills/{skillID}/{version}；version 为空取最新发布版。
// 目录名与资产名一致性由创建链路保证（zip 目录名即资产名；markdown 生成同名目录）。
func (c *Core) copySkillAssetDir(workspaceID, skillID uint, version, name string) (map[string][]byte, error) {
	skill, err := c.GetSkill(skillID)
	if err != nil || skill.WorkspaceID != workspaceID {
		return nil, fmt.Errorf("%w: skill %d not found", ErrInvalidForm, skillID)
	}
	if skill.Name != name {
		return nil, fmt.Errorf("%w: skill ref name %q does not match asset %q", ErrInvalidForm, name, skill.Name)
	}
	if !skill.Enabled {
		return nil, fmt.Errorf("%w: skill %q is disabled", ErrInvalidForm, skill.Name)
	}
	if version == "" {
		var latest store.SkillVersion
		if err := c.DB.Where("skill_id = ? AND status = ?", skillID, SkillVerPublished).
			Order("id DESC").First(&latest).Error; err != nil {
			return nil, fmt.Errorf("%w: skill %q has no published version", ErrInvalidForm, skill.Name)
		}
		version = latest.Version
	}
	rel := fmt.Sprintf("skills/%d/%s", skillID, version)
	// 校验锁定版本存在且为正式版本（draft 不可被 Agent 引用——对标「正式版本才对外可用」）
	var sv store.SkillVersion
	if err := c.DB.Where("skill_id = ? AND version = ?", skillID, version).First(&sv).Error; err != nil {
		return nil, fmt.Errorf("%w: skill %q version %s not found", ErrInvalidForm, skill.Name, version)
	}
	if sv.Status != SkillVerPublished {
		return nil, fmt.Errorf("%w: skill %q version %s is %s (only published usable)", ErrInvalidForm, skill.Name, version, sv.Status)
	}
	out := map[string][]byte{}
	// Markdown 形态（StorageDir 空）：内容在 ContentJSON，直接生成 skills/<name>/SKILL.md，
	// 不走 PVC 目录（zip 形态才有解包目录——先 Tree 会对 markdown 技能误报 content missing）
	if sv.StorageDir == "" {
		var content struct {
			Content string `json:"content"`
		}
		if json.Unmarshal([]byte(sv.ContentJSON), &content) == nil && content.Content != "" {
			out["skills/"+name+"/SKILL.md"] = []byte(content.Content)
			return out, nil
		}
		return nil, fmt.Errorf("%w: skill %q version %s has no content", ErrInvalidForm, skill.Name, version)
	}
	tree, err := c.FS.Tree(rel)
	if err != nil {
		return nil, fmt.Errorf("%w: skill %q version %s content missing", ErrInvalidForm, skill.Name, version)
	}
	var walk func(ents []store.FileEntry) error
	walk = func(ents []store.FileEntry) error {
		for _, e := range ents {
			if e.IsDir {
				if err := walk(e.Children); err != nil {
					return err
				}
				continue
			}
			// zip 目录结构 = skills/<name>/…；直接以包内相对路径写入生成包
			data, err := c.FS.ReadFile(rel, e.Path)
			if err != nil {
				return err
			}
			out[e.Path] = data
		}
		return nil
	}
	if err := walk(tree); err != nil {
		return nil, err
	}
	if len(out) == 0 {
		// 宽松：版本无内容（异常运营数据）→ 只写 frontmatter（包校验 warnings 会提示）
		return out, nil
	}
	return out, nil
}
