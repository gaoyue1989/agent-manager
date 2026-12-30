package service

import (
	"encoding/json"
	"errors"
	"fmt"
	"reflect"
	"strings"
	"testing"
	"time"

	"agent-manager/backend/internal/store"
)

const testSyncPageSecret = "unit-test-pw"

func syncConfigVersion(v int64) *int64 {
	return &v
}

func validSyncConfigInput() SkillSyncConfigInput {
	return SkillSyncConfigInput{
		ProxyBaseURL:   "http://proxy.internal:18080",
		Namespace:      "public",
		Username:       "reader-ro",
		Password:       testSyncPageSecret,
		ProxyTimeout:   "30s",
		TargetServices: []string{"oaf-demo"},
		Version:        syncConfigVersion(0),
	}
}

func seedConfigTargetServices(t *testing.T, core *Core, services ...string) {
	t.Helper()
	for _, name := range services {
		seedSyncService(t, core, name, store.StatusRunning, "http://"+name+"-svc.test.svc.cluster.local:8100", `{"SKILL_STORAGE_TYPE":"s3"}`)
	}
}

func TestSkillSyncConfigUnconfigured(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	view, err := core.SkillSyncConfig()
	if err != nil {
		t.Fatalf("config: %v", err)
	}
	if view.Configured {
		t.Fatalf("view = %+v, want unconfigured", view)
	}
	if view.TargetServices == nil || len(view.TargetServices) != 0 {
		t.Fatalf("targetServices = %#v, want empty non-nil slice", view.TargetServices)
	}
	if view.Sources == nil || len(view.Sources) != 0 {
		t.Fatalf("sources = %#v, want empty non-nil slice", view.Sources)
	}
	if view.PasswordConfigured || view.ProxyBaseURL != "" || view.Version != 0 {
		t.Fatalf("view = %+v, want empty mirror fields", view)
	}
}

func TestSkillSyncPutConfigFirstSaveRequiresPassword(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	seedConfigTargetServices(t, core, "oaf-demo")
	in := validSyncConfigInput()
	in.Password = ""
	if _, err := core.SkillSyncPutConfig(in, "admin"); !errors.Is(err, ErrInvalidForm) {
		t.Fatalf("want ErrInvalidForm, got %v", err)
	}
}

func TestSkillSyncPutConfigMasksPasswordInView(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	seedConfigTargetServices(t, core, "oaf-demo")
	view, err := core.SkillSyncPutConfig(validSyncConfigInput(), "admin")
	if err != nil {
		t.Fatalf("put config: %v", err)
	}
	if !view.PasswordConfigured || !view.Configured {
		t.Fatalf("view = %+v, want passwordConfigured and configured", view)
	}
	row := store.NacosSkillSyncConfig{}
	if err := core.DB.First(&row, 1).Error; err != nil {
		t.Fatal(err)
	}
	if row.PasswordCipher == "" || strings.Contains(row.PasswordCipher, testSyncPageSecret) {
		t.Fatalf("cipher = %q, want encrypted without plaintext", row.PasswordCipher)
	}
}

func TestSkillSyncPutConfigKeepsPasswordWhenEmpty(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	seedConfigTargetServices(t, core, "oaf-demo")
	first, err := core.SkillSyncPutConfig(validSyncConfigInput(), "admin")
	if err != nil {
		t.Fatalf("first put: %v", err)
	}
	before := store.NacosSkillSyncConfig{}
	if err := core.DB.First(&before, 1).Error; err != nil {
		t.Fatal(err)
	}
	second := validSyncConfigInput()
	second.Username = "reader-ro-2"
	second.Password = ""
	second.Version = syncConfigVersion(first.Version)
	view, err := core.SkillSyncPutConfig(second, "admin")
	if err != nil {
		t.Fatalf("second put: %v", err)
	}
	if view.Username != "reader-ro-2" {
		t.Fatalf("username = %q, want reader-ro-2", view.Username)
	}
	after := store.NacosSkillSyncConfig{}
	if err := core.DB.First(&after, 1).Error; err != nil {
		t.Fatal(err)
	}
	if after.PasswordCipher != before.PasswordCipher {
		t.Fatalf("password cipher changed on empty password: %q -> %q", before.PasswordCipher, after.PasswordCipher)
	}
	runtime, err := core.SkillSyncRuntime()
	if err != nil {
		t.Fatalf("runtime: %v", err)
	}
	if runtime.Config == nil || runtime.Config.Password != testSyncPageSecret {
		t.Fatalf("runtime config = %+v, want kept password", runtime.Config)
	}
}

func TestSkillSyncPutConfigNormalizesAndValidates(t *testing.T) {
	cases := []struct {
		name     string
		mutate   func(*SkillSyncConfigInput)
		wantErr  bool
		check    func(*SkillSyncConfigView) string
		expected string
	}{
		{name: "baseUrl_trims_trailing_slash", mutate: func(in *SkillSyncConfigInput) {
			in.ProxyBaseURL = "http://proxy.internal:18080/"
		}, check: func(v *SkillSyncConfigView) string { return v.ProxyBaseURL }, expected: "http://proxy.internal:18080"},
		{name: "baseUrl_https_ok", mutate: func(in *SkillSyncConfigInput) {
			in.ProxyBaseURL = "https://proxy.internal:18080"
		}, check: func(v *SkillSyncConfigView) string { return v.ProxyBaseURL }, expected: "https://proxy.internal:18080"},
		{name: "baseUrl_bad_scheme", mutate: func(in *SkillSyncConfigInput) { in.ProxyBaseURL = "ftp://proxy.internal" }, wantErr: true},
		{name: "baseUrl_missing_host", mutate: func(in *SkillSyncConfigInput) { in.ProxyBaseURL = "http://" }, wantErr: true},
		{name: "baseUrl_empty", mutate: func(in *SkillSyncConfigInput) { in.ProxyBaseURL = "" }, wantErr: true},
		{name: "baseUrl_too_long", mutate: func(in *SkillSyncConfigInput) {
			in.ProxyBaseURL = "http://proxy.internal/" + strings.Repeat("a", skillSyncProxyBaseURLLimit)
		}, wantErr: true},
		{name: "namespace_empty_defaults_public", mutate: func(in *SkillSyncConfigInput) { in.Namespace = "" },
			check: func(v *SkillSyncConfigView) string { return v.Namespace }, expected: "public"},
		{name: "namespace_bad_chars", mutate: func(in *SkillSyncConfigInput) { in.Namespace = "bad namespace" }, wantErr: true},
		{name: "username_empty", mutate: func(in *SkillSyncConfigInput) { in.Username = "" }, wantErr: true},
		{name: "username_too_long", mutate: func(in *SkillSyncConfigInput) {
			in.Username = strings.Repeat("a", skillSyncUsernameLimit+1)
		}, wantErr: true},
		{name: "password_too_long", mutate: func(in *SkillSyncConfigInput) {
			in.Password = strings.Repeat("a", skillSyncPasswordLimit+1)
		}, wantErr: true},
		{name: "timeout_empty_defaults_30s", mutate: func(in *SkillSyncConfigInput) { in.ProxyTimeout = "" },
			check: func(v *SkillSyncConfigView) string { return v.ProxyTimeout }, expected: "30s"},
		{name: "timeout_21s_ok", mutate: func(in *SkillSyncConfigInput) { in.ProxyTimeout = "21s" },
			check: func(v *SkillSyncConfigView) string { return v.ProxyTimeout }, expected: "21s"},
		{name: "timeout_20s_rejected", mutate: func(in *SkillSyncConfigInput) { in.ProxyTimeout = "20s" }, wantErr: true},
		{name: "timeout_19s_rejected", mutate: func(in *SkillSyncConfigInput) { in.ProxyTimeout = "19s" }, wantErr: true},
		{name: "timeout_not_duration", mutate: func(in *SkillSyncConfigInput) { in.ProxyTimeout = "soon" }, wantErr: true},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			core, _, cleanup := newTestCore(t)
			defer cleanup()
			seedConfigTargetServices(t, core, "oaf-demo")
			in := validSyncConfigInput()
			tc.mutate(&in)
			view, err := core.SkillSyncPutConfig(in, "admin")
			if tc.wantErr {
				if !errors.Is(err, ErrInvalidForm) {
					t.Fatalf("want ErrInvalidForm, got %v", err)
				}
				return
			}
			if err != nil {
				t.Fatalf("put config: %v", err)
			}
			if got := tc.check(&view); got != tc.expected {
				t.Fatalf("value = %q, want %q", got, tc.expected)
			}
		})
	}
}

func TestSkillSyncPutConfigRejectsMissingVersion(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	seedConfigTargetServices(t, core, "oaf-demo")
	in := validSyncConfigInput()
	in.Version = nil
	if _, err := core.SkillSyncPutConfig(in, "admin"); !errors.Is(err, ErrInvalidForm) {
		t.Fatalf("want ErrInvalidForm, got %v", err)
	}
}

func TestSkillSyncPutConfigVersionConflict(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	seedConfigTargetServices(t, core, "oaf-demo")
	if _, err := core.SkillSyncPutConfig(validSyncConfigInput(), "admin"); err != nil {
		t.Fatalf("first put: %v", err)
	}
	stale := validSyncConfigInput()
	stale.Version = syncConfigVersion(0)
	if _, err := core.SkillSyncPutConfig(stale, "admin"); !errors.Is(err, ErrSkillSyncConfigConflict) {
		t.Fatalf("want ErrSkillSyncConfigConflict, got %v", err)
	}
	advance := validSyncConfigInput()
	advance.Version = syncConfigVersion(1)
	if _, err := core.SkillSyncPutConfig(advance, "admin"); err != nil {
		t.Fatalf("advance: %v", err)
	}
	behind := validSyncConfigInput()
	behind.Version = syncConfigVersion(1)
	if _, err := core.SkillSyncPutConfig(behind, "admin"); !errors.Is(err, ErrSkillSyncConfigConflict) {
		t.Fatalf("behind want conflict, got %v", err)
	}
}

func TestSkillSyncPutConfigBumpsVersionAndRecordsOperator(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	seedConfigTargetServices(t, core, "oaf-demo")
	first, err := core.SkillSyncPutConfig(validSyncConfigInput(), "alice")
	if err != nil {
		t.Fatalf("first: %v", err)
	}
	if first.Version != 1 || first.UpdatedBy != "alice" || first.UpdatedAt == "" {
		t.Fatalf("first view = %+v", first)
	}
	second := validSyncConfigInput()
	second.Version = syncConfigVersion(1)
	view, err := core.SkillSyncPutConfig(second, strings.Repeat("b", skillSyncOperatorLimit+10))
	if err != nil {
		t.Fatalf("second: %v", err)
	}
	if view.Version != 2 {
		t.Fatalf("version = %d, want 2", view.Version)
	}
	if len(view.UpdatedBy) > skillSyncOperatorLimit {
		t.Fatalf("updatedBy length = %d, want truncated", len(view.UpdatedBy))
	}
	row := store.NacosSkillSyncConfig{}
	if err := core.DB.First(&row, 1).Error; err != nil {
		t.Fatal(err)
	}
	if row.Version != 2 || row.UpdatedBy != view.UpdatedBy {
		t.Fatalf("row = %+v", row)
	}
}

func TestSkillSyncPutConfigAllowsEmptyTargetServices(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	in := validSyncConfigInput()
	in.TargetServices = []string{}
	view, err := core.SkillSyncPutConfig(in, "admin")
	if err != nil {
		t.Fatalf("put config with empty targets: %v", err)
	}
	if len(view.Sources) != 1 || view.Sources[0].TargetServices == nil || len(view.Sources[0].TargetServices) != 0 {
		t.Fatalf("sources = %+v, want single source with empty non-nil targets", view.Sources)
	}
	if view.TargetServices == nil || len(view.TargetServices) != 0 {
		t.Fatalf("top-level targetServices = %#v, want empty non-nil", view.TargetServices)
	}
	row := store.NacosSkillSyncSource{}
	if err := core.DB.First(&row).Error; err != nil {
		t.Fatal(err)
	}
	if row.TargetServices != "[]" {
		t.Fatalf("source target_services = %q, want []", row.TargetServices)
	}
	runtime, err := core.SkillSyncRuntime()
	if err != nil {
		t.Fatalf("runtime: %v", err)
	}
	if len(runtime.Sources) != 1 || len(runtime.Sources[0].Targets) != 0 || len(runtime.Targets) != 0 {
		t.Fatalf("runtime = %+v, want one source with no targets", runtime)
	}
}

func TestSkillSyncPutConfigRejectsTooManyTargetServices(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	names := make([]string, 0, 21)
	for i := 0; i < 21; i++ {
		names = append(names, "oaf-svc-"+strings.Repeat("a", i%3)+string(rune('a'+i)))
	}
	in := validSyncConfigInput()
	in.TargetServices = names
	_, err := core.SkillSyncPutConfig(in, "admin")
	if !errors.Is(err, ErrInvalidForm) || !strings.Contains(err.Error(), "at most 20") {
		t.Fatalf("want ErrInvalidForm mentioning at most 20, got %v", err)
	}
}

func TestSkillSyncPutConfigRejectsDuplicateTargetServices(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	seedConfigTargetServices(t, core, "oaf-demo")
	in := validSyncConfigInput()
	in.TargetServices = []string{"oaf-demo", "oaf-demo"}
	_, err := core.SkillSyncPutConfig(in, "admin")
	if !errors.Is(err, ErrInvalidForm) || !strings.Contains(err.Error(), "duplicated") {
		t.Fatalf("want ErrInvalidForm mentioning duplicated, got %v", err)
	}
}

func TestSkillSyncPutConfigRejectsUnknownTargetService(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	in := validSyncConfigInput()
	in.TargetServices = []string{"oaf-missing"}
	_, err := core.SkillSyncPutConfig(in, "admin")
	if !errors.Is(err, ErrInvalidForm) || !strings.Contains(err.Error(), "does not exist") {
		t.Fatalf("want ErrInvalidForm mentioning does not exist, got %v", err)
	}
}

func TestSkillSyncPutConfigRejectsOverlongTargetServiceName(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	in := validSyncConfigInput()
	in.TargetServices = []string{strings.Repeat("a", skillSyncTargetLimit+1)}
	_, err := core.SkillSyncPutConfig(in, "admin")
	if !errors.Is(err, ErrInvalidForm) || !strings.Contains(err.Error(), "at most 63 chars") {
		t.Fatalf("want ErrInvalidForm mentioning 63 chars, got %v", err)
	}
}

func TestSkillSyncPutConfigRejectsEmptyTargetServiceEntry(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	in := validSyncConfigInput()
	in.TargetServices = []string{"  "}
	_, err := core.SkillSyncPutConfig(in, "admin")
	if !errors.Is(err, ErrInvalidForm) || !strings.Contains(err.Error(), "must not be empty") {
		t.Fatalf("want ErrInvalidForm mentioning empty, got %v", err)
	}
}

func TestSkillSyncPutConfigPersistsTargetServicesRoundTrip(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	seedConfigTargetServices(t, core, "oaf-b", "oaf-a")
	in := validSyncConfigInput()
	in.TargetServices = []string{" oaf-b ", "oaf-a"}
	if _, err := core.SkillSyncPutConfig(in, "admin"); err != nil {
		t.Fatalf("put config: %v", err)
	}
	view, err := core.SkillSyncConfig()
	if err != nil {
		t.Fatalf("config: %v", err)
	}
	if len(view.TargetServices) != 2 || view.TargetServices[0] != "oaf-b" || view.TargetServices[1] != "oaf-a" {
		t.Fatalf("targetServices = %+v, want trimmed and order-preserving [oaf-b oaf-a]", view.TargetServices)
	}
	second := validSyncConfigInput()
	second.TargetServices = []string{"oaf-a"}
	second.Version = syncConfigVersion(view.Version)
	if _, err := core.SkillSyncPutConfig(second, "admin"); err != nil {
		t.Fatalf("second put: %v", err)
	}
	after, err := core.SkillSyncConfig()
	if err != nil {
		t.Fatalf("config: %v", err)
	}
	if len(after.TargetServices) != 1 || after.TargetServices[0] != "oaf-a" {
		t.Fatalf("targetServices after update = %+v, want [oaf-a]", after.TargetServices)
	}
}

func TestSkillSyncConfigViewReturnsTargetServices(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	seedConfigTargetServices(t, core, "oaf-demo")
	if _, err := core.SkillSyncPutConfig(validSyncConfigInput(), "admin"); err != nil {
		t.Fatalf("put config: %v", err)
	}
	view, err := core.SkillSyncConfig()
	if err != nil {
		t.Fatalf("config: %v", err)
	}
	if len(view.TargetServices) != 1 || view.TargetServices[0] != "oaf-demo" {
		t.Fatalf("targetServices = %+v, want [oaf-demo]", view.TargetServices)
	}
}

func TestParseSkillSyncTargetServicesInvalidJSONFallsBackToEmpty(t *testing.T) {
	if got := parseSkillSyncTargetServices(""); got == nil || len(got) != 0 {
		t.Fatalf("empty raw = %#v, want empty slice", got)
	}
	if got := parseSkillSyncTargetServices("{not-json"); got == nil || len(got) != 0 {
		t.Fatalf("invalid raw = %#v, want empty slice", got)
	}
	if got := parseSkillSyncTargetServices(`null`); got == nil || len(got) != 0 {
		t.Fatalf("null raw = %#v, want empty slice", got)
	}
	if got := parseSkillSyncTargetServices(`["oaf-a"]`); len(got) != 1 || got[0] != "oaf-a" {
		t.Fatalf("valid raw = %#v, want [oaf-a]", got)
	}
}

func TestSkillSyncRuntimeReturnsPlaintextForSyncer(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	seedConfigTargetServices(t, core, "oaf-demo")
	if _, err := core.SkillSyncPutConfig(validSyncConfigInput(), "admin"); err != nil {
		t.Fatalf("put config: %v", err)
	}
	view, err := core.SkillSyncRuntime()
	if err != nil {
		t.Fatalf("runtime: %v", err)
	}
	if view.Config == nil {
		t.Fatal("runtime config nil, want plaintext for syncer")
	}
	if view.Config.Password != testSyncPageSecret {
		t.Fatalf("config.password = %q, want plaintext", view.Config.Password)
	}
	if view.Config.ProxyBaseURL != "http://proxy.internal:18080" {
		t.Fatalf("config.proxyBaseUrl = %q", view.Config.ProxyBaseURL)
	}
	if view.ConfigVersion != 1 {
		t.Fatalf("configVersion = %d, want 1", view.ConfigVersion)
	}
}

func TestSkillSyncRuntimeConfigNilWhenUnconfigured(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	view, err := core.SkillSyncRuntime()
	if err != nil {
		t.Fatalf("runtime: %v", err)
	}
	if view.Config != nil {
		t.Fatalf("config = %+v, want nil", view.Config)
	}
	if view.Sources == nil || len(view.Sources) != 0 {
		t.Fatalf("sources = %#v, want empty non-nil slice", view.Sources)
	}
	if len(view.Targets) != 0 || view.SchemaVersion != skillSyncRuntimeSchemaVersion {
		t.Fatalf("runtime = %+v, want schemaVersion %d and no targets", view, skillSyncRuntimeSchemaVersion)
	}
}

func TestSkillSyncRuntimeFailsClosedOnUndecryptableSourceRow(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	seedConfigTargetServices(t, core, "oaf-demo")
	seedSkillSyncSourceRow(t, core, 0, "http://proxy.internal:18080", "public", "reader-ro", "not-a-valid-cipher")
	if _, err := core.SkillSyncRuntime(); !errors.Is(err, ErrSkillSyncConfigUnreadable) {
		t.Fatalf("want ErrSkillSyncConfigUnreadable, got %v", err)
	}
}

func TestSkillSyncRuntimeFailsClosedOnEmptySourceCipher(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	seedSkillSyncSourceRow(t, core, 0, "http://proxy.internal:18080", "public", "reader-ro", "")
	if _, err := core.SkillSyncRuntime(); !errors.Is(err, ErrSkillSyncConfigUnreadable) {
		t.Fatalf("want ErrSkillSyncConfigUnreadable, got %v", err)
	}
}

func TestSkillSyncRuntimeFailsClosedOnSecondUndecryptableSource(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	seedSkillSyncSourceRow(t, core, 0, "http://proxy-a.internal:18080", "public", "reader-a", "cipher-a")
	seedSkillSyncSourceRow(t, core, 1, "http://proxy-b.internal:18080", "internal", "reader-b", "cipher-b")
	if _, err := core.SkillSyncRuntime(); !errors.Is(err, ErrSkillSyncConfigUnreadable) {
		t.Fatalf("want ErrSkillSyncConfigUnreadable, got %v", err)
	}
}

func TestSkillSyncRuntimeTargetsComeFromTargetServices(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	seedConfigTargetServices(t, core, "oaf-s3-running", "oaf-s3-extra")
	seedSyncService(t, core, "oaf-s3-unselected", store.StatusRunning, "http://oaf-s3-unselected-svc.test.svc.cluster.local:8100", `{"SKILL_STORAGE_TYPE":"s3"}`)
	in := validSyncConfigInput()
	in.TargetServices = []string{"oaf-s3-running"}
	if _, err := core.SkillSyncPutConfig(in, "admin"); err != nil {
		t.Fatalf("put config: %v", err)
	}
	runtime, err := core.SkillSyncRuntime()
	if err != nil {
		t.Fatalf("runtime: %v", err)
	}
	targets, err := core.SkillSyncTargets(false)
	if err != nil {
		t.Fatalf("targets: %v", err)
	}
	if len(runtime.Targets) != 1 || len(targets.Targets) != 1 {
		t.Fatalf("runtime targets = %+v, targets = %+v, want only configured oaf-s3-running", runtime.Targets, targets.Targets)
	}
	if runtime.Targets[0].Service != "oaf-s3-running" || targets.Targets[0].Service != "oaf-s3-running" {
		t.Fatalf("runtime target = %+v, targets[0] = %+v", runtime.Targets[0], targets.Targets[0])
	}
	if runtime.Targets[0] != targets.Targets[0] {
		t.Fatalf("runtime target = %+v, want equal to targets endpoint row %+v", runtime.Targets[0], targets.Targets[0])
	}
}

func TestSkillSyncRuntimeSchemaVersionIsFour(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	view, err := core.SkillSyncRuntime()
	if err != nil {
		t.Fatalf("runtime: %v", err)
	}
	if view.SchemaVersion != 4 {
		t.Fatalf("runtime schemaVersion = %d, want 4", view.SchemaVersion)
	}
}

func TestSkillSyncTargetsSchemaVersionStaysTwo(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	seedConfigTargetServices(t, core, "oaf-demo")
	if _, err := core.SkillSyncPutConfig(validSyncConfigInput(), "admin"); err != nil {
		t.Fatalf("put config: %v", err)
	}
	targets, err := core.SkillSyncTargets(false)
	if err != nil {
		t.Fatalf("targets: %v", err)
	}
	if targets.SchemaVersion != 2 {
		t.Fatalf("targets schemaVersion = %d, want 2", targets.SchemaVersion)
	}
}

func TestSkillSyncTargetsUnreadableConfigTargetServicesDegradesToEmpty(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	seedSyncService(t, core, "oaf-demo", store.StatusRunning, "http://oaf-demo-svc.test.svc.cluster.local:8100", `{"SKILL_STORAGE_TYPE":"s3"}`)
	row := store.NacosSkillSyncConfig{ID: 1, ProxyBaseURL: "http://proxy.internal:18080", Namespace: "public", Username: "reader-ro", PasswordCipher: "cipher", ProxyTimeout: "30s", TargetServices: "{broken", Version: 1, UpdatedAt: time.Now().UTC()}
	if err := core.DB.Create(&row).Error; err != nil {
		t.Fatal(err)
	}
	targets, err := core.SkillSyncTargets(true)
	if err != nil {
		t.Fatalf("targets: %v", err)
	}
	if len(targets.Targets) != 0 {
		t.Fatalf("targets = %+v, want empty on unreadable target_services", targets.Targets)
	}
}

func syncSourceInput(id int64, baseURL, namespace, username, password string) SkillSyncSourceInput {
	return SkillSyncSourceInput{
		ID:           id,
		ProxyBaseURL: baseURL,
		Namespace:    namespace,
		Username:     username,
		Password:     password,
		ProxyTimeout: "30s",
	}
}

func multiSourceConfigInput(version int64, sources ...SkillSyncSourceInput) SkillSyncConfigInput {
	return SkillSyncConfigInput{
		Sources:        sources,
		TargetServices: []string{"oaf-demo"},
		Version:        syncConfigVersion(version),
	}
}

func TestSkillSyncPutConfigStoresMultipleSources(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	seedConfigTargetServices(t, core, "oaf-demo")
	in := multiSourceConfigInput(0,
		syncSourceInput(0, "http://proxy-a.internal:18080", "public", "reader-a", testSyncPageSecret),
		syncSourceInput(0, "http://proxy-b.internal:18080", "internal", "reader-b", testSyncPageSecret+"-b"),
	)
	view, err := core.SkillSyncPutConfig(in, "admin")
	if err != nil {
		t.Fatalf("put config: %v", err)
	}
	if len(view.Sources) != 2 {
		t.Fatalf("sources = %+v, want 2", view.Sources)
	}
	if view.Sources[0].ID == 0 || view.Sources[1].ID == 0 || view.Sources[0].ID == view.Sources[1].ID {
		t.Fatalf("source ids = %d/%d, want distinct non-zero ids", view.Sources[0].ID, view.Sources[1].ID)
	}
	if view.Sources[0].SortOrder != 0 || view.Sources[1].SortOrder != 1 {
		t.Fatalf("sortOrder = %d/%d, want 0/1", view.Sources[0].SortOrder, view.Sources[1].SortOrder)
	}
	if !view.Sources[0].PasswordConfigured || !view.Sources[1].PasswordConfigured {
		t.Fatalf("sources = %+v, want passwordConfigured on both", view.Sources)
	}
	if view.ProxyBaseURL != "http://proxy-a.internal:18080" || view.Namespace != "public" ||
		view.Username != "reader-a" || !view.PasswordConfigured {
		t.Fatalf("mirror fields = %+v, want source[0] mirrored", view)
	}
	got, err := core.SkillSyncConfig()
	if err != nil {
		t.Fatalf("config: %v", err)
	}
	if len(got.Sources) != 2 || !reflect.DeepEqual(got.Sources, view.Sources) {
		t.Fatalf("round trip sources = %+v, want %+v", got.Sources, view.Sources)
	}
	row := store.NacosSkillSyncConfig{}
	if err := core.DB.First(&row, 1).Error; err != nil {
		t.Fatal(err)
	}
	if row.ProxyBaseURL != "http://proxy-a.internal:18080" || row.Namespace != "public" || row.Username != "reader-a" {
		t.Fatalf("parent mirror row = %+v, want source[0]", row)
	}
}

func TestSkillSyncPutConfigOrderDefinesPriority(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	seedConfigTargetServices(t, core, "oaf-demo")
	first, err := core.SkillSyncPutConfig(multiSourceConfigInput(0,
		syncSourceInput(0, "http://proxy-a.internal:18080", "public", "reader-a", testSyncPageSecret),
		syncSourceInput(0, "http://proxy-b.internal:18080", "internal", "reader-b", testSyncPageSecret),
	), "admin")
	if err != nil {
		t.Fatalf("first put: %v", err)
	}
	swapped := multiSourceConfigInput(first.Version,
		syncSourceInput(first.Sources[1].ID, first.Sources[1].ProxyBaseURL, first.Sources[1].Namespace, first.Sources[1].Username, ""),
		syncSourceInput(first.Sources[0].ID, first.Sources[0].ProxyBaseURL, first.Sources[0].Namespace, first.Sources[0].Username, ""),
	)
	view, err := core.SkillSyncPutConfig(swapped, "admin")
	if err != nil {
		t.Fatalf("swapped put: %v", err)
	}
	if len(view.Sources) != 2 || view.Sources[0].SortOrder != 0 || view.Sources[1].SortOrder != 1 {
		t.Fatalf("sources = %+v, want renumbered sortOrder", view.Sources)
	}
	if view.Sources[0].ID != first.Sources[1].ID || view.Sources[1].ID != first.Sources[0].ID {
		t.Fatalf("source order = %+v, want swapped ids %d/%d", view.Sources, first.Sources[1].ID, first.Sources[0].ID)
	}
	if view.ProxyBaseURL != "http://proxy-b.internal:18080" {
		t.Fatalf("mirror = %q, want the new first source", view.ProxyBaseURL)
	}
	runtime, err := core.SkillSyncRuntime()
	if err != nil {
		t.Fatalf("runtime: %v", err)
	}
	if len(runtime.Sources) != 2 || runtime.Sources[0].ProxyBaseURL != "http://proxy-b.internal:18080" ||
		runtime.Sources[1].ProxyBaseURL != "http://proxy-a.internal:18080" {
		t.Fatalf("runtime sources = %+v, want priority order", runtime.Sources)
	}
	if runtime.Config == nil || runtime.Config.ProxyBaseURL != "http://proxy-b.internal:18080" {
		t.Fatalf("runtime config = %+v, want source[0] mirror", runtime.Config)
	}
}

func TestSkillSyncPutConfigKeepsStoredCipherPerSource(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	seedConfigTargetServices(t, core, "oaf-demo")
	first, err := core.SkillSyncPutConfig(multiSourceConfigInput(0,
		syncSourceInput(0, "http://proxy-a.internal:18080", "public", "reader-a", testSyncPageSecret),
		syncSourceInput(0, "http://proxy-b.internal:18080", "internal", "reader-b", testSyncPageSecret+"-b"),
	), "admin")
	if err != nil {
		t.Fatalf("first put: %v", err)
	}
	second := multiSourceConfigInput(first.Version,
		syncSourceInput(first.Sources[0].ID, first.Sources[0].ProxyBaseURL, first.Sources[0].Namespace, first.Sources[0].Username, ""),
		syncSourceInput(first.Sources[1].ID, first.Sources[1].ProxyBaseURL, first.Sources[1].Namespace, "reader-b-renamed", ""),
	)
	if _, err := core.SkillSyncPutConfig(second, "admin"); err != nil {
		t.Fatalf("second put: %v", err)
	}
	runtime, err := core.SkillSyncRuntime()
	if err != nil {
		t.Fatalf("runtime: %v", err)
	}
	if len(runtime.Sources) != 2 {
		t.Fatalf("runtime sources = %+v, want 2", runtime.Sources)
	}
	if runtime.Sources[0].Password != testSyncPageSecret {
		t.Fatalf("source[0] password = %q, want stored cipher plaintext", runtime.Sources[0].Password)
	}
	if runtime.Sources[1].Password != testSyncPageSecret+"-b" {
		t.Fatalf("source[1] password = %q, want stored cipher plaintext", runtime.Sources[1].Password)
	}
	if runtime.Sources[1].Username != "reader-b-renamed" {
		t.Fatalf("source[1] username = %q, want reader-b-renamed", runtime.Sources[1].Username)
	}
}

func TestSkillSyncPutConfigSourceValidationErrors(t *testing.T) {
	base := func(version int64) []SkillSyncSourceInput {
		return []SkillSyncSourceInput{
			syncSourceInput(0, "http://proxy-a.internal:18080", "public", "reader-a", testSyncPageSecret),
			syncSourceInput(0, "http://proxy-b.internal:18080", "internal", "reader-b", testSyncPageSecret),
		}
	}
	cases := []struct {
		name    string
		mutate  func(sources []SkillSyncSourceInput) []SkillSyncSourceInput
		message string
	}{
		{name: "new_source_without_password", mutate: func(sources []SkillSyncSourceInput) []SkillSyncSourceInput {
			sources[1].Password = ""
			return sources
		}, message: "password is required for new source"},
		{name: "unknown_source_id", mutate: func(sources []SkillSyncSourceInput) []SkillSyncSourceInput {
			sources[0].ID = 987
			return sources
		}, message: "source id 987 not found"},
		{name: "negative_source_id", mutate: func(sources []SkillSyncSourceInput) []SkillSyncSourceInput {
			sources[0].ID = -1
			return sources
		}, message: "must not be negative"},
		{name: "duplicated_endpoint", mutate: func(sources []SkillSyncSourceInput) []SkillSyncSourceInput {
			sources[1].ProxyBaseURL = sources[0].ProxyBaseURL
			sources[1].Namespace = sources[0].Namespace
			return sources
		}, message: "duplicated with sources[0]"},
		{name: "bad_source_url", mutate: func(sources []SkillSyncSourceInput) []SkillSyncSourceInput {
			sources[1].ProxyBaseURL = "ftp://proxy-b.internal"
			return sources
		}, message: "sources[1]"},
		{name: "empty_source_username", mutate: func(sources []SkillSyncSourceInput) []SkillSyncSourceInput {
			sources[1].Username = "  "
			return sources
		}, message: "username is required"},
		{name: "bad_source_namespace", mutate: func(sources []SkillSyncSourceInput) []SkillSyncSourceInput {
			sources[1].Namespace = "bad namespace"
			return sources
		}, message: "namespace"},
		{name: "bad_source_timeout", mutate: func(sources []SkillSyncSourceInput) []SkillSyncSourceInput {
			sources[1].ProxyTimeout = "5s"
			return sources
		}, message: "proxyTimeout"},
		{name: "too_many_sources", mutate: func(sources []SkillSyncSourceInput) []SkillSyncSourceInput {
			for i := 0; i < skillSyncSourceLimit+1; i++ {
				sources = append(sources, syncSourceInput(0, fmt.Sprintf("http://proxy-%d.internal:18080", i), fmt.Sprintf("ns-%d", i), fmt.Sprintf("reader-%d", i), testSyncPageSecret))
			}
			return sources
		}, message: "at most 10"},
		{name: "no_sources", mutate: func(sources []SkillSyncSourceInput) []SkillSyncSourceInput {
			return []SkillSyncSourceInput{}
		}, message: "at least 1"},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			core, _, cleanup := newTestCore(t)
			defer cleanup()
			seedConfigTargetServices(t, core, "oaf-demo")
			in := multiSourceConfigInput(0, base(0)...)
			in.Sources = tc.mutate(in.Sources)
			_, err := core.SkillSyncPutConfig(in, "admin")
			if !errors.Is(err, ErrInvalidForm) {
				t.Fatalf("want ErrInvalidForm, got %v", err)
			}
			if !strings.Contains(err.Error(), tc.message) {
				t.Fatalf("error = %q, want it to mention %q", err.Error(), tc.message)
			}
			var count int64
			if err := core.DB.Model(&store.NacosSkillSyncSource{}).Count(&count).Error; err != nil {
				t.Fatal(err)
			}
			if count != 0 {
				t.Fatalf("sources = %d, want 0 after a rejected save", count)
			}
		})
	}
}

func TestSkillSyncPutConfigRejectsDuplicatedSourceID(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	seedConfigTargetServices(t, core, "oaf-demo")
	first, err := core.SkillSyncPutConfig(multiSourceConfigInput(0,
		syncSourceInput(0, "http://proxy-a.internal:18080", "public", "reader-a", testSyncPageSecret),
	), "admin")
	if err != nil {
		t.Fatalf("first put: %v", err)
	}
	duplicated := multiSourceConfigInput(first.Version,
		syncSourceInput(first.Sources[0].ID, first.Sources[0].ProxyBaseURL, first.Sources[0].Namespace, first.Sources[0].Username, ""),
		syncSourceInput(first.Sources[0].ID, "http://proxy-b.internal:18080", "internal", "reader-b", testSyncPageSecret),
	)
	_, err = core.SkillSyncPutConfig(duplicated, "admin")
	if !errors.Is(err, ErrInvalidForm) || !strings.Contains(err.Error(), "is duplicated with sources[0]") {
		t.Fatalf("want ErrInvalidForm mentioning duplicated id, got %v", err)
	}
}

func TestSkillSyncPutConfigAcceptsTenSources(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	seedConfigTargetServices(t, core, "oaf-demo")
	sources := make([]SkillSyncSourceInput, 0, skillSyncSourceLimit)
	for i := 0; i < skillSyncSourceLimit; i++ {
		sources = append(sources, syncSourceInput(0, fmt.Sprintf("http://proxy-%d.internal:18080", i), fmt.Sprintf("ns-%d", i), fmt.Sprintf("reader-%d", i), testSyncPageSecret))
	}
	view, err := core.SkillSyncPutConfig(multiSourceConfigInput(0, sources...), "admin")
	if err != nil {
		t.Fatalf("put config: %v", err)
	}
	if len(view.Sources) != skillSyncSourceLimit {
		t.Fatalf("sources = %d, want %d", len(view.Sources), skillSyncSourceLimit)
	}
	for index, source := range view.Sources {
		if source.SortOrder != index {
			t.Fatalf("source[%d] sortOrder = %d, want %d", index, source.SortOrder, index)
		}
	}
}

func TestSkillSyncPutConfigDeletesRemovedSourceAndItsCursors(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	seedConfigTargetServices(t, core, "oaf-demo")
	first, err := core.SkillSyncPutConfig(multiSourceConfigInput(0,
		syncSourceInput(0, "http://proxy-a.internal:18080", "public", "reader-a", testSyncPageSecret),
		syncSourceInput(0, "http://proxy-b.internal:18080", "internal", "reader-b", testSyncPageSecret),
	), "admin")
	if err != nil {
		t.Fatalf("first put: %v", err)
	}
	kept := first.Sources[1]
	removed := first.Sources[0]
	keptCursor := cursorInput("internal", "beta", "oaf-demo")
	keptCursor.Source = kept.ID
	removedCursor := cursorInput("public", "alpha", "oaf-demo")
	removedCursor.Source = removed.ID
	if _, err := core.SkillSyncUpsertCursors([]SkillSyncCursorInput{keptCursor, removedCursor}); err != nil {
		t.Fatalf("upsert cursor: %v", err)
	}
	second := multiSourceConfigInput(first.Version,
		syncSourceInput(kept.ID, kept.ProxyBaseURL, kept.Namespace, kept.Username, ""),
	)
	view, err := core.SkillSyncPutConfig(second, "admin")
	if err != nil {
		t.Fatalf("second put: %v", err)
	}
	if len(view.Sources) != 1 || view.Sources[0].ID != kept.ID || view.Sources[0].SortOrder != 0 {
		t.Fatalf("sources = %+v, want only the kept source at sortOrder 0", view.Sources)
	}
	if view.ProxyBaseURL != kept.ProxyBaseURL || view.Namespace != kept.Namespace {
		t.Fatalf("mirror = %+v, want the new first source", view)
	}
	rows := []store.NacosSkillSyncSource{}
	if err := core.DB.Order("id asc").Find(&rows).Error; err != nil {
		t.Fatal(err)
	}
	if len(rows) != 1 || rows[0].ID != uint(kept.ID) {
		t.Fatalf("source rows = %+v, want only id %d", rows, kept.ID)
	}
	cursors := []store.NacosSkillCursor{}
	if err := core.DB.Find(&cursors).Error; err != nil {
		t.Fatal(err)
	}
	if len(cursors) != 1 || cursors[0].SourceID != uint(kept.ID) || cursors[0].SkillName != "beta" {
		t.Fatalf("cursors = %+v, want only the kept source cursor", cursors)
	}
}

func TestSkillSyncPutConfigLegacyPayloadRejectedWithMultipleSources(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	seedConfigTargetServices(t, core, "oaf-demo")
	first, err := core.SkillSyncPutConfig(multiSourceConfigInput(0,
		syncSourceInput(0, "http://proxy-a.internal:18080", "public", "reader-a", testSyncPageSecret),
		syncSourceInput(0, "http://proxy-b.internal:18080", "internal", "reader-b", testSyncPageSecret),
	), "admin")
	if err != nil {
		t.Fatalf("first put: %v", err)
	}
	legacy := validSyncConfigInput()
	legacy.Version = syncConfigVersion(first.Version)
	_, err = core.SkillSyncPutConfig(legacy, "admin")
	if !errors.Is(err, ErrInvalidForm) || !strings.Contains(err.Error(), "sources is required when multiple sources configured") {
		t.Fatalf("want ErrInvalidForm mentioning sources is required, got %v", err)
	}
	after, err := core.SkillSyncConfig()
	if err != nil {
		t.Fatalf("config: %v", err)
	}
	if len(after.Sources) != 2 || after.Version != first.Version {
		t.Fatalf("sources = %+v version = %d, want both sources untouched", after.Sources, after.Version)
	}
}

func TestSkillSyncPutConfigLegacyPayloadAcceptedWithSingleSource(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	seedConfigTargetServices(t, core, "oaf-demo")
	first, err := core.SkillSyncPutConfig(validSyncConfigInput(), "admin")
	if err != nil {
		t.Fatalf("first put: %v", err)
	}
	if len(first.Sources) != 1 {
		t.Fatalf("sources = %+v, want 1 legacy source", first.Sources)
	}
	legacy := validSyncConfigInput()
	legacy.ProxyBaseURL = "http://proxy-c.internal:18080"
	legacy.Username = "reader-c"
	legacy.Version = syncConfigVersion(first.Version)
	view, err := core.SkillSyncPutConfig(legacy, "admin")
	if err != nil {
		t.Fatalf("second put: %v", err)
	}
	if len(view.Sources) != 1 || view.Sources[0].ID != first.Sources[0].ID {
		t.Fatalf("sources = %+v, want the existing source reused", view.Sources)
	}
	if view.ProxyBaseURL != "http://proxy-c.internal:18080" || view.Username != "reader-c" {
		t.Fatalf("mirror = %+v, want legacy payload applied", view)
	}
	if !view.PasswordConfigured {
		t.Fatalf("view = %+v, want the stored password kept", view)
	}
}

func TestSkillSyncRuntimeListsSourcesInPriorityOrder(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	seedConfigTargetServices(t, core, "oaf-demo")
	if _, err := core.SkillSyncPutConfig(multiSourceConfigInput(0,
		syncSourceInput(0, "http://proxy-a.internal:18080", "public", "reader-a", testSyncPageSecret),
		syncSourceInput(0, "http://proxy-b.internal:18080", "internal", "reader-b", testSyncPageSecret+"-b"),
	), "admin"); err != nil {
		t.Fatalf("put config: %v", err)
	}
	runtime, err := core.SkillSyncRuntime()
	if err != nil {
		t.Fatalf("runtime: %v", err)
	}
	if runtime.SchemaVersion != skillSyncRuntimeSchemaVersion {
		t.Fatalf("runtime schemaVersion = %d, want %d", runtime.SchemaVersion, skillSyncRuntimeSchemaVersion)
	}
	if len(runtime.Sources) != 2 {
		t.Fatalf("runtime sources = %+v, want 2", runtime.Sources)
	}
	if runtime.Sources[0].Password != testSyncPageSecret || runtime.Sources[1].Password != testSyncPageSecret+"-b" {
		t.Fatalf("runtime sources = %+v, want per-source plaintext passwords", runtime.Sources)
	}
	if runtime.Sources[0].Namespace != "public" || runtime.Sources[1].Namespace != "internal" {
		t.Fatalf("runtime sources = %+v, want priority order", runtime.Sources)
	}
	if runtime.Config == nil {
		t.Fatal("runtime config nil, want source[0] mirror")
	}
	if runtime.Config.ProxyBaseURL != runtime.Sources[0].ProxyBaseURL ||
		runtime.Config.Namespace != runtime.Sources[0].Namespace ||
		runtime.Config.Username != runtime.Sources[0].Username ||
		runtime.Config.Password != runtime.Sources[0].Password ||
		runtime.Config.ProxyTimeout != runtime.Sources[0].ProxyTimeout {
		t.Fatalf("runtime config = %+v, want mirror of sources[0] = %+v", runtime.Config, runtime.Sources[0])
	}
	if runtime.ConfigVersion != 1 {
		t.Fatalf("configVersion = %d, want 1", runtime.ConfigVersion)
	}
}

func syncSourceInputWithTargets(id int64, baseURL, namespace, username, password string, targets []string) SkillSyncSourceInput {
	in := syncSourceInput(id, baseURL, namespace, username, password)
	in.TargetServices = targets
	return in
}

func TestSkillSyncPutConfigStoresPerSourceTargetServices(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	seedConfigTargetServices(t, core, "oaf-a", "oaf-b", "oaf-c")
	in := multiSourceConfigInput(0,
		syncSourceInputWithTargets(0, "http://proxy-a.internal:18080", "public", "reader-a", testSyncPageSecret, []string{" oaf-a ", "oaf-b"}),
		syncSourceInputWithTargets(0, "http://proxy-b.internal:18080", "internal", "reader-b", testSyncPageSecret+"-b", []string{"oaf-c"}),
	)
	in.TargetServices = nil
	view, err := core.SkillSyncPutConfig(in, "admin")
	if err != nil {
		t.Fatalf("put config: %v", err)
	}
	if len(view.Sources) != 2 {
		t.Fatalf("sources = %+v, want 2", view.Sources)
	}
	if want := []string{"oaf-a", "oaf-b"}; !reflect.DeepEqual(view.Sources[0].TargetServices, want) {
		t.Fatalf("sources[0].targetServices = %#v, want %#v", view.Sources[0].TargetServices, want)
	}
	if want := []string{"oaf-c"}; !reflect.DeepEqual(view.Sources[1].TargetServices, want) {
		t.Fatalf("sources[1].targetServices = %#v, want %#v", view.Sources[1].TargetServices, want)
	}
	if want := []string{"oaf-a", "oaf-b", "oaf-c"}; !reflect.DeepEqual(view.TargetServices, want) {
		t.Fatalf("top-level targetServices = %#v, want union %#v", view.TargetServices, want)
	}
	rows := []store.NacosSkillSyncSource{}
	if err := core.DB.Order("sort_order asc, id asc").Find(&rows).Error; err != nil {
		t.Fatal(err)
	}
	if len(rows) != 2 {
		t.Fatalf("source rows = %d, want 2", len(rows))
	}
	if rows[0].TargetServices != `["oaf-a","oaf-b"]` || rows[1].TargetServices != `["oaf-c"]` {
		t.Fatalf("source row target_services = %q/%q", rows[0].TargetServices, rows[1].TargetServices)
	}
	parent := store.NacosSkillSyncConfig{}
	if err := core.DB.First(&parent, 1).Error; err != nil {
		t.Fatal(err)
	}
	if parent.TargetServices != `["oaf-a","oaf-b","oaf-c"]` {
		t.Fatalf("parent target_services = %q, want union", parent.TargetServices)
	}
	got, err := core.SkillSyncConfig()
	if err != nil {
		t.Fatalf("config: %v", err)
	}
	if !reflect.DeepEqual(got.Sources, view.Sources) || !reflect.DeepEqual(got.TargetServices, view.TargetServices) {
		t.Fatalf("round trip config = %+v, want %+v", got, view)
	}
	runtime, err := core.SkillSyncRuntime()
	if err != nil {
		t.Fatalf("runtime: %v", err)
	}
	if len(runtime.Sources) != 2 {
		t.Fatalf("runtime sources = %+v, want 2", runtime.Sources)
	}
	if got, want := []string{runtime.Sources[0].Targets[0].Service, runtime.Sources[0].Targets[1].Service}, []string{"oaf-a", "oaf-b"}; !reflect.DeepEqual(got, want) {
		t.Fatalf("runtime source[0] targets = %v, want %v", got, want)
	}
	if len(runtime.Sources[1].Targets) != 1 || runtime.Sources[1].Targets[0].Service != "oaf-c" {
		t.Fatalf("runtime source[1] targets = %+v, want [oaf-c]", runtime.Sources[1].Targets)
	}
}

func TestSkillSyncPutConfigRejectsCrossSourceDuplicateTarget(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	seedConfigTargetServices(t, core, "oaf-a", "oaf-b")
	in := multiSourceConfigInput(0,
		syncSourceInputWithTargets(0, "http://proxy-a.internal:18080", "public", "reader-a", testSyncPageSecret, []string{"oaf-a"}),
		syncSourceInputWithTargets(0, "http://proxy-b.internal:18080", "internal", "reader-b", testSyncPageSecret, []string{"oaf-b", "oaf-a"}),
	)
	in.TargetServices = nil
	_, err := core.SkillSyncPutConfig(in, "admin")
	if !errors.Is(err, ErrInvalidForm) {
		t.Fatalf("want ErrInvalidForm, got %v", err)
	}
	if !strings.Contains(err.Error(), `sources[1]: targetServices[1] "oaf-a" is already bound to sources[0]`) {
		t.Fatalf("error = %q, want cross-source duplicate details", err.Error())
	}
	var count int64
	if err := core.DB.Model(&store.NacosSkillSyncSource{}).Count(&count).Error; err != nil {
		t.Fatal(err)
	}
	if count != 0 {
		t.Fatalf("sources = %d, want 0 after rejected save", count)
	}
}

func TestSkillSyncPutConfigRejectsPerSourceDuplicateTarget(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	seedConfigTargetServices(t, core, "oaf-a", "oaf-b")
	in := multiSourceConfigInput(0,
		syncSourceInputWithTargets(0, "http://proxy-a.internal:18080", "public", "reader-a", testSyncPageSecret, []string{"oaf-a", "oaf-a"}),
		syncSourceInputWithTargets(0, "http://proxy-b.internal:18080", "internal", "reader-b", testSyncPageSecret, []string{"oaf-b"}),
	)
	in.TargetServices = nil
	_, err := core.SkillSyncPutConfig(in, "admin")
	if !errors.Is(err, ErrInvalidForm) || !strings.Contains(err.Error(), `sources[0]: targetServices[1] "oaf-a" is duplicated`) {
		t.Fatalf("want per-source duplicate error, got %v", err)
	}
}

func TestSkillSyncPutConfigAllowsOneSourceWithEmptyTargets(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	seedConfigTargetServices(t, core, "oaf-a", "oaf-b")
	in := multiSourceConfigInput(0,
		syncSourceInputWithTargets(0, "http://proxy-a.internal:18080", "public", "reader-a", testSyncPageSecret, []string{}),
		syncSourceInputWithTargets(0, "http://proxy-b.internal:18080", "internal", "reader-b", testSyncPageSecret, []string{"oaf-b"}),
	)
	in.TargetServices = nil
	view, err := core.SkillSyncPutConfig(in, "admin")
	if err != nil {
		t.Fatalf("put config: %v", err)
	}
	if view.Sources[0].TargetServices == nil || len(view.Sources[0].TargetServices) != 0 {
		t.Fatalf("sources[0].targetServices = %#v, want empty non-nil", view.Sources[0].TargetServices)
	}
	if want := []string{"oaf-b"}; !reflect.DeepEqual(view.Sources[1].TargetServices, want) {
		t.Fatalf("sources[1].targetServices = %#v, want %#v", view.Sources[1].TargetServices, want)
	}
	if want := []string{"oaf-b"}; !reflect.DeepEqual(view.TargetServices, want) {
		t.Fatalf("top-level targetServices = %#v, want %#v", view.TargetServices, want)
	}
	rows := []store.NacosSkillSyncSource{}
	if err := core.DB.Order("sort_order asc, id asc").Find(&rows).Error; err != nil {
		t.Fatal(err)
	}
	if len(rows) != 2 || rows[0].TargetServices != "[]" || rows[1].TargetServices != `["oaf-b"]` {
		t.Fatalf("source rows = %+v, want [] and [oaf-b]", rows)
	}
	parent := store.NacosSkillSyncConfig{}
	if err := core.DB.First(&parent, 1).Error; err != nil {
		t.Fatal(err)
	}
	if parent.TargetServices != `["oaf-b"]` {
		t.Fatalf("parent target_services = %q, want [oaf-b]", parent.TargetServices)
	}
}

func TestSkillSyncPutConfigAllowsAllSourcesWithoutTargets(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	seedConfigTargetServices(t, core, "oaf-a", "oaf-b")
	in := multiSourceConfigInput(0,
		syncSourceInputWithTargets(0, "http://proxy-a.internal:18080", "public", "reader-a", testSyncPageSecret, []string{}),
		syncSourceInputWithTargets(0, "http://proxy-b.internal:18080", "internal", "reader-b", testSyncPageSecret, []string{}),
	)
	in.TargetServices = nil
	view, err := core.SkillSyncPutConfig(in, "admin")
	if err != nil {
		t.Fatalf("put config with all empty targets: %v", err)
	}
	if view.TargetServices == nil || len(view.TargetServices) != 0 {
		t.Fatalf("top-level targetServices = %#v, want empty non-nil", view.TargetServices)
	}
	if len(view.Sources) != 2 {
		t.Fatalf("sources = %+v, want 2", view.Sources)
	}
	for i, source := range view.Sources {
		if source.TargetServices == nil || len(source.TargetServices) != 0 {
			t.Fatalf("sources[%d].targetServices = %#v, want empty non-nil", i, source.TargetServices)
		}
	}
	rows := []store.NacosSkillSyncSource{}
	if err := core.DB.Order("sort_order asc, id asc").Find(&rows).Error; err != nil {
		t.Fatal(err)
	}
	if len(rows) != 2 || rows[0].TargetServices != "[]" || rows[1].TargetServices != "[]" {
		t.Fatalf("source rows = %+v, want both []", rows)
	}
	parent := store.NacosSkillSyncConfig{}
	if err := core.DB.First(&parent, 1).Error; err != nil {
		t.Fatal(err)
	}
	if parent.TargetServices != "[]" {
		t.Fatalf("parent target_services = %q, want []", parent.TargetServices)
	}
	runtime, err := core.SkillSyncRuntime()
	if err != nil {
		t.Fatalf("runtime: %v", err)
	}
	if len(runtime.Sources) != 2 || len(runtime.Targets) != 0 {
		t.Fatalf("runtime = %+v, want 2 sources and no top-level targets", runtime)
	}
	for i, source := range runtime.Sources {
		if len(source.Targets) != 0 {
			t.Fatalf("runtime sources[%d].targets = %+v, want empty", i, source.Targets)
		}
	}
}

func TestSkillSyncPutConfigUnknownTargetReportsSourceIndex(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	seedConfigTargetServices(t, core, "oaf-a")
	in := multiSourceConfigInput(0,
		syncSourceInputWithTargets(0, "http://proxy-a.internal:18080", "public", "reader-a", testSyncPageSecret, []string{"oaf-a"}),
		syncSourceInputWithTargets(0, "http://proxy-b.internal:18080", "internal", "reader-b", testSyncPageSecret, []string{"oaf-missing"}),
	)
	in.TargetServices = nil
	_, err := core.SkillSyncPutConfig(in, "admin")
	if !errors.Is(err, ErrInvalidForm) {
		t.Fatalf("want ErrInvalidForm, got %v", err)
	}
	if !strings.Contains(err.Error(), `sources[1]: targetServices[0]: service "oaf-missing" does not exist`) {
		t.Fatalf("error = %q, want sources[1] existence error", err.Error())
	}
}

func TestSkillSyncPutConfigSourcesWithoutTargetsUseTopLevelForFirstSource(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	seedConfigTargetServices(t, core, "oaf-a", "oaf-b")
	in := multiSourceConfigInput(0,
		syncSourceInput(0, "http://proxy-a.internal:18080", "public", "reader-a", testSyncPageSecret),
		syncSourceInput(0, "http://proxy-b.internal:18080", "internal", "reader-b", testSyncPageSecret),
	)
	in.TargetServices = []string{"oaf-a", "oaf-b"}
	view, err := core.SkillSyncPutConfig(in, "admin")
	if err != nil {
		t.Fatalf("put config: %v", err)
	}
	if want := []string{"oaf-a", "oaf-b"}; !reflect.DeepEqual(view.Sources[0].TargetServices, want) {
		t.Fatalf("sources[0].targetServices = %#v, want %#v", view.Sources[0].TargetServices, want)
	}
	if view.Sources[1].TargetServices == nil || len(view.Sources[1].TargetServices) != 0 {
		t.Fatalf("sources[1].targetServices = %#v, want empty non-nil", view.Sources[1].TargetServices)
	}
	if want := []string{"oaf-a", "oaf-b"}; !reflect.DeepEqual(view.TargetServices, want) {
		t.Fatalf("top-level targetServices = %#v, want %#v", view.TargetServices, want)
	}
	mixed := multiSourceConfigInput(view.Version,
		syncSourceInputWithTargets(int64(view.Sources[0].ID), "http://proxy-a.internal:18080", "public", "reader-a", "", []string{"oaf-b"}),
		syncSourceInput(int64(view.Sources[1].ID), "http://proxy-b.internal:18080", "internal", "reader-b", ""),
	)
	mixed.TargetServices = []string{"oaf-a"}
	next, err := core.SkillSyncPutConfig(mixed, "admin")
	if err != nil {
		t.Fatalf("second put: %v", err)
	}
	if want := []string{"oaf-b"}; !reflect.DeepEqual(next.Sources[0].TargetServices, want) {
		t.Fatalf("sources[0].targetServices = %#v, want explicit %#v", next.Sources[0].TargetServices, want)
	}
	if next.Sources[1].TargetServices == nil || len(next.Sources[1].TargetServices) != 0 {
		t.Fatalf("sources[1].targetServices = %#v, want empty non-nil", next.Sources[1].TargetServices)
	}
	if want := []string{"oaf-b"}; !reflect.DeepEqual(next.TargetServices, want) {
		t.Fatalf("top-level targetServices = %#v, want %#v (top-level ignored when sources carry targets)", next.TargetServices, want)
	}
}

func TestSkillSyncPutConfigLegacyPayloadStillStoresTargetServices(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	seedConfigTargetServices(t, core, "oaf-demo")
	view, err := core.SkillSyncPutConfig(validSyncConfigInput(), "admin")
	if err != nil {
		t.Fatalf("put config: %v", err)
	}
	if len(view.Sources) != 1 {
		t.Fatalf("sources = %+v, want 1", view.Sources)
	}
	if want := []string{"oaf-demo"}; !reflect.DeepEqual(view.Sources[0].TargetServices, want) {
		t.Fatalf("sources[0].targetServices = %#v, want %#v", view.Sources[0].TargetServices, want)
	}
	rows := []store.NacosSkillSyncSource{}
	if err := core.DB.Find(&rows).Error; err != nil {
		t.Fatal(err)
	}
	if len(rows) != 1 || rows[0].TargetServices != `["oaf-demo"]` {
		t.Fatalf("source rows = %+v, want target_services [\"oaf-demo\"]", rows)
	}
}

func TestSkillSyncRuntimePerSourceTargetsSchemaFour(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	seedConfigTargetServices(t, core, "oaf-s3-a", "oaf-s3-b", "oaf-s3-c", "oaf-s3-ghost")
	seedSyncService(t, core, "oaf-s3-stopped", store.StatusStopped, "http://oaf-s3-stopped-svc.test.svc.cluster.local:8100", `{"SKILL_STORAGE_TYPE":"s3"}`)
	seedSyncService(t, core, "oaf-local", store.StatusRunning, "http://oaf-local-svc.test.svc.cluster.local:8100", `{}`)
	in := multiSourceConfigInput(0,
		syncSourceInputWithTargets(0, "http://proxy-a.internal:18080", "public", "reader-a", testSyncPageSecret, []string{"oaf-s3-a", "oaf-s3-stopped", "oaf-local", "oaf-s3-ghost"}),
		syncSourceInputWithTargets(0, "http://proxy-b.internal:18080", "internal", "reader-b", testSyncPageSecret, []string{}),
		syncSourceInputWithTargets(0, "http://proxy-c.internal:18080", "team-c", "reader-c", testSyncPageSecret, []string{"oaf-s3-c", "oaf-s3-b"}),
	)
	in.TargetServices = nil
	if _, err := core.SkillSyncPutConfig(in, "admin"); err != nil {
		t.Fatalf("put config: %v", err)
	}
	if err := core.DB.Where("k8s_name = ?", "oaf-s3-ghost").Delete(&store.ServiceEntity{}).Error; err != nil {
		t.Fatal(err)
	}
	runtime, err := core.SkillSyncRuntime()
	if err != nil {
		t.Fatalf("runtime: %v", err)
	}
	if runtime.SchemaVersion != 4 {
		t.Fatalf("runtime schemaVersion = %d, want 4", runtime.SchemaVersion)
	}
	if len(runtime.Sources) != 3 {
		t.Fatalf("runtime sources = %+v, want 3", runtime.Sources)
	}
	if runtime.Sources[0].Targets == nil || len(runtime.Sources[0].Targets) != 1 || runtime.Sources[0].Targets[0].Service != "oaf-s3-a" {
		t.Fatalf("runtime source[0].targets = %+v, want only valid oaf-s3-a", runtime.Sources[0].Targets)
	}
	if runtime.Sources[1].Targets == nil || len(runtime.Sources[1].Targets) != 0 {
		t.Fatalf("runtime source[1].targets = %#v, want empty non-nil", runtime.Sources[1].Targets)
	}
	if len(runtime.Sources[2].Targets) != 2 || runtime.Sources[2].Targets[0].Service != "oaf-s3-c" || runtime.Sources[2].Targets[1].Service != "oaf-s3-b" {
		t.Fatalf("runtime source[2].targets = %+v, want configured order [oaf-s3-c oaf-s3-b]", runtime.Sources[2].Targets)
	}
	top := []string{}
	for _, target := range runtime.Targets {
		top = append(top, target.Service)
	}
	if want := []string{"oaf-s3-a", "oaf-s3-c", "oaf-s3-b"}; !reflect.DeepEqual(top, want) {
		t.Fatalf("runtime top-level targets = %v, want source-ordered union %v", top, want)
	}
	targets, err := core.SkillSyncTargets(false)
	if err != nil {
		t.Fatalf("targets: %v", err)
	}
	if len(targets.Targets) != 3 {
		t.Fatalf("targets = %+v, want 3 enabled union targets", targets.Targets)
	}
}

func syncSourceInputNamed(id int64, name, baseURL, namespace, username, password string, targets []string) SkillSyncSourceInput {
	in := syncSourceInputWithTargets(id, baseURL, namespace, username, password, targets)
	in.Name = &name
	return in
}

func TestSkillSyncPutConfigPersistsSourceNames(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	seedConfigTargetServices(t, core, "oaf-a", "oaf-b")
	longName := strings.Repeat("名", skillSyncSourceNameLimit)
	in := multiSourceConfigInput(0,
		syncSourceInputNamed(0, "  生产 Nacos  ", "http://proxy-a.internal:18080", "public", "reader-a", testSyncPageSecret, []string{"oaf-a"}),
		syncSourceInputNamed(0, longName, "http://proxy-b.internal:18080", "internal", "reader-b", testSyncPageSecret+"-b", []string{"oaf-b"}),
	)
	view, err := core.SkillSyncPutConfig(in, "admin")
	if err != nil {
		t.Fatalf("put config: %v", err)
	}
	if view.Sources[0].Name != "生产 Nacos" || view.Sources[1].Name != longName {
		t.Fatalf("source names = %q/%q, want trimmed and 64-rune name", view.Sources[0].Name, view.Sources[1].Name)
	}
	rows := []store.NacosSkillSyncSource{}
	if err := core.DB.Order("sort_order asc, id asc").Find(&rows).Error; err != nil {
		t.Fatal(err)
	}
	if rows[0].Name != "生产 Nacos" || rows[1].Name != longName {
		t.Fatalf("stored source names = %q/%q", rows[0].Name, rows[1].Name)
	}
	got, err := core.SkillSyncConfig()
	if err != nil {
		t.Fatalf("config: %v", err)
	}
	if !reflect.DeepEqual(got.Sources, view.Sources) {
		t.Fatalf("round trip sources = %+v, want %+v", got.Sources, view.Sources)
	}
	runtime, err := core.SkillSyncRuntime()
	if err != nil {
		t.Fatalf("runtime: %v", err)
	}
	encoded, err := json.Marshal(runtime)
	if err != nil {
		t.Fatal(err)
	}
	if strings.Contains(string(encoded), `"name"`) || strings.Contains(string(encoded), "生产 Nacos") {
		t.Fatalf("runtime payload must not expose source names: %s", encoded)
	}
}

func TestSkillSyncPutConfigUpdatesSourceNames(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	seedConfigTargetServices(t, core, "oaf-a", "oaf-b")
	first, err := core.SkillSyncPutConfig(multiSourceConfigInput(0,
		syncSourceInputNamed(0, "生产", "http://proxy-a.internal:18080", "public", "reader-a", testSyncPageSecret, []string{"oaf-a"}),
		syncSourceInputNamed(0, "备源", "http://proxy-b.internal:18080", "internal", "reader-b", testSyncPageSecret+"-b", []string{"oaf-b"}),
	), "admin")
	if err != nil {
		t.Fatalf("first put: %v", err)
	}
	renamed := syncSourceInputNamed(first.Sources[0].ID, " 预发 ", first.Sources[0].ProxyBaseURL, first.Sources[0].Namespace, first.Sources[0].Username, "", []string{"oaf-a"})
	omitted := syncSourceInputWithTargets(first.Sources[1].ID, first.Sources[1].ProxyBaseURL, first.Sources[1].Namespace, first.Sources[1].Username, "", []string{"oaf-b"})
	second, err := core.SkillSyncPutConfig(multiSourceConfigInput(first.Version, renamed, omitted), "admin")
	if err != nil {
		t.Fatalf("second put: %v", err)
	}
	if second.Sources[0].Name != "预发" || second.Sources[1].Name != "备源" {
		t.Fatalf("names after update = %q/%q, want 预发 and preserved 备源", second.Sources[0].Name, second.Sources[1].Name)
	}
	cleared := syncSourceInputNamed(second.Sources[1].ID, "", second.Sources[1].ProxyBaseURL, second.Sources[1].Namespace, second.Sources[1].Username, "", []string{"oaf-b"})
	third, err := core.SkillSyncPutConfig(multiSourceConfigInput(second.Version, renamed, cleared), "admin")
	if err != nil {
		t.Fatalf("third put: %v", err)
	}
	if third.Sources[1].Name != "" {
		t.Fatalf("cleared name = %q, want empty", third.Sources[1].Name)
	}
	single, err := core.SkillSyncPutConfig(multiSourceConfigInput(third.Version,
		syncSourceInputNamed(third.Sources[0].ID, "预发", third.Sources[0].ProxyBaseURL, third.Sources[0].Namespace, third.Sources[0].Username, "", []string{"oaf-a"}),
	), "admin")
	if err != nil {
		t.Fatalf("single source put: %v", err)
	}
	legacy := SkillSyncConfigInput{
		ProxyBaseURL:   single.Sources[0].ProxyBaseURL,
		Namespace:      single.Sources[0].Namespace,
		Username:       single.Sources[0].Username,
		ProxyTimeout:   "30s",
		TargetServices: []string{"oaf-a"},
		Version:        syncConfigVersion(single.Version),
	}
	legacyView, err := core.SkillSyncPutConfig(legacy, "admin")
	if err != nil {
		t.Fatalf("legacy put: %v", err)
	}
	if legacyView.Sources[0].Name != "预发" {
		t.Fatalf("legacy put name = %q, want preserved 预发", legacyView.Sources[0].Name)
	}
}

func TestSkillSyncPutConfigRejectsInvalidSourceNames(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	seedConfigTargetServices(t, core, "oaf-a", "oaf-b")
	tooLong := multiSourceConfigInput(0,
		syncSourceInputNamed(0, strings.Repeat("名", skillSyncSourceNameLimit+1), "http://proxy-a.internal:18080", "public", "reader-a", testSyncPageSecret, []string{"oaf-a"}),
	)
	if _, err := core.SkillSyncPutConfig(tooLong, "admin"); !errors.Is(err, ErrInvalidForm) || !strings.Contains(err.Error(), "sources[0]: name must be at most 64 chars") {
		t.Fatalf("too long name err = %v, want 400 sources[0] name limit", err)
	}
	duplicated := multiSourceConfigInput(0,
		syncSourceInputNamed(0, "生产", "http://proxy-a.internal:18080", "public", "reader-a", testSyncPageSecret, []string{"oaf-a"}),
		syncSourceInputNamed(0, " 生产 ", "http://proxy-b.internal:18080", "internal", "reader-b", testSyncPageSecret+"-b", []string{"oaf-b"}),
	)
	_, err := core.SkillSyncPutConfig(duplicated, "admin")
	if !errors.Is(err, ErrInvalidForm) || !strings.Contains(err.Error(), "sources[1]: name \"生产\" is duplicated with sources[0]") {
		t.Fatalf("duplicated name err = %v, want both source indexes", err)
	}
	emptyNames := multiSourceConfigInput(0,
		syncSourceInputNamed(0, "", "http://proxy-a.internal:18080", "public", "reader-a", testSyncPageSecret, []string{"oaf-a"}),
		syncSourceInputNamed(0, "   ", "http://proxy-b.internal:18080", "internal", "reader-b", testSyncPageSecret+"-b", []string{"oaf-b"}),
	)
	if view, err := core.SkillSyncPutConfig(emptyNames, "admin"); err != nil {
		t.Fatalf("empty names should be allowed: %v", err)
	} else if view.Sources[0].Name != "" || view.Sources[1].Name != "" {
		t.Fatalf("empty names stored as %q/%q", view.Sources[0].Name, view.Sources[1].Name)
	}
}
