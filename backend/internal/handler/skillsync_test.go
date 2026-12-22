package handler

import (
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"

	"agent-manager/backend/internal/store"
)

func TestSkillSyncEndpointsRequireAdminAuth(t *testing.T) {
	r, _, _, done := newTestServerToken(t, "admin-token")
	defer done()
	cases := []struct {
		name   string
		method string
		path   string
		header string
		want   int
	}{
		{"targets_no_token", http.MethodGet, "/api/v1/admin/skill-sync/targets", "", http.StatusUnauthorized},
		{"targets_wrong_token", http.MethodGet, "/api/v1/admin/skill-sync/targets", "Bearer wrong-token", http.StatusUnauthorized},
		{"targets_valid_token", http.MethodGet, "/api/v1/admin/skill-sync/targets", "Bearer admin-token", http.StatusOK},
		{"cursor_get_valid_token", http.MethodGet, "/api/v1/admin/skill-sync/cursor", "Bearer admin-token", http.StatusOK},
		{"cursor_put_no_token", http.MethodPut, "/api/v1/admin/skill-sync/cursor", "", http.StatusUnauthorized},
		{"config_get_no_token", http.MethodGet, "/api/v1/admin/skill-sync/config", "", http.StatusUnauthorized},
		{"config_put_no_token", http.MethodPut, "/api/v1/admin/skill-sync/config", "", http.StatusUnauthorized},
		{"runtime_get_no_token", http.MethodGet, "/api/v1/admin/skill-sync/runtime", "", http.StatusUnauthorized},
		{"config_get_valid_token", http.MethodGet, "/api/v1/admin/skill-sync/config", "Bearer admin-token", http.StatusOK},
		{"runtime_get_valid_token", http.MethodGet, "/api/v1/admin/skill-sync/runtime", "Bearer admin-token", http.StatusOK},
		{"config_put_missing_version", http.MethodPut, "/api/v1/admin/skill-sync/config", "Bearer admin-token", http.StatusBadRequest},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			req := httptest.NewRequest(tc.method, tc.path, strings.NewReader(`{}`))
			req.Header.Set("Content-Type", "application/json")
			if tc.header != "" {
				req.Header.Set("Authorization", tc.header)
			}
			w := doReq(t, r, req)
			if w.Code != tc.want {
				t.Fatalf("status = %d, want %d (body: %s)", w.Code, tc.want, w.Body.String())
			}
		})
	}
}

func TestSkillSyncBindingsEndpointsAreRemoved(t *testing.T) {
	r, _, _, done := newTestServerToken(t, "admin-token")
	defer done()
	cases := []struct {
		method string
		body   string
	}{
		{http.MethodGet, ""},
		{http.MethodPut, `{"bindings":[]}`},
	}
	for _, tc := range cases {
		t.Run(tc.method, func(t *testing.T) {
			req := httptest.NewRequest(tc.method, "/api/v1/admin/skill-sync/bindings", strings.NewReader(tc.body))
			req.Header.Set("Authorization", "Bearer admin-token")
			req.Header.Set("Content-Type", "application/json")
			w := doReq(t, r, req)
			if w.Code != http.StatusNotFound {
				t.Fatalf("status = %d, want 404 (body: %s)", w.Code, w.Body.String())
			}
		})
	}
}

func TestSkillSyncTargetsEmptyDatabaseReturnsEmptyArray(t *testing.T) {
	r, _, _, done := newTestServerToken(t, "admin-token")
	defer done()
	req := httptest.NewRequest(http.MethodGet, "/api/v1/admin/skill-sync/targets", nil)
	req.Header.Set("Authorization", "Bearer admin-token")
	w := doReq(t, r, req)
	if w.Code != http.StatusOK {
		t.Fatalf("status = %d, body: %s", w.Code, w.Body.String())
	}
	out := decodeBody(t, w)
	data, ok := out["data"].(map[string]interface{})
	if !ok {
		t.Fatalf("data missing: %s", w.Body.String())
	}
	targets, ok := data["targets"].([]interface{})
	if !ok {
		t.Fatalf("targets must be an array, got %v", data["targets"])
	}
	if len(targets) != 0 {
		t.Fatalf("targets = %v, want empty array", targets)
	}
	if data["schemaVersion"].(float64) != 2 {
		t.Fatalf("schemaVersion = %v, want 2", data["schemaVersion"])
	}
	if data["generatedAt"] == "" {
		t.Fatalf("generatedAt missing: %v", data)
	}
}

func TestSkillSyncTargetsRejectsInvalidIncludeDisabled(t *testing.T) {
	r, _, _, done := newTestServerToken(t, "admin-token")
	defer done()
	req := httptest.NewRequest(http.MethodGet, "/api/v1/admin/skill-sync/targets?includeDisabled=2", nil)
	req.Header.Set("Authorization", "Bearer admin-token")
	w := doReq(t, r, req)
	if w.Code != http.StatusBadRequest {
		t.Fatalf("status = %d, want 400 (body: %s)", w.Code, w.Body.String())
	}
}

func TestSkillSyncCursorQueryToleratesUnknownState(t *testing.T) {
	r, _, _, done := newTestServerToken(t, "admin-token")
	defer done()
	req := httptest.NewRequest(http.MethodGet, "/api/v1/admin/skill-sync/cursor?state=bogus&namespace=public&skill=alpha", nil)
	req.Header.Set("Authorization", "Bearer admin-token")
	w := doReq(t, r, req)
	if w.Code != http.StatusOK {
		t.Fatalf("status = %d, want 200 (body: %s)", w.Code, w.Body.String())
	}
	out := decodeBody(t, w)
	data := out["data"].(map[string]interface{})
	rows, ok := data["rows"].([]interface{})
	if !ok || len(rows) != 0 {
		t.Fatalf("rows = %v, want empty array", data["rows"])
	}
	if data["schemaVersion"].(float64) != 1 {
		t.Fatalf("schemaVersion = %v, want 1", data["schemaVersion"])
	}
}

func TestSkillSyncPutCursorRejectsBadJSON(t *testing.T) {
	r, _, _, done := newTestServerToken(t, "admin-token")
	defer done()
	req := httptest.NewRequest(http.MethodPut, "/api/v1/admin/skill-sync/cursor", strings.NewReader("{not-json"))
	req.Header.Set("Authorization", "Bearer admin-token")
	req.Header.Set("Content-Type", "application/json")
	w := doReq(t, r, req)
	if w.Code != http.StatusBadRequest {
		t.Fatalf("status = %d, want 400 (body: %s)", w.Code, w.Body.String())
	}
}

func TestSkillSyncCursorUpsertViaAdminToken(t *testing.T) {
	r, core, _, done := newTestServerToken(t, "admin-token")
	defer done()
	req := httptest.NewRequest(http.MethodPut, "/api/v1/admin/skill-sync/cursor",
		strings.NewReader(`{"schemaVersion":1,"rows":[{"namespace":"public","skillName":"alpha","target":"oaf-demo","state":"applied","resolvedVersion":"1.0.0"}]}`))
	req.Header.Set("Authorization", "Bearer admin-token")
	req.Header.Set("Content-Type", "application/json")
	w := doReq(t, r, req)
	if w.Code != http.StatusOK {
		t.Fatalf("status = %d, body: %s", w.Code, w.Body.String())
	}
	out := decodeBody(t, w)
	data := out["data"].(map[string]interface{})
	if data["upserted"].(float64) != 1 {
		t.Fatalf("upserted = %v, want 1", data["upserted"])
	}
	rows := []store.NacosSkillCursor{}
	if err := core.DB.Find(&rows).Error; err != nil {
		t.Fatal(err)
	}
	if len(rows) != 1 || rows[0].State != "applied" || rows[0].TargetService != "oaf-demo" {
		t.Fatalf("stored rows = %+v", rows)
	}
	req2 := httptest.NewRequest(http.MethodGet, "/api/v1/admin/skill-sync/cursor?state=applied", nil)
	req2.Header.Set("Authorization", "Bearer admin-token")
	w2 := doReq(t, r, req2)
	if w2.Code != http.StatusOK {
		t.Fatalf("cursor get status = %d, body: %s", w2.Code, w2.Body.String())
	}
	listOut := decodeBody(t, w2)
	rowsJSON := listOut["data"].(map[string]interface{})["rows"].([]interface{})
	if len(rowsJSON) != 1 {
		t.Fatalf("cursor rows = %v, want 1", rowsJSON)
	}
	first := rowsJSON[0].(map[string]interface{})
	if first["target"] != "oaf-demo" || first["skillName"] != "alpha" || first["namespace"] != "public" {
		t.Fatalf("cursor row json shape = %v, want target/skillName/namespace", first)
	}
	if _, ok := first["updatedAt"]; !ok {
		t.Fatalf("cursor row missing updatedAt: %v", first)
	}
}

func TestSkillSyncRoutesBypassLegacyAuthMiddleware(t *testing.T) {
	r, _, _, done := newTestServerToken(t, "")
	defer done()
	req := httptest.NewRequest(http.MethodGet, "/api/v1/admin/skill-sync/targets", nil)
	w := doReq(t, r, req)
	if w.Code != http.StatusUnauthorized {
		t.Fatalf("admin route must be guarded by RequireAdmin, got %d", w.Code)
	}
	legacy := httptest.NewRequest(http.MethodGet, "/api/v1/packages", nil)
	w2 := doReq(t, r, legacy)
	if w2.Code != http.StatusOK {
		t.Fatalf("legacy route without AUTH_TOKEN must stay open, got %d", w2.Code)
	}
}

func TestSkillSyncConfigEndpointsNeverLeakPassword(t *testing.T) {
	r, core, _, done := newTestServerToken(t, "admin-token")
	defer done()
	svc := store.ServiceEntity{K8sName: "oaf-demo", Status: store.StatusRunning, ClusterURL: "http://oaf-demo-svc.test.svc.cluster.local:8100", EnvJSON: `{"SKILL_STORAGE_TYPE":"s3"}`, ShortName: "demo"}
	if err := core.DB.Create(&svc).Error; err != nil {
		t.Fatalf("seed service: %v", err)
	}
	body := `{"proxyBaseUrl":"http://proxy.internal:18080","namespace":"public","username":"reader-ro","password":"unit-test-pw","proxyTimeout":"30s","targetServices":["oaf-demo"],"version":0}`
	req := httptest.NewRequest(http.MethodPut, "/api/v1/admin/skill-sync/config", strings.NewReader(body))
	req.Header.Set("Authorization", "Bearer admin-token")
	req.Header.Set("Content-Type", "application/json")
	put := doReq(t, r, req)
	if put.Code != http.StatusOK {
		t.Fatalf("put status = %d, want 200 (body: %s)", put.Code, put.Body.String())
	}
	if strings.Contains(put.Body.String(), "unit-test-pw") || strings.Contains(put.Body.String(), "v1:") {
		t.Fatalf("put response leaks password material: %s", put.Body.String())
	}
	get := httptest.NewRequest(http.MethodGet, "/api/v1/admin/skill-sync/config", nil)
	get.Header.Set("Authorization", "Bearer admin-token")
	w := doReq(t, r, get)
	if w.Code != http.StatusOK {
		t.Fatalf("get status = %d, want 200 (body: %s)", w.Code, w.Body.String())
	}
	if strings.Contains(w.Body.String(), "unit-test-pw") || strings.Contains(w.Body.String(), "v1:") {
		t.Fatalf("get response leaks password material: %s", w.Body.String())
	}
	data := decodeBody(t, w)["data"].(map[string]interface{})
	if data["configured"] != true || data["passwordConfigured"] != true {
		t.Fatalf("data = %v, want configured + passwordConfigured", data)
	}
	if data["version"].(float64) != 1 {
		t.Fatalf("version = %v, want 1", data["version"])
	}
	if data["updatedBy"] != "token" {
		t.Fatalf("updatedBy = %v, want token (AUTH_TOKEN operator)", data["updatedBy"])
	}
	if _, ok := data["password"]; ok {
		t.Fatalf("data must not carry a password field: %v", data)
	}
}

func TestSkillSyncPutConfigConflictReturns409(t *testing.T) {
	r, core, _, done := newTestServerToken(t, "admin-token")
	defer done()
	svc := store.ServiceEntity{K8sName: "oaf-demo", Status: store.StatusRunning, ClusterURL: "http://oaf-demo-svc.test.svc.cluster.local:8100", EnvJSON: `{"SKILL_STORAGE_TYPE":"s3"}`, ShortName: "demo"}
	if err := core.DB.Create(&svc).Error; err != nil {
		t.Fatalf("seed service: %v", err)
	}
	first := `{"proxyBaseUrl":"http://proxy.internal:18080","namespace":"public","username":"reader-ro","password":"unit-test-pw","proxyTimeout":"30s","targetServices":["oaf-demo"],"version":0}`
	req := httptest.NewRequest(http.MethodPut, "/api/v1/admin/skill-sync/config", strings.NewReader(first))
	req.Header.Set("Authorization", "Bearer admin-token")
	req.Header.Set("Content-Type", "application/json")
	if w := doReq(t, r, req); w.Code != http.StatusOK {
		t.Fatalf("first put status = %d, want 200 (body: %s)", w.Code, w.Body.String())
	}
	stale := httptest.NewRequest(http.MethodPut, "/api/v1/admin/skill-sync/config", strings.NewReader(first))
	stale.Header.Set("Authorization", "Bearer admin-token")
	stale.Header.Set("Content-Type", "application/json")
	w := doReq(t, r, stale)
	if w.Code != http.StatusConflict {
		t.Fatalf("stale put status = %d, want 409 (body: %s)", w.Code, w.Body.String())
	}
	if !strings.Contains(w.Body.String(), "conflict") {
		t.Fatalf("409 message must mention conflict: %s", w.Body.String())
	}
}

func TestSkillSyncRuntimeReturnsConfigAndTargets(t *testing.T) {
	r, core, _, done := newTestServerToken(t, "admin-token")
	defer done()
	svc := store.ServiceEntity{
		K8sName:    "oaf-s3-running",
		Status:     store.StatusRunning,
		ClusterURL: "http://oaf-s3-running-svc.test.svc.cluster.local:8100",
		EnvJSON:    `{"SKILL_STORAGE_TYPE":"s3"}`,
		ShortName:  "s3-running",
	}
	if err := core.DB.Create(&svc).Error; err != nil {
		t.Fatalf("seed service: %v", err)
	}
	config := `{"proxyBaseUrl":"http://proxy.internal:18080","namespace":"public","username":"reader-ro","password":"unit-test-pw","proxyTimeout":"30s","targetServices":["oaf-s3-running"],"version":0}`
	cfgReq := httptest.NewRequest(http.MethodPut, "/api/v1/admin/skill-sync/config", strings.NewReader(config))
	cfgReq.Header.Set("Authorization", "Bearer admin-token")
	cfgReq.Header.Set("Content-Type", "application/json")
	if w := doReq(t, r, cfgReq); w.Code != http.StatusOK {
		t.Fatalf("put config status = %d (body: %s)", w.Code, w.Body.String())
	}
	req := httptest.NewRequest(http.MethodGet, "/api/v1/admin/skill-sync/runtime", nil)
	req.Header.Set("Authorization", "Bearer admin-token")
	w := doReq(t, r, req)
	if w.Code != http.StatusOK {
		t.Fatalf("runtime status = %d, want 200 (body: %s)", w.Code, w.Body.String())
	}
	data := decodeBody(t, w)["data"].(map[string]interface{})
	if data["schemaVersion"].(float64) != 2 {
		t.Fatalf("runtime schemaVersion = %v, want 2", data["schemaVersion"])
	}
	if data["configVersion"].(float64) != 1 {
		t.Fatalf("configVersion = %v, want 1", data["configVersion"])
	}
	cfg, ok := data["config"].(map[string]interface{})
	if !ok {
		t.Fatalf("config missing: %v", data)
	}
	if cfg["password"] != "unit-test-pw" {
		t.Fatalf("config.password = %v, want plaintext for syncer", cfg["password"])
	}
	if cfg["proxyBaseUrl"] != "http://proxy.internal:18080" || cfg["namespace"] != "public" {
		t.Fatalf("config = %v", cfg)
	}
	if _, ok := cfg["targetServices"]; ok {
		t.Fatalf("runtime config must not carry targetServices: %v", cfg)
	}
	targets, ok := data["targets"].([]interface{})
	if !ok || len(targets) != 1 {
		t.Fatalf("targets = %v, want 1 target", data["targets"])
	}
}

func TestSkillSyncRuntimeTargetsHaveNoSkillsField(t *testing.T) {
	r, core, _, done := newTestServerToken(t, "admin-token")
	defer done()
	svc := store.ServiceEntity{
		K8sName:    "oaf-s3-running",
		Status:     store.StatusRunning,
		ClusterURL: "http://oaf-s3-running-svc.test.svc.cluster.local:8100",
		EnvJSON:    `{"SKILL_STORAGE_TYPE":"s3"}`,
		ShortName:  "s3-running",
	}
	if err := core.DB.Create(&svc).Error; err != nil {
		t.Fatalf("seed service: %v", err)
	}
	config := `{"proxyBaseUrl":"http://proxy.internal:18080","namespace":"public","username":"reader-ro","password":"unit-test-pw","proxyTimeout":"30s","targetServices":["oaf-s3-running"],"version":0}`
	cfgReq := httptest.NewRequest(http.MethodPut, "/api/v1/admin/skill-sync/config", strings.NewReader(config))
	cfgReq.Header.Set("Authorization", "Bearer admin-token")
	cfgReq.Header.Set("Content-Type", "application/json")
	if w := doReq(t, r, cfgReq); w.Code != http.StatusOK {
		t.Fatalf("put config status = %d (body: %s)", w.Code, w.Body.String())
	}
	for _, path := range []string{"/api/v1/admin/skill-sync/runtime", "/api/v1/admin/skill-sync/targets"} {
		req := httptest.NewRequest(http.MethodGet, path, nil)
		req.Header.Set("Authorization", "Bearer admin-token")
		w := doReq(t, r, req)
		if w.Code != http.StatusOK {
			t.Fatalf("%s status = %d, want 200 (body: %s)", path, w.Code, w.Body.String())
		}
		data := decodeBody(t, w)["data"].(map[string]interface{})
		if data["schemaVersion"].(float64) != 2 {
			t.Fatalf("%s schemaVersion = %v, want 2", path, data["schemaVersion"])
		}
		targets, ok := data["targets"].([]interface{})
		if !ok || len(targets) != 1 {
			t.Fatalf("%s targets = %v, want 1 target", path, data["targets"])
		}
		row, ok := targets[0].(map[string]interface{})
		if !ok {
			t.Fatalf("%s target shape = %v", path, targets[0])
		}
		if _, exists := row["skills"]; exists {
			t.Fatalf("%s target must not carry skills: %v", path, row)
		}
	}
}

func TestSkillSyncPutConfigRejectsEmptyTargetServicesIs400(t *testing.T) {
	r, _, _, done := newTestServerToken(t, "admin-token")
	defer done()
	body := `{"proxyBaseUrl":"http://proxy.internal:18080","namespace":"public","username":"reader-ro","password":"unit-test-pw","proxyTimeout":"30s","targetServices":[],"version":0}`
	req := httptest.NewRequest(http.MethodPut, "/api/v1/admin/skill-sync/config", strings.NewReader(body))
	req.Header.Set("Authorization", "Bearer admin-token")
	req.Header.Set("Content-Type", "application/json")
	w := doReq(t, r, req)
	if w.Code != http.StatusBadRequest {
		t.Fatalf("status = %d, want 400 (body: %s)", w.Code, w.Body.String())
	}
}

func TestSkillSyncConfigResponseIncludesTargetServices(t *testing.T) {
	r, core, _, done := newTestServerToken(t, "admin-token")
	defer done()
	svc := store.ServiceEntity{K8sName: "oaf-demo", Status: store.StatusRunning, ClusterURL: "http://oaf-demo-svc.test.svc.cluster.local:8100", EnvJSON: `{"SKILL_STORAGE_TYPE":"s3"}`, ShortName: "demo"}
	if err := core.DB.Create(&svc).Error; err != nil {
		t.Fatalf("seed service: %v", err)
	}
	body := `{"proxyBaseUrl":"http://proxy.internal:18080","namespace":"public","username":"reader-ro","password":"unit-test-pw","proxyTimeout":"30s","targetServices":["oaf-demo"],"version":0}`
	req := httptest.NewRequest(http.MethodPut, "/api/v1/admin/skill-sync/config", strings.NewReader(body))
	req.Header.Set("Authorization", "Bearer admin-token")
	req.Header.Set("Content-Type", "application/json")
	if w := doReq(t, r, req); w.Code != http.StatusOK {
		t.Fatalf("put status = %d, want 200 (body: %s)", w.Code, w.Body.String())
	}
	get := httptest.NewRequest(http.MethodGet, "/api/v1/admin/skill-sync/config", nil)
	get.Header.Set("Authorization", "Bearer admin-token")
	w := doReq(t, r, get)
	if w.Code != http.StatusOK {
		t.Fatalf("get status = %d, want 200 (body: %s)", w.Code, w.Body.String())
	}
	data := decodeBody(t, w)["data"].(map[string]interface{})
	values, ok := data["targetServices"].([]interface{})
	if !ok || len(values) != 1 || values[0] != "oaf-demo" {
		t.Fatalf("targetServices = %v, want [oaf-demo]", data["targetServices"])
	}
}
