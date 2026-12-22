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
		{"bindings_put_no_token", http.MethodPut, "/api/v1/admin/skill-sync/bindings", "", http.StatusUnauthorized},
		{"config_get_no_token", http.MethodGet, "/api/v1/admin/skill-sync/config", "", http.StatusUnauthorized},
		{"config_put_no_token", http.MethodPut, "/api/v1/admin/skill-sync/config", "", http.StatusUnauthorized},
		{"runtime_get_no_token", http.MethodGet, "/api/v1/admin/skill-sync/runtime", "", http.StatusUnauthorized},
		{"bindings_get_no_token", http.MethodGet, "/api/v1/admin/skill-sync/bindings", "", http.StatusUnauthorized},
		{"config_get_valid_token", http.MethodGet, "/api/v1/admin/skill-sync/config", "Bearer admin-token", http.StatusOK},
		{"runtime_get_valid_token", http.MethodGet, "/api/v1/admin/skill-sync/runtime", "Bearer admin-token", http.StatusOK},
		{"bindings_get_valid_token", http.MethodGet, "/api/v1/admin/skill-sync/bindings", "Bearer admin-token", http.StatusOK},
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
	if data["schemaVersion"].(float64) != 1 {
		t.Fatalf("schemaVersion = %v, want 1", data["schemaVersion"])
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

func TestSkillSyncPutBindingsRejectsBadJSON(t *testing.T) {
	r, _, _, done := newTestServerToken(t, "admin-token")
	defer done()
	req := httptest.NewRequest(http.MethodPut, "/api/v1/admin/skill-sync/bindings", strings.NewReader("{not-json"))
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

func TestSkillSyncPutBindingsReturnsTargets(t *testing.T) {
	r, core, _, done := newTestServerToken(t, "admin-token")
	defer done()
	svc := store.ServiceEntity{K8sName: "oaf-demo", Status: store.StatusRunning, EnvJSON: `{"SKILL_STORAGE_TYPE":"s3"}`, ClusterURL: "http://oaf-demo-svc.test.svc.cluster.local:8100", ShortName: "demo"}
	if err := core.DB.Create(&svc).Error; err != nil {
		t.Fatal(err)
	}
	req := httptest.NewRequest(http.MethodPut, "/api/v1/admin/skill-sync/bindings",
		strings.NewReader(`{"bindings":[{"serviceK8sName":"oaf-demo","skillNamespace":"","skillName":"alpha","versionPin":"1.0.0","mode":"dry-run","enabled":true}]}`))
	req.Header.Set("Authorization", "Bearer admin-token")
	req.Header.Set("Content-Type", "application/json")
	w := doReq(t, r, req)
	if w.Code != http.StatusOK {
		t.Fatalf("status = %d, body: %s", w.Code, w.Body.String())
	}
	out := decodeBody(t, w)
	data := out["data"].(map[string]interface{})
	if data["count"].(float64) != 1 {
		t.Fatalf("count = %v, want 1", data["count"])
	}
	targets := data["targets"].(map[string]interface{})["targets"].([]interface{})
	if len(targets) != 1 {
		t.Fatalf("targets = %v, want 1", targets)
	}
	skills := targets[0].(map[string]interface{})["skills"].([]interface{})
	if len(skills) != 1 {
		t.Fatalf("skills = %v, want 1", skills)
	}
	ref := skills[0].(map[string]interface{})
	if ref["namespace"] != "" || ref["name"] != "alpha" {
		t.Fatalf("skill ref = %v, want empty namespace literal", ref)
	}
}

func TestSkillSyncPutBindingsValidationErrorsAre400(t *testing.T) {
	r, _, _, done := newTestServerToken(t, "admin-token")
	defer done()
	req := httptest.NewRequest(http.MethodPut, "/api/v1/admin/skill-sync/bindings",
		strings.NewReader(`{"bindings":[{"serviceK8sName":"oaf-missing","skillNamespace":"","skillName":"alpha","versionPin":"1.0.0"}]}`))
	req.Header.Set("Authorization", "Bearer admin-token")
	req.Header.Set("Content-Type", "application/json")
	w := doReq(t, r, req)
	if w.Code != http.StatusBadRequest {
		t.Fatalf("status = %d, want 400 (body: %s)", w.Code, w.Body.String())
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
	r, _, _, done := newTestServerToken(t, "admin-token")
	defer done()
	body := `{"proxyBaseUrl":"http://proxy.internal:18080","namespace":"public","username":"reader-ro","password":"page-pw-2","proxyTimeout":"30s","version":0}`
	req := httptest.NewRequest(http.MethodPut, "/api/v1/admin/skill-sync/config", strings.NewReader(body))
	req.Header.Set("Authorization", "Bearer admin-token")
	req.Header.Set("Content-Type", "application/json")
	put := doReq(t, r, req)
	if put.Code != http.StatusOK {
		t.Fatalf("put status = %d, want 200 (body: %s)", put.Code, put.Body.String())
	}
	if strings.Contains(put.Body.String(), "page-pw-2") || strings.Contains(put.Body.String(), "v1:") {
		t.Fatalf("put response leaks password material: %s", put.Body.String())
	}
	get := httptest.NewRequest(http.MethodGet, "/api/v1/admin/skill-sync/config", nil)
	get.Header.Set("Authorization", "Bearer admin-token")
	w := doReq(t, r, get)
	if w.Code != http.StatusOK {
		t.Fatalf("get status = %d, want 200 (body: %s)", w.Code, w.Body.String())
	}
	if strings.Contains(w.Body.String(), "page-pw-2") || strings.Contains(w.Body.String(), "v1:") {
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

func TestSkillSyncConfigPutConflictReturns409(t *testing.T) {
	r, _, _, done := newTestServerToken(t, "admin-token")
	defer done()
	first := `{"proxyBaseUrl":"http://proxy.internal:18080","namespace":"public","username":"reader-ro","password":"page-pw-2","proxyTimeout":"30s","version":0}`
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
	bindings := `{"bindings":[{"serviceK8sName":"oaf-s3-running","skillNamespace":"public","skillName":"alpha","versionPin":"1.0.0","mode":"apply"}]}`
	bindReq := httptest.NewRequest(http.MethodPut, "/api/v1/admin/skill-sync/bindings", strings.NewReader(bindings))
	bindReq.Header.Set("Authorization", "Bearer admin-token")
	bindReq.Header.Set("Content-Type", "application/json")
	if w := doReq(t, r, bindReq); w.Code != http.StatusOK {
		t.Fatalf("put bindings status = %d (body: %s)", w.Code, w.Body.String())
	}
	config := `{"proxyBaseUrl":"http://proxy.internal:18080","namespace":"public","username":"reader-ro","password":"page-pw-2","proxyTimeout":"30s","version":0}`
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
	if data["configVersion"].(float64) != 1 {
		t.Fatalf("configVersion = %v, want 1", data["configVersion"])
	}
	cfg, ok := data["config"].(map[string]interface{})
	if !ok {
		t.Fatalf("config missing: %v", data)
	}
	if cfg["password"] != "page-pw-2" {
		t.Fatalf("config.password = %v, want plaintext for syncer", cfg["password"])
	}
	if cfg["proxyBaseUrl"] != "http://proxy.internal:18080" || cfg["namespace"] != "public" {
		t.Fatalf("config = %v", cfg)
	}
	targets, ok := data["targets"].([]interface{})
	if !ok || len(targets) != 1 {
		t.Fatalf("targets = %v, want 1 target", data["targets"])
	}
}

func TestSkillSyncBindingsGetReturnsRows(t *testing.T) {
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
	bindings := `{"bindings":[{"serviceK8sName":"oaf-s3-running","skillNamespace":"public","skillName":"alpha","versionPin":"1.0.0","mode":"apply","enabled":true,"note":"keep"}]}`
	put := httptest.NewRequest(http.MethodPut, "/api/v1/admin/skill-sync/bindings", strings.NewReader(bindings))
	put.Header.Set("Authorization", "Bearer admin-token")
	put.Header.Set("Content-Type", "application/json")
	if w := doReq(t, r, put); w.Code != http.StatusOK {
		t.Fatalf("put bindings status = %d (body: %s)", w.Code, w.Body.String())
	}
	req := httptest.NewRequest(http.MethodGet, "/api/v1/admin/skill-sync/bindings", nil)
	req.Header.Set("Authorization", "Bearer admin-token")
	w := doReq(t, r, req)
	if w.Code != http.StatusOK {
		t.Fatalf("get bindings status = %d, want 200 (body: %s)", w.Code, w.Body.String())
	}
	data := decodeBody(t, w)["data"].(map[string]interface{})
	if data["schemaVersion"].(float64) != 1 {
		t.Fatalf("schemaVersion = %v, want 1", data["schemaVersion"])
	}
	rows, ok := data["bindings"].([]interface{})
	if !ok || len(rows) != 1 {
		t.Fatalf("bindings = %v, want 1 row", data["bindings"])
	}
	row := rows[0].(map[string]interface{})
	if row["id"].(float64) <= 0 {
		t.Fatalf("id = %v, want > 0", row["id"])
	}
	if row["serviceK8sName"] != "oaf-s3-running" || row["skillName"] != "alpha" || row["mode"] != "apply" {
		t.Fatalf("row = %v", row)
	}
	if row["enabled"] != true || row["note"] != "keep" {
		t.Fatalf("row = %v, want enabled + note", row)
	}
	if row["createdAt"] == "" || row["updatedAt"] == "" {
		t.Fatalf("row timestamps missing: %v", row)
	}
}
