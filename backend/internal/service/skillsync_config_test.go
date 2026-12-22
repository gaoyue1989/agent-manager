package service

import (
	"errors"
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

func TestSkillSyncPutConfigRejectsEmptyTargetServices(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	in := validSyncConfigInput()
	in.TargetServices = []string{}
	_, err := core.SkillSyncPutConfig(in, "admin")
	if !errors.Is(err, ErrInvalidForm) || !strings.Contains(err.Error(), "at least 1") {
		t.Fatalf("want ErrInvalidForm mentioning at least 1, got %v", err)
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
	if len(view.Targets) != 0 || view.SchemaVersion != 2 {
		t.Fatalf("runtime = %+v, want schemaVersion 2 and no targets", view)
	}
}

func TestSkillSyncRuntimeFailsClosedOnUndecryptableRow(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	row := store.NacosSkillSyncConfig{ID: 1, ProxyBaseURL: "http://proxy.internal:18080", Namespace: "public", Username: "reader-ro", PasswordCipher: "not-a-valid-cipher", ProxyTimeout: "30s", TargetServices: `["oaf-demo"]`, Version: 1, UpdatedAt: time.Now().UTC()}
	if err := core.DB.Create(&row).Error; err != nil {
		t.Fatal(err)
	}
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

func TestSkillSyncRuntimeSchemaVersionIsTwo(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	view, err := core.SkillSyncRuntime()
	if err != nil {
		t.Fatalf("runtime: %v", err)
	}
	if view.SchemaVersion != 2 {
		t.Fatalf("runtime schemaVersion = %d, want 2", view.SchemaVersion)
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
