package main

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"log"
	"strings"
	"testing"
	"time"
)

type proxyBuilder struct {
	proxy  ProxyClient
	builds int
}

func (b *proxyBuilder) build(proxySettings) ProxyClient {
	b.builds++
	return b.proxy
}

func validRuntimeConfig() *RuntimeConfig {
	return &RuntimeConfig{
		ProxyBaseURL: "http://proxy.internal:18080",
		Namespace:    "public",
		Username:     "reader-ro",
		Password:     "page-secret-pw",
		ProxyTimeout: "30s",
	}
}

func newControlRoundSyncer(cfg Config, control ControlClient, proxy ProxyClient) (*Syncer, *bytes.Buffer, *proxyBuilder) {
	buffer := &bytes.Buffer{}
	builder := &proxyBuilder{proxy: proxy}
	syncer := &Syncer{
		cfg:        cfg,
		control:    control,
		writer:     &fakeBatchWriter{},
		metrics:    NewMetrics(),
		log:        log.New(buffer, "", 0),
		buildProxy: builder.build,
	}
	syncer.envProxy, syncer.envProxyOK = settingsFromEnv(cfg)
	return syncer, buffer, builder
}

func TestSettingsFromEnvRequiresAllThree(t *testing.T) {
	full := Config{ProxyBaseURL: "http://proxy.internal:18080", ProxyUsername: "reader-ro", ProxyPassword: "env-pw", Namespace: "team-a", ProxyTimeout: 30 * time.Second}
	if settings, ok := settingsFromEnv(full); !ok {
		t.Fatal("want ok for complete env")
	} else if settings.Namespace != "team-a" || settings.Timeout != 30*time.Second {
		t.Fatalf("settings namespace=%q timeout=%s, want env namespace and timeout", settings.Namespace, settings.Timeout)
	}
	emptyNamespace := full
	emptyNamespace.Namespace = ""
	if settings, ok := settingsFromEnv(emptyNamespace); !ok || settings.Namespace != defaultNamespace {
		t.Fatalf("settings namespace=%q ok=%t, want namespace %s", settings.Namespace, ok, defaultNamespace)
	}
	missingBaseURL := full
	missingBaseURL.ProxyBaseURL = ""
	if _, ok := settingsFromEnv(missingBaseURL); ok {
		t.Fatal("want ok=false when proxy base url is empty")
	}
	missingUsername := full
	missingUsername.ProxyUsername = ""
	if _, ok := settingsFromEnv(missingUsername); ok {
		t.Fatal("want ok=false when proxy username is empty")
	}
	missingPassword := full
	missingPassword.ProxyPassword = "   "
	if _, ok := settingsFromEnv(missingPassword); ok {
		t.Fatal("want ok=false when proxy password is empty")
	}
}

func TestSettingsFromControlValidates(t *testing.T) {
	cases := []struct {
		name     string
		mutate   func(*RuntimeConfig)
		wantErr  bool
		baseURL  string
		ns       string
		timeout  time.Duration
		username string
	}{
		{"baseUrl_bad_scheme", func(rc *RuntimeConfig) { rc.ProxyBaseURL = "ftp://proxy.internal" }, true, "", "", 0, ""},
		{"baseUrl_missing_host", func(rc *RuntimeConfig) { rc.ProxyBaseURL = "http://" }, true, "", "", 0, ""},
		{"baseUrl_trailing_slash", func(rc *RuntimeConfig) { rc.ProxyBaseURL = "http://proxy.internal:18080/" }, false, "http://proxy.internal:18080", "public", 30 * time.Second, "reader-ro"},
		{"namespace_empty_defaults_public", func(rc *RuntimeConfig) { rc.Namespace = "" }, false, "http://proxy.internal:18080", defaultNamespace, 30 * time.Second, "reader-ro"},
		{"namespace_invalid", func(rc *RuntimeConfig) { rc.Namespace = "bad namespace" }, true, "", "", 0, ""},
		{"username_empty", func(rc *RuntimeConfig) { rc.Username = "  " }, true, "", "", 0, ""},
		{"username_too_long", func(rc *RuntimeConfig) { rc.Username = strings.Repeat("u", settingsUserLimit+1) }, true, "", "", 0, ""},
		{"password_empty", func(rc *RuntimeConfig) { rc.Password = "" }, true, "", "", 0, ""},
		{"password_blank", func(rc *RuntimeConfig) { rc.Password = "   " }, true, "", "", 0, ""},
		{"password_too_long", func(rc *RuntimeConfig) { rc.Password = strings.Repeat("p", settingsPasswordMax+1) }, true, "", "", 0, ""},
		{"timeout_empty", func(rc *RuntimeConfig) { rc.ProxyTimeout = "" }, true, "", "", 0, ""},
		{"timeout_not_duration", func(rc *RuntimeConfig) { rc.ProxyTimeout = "abc" }, true, "", "", 0, ""},
		{"timeout_20s", func(rc *RuntimeConfig) { rc.ProxyTimeout = "20s" }, true, "", "", 0, ""},
		{"timeout_10s", func(rc *RuntimeConfig) { rc.ProxyTimeout = "10s" }, true, "", "", 0, ""},
		{"timeout_21s", func(rc *RuntimeConfig) { rc.ProxyTimeout = "21s" }, false, "http://proxy.internal:18080", "public", 21 * time.Second, "reader-ro"},
		{"valid", func(rc *RuntimeConfig) {}, false, "http://proxy.internal:18080", "public", 30 * time.Second, "reader-ro"},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			rc := validRuntimeConfig()
			tc.mutate(rc)
			settings, err := settingsFromControl(rc)
			if tc.wantErr {
				if err == nil {
					t.Fatalf("err = nil, want validation error (settings=%+v)", settings)
				}
				return
			}
			if err != nil {
				t.Fatalf("settingsFromControl: %v", err)
			}
			if settings.BaseURL != tc.baseURL || settings.Namespace != tc.ns || settings.Timeout != tc.timeout || settings.Username != tc.username {
				t.Fatalf("settings = %+v, want baseUrl=%s ns=%s timeout=%s username=%s", settings, tc.baseURL, tc.ns, tc.timeout, tc.username)
			}
		})
	}
}

func TestResolveRuntimePrefersControlOverEnv(t *testing.T) {
	cfg := testConfig()
	cfg.ProxyBaseURL = "http://env-proxy.internal:18080"
	cfg.ProxyUsername = "env-user"
	cfg.ProxyPassword = "env-pw"
	syncer, _, _ := newControlRoundSyncer(cfg, &fakeControlClient{}, &fakeProxyClient{})
	if !syncer.envProxyOK {
		t.Fatal("want env fallback available for this test")
	}
	settings, ok, err := syncer.resolveRuntime(RuntimeResponse{Config: validRuntimeConfig(), ConfigVersion: 4})
	if err != nil || !ok {
		t.Fatalf("resolveRuntime ok=%t err=%v, want control settings", ok, err)
	}
	if settings.BaseURL != "http://proxy.internal:18080" || settings.Password != "page-secret-pw" {
		t.Fatalf("settings = %+v, want page config", settings)
	}
}

func TestResolveRuntimeFallsBackToEnvWhenConfigNil(t *testing.T) {
	cfg := testConfig()
	cfg.ProxyBaseURL = "http://env-proxy.internal:18080"
	cfg.ProxyUsername = "env-user"
	cfg.ProxyPassword = "env-pw"
	syncer, _, _ := newControlRoundSyncer(cfg, &fakeControlClient{}, &fakeProxyClient{})
	settings, ok, err := syncer.resolveRuntime(RuntimeResponse{Config: nil})
	if err != nil || !ok {
		t.Fatalf("resolveRuntime ok=%t err=%v, want env fallback", ok, err)
	}
	if settings.BaseURL != "http://env-proxy.internal:18080" || settings.Password != "env-pw" {
		t.Fatalf("settings = %+v, want env settings", settings)
	}
}

func TestResolveRuntimeIdleWhenNoConfigAndNoEnv(t *testing.T) {
	cfg := testConfig()
	cfg.ProxyBaseURL = ""
	cfg.ProxyUsername = ""
	cfg.ProxyPassword = ""
	syncer, _, _ := newControlRoundSyncer(cfg, &fakeControlClient{}, &fakeProxyClient{})
	settings, ok, err := syncer.resolveRuntime(RuntimeResponse{Config: nil})
	if err != nil {
		t.Fatalf("resolveRuntime err = %v, want nil", err)
	}
	if ok {
		t.Fatalf("resolveRuntime ok = true (settings=%+v), want idle", settings)
	}
}

func TestResolveRuntimeConfigInvalidDoesNotFallBack(t *testing.T) {
	cfg := testConfig()
	cfg.ProxyBaseURL = "http://env-proxy.internal:18080"
	cfg.ProxyUsername = "env-user"
	cfg.ProxyPassword = "env-pw"
	syncer, _, _ := newControlRoundSyncer(cfg, &fakeControlClient{}, &fakeProxyClient{})
	broken := validRuntimeConfig()
	broken.ProxyTimeout = "10s"
	settings, ok, err := syncer.resolveRuntime(RuntimeResponse{Config: broken, ConfigVersion: 2})
	if err == nil {
		t.Fatalf("resolveRuntime err = nil (settings=%+v ok=%t), want fail-closed", settings, ok)
	}
	if ok {
		t.Fatal("invalid control config must not resolve to a usable setting")
	}
	if settings.BaseURL == "http://env-proxy.internal:18080" {
		t.Fatal("invalid control config must not fall back to env")
	}
}

func TestRunOnceIdleRoundCallsNoProxyAndWritesNoCursor(t *testing.T) {
	cfg := testConfig()
	cfg.ProxyBaseURL = ""
	cfg.ProxyUsername = ""
	cfg.ProxyPassword = ""
	proxy := &fakeProxyClient{}
	control := &fakeControlClient{runtime: &RuntimeResponse{Config: nil, Targets: []Target{testTarget("oaf-demo", SkillRef{Name: "alpha", Version: "1.0.0", Mode: modeApply})}}}
	syncer, buffer, builder := newControlRoundSyncer(cfg, control, proxy)
	report, err := syncer.RunOnce(context.Background())
	if err != nil {
		t.Fatalf("run once: %v", err)
	}
	if report.Targets != 0 || report.Skills != 0 {
		t.Fatalf("report = %+v, want empty idle report", report)
	}
	if proxy.detailCalls != 0 || proxy.downloadCalls != 0 {
		t.Fatalf("idle round must not call proxy: detail=%d download=%d", proxy.detailCalls, proxy.downloadCalls)
	}
	if len(control.upsertCalls) != 0 {
		t.Fatalf("idle round must not write cursors: %+v", control.upsertCalls)
	}
	if builder.builds != 0 {
		t.Fatalf("idle round must not build a proxy client: %d", builder.builds)
	}
	text := syncer.metrics.Render()
	if !strings.Contains(text, `nacos_skill_sync_cycle_total{result="idle"} 1`) {
		t.Fatalf("metrics missing idle cycle: %s", text)
	}
	if !strings.Contains(text, "nacos_skill_sync_config_version 0") {
		t.Fatalf("idle round must publish config version 0: %s", text)
	}
	if !strings.Contains(buffer.String(), "action=config_missing") {
		t.Fatalf("logs missing config_missing: %s", buffer.String())
	}
}

func TestRunOnceControlToIdleClearsConfigVersion(t *testing.T) {
	cfg := testConfig()
	cfg.ProxyBaseURL = ""
	cfg.ProxyUsername = ""
	cfg.ProxyPassword = ""
	cfg.Apply = true
	cfg.Allowlist = []string{"*"}
	proxy := &fakeProxyClient{
		details:   map[string]SkillDetail{"public|alpha": onlineDetail("1.0.0")},
		downloads: map[string]ZipResult{"public|alpha": zipResultFor(t, "1.0.0")},
	}
	control := &fakeControlClient{runtime: &RuntimeResponse{
		ConfigVersion: 5,
		Config:        validRuntimeConfig(),
		Targets:       []Target{testTarget("oaf-demo", SkillRef{Name: "alpha", Version: "1.0.0", Mode: modeApply})},
	}}
	syncer, buffer, _ := newControlRoundSyncer(cfg, control, proxy)
	if _, err := syncer.RunOnce(context.Background()); err != nil {
		t.Fatalf("first run once: %v", err)
	}
	if !strings.Contains(syncer.metrics.Render(), "nacos_skill_sync_config_version 5") {
		t.Fatalf("metrics missing config version 5: %s", syncer.metrics.Render())
	}
	if syncer.runtimeSource != runtimeSourceControl {
		t.Fatalf("runtimeSource = %q, want %q", syncer.runtimeSource, runtimeSourceControl)
	}
	control.runtime = &RuntimeResponse{ConfigVersion: 0, Config: nil, Targets: []Target{}}
	if _, err := syncer.RunOnce(context.Background()); err != nil {
		t.Fatalf("idle run once: %v", err)
	}
	if syncer.runtimeSource != "" {
		t.Fatalf("runtimeSource = %q, want cleared on idle", syncer.runtimeSource)
	}
	text := syncer.metrics.Render()
	if !strings.Contains(text, "nacos_skill_sync_config_version 0") {
		t.Fatalf("idle round must reset config version to 0: %s", text)
	}
	if !strings.Contains(text, `nacos_skill_sync_cycle_total{result="idle"} 1`) {
		t.Fatalf("metrics missing idle cycle: %s", text)
	}
	if !strings.Contains(buffer.String(), "action=config_missing") {
		t.Fatalf("logs missing config_missing: %s", buffer.String())
	}
}

func TestRunOnceRuntime404WithTargetsFallbackErrorAbortsRound(t *testing.T) {
	cfg := testConfig()
	cfg.ProxyBaseURL = "http://env-proxy.internal:18080"
	cfg.ProxyUsername = "env-user"
	cfg.ProxyPassword = "env-pw"
	cfg.Namespace = "public"
	cfg.Apply = true
	cfg.Allowlist = []string{"*"}
	proxy := &fakeProxyClient{
		details:   map[string]SkillDetail{"public|alpha": onlineDetail("1.0.0")},
		downloads: map[string]ZipResult{"public|alpha": zipResultFor(t, "1.0.0")},
	}
	fallbackErr := fmt.Errorf("control runtime unsupported (status 404), targets fallback failed: %w",
		&controlStatusError{Status: 500, Path: "GET " + targetsPath, Body: "boom"})
	control := &fakeControlClient{runtimeErr: fallbackErr}
	syncer, buffer, _ := newControlRoundSyncer(cfg, control, proxy)
	if _, err := syncer.RunOnce(context.Background()); err == nil {
		t.Fatal("targets fallback failure must fail the round")
	}
	if proxy.detailCalls != 0 || proxy.downloadCalls != 0 {
		t.Fatalf("failed round must not call proxy: detail=%d download=%d", proxy.detailCalls, proxy.downloadCalls)
	}
	if len(control.upsertCalls) != 0 {
		t.Fatalf("failed round must not write cursors: %+v", control.upsertCalls)
	}
	text := syncer.metrics.Render()
	if !strings.Contains(text, `nacos_skill_sync_cycle_total{result="error"} 1`) {
		t.Fatalf("metrics missing error cycle: %s", text)
	}
	if strings.Contains(text, `nacos_skill_sync_cycle_total{result="ok"}`) {
		t.Fatalf("targets fallback failure must not count as ok cycle: %s", text)
	}
	if !strings.Contains(buffer.String(), "targets fallback failed") {
		t.Fatalf("logs missing targets fallback failure: %s", buffer.String())
	}
}

func TestRunOnceAppliesControlConfigAndRebuildsProxy(t *testing.T) {
	cfg := testConfig()
	cfg.ProxyBaseURL = ""
	cfg.ProxyUsername = ""
	cfg.ProxyPassword = ""
	cfg.Apply = true
	cfg.Allowlist = []string{"*"}
	proxy := &fakeProxyClient{
		details:   map[string]SkillDetail{"team-b|alpha": onlineDetail("1.0.0")},
		downloads: map[string]ZipResult{"team-b|alpha": zipResultFor(t, "1.0.0")},
	}
	pageConfig := validRuntimeConfig()
	pageConfig.Namespace = "team-b"
	runtime := RuntimeResponse{
		ConfigVersion: 2,
		Config:        pageConfig,
		Targets:       []Target{testTarget("oaf-demo", SkillRef{Namespace: "team-b", Name: "alpha", Version: "1.0.0", Mode: modeApply})},
	}
	control := &fakeControlClient{runtime: &runtime}
	syncer, buffer, builder := newControlRoundSyncer(cfg, control, proxy)
	if _, err := syncer.RunOnce(context.Background()); err != nil {
		t.Fatalf("run once: %v", err)
	}
	if builder.builds != 1 {
		t.Fatalf("buildProxy calls = %d, want 1 on config apply", builder.builds)
	}
	if syncer.cfg.Namespace != "team-b" {
		t.Fatalf("cfg.Namespace = %q, want team-b", syncer.cfg.Namespace)
	}
	if syncer.configVersion != 2 {
		t.Fatalf("configVersion = %d, want 2", syncer.configVersion)
	}
	if !strings.Contains(buffer.String(), "action=config_applied") {
		t.Fatalf("logs missing config_applied: %s", buffer.String())
	}
	if !strings.Contains(buffer.String(), "gateReason=control") {
		t.Fatalf("logs missing control source: %s", buffer.String())
	}
	if !strings.Contains(syncer.metrics.Render(), "nacos_skill_sync_config_version 2") {
		t.Fatalf("metrics missing config version gauge: %s", syncer.metrics.Render())
	}
	if _, err := syncer.RunOnce(context.Background()); err != nil {
		t.Fatalf("second run once: %v", err)
	}
	if builder.builds != 1 {
		t.Fatalf("buildProxy calls = %d after unchanged fingerprint, want 1", builder.builds)
	}
}

func TestRunOnceNamespaceChangeFlowsIntoProxyAndCursor(t *testing.T) {
	cfg := testConfig()
	cfg.ProxyBaseURL = ""
	cfg.ProxyUsername = ""
	cfg.ProxyPassword = ""
	cfg.Namespace = "public"
	cfg.Apply = true
	cfg.Allowlist = []string{"*"}
	proxy := &fakeProxyClient{
		details:   map[string]SkillDetail{"team-b|alpha": onlineDetail("1.0.0")},
		downloads: map[string]ZipResult{"team-b|alpha": zipResultFor(t, "1.0.0")},
	}
	pageConfig := validRuntimeConfig()
	pageConfig.Namespace = "team-b"
	control := &fakeControlClient{runtime: &RuntimeResponse{
		ConfigVersion: 5,
		Config:        pageConfig,
		Targets:       []Target{testTarget("oaf-demo", SkillRef{Namespace: "", Name: "alpha", Version: "1.0.0", Mode: modeApply})},
	}}
	syncer, _, _ := newControlRoundSyncer(cfg, control, proxy)
	if _, err := syncer.RunOnce(context.Background()); err != nil {
		t.Fatalf("run once: %v", err)
	}
	if len(proxy.namespaces) == 0 || proxy.namespaces[0] != "team-b" {
		t.Fatalf("proxy namespaces = %v, want team-b first", proxy.namespaces)
	}
	rows := control.upsertedRows()
	if len(rows) != 1 || rows[0].Namespace != "team-b" {
		t.Fatalf("cursor rows = %+v, want team-b", rows)
	}
}

func TestRunOnceConfigInvalidAbortsRound(t *testing.T) {
	cfg := testConfig()
	cfg.ProxyBaseURL = ""
	cfg.ProxyUsername = ""
	cfg.ProxyPassword = ""
	cfg.Apply = true
	cfg.Allowlist = []string{"*"}
	broken := validRuntimeConfig()
	broken.ProxyTimeout = "10s"
	proxy := &fakeProxyClient{details: map[string]SkillDetail{"public|alpha": onlineDetail("1.0.0")}}
	control := &fakeControlClient{runtime: &RuntimeResponse{
		ConfigVersion: 1,
		Config:        broken,
		Targets:       []Target{testTarget("oaf-demo", SkillRef{Name: "alpha", Version: "1.0.0", Mode: modeApply})},
	}}
	syncer, buffer, builder := newControlRoundSyncer(cfg, control, proxy)
	if _, err := syncer.RunOnce(context.Background()); err == nil {
		t.Fatal("invalid control config must fail the round")
	}
	if proxy.detailCalls != 0 || proxy.downloadCalls != 0 {
		t.Fatalf("fail-closed round must not call proxy: detail=%d download=%d", proxy.detailCalls, proxy.downloadCalls)
	}
	if len(control.upsertCalls) != 0 {
		t.Fatalf("fail-closed round must not write cursors: %+v", control.upsertCalls)
	}
	if builder.builds != 0 {
		t.Fatalf("fail-closed round must not rebuild the proxy client: %d", builder.builds)
	}
	if !strings.Contains(buffer.String(), "action=config_invalid") {
		t.Fatalf("logs missing config_invalid: %s", buffer.String())
	}
	if !strings.Contains(syncer.metrics.Render(), `nacos_skill_sync_upstream_total{result="config"} 1`) {
		t.Fatalf("metrics missing config upstream result: %s", syncer.metrics.Render())
	}
}

func TestRunOnceRuntimeErrorAbortsRoundWithoutProxyCalls(t *testing.T) {
	cfg := testConfig()
	cfg.ProxyBaseURL = ""
	cfg.ProxyUsername = ""
	cfg.ProxyPassword = ""
	cfg.Apply = true
	cfg.Allowlist = []string{"*"}
	proxy := &fakeProxyClient{details: map[string]SkillDetail{"public|alpha": onlineDetail("1.0.0")}}
	control := &fakeControlClient{runtimeErr: &controlStatusError{Status: 500, Path: "GET " + runtimePath, Body: "boom"}}
	syncer, _, builder := newControlRoundSyncer(cfg, control, proxy)
	if _, err := syncer.RunOnce(context.Background()); err == nil {
		t.Fatal("runtime failure must fail the round")
	}
	if proxy.detailCalls != 0 || proxy.downloadCalls != 0 {
		t.Fatalf("runtime failure must not call proxy: detail=%d download=%d", proxy.detailCalls, proxy.downloadCalls)
	}
	if len(control.upsertCalls) != 0 {
		t.Fatalf("runtime failure must not write cursors: %+v", control.upsertCalls)
	}
	if builder.builds != 0 {
		t.Fatalf("runtime failure must not reuse or rebuild a proxy client: %d", builder.builds)
	}
	if !strings.Contains(syncer.metrics.Render(), `nacos_skill_sync_cycle_total{result="error"} 1`) {
		t.Fatalf("metrics missing error cycle: %s", syncer.metrics.Render())
	}
}

func TestRunOnceRuntime404FallsBackToEnv(t *testing.T) {
	cfg := testConfig()
	cfg.ProxyBaseURL = "http://env-proxy.internal:18080"
	cfg.ProxyUsername = "env-user"
	cfg.ProxyPassword = "env-pw"
	cfg.Namespace = "public"
	cfg.Apply = true
	cfg.Allowlist = []string{"*"}
	proxy := &fakeProxyClient{
		details:   map[string]SkillDetail{"public|alpha": onlineDetail("1.0.0")},
		downloads: map[string]ZipResult{"public|alpha": zipResultFor(t, "1.0.0")},
	}
	control := &fakeControlClient{
		runtimeErr: ErrRuntimeUnsupported,
		runtime:    &RuntimeResponse{Targets: []Target{testTarget("oaf-demo", SkillRef{Name: "alpha", Version: "1.0.0", Mode: modeApply})}},
	}
	syncer, _, _ := newControlRoundSyncer(cfg, control, proxy)
	report, err := syncer.RunOnce(context.Background())
	if err != nil {
		t.Fatalf("run once: %v", err)
	}
	if report.Pushed != 1 {
		t.Fatalf("report = %+v, want one pushed skill via env fallback", report)
	}
	if len(control.upsertedRows()) != 1 {
		t.Fatalf("cursor rows = %+v, want one row", control.upsertedRows())
	}
}

func TestRunOnceRuntime404WithoutEnvGoesIdle(t *testing.T) {
	cfg := testConfig()
	cfg.ProxyBaseURL = ""
	cfg.ProxyUsername = ""
	cfg.ProxyPassword = ""
	proxy := &fakeProxyClient{}
	control := &fakeControlClient{
		runtimeErr: ErrRuntimeUnsupported,
		runtime:    &RuntimeResponse{Targets: []Target{testTarget("oaf-demo", SkillRef{Name: "alpha", Version: "1.0.0", Mode: modeApply})}},
	}
	syncer, _, _ := newControlRoundSyncer(cfg, control, proxy)
	report, err := syncer.RunOnce(context.Background())
	if err != nil {
		t.Fatalf("run once err = %v, want nil idle round", err)
	}
	if report.Targets != 0 {
		t.Fatalf("report = %+v, want idle report", report)
	}
	if proxy.detailCalls != 0 || len(control.upsertCalls) != 0 {
		t.Fatalf("idle round must not touch proxy or cursors: detail=%d upserts=%+v", proxy.detailCalls, control.upsertCalls)
	}
	if !strings.Contains(syncer.metrics.Render(), `nacos_skill_sync_cycle_total{result="idle"} 1`) {
		t.Fatalf("metrics missing idle cycle: %s", syncer.metrics.Render())
	}
}

func TestRunOnceLogsNeverContainConfiguredPassword(t *testing.T) {
	cfg := testConfig()
	cfg.ProxyBaseURL = ""
	cfg.ProxyUsername = ""
	cfg.ProxyPassword = ""
	cfg.Apply = true
	cfg.Allowlist = []string{"*"}
	proxy := &fakeProxyClient{
		details:       map[string]SkillDetail{"public|alpha": onlineDetail("1.0.0")},
		detailErrors:  map[string]error{"public|alpha": &TransientError{Code: "403", Message: "login failed for page-secret-pw"}},
		downloadCalls: 0,
	}
	control := &fakeControlClient{runtime: &RuntimeResponse{
		ConfigVersion: 7,
		Config:        validRuntimeConfig(),
		Targets:       []Target{testTarget("oaf-demo", SkillRef{Name: "alpha", Version: "1.0.0", Mode: modeApply})},
	}}
	syncer, buffer, _ := newControlRoundSyncer(cfg, control, proxy)
	if _, err := syncer.RunOnce(context.Background()); err != nil {
		t.Fatalf("run once: %v", err)
	}
	if strings.Contains(buffer.String(), "page-secret-pw") {
		t.Fatalf("logs leaked configured password: %s", buffer.String())
	}
	if strings.Contains(syncer.metrics.Render(), "page-secret-pw") {
		t.Fatalf("metrics leaked configured password: %s", syncer.metrics.Render())
	}
}

func TestRunBetweenRoundsAppliesConfigChange(t *testing.T) {
	cfg := testConfig()
	cfg.ProxyBaseURL = ""
	cfg.ProxyUsername = ""
	cfg.ProxyPassword = ""
	cfg.Apply = true
	cfg.Allowlist = []string{"*"}
	proxy := &fakeProxyClient{
		details:   map[string]SkillDetail{"public|alpha": onlineDetail("1.0.0")},
		downloads: map[string]ZipResult{"public|alpha": zipResultFor(t, "1.0.0")},
	}
	first := validRuntimeConfig()
	second := validRuntimeConfig()
	second.Password = "rotated-page-pw"
	second.ProxyBaseURL = "http://proxy-2.internal:18080"
	control := &fakeControlClient{runtime: &RuntimeResponse{
		ConfigVersion: 1,
		Config:        first,
		Targets:       []Target{testTarget("oaf-demo", SkillRef{Name: "alpha", Version: "1.0.0", Mode: modeApply})},
	}}
	syncer, buffer, builder := newControlRoundSyncer(cfg, control, proxy)
	if _, err := syncer.RunOnce(context.Background()); err != nil {
		t.Fatalf("first run once: %v", err)
	}
	if builder.builds != 1 {
		t.Fatalf("buildProxy calls = %d, want 1 after first round", builder.builds)
	}
	control.runtime = &RuntimeResponse{
		ConfigVersion: 2,
		Config:        second,
		Targets:       []Target{testTarget("oaf-demo", SkillRef{Name: "alpha", Version: "1.0.0", Mode: modeApply})},
	}
	if _, err := syncer.RunOnce(context.Background()); err != nil {
		t.Fatalf("second run once: %v", err)
	}
	if builder.builds != 2 {
		t.Fatalf("buildProxy calls = %d, want 2 after config change", builder.builds)
	}
	if syncer.cfg.ProxyPassword != "rotated-page-pw" {
		t.Fatalf("effective password not updated: %q", syncer.cfg.ProxyPassword)
	}
	if syncer.configVersion != 2 {
		t.Fatalf("configVersion = %d, want 2", syncer.configVersion)
	}
	if strings.Contains(buffer.String(), "rotated-page-pw") {
		t.Fatalf("logs leaked rotated password: %s", buffer.String())
	}
}

func TestApplySettingsLogsNeverCarryPassword(t *testing.T) {
	cfg := testConfig()
	cfg.ProxyBaseURL = ""
	cfg.ProxyUsername = ""
	cfg.ProxyPassword = ""
	proxy := &fakeProxyClient{}
	syncer, buffer, _ := newControlRoundSyncer(cfg, &fakeControlClient{}, proxy)
	settings, err := settingsFromControl(validRuntimeConfig())
	if err != nil {
		t.Fatalf("settingsFromControl: %v", err)
	}
	syncer.applySettings(settings, 3)
	text := buffer.String()
	if !strings.Contains(text, "action=config_applied") {
		t.Fatalf("logs missing config_applied: %s", text)
	}
	if !strings.Contains(text, "revision=3") {
		t.Fatalf("logs missing revision: %s", text)
	}
	if strings.Contains(text, "page-secret-pw") || strings.Contains(text, "reader-ro") {
		t.Fatalf("logs leaked credentials: %s", text)
	}
	if errors.Is(err, context.Canceled) {
		t.Fatalf("unexpected context error: %v", err)
	}
}
