package service

import (
	"errors"
	"strings"
	"testing"

	"agent-manager/backend/internal/store"
)

func syncConfigVersion(v int64) *int64 {
	return &v
}

func validSyncConfigInput() SkillSyncConfigInput {
	return SkillSyncConfigInput{
		ProxyBaseURL: "http://nacos-skill-proxy.agent-platform.svc.cluster.local:18080",
		Namespace:    "public",
		Username:     "reader-ro",
		Password:     "first-pw",
		ProxyTimeout: "30s",
		Version:      syncConfigVersion(0),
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
		t.Fatalf("configured = true, want false")
	}
	if view.Version != 0 {
		t.Fatalf("version = %d, want 0", view.Version)
	}
	if view.PasswordConfigured {
		t.Fatalf("passwordConfigured = true, want false")
	}
	if view.ProxyBaseURL != "" || view.Namespace != "" || view.Username != "" || view.UpdatedAt != "" {
		t.Fatalf("unconfigured view must be empty: %+v", view)
	}
}

func TestSkillSyncPutConfigFirstSaveRequiresPassword(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	in := validSyncConfigInput()
	in.Password = "   "
	if _, err := core.SkillSyncPutConfig(in, "admin"); !errors.Is(err, ErrInvalidForm) {
		t.Fatalf("err = %v, want ErrInvalidForm", err)
	} else if !strings.Contains(err.Error(), "password is required on first save") {
		t.Fatalf("err = %v, want password is required on first save", err)
	}
}

func TestSkillSyncPutConfigMasksPasswordInView(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	view, err := core.SkillSyncPutConfig(validSyncConfigInput(), "admin")
	if err != nil {
		t.Fatalf("put config: %v", err)
	}
	if !view.Configured || !view.PasswordConfigured {
		t.Fatalf("view = %+v, want configured + passwordConfigured", view)
	}
	if view.Version != 1 {
		t.Fatalf("version = %d, want 1", view.Version)
	}
	row := store.NacosSkillSyncConfig{}
	if err := core.DB.Where("id = ?", 1).Take(&row).Error; err != nil {
		t.Fatalf("read row: %v", err)
	}
	if !strings.HasPrefix(row.PasswordCipher, "v1:") {
		t.Fatalf("password_cipher = %q, want v1: prefix", row.PasswordCipher)
	}
	if strings.Contains(row.PasswordCipher, "first-pw") {
		t.Fatalf("password_cipher leaks plaintext: %q", row.PasswordCipher)
	}
}

func TestSkillSyncPutConfigKeepsPasswordWhenEmpty(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	if _, err := core.SkillSyncPutConfig(validSyncConfigInput(), "admin"); err != nil {
		t.Fatalf("first save: %v", err)
	}
	before := store.NacosSkillSyncConfig{}
	if err := core.DB.Where("id = ?", 1).Take(&before).Error; err != nil {
		t.Fatalf("read row: %v", err)
	}
	second := validSyncConfigInput()
	second.Password = ""
	second.Username = "reader-ro-2"
	second.Version = syncConfigVersion(1)
	view, err := core.SkillSyncPutConfig(second, "admin")
	if err != nil {
		t.Fatalf("second save: %v", err)
	}
	if view.Version != 2 {
		t.Fatalf("version = %d, want 2", view.Version)
	}
	after := store.NacosSkillSyncConfig{}
	if err := core.DB.Where("id = ?", 1).Take(&after).Error; err != nil {
		t.Fatalf("read row: %v", err)
	}
	if after.PasswordCipher != before.PasswordCipher {
		t.Fatalf("password_cipher changed on empty password save")
	}
	if after.Username != "reader-ro-2" {
		t.Fatalf("username = %q, want reader-ro-2", after.Username)
	}
}

func TestSkillSyncPutConfigNormalizesAndValidates(t *testing.T) {
	cases := []struct {
		name     string
		mutate   func(*SkillSyncConfigInput)
		wantErr  bool
		field    string
		expected string
	}{
		{"baseUrl_trims_trailing_slash", func(in *SkillSyncConfigInput) {
			in.ProxyBaseURL = "http://proxy.internal:18080/"
		}, false, "ProxyBaseURL", "http://proxy.internal:18080"},
		{"baseUrl_https_ok", func(in *SkillSyncConfigInput) {
			in.ProxyBaseURL = "https://proxy.internal"
		}, false, "ProxyBaseURL", "https://proxy.internal"},
		{"baseUrl_bad_scheme", func(in *SkillSyncConfigInput) {
			in.ProxyBaseURL = "ftp://proxy.internal"
		}, true, "", ""},
		{"baseUrl_missing_host", func(in *SkillSyncConfigInput) {
			in.ProxyBaseURL = "http://"
		}, true, "", ""},
		{"baseUrl_empty", func(in *SkillSyncConfigInput) {
			in.ProxyBaseURL = "   "
		}, true, "", ""},
		{"baseUrl_too_long", func(in *SkillSyncConfigInput) {
			in.ProxyBaseURL = "http://proxy.internal/" + strings.Repeat("a", skillSyncProxyBaseURLLimit)
		}, true, "", ""},
		{"namespace_empty_defaults_public", func(in *SkillSyncConfigInput) {
			in.Namespace = ""
		}, false, "Namespace", "public"},
		{"namespace_bad_chars", func(in *SkillSyncConfigInput) {
			in.Namespace = "bad namespace"
		}, true, "", ""},
		{"username_empty", func(in *SkillSyncConfigInput) {
			in.Username = "  "
		}, true, "", ""},
		{"username_too_long", func(in *SkillSyncConfigInput) {
			in.Username = strings.Repeat("u", skillSyncUsernameLimit+1)
		}, true, "", ""},
		{"password_too_long", func(in *SkillSyncConfigInput) {
			in.Password = strings.Repeat("p", skillSyncPasswordLimit+1)
		}, true, "", ""},
		{"timeout_empty_defaults_30s", func(in *SkillSyncConfigInput) {
			in.ProxyTimeout = ""
		}, false, "ProxyTimeout", "30s"},
		{"timeout_21s_ok", func(in *SkillSyncConfigInput) {
			in.ProxyTimeout = "21s"
		}, false, "ProxyTimeout", "21s"},
		{"timeout_20s_rejected", func(in *SkillSyncConfigInput) {
			in.ProxyTimeout = "20s"
		}, true, "", ""},
		{"timeout_19s_rejected", func(in *SkillSyncConfigInput) {
			in.ProxyTimeout = "19s"
		}, true, "", ""},
		{"timeout_not_duration", func(in *SkillSyncConfigInput) {
			in.ProxyTimeout = "abc"
		}, true, "", ""},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			core, _, cleanup := newTestCore(t)
			defer cleanup()
			in := validSyncConfigInput()
			tc.mutate(&in)
			view, err := core.SkillSyncPutConfig(in, "admin")
			if tc.wantErr {
				if err == nil {
					t.Fatalf("err = nil, want ErrInvalidForm")
				}
				if !errors.Is(err, ErrInvalidForm) {
					t.Fatalf("err = %v, want ErrInvalidForm", err)
				}
				return
			}
			if err != nil {
				t.Fatalf("put config: %v", err)
			}
			switch tc.field {
			case "ProxyBaseURL":
				if view.ProxyBaseURL != tc.expected {
					t.Fatalf("proxyBaseUrl = %q, want %q", view.ProxyBaseURL, tc.expected)
				}
			case "Namespace":
				if view.Namespace != tc.expected {
					t.Fatalf("namespace = %q, want %q", view.Namespace, tc.expected)
				}
			case "ProxyTimeout":
				if view.ProxyTimeout != tc.expected {
					t.Fatalf("proxyTimeout = %q, want %q", view.ProxyTimeout, tc.expected)
				}
			}
		})
	}
}

func TestSkillSyncPutConfigRejectsMissingVersion(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	in := validSyncConfigInput()
	in.Version = nil
	if _, err := core.SkillSyncPutConfig(in, "admin"); !errors.Is(err, ErrInvalidForm) {
		t.Fatalf("err = %v, want ErrInvalidForm", err)
	} else if !strings.Contains(err.Error(), "version is required") {
		t.Fatalf("err = %v, want version is required", err)
	}
}

func TestSkillSyncPutConfigVersionConflict(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	if _, err := core.SkillSyncPutConfig(validSyncConfigInput(), "admin"); err != nil {
		t.Fatalf("first save: %v", err)
	}
	stale := validSyncConfigInput()
	stale.Version = syncConfigVersion(0)
	if _, err := core.SkillSyncPutConfig(stale, "admin"); !errors.Is(err, ErrSkillSyncConfigConflict) {
		t.Fatalf("stale version err = %v, want ErrSkillSyncConfigConflict", err)
	}
	advance := validSyncConfigInput()
	advance.Version = syncConfigVersion(1)
	if _, err := core.SkillSyncPutConfig(advance, "admin"); err != nil {
		t.Fatalf("second save: %v", err)
	}
	behind := validSyncConfigInput()
	behind.Version = syncConfigVersion(1)
	if _, err := core.SkillSyncPutConfig(behind, "admin"); !errors.Is(err, ErrSkillSyncConfigConflict) {
		t.Fatalf("behind version err = %v, want ErrSkillSyncConfigConflict", err)
	}
}

func TestSkillSyncPutConfigBumpsVersionAndRecordsOperator(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	first, err := core.SkillSyncPutConfig(validSyncConfigInput(), "alice")
	if err != nil {
		t.Fatalf("first save: %v", err)
	}
	if first.Version != 1 || first.UpdatedBy != "alice" {
		t.Fatalf("view = %+v, want version 1 + updatedBy alice", first)
	}
	if first.UpdatedAt == "" {
		t.Fatalf("updatedAt empty")
	}
	second := validSyncConfigInput()
	second.Version = syncConfigVersion(1)
	second.Username = "reader-ro-2"
	view, err := core.SkillSyncPutConfig(second, strings.Repeat("b", skillSyncOperatorLimit+10))
	if err != nil {
		t.Fatalf("second save: %v", err)
	}
	if view.Version != 2 {
		t.Fatalf("version = %d, want 2", view.Version)
	}
	if len(view.UpdatedBy) != skillSyncOperatorLimit {
		t.Fatalf("updatedBy length = %d, want truncated to %d", len(view.UpdatedBy), skillSyncOperatorLimit)
	}
	row := store.NacosSkillSyncConfig{}
	if err := core.DB.Where("id = ?", 1).Take(&row).Error; err != nil {
		t.Fatalf("read row: %v", err)
	}
	if row.Version != 2 {
		t.Fatalf("row version = %d, want 2", row.Version)
	}
}

func TestSkillSyncRuntimeReturnsPlaintextForSyncer(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	if _, err := core.SkillSyncPutConfig(validSyncConfigInput(), "admin"); err != nil {
		t.Fatalf("put config: %v", err)
	}
	view, err := core.SkillSyncRuntime()
	if err != nil {
		t.Fatalf("runtime: %v", err)
	}
	if view.SchemaVersion != 1 || view.GeneratedAt == "" {
		t.Fatalf("runtime envelope invalid: %+v", view)
	}
	if view.ConfigVersion != 1 {
		t.Fatalf("configVersion = %d, want 1", view.ConfigVersion)
	}
	if view.Config == nil {
		t.Fatalf("config = nil, want plaintext config")
	}
	if view.Config.Password != "first-pw" {
		t.Fatalf("config.password = %q, want first-pw", view.Config.Password)
	}
	if view.Config.ProxyBaseURL != "http://nacos-skill-proxy.agent-platform.svc.cluster.local:18080" {
		t.Fatalf("config.proxyBaseUrl = %q", view.Config.ProxyBaseURL)
	}
	if view.Config.Namespace != "public" || view.Config.Username != "reader-ro" || view.Config.ProxyTimeout != "30s" {
		t.Fatalf("config fields = %+v", view.Config)
	}
	if view.Targets == nil {
		t.Fatalf("targets must be an array, not nil")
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
	if view.ConfigVersion != 0 {
		t.Fatalf("configVersion = %d, want 0", view.ConfigVersion)
	}
	if view.Targets == nil {
		t.Fatalf("targets must be an array, not nil")
	}
}

func TestSkillSyncRuntimeFailsClosedOnUndecryptableRow(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	row := store.NacosSkillSyncConfig{
		ID:             1,
		ProxyBaseURL:   "http://proxy.internal:18080",
		Namespace:      "public",
		Username:       "reader-ro",
		PasswordCipher: "v1:ZmFrZS1jaXBoZXJ0ZXh0LWZvci11bml0LXRlc3Q=",
		ProxyTimeout:   "30s",
		Version:        1,
	}
	if err := core.DB.Create(&row).Error; err != nil {
		t.Fatalf("seed row: %v", err)
	}
	view, err := core.SkillSyncRuntime()
	if err == nil {
		t.Fatalf("runtime err = nil, want error (config must not fall back to null)")
	}
	if !errors.Is(err, ErrSkillSyncConfigUnreadable) {
		t.Fatalf("runtime err = %v, want ErrSkillSyncConfigUnreadable", err)
	}
	if view.Config != nil {
		t.Fatalf("config = %+v, want nil on failure", view.Config)
	}
}

func TestSkillSyncRuntimeTargetsMatchTargetsEndpoint(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	seedSyncService(t, core, "oaf-s3-running", store.StatusRunning, "http://oaf-s3-running-svc.test.svc.cluster.local:8100", `{"SKILL_STORAGE_TYPE":"s3"}`)
	if _, _, err := core.SkillSyncPutBindings(SkillSyncBindingsInput{
		Bindings: []SkillSyncBindingInput{{
			ServiceK8sName: "oaf-s3-running",
			SkillNamespace: "public",
			SkillName:      "alpha",
			VersionPin:     "1.0.0",
			Mode:           skillSyncModeApply,
		}},
	}); err != nil {
		t.Fatalf("put bindings: %v", err)
	}
	runtime, err := core.SkillSyncRuntime()
	if err != nil {
		t.Fatalf("runtime: %v", err)
	}
	targets, err := core.SkillSyncTargets(false)
	if err != nil {
		t.Fatalf("targets: %v", err)
	}
	if len(runtime.Targets) != len(targets.Targets) {
		t.Fatalf("runtime targets = %d, want %d", len(runtime.Targets), len(targets.Targets))
	}
	for index, want := range targets.Targets {
		got := runtime.Targets[index]
		if got.Service != want.Service || got.BaseURL != want.BaseURL || got.StorageType != want.StorageType || got.SyncEnabled != want.SyncEnabled {
			t.Fatalf("runtime target[%d] = %+v, want %+v", index, got, want)
		}
		if len(got.Skills) != len(want.Skills) {
			t.Fatalf("runtime target[%d] skills = %d, want %d", index, len(got.Skills), len(want.Skills))
		}
	}
}

func TestSkillSyncBindingsOrderAndFields(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	seedSyncService(t, core, "oaf-b", store.StatusRunning, "http://oaf-b-svc.test.svc.cluster.local:8100", `{"SKILL_STORAGE_TYPE":"s3"}`)
	seedSyncService(t, core, "oaf-a", store.StatusRunning, "http://oaf-a-svc.test.svc.cluster.local:8100", `{"SKILL_STORAGE_TYPE":"s3"}`)
	rows := []store.ServiceSkillBinding{
		{ServiceK8sName: "oaf-b", SkillNamespace: "public", SkillName: "zeta", VersionPin: "1.0.0", Mode: skillSyncModeDryRun, Enabled: true, Note: "note-b"},
		{ServiceK8sName: "oaf-a", SkillNamespace: "team-b", SkillName: "alpha", LabelPin: "stable", Mode: skillSyncModeApply, Enabled: false, Note: "note-a2"},
		{ServiceK8sName: "oaf-a", SkillNamespace: "public", SkillName: "alpha", VersionPin: "2.0.0", Mode: skillSyncModeApply, Enabled: true, Note: "note-a1"},
	}
	if err := core.DB.Create(&rows).Error; err != nil {
		t.Fatalf("seed bindings: %v", err)
	}
	got, err := core.SkillSyncBindings()
	if err != nil {
		t.Fatalf("bindings: %v", err)
	}
	if len(got) != 3 {
		t.Fatalf("bindings = %d, want 3", len(got))
	}
	order := []string{"oaf-a|public|alpha", "oaf-a|team-b|alpha", "oaf-b|public|zeta"}
	for index, want := range order {
		row := got[index]
		key := row.ServiceK8sName + "|" + row.SkillNamespace + "|" + row.SkillName
		if key != want {
			t.Fatalf("bindings[%d] = %q, want %q", index, key, want)
		}
		if row.ID == 0 {
			t.Fatalf("bindings[%d] id = 0, want > 0", index)
		}
		if row.CreatedAt.IsZero() || row.UpdatedAt.IsZero() {
			t.Fatalf("bindings[%d] timestamps missing", index)
		}
	}
	if got[0].Enabled != true || got[0].Note != "note-a1" {
		t.Fatalf("bindings[0] = %+v, want enabled + note-a1", got[0])
	}
	if got[1].Enabled != false || got[1].LabelPin != "stable" {
		t.Fatalf("bindings[1] = %+v, want disabled + labelPin stable", got[1])
	}
}
