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
