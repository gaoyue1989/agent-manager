// U5（sandbox-pool-opensandbox-design §9.1）：OpenSandbox 管理面代理单测。
// httptest 模拟上游七端点：方法/路径/body/APIKey 透传断言；错误映射矩阵（501→503、
// 401→502、429/5xx 透传、上游超时/不可达→502）；createPool 校验矩阵与预设模板（d18）；
// console 只读过滤（metadata.service ∈ ws 服务集合）；管理操作写审计行（PlatformConfigEvent
// 同款先例，governance recordAudit 通路）。
package service

import (
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"

	"agent-manager/backend/internal/k8s/k8sfake"
	"agent-manager/backend/internal/store"
)

// recReq 上游收到的单次请求记录。
type recReq struct {
	Method string
	Path   string
	Body   string
	APIKey string
}

// upstreamHarness httptest 模拟上游 + 请求记录。
type upstreamHarness struct {
	srv  *httptest.Server
	mu   sync.Mutex
	Reqs []recReq
}

// handle 包装 handler：先记录再委托。
func (h *upstreamHarness) handle(fn func(w http.ResponseWriter, r *http.Request, got recReq)) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		body := ""
		if r.Body != nil {
			b, _ := io.ReadAll(io.LimitReader(r.Body, 1<<20))
			body = string(b)
		}
		got := recReq{Method: r.Method, Path: r.URL.RequestURI(), Body: body, APIKey: r.Header.Get("OPEN-SANDBOX-API-KEY")}
		h.mu.Lock()
		h.Reqs = append(h.Reqs, got)
		h.mu.Unlock()
		fn(w, r, got)
	}
}

// newProxyCore 组装：sqlite core（含 fake K8s 句柄）+ platform_config 指向 httptest 上游。
func newProxyCore(t *testing.T, extra map[string]string) (*Core, *k8sfake.FakeK8s, *upstreamHarness, func()) {
	t.Helper()
	core, fk, done := newTestCore(t)
	h := &upstreamHarness{}
	h.srv = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusTeapot) // 未注册路由兜底：测试应显式声明各端点行为
	}))
	values := map[string]string{
		"OPENSANDBOX_SERVER_URL": strings.TrimPrefix(h.srv.URL, "http://"),
		"OPENSANDBOX_API_KEY":    "sk-upstream-test",
	}
	for k, v := range extra {
		values[k] = v
	}
	if _, err := core.UpdatePlatformConfig(values); err != nil {
		t.Fatal(err)
	}
	return core, fk, h, func() { h.srv.Close(); done() }
}

// statusWithBody 按路径前缀路由到固定 (status, body)（有序切片：前缀最长优先，防 map 序随机）。
func statusWithBody(routes map[string]func() (int, string)) http.HandlerFunc {
	prefixes := make([]string, 0, len(routes))
	for p := range routes {
		prefixes = append(prefixes, p)
	}
	// 降序排列：长前缀先匹配（/v1/pools/impl 优先于 /v1/pools）
	for i := 0; i < len(prefixes); i++ {
		for j := i + 1; j < len(prefixes); j++ {
			if len(prefixes[j]) > len(prefixes[i]) {
				prefixes[i], prefixes[j] = prefixes[j], prefixes[i]
			}
		}
	}
	return func(w http.ResponseWriter, r *http.Request) {
		uri := r.URL.RequestURI()
		for _, p := range prefixes {
			if strings.HasPrefix(uri, p) {
				code, body := routes[p]()
				w.WriteHeader(code)
				_, _ = w.Write([]byte(body))
				return
			}
		}
		w.WriteHeader(http.StatusNotFound)
	}
}

// auditKinds 读取治理审计行（service_id=0）的 kind 列表。
func auditKinds(t *testing.T, c *Core) []string {
	t.Helper()
	var rows []store.ServiceEvent
	if err := c.DB.Where("service_id = 0").Order("id ASC").Find(&rows).Error; err != nil {
		t.Fatal(err)
	}
	kinds := []string{}
	for _, r := range rows {
		var parsed map[string]interface{}
		if err := json.Unmarshal([]byte(r.Reason), &parsed); err != nil {
			t.Fatalf("audit reason not json: %v (%s)", err, r.Reason)
		}
		if k, ok := parsed["kind"].(string); ok {
			kinds = append(kinds, k)
		}
	}
	return kinds
}

const (
	presetLegacyArgs  = "/opt/opensandbox/task-executor -listen-addr=0.0.0.0:5758 -log-dir=/tmp"
	presetWrapperArgs = "W=/usr/local/bin/skillsync-launcher.sh; [ -x \"$W\" ] || W=\"\"; exec $W /opt/opensandbox/task-executor -listen-addr=0.0.0.0:5758 -log-dir=/tmp"
)

type presetEnv struct {
	Name  string `json:"name"`
	Value string `json:"value"`
}

type presetMainContainer struct {
	Name  string      `json:"name"`
	Image string      `json:"image"`
	Args  []string    `json:"args"`
	Env   []presetEnv `json:"env"`
}

type presetInitContainer struct {
	Name  string `json:"name"`
	Image string `json:"image"`
}

type presetTemplate struct {
	Main           presetMainContainer
	InitContainers []presetInitContainer
	Volumes        []map[string]interface{}
	Tolerations    []map[string]interface{}
}

// parsePresetTemplate 解析 POST /v1/pools 请求 body 的 template.spec。
func parsePresetTemplate(t *testing.T, body string) presetTemplate {
	t.Helper()
	var payload struct {
		Template struct {
			Spec struct {
				Containers     []presetMainContainer    `json:"containers"`
				InitContainers []presetInitContainer    `json:"initContainers"`
				Volumes        []map[string]interface{} `json:"volumes"`
				Tolerations    []map[string]interface{} `json:"tolerations"`
			} `json:"spec"`
		} `json:"template"`
	}
	if err := json.Unmarshal([]byte(body), &payload); err != nil {
		t.Fatalf("payload not json: %v", err)
	}
	spec := payload.Template.Spec
	if len(spec.Containers) != 1 || spec.Containers[0].Name != sandboxPresetMainContainer {
		t.Fatalf("main container = %+v", spec.Containers)
	}
	return presetTemplate{Main: spec.Containers[0], InitContainers: spec.InitContainers,
		Volumes: spec.Volumes, Tolerations: spec.Tolerations}
}

const poolsJSON = `{"items":[{"name":"pool-a","capacitySpec":{"bufferMin":1,"bufferMax":2,"poolMin":1,"poolMax":3},"status":{"total":2,"allocated":1,"available":1,"revision":"r1"}}]}`
const sandboxPageJSON = `{"items":[{"id":"sb-1","status":{"state":"Running"},"metadata":{"service":"oaf-a","session_id":"s1"},"expiresAt":"2026-11-07T15:00:00Z","createdAt":"2026-11-07T14:00:00Z"}],"pagination":{"page":1,"pageSize":1,"totalItems":3,"totalPages":3,"hasNextPage":false}}`

// TestSandboxProxySevenEndpoints 七端点 happy path：方法/路径/body/APIKey 透传断言。
func TestSandboxProxySevenEndpoints(t *testing.T) {
	core, _, h, done := newProxyCore(t, nil)
	defer done()
	seedWsService(t, core, 1, "oaf-demo")

	h.srv.Config.Handler = h.handle(func(w http.ResponseWriter, r *http.Request, got recReq) {
		switch {
		case r.Method == http.MethodGet && r.URL.Path == "/v1/pools":
			w.WriteHeader(http.StatusOK)
			_, _ = w.Write([]byte(poolsJSON))
		case r.Method == http.MethodGet && r.URL.Path == "/v1/pools/oaf-demo-pool":
			w.WriteHeader(http.StatusOK)
			_, _ = w.Write([]byte(`{"name":"oaf-demo-pool","capacitySpec":{"bufferMin":1,"bufferMax":2,"poolMin":1,"poolMax":3}}`))
		case r.Method == http.MethodPost && r.URL.Path == "/v1/pools":
			w.WriteHeader(http.StatusCreated)
			_, _ = w.Write([]byte(`{"name":"oaf-demo-pool"}`))
		case r.Method == http.MethodPut && r.URL.Path == "/v1/pools/oaf-demo-pool":
			w.WriteHeader(http.StatusOK)
			_, _ = w.Write([]byte(`{"name":"oaf-demo-pool"}`))
		case r.Method == http.MethodDelete && r.URL.Path == "/v1/pools/oaf-demo-pool":
			w.WriteHeader(http.StatusNoContent)
		case r.Method == http.MethodGet && r.URL.Path == "/v1/sandboxes":
			w.WriteHeader(http.StatusOK)
			_, _ = w.Write([]byte(sandboxPageJSON))
		case r.Method == http.MethodDelete && r.URL.Path == "/v1/sandboxes/sb-1":
			w.WriteHeader(http.StatusNoContent)
		default:
			w.WriteHeader(http.StatusNotFound)
		}
	})

	// GET /v1/pools
	if _, err := core.AdminSandboxPools(); err != nil {
		t.Fatalf("list pools: %v", err)
	}
	// GET /v1/pools/{name}
	if _, err := core.AdminGetSandboxPool("oaf-demo-pool"); err != nil {
		t.Fatalf("get pool: %v", err)
	}
	// POST /v1/pools（显式 image）
	in := CreateSandboxPoolInput{
		Name: "oaf-demo-pool", Image: "img-x:1",
		CapacitySpec: SandboxCapacitySpec{BufferMin: 1, BufferMax: 2, PoolMin: 1, PoolMax: 3},
	}
	if _, err := core.AdminCreateSandboxPool(in, 7); err != nil {
		t.Fatalf("create pool: %v", err)
	}
	// PUT /v1/pools/{name}（仅 capacitySpec）
	if _, err := core.AdminUpdateSandboxPool("oaf-demo-pool", UpdateSandboxPoolInput{
		CapacitySpec: SandboxCapacitySpec{BufferMin: 2, BufferMax: 3, PoolMin: 2, PoolMax: 4},
	}, 7); err != nil {
		t.Fatalf("update pool: %v", err)
	}
	// DELETE /v1/pools/{name}
	if err := core.AdminDeleteSandboxPool("oaf-demo-pool", 7); err != nil {
		t.Fatalf("delete pool: %v", err)
	}
	// GET /v1/sandboxes?state=&page=&pageSize=
	if _, err := core.AdminListSandboxes("Running", 2, 50); err != nil {
		t.Fatalf("list sandboxes: %v", err)
	}
	// DELETE /v1/sandboxes/{id}
	if err := core.AdminDeleteSandbox("sb-1", 7); err != nil {
		t.Fatalf("delete sandbox: %v", err)
	}

	h.mu.Lock()
	reqCount := len(h.Reqs)
	h.mu.Unlock()
	if reqCount != 7 {
		t.Fatalf("upstream requests = %d, want 7", reqCount)
	}
	// summary：pools Σavailable/allocated + Running totalItems（先解锁再打上游，防 harness 锁死锁）
	sum, err := core.AdminSandboxSummary()
	if err != nil {
		t.Fatalf("summary: %v", err)
	}
	if sum.Pools != 1 || sum.WarmAvailable != 1 || sum.Allocated != 1 || sum.RunningSandboxes != 3 {
		t.Fatalf("summary = %+v", sum)
	}
	h.mu.Lock()
	defer h.mu.Unlock()
	for i, got := range h.Reqs {
		if got.APIKey != "sk-upstream-test" {
			t.Fatalf("req[%d] API key header missing/wrong: %q", i, got.APIKey)
		}
	}
	// POST body：name/template/capacitySpec；评审 d7 —— recycleStrategy 不是上游请求字段，不得出现
	createBody := h.Reqs[2]
	if createBody.Method != http.MethodPost || createBody.Path != "/v1/pools" {
		t.Fatalf("create path = %s %s", createBody.Method, createBody.Path)
	}
	var payload map[string]interface{}
	if err := json.Unmarshal([]byte(createBody.Body), &payload); err != nil {
		t.Fatalf("create body not json: %v", err)
	}
	if payload["name"] != "oaf-demo-pool" {
		t.Fatalf("create body name = %v", payload["name"])
	}
	if _, ok := payload["recycleStrategy"]; ok {
		t.Fatal("create body must not carry recycleStrategy (d7: upstream ignores it silently)")
	}
	if _, ok := payload["template"]; !ok {
		t.Fatal("create body must carry preset template")
	}
	// PUT body：仅 capacitySpec
	var putBody map[string]interface{}
	if err := json.Unmarshal([]byte(h.Reqs[3].Body), &putBody); err != nil {
		t.Fatalf("put body not json: %v", err)
	}
	if len(putBody) != 1 || putBody["capacitySpec"] == nil {
		t.Fatalf("put body must be capacitySpec-only, got %v", putBody)
	}
	// 列表查询串翻译为上游 page/pageSize（评审 d15：limit/offset 上游不存在）
	listPath := h.Reqs[5].Path
	if !strings.Contains(listPath, "state=Running") || !strings.Contains(listPath, "page=2") || !strings.Contains(listPath, "pageSize=50") {
		t.Fatalf("list query not translated to page/pageSize: %s", listPath)
	}
}

// TestSandboxProxyPresetTemplate 预设模板生成（d18：官方 sample 全量复刻，image 参数只换主容器镜像）。
func TestSandboxProxyPresetTemplate(t *testing.T) {
	// recycleStrategy 枚举校验（设计 §5.2，黑盒第 1 轮实锤契约偏差）：
	// 合法值（Delete/Restart/Noop/缺省）接受但不透传上游；非法值 400
	{
		core, _, h, done := newProxyCore(t, nil)
		defer done()
		seedWsService(t, core, 1, "oaf-demo")
		h.srv.Config.Handler = h.handle(func(w http.ResponseWriter, r *http.Request, got recReq) {
			w.WriteHeader(http.StatusCreated)
			_, _ = w.Write([]byte(`{"name":"oaf-demo-pool"}`))
		})
		for _, strategy := range []string{"", "Delete", "Restart", "Noop"} {
			if _, err := core.AdminCreateSandboxPool(CreateSandboxPoolInput{
				Name: "oaf-demo-pool", RecycleStrategy: strategy,
				CapacitySpec: SandboxCapacitySpec{BufferMin: 1, BufferMax: 2, PoolMin: 1, PoolMax: 3},
			}, 0); err != nil {
				t.Fatalf("recycleStrategy %q 应合法: %v", strategy, err)
			}
		}
		// 合法值不透传上游：转发 body 不含 recycleStrategy 键（d7：上游 CreatePoolRequest 不收）
		if strings.Contains(h.Reqs[0].Body, "recycleStrategy") {
			t.Fatalf("合法 recycleStrategy 不应透传上游: %s", h.Reqs[0].Body)
		}
		if _, err := core.AdminCreateSandboxPool(CreateSandboxPoolInput{
			Name: "oaf-demo-pool", RecycleStrategy: "Bogus",
			CapacitySpec: SandboxCapacitySpec{BufferMin: 1, BufferMax: 2, PoolMin: 1, PoolMax: 3},
		}, 0); !errors.Is(err, ErrInvalidForm) {
			t.Fatalf("recycleStrategy Bogus 应 400 ErrInvalidForm, got %v", err)
		}
	}
	// image 缺省 → 取平台默认 SANDBOX_IMAGE；三处镜像（主容器 + 两个 initContainer）按入参
	// 替换，空 = 内置 installer 缺省；DisableSyncd=true 时模板其余字段与官方 sample 逐字段一致
	core, _, h, done := newProxyCore(t, map[string]string{"SANDBOX_IMAGE": "reg.example.com/ci:v9"})
	defer done()
	seedWsService(t, core, 1, "oaf-demo")
	h.srv.Config.Handler = h.handle(func(w http.ResponseWriter, r *http.Request, got recReq) {
		w.WriteHeader(http.StatusCreated)
		_, _ = w.Write([]byte(`{"name":"oaf-demo-pool"}`))
	})
	capSpec := SandboxCapacitySpec{BufferMin: 1, BufferMax: 2, PoolMin: 1, PoolMax: 3}
	cases := []struct {
		in                          CreateSandboxPoolInput
		wantMain, wantTE, wantExecd string
	}{
		{CreateSandboxPoolInput{Name: "oaf-demo-pool", DisableSyncd: true, CapacitySpec: capSpec},
			"reg.example.com/ci:v9", sandboxPresetTaskExecutorImage, sandboxPresetExecdImage},
		{CreateSandboxPoolInput{Name: "oaf-demo-pool", Image: "custom:2", DisableSyncd: true, CapacitySpec: capSpec},
			"custom:2", sandboxPresetTaskExecutorImage, sandboxPresetExecdImage},
		{CreateSandboxPoolInput{Name: "oaf-demo-pool", TaskExecutorImage: "reg.local/te:v9", ExecdImage: "reg.local/execd:v9",
			DisableSyncd: true, CapacitySpec: capSpec},
			"reg.example.com/ci:v9", "reg.local/te:v9", "reg.local/execd:v9"},
	}
	for _, tc := range cases {
		if _, err := core.AdminCreateSandboxPool(tc.in, 0); err != nil {
			t.Fatal(err)
		}
	}
	h.mu.Lock()
	defer h.mu.Unlock()
	if len(h.Reqs) != len(cases) {
		t.Fatalf("requests = %d", len(h.Reqs))
	}
	// 官方 sample 三要素：task-executor 监听命令 / SANDBOX_MAIN_CONTAINER+EXECD_ENVS+EXECD env / installer×2
	assertPreset := func(t *testing.T, body, wantMain, wantTE, wantExecd string) {
		t.Helper()
		tpl := parsePresetTemplate(t, body)
		main := tpl.Main
		if main.Image != wantMain {
			t.Fatalf("main image = %q, want %q", main.Image, wantMain)
		}
		if len(main.Args) != 1 || main.Args[0] != presetLegacyArgs {
			t.Fatalf("main args must stay exact official sample literal, got %v", main.Args)
		}
		envs := map[string]string{}
		for _, e := range main.Env {
			envs[e.Name] = e.Value
		}
		if len(main.Env) != 3 {
			t.Fatalf("main container env = %d, want 3 fixed entries: %+v", len(main.Env), main.Env)
		}
		for _, k := range []string{"SANDBOX_MAIN_CONTAINER", "EXECD_ENVS", "EXECD"} {
			if envs[k] == "" {
				t.Fatalf("main container env missing %s (d18: official sample fields must be replicated)", k)
			}
		}
		if len(tpl.InitContainers) != 2 {
			t.Fatalf("initContainers = %d, want 2 (task-executor-installer + execd-installer)", len(tpl.InitContainers))
		}
		initImages := map[string]string{}
		for _, ic := range tpl.InitContainers {
			initImages[ic.Name] = ic.Image
		}
		if got := initImages["task-executor-installer"]; got != wantTE {
			t.Fatalf("task-executor installer image = %q, want %q", got, wantTE)
		}
		if got := initImages["execd-installer"]; got != wantExecd {
			t.Fatalf("execd installer image = %q, want %q", got, wantExecd)
		}
		if len(tpl.Volumes) < 3 {
			t.Fatalf("volumes = %d, want 3 (emptyDir trio)", len(tpl.Volumes))
		}
		if len(tpl.Tolerations) == 0 {
			t.Fatal("tolerations missing (official sample)")
		}
	}
	for i, tc := range cases {
		assertPreset(t, h.Reqs[i].Body, tc.wantMain, tc.wantTE, tc.wantExecd)
	}
}

// TestSandboxProxyPoolSyncdDefaultOn 技能同步默认开启两态（skills-syncd §11）：绑定服务的新建池
// 缺省注入 BASE_URL/INTERVAL 两键 + commandWrapper（只经上游 API，不依赖任何 K8s 对象）；
// DisableSyncd=true → 模板逐字段与历史形态一致（显式关闭 = 完全旧行为，可回滚）；
// 审计 syncd 两态留痕。
func TestSandboxProxyPoolSyncdDefaultOn(t *testing.T) {
	core, _, h, done := newProxyCore(t, nil)
	defer done()
	seedWsService(t, core, 1, "oaf-demo")
	h.srv.Config.Handler = h.handle(func(w http.ResponseWriter, r *http.Request, got recReq) {
		w.WriteHeader(http.StatusCreated)
		_, _ = w.Write([]byte(`{"name":"oaf-demo-pool"}`))
	})
	capSpec := SandboxCapacitySpec{BufferMin: 1, BufferMax: 2, PoolMin: 1, PoolMax: 3}
	if _, err := core.AdminCreateSandboxPool(CreateSandboxPoolInput{Name: "oaf-demo-pool", CapacitySpec: capSpec}, 0); err != nil {
		t.Fatal(err)
	}
	if _, err := core.AdminCreateSandboxPool(CreateSandboxPoolInput{Name: "oaf-demo-pool", CapacitySpec: capSpec, DisableSyncd: true}, 0); err != nil {
		t.Fatal(err)
	}

	// 1) 新缺省：两键派生 + wrapper
	main := parsePresetTemplate(t, h.Reqs[0].Body).Main
	if len(main.Args) != 1 || main.Args[0] != presetWrapperArgs {
		t.Fatalf("default-on args wrong:\n got %q\nwant %q", main.Args, presetWrapperArgs)
	}
	if len(main.Env) != 5 {
		t.Fatalf("default-on env = %d, want 3 fixed + 2 derived: %+v", len(main.Env), main.Env)
	}
	for i, want := range []presetEnv{
		{"SKILLSYNC_BASE_URL", "http://oaf-demo-svc.test.svc:8100"},
		{"SKILLSYNC_INTERVAL", "1m"},
	} {
		if e := main.Env[3+i]; e != want {
			t.Fatalf("derived env[%d] = %+v, want %+v", 3+i, e, want)
		}
	}
	for _, e := range main.Env {
		if e.Name == skillsyncEnvStoreDir {
			t.Fatalf("default-on must not inject %s (daemon default /skills-store): %+v", skillsyncEnvStoreDir, e)
		}
	}

	// 2) 显式关闭：模板逐字段与历史形态一致
	main = parsePresetTemplate(t, h.Reqs[1].Body).Main
	if len(main.Args) != 1 || main.Args[0] != presetLegacyArgs {
		t.Fatalf("disabled args must stay exact legacy literal, got %q", main.Args)
	}
	if len(main.Env) != 3 {
		t.Fatalf("disabled env = %d, want 3 fixed only: %+v", len(main.Env), main.Env)
	}

	// 审计 syncd 两态：default / disabled
	var rows []store.ServiceEvent
	if err := core.DB.Where("service_id = 0").Order("id ASC").Find(&rows).Error; err != nil {
		t.Fatal(err)
	}
	syncd := []string{}
	for _, r := range rows {
		var parsed map[string]interface{}
		if err := json.Unmarshal([]byte(r.Reason), &parsed); err != nil {
			t.Fatalf("audit reason not json: %v", err)
		}
		if k, _ := parsed["kind"].(string); k == "sandbox.pool.create" {
			m, _ := parsed["syncd"].(string)
			syncd = append(syncd, m)
		}
	}
	if len(syncd) != 2 || syncd[0] != "default" || syncd[1] != "disabled" {
		t.Fatalf("audit syncd modes = %v, want [default disabled]", syncd)
	}
}

// TestSandboxProxyPoolSkillsyncOverrides 建池技能同步三键入参（BASE_URL/INTERVAL/STORE_DIR）：
// 非空值覆盖缺省派生并按 BASE_URL→INTERVAL→STORE_DIR 顺序注入（空值不注入，STORE_DIR
// 缺省由守护 /skills-store 兜底）。
func TestSandboxProxyPoolSkillsyncOverrides(t *testing.T) {
	core, _, h, done := newProxyCore(t, nil)
	defer done()
	seedWsService(t, core, 1, "oaf-demo")
	h.srv.Config.Handler = h.handle(func(w http.ResponseWriter, r *http.Request, got recReq) {
		w.WriteHeader(http.StatusCreated)
		_, _ = w.Write([]byte(`{"name":"oaf-demo-pool"}`))
	})
	in := CreateSandboxPoolInput{
		Name:         "oaf-demo-pool",
		CapacitySpec: SandboxCapacitySpec{BufferMin: 1, BufferMax: 2, PoolMin: 1, PoolMax: 3},
		Skillsync: &SandboxPoolSkillsync{
			BaseURL:  "http://custom-svc.other.svc:9100",
			Interval: "30s",
			StoreDir: "/skills-store-2",
		},
	}
	if _, err := core.AdminCreateSandboxPool(in, 0); err != nil {
		t.Fatal(err)
	}
	h.mu.Lock()
	body := h.Reqs[0].Body
	h.mu.Unlock()
	main := parsePresetTemplate(t, body).Main
	if len(main.Env) != 6 {
		t.Fatalf("env = %d entries, want 3 fixed + 3 skillsync: %+v", len(main.Env), main.Env)
	}
	for i, want := range []presetEnv{
		{"SKILLSYNC_BASE_URL", "http://custom-svc.other.svc:9100"},
		{"SKILLSYNC_INTERVAL", "30s"},
		{"SKILLSYNC_STORE_DIR", "/skills-store-2"},
	} {
		if e := main.Env[3+i]; e != want {
			t.Fatalf("skillsync env[%d] = %+v, want %+v", 3+i, e, want)
		}
	}
}

// publishWithProvision 发布并等待进入 register_failed（供自动建池用例复用）。
func publishWithProvision(t *testing.T, core *Core, fk *k8sfake.FakeK8s, pkgID uint,
	env map[string]string, provision bool, capacity *SandboxCapacitySpec) *store.ServiceEntity {
	t.Helper()
	svc, err := core.Publish(PublishRequest{PackageID: pkgID, Image: "agent-framework:latest", Env: env,
		ProvisionSandboxPool: provision, SandboxPoolCapacity: capacity})
	if err != nil {
		t.Fatalf("publish: %v", err)
	}
	core.DB.Model(&store.ServiceEntity{}).Where("id = ?", svc.ID).Update("cluster_url", "http://127.0.0.1:1")
	_ = fk.SetReady("test", svc.K8sName, 1)
	got := waitForStatus(t, core, svc.ID, store.StatusRegisterFailed)
	return &got
}

// TestSandboxPoolConfigPersistAndList 建池成功即落平台配置行；列表附带 config；容量 PUT
// 同步容量；删除清理配置行。
func TestSandboxPoolConfigPersistAndList(t *testing.T) {
	core, _, h, done := newProxyCore(t, nil)
	defer done()
	seedWsService(t, core, 1, "oaf-demo")
	h.srv.Config.Handler = h.handle(func(w http.ResponseWriter, r *http.Request, got recReq) {
		switch {
		case r.Method == http.MethodPost && r.URL.Path == "/v1/pools":
			w.WriteHeader(http.StatusCreated)
			_, _ = w.Write([]byte(`{"name":"oaf-demo-pool"}`))
		case r.Method == http.MethodGet && r.URL.Path == "/v1/pools":
			w.WriteHeader(http.StatusOK)
			_, _ = w.Write([]byte(`{"items":[{"name":"oaf-demo-pool","capacitySpec":{"bufferMin":1,"bufferMax":2,"poolMin":1,"poolMax":4},"status":{"total":2,"allocated":0,"available":2}}]}`))
		case r.Method == http.MethodPut && r.URL.Path == "/v1/pools/oaf-demo-pool":
			w.WriteHeader(http.StatusOK)
			_, _ = w.Write([]byte(`{"name":"oaf-demo-pool"}`))
		case r.Method == http.MethodDelete && r.URL.Path == "/v1/pools/oaf-demo-pool":
			w.WriteHeader(http.StatusNoContent)
		default:
			w.WriteHeader(http.StatusNotFound)
		}
	})
	capSpec := SandboxCapacitySpec{BufferMin: 1, BufferMax: 2, PoolMin: 1, PoolMax: 4}
	in := CreateSandboxPoolInput{
		Name: "oaf-demo-pool", Image: "sbx:1", TaskExecutorImage: "te:9", ExecdImage: "ex:9",
		CapacitySpec: capSpec,
		Skillsync:    &SandboxPoolSkillsync{Interval: "30s"},
		ExtraEnv:     []SandboxPoolExtraEnv{{Name: "SKILLSYNC_TIMEOUT", Value: "30s"}},
	}
	if _, err := core.AdminCreateSandboxPool(in, 7); err != nil {
		t.Fatal(err)
	}
	var row store.SandboxPoolConfigEntity
	if err := core.DB.Where("name = ?", "oaf-demo-pool").First(&row).Error; err != nil {
		t.Fatal(err)
	}
	if row.Image != "sbx:1" || row.TaskExecutorImage != "te:9" || row.ExecdImage != "ex:9" ||
		row.PoolMin != 1 || row.BufferMin != 1 || row.BufferMax != 2 || row.PoolMax != 4 || row.CreatedBy != 7 {
		t.Fatalf("config row = %+v", row)
	}
	if !strings.Contains(row.SkillsyncJSON, `"interval":"30s"`) || !strings.Contains(row.ExtraEnvJSON, "SKILLSYNC_TIMEOUT") {
		t.Fatalf("config json columns = %q / %q", row.SkillsyncJSON, row.ExtraEnvJSON)
	}

	raw, err := core.AdminSandboxPools()
	if err != nil {
		t.Fatal(err)
	}
	var list struct {
		Items []struct {
			Name   string                 `json:"name"`
			Config *SandboxPoolConfigView `json:"config"`
		} `json:"items"`
	}
	if err := json.Unmarshal(raw, &list); err != nil {
		t.Fatal(err)
	}
	if len(list.Items) != 1 || list.Items[0].Config == nil || list.Items[0].Config.Image != "sbx:1" ||
		list.Items[0].Config.Skillsync == nil || list.Items[0].Config.Skillsync.Interval != "30s" {
		t.Fatalf("list config = %+v", list.Items)
	}

	if _, err := core.AdminUpdateSandboxPool("oaf-demo-pool", UpdateSandboxPoolInput{
		CapacitySpec: SandboxCapacitySpec{BufferMin: 2, BufferMax: 3, PoolMin: 1, PoolMax: 4},
	}, 7); err != nil {
		t.Fatal(err)
	}
	if err := core.DB.Where("name = ?", "oaf-demo-pool").First(&row).Error; err != nil {
		t.Fatal(err)
	}
	if row.BufferMin != 2 || row.BufferMax != 3 {
		t.Fatalf("capacity not synced to config row: %+v", row)
	}

	if err := core.AdminDeleteSandboxPool("oaf-demo-pool", 7); err != nil {
		t.Fatal(err)
	}
	var cnt int64
	if err := core.DB.Model(&store.SandboxPoolConfigEntity{}).Where("name = ?", "oaf-demo-pool").Count(&cnt).Error; err != nil {
		t.Fatal(err)
	}
	if cnt != 0 {
		t.Fatalf("config row must be pruned on delete, got %d", cnt)
	}
}

// TestSandboxPoolUpdateTemplateRecreate 模板编辑：与平台记录一致 = 仅容量 PUT；不同 =
// DELETE + 重新 POST（上游 PUT 只收容量）。
func TestSandboxPoolUpdateTemplateRecreate(t *testing.T) {
	core, _, h, done := newProxyCore(t, nil)
	defer done()
	seedWsService(t, core, 1, "oaf-demo")
	postCount := 0
	h.srv.Config.Handler = h.handle(func(w http.ResponseWriter, r *http.Request, got recReq) {
		switch {
		case r.Method == http.MethodPost && r.URL.Path == "/v1/pools":
			postCount++
			w.WriteHeader(http.StatusCreated)
			_, _ = w.Write([]byte(`{"name":"oaf-demo-pool"}`))
		case r.Method == http.MethodPut && r.URL.Path == "/v1/pools/oaf-demo-pool":
			w.WriteHeader(http.StatusOK)
			_, _ = w.Write([]byte(`{"name":"oaf-demo-pool"}`))
		case r.Method == http.MethodDelete && r.URL.Path == "/v1/pools/oaf-demo-pool":
			w.WriteHeader(http.StatusNoContent)
		default:
			w.WriteHeader(http.StatusNotFound)
		}
	})
	capSpec := SandboxCapacitySpec{BufferMin: 1, BufferMax: 2, PoolMin: 1, PoolMax: 3}
	if _, err := core.AdminCreateSandboxPool(CreateSandboxPoolInput{
		Name: "oaf-demo-pool", Image: "sbx:1", CapacitySpec: capSpec,
	}, 7); err != nil {
		t.Fatal(err)
	}

	// 模板一致（镜像仍 sbx:1）+ 容量变化 → 仅 PUT
	sameTemplate := &SandboxPoolTemplate{Image: "sbx:1"}
	if _, err := core.AdminUpdateSandboxPool("oaf-demo-pool", UpdateSandboxPoolInput{
		CapacitySpec: SandboxCapacitySpec{BufferMin: 2, BufferMax: 2, PoolMin: 1, PoolMax: 3},
		Template:     sameTemplate,
	}, 7); err != nil {
		t.Fatal(err)
	}
	if postCount != 1 {
		t.Fatalf("identical template must not recreate, POST count = %d", postCount)
	}

	// 模板变更 → DELETE + POST，配置行镜像更新
	h.mu.Lock()
	before := len(h.Reqs)
	h.mu.Unlock()
	if _, err := core.AdminUpdateSandboxPool("oaf-demo-pool", UpdateSandboxPoolInput{
		CapacitySpec: capSpec,
		Template:     &SandboxPoolTemplate{Image: "sbx:2", TaskExecutorImage: "te:2", ExecdImage: "ex:2"},
	}, 7); err != nil {
		t.Fatal(err)
	}
	if postCount != 2 {
		t.Fatalf("template change must recreate, POST count = %d", postCount)
	}
	h.mu.Lock()
	reqs := append([]recReq{}, h.Reqs[before:]...)
	h.mu.Unlock()
	sawDelete := false
	for _, req := range reqs {
		if req.Method == http.MethodDelete && req.Path == "/v1/pools/oaf-demo-pool" {
			sawDelete = true
		}
		if req.Method == http.MethodPost {
			tpl := parsePresetTemplate(t, req.Body)
			if tpl.Main.Image != "sbx:2" {
				t.Fatalf("recreated pool image = %q, want sbx:2", tpl.Main.Image)
			}
		}
	}
	if !sawDelete {
		t.Fatal("template change must DELETE old pool before recreate")
	}
	var row store.SandboxPoolConfigEntity
	if err := core.DB.Where("name = ?", "oaf-demo-pool").First(&row).Error; err != nil {
		t.Fatal(err)
	}
	if row.Image != "sbx:2" || row.TaskExecutorImage != "te:2" || row.ExecdImage != "ex:2" {
		t.Fatalf("config row after recreate = %+v", row)
	}
}

// TestSandboxPoolUpdateRecreateCreateFailure 删除旧池成功但新池创建失败 → 配置行清理、
// 错误提示可重试。
func TestSandboxPoolUpdateRecreateCreateFailure(t *testing.T) {
	core, _, h, done := newProxyCore(t, nil)
	defer done()
	seedWsService(t, core, 1, "oaf-demo")
	postCount := 0
	h.srv.Config.Handler = h.handle(func(w http.ResponseWriter, r *http.Request, got recReq) {
		switch {
		case r.Method == http.MethodPost && r.URL.Path == "/v1/pools":
			postCount++
			if postCount == 1 {
				w.WriteHeader(http.StatusCreated)
				_, _ = w.Write([]byte(`{"name":"oaf-demo-pool"}`))
				return
			}
			w.WriteHeader(http.StatusInternalServerError)
			_, _ = w.Write([]byte(`{"message":"boom"}`))
		case r.Method == http.MethodDelete && r.URL.Path == "/v1/pools/oaf-demo-pool":
			w.WriteHeader(http.StatusNoContent)
		default:
			w.WriteHeader(http.StatusNotFound)
		}
	})
	capSpec := SandboxCapacitySpec{BufferMin: 1, BufferMax: 2, PoolMin: 1, PoolMax: 3}
	if _, err := core.AdminCreateSandboxPool(CreateSandboxPoolInput{
		Name: "oaf-demo-pool", Image: "sbx:1", CapacitySpec: capSpec,
	}, 7); err != nil {
		t.Fatal(err)
	}
	_, err := core.AdminUpdateSandboxPool("oaf-demo-pool", UpdateSandboxPoolInput{
		CapacitySpec: capSpec,
		Template:     &SandboxPoolTemplate{Image: "sbx:2"},
	}, 7)
	if err == nil || !strings.Contains(err.Error(), "旧池已删除") {
		t.Fatalf("recreate failure message = %v", err)
	}
	var cnt int64
	if err := core.DB.Model(&store.SandboxPoolConfigEntity{}).Where("name = ?", "oaf-demo-pool").Count(&cnt).Error; err != nil {
		t.Fatal(err)
	}
	if cnt != 0 {
		t.Fatalf("stale config row must be pruned after old pool deleted, got %d", cnt)
	}
}

// TestPublishAutoProvisionsSandboxPool 创建 agent（显式开启沙箱）自动确保 {k8sName}-pool，
// 注入 SANDBOX_POOL_REF，池镜像取服务 SANDBOX_IMAGE，skillsync 缺省开启。
func TestPublishAutoProvisionsSandboxPool(t *testing.T) {
	core, fk, h, done := newProxyCore(t, nil)
	defer done()
	pkg := uploadTestPkg(t, core, "")
	probePath := ""
	postBody := ""
	h.srv.Config.Handler = h.handle(func(w http.ResponseWriter, r *http.Request, got recReq) {
		switch {
		case r.Method == http.MethodGet && strings.HasPrefix(r.URL.Path, "/v1/pools/"):
			probePath = r.URL.Path
			w.WriteHeader(http.StatusNotFound)
			_, _ = w.Write([]byte(`{"message":"not found"}`))
		case r.Method == http.MethodPost && r.URL.Path == "/v1/pools":
			postBody = got.Body
			w.WriteHeader(http.StatusCreated)
			_, _ = w.Write([]byte(`{"name":"oaf-acme-demo-pool"}`))
		default:
			w.WriteHeader(http.StatusNotFound)
		}
	})
	capSpec := SandboxCapacitySpec{BufferMin: 2, BufferMax: 2, PoolMin: 2, PoolMax: 4}
	svc := publishWithProvision(t, core, fk, pkg.ID, map[string]string{"SANDBOX_IMAGE": "sbx:auto"}, true, &capSpec)
	if probePath != "/v1/pools/oaf-acme-demo-pool" {
		t.Fatalf("auto provision probe path = %q", probePath)
	}
	if !strings.Contains(svc.EnvJSON, `"SANDBOX_POOL_REF":"oaf-acme-demo-pool"`) {
		t.Fatalf("env must carry SANDBOX_POOL_REF: %s", svc.EnvJSON)
	}
	if postBody == "" {
		t.Fatal("auto provision must POST /v1/pools")
	}
	tpl := parsePresetTemplate(t, postBody)
	if tpl.Main.Image != "sbx:auto" {
		t.Fatalf("pool image = %q, want sbx:auto", tpl.Main.Image)
	}
	envValues := map[string]string{}
	for _, e := range tpl.Main.Env {
		envValues[e.Name] = e.Value
	}
	if envValues["SKILLSYNC_BASE_URL"] != "http://oaf-acme-demo-svc.test.svc:8100" {
		t.Fatalf("skillsync base url = %q", envValues["SKILLSYNC_BASE_URL"])
	}
	var row store.SandboxPoolConfigEntity
	if err := core.DB.Where("name = ?", "oaf-acme-demo-pool").First(&row).Error; err != nil {
		t.Fatal(err)
	}
	if row.PoolMax != 4 || row.Image != "sbx:auto" {
		t.Fatalf("auto pool config row = %+v", row)
	}
}

// TestPublishAutoPoolUnconfiguredSkips 平台未配置 OpenSandbox → 跳过自动建池，发布照常。
func TestPublishAutoPoolUnconfiguredSkips(t *testing.T) {
	core, fk, done := newTestCore(t)
	defer done()
	pkg := uploadTestPkg(t, core, "")
	svc := publishWithProvision(t, core, fk, pkg.ID, map[string]string{"SANDBOX_IMAGE": "sbx:auto"}, true, nil)
	if strings.Contains(svc.EnvJSON, "SANDBOX_POOL_REF") {
		t.Fatalf("unconfigured sandbox must skip pool ref injection: %s", svc.EnvJSON)
	}
}

// TestPublishAutoPoolExplicitRefSkips 显式自定义 poolRef → 不自动建池，env 原样。
func TestPublishAutoPoolExplicitRefSkips(t *testing.T) {
	core, fk, h, done := newProxyCore(t, nil)
	defer done()
	pkg := uploadTestPkg(t, core, "")
	svc := publishWithProvision(t, core, fk, pkg.ID,
		map[string]string{"SANDBOX_POOL_REF": "shared-pool"}, true, nil)
	if !strings.Contains(svc.EnvJSON, `"SANDBOX_POOL_REF":"shared-pool"`) {
		t.Fatalf("explicit pool ref must be preserved: %s", svc.EnvJSON)
	}
	h.mu.Lock()
	defer h.mu.Unlock()
	for _, req := range h.Reqs {
		if strings.HasPrefix(req.Path, "/v1/pools") {
			t.Fatalf("explicit pool ref must not trigger pool API calls: %s %s", req.Method, req.Path)
		}
	}
}

// TestPublishAutoPoolFailureRollsBack 自动建池失败 → 发布失败并回滚占位行（无服务残留）。
func TestPublishAutoPoolFailureRollsBack(t *testing.T) {
	core, _, h, done := newProxyCore(t, nil)
	defer done()
	pkg := uploadTestPkg(t, core, "")
	h.srv.Config.Handler = h.handle(func(w http.ResponseWriter, r *http.Request, got recReq) {
		switch {
		case r.Method == http.MethodGet && strings.HasPrefix(r.URL.Path, "/v1/pools/"):
			w.WriteHeader(http.StatusNotFound)
		case r.Method == http.MethodPost && r.URL.Path == "/v1/pools":
			w.WriteHeader(http.StatusInternalServerError)
			_, _ = w.Write([]byte(`{"message":"boom"}`))
		default:
			w.WriteHeader(http.StatusNotFound)
		}
	})
	_, err := core.Publish(PublishRequest{PackageID: pkg.ID, Image: "agent-framework:latest",
		Env: map[string]string{"SANDBOX_IMAGE": "sbx:auto"}, ProvisionSandboxPool: true})
	if err == nil || !strings.Contains(err.Error(), "HTTP 500") {
		t.Fatalf("auto pool failure must fail publish, got %v", err)
	}
	var cnt int64
	if err := core.DB.Model(&store.ServiceEntity{}).Count(&cnt).Error; err != nil {
		t.Fatal(err)
	}
	if cnt != 0 {
		t.Fatalf("publish placeholder must be rolled back, services = %d", cnt)
	}
}

// TestRepublishEnsuresSandboxPool 编辑保存（显式开启沙箱）→ Republish 自动补池并注入 poolRef。
func TestRepublishEnsuresSandboxPool(t *testing.T) {
	core, fk, h, done := newProxyCore(t, nil)
	defer done()
	pkg := uploadTestPkg(t, core, "")
	svc := publishWithEnv(t, core, fk, pkg.ID, map[string]string{"SANDBOX_IMAGE": "sbx:auto"}, nil)
	h.srv.Config.Handler = h.handle(func(w http.ResponseWriter, r *http.Request, got recReq) {
		switch {
		case r.Method == http.MethodGet && strings.HasPrefix(r.URL.Path, "/v1/pools/"):
			w.WriteHeader(http.StatusNotFound)
		case r.Method == http.MethodPost && r.URL.Path == "/v1/pools":
			w.WriteHeader(http.StatusCreated)
			_, _ = w.Write([]byte(`{"name":"oaf-acme-demo-pool"}`))
		default:
			w.WriteHeader(http.StatusNotFound)
		}
	})
	updated, err := core.Republish(svc.ID, RepublishOptions{ProvisionSandboxPool: true})
	if err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(updated.EnvJSON, `"SANDBOX_POOL_REF":"oaf-acme-demo-pool"`) {
		t.Fatalf("republish must inject pool ref: %s", updated.EnvJSON)
	}
	var cnt int64
	if err := core.DB.Model(&store.SandboxPoolConfigEntity{}).Where("name = ?", "oaf-acme-demo-pool").Count(&cnt).Error; err != nil {
		t.Fatal(err)
	}
	if cnt != 1 {
		t.Fatalf("republish must persist pool config row, got %d", cnt)
	}
}

// TestSandboxProxyPresetExtraEnvOverride C-2 手动通道（skills-syncd §5.2）：手动 extraEnv
// 键级覆盖缺省派生值（同名后者胜）、其余键按入参顺序追加。
func TestSandboxProxyPresetExtraEnvOverride(t *testing.T) {
	core, _, h, done := newProxyCore(t, nil)
	defer done()
	seedWsService(t, core, 1, "oaf-demo")
	h.srv.Config.Handler = h.handle(func(w http.ResponseWriter, r *http.Request, got recReq) {
		w.WriteHeader(http.StatusCreated)
		_, _ = w.Write([]byte(`{"name":"oaf-demo-pool"}`))
	})
	in := CreateSandboxPoolInput{
		Name:         "oaf-demo-pool",
		CapacitySpec: SandboxCapacitySpec{BufferMin: 1, BufferMax: 2, PoolMin: 1, PoolMax: 3},
		ExtraEnv: []SandboxPoolExtraEnv{
			{Name: "SKILLSYNC_INTERVAL", Value: "5m"},
			{Name: "SKILLSYNC_TIMEOUT", Value: "30s"},
		},
	}
	if _, err := core.AdminCreateSandboxPool(in, 0); err != nil {
		t.Fatal(err)
	}
	h.mu.Lock()
	body := h.Reqs[0].Body
	h.mu.Unlock()
	main := parsePresetTemplate(t, body).Main
	if len(main.Args) != 1 || main.Args[0] != presetWrapperArgs {
		t.Fatalf("wrapper args literal wrong:\n got %q\nwant %q", main.Args, presetWrapperArgs)
	}
	if len(main.Env) != 6 {
		t.Fatalf("env = %d entries, want 3 fixed + 2 default + 1 appended: %+v", len(main.Env), main.Env)
	}
	for i, k := range []string{"SANDBOX_MAIN_CONTAINER", "EXECD_ENVS", "EXECD"} {
		if main.Env[i].Name != k || main.Env[i].Value == "" {
			t.Fatalf("fixed env[%d] altered: %+v", i, main.Env[i])
		}
	}
	for i, want := range []presetEnv{
		{"SKILLSYNC_BASE_URL", "http://oaf-demo-svc.test.svc:8100"},
		{"SKILLSYNC_INTERVAL", "5m"},
		{"SKILLSYNC_TIMEOUT", "30s"},
	} {
		if e := main.Env[3+i]; e != want {
			t.Fatalf("env[%d] = %+v, want %+v", 3+i, e, want)
		}
	}
}

// TestSandboxProxyValidation createPool 校验矩阵：name DNS label + capacitySpec 四值链 +
// 池名/服务绑定（C-1/C-2）+ extraEnv 受控白名单 + disableSyncd/extraEnv 互斥（skills-syncd §5.2）。
func TestSandboxProxyValidation(t *testing.T) {
	core, _, _, done := newProxyCore(t, nil)
	defer done()
	seedWsService(t, core, 1, "oaf-demo")
	overLimit := CreateSandboxPoolInput{Name: "oaf-demo-pool", CapacitySpec: SandboxCapacitySpec{1, 2, 1, 3}}
	for i := 0; i < 9; i++ {
		overLimit.ExtraEnv = append(overLimit.ExtraEnv, SandboxPoolExtraEnv{Name: fmt.Sprintf("SKILLSYNC_K%d", i), Value: "v"})
	}
	cases := []struct {
		desc string
		in   CreateSandboxPoolInput
	}{
		{"empty name", CreateSandboxPoolInput{CapacitySpec: SandboxCapacitySpec{1, 2, 1, 3}}},
		{"uppercase name", CreateSandboxPoolInput{Name: "Bad_Name", CapacitySpec: SandboxCapacitySpec{1, 2, 1, 3}}},
		{"bufferMin below poolMin", CreateSandboxPoolInput{Name: "p", CapacitySpec: SandboxCapacitySpec{BufferMin: 0, BufferMax: 2, PoolMin: 1, PoolMax: 3}}},
		{"bufferMax below bufferMin", CreateSandboxPoolInput{Name: "p", CapacitySpec: SandboxCapacitySpec{BufferMin: 2, BufferMax: 1, PoolMin: 1, PoolMax: 3}}},
		{"poolMax below bufferMax", CreateSandboxPoolInput{Name: "p", CapacitySpec: SandboxCapacitySpec{BufferMin: 1, BufferMax: 3, PoolMin: 1, PoolMax: 2}}},
		{"negative value", CreateSandboxPoolInput{Name: "p", CapacitySpec: SandboxCapacitySpec{BufferMin: -1, BufferMax: 2, PoolMin: 0, PoolMax: 3}}},
		{"pool not bound to existing service", CreateSandboxPoolInput{Name: "oaf-none-pool", CapacitySpec: SandboxCapacitySpec{1, 2, 1, 3}}},
		{"pool name missing -pool suffix", CreateSandboxPoolInput{Name: "oaf-demo", CapacitySpec: SandboxCapacitySpec{1, 2, 1, 3}}},
		{"extraEnv key outside whitelist", CreateSandboxPoolInput{Name: "oaf-demo-pool", CapacitySpec: SandboxCapacitySpec{1, 2, 1, 3},
			ExtraEnv: []SandboxPoolExtraEnv{{Name: "FOO_BAR", Value: "x"}}}},
		{"extraEnv lowercase key", CreateSandboxPoolInput{Name: "oaf-demo-pool", CapacitySpec: SandboxCapacitySpec{1, 2, 1, 3},
			ExtraEnv: []SandboxPoolExtraEnv{{Name: "skillsync_foo", Value: "x"}}}},
		{"extraEnv empty key", CreateSandboxPoolInput{Name: "oaf-demo-pool", CapacitySpec: SandboxCapacitySpec{1, 2, 1, 3},
			ExtraEnv: []SandboxPoolExtraEnv{{Name: "", Value: "x"}}}},
		{"extraEnv empty value", CreateSandboxPoolInput{Name: "oaf-demo-pool", CapacitySpec: SandboxCapacitySpec{1, 2, 1, 3},
			ExtraEnv: []SandboxPoolExtraEnv{{Name: "SKILLSYNC_INTERVAL"}}}},
		{"extraEnv duplicate key", CreateSandboxPoolInput{Name: "oaf-demo-pool", CapacitySpec: SandboxCapacitySpec{1, 2, 1, 3},
			ExtraEnv: []SandboxPoolExtraEnv{{Name: "SKILLSYNC_INTERVAL", Value: "1m"}, {Name: "SKILLSYNC_INTERVAL", Value: "2m"}}}},
		{"extraEnv over limit", overLimit},
		{"disableSyncd with extraEnv", CreateSandboxPoolInput{Name: "oaf-demo-pool", CapacitySpec: SandboxCapacitySpec{1, 2, 1, 3},
			DisableSyncd: true, ExtraEnv: []SandboxPoolExtraEnv{{Name: "SKILLSYNC_INTERVAL", Value: "1m"}}}},
		{"skillsync invalid interval", CreateSandboxPoolInput{Name: "oaf-demo-pool", CapacitySpec: SandboxCapacitySpec{1, 2, 1, 3},
			Skillsync: &SandboxPoolSkillsync{Interval: "5min"}}},
		{"skillsync negative interval", CreateSandboxPoolInput{Name: "oaf-demo-pool", CapacitySpec: SandboxCapacitySpec{1, 2, 1, 3},
			Skillsync: &SandboxPoolSkillsync{Interval: "-30s"}}},
		{"skillsync relative storeDir", CreateSandboxPoolInput{Name: "oaf-demo-pool", CapacitySpec: SandboxCapacitySpec{1, 2, 1, 3},
			Skillsync: &SandboxPoolSkillsync{StoreDir: "skills-store"}}},
		{"skillsync non-http baseUrl", CreateSandboxPoolInput{Name: "oaf-demo-pool", CapacitySpec: SandboxCapacitySpec{1, 2, 1, 3},
			Skillsync: &SandboxPoolSkillsync{BaseURL: "ftp://x"}}},
		{"skillsync baseUrl missing host", CreateSandboxPoolInput{Name: "oaf-demo-pool", CapacitySpec: SandboxCapacitySpec{1, 2, 1, 3},
			Skillsync: &SandboxPoolSkillsync{BaseURL: "http://"}}},
		{"disableSyncd with skillsync", CreateSandboxPoolInput{Name: "oaf-demo-pool", CapacitySpec: SandboxCapacitySpec{1, 2, 1, 3},
			DisableSyncd: true, Skillsync: &SandboxPoolSkillsync{Interval: "1m"}}},
		{"skillsync duplicates extraEnv key", CreateSandboxPoolInput{Name: "oaf-demo-pool", CapacitySpec: SandboxCapacitySpec{1, 2, 1, 3},
			Skillsync: &SandboxPoolSkillsync{Interval: "1m"},
			ExtraEnv:  []SandboxPoolExtraEnv{{Name: "SKILLSYNC_INTERVAL", Value: "2m"}}}},
	}
	for _, tc := range cases {
		if _, err := core.AdminCreateSandboxPool(tc.in, 0); !errors.Is(err, ErrInvalidForm) {
			t.Fatalf("%s: expected 400 ErrInvalidForm, got %v", tc.desc, err)
		}
	}
	// 容量更新同链
	if _, err := core.AdminUpdateSandboxPool("p", UpdateSandboxPoolInput{
		CapacitySpec: SandboxCapacitySpec{BufferMin: 5, BufferMax: 2, PoolMin: 1, PoolMax: 3},
	}, 0); err == nil {
		t.Fatal("update pool: chain violation must 400")
	}
	// 沙箱 id / 池名路径注入拒绝
	if err := core.AdminDeleteSandbox("../etc", 0); err == nil {
		t.Fatal("path traversal id must 400")
	}
}

// TestSandboxProxyErrorMapping 错误映射矩阵（§5.1，d19：按状态码判定）。
func TestSandboxProxyErrorMapping(t *testing.T) {
	core, _, h, done := newProxyCore(t, nil)
	defer done()
	h.srv.Config.Handler = statusWithBody(map[string]func() (int, string){
		"/v1/pools/impl": func() (int, string) { return 501, `{"code":"K8S_POOL_NOT_SUPPORTED"}` },
		"/v1/pools/auth": func() (int, string) { return 401, `{"message":"no key"}` },
		"/v1/pools/busy": func() (int, string) { return 429, `{"code":"KUBERNETES::POOL_CAPACITY_EXHAUSTED"}` },
		"/v1/pools/boom": func() (int, string) { return 500, `{"message":"internal"}` },
		"/v1/pools/dupe": func() (int, string) { return 409, `{"message":"exists"}` },
		"/v1/pools":      func() (int, string) { return 200, poolsJSON },
	})
	// 501 → SandboxUpstreamError{503, kubernetes runtime 提示}
	_, err := core.AdminGetSandboxPool("impl")
	ue, ok := err.(*SandboxUpstreamError)
	if !ok || ue.Status != 503 || !strings.Contains(ue.Msg, "kubernetes") {
		t.Fatalf("501 mapping = %v", err)
	}
	// 401 → SandboxUpstreamError{502, 指向 /settings}
	_, err = core.AdminGetSandboxPool("auth")
	ue, ok = err.(*SandboxUpstreamError)
	if !ok || ue.Status != 502 || !strings.Contains(ue.Msg, "/settings") {
		t.Fatalf("401 mapping = %v", err)
	}
	// 429 透传 429；500 透传 500；409 透传 409
	for name, want := range map[string]int{"busy": 429, "boom": 500, "dupe": 409} {
		_, err := core.AdminGetSandboxPool(name)
		ue, ok := err.(*SandboxUpstreamError)
		if !ok || ue.Status != want {
			t.Fatalf("%s passthrough = %v, want status %d", name, err, want)
		}
	}
	// 上游不可达（连接拒绝）→ 502
	core2, _, _, done2 := newProxyCore(t, nil)
	defer done2()
	if _, err := core2.UpdatePlatformConfig(map[string]string{"OPENSANDBOX_SERVER_URL": "127.0.0.1:1"}); err != nil {
		t.Fatal(err)
	}
	_, err = core2.AdminSandboxPools()
	ue, ok = err.(*SandboxUpstreamError)
	if !ok || ue.Status != 502 {
		t.Fatalf("unreachable mapping = %v", err)
	}
}

// TestSandboxProxyUpstreamTimeout 上游超时 → 502（GET 5s 超时纪律）。
func TestSandboxProxyUpstreamTimeout(t *testing.T) {
	if testing.Short() {
		t.Skip("short 模式跳过 5s 超时用例")
	}
	core, _, h, done := newProxyCore(t, nil)
	defer done()
	release := make(chan struct{})
	h.srv.Config.Handler = http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		<-release // 挂住直至超时
	})
	start := time.Now()
	_, err := core.AdminSandboxPools()
	close(release)
	ue, ok := err.(*SandboxUpstreamError)
	if !ok || ue.Status != 502 {
		t.Fatalf("timeout mapping = %v", err)
	}
	if el := time.Since(start); el < 4*time.Second {
		t.Fatalf("returned too early (%v): upstream timeout discipline not applied", el)
	}
}

// TestSandboxProxyNotConfigured URL / APIKey 任一缺失 → ErrSandboxNotConfigured（handler 映射 503）。
func TestSandboxProxyNotConfigured(t *testing.T) {
	core, _, _, done := newProxyCore(t, nil)
	defer done()
	// OPENSANDBOX_SERVER_URL 为 Required 键（API 拒绝清除），直删 DB 行模拟「未配置」
	clearKey := func(t *testing.T, key string) {
		t.Helper()
		if err := core.DB.Where("env_key = ?", key).Delete(&store.PlatformConfigEntity{}).Error; err != nil {
			t.Fatal(err)
		}
	}
	clearKey(t, "OPENSANDBOX_SERVER_URL")
	if _, err := core.AdminSandboxPools(); err != ErrSandboxNotConfigured {
		t.Fatalf("missing URL = %v, want ErrSandboxNotConfigured", err)
	}
	// 恢复 URL、清空 APIKey（非 Required，可直删）
	if _, err := core.UpdatePlatformConfig(map[string]string{"OPENSANDBOX_SERVER_URL": "127.0.0.1:8090"}); err != nil {
		t.Fatal(err)
	}
	clearKey(t, "OPENSANDBOX_API_KEY")
	if _, err := core.AdminSandboxPools(); err != ErrSandboxNotConfigured {
		t.Fatalf("missing API key = %v, want ErrSandboxNotConfigured", err)
	}
	// URL 无 scheme 自动补 http://（平台配置形态 host:port）
	if _, err := core.UpdatePlatformConfig(map[string]string{"OPENSANDBOX_API_KEY": "k"}); err != nil {
		t.Fatal(err)
	}
	cfg, err := core.sandboxProxyConfig()
	if err != nil {
		t.Fatal(err)
	}
	if !strings.HasPrefix(cfg.base, "http://") || strings.HasSuffix(cfg.base, "/") {
		t.Fatalf("base url normalized wrong: %q", cfg.base)
	}
}

// seedWsService 直插 workspace 服务行（console 过滤测试造数）。
func seedWsService(t *testing.T, c *Core, wsID uint, k8sName string) {
	t.Helper()
	if err := c.DB.Create(&store.ServiceEntity{K8sName: k8sName, DisplayName: k8sName, WorkspaceID: wsID}).Error; err != nil {
		t.Fatal(err)
	}
}

// TestConsoleSandboxInstancesFilter console 只读过滤：metadata.service ∈ ws 服务集合
// （oaf- 前缀 K8sName 口径，d4）；跨空间与他 metadata 的实例被滤除；只读字段投影。
func TestConsoleSandboxInstancesFilter(t *testing.T) {
	core, _, h, done := newProxyCore(t, nil)
	defer done()
	seedWsService(t, core, 1, "oaf-a")
	seedWsService(t, core, 1, "oaf-b")
	seedWsService(t, core, 2, "oaf-c") // 他工作空间

	h.srv.Config.Handler = h.handle(func(w http.ResponseWriter, r *http.Request, got recReq) {
		w.WriteHeader(http.StatusOK)
		_, _ = w.Write([]byte(`{"items":[
			{"id":"s1","status":{"state":"Running"},"metadata":{"service":"oaf-a","session_id":"sess-1"},"expiresAt":"2026-11-07T15:00:00Z","createdAt":"2026-11-07T14:00:00Z"},
			{"id":"s2","status":{"state":"Running"},"metadata":{"service":"oaf-c","session_id":"sess-2"},"expiresAt":"2026-11-07T15:00:00Z","createdAt":"2026-11-07T14:00:00Z"},
			{"id":"s3","status":{"state":"Pending"},"metadata":{"service":"oaf-b"},"expiresAt":"2026-11-07T15:30:00Z","createdAt":"2026-11-07T14:10:00Z"},
			{"id":"s4","status":{"state":"Running"},"expiresAt":"2026-11-07T15:00:00Z","createdAt":"2026-11-07T14:00:00Z"},
			{"id":"s5","status":{"state":"Running"},"metadata":{"service":"oaf-a","session_id":"sess-5"},"expiresAt":"2026-11-07T16:00:00Z","createdAt":"2026-11-07T14:20:00Z"}
		],"pagination":{"page":1,"pageSize":200,"totalItems":5,"totalPages":1,"hasNextPage":false}}`))
	})
	list, err := core.ConsoleSandboxInstances(1)
	if err != nil {
		t.Fatal(err)
	}
	if len(list) != 3 {
		t.Fatalf("filtered instances = %d, want 3 (oaf-a ×2 + oaf-b): %+v", len(list), list)
	}
	ids := map[string]bool{}
	for _, it := range list {
		ids[it.ID] = true
		if it.State == "" || it.CreatedAt == "" {
			t.Fatalf("instance missing read-only projection: %+v", it)
		}
		if it.Service == "oaf-c" {
			t.Fatalf("cross-workspace service leaked: %+v", it)
		}
	}
	if !ids["s1"] || !ids["s3"] || !ids["s5"] || ids["s2"] || ids["s4"] {
		t.Fatalf("filter result wrong: %v", ids)
	}
	// 只读投影字段核对（id/state/service/sessionId/expiresAt/createdAt）
	first := list[0]
	var raw map[string]interface{}
	b, _ := json.Marshal(first)
	if err := json.Unmarshal(b, &raw); err != nil {
		t.Fatal(err)
	}
	for _, k := range []string{"id", "state", "service", "sessionId", "expiresAt", "createdAt"} {
		if _, ok := raw[k]; !ok && !(k == "sessionId" && first.SessionID == "") {
			t.Fatalf("projection missing %s: %s", k, b)
		}
	}
	for _, forbidden := range []string{"image", "entrypoint", "extensions", "allocation", "status"} {
		if _, ok := raw[forbidden]; ok {
			t.Fatalf("read-only view leaked field %s: %s", forbidden, b)
		}
	}
}

// TestConsoleSandboxInstancesPagination 多页拉取：hasNextPage 翻页直至收齐（POC 内存过滤，封顶 10 页）。
func TestConsoleSandboxInstancesPagination(t *testing.T) {
	core, _, h, done := newProxyCore(t, nil)
	defer done()
	seedWsService(t, core, 1, "oaf-a")
	pages := 0
	h.srv.Config.Handler = h.handle(func(w http.ResponseWriter, r *http.Request, got recReq) {
		pages++
		hasNext := pages < 3
		w.WriteHeader(http.StatusOK)
		_, _ = w.Write([]byte(fmt.Sprintf(`{"items":[{"id":"p%d-sb","status":{"state":"Running"},"metadata":{"service":"oaf-a"}}],"pagination":{"page":%d,"pageSize":200,"totalItems":3,"totalPages":3,"hasNextPage":%t}}`, pages, pages, hasNext)))
	})
	list, err := core.ConsoleSandboxInstances(1)
	if err != nil {
		t.Fatal(err)
	}
	if pages != 3 || len(list) != 3 {
		t.Fatalf("pages=%d items=%d, want 3/3", pages, len(list))
	}
}

// TestSandboxAdminAuditTrail 管理操作写审计行（PlatformConfigEvent 同款先例；§10/m12-3）。
func TestSandboxAdminAuditTrail(t *testing.T) {
	core, _, h, done := newProxyCore(t, nil)
	defer done()
	seedWsService(t, core, 1, "oaf-demo")
	h.srv.Config.Handler = h.handle(func(w http.ResponseWriter, r *http.Request, got recReq) {
		switch r.Method {
		case http.MethodGet:
			w.WriteHeader(http.StatusOK)
			_, _ = w.Write([]byte(`{}`))
		case http.MethodPost:
			w.WriteHeader(http.StatusCreated)
			_, _ = w.Write([]byte(`{}`))
		case http.MethodPut:
			w.WriteHeader(http.StatusOK)
			_, _ = w.Write([]byte(`{}`))
		default:
			w.WriteHeader(http.StatusNoContent)
		}
	})
	if _, err := core.AdminCreateSandboxPool(CreateSandboxPoolInput{
		Name: "oaf-demo-pool", CapacitySpec: SandboxCapacitySpec{BufferMin: 1, BufferMax: 2, PoolMin: 1, PoolMax: 3},
	}, 42); err != nil {
		t.Fatal(err)
	}
	if _, err := core.AdminUpdateSandboxPool("oaf-demo-pool", UpdateSandboxPoolInput{
		CapacitySpec: SandboxCapacitySpec{BufferMin: 2, BufferMax: 2, PoolMin: 1, PoolMax: 3},
	}, 42); err != nil {
		t.Fatal(err)
	}
	if err := core.AdminDeleteSandboxPool("oaf-demo-pool", 42); err != nil {
		t.Fatal(err)
	}
	if err := core.AdminDeleteSandbox("sb-9", 42); err != nil {
		t.Fatal(err)
	}
	kinds := auditKinds(t, core)
	want := []string{"sandbox.pool.create", "sandbox.pool.update", "sandbox.pool.delete", "sandbox.sandbox.delete"}
	if len(kinds) != len(want) {
		t.Fatalf("audit kinds = %v, want %v", kinds, want)
	}
	for i, k := range want {
		if kinds[i] != k {
			t.Fatalf("audit kinds[%d] = %s, want %s", i, kinds[i], k)
		}
	}
	// 只读操作不产生审计
	before := len(auditKinds(t, core))
	if _, err := core.AdminSandboxPools(); err != nil {
		t.Fatal(err)
	}
	if _, err := core.AdminListSandboxes("", 1, 20); err != nil {
		t.Fatal(err)
	}
	if after := len(auditKinds(t, core)); after != before {
		t.Fatalf("read-only ops must not audit: %d → %d", before, after)
	}
}

// publishForDeleteGuard 发布一个待删除服务并推进到稳态（publishWithEnv 同语义，供删除守卫用例复用）。
func publishForDeleteGuard(t *testing.T, core *Core, fk *k8sfake.FakeK8s, pkgID uint) *store.ServiceEntity {
	t.Helper()
	return publishWithEnv(t, core, fk, pkgID, map[string]string{"LOG_LEVEL": "info"}, nil)
}

// TestDeleteServiceReleasesBoundPool 删除服务自动回收绑定池（池与服务一一对应）：
// 上游 DELETE 成功 → 继续删 K8s 对象，并清理平台池配置行。
func TestDeleteServiceReleasesBoundPool(t *testing.T) {
	core, fk, h, done := newProxyCore(t, nil)
	defer done()
	pkg := uploadTestPkg(t, core, "")
	svc := publishForDeleteGuard(t, core, fk, pkg.ID)
	poolName := svc.K8sName + "-pool"
	if err := core.DB.Create(&store.SandboxPoolConfigEntity{Name: poolName, Image: "sbx:1"}).Error; err != nil {
		t.Fatal(err)
	}

	h.srv.Config.Handler = h.handle(func(w http.ResponseWriter, r *http.Request, got recReq) {
		statusWithBody(map[string]func() (int, string){
			"/v1/pools/" + poolName: func() (int, string) { return 204, `` },
		})(w, r)
	})
	if err := core.Delete(svc.ID); err != nil {
		t.Fatalf("delete must release bound pool and proceed: %v", err)
	}
	if _, err := core.K8s.GetDeployment("test", svc.K8sName); err == nil {
		t.Fatal("deployment must be deleted after successful Delete")
	}
	found := false
	for _, req := range h.Reqs {
		if req.Method == http.MethodDelete && req.Path == "/v1/pools/"+poolName {
			found = true
		}
	}
	if !found {
		t.Fatal("delete must call DELETE /v1/pools/{k8sName}-pool")
	}
	var cnt int64
	if err := core.DB.Model(&store.SandboxPoolConfigEntity{}).Where("name = ?", poolName).Count(&cnt).Error; err != nil {
		t.Fatal(err)
	}
	if cnt != 0 {
		t.Fatalf("pool config row must be pruned, got %d", cnt)
	}
}

// TestDeleteServiceProceedsWhenPoolAbsent：上游 404（无绑定池）→ 正常删除，K8s 对象清理。
func TestDeleteServiceProceedsWhenPoolAbsent(t *testing.T) {
	core, fk, h, done := newProxyCore(t, nil)
	defer done()
	pkg := uploadTestPkg(t, core, "")
	svc := publishForDeleteGuard(t, core, fk, pkg.ID)

	h.srv.Config.Handler = statusWithBody(map[string]func() (int, string){
		"/v1/pools/" + svc.K8sName + "-pool": func() (int, string) { return 404, `{"message":"no pool"}` },
	})
	if err := core.Delete(svc.ID); err != nil {
		t.Fatalf("delete with no bound pool must proceed: %v", err)
	}
	if _, err := core.K8s.GetDeployment("test", svc.K8sName); err == nil {
		t.Fatal("deployment must be deleted after successful Delete")
	}
}

// TestDeleteServiceRefusedWhenUpstreamUnreachable：上游不可达 fail-closed——池状态未知即
// 不动，拒绝删除并提示恢复上游或先手动删池。
func TestDeleteServiceRefusedWhenUpstreamUnreachable(t *testing.T) {
	core, fk, _, done := newProxyCore(t, nil)
	defer done()
	pkg := uploadTestPkg(t, core, "")
	svc := publishForDeleteGuard(t, core, fk, pkg.ID)

	if _, err := core.UpdatePlatformConfig(map[string]string{"OPENSANDBOX_SERVER_URL": "127.0.0.1:1"}); err != nil {
		t.Fatal(err)
	}
	if err := core.Delete(svc.ID); err == nil {
		t.Fatal("delete with unreachable upstream must be refused (pool state unknown)")
	} else if !strings.Contains(err.Error(), "清理失败") {
		t.Fatalf("refusal must explain cleanup failure, got %s", err.Error())
	}
	if _, err := core.K8s.GetDeployment("test", svc.K8sName); err != nil {
		t.Fatalf("refused delete must leave deployment intact: %v", err)
	}
}

// TestDeleteServiceProceedsWhenSandboxNotConfigured：管理面未配置（平台未接 OpenSandbox）
// → 无池可言，删除照常（存量无沙箱部署零影响）。
func TestDeleteServiceProceedsWhenSandboxNotConfigured(t *testing.T) {
	core, fk, _, done := newProxyCore(t, nil)
	defer done()
	pkg := uploadTestPkg(t, core, "")
	svc := publishForDeleteGuard(t, core, fk, pkg.ID)

	// OPENSANDBOX_SERVER_URL 为 Required 键（API 拒绝清除），直删 DB 行模拟「未配置」
	if err := core.DB.Where("env_key = ?", "OPENSANDBOX_SERVER_URL").Delete(&store.PlatformConfigEntity{}).Error; err != nil {
		t.Fatal(err)
	}
	if err := core.Delete(svc.ID); err != nil {
		t.Fatalf("delete must proceed when sandbox proxy is not configured: %v", err)
	}
	if _, err := core.K8s.GetDeployment("test", svc.K8sName); err == nil {
		t.Fatal("deployment must be deleted after successful Delete")
	}
}

func TestSandboxPoolExtraEnvAndCapacityGuard631(t *testing.T) {
	for _, bad := range []SandboxPoolExtraEnv{
		{Name: "SKILLSYNC_BASE_URL", Value: "ftp://invalid"},
		{Name: "SKILLSYNC_INTERVAL", Value: "not-a-duration"},
		{Name: "SKILLSYNC_STORE_DIR", Value: "relative/path"},
	} {
		if err := validateSandboxExtraEnv([]SandboxPoolExtraEnv{bad}); !errors.Is(err, ErrInvalidForm) {
			t.Fatalf("expected ErrInvalidForm for %+v, got %v", bad, err)
		}
	}
	if err := (SandboxCapacitySpec{PoolMin: 5, BufferMin: 5, BufferMax: 25, PoolMax: 25}).validate(); !errors.Is(err, ErrInvalidForm) {
		t.Fatalf("expected ErrInvalidForm for poolMax > %d, got %v", maxSandboxPoolCapacity, err)
	}
}

func TestMapSandboxUpstream(t *testing.T) {
	cases := []struct {
		name       string
		status     int
		body       []byte
		inErr      error
		wantNil    bool
		wantStatus int
		wantSubstr string
	}{
		{name: "ok_200", status: 200, wantNil: true},
		{name: "created_201", status: 201, wantNil: true},
		{name: "network_err", inErr: errors.New("dial tcp refused"), wantStatus: 502, wantSubstr: "opensandbox 不可达"},
		{name: "not_implemented_501", status: 501, wantStatus: 503, wantSubstr: "kubernetes runtime"},
		{name: "unauthorized_401", status: 401, wantStatus: 502, wantSubstr: "API Key"},
		{name: "not_found_404", status: 404, body: []byte("sandbox missing"), wantStatus: 404, wantSubstr: "sandbox missing"},
		{name: "rate_limited_429", status: 429, body: []byte("too many"), wantStatus: 429, wantSubstr: "HTTP 429"},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			err := mapSandboxUpstream(tc.status, tc.body, tc.inErr)
			if tc.wantNil {
				if err != nil {
					t.Fatalf("expected nil, got %v", err)
				}
				return
			}
			var ue *SandboxUpstreamError
			if !errors.As(err, &ue) {
				t.Fatalf("expected *SandboxUpstreamError, got %T (%v)", err, err)
			}
			if ue.Status != tc.wantStatus {
				t.Errorf("status = %d, want %d", ue.Status, tc.wantStatus)
			}
			if tc.wantSubstr != "" && !strings.Contains(ue.Msg, tc.wantSubstr) {
				t.Errorf("msg = %q, want substring %q", ue.Msg, tc.wantSubstr)
			}
		})
	}
}

func TestValidateSandboxName(t *testing.T) {
	cases := []struct {
		name    string
		in      string
		wantErr bool
	}{
		{name: "valid_label", in: "pool-01", wantErr: false},
		{name: "empty", in: "", wantErr: true},
		{name: "path_traversal", in: "../etc", wantErr: true},
		{name: "uppercase", in: "PoolA", wantErr: true},
		{name: "slash", in: "a/b", wantErr: true},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			err := validateSandboxName(tc.in)
			if tc.wantErr && err == nil {
				t.Fatalf("validateSandboxName(%q) = nil, want error", tc.in)
			}
			if !tc.wantErr && err != nil {
				t.Fatalf("validateSandboxName(%q) unexpected error: %v", tc.in, err)
			}
		})
	}
}

func TestAdminGetSandboxPoolAttachesConfig(t *testing.T) {
	core, _, h, done := newProxyCore(t, nil)
	defer done()
	h.srv.Config.Handler = http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		switch r.URL.Path {
		case "/v1/pools/managed-pool":
			_, _ = w.Write([]byte(`{"name":"managed-pool","capacitySpec":{"poolMin":0,"poolMax":2}}`))
		case "/v1/pools/external-pool":
			_, _ = w.Write([]byte(`{"name":"external-pool","capacitySpec":{"poolMin":0,"poolMax":1}}`))
		default:
			w.WriteHeader(http.StatusNotFound)
		}
	})

	if err := core.DB.Create(&store.SandboxPoolConfigEntity{
		Name:              "managed-pool",
		Image:             "opensandbox/code-interpreter:v1.1.0",
		TaskExecutorImage: "docker.io/opensandbox/task-executor:release-1.1.0",
		ExecdImage:        "docker.io/opensandbox/execd:release-1.1.0",
		DisableSyncd:      true,
	}).Error; err != nil {
		t.Fatal(err)
	}

	raw, err := core.AdminGetSandboxPool("managed-pool")
	if err != nil {
		t.Fatalf("AdminGetSandboxPool managed-pool: %v", err)
	}
	var managed map[string]any
	if err := json.Unmarshal(raw, &managed); err != nil {
		t.Fatal(err)
	}
	cfg, ok := managed["config"].(map[string]any)
	if !ok {
		t.Fatalf("expected config field in managed-pool response, got %s", string(raw))
	}
	if cfg["image"] != "opensandbox/code-interpreter:v1.1.0" || cfg["disableSyncd"] != true {
		t.Fatalf("unexpected config payload: %+v", cfg)
	}

	rawExt, err := core.AdminGetSandboxPool("external-pool")
	if err != nil {
		t.Fatalf("AdminGetSandboxPool external-pool: %v", err)
	}
	var ext map[string]any
	if err := json.Unmarshal(rawExt, &ext); err != nil {
		t.Fatal(err)
	}
	if _, exists := ext["config"]; exists {
		t.Fatalf("expected no config field for external pool, got %s", string(rawExt))
	}
}

func TestAdminGetSandboxPoolNullPayloadReturnsError(t *testing.T) {
	core, _, h, done := newProxyCore(t, nil)
	defer done()
	h.srv.Config.Handler = http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`null`))
	})

	if err := core.DB.Create(&store.SandboxPoolConfigEntity{
		Name:  "null-pool",
		Image: "opensandbox/code-interpreter:v1.1.0",
	}).Error; err != nil {
		t.Fatal(err)
	}

	_, err := core.AdminGetSandboxPool("null-pool")
	var upErr *SandboxUpstreamError
	if !errors.As(err, &upErr) {
		t.Fatalf("expected *SandboxUpstreamError, got %v", err)
	}
	if upErr.Status != http.StatusBadGateway {
		t.Fatalf("expected 502 status, got %d", upErr.Status)
	}
}

func TestCreateSandboxPoolUsesPlatformInstallerImages(t *testing.T) {
	core, _, h, done := newProxyCore(t, map[string]string{
		"SANDBOX_IMAGE":               "reg.internal/ci:v1",
		"SANDBOX_TASK_EXECUTOR_IMAGE": "reg.internal/task-executor:v1.1.0",
		"SANDBOX_EXECD_IMAGE":         "reg.internal/execd:v1.1.0",
	})
	defer done()
	seedWsService(t, core, 1, "oaf-demo")
	h.srv.Config.Handler = h.handle(func(w http.ResponseWriter, r *http.Request, got recReq) {
		w.WriteHeader(http.StatusCreated)
		_, _ = w.Write([]byte(`{"name":"oaf-demo-pool"}`))
	})
	capSpec := SandboxCapacitySpec{BufferMin: 1, BufferMax: 2, PoolMin: 1, PoolMax: 3}
	cases := []struct {
		in                          CreateSandboxPoolInput
		wantMain, wantTE, wantExecd string
	}{
		{
			CreateSandboxPoolInput{Name: "oaf-demo-pool", DisableSyncd: true, CapacitySpec: capSpec},
			"reg.internal/ci:v1", "reg.internal/task-executor:v1.1.0", "reg.internal/execd:v1.1.0",
		},
		{
			CreateSandboxPoolInput{Name: "oaf-demo-pool", TaskExecutorImage: "override/te:v2", ExecdImage: "override/execd:v2", DisableSyncd: true, CapacitySpec: capSpec},
			"reg.internal/ci:v1", "override/te:v2", "override/execd:v2",
		},
	}
	for _, tc := range cases {
		if _, err := core.AdminCreateSandboxPool(tc.in, 0); err != nil {
			t.Fatal(err)
		}
	}
	h.mu.Lock()
	defer h.mu.Unlock()
	if len(h.Reqs) != len(cases) {
		t.Fatalf("requests = %d, want %d", len(h.Reqs), len(cases))
	}
	for i, tc := range cases {
		tpl := parsePresetTemplate(t, h.Reqs[i].Body)
		if tpl.Main.Image != tc.wantMain {
			t.Fatalf("case %d main image = %q, want %q", i, tpl.Main.Image, tc.wantMain)
		}
		initImages := map[string]string{}
		for _, ic := range tpl.InitContainers {
			initImages[ic.Name] = ic.Image
		}
		if got := initImages["task-executor-installer"]; got != tc.wantTE {
			t.Fatalf("case %d task-executor image = %q, want %q", i, got, tc.wantTE)
		}
		if got := initImages["execd-installer"]; got != tc.wantExecd {
			t.Fatalf("case %d execd image = %q, want %q", i, got, tc.wantExecd)
		}
	}
}

func TestCreateSandboxPoolImageFallbackPrecedence(t *testing.T) {
	capSpec := SandboxCapacitySpec{BufferMin: 1, BufferMax: 2, PoolMin: 1, PoolMax: 3}

	cases := []struct {
		name                        string
		platformDefaults            map[string]string
		cfgImage                    string
		cfgTE                       string
		cfgExecd                    string
		in                          CreateSandboxPoolInput
		wantMain, wantTE, wantExecd string
	}{
		{
			name:             "env fallback when db and request empty",
			platformDefaults: map[string]string{},
			cfgImage:         "  harbor.internal/ci:env  ",
			cfgTE:            "harbor.internal/te:env",
			cfgExecd:         "harbor.internal/execd:env",
			in:               CreateSandboxPoolInput{Name: "oaf-demo-pool", DisableSyncd: true, CapacitySpec: capSpec},
			wantMain:         "harbor.internal/ci:env",
			wantTE:           "harbor.internal/te:env",
			wantExecd:        "harbor.internal/execd:env",
		},
		{
			name: "db overrides env and request overrides db",
			platformDefaults: map[string]string{
				"SANDBOX_IMAGE":               "harbor.internal/ci:db",
				"SANDBOX_TASK_EXECUTOR_IMAGE": "harbor.internal/te:db",
			},
			cfgImage:  "harbor.internal/ci:env",
			cfgTE:     "harbor.internal/te:env",
			cfgExecd:  "harbor.internal/execd:env",
			in:        CreateSandboxPoolInput{Name: "oaf-demo-pool", Image: "harbor.internal/ci:req", DisableSyncd: true, CapacitySpec: capSpec},
			wantMain:  "harbor.internal/ci:req",
			wantTE:    "harbor.internal/te:db",
			wantExecd: "harbor.internal/execd:env",
		},
		{
			name:             "hardcoded fallback when all empty",
			platformDefaults: map[string]string{},
			cfgImage:         "   ",
			in:               CreateSandboxPoolInput{Name: "oaf-demo-pool", DisableSyncd: true, CapacitySpec: capSpec},
			wantMain:         sandboxPresetImageFallback,
			wantTE:           sandboxPresetTaskExecutorImage,
			wantExecd:        sandboxPresetExecdImage,
		},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			core, _, h, done := newProxyCore(t, tc.platformDefaults)
			defer done()
			core.Cfg.SandboxImage = tc.cfgImage
			core.Cfg.SandboxTaskExecutorImage = tc.cfgTE
			core.Cfg.SandboxExecdImage = tc.cfgExecd
			seedWsService(t, core, 1, "oaf-demo")
			h.srv.Config.Handler = h.handle(func(w http.ResponseWriter, r *http.Request, got recReq) {
				w.WriteHeader(http.StatusCreated)
				_, _ = w.Write([]byte(`{"name":"oaf-demo-pool"}`))
			})
			if _, err := core.AdminCreateSandboxPool(tc.in, 0); err != nil {
				t.Fatal(err)
			}
			h.mu.Lock()
			defer h.mu.Unlock()
			if len(h.Reqs) != 1 {
				t.Fatalf("requests = %d, want 1", len(h.Reqs))
			}
			tpl := parsePresetTemplate(t, h.Reqs[0].Body)
			if tpl.Main.Image != tc.wantMain {
				t.Fatalf("main image = %q, want %q", tpl.Main.Image, tc.wantMain)
			}
			initImages := map[string]string{}
			for _, ic := range tpl.InitContainers {
				initImages[ic.Name] = ic.Image
			}
			if got := initImages["task-executor-installer"]; got != tc.wantTE {
				t.Fatalf("task-executor image = %q, want %q", got, tc.wantTE)
			}
			if got := initImages["execd-installer"]; got != tc.wantExecd {
				t.Fatalf("execd image = %q, want %q", got, tc.wantExecd)
			}
		})
	}
}
