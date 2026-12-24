package handler

import (
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/gin-gonic/gin"

	"agent-manager/backend/internal/service"
	"agent-manager/backend/internal/store"
)

func seedHandlerSkillSyncSource(t *testing.T, core *service.Core) store.NacosSkillSyncSource {
	t.Helper()
	row := store.NacosSkillSyncSource{
		SortOrder:      0,
		ProxyBaseURL:   "http://proxy.internal:18080",
		Namespace:      "public",
		Username:       "reader-ro",
		PasswordCipher: "cipher",
		ProxyTimeout:   "30s",
		CreatedAt:      time.Now().UTC(),
		UpdatedAt:      time.Now().UTC(),
	}
	if err := core.DB.Create(&row).Error; err != nil {
		t.Fatal(err)
	}
	return row
}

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
		{"verify_no_token", http.MethodPost, "/api/v1/admin/skill-sync/verify", "", http.StatusUnauthorized},
		{"config_get_valid_token", http.MethodGet, "/api/v1/admin/skill-sync/config", "Bearer admin-token", http.StatusOK},
		{"runtime_get_valid_token", http.MethodGet, "/api/v1/admin/skill-sync/runtime", "Bearer admin-token", http.StatusOK},
		{"verify_missing_params_with_token", http.MethodPost, "/api/v1/admin/skill-sync/verify", "Bearer admin-token", http.StatusBadRequest},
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
	if data["schemaVersion"].(float64) != 2 {
		t.Fatalf("schemaVersion = %v, want 2", data["schemaVersion"])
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
	source := seedHandlerSkillSyncSource(t, core)
	req := httptest.NewRequest(http.MethodPut, "/api/v1/admin/skill-sync/cursor",
		strings.NewReader(`{"schemaVersion":2,"rows":[{"namespace":"public","skillName":"alpha","target":"oaf-demo","state":"applied","resolvedVersion":"1.0.0"}]}`))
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
	if rows[0].SourceID != source.ID {
		t.Fatalf("stored source = %d, want the default source id %d", rows[0].SourceID, source.ID)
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
	if first["source"].(float64) != float64(source.ID) {
		t.Fatalf("cursor row source = %v, want %d", first["source"], source.ID)
	}
	if _, ok := first["updatedAt"]; !ok {
		t.Fatalf("cursor row missing updatedAt: %v", first)
	}
}

func TestSkillSyncCursorQueryRejectsInvalidSource(t *testing.T) {
	r, _, _, done := newTestServerToken(t, "admin-token")
	defer done()
	for _, raw := range []string{"abc", "-1", "1.5"} {
		req := httptest.NewRequest(http.MethodGet, "/api/v1/admin/skill-sync/cursor?source="+raw, nil)
		req.Header.Set("Authorization", "Bearer admin-token")
		w := doReq(t, r, req)
		if w.Code != http.StatusBadRequest {
			t.Fatalf("source=%s status = %d, want 400 (body: %s)", raw, w.Code, w.Body.String())
		}
	}
	ok := httptest.NewRequest(http.MethodGet, "/api/v1/admin/skill-sync/cursor?source=2", nil)
	ok.Header.Set("Authorization", "Bearer admin-token")
	if w := doReq(t, r, ok); w.Code != http.StatusOK {
		t.Fatalf("source=2 status = %d, want 200 (body: %s)", w.Code, w.Body.String())
	}
}

func TestSkillSyncVerifyEndpointReturnsResultPayload(t *testing.T) {
	r, core, _, done := newTestServerToken(t, "admin-token")
	defer done()
	seedHandlerSkillSyncSource(t, core)
	body := `{"proxyBaseUrl":"http://127.0.0.1:1","namespace":"public","username":"reader-ro","password":"unit-test-pw","proxyTimeout":"30s"}`
	req := httptest.NewRequest(http.MethodPost, "/api/v1/admin/skill-sync/verify", strings.NewReader(body))
	req.Header.Set("Authorization", "Bearer admin-token")
	req.Header.Set("Content-Type", "application/json")
	w := doReq(t, r, req)
	if w.Code != http.StatusOK {
		t.Fatalf("status = %d, want 200 (body: %s)", w.Code, w.Body.String())
	}
	if strings.Contains(w.Body.String(), "unit-test-pw") {
		t.Fatalf("verify response leaks the password: %s", w.Body.String())
	}
	data := decodeBody(t, w)["data"].(map[string]interface{})
	if data["ok"] != false {
		t.Fatalf("ok = %v, want false for an unreachable upstream", data["ok"])
	}
	for _, field := range []string{"status", "message", "skillCount", "durationMs", "httpStatus", "upstreamCode", "checkedAt"} {
		if _, ok := data[field]; !ok {
			t.Fatalf("verify response missing %q: %v", field, data)
		}
	}
}

func TestSkillSyncVerifyEndpointRejectsMissingBaseURL(t *testing.T) {
	r, _, _, done := newTestServerToken(t, "admin-token")
	defer done()
	body := `{"namespace":"public","username":"reader-ro","password":"unit-test-pw","proxyTimeout":"30s"}`
	req := httptest.NewRequest(http.MethodPost, "/api/v1/admin/skill-sync/verify", strings.NewReader(body))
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
	if data["schemaVersion"].(float64) != 4 {
		t.Fatalf("runtime schemaVersion = %v, want 4", data["schemaVersion"])
	}
	sources, ok := data["sources"].([]interface{})
	if !ok || len(sources) != 1 {
		t.Fatalf("runtime sources = %v, want 1 source", data["sources"])
	}
	sourceRow, ok := sources[0].(map[string]interface{})
	if !ok {
		t.Fatalf("runtime source shape = %v", sources[0])
	}
	if sourceRow["password"] != "unit-test-pw" {
		t.Fatalf("runtime source password = %v, want plaintext for syncer", sourceRow["password"])
	}
	if sourceRow["proxyBaseUrl"] != "http://proxy.internal:18080" || sourceRow["namespace"] != "public" {
		t.Fatalf("runtime source = %v", sourceRow)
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
		wantVersion := float64(2)
		if strings.HasSuffix(path, "/runtime") {
			wantVersion = 4
		}
		req := httptest.NewRequest(http.MethodGet, path, nil)
		req.Header.Set("Authorization", "Bearer admin-token")
		w := doReq(t, r, req)
		if w.Code != http.StatusOK {
			t.Fatalf("%s status = %d, want 200 (body: %s)", path, w.Code, w.Body.String())
		}
		data := decodeBody(t, w)["data"].(map[string]interface{})
		if data["schemaVersion"].(float64) != wantVersion {
			t.Fatalf("%s schemaVersion = %v, want %v", path, data["schemaVersion"], wantVersion)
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

func TestSkillSyncPutConfigAllowsEmptyTargetServices(t *testing.T) {
	r, _, _, done := newTestServerToken(t, "admin-token")
	defer done()
	body := `{"proxyBaseUrl":"http://proxy.internal:18080","namespace":"public","username":"reader-ro","password":"unit-test-pw","proxyTimeout":"30s","targetServices":[],"version":0}`
	req := httptest.NewRequest(http.MethodPut, "/api/v1/admin/skill-sync/config", strings.NewReader(body))
	req.Header.Set("Authorization", "Bearer admin-token")
	req.Header.Set("Content-Type", "application/json")
	w := doReq(t, r, req)
	if w.Code != http.StatusOK {
		t.Fatalf("status = %d, want 200 (body: %s)", w.Code, w.Body.String())
	}
	data := decodeBody(t, w)["data"].(map[string]interface{})
	targets, ok := data["targetServices"].([]interface{})
	if !ok || len(targets) != 0 {
		t.Fatalf("targetServices = %v, want empty array", data["targetServices"])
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

func TestSkillSyncConfigResponseCarriesSourcesWithoutPasswords(t *testing.T) {
	r, core, _, done := newTestServerToken(t, "admin-token")
	defer done()
	svc := store.ServiceEntity{K8sName: "oaf-demo", Status: store.StatusRunning, ClusterURL: "http://oaf-demo-svc.test.svc.cluster.local:8100", EnvJSON: `{"SKILL_STORAGE_TYPE":"s3"}`, ShortName: "demo"}
	if err := core.DB.Create(&svc).Error; err != nil {
		t.Fatalf("seed service: %v", err)
	}
	body := `{"sources":[{"proxyBaseUrl":"http://proxy-a.internal:18080","namespace":"public","username":"reader-a","password":"pw-alpha","proxyTimeout":"30s"},{"proxyBaseUrl":"http://proxy-b.internal:18080","namespace":"internal","username":"reader-b","password":"pw-beta","proxyTimeout":"45s"}],"targetServices":["oaf-demo"],"version":0}`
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
	if strings.Contains(w.Body.String(), "pw-alpha") || strings.Contains(w.Body.String(), "pw-beta") || strings.Contains(w.Body.String(), "v1:") {
		t.Fatalf("config response leaks password material: %s", w.Body.String())
	}
	data := decodeBody(t, w)["data"].(map[string]interface{})
	sources, ok := data["sources"].([]interface{})
	if !ok || len(sources) != 2 {
		t.Fatalf("sources = %v, want 2 sources", data["sources"])
	}
	first, ok := sources[0].(map[string]interface{})
	if !ok {
		t.Fatalf("source shape = %v", sources[0])
	}
	if _, exists := first["password"]; exists {
		t.Fatalf("source must not carry a password field: %v", first)
	}
	if first["passwordConfigured"] != true || first["sortOrder"].(float64) != 0 {
		t.Fatalf("source[0] = %v, want passwordConfigured and sortOrder 0", first)
	}
	if first["id"].(float64) <= 0 {
		t.Fatalf("source[0] id = %v, want a persisted id", first["id"])
	}
	if data["proxyBaseUrl"] != "http://proxy-a.internal:18080" || data["namespace"] != "public" {
		t.Fatalf("mirror fields = %v, want source[0] mirrored", data)
	}
	if data["passwordConfigured"] != true {
		t.Fatalf("mirror passwordConfigured = %v, want true", data["passwordConfigured"])
	}
}

func TestSkillSyncConfigPerSourceTargetsAndRuntimeSourceTargets(t *testing.T) {
	r, core, _, done := newTestServerToken(t, "admin-token")
	defer done()
	for _, name := range []string{"oaf-a", "oaf-b"} {
		svc := store.ServiceEntity{
			K8sName:    name,
			Status:     store.StatusRunning,
			ClusterURL: "http://" + name + "-svc.test.svc.cluster.local:8100",
			EnvJSON:    `{"SKILL_STORAGE_TYPE":"s3"}`,
			ShortName:  name,
		}
		if err := core.DB.Create(&svc).Error; err != nil {
			t.Fatalf("seed service: %v", err)
		}
	}
	body := `{"sources":[{"proxyBaseUrl":"http://proxy-a.internal:18080","namespace":"public","username":"reader-a","password":"pw-alpha","proxyTimeout":"30s","targetServices":["oaf-a"]},{"proxyBaseUrl":"http://proxy-b.internal:18080","namespace":"internal","username":"reader-b","password":"pw-beta","proxyTimeout":"45s","targetServices":["oaf-b"]}],"version":0}`
	putReq := httptest.NewRequest(http.MethodPut, "/api/v1/admin/skill-sync/config", strings.NewReader(body))
	putReq.Header.Set("Authorization", "Bearer admin-token")
	putReq.Header.Set("Content-Type", "application/json")
	if w := doReq(t, r, putReq); w.Code != http.StatusOK {
		t.Fatalf("put status = %d, want 200 (body: %s)", w.Code, w.Body.String())
	}
	getReq := httptest.NewRequest(http.MethodGet, "/api/v1/admin/skill-sync/config", nil)
	getReq.Header.Set("Authorization", "Bearer admin-token")
	getW := doReq(t, r, getReq)
	if getW.Code != http.StatusOK {
		t.Fatalf("get status = %d, want 200 (body: %s)", getW.Code, getW.Body.String())
	}
	data := decodeBody(t, getW)["data"].(map[string]interface{})
	top, ok := data["targetServices"].([]interface{})
	if !ok || len(top) != 2 || top[0] != "oaf-a" || top[1] != "oaf-b" {
		t.Fatalf("targetServices = %v, want [oaf-a oaf-b]", data["targetServices"])
	}
	sources := data["sources"].([]interface{})
	if len(sources) != 2 {
		t.Fatalf("sources = %v, want 2", sources)
	}
	first := sources[0].(map[string]interface{})
	second := sources[1].(map[string]interface{})
	firstTargets, ok := first["targetServices"].([]interface{})
	if !ok || len(firstTargets) != 1 || firstTargets[0] != "oaf-a" {
		t.Fatalf("sources[0].targetServices = %v, want [oaf-a]", first["targetServices"])
	}
	secondTargets, ok := second["targetServices"].([]interface{})
	if !ok || len(secondTargets) != 1 || secondTargets[0] != "oaf-b" {
		t.Fatalf("sources[1].targetServices = %v, want [oaf-b]", second["targetServices"])
	}
	runtimeReq := httptest.NewRequest(http.MethodGet, "/api/v1/admin/skill-sync/runtime", nil)
	runtimeReq.Header.Set("Authorization", "Bearer admin-token")
	runtimeW := doReq(t, r, runtimeReq)
	if runtimeW.Code != http.StatusOK {
		t.Fatalf("runtime status = %d, want 200 (body: %s)", runtimeW.Code, runtimeW.Body.String())
	}
	runtimeData := decodeBody(t, runtimeW)["data"].(map[string]interface{})
	if runtimeData["schemaVersion"].(float64) != 4 {
		t.Fatalf("runtime schemaVersion = %v, want 4", runtimeData["schemaVersion"])
	}
	runtimeTargets := runtimeData["targets"].([]interface{})
	if len(runtimeTargets) != 2 {
		t.Fatalf("runtime targets = %v, want 2", runtimeTargets)
	}
	if runtimeTargets[0].(map[string]interface{})["service"] != "oaf-a" || runtimeTargets[1].(map[string]interface{})["service"] != "oaf-b" {
		t.Fatalf("runtime targets = %v, want [oaf-a oaf-b]", runtimeTargets)
	}
	runtimeSources := runtimeData["sources"].([]interface{})
	if len(runtimeSources) != 2 {
		t.Fatalf("runtime sources = %v, want 2", runtimeSources)
	}
	source0 := runtimeSources[0].(map[string]interface{})
	source1 := runtimeSources[1].(map[string]interface{})
	source0Targets, ok := source0["targets"].([]interface{})
	if !ok || len(source0Targets) != 1 || source0Targets[0].(map[string]interface{})["service"] != "oaf-a" {
		t.Fatalf("runtime sources[0].targets = %v, want [oaf-a]", source0["targets"])
	}
	source1Targets, ok := source1["targets"].([]interface{})
	if !ok || len(source1Targets) != 1 || source1Targets[0].(map[string]interface{})["service"] != "oaf-b" {
		t.Fatalf("runtime sources[1].targets = %v, want [oaf-b]", source1["targets"])
	}
}

func TestSkillSyncPutConfigCrossSourceDuplicateTargetIs400(t *testing.T) {
	r, core, _, done := newTestServerToken(t, "admin-token")
	defer done()
	for _, name := range []string{"oaf-a", "oaf-b"} {
		svc := store.ServiceEntity{
			K8sName:    name,
			Status:     store.StatusRunning,
			ClusterURL: "http://" + name + "-svc.test.svc.cluster.local:8100",
			EnvJSON:    `{"SKILL_STORAGE_TYPE":"s3"}`,
			ShortName:  name,
		}
		if err := core.DB.Create(&svc).Error; err != nil {
			t.Fatalf("seed service: %v", err)
		}
	}
	body := `{"sources":[{"proxyBaseUrl":"http://proxy-a.internal:18080","namespace":"public","username":"reader-a","password":"pw-alpha","proxyTimeout":"30s","targetServices":["oaf-a"]},{"proxyBaseUrl":"http://proxy-b.internal:18080","namespace":"internal","username":"reader-b","password":"pw-beta","proxyTimeout":"45s","targetServices":["oaf-a","oaf-b"]}],"version":0}`
	req := httptest.NewRequest(http.MethodPut, "/api/v1/admin/skill-sync/config", strings.NewReader(body))
	req.Header.Set("Authorization", "Bearer admin-token")
	req.Header.Set("Content-Type", "application/json")
	w := doReq(t, r, req)
	if w.Code != http.StatusBadRequest {
		t.Fatalf("status = %d, want 400 (body: %s)", w.Code, w.Body.String())
	}
	if !strings.Contains(w.Body.String(), "sources[1]") || !strings.Contains(w.Body.String(), "sources[0]") {
		t.Fatalf("error body = %s, want both source indexes", w.Body.String())
	}
}

func TestSkillSyncConfigSourceNameRoundTrip(t *testing.T) {
	r, core, _, done := newTestServerToken(t, "admin-token")
	defer done()
	for _, name := range []string{"oaf-a", "oaf-b"} {
		svc := store.ServiceEntity{
			K8sName:    name,
			Status:     store.StatusRunning,
			ClusterURL: "http://" + name + "-svc.test.svc.cluster.local:8100",
			EnvJSON:    `{"SKILL_STORAGE_TYPE":"s3"}`,
			ShortName:  name,
		}
		if err := core.DB.Create(&svc).Error; err != nil {
			t.Fatalf("seed service: %v", err)
		}
	}
	body := `{"sources":[{"name":" 生产 Nacos ","proxyBaseUrl":"http://proxy-a.internal:18080","namespace":"public","username":"reader-a","password":"pw-alpha","proxyTimeout":"30s","targetServices":["oaf-a"]},{"name":"备源","proxyBaseUrl":"http://proxy-b.internal:18080","namespace":"internal","username":"reader-b","password":"pw-beta","proxyTimeout":"45s","targetServices":["oaf-b"]}],"version":0}`
	putReq := httptest.NewRequest(http.MethodPut, "/api/v1/admin/skill-sync/config", strings.NewReader(body))
	putReq.Header.Set("Authorization", "Bearer admin-token")
	putReq.Header.Set("Content-Type", "application/json")
	if w := doReq(t, r, putReq); w.Code != http.StatusOK {
		t.Fatalf("put status = %d, want 200 (body: %s)", w.Code, w.Body.String())
	}
	getReq := httptest.NewRequest(http.MethodGet, "/api/v1/admin/skill-sync/config", nil)
	getReq.Header.Set("Authorization", "Bearer admin-token")
	getW := doReq(t, r, getReq)
	if getW.Code != http.StatusOK {
		t.Fatalf("get status = %d, want 200 (body: %s)", getW.Code, getW.Body.String())
	}
	data := decodeBody(t, getW)["data"].(map[string]interface{})
	sources := data["sources"].([]interface{})
	if len(sources) != 2 {
		t.Fatalf("sources = %v, want 2", sources)
	}
	first := sources[0].(map[string]interface{})
	second := sources[1].(map[string]interface{})
	if first["name"] != "生产 Nacos" || second["name"] != "备源" {
		t.Fatalf("source names = %v/%v, want trimmed names", first["name"], second["name"])
	}
	if _, ok := first["password"]; ok {
		t.Fatalf("config response leaked password field: %v", first)
	}
	runtimeReq := httptest.NewRequest(http.MethodGet, "/api/v1/admin/skill-sync/runtime", nil)
	runtimeReq.Header.Set("Authorization", "Bearer admin-token")
	runtimeW := doReq(t, r, runtimeReq)
	if runtimeW.Code != http.StatusOK {
		t.Fatalf("runtime status = %d, want 200 (body: %s)", runtimeW.Code, runtimeW.Body.String())
	}
	runtimeData := decodeBody(t, runtimeW)["data"].(map[string]interface{})
	runtimeSources := runtimeData["sources"].([]interface{})
	runtimeFirst := runtimeSources[0].(map[string]interface{})
	if _, ok := runtimeFirst["name"]; ok {
		t.Fatalf("runtime source must not include name: %v", runtimeFirst)
	}
	firstID := int(first["id"].(float64))
	secondID := int(second["id"].(float64))
	duplicateBody := fmt.Sprintf(`{"sources":[{"id":%d,"name":"生产","proxyBaseUrl":"http://proxy-a.internal:18080","namespace":"public","username":"reader-a","password":"","proxyTimeout":"30s","targetServices":["oaf-a"]},{"id":%d,"name":" 生产 ","proxyBaseUrl":"http://proxy-b.internal:18080","namespace":"internal","username":"reader-b","password":"","proxyTimeout":"45s","targetServices":["oaf-b"]}],"version":1}`, firstID, secondID)
	dupReq := httptest.NewRequest(http.MethodPut, "/api/v1/admin/skill-sync/config", strings.NewReader(duplicateBody))
	dupReq.Header.Set("Authorization", "Bearer admin-token")
	dupReq.Header.Set("Content-Type", "application/json")
	dupW := doReq(t, r, dupReq)
	if dupW.Code != http.StatusBadRequest {
		t.Fatalf("duplicate name status = %d, want 400 (body: %s)", dupW.Code, dupW.Body.String())
	}
	if !strings.Contains(dupW.Body.String(), "sources[1]: name") || !strings.Contains(dupW.Body.String(), "is duplicated with sources[0]") {
		t.Fatalf("duplicate name body = %s, want both source indexes", dupW.Body.String())
	}
}

func TestMapErrorMapsSkillSyncCryptoErrors(t *testing.T) {
	cases := []struct {
		name string
		err  error
		want int
	}{
		{"config_unreadable", fmt.Errorf("wrapped: %w", service.ErrSkillSyncConfigUnreadable), http.StatusConflict},
		{"key_unavailable", service.ErrSkillSyncKeyUnavailable, http.StatusServiceUnavailable},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			w := httptest.NewRecorder()
			c, _ := gin.CreateTestContext(w)
			c.Request = httptest.NewRequest(http.MethodGet, "/", nil)
			mapError(c, tc.err)
			if w.Code != tc.want {
				t.Fatalf("status = %d, want %d", w.Code, tc.want)
			}
		})
	}
}

func TestSkillSyncRuntimeReturns503WhenKeyUnavailable(t *testing.T) {
	r, core, _, done := newTestServerToken(t, "admin-token")
	defer done()
	seedHandlerSkillSyncSource(t, core)
	core.SkillSyncSecretKey = ""
	req := httptest.NewRequest(http.MethodGet, "/api/v1/admin/skill-sync/runtime", nil)
	req.Header.Set("Authorization", "Bearer admin-token")
	w := doReq(t, r, req)
	if w.Code != http.StatusServiceUnavailable {
		t.Fatalf("runtime status = %d, want 503 (body: %s)", w.Code, w.Body.String())
	}
}
