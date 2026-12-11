// M3 包生成器与创建/编辑链路测试：命名派生 / frontmatter golden / mcp config /
// modelConnections 校验 / 创建发布集成 / 编辑 copy-on-write。
package service

import (
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"regexp"
	"strings"
	"testing"

	"agent-manager/backend/internal/oaf"
	"agent-manager/backend/internal/service/platformconfig"
	"agent-manager/backend/internal/store"
)

func TestSlugifyAgentKey(t *testing.T) {
	cases := []struct{ in, wantPrefix string }{
		{"Hello World", "hello-world"},
		{"  --Foo__Bar!!--  ", "foo-bar"},
		{"API 网关 v2", "api-v2"}, // 中文剥离、空格转连字符
		{"---", "agent-"},       // 空结果回退 agent-{hex}
		{"客服工单助手", "agent-"},    // 纯中文回退
	}
	for _, tc := range cases {
		got := SlugifyAgentKey(tc.in)
		if !strings.HasPrefix(got, tc.wantPrefix) {
			t.Errorf("SlugifyAgentKey(%q) = %q, want prefix %q", tc.in, got, tc.wantPrefix)
		}
		if !regexp.MustCompile(`^[a-z0-9]([a-z0-9-]*[a-z0-9])?$`).MatchString(got) {
			t.Errorf("not kebab: %q", got)
		}
	}
	// 回退形态带随机后缀
	if got := SlugifyAgentKey("中文"); got == "agent-" {
		t.Fatalf("fallback should carry hex suffix: %q", got)
	}
}

func TestNextVersion(t *testing.T) {
	for _, tc := range [][2]string{{"1.0.0", "1.0.1"}, {"1.0.999", "1.1.0"}, {"2.3.4", "2.3.5"}} {
		if got := nextVersion(tc[0]); got != tc[1] {
			t.Errorf("nextVersion(%s)=%s want %s", tc[0], got, tc[1])
		}
	}
}

// seedVerifiedConn 造一条已验证模型连接。
func seedVerifiedConn(t *testing.T, c *Core, wsID uint, name, modelID, baseURL string) *store.ModelConnection {
	t.Helper()
	view, err := c.CreateModelConnection(wsID, CreateModelConnInput{
		Name: name, ModelID: modelID, BaseURL: baseURL, APIKey: "sk-test", Provider: "openai"})
	if err != nil {
		t.Fatalf("seed conn: %v", err)
	}
	if err := c.DB.Model(&store.ModelConnection{}).Where("id = ?", view.ID).
		Update("status", "verified").Error; err != nil {
		t.Fatal(err)
	}
	return &store.ModelConnection{ID: view.ID, WorkspaceID: wsID, Name: name,
		Provider: "openai", ModelID: modelID, BaseURL: baseURL, APIKey: "sk-test",
		Status: "verified", Temperature: 0.3, MaxTokens: 16384, TimeoutSec: 120}
}

func goldenForm() *AgentForm {
	pub := true
	return &AgentForm{
		Mode: "harness", Name: "demo-agent", Description: "demo desc",
		ModelConnections: []ModelConnRef{{ConnectionID: 1, IsDefault: true}},
		Prompt:           "你是测试助手。",
		Skills:           []SkillRef{{Name: "extra-skill", Source: "package", PackageID: 1}},
		SubAgents:        []SubAgentRef{{Agent: "sub-1", Role: "分类", Delegations: []string{"任务分类"}, Endpoint: "http://sub-1-svc:8100"}},
		McpServers:       []McpServerRef{{Builtin: "platform"}},
		Spec:             "medium", Replicas: 2, PublicEndpoint: &pub,
	}
}

// TestAgentGenFrontmatterGolden frontmatter 快照：identity/model/skills/agents/mcpServers 段
// 与决议 5 + agent-framework 契约一致（agents 键 + endpoint 字段）。
func TestAgentGenFrontmatterGolden(t *testing.T) {
	c, _, done := newTestCore(t)
	defer done()
	ws := seedWs(t, c, "ws-77770007", "生成空间")
	pkg := uploadTestPkg(t, c, "") // skills 源包（extra-skill 目录不存在 → 宽松 warning）
	conn := seedVerifiedConn(t, c, ws.ID, "qwen-plus", "qwen-plus", "https://llm.example/v1")
	form := goldenForm()
	form.ModelConnections[0].ConnectionID = conn.ID
	form.Skills[0].PackageID = pkg.ID

	fm := c.deriveFrontmatter(1, form, "demo-agent", "1.0.0")
	if fm.Name != "demo-agent" || fm.AgentKey != "demo-agent" || fm.Version != "1.0.0" {
		t.Fatalf("identity: %+v", fm)
	}
	if fm.Model == nil || fm.Model.ModelID != "qwen-plus" {
		t.Fatalf("model section: %+v", fm.Model)
	}
	if len(fm.Skills) != 1 || fm.Skills[0].Name != "extra-skill" || fm.Skills[0].Source != "local" {
		t.Fatalf("skills: %+v", fm.Skills)
	}
	if len(fm.Agents) != 1 || fm.Agents[0].Endpoint != "http://sub-1-svc:8100" || fm.Agents[0].Agent != "sub-1" {
		t.Fatalf("agents (runtime contract key=agents + endpoint): %+v", fm.Agents)
	}
	if len(fm.MCPServers) != 1 || fm.MCPServers[0].ConfigDir != "mcp-configs/platform" {
		t.Fatalf("mcpServers: %+v", fm.MCPServers)
	}
	md, err := buildAgentsMD(fm, form.Prompt)
	if err != nil {
		t.Fatal(err)
	}
	// 生成包必须能通过 OAF 解析与校验（与上传包同管线）
	cfg, err := oaf.ParseOAF(md)
	if err != nil {
		t.Fatalf("parse generated AGENTS.md: %v\n%s", err, md)
	}
	if err := cfg.Validate(); err != nil {
		t.Fatalf("validate: %v\n%s", err, md)
	}
	if !strings.Contains(md, "endpoint: http://sub-1-svc:8100") {
		t.Fatalf("endpoint missing in frontmatter:\n%s", md)
	}
	if strings.HasSuffix(md, "\n\n\n") || !strings.Contains(md, "你是测试助手。") {
		t.Fatalf("body: %q", md)
	}
}

// TestAgentGenMcpConfigGolden config.yaml 字段契约（M6 §2.3）。
func TestAgentGenMcpConfigGolden(t *testing.T) {
	got := mcpConfigYAML("ticket-system", "streamable_http", "http://mcp.internal:9090/mcp", 90,
		`{"mode":"all"}`, `{"tools":{"ticket_query":"allow","ticket_escalate":"ask"}}`, `{}`, "none")
	for _, want := range []string{
		"server: ticket-system", "vendor: agentmanager", "type: streamableHttp",
		"url: http://mcp.internal:9090/mcp", "timeout: 90",
		"ticket_query: allow", "ticket_escalate: ask",
	} {
		if !strings.Contains(got, want) {
			t.Errorf("config.yaml missing %q:\n%s", want, got)
		}
	}
	// 无认证连接器不写 auth 段
	if strings.Contains(got, "auth:") {
		t.Fatalf("none authType should omit auth:\n%s", got)
	}
	// mode=all 未声明工具不写 tools 段
	empty := mcpConfigYAML("n", "sse", "http://x/sse", 0, `{"mode":"all"}`, `{}`, `{}`, "")
	if strings.Contains(empty, "tools:") {
		t.Fatalf("empty permissions should omit tools:\n%s", empty)
	}
	if strings.Contains(empty, "direct_return:") {
		t.Fatalf("empty directReturn should omit direct_return:\n%s", empty)
	}
	if !strings.Contains(builtinPlatformMCPConfig(), "platform-publisher") {
		t.Fatal("builtin template")
	}
}

func TestAgentGenMcpConfigDirectReturn(t *testing.T) {
	got := mcpConfigYAML("order", "streamableHttp", "http://x/mcp", 60, `{"mode":"all"}`,
		`{"tools":{"lookup_order":"allow"}}`, `{"tools":["render_confirm_card","submit_order"]}`, "none")
	for _, want := range []string{
		"direct_return:", "- render_confirm_card", "- submit_order",
		"permissions:", "lookup_order: allow",
	} {
		if !strings.Contains(got, want) {
			t.Errorf("config.yaml missing %q:\n%s", want, got)
		}
	}
	permSection := got[strings.Index(got, "permissions:"):strings.Index(got, "direct_return:")]
	if strings.Contains(permSection, "render_confirm_card") || strings.Contains(permSection, "submit_order") {
		t.Fatalf("direct_return entries must not leak into permissions.tools:\n%s", got)
	}
	onlyDirect := mcpConfigYAML("order2", "streamableHttp", "http://x/mcp", 60, `{"mode":"all"}`,
		`{}`, `{"tools":["render_confirm_card"]}`, "none")
	if strings.Contains(onlyDirect, "permissions:") {
		t.Fatalf("direct_return without permissions should omit permissions:\n%s", onlyDirect)
	}
	if strings.Contains(onlyDirect, "auth:") {
		t.Fatalf("direct_return should not affect auth omission:\n%s", onlyDirect)
	}
}

func TestCreateAgentCarriesConnectorDirectReturnIntoPackage(t *testing.T) {
	c, _, done := newTestCore(t)
	defer done()
	ws := seedWs(t, c, "ws-454c", "直返生成空间")
	owner := seedUserIn(t, c, "dr-owner", "user", ws.ID, "owner")
	conn := seedVerifiedConn(t, c, ws.ID, "qwen-plus", "qwen-plus", "https://llm.example/v1")
	mcp, err := c.CreateMcpConnector(ws.ID, CreateMcpConnectorInput{
		Name: "order", Endpoint: "http://order-mcp.internal:9090/mcp",
		Permissions:  json.RawMessage(`{"tools":{"render_confirm_card":"allow","lookup_order":"allow"}}`),
		DirectReturn: json.RawMessage(`{"tools":["render_confirm_card"]}`),
	})
	if err != nil {
		t.Fatal(err)
	}
	form := goldenForm()
	form.ModelConnections[0].ConnectionID = conn.ID
	form.Skills, form.SubAgents = nil, nil
	form.McpServers = []McpServerRef{{ConnectorID: mcp.ID}}

	svc, pkg, err := c.CreateAgent(ws.ID, owner.ID, form)
	if err != nil {
		t.Fatalf("create: %v", err)
	}
	cfg, err := c.Packages.ReadFile(pkg, "mcp-configs/order/config.yaml")
	if err != nil {
		t.Fatalf("read connector config.yaml: %v", err)
	}
	for _, want := range []string{"direct_return:", "- render_confirm_card", "render_confirm_card: allow", "lookup_order: allow"} {
		if !strings.Contains(string(cfg), want) {
			t.Fatalf("config.yaml missing %q:\n%s", want, cfg)
		}
	}
	if strings.Contains(string(cfg), "- lookup_order") {
		t.Fatalf("non-direct tool leaked into direct_return:\n%s", cfg)
	}
	agentsMD, err := c.Packages.ReadFile(pkg, "AGENTS.md")
	if err != nil {
		t.Fatalf("read agents.md: %v", err)
	}
	if !strings.Contains(string(agentsMD), "configDir: mcp-configs/order") {
		t.Fatalf("frontmatter mcpServers:\n%s", agentsMD)
	}

	if err := c.DB.Model(&store.ServiceEntity{}).Where("id = ?", svc.ID).
		Update("status", store.StatusRunning).Error; err != nil {
		t.Fatal(err)
	}
	cleared := json.RawMessage(`{}`)
	if _, err := c.UpdateMcpConnector(ws.ID, mcp.ID, PatchMcpConnectorInput{DirectReturn: &cleared}); err != nil {
		t.Fatal(err)
	}
	edit := *form
	_, pkgV2, err := c.UpdateAgent(ws.ID, owner.ID, svc.ID, &edit)
	if err != nil {
		t.Fatalf("update: %v", err)
	}
	cfgV2, err := c.Packages.ReadFile(pkgV2, "mcp-configs/order/config.yaml")
	if err != nil {
		t.Fatalf("read v2 connector config.yaml: %v", err)
	}
	if strings.Contains(string(cfgV2), "direct_return:") || strings.Contains(string(cfgV2), "- render_confirm_card") {
		t.Fatalf("cleared direct_return must leave the regenerated package:\n%s", cfgV2)
	}
	if !strings.Contains(string(cfgV2), "render_confirm_card: allow") {
		t.Fatalf("permissions must survive clearing direct_return:\n%s", cfgV2)
	}
}

// TestAgentGenMcpConfigBearerAuth bearer 连接器必须输出 auth.token 占位符（issue #139）：
// 真实 token 走服务 Secret env（MCP_TOKEN_<NAME>），包内只有运行时可解析的 ${ENV} 引用。
// TestBuiltinPlatformDecl 内置 platform 声明策略（模板唯一真相源的派生锁）：
// 只锁模板解析事实——server 名 + 14 项声明（9 allow + 5 ask）；不锁注册总数与
// 未声明集，注册清单与声明清单的漂移由 UI 双口径呈现暴露。
func TestBuiltinPlatformDecl(t *testing.T) {
	decl := GetBuiltinPlatformDecl()
	if decl.Server != "platform-publisher" {
		t.Fatalf("server: %q", decl.Server)
	}
	if len(decl.Tools) != 14 {
		t.Fatalf("declared tools = %d, want 14: %+v", len(decl.Tools), decl.Tools)
	}
	var allow, ask, deny int
	for name, act := range decl.Tools {
		switch act {
		case "allow":
			allow++
		case "ask":
			ask++
		case "deny":
			deny++
		default:
			t.Fatalf("tool %q unexpected action %q", name, act)
		}
	}
	if allow != 9 || ask != 5 || deny != 0 {
		t.Fatalf("allow=%d ask=%d deny=%d, want 9/5/0", allow, ask, deny)
	}
	if decl.Tools["list_services"] != "allow" || decl.Tools["publish_service"] != "ask" {
		t.Fatalf("declared mapping drifted: %+v", decl.Tools)
	}
}

// TestAgentGenMcpConfigBearerAuth bearer 连接器必须输出 auth.token 占位符（issue #139）：
// 真实 token 走服务 Secret env（MCP_TOKEN_<NAME>），包内只有运行时可解析的 ${ENV} 引用。
func TestAgentGenMcpConfigBearerAuth(t *testing.T) {
	got := mcpConfigYAML("mcd-mcp", "streamableHttp", "https://mcp.mcd.cn", 120,
		`{"mode":"all"}`, `{}`, `{}`, "bearer")
	if !strings.Contains(got, "token: ${MCP_TOKEN_MCD_MCP}") {
		t.Fatalf("bearer auth token placeholder missing:\n%s", got)
	}
	if strings.Contains(got, "sk-") {
		t.Fatalf("real token must never land in package:\n%s", got)
	}
	// env 键与 buildPublishEnv 注入键同源：sanitizeEnvKey（连字符转下划线）
	if got := mcpConfigYAML("my-mcp.x", "sse", "http://x/sse", 0, `{}`, `{}`, `{}`, "bearer"); !strings.Contains(got, "${MCP_TOKEN_MY_MCP_X}") {
		t.Fatalf("sanitized env key missing:\n%s", got)
	}
}

// TestCreateAgentHappyPath 创建→发布（fake k8s）→ running → 包 frontmatter/env/delivery 全链。
func TestCreateAgentHappyPath(t *testing.T) {
	c, fk, done := newTestCore(t)
	defer done()
	ws := seedWs(t, c, "ws-88880008", "创建空间")
	conn := seedVerifiedConn(t, c, ws.ID, "qwen-plus", "qwen-plus", "https://llm.example/v1")
	form := goldenForm()
	form.ModelConnections[0].ConnectionID = conn.ID
	form.Skills = nil

	_ = fk
	svc, pkg, err := c.CreateAgent(ws.ID, 1, form)
	if err != nil {
		t.Fatalf("create: %v", err)
	}
	if pkg.Version != "1.0.0" || pkg.WorkspaceID != ws.ID {
		t.Fatalf("pkg: %+v", pkg)
	}
	// frontmatter 落包（读 PVC 文件）
	agentsMD, err := c.Packages.ReadFile(pkg, "AGENTS.md")
	if err != nil {
		t.Fatalf("read agents.md: %v", err)
	}
	if !strings.Contains(string(agentsMD), "vendorKey: agentmanager") ||
		!strings.Contains(string(agentsMD), "slug: agentmanager/demo-agent") {
		t.Fatalf("frontmatter:\n%s", agentsMD)
	}
	// 默认连接 env 注入 + key 走 Secret
	env := map[string]string{}
	secret := map[string]string{}
	if err := c.DB.First(svc, svc.ID).Error; err != nil {
		t.Fatal(err)
	}
	if err := jsonUnmarshalStrict(svc.EnvJSON, &env); err != nil {
		t.Fatal(err)
	}
	if env["LLM_MODEL"] != "qwen-plus" || env["LLM_BASE_URL"] != "https://llm.example/v1" {
		t.Fatalf("LLM env: %+v", env)
	}
	if err := jsonUnmarshalStrict(svc.EnvSecretJSON, &secret); err != nil {
		t.Fatal(err)
	}
	if secret["LLM_API_KEY"] != "sk-test" {
		t.Fatalf("secret key: %+v", secret)
	}
	if _, ok := env["LLM_API_KEY"]; ok {
		t.Fatal("LLM_API_KEY must not be in plain env")
	}
	// 下发登记 pending
	deliveries, err := c.ListServiceDeliveries(svc.ID)
	if err != nil || len(deliveries) != 1 || deliveries[0].Status != "pending" {
		t.Fatalf("deliveries: %+v err=%v", deliveries, err)
	}
	// 归属
	if svc.WorkspaceID != ws.ID || svc.CreatedBy != 1 {
		t.Fatalf("ownership: %+v", svc)
	}
	_ = fk
}

// TestCreateAgentValidation 校验矩阵：空 prompt / 空连接 / 未验证连接 / 多默认 / 重名。
func TestCreateAgentValidation(t *testing.T) {
	c, _, done := newTestCore(t)
	defer done()
	ws := seedWs(t, c, "ws-99990009", "校验空间")
	conn := seedVerifiedConn(t, c, ws.ID, "c1", "m1", "http://b1/v1")
	bad := seedVerifiedConn(t, c, ws.ID, "c2", "m2", "http://b2/v1")
	if err := c.DB.Model(&store.ModelConnection{}).Where("id = ?", bad.ID).
		Update("status", "unverified").Error; err != nil {
		t.Fatal(err)
	}
	form := goldenForm()
	form.ModelConnections[0].ConnectionID = conn.ID
	form.Skills, form.SubAgents, form.McpServers = nil, nil, nil

	// 空 prompt
	f := *form
	f.Prompt = " "
	if _, _, err := c.CreateAgent(ws.ID, 1, &f); err == nil {
		t.Fatal("empty prompt should fail")
	}
	// 未验证连接
	f = *form
	f.ModelConnections = []ModelConnRef{{ConnectionID: bad.ID}}
	if _, _, err := c.CreateAgent(ws.ID, 1, &f); err == nil || !strings.Contains(err.Error(), "not verified") {
		t.Fatalf("unverified conn: %v", err)
	}
	// 多默认
	f = *form
	f.ModelConnections = []ModelConnRef{{ConnectionID: conn.ID, IsDefault: true}, {ConnectionID: conn.ID, IsDefault: true}}
	if _, _, err := c.CreateAgent(ws.ID, 1, &f); err == nil || !strings.Contains(err.Error(), "default") {
		t.Fatalf("multi default: %v", err)
	}
	// 重名（空间内 slug 冲突）
	if _, _, err := c.CreateAgent(ws.ID, 1, form); err != nil {
		t.Fatalf("first create: %v", err)
	}
	if _, _, err := c.CreateAgent(ws.ID, 1, form); err == nil || !strings.Contains(err.Error(), "duplicate") {
		t.Fatalf("duplicate: %v", err)
	}
}

// TestUpdateAgentCopyOnWrite 编辑链路：改提示词 → v1.0.1 新版本（源包保留）→ republish。
func TestUpdateAgentCopyOnWrite(t *testing.T) {
	c, _, done := newTestCore(t)
	defer done()
	ws := seedWs(t, c, "ws-aaaa1111", "编辑空间")
	owner := seedUserIn(t, c, "ed", "user", ws.ID, "owner")
	conn := seedVerifiedConn(t, c, ws.ID, "c1", "m1", "http://b1/v1")
	form := goldenForm()
	form.ModelConnections[0].ConnectionID = conn.ID
	form.Skills, form.SubAgents, form.McpServers = nil, nil, nil
	svc, pkgV1, err := c.CreateAgent(ws.ID, owner.ID, form)
	if err != nil {
		t.Fatalf("create: %v", err)
	}

	// 等待状态机推进完成再编辑（running/register_failed 皆可 republish）
	if err := c.DB.Model(&store.ServiceEntity{}).Where("id = ?", svc.ID).
		Update("status", store.StatusRunning).Error; err != nil {
		t.Fatal(err)
	}

	edit := *form
	edit.Prompt = "改写后的提示词 v2。"
	_, pkgV2, err := c.UpdateAgent(ws.ID, owner.ID, svc.ID, &edit)
	if err != nil {
		t.Fatalf("update: %v", err)
	}
	if pkgV2.Version != "1.0.1" {
		t.Fatalf("version bump: %s", pkgV2.Version)
	}
	if pkgV2.SourcePackageID != pkgV1.ID {
		t.Fatalf("copy-on-write source: %+v", pkgV2)
	}
	// 旧版本仍在（版本链两条）
	versions, err := c.ConsoleAgentVersions(ws.ID, svc.ID)
	if err != nil || len(versions) != 2 {
		t.Fatalf("versions: %v n=%d", err, len(versions))
	}
	// 显示名同步（未改 name → 不变）；改 name → displayName 跟随
	edit2 := edit
	edit2.Prompt = "v3"
	edit2.Name = "新显示名"
	updated2, pkgV3, err := c.UpdateAgent(ws.ID, owner.ID, svc.ID, &edit2)
	if err != nil {
		t.Fatalf("update2: %v", err)
	}
	if updated2.DisplayName != "新显示名" {
		t.Fatalf("display name: %q", updated2.DisplayName)
	}
	if pkgV3.Version != "1.0.2" {
		t.Fatalf("v3: %s", pkgV3.Version)
	}
	// 编辑预填回读
	view, err := c.EditForm(ws.ID, svc.ID)
	if err != nil {
		t.Fatalf("edit-form: %v", err)
	}
	if view.Prompt != "v3" || view.PackageID != pkgV3.ID {
		t.Fatalf("edit form: %+v", view)
	}
	if len(view.ModelConnections) != 1 {
		t.Fatalf("model connections: %+v", view.ModelConnections)
	}
}

// TestUpdateAgentKeepsUserExplicitEnv 编辑保存用户显式 env 优先（issue #478）：
// 用户经 UpdateEnv 显式自定义 CHECKPOINT_JDBC_URL（独立业务库）/ AGENT_REDIS_URL（敏感份）/
// SANDBOX_SKILLS_SHARED_STORE=off（关技能农场）后，UpdateAgent 仅用表单管辖键覆盖既有 env，
// 平台默认值只对 plain 与 secret 均缺失的键补位——修复前 buildPublishEnv 无条件灌入平台默认
// 覆盖用户值，且 Republish 出口 applyIsolationEnv 见值等于平台默认把 checkpoint 改派生共享库，
// 服务静默切库、会话与历史记忆不可见。
func TestUpdateAgentKeepsUserExplicitEnv(t *testing.T) {
	c, _, done := newTestCore(t)
	defer done()
	ws := seedWs(t, c, "ws-478-keep", "显式env空间")
	owner := seedUserIn(t, c, "keep478", "user", ws.ID, "owner")
	conn := seedVerifiedConn(t, c, ws.ID, "qwen-plus", "qwen-plus", "https://llm.example/v1")
	if _, err := c.UpdatePlatformConfig(map[string]string{
		"CHECKPOINT_JDBC_URL":            "jdbc:mysql://shared-mysql:3306/oaf_checkpoint",
		"AGENT_REDIS_URL":                "redis://shared-redis:6379",
		"AGENT_REDIS_COMMAND_TIMEOUT_MS": "2000",
		"SANDBOX_SKILLS_SHARED_STORE":    "/skills-store",
	}); err != nil {
		t.Fatal(err)
	}
	on := true
	form := goldenForm()
	form.ModelConnections[0].ConnectionID = conn.ID
	form.Skills, form.SubAgents, form.McpServers = nil, nil, nil
	form.Sandbox = &SandboxForm{Enabled: &on}
	svc, _, err := c.CreateAgent(ws.ID, owner.ID, form)
	if err != nil {
		t.Fatalf("create: %v", err)
	}
	if err := c.DB.Model(&store.ServiceEntity{}).Where("id = ?", svc.ID).
		Update("status", store.StatusRunning).Error; err != nil {
		t.Fatal(err)
	}

	if _, err := c.UpdateEnv(svc.ID, map[string]string{
		"CHECKPOINT_JDBC_URL":         "jdbc:mysql://dedicated-customer-mysql:3306/cust_db",
		"AGENT_REDIS_URL":             "redis://dedicated-redis:6379",
		"SANDBOX_SKILLS_SHARED_STORE": "off",
	}, nil); err != nil {
		t.Fatalf("update env: %v", err)
	}
	if err := c.DB.Model(&store.ServiceEntity{}).Where("id = ?", svc.ID).
		Update("status", store.StatusRunning).Error; err != nil {
		t.Fatal(err)
	}

	edit := *form
	edit.Prompt = "只改提示词。"
	updated, _, err := c.UpdateAgent(ws.ID, owner.ID, svc.ID, &edit)
	if err != nil {
		t.Fatalf("update: %v", err)
	}
	plain := map[string]string{}
	if err := jsonUnmarshalStrict(updated.EnvJSON, &plain); err != nil {
		t.Fatal(err)
	}
	secret := map[string]string{}
	if err := jsonUnmarshalStrict(updated.EnvSecretJSON, &secret); err != nil {
		t.Fatal(err)
	}
	if plain["CHECKPOINT_JDBC_URL"] != "jdbc:mysql://dedicated-customer-mysql:3306/cust_db" {
		t.Fatalf("issue #478：用户显式 checkpoint URL 被平台默认覆盖/改派生：%q", plain["CHECKPOINT_JDBC_URL"])
	}
	if secret["AGENT_REDIS_URL"] != "redis://dedicated-redis:6379" {
		t.Fatalf("issue #478：用户显式 Redis URL（敏感份）被平台默认覆盖：%q", secret["AGENT_REDIS_URL"])
	}
	if plain["SANDBOX_SKILLS_SHARED_STORE"] != "off" {
		t.Fatalf("issue #478：用户显式关闸被平台默认覆盖：%q", plain["SANDBOX_SKILLS_SHARED_STORE"])
	}
	if plain["LLM_MODEL"] != "qwen-plus" {
		t.Fatalf("表单管辖键必须照常覆盖：%q", plain["LLM_MODEL"])
	}
	if plain["AGENT_REDIS_COMMAND_TIMEOUT_MS"] != "" {
		t.Fatalf("issue #564：UpdateAgent 不得向存量服务静默注入缺失/后增平台默认键：%q", plain["AGENT_REDIS_COMMAND_TIMEOUT_MS"])
	}
}

func TestEditFormCrossWorkspace(t *testing.T) {
	c, _, done := newTestCore(t)
	defer done()
	ws := seedWs(t, c, "ws-bbbb2222", "编辑空间B")
	wsX := seedWs(t, c, "ws-cccc3333", "别处")
	uploadTestPkg(t, c, "")
	svc := &store.ServiceEntity{K8sName: "oaf-edit-x", DisplayName: "x",
		PackageID: 1, WorkspaceID: wsX.ID, Status: store.StatusRunning}
	if err := c.DB.Create(svc).Error; err != nil {
		t.Fatal(err)
	}
	if _, err := c.EditForm(ws.ID, svc.ID); err != ErrNotFound {
		t.Fatalf("cross workspace edit-form: %v", err)
	}
}

// TestCreateAgentChineseNameK8sDerive 纯中文显示名（决议 5 同源派生）：k8s 名从
// agentKey 派生而非中文名（中文 sanitize 后为兜底 "svc" 名，部署实测撞名 deploy_failed）。
func TestCreateAgentChineseNameK8sDerive(t *testing.T) {
	c, _, done := newTestCore(t)
	defer done()
	ws := seedWs(t, c, "ws-dddd4444", "中文名空间")
	conn := seedVerifiedConn(t, c, ws.ID, "c1", "m1", "http://b1/v1")
	form := goldenForm()
	form.Name = "部署验证助手"
	form.ModelConnections[0].ConnectionID = conn.ID
	form.Skills, form.SubAgents, form.McpServers = nil, nil, nil
	svc, pkg, err := c.CreateAgent(ws.ID, 1, form)
	if err != nil {
		t.Fatalf("create: %v", err)
	}
	agentKey := pkg.Slug[len("agentmanager/"):] // 从生成包反向取（确定性回退下与重新派生一致）
	if svc.K8sName != "oaf-"+agentKey {
		t.Fatalf("k8s name should derive from agentKey: %q (agentKey=%q)", svc.K8sName, agentKey)
	}
	if svc.DisplayName != "部署验证助手" {
		t.Fatalf("display name kept: %q", svc.DisplayName)
	}
	if pkg.Slug != "agentmanager/"+agentKey {
		t.Fatalf("slug: %q", pkg.Slug)
	}
}

// TestCreateAgentMergesPlatformDefaults 创建链路合并平台默认配置（发布向导同语义）：
// checkpoint/redis 运行必需 env 自动带入；模型连接注入的 LLM_* 优先于 defaults。
func TestCreateAgentMergesPlatformDefaults(t *testing.T) {
	c, _, done := newTestCore(t)
	defer done()
	ws := seedWs(t, c, "ws-eeee5555", "默认配置空间")
	// 平台默认配置：写入 checkpoint + LLM_*（后者应被连接注入覆盖）
	if err := c.DB.Create(&store.PlatformConfigEntity{EnvKey: "CHECKPOINT_JDBC_URL",
		Value: "jdbc:mysql://oaf-mysql:3306/oaf_checkpoint"}).Error; err != nil {
		t.Fatal(err)
	}
	if err := c.DB.Create(&store.PlatformConfigEntity{EnvKey: "LLM_MODEL",
		Value: "wrong-default"}).Error; err != nil {
		t.Fatal(err)
	}
	if err := c.DB.Create(&store.PlatformConfigEntity{EnvKey: "LLM_MODEL_ID",
		Value: "wrong-default-id"}).Error; err != nil {
		t.Fatal(err)
	}
	conn := seedVerifiedConn(t, c, ws.ID, "c1", "right-model", "http://b1/v1")
	form := goldenForm()
	form.ModelConnections[0].ConnectionID = conn.ID
	form.Skills, form.SubAgents, form.McpServers = nil, nil, nil
	svc, _, err := c.CreateAgent(ws.ID, 1, form)
	if err != nil {
		t.Fatalf("create: %v", err)
	}
	env := map[string]string{}
	if err := jsonUnmarshalStrict(svc.EnvJSON, &env); err != nil {
		t.Fatal(err)
	}
	// 默认值合并后经发布隔离派生改写为 per-service 库名（issue #142）
	if env["CHECKPOINT_JDBC_URL"] != "jdbc:mysql://oaf-mysql:3306/oaf_checkpoint_oaf_demo_agent?createDatabaseIfNotExist=true" {
		t.Fatalf("checkpoint default not merged+derived: %+v", env)
	}
	if env["LLM_MODEL"] != "right-model" {
		t.Fatalf("connection must override defaults: %q", env["LLM_MODEL"])
	}
	if env["LLM_MODEL_ID"] != "right-model" {
		t.Fatalf("legacy system-model key must follow connection: %q", env["LLM_MODEL_ID"])
	}
}

// TestSlugifyDigitLeading 中文名+数字尾缀派生出数字开头 agentKey 时补 agent- 前缀
// （OAF kebab 校验 ^[a-z] 开头；部署实测整包校验失败）。
func TestSlugifyDigitLeading(t *testing.T) {
	got := SlugifyAgentKey("部署验证-1792201311")
	if got[0] < 'a' || got[0] > 'z' {
		t.Fatalf("agentKey must start with letter, got %q", got)
	}
	if !regexp.MustCompile(`^[a-z][a-z0-9-]*$`).MatchString(got) {
		t.Fatalf("not kebab: %q", got)
	}
}

// TestSanitizeEnvKey 连接器名转 env 键：连字符转下划线（部署 e2e 实测非法键）。
func TestSanitizeEnvKey(t *testing.T) {
	for name, want := range map[string]string{
		"bearer-mcp-1792206205": "BEARER_MCP_1792206205",
		"ticket-system":         "TICKET_SYSTEM",
		"platform":              "PLATFORM",
		"a--b":                  "A_B",
	} {
		if got := sanitizeEnvKey(name); got != want {
			t.Errorf("sanitizeEnvKey(%q)=%q want %q", name, got, want)
		}
	}
}

// TestCreateAgentDescriptionRequired issue #150：描述留空必须 400 表单错误，
// 而不是包登记后的 502 invalid AGENTS.md。
func TestCreateAgentDescriptionRequired(t *testing.T) {
	c, _, done := newTestCore(t)
	defer done()
	ws := seedWs(t, c, "ws-55550005", "描述空间")
	conn := seedVerifiedConn(t, c, ws.ID, "c1", "m1", "http://b1/v1")
	form := goldenForm()
	form.ModelConnections[0].ConnectionID = conn.ID
	form.Skills, form.SubAgents, form.McpServers = nil, nil, nil
	form.Description = " "
	_, _, err := c.CreateAgent(ws.ID, 1, form)
	if err == nil || !errors.Is(err, ErrInvalidForm) || !strings.Contains(err.Error(), "description is required") {
		t.Fatalf("description required: %v", err)
	}
	// 未产生任何包记录
	var cnt int64
	c.DB.Model(&store.OafPackage{}).Where("workspace_id = ?", ws.ID).Count(&cnt)
	if cnt != 0 {
		t.Fatalf("no package should be created, got %d", cnt)
	}
}

// TestCreateAgentNameTooLong issue #149：超长名称 400（不再 502 Data too long）。
func TestCreateAgentNameTooLong(t *testing.T) {
	c, _, done := newTestCore(t)
	defer done()
	ws := seedWs(t, c, "ws-44440004", "长名空间")
	conn := seedVerifiedConn(t, c, ws.ID, "c1", "m1", "http://b1/v1")
	mk := func(name string) *AgentForm {
		form := goldenForm()
		form.Name = name
		form.ModelConnections[0].ConnectionID = conn.ID
		form.Skills, form.SubAgents, form.McpServers = nil, nil, nil
		return form
	}
	// 展示名 200 字符（超 display_name 列 128）
	if _, _, err := c.CreateAgent(ws.ID, 1, mk(strings.Repeat("a", 200))); err == nil ||
		!strings.Contains(err.Error(), "name too long (max 128)") {
		t.Fatalf("200-char name: %v", err)
	}
	// ASCII 名 slug 后 49 字符（超 oaf- 前缀 + 子对象后缀预算 48）
	if _, _, err := c.CreateAgent(ws.ID, 1, mk(strings.Repeat("b", 49))); err == nil ||
		!strings.Contains(err.Error(), "max 48") {
		t.Fatalf("49-char slug name: %v", err)
	}
}

// TestCreateAgentCleansUpPackageOnPublishFailure issue #149/#151：包登记成功后
// Publish 失败必须回删包（不留孤儿），错误映射为 400/409（镜像白名单 → 400）。
func TestCreateAgentCleansUpPackageOnPublishFailure(t *testing.T) {
	c, _, done := newTestCore(t)
	defer done()
	ws := seedWs(t, c, "ws-33330003", "清理空间")
	conn := seedVerifiedConn(t, c, ws.ID, "c1", "m1", "http://b1/v1")
	form := goldenForm()
	form.ModelConnections[0].ConnectionID = conn.ID
	form.Skills, form.SubAgents, form.McpServers = nil, nil, nil
	form.Image = "evil:not-allowed" // Publish 入口镜像白名单拒绝

	_, _, err := c.CreateAgent(ws.ID, 1, form)
	if err == nil {
		t.Fatal("publish should fail on image allowlist")
	}
	var cnt int64
	c.DB.Model(&store.OafPackage{}).Where("workspace_id = ?", ws.ID).Count(&cnt)
	if cnt != 0 {
		t.Fatalf("orphan package left behind: %d", cnt)
	}
}

// TestTranslateStorageError issue #149/#151：MySQL 驱动裸错误 → 业务哨兵。
func TestTranslateStorageError(t *testing.T) {
	_ = translateStorageError(nil)
	dup := translateStorageError(errors.New(
		"Error 1062 (23000): Duplicate entry 'oaf-x' for key 'services.idx_services_k8s_name'"))
	if !errors.Is(dup, ErrConflict) || !strings.Contains(dup.Error(), "duplicate_name") {
		t.Fatalf("1062 should map to ErrConflict: %v", dup)
	}
	long := translateStorageError(errors.New(
		"Error 1406 (22001): Data too long for column 'k8s_name' at row 1"))
	if !errors.Is(long, ErrInvalidForm) {
		t.Fatalf("1406 should map to ErrInvalidForm: %v", long)
	}
	other := errors.New("connection refused")
	if translateStorageError(other) != other {
		t.Fatal("unrelated errors must pass through")
	}
}

// TestCreateAgentImportMergesPlatformDefaults issue #161：导入链路与 harness 同语义——
// 平台默认 env 恒合并（包不带 DB/LLM env 时曾缺 CHECKPOINT_*/LLM_* → Pod Access
// denied CrashLoopBackOff）；勾选模型连接时 LLM_* 覆盖默认值；不勾选则保留平台默认。
func TestCreateAgentImportMergesPlatformDefaults(t *testing.T) {
	c, _, done := newTestCore(t)
	defer done()
	ws := seedWs(t, c, "ws-55550009", "导入空间")
	for _, kv := range [][2]string{
		{"CHECKPOINT_JDBC_URL", "jdbc:mysql://oaf-mysql:3306/oaf_checkpoint"},
		{"CHECKPOINT_USERNAME", "agent_manager"},
		{"CHECKPOINT_PASSWORD", "pw"},
		{"LLM_BASE_URL", "http://gw/v1"},
	} {
		if err := c.DB.Create(&store.PlatformConfigEntity{EnvKey: kv[0], Value: kv[1]}).Error; err != nil {
			t.Fatal(err)
		}
	}
	pkg := uploadTestPkg(t, c, "")
	envOf := func(svc *store.ServiceEntity) map[string]string {
		env := map[string]string{}
		if err := jsonUnmarshalStrict(svc.EnvJSON, &env); err != nil {
			t.Fatal(err)
		}
		return env
	}

	// 不勾选模型连接：平台默认 env 全量带入（含 secret 路由的密码键）
	form := &AgentForm{Mode: "import", Name: "import-no-conn", ImportPackageID: &pkg.ID, Replicas: 1}
	svc, _, err := c.CreateAgentImport(ws.ID, 1, form, pkg.ID)
	if err != nil {
		t.Fatalf("import without conns: %v", err)
	}
	env := envOf(svc)
	if env["CHECKPOINT_USERNAME"] != "agent_manager" || env["CHECKPOINT_JDBC_URL"] == "" {
		t.Fatalf("platform defaults not merged: %+v", env)
	}
	if env["CHECKPOINT_JDBC_URL"] != "jdbc:mysql://oaf-mysql:3306/oaf_checkpoint_oaf_import_no_conn?createDatabaseIfNotExist=true" {
		t.Fatalf("isolation derivation missing: %q", env["CHECKPOINT_JDBC_URL"])
	}

	// 勾选模型连接：LLM_* 来自连接（覆盖平台默认），并登记下发
	conn := seedVerifiedConn(t, c, ws.ID, "c1", "gpt-x", "http://b1/v1")
	form = &AgentForm{Mode: "import", Name: "import-with-conn",
		ModelConnections: []ModelConnRef{{ConnectionID: conn.ID, IsDefault: true}},
		ImportPackageID:  &pkg.ID, Replicas: 1}
	svc2, _, err := c.CreateAgentImport(ws.ID, 1, form, pkg.ID)
	if err != nil {
		t.Fatalf("import with conns: %v", err)
	}
	env = envOf(svc2)
	if env["LLM_BASE_URL"] != "http://b1/v1" || env["LLM_MODEL"] != "gpt-x" {
		t.Fatalf("connection env not injected: %+v", env)
	}
	// API key 按 secretKeys 路由进服务 Secret（不落 plain env）
	secret := map[string]string{}
	if err := jsonUnmarshalStrict(svc2.EnvSecretJSON, &secret); err != nil {
		t.Fatal(err)
	}
	if secret["LLM_API_KEY"] != "sk-test" {
		t.Fatalf("LLM_API_KEY must route to service secret: %+v", secret)
	}
	if env["CHECKPOINT_USERNAME"] != "agent_manager" {
		t.Fatalf("platform defaults must merge with connection env: %+v", env)
	}
}

// TestCreateAgentImportCleanupOnPublishFailure 导入失败语义：派生副本回删（不留孤儿），
// 本空间已上传包保留（用户资产）。
func TestCreateAgentImportCleanupOnPublishFailure(t *testing.T) {
	c, _, done := newTestCore(t)
	defer done()
	ws := seedWs(t, c, "ws-55550010", "导入清理空间")
	pub := uploadTestPkg(t, c, "2") // 公共包（workspace_id=0）→ 导入派生副本
	own := uploadTestPkg(t, c, "3") // 需要本空间包：上传后改归属
	if err := c.DB.Model(&store.OafPackage{}).Where("id = ?", own.ID).
		Update("workspace_id", ws.ID).Error; err != nil {
		t.Fatal(err)
	}
	bad := "evil:not-allowed" // Publish 入口镜像白名单拒绝

	form := &AgentForm{Mode: "import", ImportPackageID: &pub.ID, Replicas: 1, Image: bad}
	if _, _, err := c.CreateAgentImport(ws.ID, 1, form, pub.ID); err == nil {
		t.Fatal("publish should fail on image allowlist")
	}
	var cnt int64
	c.DB.Model(&store.OafPackage{}).Where("workspace_id = ?", ws.ID).Count(&cnt)
	if cnt != 1 { // 仅 own 保留；派生副本已回删
		t.Fatalf("derived copy must be cleaned up, workspace pkgs = %d", cnt)
	}

	form = &AgentForm{Mode: "import", ImportPackageID: &own.ID, Replicas: 1, Image: bad}
	if _, _, err := c.CreateAgentImport(ws.ID, 1, form, own.ID); err == nil {
		t.Fatal("publish should fail on image allowlist")
	}
	c.DB.Model(&store.OafPackage{}).Where("id = ?", own.ID).Count(&cnt)
	if cnt != 1 {
		t.Fatalf("own-space package must be kept: %d", cnt)
	}
}

// TestSkillDedupSameName issue #173：同名技能重复勾选（不同源包）→ frontmatter 只保留
// 首个声明，skills/ 目录只复制首个勾选的源目录——不再产生重复声明与静默覆盖。
func TestSkillDedupSameName(t *testing.T) {
	c, _, done := newTestCore(t)
	defer done()
	// 两个源包都带同名技能 webapp-testing（内容与 slug 各异）
	mk := func(agentKey string) *store.OafPackage {
		md := strings.Replace(testAgentsMD, "agentKey: demo", "agentKey: "+agentKey, 1)
		md = strings.Replace(md, "slug: acme/demo", "slug: acme/"+agentKey, 1)
		zipBytes := buildTestZip(map[string]string{
			"AGENTS.md":                      md,
			"skills/webapp-testing/SKILL.md": "---\nname: webapp-testing\ndescription: from " + agentKey + "\n---\nbody " + agentKey,
		})
		rec, err := c.Packages.Upload(agentKey+".zip", bytesReader(zipBytes))
		if err != nil {
			t.Fatal(err)
		}
		return rec
	}
	pkgA := mk("pkg-a")
	pkgB := mk("pkg-b")

	form := &AgentForm{
		Name: "dedup-agent", Description: "d", Prompt: "p",
		Skills: []SkillRef{
			{Name: "webapp-testing", Source: "package", PackageID: pkgA.ID},
			{Name: "webapp-testing", Source: "package", PackageID: pkgB.ID},
		},
	}
	fm := c.deriveFrontmatter(1, form, "dedup-agent", "1.0.0")
	if len(fm.Skills) != 1 || fm.Skills[0].Name != "webapp-testing" {
		t.Fatalf("frontmatter skills must dedup to 1, got %+v", fm.Skills)
	}
	files, err := c.buildAgentFiles(1, fm, form, nil)
	if err != nil {
		t.Fatal(err)
	}
	skillMD := string(files["skills/webapp-testing/SKILL.md"])
	if !strings.Contains(skillMD, "from pkg-a") {
		t.Fatalf("first-checked source must win, got: %s", skillMD)
	}
	if strings.Contains(skillMD, "from pkg-b") {
		t.Fatal("second same-name skill silently overwrote the first")
	}
}

// TestAgentGenSandboxPlatformDefaultsGate（issue #402）：平台默认 SANDBOX_* 只作用于
// 开启沙箱的 Agent——buildPublishEnv 原先无条件预填全部平台默认，关闭/未声明沙箱的服务
// 也被写入 SANDBOX_IMAGE 并一路下发 CM/Pod env，与控制台回显、m10 B3「关闭时无 SANDBOX_*」
// 契约矛盾。开启场景保持平台默认补空（表单显式值覆盖）。
func TestAgentGenSandboxPlatformDefaultsGate(t *testing.T) {
	c, _, done := newTestCore(t)
	defer done()
	ws := seedWs(t, c, "ws-sbx-0402", "沙箱泄漏空间")
	owner := seedUserIn(t, c, "sbxo", "user", ws.ID, "owner")
	conn := seedVerifiedConn(t, c, ws.ID, "qwen-plus", "qwen-plus", "https://llm.example/v1")
	if _, err := c.UpdatePlatformConfig(map[string]string{
		"SANDBOX_IMAGE":                  "registry.example.com/leak-probe:v1",
		"SANDBOX_MEMORY_MB":              "2048",
		"AGENT_REDIS_COMMAND_TIMEOUT_MS": "2000",
	}); err != nil {
		t.Fatal(err)
	}

	mkForm := func(name string) *AgentForm {
		form := goldenForm()
		form.Name = name
		form.ModelConnections[0].ConnectionID = conn.ID
		form.Skills, form.SubAgents, form.McpServers = nil, nil, nil
		return form
	}
	envOf := func(svc *store.ServiceEntity) map[string]string {
		t.Helper()
		if err := c.DB.First(svc, svc.ID).Error; err != nil {
			t.Fatal(err)
		}
		env := map[string]string{}
		_ = jsonUnmarshalStrict(svc.EnvJSON, &env)
		return env
	}
	sandboxKeys := func(env map[string]string) []string {
		var keys []string
		for k := range env {
			if strings.HasPrefix(k, "SANDBOX_") {
				keys = append(keys, k)
			}
		}
		return keys
	}

	// A 显式关闭：无任何 SANDBOX_*（m10 B3 契约）；非沙箱平台默认照常预填
	off := false
	fa := mkForm("sbx-default-off")
	fa.Sandbox = &SandboxForm{Enabled: &off}
	svcA, _, err := c.CreateAgent(ws.ID, owner.ID, fa)
	if err != nil {
		t.Fatal(err)
	}
	envA := envOf(svcA)
	if keys := sandboxKeys(envA); len(keys) != 0 {
		t.Fatalf("issue #402：沙箱关闭的 Agent 不得注入 SANDBOX_*（平台默认泄漏）：%v", keys)
	}
	if envA["AGENT_REDIS_COMMAND_TIMEOUT_MS"] != "2000" {
		t.Fatalf("非沙箱平台默认应照常预填：%v", envA)
	}

	// B 未声明：无任何 SANDBOX_*
	fb := mkForm("sbx-default-none")
	svcB, _, err := c.CreateAgent(ws.ID, owner.ID, fb)
	if err != nil {
		t.Fatal(err)
	}
	if keys := sandboxKeys(envOf(svcB)); len(keys) != 0 {
		t.Fatalf("issue #402：未声明沙箱的 Agent 不得注入 SANDBOX_*：%v", keys)
	}

	// C 开启 + 镜像留空：平台默认补空（SANDBOX_IMAGE=平台默认，表单值优先语义不变）
	on := true
	fc := mkForm("sbx-default-on")
	fc.Sandbox = &SandboxForm{Enabled: &on}
	svcC, _, err := c.CreateAgent(ws.ID, owner.ID, fc)
	if err != nil {
		t.Fatal(err)
	}
	envC := envOf(svcC)
	if envC["SANDBOX_IMAGE"] != "registry.example.com/leak-probe:v1" {
		t.Fatalf("开启沙箱且镜像留空时应预填平台默认：%v", envC)
	}
	if envC["SANDBOX_MEMORY_MB"] != "2048" {
		t.Fatalf("开启沙箱时平台默认资源项应预填：%v", envC)
	}

	// D 开启 + 显式镜像：表单值覆盖平台默认
	fd := mkForm("sbx-default-explicit")
	fd.Sandbox = &SandboxForm{Enabled: &on, Image: "opensandbox/code-interpreter:v1.1.0"}
	svcD, _, err := c.CreateAgent(ws.ID, owner.ID, fd)
	if err != nil {
		t.Fatal(err)
	}
	if got := envOf(svcD)["SANDBOX_IMAGE"]; got != "opensandbox/code-interpreter:v1.1.0" {
		t.Fatalf("表单显式镜像必须覆盖平台默认，got %q", got)
	}

	// E 编辑链路：关闭 Agent 编辑保存后仍无 SANDBOX_*（编辑复用 buildPublishEnv）；
	// republish 需 running 状态（复用 TestUpdateAgentCopyOnWrite 的铺法）
	if err := c.DB.Model(&store.ServiceEntity{}).Where("id = ?", svcA.ID).
		Update("status", store.StatusRunning).Error; err != nil {
		t.Fatal(err)
	}
	fe := mkForm("sbx-default-off")
	fe.Sandbox = &SandboxForm{Enabled: &off}
	svcE, _, err := c.UpdateAgent(ws.ID, owner.ID, svcA.ID, fe)
	if err != nil {
		t.Fatal(err)
	}
	if keys := sandboxKeys(envOf(svcE)); len(keys) != 0 {
		t.Fatalf("issue #402：沙箱关闭的 Agent 编辑保存不得注入 SANDBOX_*：%v", keys)
	}
}

// TestAgentGenSandboxGroupEnvGate（issue #489）：sandbox 分组整组门控——#402（PR #455）
// 只按 SANDBOX_ 前缀过滤，同组的 OPENSANDBOX_SERVER_URL / OPENSANDBOX_API_KEY（敏感）
// 在沙箱关闭时仍被平台默认预填下发（Pod 持有管理面凭据）；编辑页把沙箱开→关后旧
// SANDBOX_* 键也不清理（plain 与敏感份双残留）。关闭 = 分组全零注入 + 编辑关闭 = 分组
// 全量清理；开启场景平台默认补空语义不变。
func TestAgentGenSandboxGroupEnvGate(t *testing.T) {
	c, _, done := newTestCore(t)
	defer done()
	ws := seedWs(t, c, "ws-sbx-0489", "沙箱组泄漏空间")
	owner := seedUserIn(t, c, "sbxg", "user", ws.ID, "owner")
	conn := seedVerifiedConn(t, c, ws.ID, "qwen-plus", "qwen-plus", "https://llm.example/v1")
	// 自动建池（沙箱开启链路）会探测/创建池：用本地 httptest 模拟 OpenSandbox 管理面
	sbxSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch {
		case r.Method == http.MethodGet && strings.HasPrefix(r.URL.Path, "/v1/pools/"):
			w.WriteHeader(http.StatusNotFound)
		case r.Method == http.MethodPost && r.URL.Path == "/v1/pools":
			w.WriteHeader(http.StatusCreated)
			_, _ = w.Write([]byte(`{}`))
		default:
			w.WriteHeader(http.StatusNotFound)
		}
	}))
	defer sbxSrv.Close()
	sbxURL := strings.TrimPrefix(sbxSrv.URL, "http://")
	if _, err := c.UpdatePlatformConfig(map[string]string{
		"OPENSANDBOX_SERVER_URL":         sbxURL,
		"OPENSANDBOX_API_KEY":            "sk-leak-probe",
		"SANDBOX_IMAGE":                  "registry.example.com/leak-probe:v1",
		"SANDBOX_MEMORY_MB":              "2048",
		"AGENT_REDIS_COMMAND_TIMEOUT_MS": "2000",
	}); err != nil {
		t.Fatal(err)
	}

	mkForm := func(name string) *AgentForm {
		form := goldenForm()
		form.Name = name
		form.ModelConnections[0].ConnectionID = conn.ID
		form.Skills, form.SubAgents, form.McpServers = nil, nil, nil
		return form
	}
	envOf := func(svc *store.ServiceEntity) map[string]string {
		t.Helper()
		if err := c.DB.First(svc, svc.ID).Error; err != nil {
			t.Fatal(err)
		}
		plain, secret, err := c.partitionServiceEnv(svc)
		if err != nil {
			t.Fatal(err)
		}
		for k, v := range secret {
			plain[k] = v
		}
		return plain
	}
	groupKeysOf := func(svc *store.ServiceEntity) []string {
		t.Helper()
		env := envOf(svc)
		group := platformconfig.GroupKeys("sandbox")
		var keys []string
		for k := range env {
			if group[k] {
				keys = append(keys, k)
			}
		}
		return keys
	}

	off, on := false, true

	// A 创建显式关闭：两级 env 均无 sandbox 分组键（含 OPENSANDBOX_*）；非沙箱平台默认照常预填
	fa := mkForm("sbx-group-off")
	fa.Sandbox = &SandboxForm{Enabled: &off}
	svcA, _, err := c.CreateAgent(ws.ID, owner.ID, fa)
	if err != nil {
		t.Fatal(err)
	}
	if keys := groupKeysOf(svcA); len(keys) != 0 {
		t.Fatalf("issue #489：沙箱关闭的 Agent 不得注入 sandbox 分组键（含 OPENSANDBOX_*）：%v", keys)
	}
	if envOf(svcA)["AGENT_REDIS_COMMAND_TIMEOUT_MS"] != "2000" {
		t.Fatal("非沙箱平台默认应照常预填")
	}

	// B 创建开启：分组键照常预填（回归护栏——整组过滤不得误伤开启链路）
	fb := mkForm("sbx-group-on")
	fb.Sandbox = &SandboxForm{Enabled: &on}
	svcB, _, err := c.CreateAgent(ws.ID, owner.ID, fb)
	if err != nil {
		t.Fatal(err)
	}
	envB := envOf(svcB)
	if envB["OPENSANDBOX_SERVER_URL"] != sbxURL || envB["SANDBOX_IMAGE"] != "registry.example.com/leak-probe:v1" {
		t.Fatalf("开启沙箱时分组平台默认应照常预填：%v", envB)
	}

	// C 编辑关闭（开→关）：分组键 plain + 敏感份全量清理
	if err := c.DB.Model(&store.ServiceEntity{}).Where("id = ?", svcB.ID).
		Update("status", store.StatusRunning).Error; err != nil {
		t.Fatal(err)
	}
	fc := mkForm("sbx-group-on")
	fc.Sandbox = &SandboxForm{Enabled: &off}
	if _, _, err := c.UpdateAgent(ws.ID, owner.ID, svcB.ID, fc); err != nil {
		t.Fatal(err)
	}
	if keys := groupKeysOf(svcB); len(keys) != 0 {
		t.Fatalf("issue #489：编辑关闭沙箱后旧 sandbox 分组键必须清理（plain+secret）：%v", keys)
	}
}

// TestAgentGenSandboxForm 沙箱配置（demo §5）三层落点：
// 1) sandbox=nil → 包无 config 声明、env 无 SANDBOX_*；
// 2) 显式开 + 资源项 → 包声明 config.sandbox.enabled=true + env 注入；
// 3) 显式关 → 包声明 enabled=false（必须落包，否则 copy-on-write 沿用旧 true）。
func TestAgentGenSandboxForm(t *testing.T) {
	c, _, done := newTestCore(t)
	defer done()
	ws := seedWs(t, c, "ws-sbx-0001", "沙箱空间")
	conn := seedVerifiedConn(t, c, ws.ID, "qwen-plus", "qwen-plus", "https://llm.example/v1")

	mkForm := func(name string) *AgentForm {
		form := goldenForm()
		form.Name = name
		form.ModelConnections[0].ConnectionID = conn.ID
		form.Skills, form.SubAgents, form.McpServers = nil, nil, nil
		return form
	}
	// 1) 未提交
	svc, pkg, err := c.CreateAgent(ws.ID, 1, mkForm("plain-agent"))
	if err != nil {
		t.Fatalf("create plain: %v", err)
	}
	md, _ := c.Packages.ReadFile(pkg, "AGENTS.md")
	if strings.Contains(string(md), "sandbox") {
		t.Fatalf("plain form must not declare sandbox, got:\n%s", md)
	}
	env := map[string]string{}
	if err := c.DB.First(svc, svc.ID).Error; err != nil {
		t.Fatal(err)
	}
	_ = jsonUnmarshalStrict(svc.EnvJSON, &env)
	for _, k := range []string{"SANDBOX_ENABLED", "SANDBOX_IMAGE", "SANDBOX_TIMEOUT_MINUTES", "SANDBOX_MEMORY_MB", "SANDBOX_CPU_COUNT"} {
		if _, ok := env[k]; ok {
			t.Fatalf("plain form must not inject %s", k)
		}
	}
	// 2) 显式开 + 资源项（负值护栏同测）
	on := true
	f := mkForm("sbx-on-agent")
	f.Sandbox = &SandboxForm{Enabled: &on, Image: "opensandbox/code-interpreter:v1.1.0", TimeoutMin: 90, MemoryMB: 2048, CPUCount: -1}
	svc2, pkg2, err := c.CreateAgent(ws.ID, 1, f)
	if err != nil {
		t.Fatalf("create sandbox on: %v", err)
	}
	md2, _ := c.Packages.ReadFile(pkg2, "AGENTS.md")
	if !strings.Contains(string(md2), "sandbox:") || !strings.Contains(string(md2), "enabled: true") {
		t.Fatalf("sandbox declaration missing:\n%s", md2)
	}
	if err := c.DB.First(svc2, svc2.ID).Error; err != nil {
		t.Fatal(err)
	}
	env2 := map[string]string{}
	_ = jsonUnmarshalStrict(svc2.EnvJSON, &env2)
	if env2["SANDBOX_IMAGE"] != "opensandbox/code-interpreter:v1.1.0" ||
		env2["SANDBOX_TIMEOUT_MINUTES"] != "90" || env2["SANDBOX_MEMORY_MB"] != "2048" {
		t.Fatalf("sandbox env: %+v", env2)
	}
	if _, ok := env2["SANDBOX_CPU_COUNT"]; ok {
		t.Fatal("negative cpuCount must not be injected")
	}
	if _, ok := env2["SANDBOX_ENABLED"]; ok {
		t.Fatal("SANDBOX_ENABLED must never be injected (env would override package declaration)")
	}
	// 3) 显式关
	off := false
	f3 := mkForm("sbx-off-agent")
	f3.Sandbox = &SandboxForm{Enabled: &off}
	_, pkg3, err := c.CreateAgent(ws.ID, 1, f3)
	if err != nil {
		t.Fatalf("create sandbox off: %v", err)
	}
	md3, _ := c.Packages.ReadFile(pkg3, "AGENTS.md")
	if !strings.Contains(string(md3), "enabled: false") {
		t.Fatalf("explicit off must persist declaration:\n%s", md3)
	}
}

// TestEditFormSandboxRoundTrip 编辑回显：创建（开+资源项）→ EditForm 反解沙箱字段。
func TestEditFormSandboxRoundTrip(t *testing.T) {
	c, _, done := newTestCore(t)
	defer done()
	ws := seedWs(t, c, "ws-sbx-0002", "沙箱回显空间")
	conn := seedVerifiedConn(t, c, ws.ID, "qwen-plus", "qwen-plus", "https://llm.example/v1")
	on := true
	form := goldenForm()
	form.ModelConnections[0].ConnectionID = conn.ID
	form.Skills, form.SubAgents, form.McpServers = nil, nil, nil
	form.Sandbox = &SandboxForm{Enabled: &on, Image: "opensandbox/code-interpreter:v1.1.0", TimeoutMin: 45, MemoryMB: 512, CPUCount: 2}
	svc, _, err := c.CreateAgent(ws.ID, 1, form)
	if err != nil {
		t.Fatalf("create: %v", err)
	}
	view, err := c.EditForm(ws.ID, svc.ID)
	if err != nil {
		t.Fatalf("edit form: %v", err)
	}
	if view.Sandbox == nil || view.Sandbox.Enabled == nil || !*view.Sandbox.Enabled {
		t.Fatalf("sandbox enabled roundtrip: %+v", view.Sandbox)
	}
	if view.Sandbox.Image != "opensandbox/code-interpreter:v1.1.0" ||
		view.Sandbox.TimeoutMin != 45 || view.Sandbox.MemoryMB != 512 || view.Sandbox.CPUCount != 2 {
		t.Fatalf("sandbox resources roundtrip: %+v", view.Sandbox)
	}
}

// TestConsoleSandboxOverview 总览 API：生效来源三层（env > 包声明 > 默认）判定。
func TestConsoleSandboxOverview(t *testing.T) {
	c, _, done := newTestCore(t)
	defer done()
	ws := seedWs(t, c, "ws-sbx-0003", "沙箱总览空间")
	conn := seedVerifiedConn(t, c, ws.ID, "qwen-plus", "qwen-plus", "https://llm.example/v1")

	mk := func(name string, sbx *SandboxForm) *store.ServiceEntity {
		form := goldenForm()
		form.Name = name
		form.ModelConnections[0].ConnectionID = conn.ID
		form.Skills, form.SubAgents, form.McpServers = nil, nil, nil
		form.Sandbox = sbx
		svc, _, err := c.CreateAgent(ws.ID, 1, form)
		if err != nil {
			t.Fatalf("create %s: %v", name, err)
		}
		return svc
	}
	on := true
	mk("pkg-on-agent", &SandboxForm{Enabled: &on})  // 包声明开
	mk("env-off-agent", &SandboxForm{Enabled: &on}) // 后面把 env 改成显式关（env 优先）
	mk("default-agent", nil)                        // 未声明

	// env 显式关（直接改库模拟存量部署 env）
	var envSvc store.ServiceEntity
	if err := c.DB.Where("display_name = ?", "env-off-agent").First(&envSvc).Error; err != nil {
		t.Fatal(err)
	}
	env := map[string]string{}
	_ = jsonUnmarshalStrict(envSvc.EnvJSON, &env)
	env["SANDBOX_ENABLED"] = "false"
	b, _ := jsonMarshal(env)
	if err := c.DB.Model(&store.ServiceEntity{}).Where("id = ?", envSvc.ID).
		Update("env_json", string(b)).Error; err != nil {
		t.Fatal(err)
	}

	list, err := c.ConsoleSandbox(ws.ID, "")
	if err != nil {
		t.Fatalf("overview: %v", err)
	}
	byName := map[string]SandboxItem{}
	for _, it := range list {
		byName[it.DisplayName] = it
	}
	if it := byName["pkg-on-agent"]; !it.Enabled || it.Source != "package" || it.PackageDeclared == nil || !*it.PackageDeclared {
		t.Fatalf("pkg-on-agent: %+v", it)
	}
	if it := byName["env-off-agent"]; it.Enabled || it.Source != "env" || !it.EnvExplicit {
		t.Fatalf("env-off-agent: %+v", it)
	}
	if it := byName["default-agent"]; it.Enabled || it.Source != "default" || it.PackageDeclared != nil {
		t.Fatalf("default-agent: %+v", it)
	}
	// keyword 过滤
	kl, err := c.ConsoleSandbox(ws.ID, "default")
	if err != nil || len(kl) != 1 {
		t.Fatalf("keyword filter: %+v err=%v", kl, err)
	}
}

// 记忆配置表单:Create 注入三态 + OVK 开关;Update 默认态清除显式键(切回平台派生)。
func TestAgentMemoryFormLifecycle(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	ovSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch {
		case r.URL.Path == "/api/v1/admin/accounts":
			_ = json.NewEncoder(w).Encode(map[string]any{"status": "ok",
				"result": map[string]string{"user_key": "ak-test"}})
		case strings.HasSuffix(r.URL.Path, "/users"):
			_ = json.NewEncoder(w).Encode(map[string]any{"status": "ok",
				"result": map[string]string{"user_key": "x"}})
		default:
			w.WriteHeader(http.StatusNotFound)
		}
	}))
	defer ovSrv.Close()
	core.Viking = NewVikingAdmin(true, ovSrv.URL, "root")
	ws := seedWs(t, core, "ws-mem", "记忆空间")
	if err := core.DB.Create(&store.WorkspaceMember{WorkspaceID: ws.ID, UserID: 1, Role: "owner"}).Error; err != nil {
		t.Fatal(err)
	}
	conn := seedVerifiedConn(t, core, ws.ID, "qwen-plus", "qwen-plus", "https://llm.example/v1")

	svc, _, err := core.CreateAgent(ws.ID, 1, &AgentForm{
		Name: "mem-agent", Description: "d", Prompt: "p", Replicas: 1,
		ModelConnections: []ModelConnRef{{ConnectionID: conn.ID, IsDefault: true}},
		Memory:           &MemoryForm{Provider: MemoryProviderOpenViking, SessionCommit: true, KnowledgeImport: true},
	})
	if err != nil {
		t.Fatalf("create: %v", err)
	}
	env := map[string]string{}
	_ = json.Unmarshal([]byte(svc.EnvJSON), &env)
	if env[AgentMemoryProviderEnv] != MemoryProviderOpenViking ||
		env[OvkSessionCommitEnv] != "true" || env[OvkKnowledgeImportEnv] != "true" {
		t.Fatalf("memory env not injected: %v", env)
	}
	var secret map[string]string
	_ = json.Unmarshal([]byte(svc.EnvSecretJSON), &secret)
	seed := secret[OvkUserSeedEnv]
	if seed == "" {
		t.Fatalf("provisioning missing after create with provider=openviking")
	}

	// 编辑:provider=local 显式退出 → OVK 键清除
	up, _, err := core.UpdateAgent(ws.ID, 1, svc.ID, &AgentForm{
		Name: "mem-agent", Description: "d", Prompt: "p", Replicas: 1,
		ModelConnections: []ModelConnRef{{ConnectionID: conn.ID, IsDefault: true}},
		Memory:           &MemoryForm{Provider: MemoryProviderLocal},
	})
	if err != nil {
		t.Fatalf("update: %v", err)
	}
	env2 := map[string]string{}
	_ = json.Unmarshal([]byte(up.EnvJSON), &env2)
	if env2[AgentMemoryProviderEnv] != MemoryProviderLocal ||
		env2[OvkSessionCommitEnv] != "" || env2[OvkKnowledgeImportEnv] != "" {
		t.Fatalf("local switch must clear OVK keys: %v", env2)
	}

	// 编辑:默认态 → provider 键也清除(切回平台派生)
	up2, _, err := core.UpdateAgent(ws.ID, 1, svc.ID, &AgentForm{
		Name: "mem-agent", Description: "d", Prompt: "p", Replicas: 1,
		ModelConnections: []ModelConnRef{{ConnectionID: conn.ID, IsDefault: true}},
		Memory:           &MemoryForm{Provider: ""},
	})
	if err != nil {
		t.Fatalf("update default: %v", err)
	}
	env3 := map[string]string{}
	_ = json.Unmarshal([]byte(up2.EnvJSON), &env3)
	// 默认态清显式键后,Republish 链的 applyOpenVikingEnv 按平台配置派生回填
	// (平台启用→openviking;与 TestPublishWithOpenVikingProvision 的派生键补齐同语义)
	if env3[AgentMemoryProviderEnv] != MemoryProviderOpenViking {
		t.Fatalf("default provider must re-derive from platform config: %v", env3)
	}
}

func TestUpdateAgentSandboxOffDoesNotOverflowMaxEnvKeys(t *testing.T) {
	c, _, cleanup := newTestCore(t)
	defer cleanup()
	ws := seedWs(t, c, "ws-sbx-cap", "沙箱键数上限空间")
	if err := c.DB.Create(&store.WorkspaceMember{WorkspaceID: ws.ID, UserID: 1, Role: "owner"}).Error; err != nil {
		t.Fatal(err)
	}
	conn := seedVerifiedConn(t, c, ws.ID, "qwen-cap", "qwen-plus", "https://llm.example/v1")
	off := false
	svc, _, err := c.CreateAgent(ws.ID, 1, &AgentForm{
		Name: "cap-agent", Description: "d", Prompt: "p1", Replicas: 1,
		ModelConnections: []ModelConnRef{{ConnectionID: conn.ID, IsDefault: true}},
		Sandbox:          &SandboxForm{Enabled: &off},
	})
	if err != nil {
		t.Fatalf("create: %v", err)
	}
	env := map[string]string{}
	_ = json.Unmarshal([]byte(svc.EnvJSON), &env)
	for i := 0; len(env) < 58; i++ {
		env[fmt.Sprintf("CUSTOM_KEY_%02d", i)] = fmt.Sprintf("val-%d", i)
	}
	if err := c.DB.Model(&store.ServiceEntity{}).Where("id = ?", svc.ID).Update("status", store.StatusRunning).Error; err != nil {
		t.Fatal(err)
	}
	if _, err := c.UpdateEnv(svc.ID, env, nil); err != nil {
		t.Fatalf("update env to 58 keys: %v", err)
	}
	if _, _, err := c.UpdateAgent(ws.ID, 1, svc.ID, &AgentForm{
		Name: "cap-agent", Description: "d", Prompt: "p2", Replicas: 1,
		ModelConnections: []ModelConnRef{{ConnectionID: conn.ID, IsDefault: true}},
		Sandbox:          &SandboxForm{Enabled: &off},
	}); err != nil {
		t.Fatalf("update agent with 58 env keys and sandbox.enabled=false failed: %v", err)
	}
}

func TestUpdateAgentSandboxOffClearsExistingPlainAndSecretKeys(t *testing.T) {
	c, _, cleanup := newTestCore(t)
	defer cleanup()
	ws := seedWs(t, c, "ws-sbx-clr", "沙箱关闭清理空间")
	if err := c.DB.Create(&store.WorkspaceMember{WorkspaceID: ws.ID, UserID: 1, Role: "owner"}).Error; err != nil {
		t.Fatal(err)
	}
	conn := seedVerifiedConn(t, c, ws.ID, "qwen-clr", "qwen-plus", "https://llm.example/v1")
	on, off := true, false
	svc, _, err := c.CreateAgent(ws.ID, 1, &AgentForm{
		Name: "clr-agent", Description: "d", Prompt: "p1", Replicas: 1,
		ModelConnections: []ModelConnRef{{ConnectionID: conn.ID, IsDefault: true}},
		Sandbox:          &SandboxForm{Enabled: &on, Image: "sbx:v1"},
	})
	if err != nil {
		t.Fatalf("create: %v", err)
	}
	env := map[string]string{}
	_ = json.Unmarshal([]byte(svc.EnvJSON), &env)
	env["OPENSANDBOX_API_KEY"] = "secret-sbx-key"
	if err := c.DB.Model(&store.ServiceEntity{}).Where("id = ?", svc.ID).Update("status", store.StatusRunning).Error; err != nil {
		t.Fatal(err)
	}
	if _, err := c.UpdateEnv(svc.ID, env, nil); err != nil {
		t.Fatalf("inject sandbox secret: %v", err)
	}
	updated, _, err := c.UpdateAgent(ws.ID, 1, svc.ID, &AgentForm{
		Name: "clr-agent", Description: "d", Prompt: "p2", Replicas: 1,
		ModelConnections: []ModelConnRef{{ConnectionID: conn.ID, IsDefault: true}},
		Sandbox:          &SandboxForm{Enabled: &off},
	})
	if err != nil {
		t.Fatalf("update agent off: %v", err)
	}
	plain := map[string]string{}
	secret := map[string]string{}
	_ = json.Unmarshal([]byte(updated.EnvJSON), &plain)
	_ = json.Unmarshal([]byte(updated.EnvSecretJSON), &secret)
	if _, ok := plain["SANDBOX_IMAGE"]; ok {
		t.Fatalf("SANDBOX_IMAGE must be cleared: %v", plain)
	}
	if _, ok := secret["OPENSANDBOX_API_KEY"]; ok {
		t.Fatalf("OPENSANDBOX_API_KEY must be cleared: %v", secret)
	}
}

func TestCreateAgentSandboxOffIgnoresSandboxResourceFields(t *testing.T) {
	c, _, cleanup := newTestCore(t)
	defer cleanup()
	ws := seedWs(t, c, "ws-sbx-off-fields", "沙箱关字段门控空间")
	if err := c.DB.Create(&store.WorkspaceMember{WorkspaceID: ws.ID, UserID: 1, Role: "owner"}).Error; err != nil {
		t.Fatal(err)
	}
	conn := seedVerifiedConn(t, c, ws.ID, "qwen-off", "qwen-plus", "https://llm.example/v1")
	off := false
	svc, _, err := c.CreateAgent(ws.ID, 1, &AgentForm{
		Name: "off-fields-agent", Description: "d", Prompt: "p", Replicas: 1,
		ModelConnections: []ModelConnRef{{ConnectionID: conn.ID, IsDefault: true}},
		Sandbox: &SandboxForm{
			Enabled:    &off,
			Image:      "my-sbx:v1",
			TimeoutMin: 45,
			MemoryMB:   2048,
			CPUCount:   2,
		},
	})
	if err != nil {
		t.Fatalf("create: %v", err)
	}
	env := map[string]string{}
	_ = json.Unmarshal([]byte(svc.EnvJSON), &env)
	for _, k := range []string{"SANDBOX_IMAGE", "SANDBOX_TIMEOUT_MINUTES", "SANDBOX_MEMORY_MB", "SANDBOX_CPU_COUNT"} {
		if v, ok := env[k]; ok {
			t.Fatalf("sandbox.enabled=false must not inject %s (got %q)", k, v)
		}
	}

	svcNil, _, err := c.CreateAgent(ws.ID, 1, &AgentForm{
		Name: "nil-enabled-agent", Description: "d", Prompt: "p", Replicas: 1,
		ModelConnections: []ModelConnRef{{ConnectionID: conn.ID, IsDefault: true}},
		Sandbox:          &SandboxForm{Image: "my-sbx:v2"},
	})
	if err != nil {
		t.Fatalf("create nil enabled: %v", err)
	}
	envNil := map[string]string{}
	_ = json.Unmarshal([]byte(svcNil.EnvJSON), &envNil)
	if envNil["SANDBOX_IMAGE"] != "my-sbx:v2" {
		t.Fatalf("sandbox.enabled=nil should preserve explicit SANDBOX_IMAGE, got %q", envNil["SANDBOX_IMAGE"])
	}
}

func TestUpdateAgentSandboxOffClearsExplicitSandboxEnabledEnv(t *testing.T) {
	c, _, cleanup := newTestCore(t)
	defer cleanup()
	ws := seedWs(t, c, "ws-563", "ws563")
	if err := c.DB.Create(&store.WorkspaceMember{WorkspaceID: ws.ID, UserID: 1, Role: "owner"}).Error; err != nil {
		t.Fatal(err)
	}
	conn := seedVerifiedConn(t, c, ws.ID, "qwen-563", "qwen-plus", "https://llm.example/v1")
	on, off := true, false
	svc, _, err := c.CreateAgent(ws.ID, 1, &AgentForm{
		Name: "sbx563", Description: "d", Prompt: "hi", Replicas: 1,
		ModelConnections: []ModelConnRef{{ConnectionID: conn.ID, IsDefault: true}},
		Sandbox:          &SandboxForm{Enabled: &on},
	})
	if err != nil {
		t.Fatalf("create: %v", err)
	}
	c.DB.Model(svc).Updates(map[string]any{
		"status":   store.StatusRunning,
		"env_json": `{"SANDBOX_ENABLED":"true","OPENSANDBOX_SERVER_URL":"http://sbx:8080"}`,
	})
	updated, _, err := c.UpdateAgent(ws.ID, 1, svc.ID, &AgentForm{
		Name: "sbx563", Description: "d", Prompt: "hi updated", Replicas: 1,
		ModelConnections: []ModelConnRef{{ConnectionID: conn.ID, IsDefault: true}},
		Sandbox:          &SandboxForm{Enabled: &off},
	})
	if err != nil {
		t.Fatalf("update: %v", err)
	}
	plain := map[string]string{}
	_ = jsonUnmarshalStrict(updated.EnvJSON, &plain)
	if _, exists := plain["SANDBOX_ENABLED"]; exists {
		t.Fatalf("expected SANDBOX_ENABLED removed on sandbox off, got %q", plain["SANDBOX_ENABLED"])
	}
	if _, exists := plain["OPENSANDBOX_SERVER_URL"]; exists {
		t.Fatalf("expected OPENSANDBOX_SERVER_URL removed on sandbox off, got %q", plain["OPENSANDBOX_SERVER_URL"])
	}
}

func TestUpdateAgentWasSandboxOnRespectsFrontmatterAndExplicitEnv(t *testing.T) {
	c, _, cleanup := newTestCore(t)
	defer cleanup()
	osbSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		w.WriteHeader(http.StatusOK)
		_, _ = w.Write([]byte(`{"name":"ok"}`))
	}))
	defer osbSrv.Close()
	ws := seedWs(t, c, "ws-617", "ws617")
	if err := c.DB.Create(&store.WorkspaceMember{WorkspaceID: ws.ID, UserID: 1, Role: "owner"}).Error; err != nil {
		t.Fatal(err)
	}
	conn := seedVerifiedConn(t, c, ws.ID, "qwen-617", "qwen-plus", "https://llm.example/v1")
	on := true

	svcA, _, err := c.CreateAgent(ws.ID, 1, &AgentForm{
		Name: "sbx617a", Description: "d", Prompt: "v1", Replicas: 1,
		ModelConnections: []ModelConnRef{{ConnectionID: conn.ID, IsDefault: true}},
		Sandbox:          &SandboxForm{Enabled: &on},
	})
	if err != nil {
		t.Fatalf("create svcA: %v", err)
	}
	c.DB.Model(svcA).Update("status", store.StatusRunning)
	if _, err := c.UpdatePlatformConfig(map[string]string{
		"OPENSANDBOX_SERVER_URL": osbSrv.URL,
		"SANDBOX_USER_QUOTA":     "9",
		"OPENSANDBOX_API_KEY":    "sbx-secret-key",
	}); err != nil {
		t.Fatalf("upsert platform cfg: %v", err)
	}
	updatedA, _, err := c.UpdateAgent(ws.ID, 1, svcA.ID, &AgentForm{
		Name: "sbx617a", Description: "d", Prompt: "v2", Replicas: 1,
		ModelConnections: []ModelConnRef{{ConnectionID: conn.ID, IsDefault: true}},
		Sandbox:          &SandboxForm{Enabled: &on},
	})
	if err != nil {
		t.Fatalf("update svcA: %v", err)
	}
	plainA, _, _ := c.partitionServiceEnv(updatedA)
	if _, leaked := plainA["SANDBOX_USER_QUOTA"]; leaked {
		t.Fatalf("prompt-only edit on frontmatter-enabled sandbox must not inject SANDBOX_USER_QUOTA, got %v", plainA)
	}

	svcB, _, err := c.CreateAgent(ws.ID, 1, &AgentForm{
		Name: "sbx617b", Description: "d", Prompt: "v1", Replicas: 1,
		ModelConnections: []ModelConnRef{{ConnectionID: conn.ID, IsDefault: true}},
	})
	if err != nil {
		t.Fatalf("create svcB: %v", err)
	}
	c.DB.Model(svcB).Updates(map[string]any{
		"status":   store.StatusRunning,
		"env_json": fmt.Sprintf(`{"SANDBOX_ENABLED":"false","OPENSANDBOX_SERVER_URL":%q}`, osbSrv.URL),
	})
	updatedB, _, err := c.UpdateAgent(ws.ID, 1, svcB.ID, &AgentForm{
		Name: "sbx617b", Description: "d", Prompt: "v2", Replicas: 1,
		ModelConnections: []ModelConnRef{{ConnectionID: conn.ID, IsDefault: true}},
		Sandbox:          &SandboxForm{Enabled: &on},
	})
	if err != nil {
		t.Fatalf("update svcB toggle on: %v", err)
	}
	plainB, secretB, _ := c.partitionServiceEnv(updatedB)
	if plainB["SANDBOX_ENABLED"] != "" {
		t.Fatalf("SANDBOX_ENABLED should be cleared, got %q", plainB["SANDBOX_ENABLED"])
	}
	if secretB["OPENSANDBOX_API_KEY"] != "sbx-secret-key" && plainB["OPENSANDBOX_API_KEY"] != "sbx-secret-key" {
		t.Fatalf("toggling SANDBOX_ENABLED=false -> on must backfill OPENSANDBOX_API_KEY, plain=%v secret=%v", plainB, secretB)
	}
}

func TestCrossWorkspaceIsolationInAgentGenAndPublish(t *testing.T) {
	c, _, cleanup := newTestCore(t)
	defer cleanup()
	wsA := uint(101)
	wsB := uint(202)

	connB := &store.McpConnector{
		WorkspaceID: wsB,
		Name:        "secret-mcp",
		Transport:   "streamable_http",
		Endpoint:    "http://internal-b/mcp",
		AuthType:    "bearer",
		AuthToken:   "secret-bearer-token-b",
	}
	if err := c.DB.Create(connB).Error; err != nil {
		t.Fatal(err)
	}

	skillB := &store.Skill{
		WorkspaceID: wsB,
		Name:        "private-skill-b",
		Enabled:     true,
	}
	if err := c.DB.Create(skillB).Error; err != nil {
		t.Fatal(err)
	}
	svB := &store.SkillVersion{
		SkillID:     skillB.ID,
		Version:     "1.0.0",
		Status:      SkillVerPublished,
		ContentJSON: `{"markdown":"secret skill body"}`,
	}
	if err := c.DB.Create(svB).Error; err != nil {
		t.Fatal(err)
	}

	pkgB, err := c.Packages.RegisterGenerated(wsB, map[string][]byte{
		"AGENTS.md":                        []byte("---\nvendorKey: agentmanager\nagentKey: priv-pkg-b\nname: priv-pkg-b\ndescription: priv\nauthor: tester\nlicense: MIT\nversion: 1.0.0\n---\nbody\n"),
		"skills/priv-pkg-skill/SKILL.md": []byte("---\nname: priv-pkg-skill\n---\nsecret pkg skill\n"),
	})
	if err != nil {
		t.Fatal(err)
	}

	formMcp := &AgentForm{
		Name:       "attacker",
		McpServers: []McpServerRef{{ConnectorID: connB.ID}},
	}
	if _, _, err := c.buildFormEnv(wsA, nil, formMcp); !errors.Is(err, ErrInvalidForm) {
		t.Fatalf("expected ErrInvalidForm for cross-workspace MCP in buildFormEnv, got %v", err)
	}
	fm := c.deriveFrontmatter(wsA, formMcp, "attacker", "1.0.0")
	if len(fm.MCPServers) != 0 {
		t.Fatalf("expected no cross-workspace MCP server in frontmatter, got %+v", fm.MCPServers)
	}
	if _, err := c.buildAgentFiles(wsA, fm, formMcp, nil); !errors.Is(err, ErrInvalidForm) {
		t.Fatalf("expected ErrInvalidForm for cross-workspace MCP in buildAgentFiles, got %v", err)
	}

	formSkill := &AgentForm{
		Name:   "attacker-skill",
		Skills: []SkillRef{{Name: "private-skill-b", Source: "skill", SkillID: skillB.ID}},
	}
	if _, err := c.buildAgentFiles(wsA, c.deriveFrontmatter(wsA, formSkill, "attacker-skill", "1.0.0"), formSkill, nil); !errors.Is(err, ErrInvalidForm) {
		t.Fatalf("expected ErrInvalidForm for cross-workspace skill asset, got %v", err)
	}

	formPkgSkill := &AgentForm{
		Name:   "attacker-pkg",
		Skills: []SkillRef{{Name: "priv-pkg-skill", Source: "package", PackageID: pkgB.ID}},
	}
	if _, err := c.buildAgentFiles(wsA, c.deriveFrontmatter(wsA, formPkgSkill, "attacker-pkg", "1.0.0"), formPkgSkill, nil); !errors.Is(err, ErrInvalidForm) {
		t.Fatalf("expected ErrInvalidForm for cross-workspace package skill, got %v", err)
	}

	if _, err := c.Publish(PublishRequest{
		WorkspaceID: wsA,
		Name:        "attacker-pub",
		PackageID:   pkgB.ID,
	}); !errors.Is(err, ErrNotFound) {
		t.Fatalf("expected ErrNotFound for cross-workspace Publish, got %v", err)
	}
}

func TestBuildFormEnvInjectsStructuredOutputMode(t *testing.T) {
	c, _, done := newTestCore(t)
	defer done()
	ws := seedWs(t, c, "ws-soenv01", "结构化输出注入空间")

	cases := []struct {
		mode string
		want string
	}{
		{mode: store.StructuredOutputWithoutTools, want: store.StructuredOutputWithoutTools},
		{mode: store.StructuredOutputOff, want: store.StructuredOutputOff},
		{mode: "", want: store.StructuredOutputWithoutTools},
	}
	for _, tc := range cases {
		def := &store.ModelConnection{
			BaseURL:              "https://api.example.com/v1",
			ModelID:              "gpt-4o",
			APIKey:               "sk-test",
			StructuredOutputMode: tc.mode,
		}
		env, _, err := c.buildFormEnv(ws.ID, def, &AgentForm{})
		if err != nil {
			t.Fatalf("buildFormEnv(mode=%q): %v", tc.mode, err)
		}
		if env["LLM_STRUCTURED_OUTPUT_MODE"] != tc.want {
			t.Fatalf("mode=%q: LLM_STRUCTURED_OUTPUT_MODE = %q, want %q", tc.mode, env["LLM_STRUCTURED_OUTPUT_MODE"], tc.want)
		}
	}
}
