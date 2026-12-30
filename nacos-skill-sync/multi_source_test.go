package main

import (
	"context"
	"errors"
	"strconv"
	"strings"
	"testing"
	"time"
)

const (
	testSourceOneURL = "http://proxy-a.test:18080"
	testSourceTwoURL = "http://proxy-b.test:18080"
)

func runtimeSourceFixture(id uint64, baseURL, namespace string) RuntimeSource {
	return RuntimeSource{
		ID:           id,
		ProxyBaseURL: baseURL,
		Namespace:    namespace,
		Username:     "reader-" + strconv.FormatUint(id, 10),
		Password:     testProxySecret,
		ProxyTimeout: "30s",
	}
}

func multiSourceRuntime(version int64, targets []Target, sources ...RuntimeSource) *RuntimeResponse {
	return &RuntimeResponse{
		SchemaVersion: 3,
		GeneratedAt:   "2026-01-01T00:00:00Z",
		ConfigVersion: version,
		Sources:       sources,
		Targets:       targets,
	}
}

func multiSourceRuntimeV4(version int64, targets []Target, sources ...RuntimeSource) *RuntimeResponse {
	runtime := multiSourceRuntime(version, targets, sources...)
	runtime.SchemaVersion = 4
	return runtime
}

func runtimeSourceWithTargets(source RuntimeSource, targets ...Target) RuntimeSource {
	source.Targets = targets
	return source
}

func multiSourceConfig() Config {
	cfg := testConfig()
	cfg.Apply = true
	cfg.Allowlist = []string{"*"}
	cfg.RoundTimeout = 30 * time.Second
	return cfg
}

func sourcesSyncer(cfg Config) *Syncer {
	syncer := &Syncer{cfg: cfg, metrics: NewMetrics(), log: discardLogger()}
	syncer.envProxy, syncer.envProxyOK = settingsFromEnv(cfg)
	return syncer
}

func rowsBySource(control *fakeControlClient) map[uint64][]Cursor {
	rows := map[uint64][]Cursor{}
	for _, row := range control.upsertedRows() {
		rows[row.Source] = append(rows[row.Source], row)
	}
	return rows
}

func namedDetail(name, version string) SkillDetail {
	return SkillDetail{
		Name:     name,
		Enable:   true,
		Labels:   map[string]string{latestLabelName: version},
		Versions: []VersionInfo{{Version: version, Status: versionStatusOnline}},
	}
}

func TestResolveSourcesKeepsRuntimeOrderOverConfigAndEnv(t *testing.T) {
	cfg := testConfig()
	cfg.ProxyBaseURL = testSourceOneURL
	cfg.ProxyUsername = "env-user"
	cfg.Namespace = "public"
	syncer := sourcesSyncer(cfg)
	if !syncer.envProxyOK {
		t.Fatal("test config must produce an env fallback source")
	}
	runtime := RuntimeResponse{
		SchemaVersion: 3,
		Config: &RuntimeConfig{
			ProxyBaseURL: testSourceOneURL, Namespace: "public", Username: "mirror-user",
			Password: testProxySecret, ProxyTimeout: "30s",
		},
		Sources: []RuntimeSource{
			runtimeSourceFixture(2, testSourceTwoURL, "internal"),
			runtimeSourceFixture(1, testSourceOneURL, "public"),
		},
	}
	sources, problems := syncer.resolveSources(runtime)
	if len(problems) != 0 {
		t.Fatalf("problems = %+v, want none", problems)
	}
	if len(sources) != 2 {
		t.Fatalf("sources = %+v, want 2", sources)
	}
	if sources[0].ID != 2 || sources[0].Settings.Namespace != "internal" {
		t.Fatalf("sources[0] = %+v, want the first declared source", sources[0])
	}
	if sources[1].ID != 1 || sources[1].Settings.Namespace != "public" {
		t.Fatalf("sources[1] = %+v, want the second declared source", sources[1])
	}
	if sources[0].Fingerprint != sources[0].Settings.fingerprint() {
		t.Fatalf("fingerprint = %q, want the settings fingerprint", sources[0].Fingerprint)
	}
	if sources[0].Settings.BaseURL != testSourceTwoURL || sources[0].Settings.Username != "reader-2" {
		t.Fatalf("sources[0] settings = %+v, want the runtime source credentials", sources[0].Settings)
	}
}

func TestResolveSourcesSkipsInvalidSourceAndReportsProblem(t *testing.T) {
	syncer := sourcesSyncer(testConfig())
	runtime := RuntimeResponse{
		SchemaVersion: 3,
		Sources: []RuntimeSource{
			runtimeSourceFixture(1, testSourceOneURL, "public"),
			{ID: 2, ProxyBaseURL: "ftp://proxy-b.test:18080", Namespace: "internal", Username: "reader-2", Password: testProxySecret, ProxyTimeout: "30s"},
		},
	}
	sources, problems := syncer.resolveSources(runtime)
	if len(sources) != 1 || sources[0].ID != 1 {
		t.Fatalf("sources = %+v, want only source 1", sources)
	}
	if len(problems) != 1 {
		t.Fatalf("problems = %+v, want one", problems)
	}
	if problems[0].ID != 2 || problems[0].Reason != sourceReasonConfigInvalid {
		t.Fatalf("problem = %+v, want source 2 config_invalid", problems[0])
	}
	if problems[0].Err == nil || !strings.Contains(problems[0].Err.Error(), "scheme") {
		t.Fatalf("problem err = %v, want the scheme validation error", problems[0].Err)
	}
}

func TestResolveSourcesRejectsMissingSourceID(t *testing.T) {
	syncer := sourcesSyncer(testConfig())
	runtime := RuntimeResponse{
		SchemaVersion: 3,
		Sources: []RuntimeSource{
			{ID: 0, ProxyBaseURL: testSourceOneURL, Namespace: "public", Username: "reader", Password: testProxySecret, ProxyTimeout: "30s"},
		},
	}
	sources, problems := syncer.resolveSources(runtime)
	if len(sources) != 0 {
		t.Fatalf("sources = %+v, want none", sources)
	}
	if len(problems) != 1 || problems[0].ID != 1 || problems[0].Reason != sourceReasonConfigInvalid {
		t.Fatalf("problems = %+v, want one invalid source", problems)
	}
	if problems[0].Err == nil || !strings.Contains(problems[0].Err.Error(), "source id is required") {
		t.Fatalf("problem err = %v, want source id validation", problems[0].Err)
	}
}

func TestResolveSourcesSingleSourceFromLegacyConfig(t *testing.T) {
	syncer := sourcesSyncer(testConfig())
	runtime := RuntimeResponse{
		SchemaVersion: 2,
		Config: &RuntimeConfig{
			ProxyBaseURL: testSourceOneURL, Namespace: "team-b", Username: "reader-ro",
			Password: testProxySecret, ProxyTimeout: "45s",
		},
	}
	sources, problems := syncer.resolveSources(runtime)
	if len(problems) != 0 {
		t.Fatalf("problems = %+v, want none", problems)
	}
	if len(sources) != 1 || sources[0].ID != singleSourceID {
		t.Fatalf("sources = %+v, want single source id 1", sources)
	}
	if sources[0].Settings.Namespace != "team-b" || sources[0].Settings.Username != "reader-ro" {
		t.Fatalf("settings = %+v, want the legacy config values", sources[0].Settings)
	}
}

func TestResolveSourcesSingleSourceFromEnvFallback(t *testing.T) {
	cfg := testConfig()
	cfg.ProxyBaseURL = testSourceOneURL
	cfg.ProxyUsername = "env-user"
	cfg.Namespace = "public"
	syncer := sourcesSyncer(cfg)
	sources, problems := syncer.resolveSources(RuntimeResponse{SchemaVersion: 2})
	if len(problems) != 0 {
		t.Fatalf("problems = %+v, want none", problems)
	}
	if len(sources) != 1 || sources[0].ID != singleSourceID {
		t.Fatalf("sources = %+v, want single source id 1", sources)
	}
	if sources[0].Settings.Username != "env-user" || sources[0].Settings.BaseURL != testSourceOneURL {
		t.Fatalf("settings = %+v, want the env fallback values", sources[0].Settings)
	}
}

func TestResolveSourcesEmptyRuntimeGoesIdle(t *testing.T) {
	syncer := sourcesSyncer(testConfig())
	sources, problems := syncer.resolveSources(RuntimeResponse{SchemaVersion: 2})
	if len(sources) != 0 || len(problems) != 0 {
		t.Fatalf("sources = %+v problems = %+v, want an idle round", sources, problems)
	}
}

func TestResolveSourcesInvalidLegacyConfigIsReported(t *testing.T) {
	syncer := sourcesSyncer(testConfig())
	runtime := RuntimeResponse{
		SchemaVersion: 2,
		Config:        &RuntimeConfig{ProxyBaseURL: testSourceOneURL, Namespace: "public", Username: "reader-ro", Password: "", ProxyTimeout: "30s"},
	}
	sources, problems := syncer.resolveSources(runtime)
	if len(sources) != 0 {
		t.Fatalf("sources = %+v, want none", sources)
	}
	if len(problems) != 1 || problems[0].ID != singleSourceID || problems[0].Reason != sourceReasonConfigInvalid {
		t.Fatalf("problems = %+v, want one config_invalid problem", problems)
	}
}

func TestMultiSourceRoundSyncsEverySource(t *testing.T) {
	proxy := &fakeProxyClient{
		lists: map[string][]SkillDetail{
			"public":   {listItem("alpha", "1.0.0")},
			"internal": {listItem("gamma", "1.0.0")},
		},
		details: map[string]SkillDetail{
			"public|alpha":   onlineDetail("1.0.0"),
			"internal|gamma": namedDetail("gamma", "1.0.0"),
		},
		downloads: map[string]ZipResult{
			"public|alpha":   zipResultFor(t, "1.0.0"),
			"internal|gamma": zipResultFor(t, "1.0.0"),
		},
	}
	control := &fakeControlClient{runtime: multiSourceRuntime(4,
		[]Target{testTarget("oaf-demo")},
		runtimeSourceFixture(1, testSourceOneURL, "public"),
		runtimeSourceFixture(2, testSourceTwoURL, "internal"),
	)}
	writer := &fakeBatchWriter{}
	syncer, buffer := newRoundSyncer(multiSourceConfig(), proxy, control, writer)
	report, err := syncer.RunOnce(context.Background())
	if err != nil {
		t.Fatalf("run once: %v", err)
	}
	if report.Sources != 2 || report.SourcesInvalid != 0 {
		t.Fatalf("report = %+v, want two valid sources", report)
	}
	if report.Discovered != 2 || report.Pushed != 2 || report.Batches != 2 {
		t.Fatalf("report = %+v, want two skills pushed in two batches", report)
	}
	if proxy.listCalls != 2 || proxy.downloadCalls != 2 {
		t.Fatalf("proxy calls list=%d download=%d, want one round per source", proxy.listCalls, proxy.downloadCalls)
	}
	if len(control.upsertCalls) != 2 {
		t.Fatalf("upsert calls = %d, want one batch per source", len(control.upsertCalls))
	}
	rows := rowsBySource(control)
	if len(rows[1]) != 1 || rows[1][0].Namespace != "public" || rows[1][0].SkillName != "alpha" || rows[1][0].State != stateApplied {
		t.Fatalf("source 1 rows = %+v, want applied alpha in public", rows[1])
	}
	if len(rows[2]) != 1 || rows[2][0].Namespace != "internal" || rows[2][0].SkillName != "gamma" || rows[2][0].State != stateApplied {
		t.Fatalf("source 2 rows = %+v, want applied gamma in internal", rows[2])
	}
	text := syncer.metrics.Render()
	expected := []string{
		"nacos_skill_sync_sources 2",
		`nacos_skill_sync_source_rounds_total{result="ok"} 2`,
		`nacos_skill_sync_cycle_total{result="ok"} 1`,
		`nacos_skill_sync_skill_total{action="pushed"} 2`,
	}
	for _, sample := range expected {
		if !strings.Contains(text, sample) {
			t.Fatalf("metrics missing %q:\n%s", sample, text)
		}
	}
	logText := buffer.String()
	for _, want := range []string{"action=config_applied", "source=1", "source=2", "action=skills_discovered"} {
		if !strings.Contains(logText, want) {
			t.Fatalf("logs missing %q: %s", want, logText)
		}
	}
	if strings.Contains(logText, testProxySecret) {
		t.Fatalf("logs leaked a source password: %s", logText)
	}
}

func TestMultiSourceSecondSourceInvalidKeepsPartialCycle(t *testing.T) {
	proxy := &fakeProxyClient{
		lists:     map[string][]SkillDetail{"public": {listItem("alpha", "1.0.0")}},
		details:   map[string]SkillDetail{"public|alpha": onlineDetail("1.0.0")},
		downloads: map[string]ZipResult{"public|alpha": zipResultFor(t, "1.0.0")},
	}
	control := &fakeControlClient{runtime: multiSourceRuntime(4,
		[]Target{testTarget("oaf-demo")},
		runtimeSourceFixture(1, testSourceOneURL, "public"),
		RuntimeSource{ID: 2, ProxyBaseURL: testSourceTwoURL, Namespace: "internal", Username: "reader-2", Password: "", ProxyTimeout: "30s"},
	)}
	writer := &fakeBatchWriter{}
	syncer, buffer := newRoundSyncer(multiSourceConfig(), proxy, control, writer)
	report, err := syncer.RunOnce(context.Background())
	if err != nil {
		t.Fatalf("partial round must not fail: %v", err)
	}
	if report.Sources != 1 || report.SourcesInvalid != 1 || report.Pushed != 1 {
		t.Fatalf("report = %+v, want one valid source and one invalid", report)
	}
	if rows := rowsBySource(control); len(rows[2]) != 0 {
		t.Fatalf("invalid source must not write cursors: %+v", rows[2])
	}
	text := syncer.metrics.Render()
	expected := []string{
		`nacos_skill_sync_cycle_total{result="partial"} 1`,
		`nacos_skill_sync_source_invalid_total{reason="config_invalid"} 1`,
		"nacos_skill_sync_sources 1",
		`nacos_skill_sync_source_rounds_total{result="ok"} 1`,
	}
	for _, sample := range expected {
		if !strings.Contains(text, sample) {
			t.Fatalf("metrics missing %q:\n%s", sample, text)
		}
	}
	if strings.Contains(text, `nacos_skill_sync_cycle_total{result="error"}`) {
		t.Fatalf("remaining source must not fail the cycle:\n%s", text)
	}
	if !hasMetricSample(text, "nacos_skill_sync_last_success_timestamp_seconds") {
		t.Fatalf("partial cycle must refresh last success:\n%s", text)
	}
	logText := buffer.String()
	if !strings.Contains(logText, "action=source_invalid") || !strings.Contains(logText, "source=2") || !strings.Contains(logText, "gateReason=config_invalid") {
		t.Fatalf("logs missing source_invalid detail: %s", logText)
	}
}

func TestMultiSourceAllSourcesInvalidFailsClosedWithoutEnvFallback(t *testing.T) {
	cfg := multiSourceConfig()
	cfg.ProxyBaseURL = testSourceOneURL
	cfg.ProxyUsername = "env-user"
	proxy := &fakeProxyClient{
		lists: map[string][]SkillDetail{"public": {listItem("alpha", "1.0.0")}},
	}
	control := &fakeControlClient{runtime: multiSourceRuntime(4,
		[]Target{testTarget("oaf-demo")},
		RuntimeSource{ID: 1, ProxyBaseURL: testSourceOneURL, Namespace: "public", Username: "reader-1", Password: "", ProxyTimeout: "30s"},
		RuntimeSource{ID: 2, ProxyBaseURL: "not-a-url", Namespace: "internal", Username: "reader-2", Password: testProxySecret, ProxyTimeout: "30s"},
	)}
	writer := &fakeBatchWriter{}
	syncer, buffer := newRoundSyncer(cfg, proxy, control, writer)
	report, err := syncer.RunOnce(context.Background())
	if err == nil {
		t.Fatal("all sources invalid must fail the round")
	}
	if report.Sources != 0 || report.SourcesInvalid != 2 {
		t.Fatalf("report = %+v, want two invalid sources", report)
	}
	if proxy.listCalls != 0 || proxy.detailCalls != 0 || proxy.downloadCalls != 0 {
		t.Fatalf("proxy must not be called: list=%d detail=%d download=%d", proxy.listCalls, proxy.detailCalls, proxy.downloadCalls)
	}
	if len(control.upsertCalls) != 0 || len(writer.batches) != 0 || len(writer.deletes) != 0 {
		t.Fatalf("fail-closed round must have zero side effects: upserts=%+v batches=%+v deletes=%+v", control.upsertCalls, writer.batches, writer.deletes)
	}
	if control.targetCalls != 1 {
		t.Fatalf("runtime calls = %d, want 1", control.targetCalls)
	}
	text := syncer.metrics.Render()
	expected := []string{
		`nacos_skill_sync_cycle_total{result="error"} 1`,
		`nacos_skill_sync_source_invalid_total{reason="config_invalid"} 2`,
		`nacos_skill_sync_upstream_total{result="config"} 1`,
		"nacos_skill_sync_sources 0",
	}
	for _, sample := range expected {
		if !strings.Contains(text, sample) {
			t.Fatalf("metrics missing %q:\n%s", sample, text)
		}
	}
	logText := buffer.String()
	if !strings.Contains(logText, "action=source_invalid") || !strings.Contains(logText, "action=config_invalid") {
		t.Fatalf("logs missing fail-closed detail: %s", logText)
	}
	if strings.Contains(logText, testProxySecret) {
		t.Fatalf("logs leaked a source password: %s", logText)
	}
}

func TestMultiSourceLegacyRuntimeUsesSingleSourceOne(t *testing.T) {
	proxy := &fakeProxyClient{
		lists:     map[string][]SkillDetail{"public": {listItem("alpha", "1.0.0")}},
		details:   map[string]SkillDetail{"public|alpha": onlineDetail("1.0.0")},
		downloads: map[string]ZipResult{"public|alpha": zipResultFor(t, "1.0.0")},
	}
	control := &fakeControlClient{runtime: &RuntimeResponse{
		SchemaVersion: 2,
		ConfigVersion: 3,
		Config: &RuntimeConfig{
			ProxyBaseURL: testSourceOneURL, Namespace: "public", Username: "reader-ro",
			Password: testProxySecret, ProxyTimeout: "30s",
		},
		Targets: []Target{testTarget("oaf-demo")},
	}}
	writer := &fakeBatchWriter{}
	syncer, _ := newRoundSyncer(multiSourceConfig(), proxy, control, writer)
	report, err := syncer.RunOnce(context.Background())
	if err != nil {
		t.Fatalf("run once: %v", err)
	}
	if report.Sources != 1 || report.Pushed != 1 {
		t.Fatalf("report = %+v, want one legacy source pushed", report)
	}
	rows := control.upsertedRows()
	if len(rows) != 1 || rows[0].Source != singleSourceID {
		t.Fatalf("rows = %+v, want a single cursor row owned by source 1", rows)
	}
	text := syncer.metrics.Render()
	if !strings.Contains(text, "nacos_skill_sync_sources 1") {
		t.Fatalf("metrics missing single source gauge:\n%s", text)
	}
	if hasMetricSample(text, "nacos_skill_sync_conflict_total") {
		t.Fatalf("single source mode must never report conflicts:\n%s", text)
	}
}

func TestMultiSourceNormalizesCursorSourceZeroToOne(t *testing.T) {
	proxy := &fakeProxyClient{
		lists: map[string][]SkillDetail{"public": {listItem("alpha", "1.0.0")}},
	}
	control := &fakeControlClient{
		runtime: multiSourceRuntime(4,
			[]Target{testTarget("oaf-demo")},
			runtimeSourceFixture(1, testSourceOneURL, "public"),
		),
		cursors: []Cursor{{Namespace: "public", SkillName: "alpha", Target: "oaf-demo", State: stateApplied, ResolvedVersion: "1.0.0", AppliedVersion: "1.0.0", AppliedName: "alpha"}},
	}
	writer := &fakeBatchWriter{}
	syncer, _ := newRoundSyncer(multiSourceConfig(), proxy, control, writer)
	report, err := syncer.RunOnce(context.Background())
	if err != nil {
		t.Fatalf("run once: %v", err)
	}
	if report.Hits != 1 || report.Pushed != 0 {
		t.Fatalf("report = %+v, want one hit without a re-push", report)
	}
	if proxy.detailCalls != 0 {
		t.Fatalf("fast path must not call Detail, calls = %d", proxy.detailCalls)
	}
	if len(control.upsertCalls) != 0 {
		t.Fatalf("hit must not write cursors, got %+v", control.upsertCalls)
	}
}

func TestMultiSourceConflictBlocksLowerPrioritySource(t *testing.T) {
	proxy := &fakeProxyClient{
		lists: map[string][]SkillDetail{
			"public":   {listItem("shared", "1.0.0")},
			"internal": {listItem("shared", "1.0.0")},
		},
		details: map[string]SkillDetail{
			"public|shared":   namedDetail("shared", "1.0.0"),
			"internal|shared": namedDetail("shared", "1.0.0"),
		},
		downloads: map[string]ZipResult{
			"public|shared":   zipResultFor(t, "1.0.0"),
			"internal|shared": zipResultFor(t, "1.0.0"),
		},
	}
	control := &fakeControlClient{runtime: multiSourceRuntime(4,
		[]Target{testTarget("oaf-demo")},
		runtimeSourceFixture(1, testSourceOneURL, "public"),
		runtimeSourceFixture(2, testSourceTwoURL, "internal"),
	)}
	writer := &fakeBatchWriter{}
	syncer, buffer := newRoundSyncer(multiSourceConfig(), proxy, control, writer)
	report, err := syncer.RunOnce(context.Background())
	if err != nil {
		t.Fatalf("run once: %v", err)
	}
	if report.Pushed != 1 || report.BlockedConflict != 1 || report.Blocked != 1 {
		t.Fatalf("report = %+v, want one pushed and one blocked conflict", report)
	}
	if proxy.detailCalls != 1 || proxy.downloadCalls != 1 {
		t.Fatalf("conflict must skip detail/download: detail=%d download=%d", proxy.detailCalls, proxy.downloadCalls)
	}
	if len(proxy.downloadKeys) != 1 || proxy.downloadKeys[0] != "public|shared" {
		t.Fatalf("download keys = %+v, want only the winning source", proxy.downloadKeys)
	}
	if len(writer.batches) != 1 || len(writer.batches[0]) != 1 || writer.batches[0][0].Name != "shared" {
		t.Fatalf("batches = %+v, want one batch holding the winning source skill", writer.batches)
	}
	rows := rowsBySource(control)
	if len(rows[1]) != 1 || rows[1][0].State != stateApplied || rows[1][0].Namespace != "public" {
		t.Fatalf("source 1 rows = %+v, want applied shared", rows[1])
	}
	if len(rows[2]) != 1 {
		t.Fatalf("source 2 rows = %+v, want one conflict cursor", rows[2])
	}
	conflict := rows[2][0]
	if conflict.State != stateBlockedConflict || conflict.Namespace != "internal" || conflict.SkillName != "shared" {
		t.Fatalf("conflict row = %+v, want blocked_conflict in internal", conflict)
	}
	if !strings.Contains(conflict.LastError, "name_conflict: owned by source 1") {
		t.Fatalf("conflict lastError = %q, want the owner reference", conflict.LastError)
	}
	text := syncer.metrics.Render()
	expected := []string{
		"nacos_skill_sync_conflict_total 1",
		`nacos_skill_sync_upstream_total{result="name_conflict"} 1`,
		`nacos_skill_sync_skill_total{action="blocked"} 1`,
	}
	for _, sample := range expected {
		if !strings.Contains(text, sample) {
			t.Fatalf("metrics missing %q:\n%s", sample, text)
		}
	}
	if !strings.Contains(buffer.String(), "gateReason=name_conflict") {
		t.Fatalf("logs missing conflict gate reason: %s", buffer.String())
	}
}

func TestMultiSourceConflictStaysStableWithoutRewriting(t *testing.T) {
	proxy := &fakeProxyClient{
		lists: map[string][]SkillDetail{
			"public":   {listItem("shared", "1.0.0")},
			"internal": {listItem("shared", "1.0.0")},
		},
		details: map[string]SkillDetail{
			"public|shared":   namedDetail("shared", "1.0.0"),
			"internal|shared": namedDetail("shared", "1.0.0"),
		},
		downloads: map[string]ZipResult{
			"public|shared":   zipResultFor(t, "1.0.0"),
			"internal|shared": zipResultFor(t, "1.0.0"),
		},
	}
	control := &fakeControlClient{
		runtime: multiSourceRuntime(4,
			[]Target{testTarget("oaf-demo")},
			runtimeSourceFixture(1, testSourceOneURL, "public"),
			runtimeSourceFixture(2, testSourceTwoURL, "internal"),
		),
		cursors: []Cursor{
			{Source: 1, Namespace: "public", SkillName: "shared", Target: "oaf-demo", State: stateApplied, ResolvedVersion: "1.0.0", AppliedVersion: "1.0.0", AppliedName: "shared"},
			{Source: 2, Namespace: "internal", SkillName: "shared", Target: "oaf-demo", State: stateBlockedConflict, LastError: "name_conflict: owned by source 1"},
		},
	}
	writer := &fakeBatchWriter{}
	syncer, _ := newRoundSyncer(multiSourceConfig(), proxy, control, writer)
	report, err := syncer.RunOnce(context.Background())
	if err != nil {
		t.Fatalf("run once: %v", err)
	}
	if report.Hits != 1 || report.Pushed != 0 || report.BlockedConflict != 1 {
		t.Fatalf("report = %+v, want a steady state round", report)
	}
	if len(control.upsertCalls) != 0 {
		t.Fatalf("steady conflict must not rewrite cursors, got %+v", control.upsertedRows())
	}
	if proxy.detailCalls != 0 || proxy.downloadCalls != 0 {
		t.Fatalf("steady conflict must not touch upstream: detail=%d download=%d", proxy.detailCalls, proxy.downloadCalls)
	}
}

func TestMultiSourceConflictHealsAfterOwnerRemovesSkill(t *testing.T) {
	proxy := &fakeProxyClient{
		lists: map[string][]SkillDetail{
			"public":   {},
			"internal": {listItem("shared", "1.0.0")},
		},
		details:   map[string]SkillDetail{"internal|shared": namedDetail("shared", "1.0.0")},
		downloads: map[string]ZipResult{"internal|shared": zipResultFor(t, "1.0.0")},
	}
	control := &fakeControlClient{
		runtime: multiSourceRuntime(4,
			[]Target{testTarget("oaf-demo")},
			runtimeSourceFixture(1, testSourceOneURL, "public"),
			runtimeSourceFixture(2, testSourceTwoURL, "internal"),
		),
		cursors: []Cursor{
			{Source: 1, Namespace: "public", SkillName: "shared", Target: "oaf-demo", State: stateApplied, ResolvedVersion: "1.0.0", AppliedVersion: "1.0.0", AppliedName: "shared"},
			{Source: 2, Namespace: "internal", SkillName: "shared", Target: "oaf-demo", State: stateBlockedConflict, LastError: "name_conflict: owned by source 1"},
		},
	}
	writer := &fakeBatchWriter{}
	cfg := multiSourceConfig()
	cfg.Evict = true
	syncer, _ := newRoundSyncer(cfg, proxy, control, writer)
	report, err := syncer.RunOnce(context.Background())
	if err != nil {
		t.Fatalf("run once: %v", err)
	}
	if report.Pushed != 1 || report.BlockedConflict != 0 {
		t.Fatalf("report = %+v, want the lower priority source taking over", report)
	}
	if len(proxy.downloadKeys) != 1 || proxy.downloadKeys[0] != "internal|shared" {
		t.Fatalf("download keys = %+v, want the healed source to download", proxy.downloadKeys)
	}
	rows := rowsBySource(control)
	if len(rows[1]) != 1 || rows[1][0].State != stateEvicted {
		t.Fatalf("source 1 rows = %+v, want the vanished skill evicted", rows[1])
	}
	if len(rows[2]) != 1 || rows[2][0].State != stateApplied || rows[2][0].AppliedName != "shared" {
		t.Fatalf("source 2 rows = %+v, want the conflict healed to applied", rows[2])
	}
}

func TestMultiSourceReorderSwitchesOwner(t *testing.T) {
	proxy := &fakeProxyClient{
		lists: map[string][]SkillDetail{
			"public":   {listItem("shared", "1.0.0")},
			"internal": {listItem("shared", "1.0.0")},
		},
		details: map[string]SkillDetail{
			"public|shared":   namedDetail("shared", "1.0.0"),
			"internal|shared": namedDetail("shared", "1.0.0"),
		},
		downloads: map[string]ZipResult{
			"public|shared":   zipResultFor(t, "1.0.0"),
			"internal|shared": zipResultFor(t, "1.0.0"),
		},
	}
	control := &fakeControlClient{
		runtime: multiSourceRuntime(5,
			[]Target{testTarget("oaf-demo")},
			runtimeSourceFixture(2, testSourceTwoURL, "internal"),
			runtimeSourceFixture(1, testSourceOneURL, "public"),
		),
		cursors: []Cursor{
			{Source: 1, Namespace: "public", SkillName: "shared", Target: "oaf-demo", State: stateApplied, ResolvedVersion: "1.0.0", AppliedVersion: "1.0.0", AppliedName: "shared"},
			{Source: 2, Namespace: "internal", SkillName: "shared", Target: "oaf-demo", State: stateBlockedConflict, LastError: "name_conflict: owned by source 1"},
		},
	}
	writer := &fakeBatchWriter{}
	syncer, _ := newRoundSyncer(multiSourceConfig(), proxy, control, writer)
	report, err := syncer.RunOnce(context.Background())
	if err != nil {
		t.Fatalf("run once: %v", err)
	}
	if report.Pushed != 1 || report.BlockedConflict != 1 {
		t.Fatalf("report = %+v, want the reordered source taking over", report)
	}
	if len(proxy.downloadKeys) != 1 || proxy.downloadKeys[0] != "internal|shared" {
		t.Fatalf("download keys = %+v, want the promoted source to download", proxy.downloadKeys)
	}
	rows := rowsBySource(control)
	if len(rows[2]) != 1 || rows[2][0].State != stateApplied {
		t.Fatalf("source 2 rows = %+v, want applied after promotion", rows[2])
	}
	if len(rows[1]) != 1 || rows[1][0].State != stateBlockedConflict || !strings.Contains(rows[1][0].LastError, "owned by source 2") {
		t.Fatalf("source 1 rows = %+v, want blocked_conflict owned by source 2", rows[1])
	}
}

func TestMultiSourceRemovedSourceCursorsStayUntouched(t *testing.T) {
	proxy := &fakeProxyClient{lists: map[string][]SkillDetail{"public": {}}}
	control := &fakeControlClient{
		runtime: multiSourceRuntime(6,
			[]Target{testTarget("oaf-demo")},
			runtimeSourceFixture(1, testSourceOneURL, "public"),
		),
		cursors: []Cursor{
			{Source: 2, Namespace: "internal", SkillName: "alpha", Target: "oaf-demo", State: stateApplied, ResolvedVersion: "1.0.0", AppliedVersion: "1.0.0", AppliedName: "alpha-src2"},
		},
	}
	writer := &fakeBatchWriter{}
	cfg := multiSourceConfig()
	cfg.Evict = true
	syncer, _ := newRoundSyncer(cfg, proxy, control, writer)
	report, err := syncer.RunOnce(context.Background())
	if err != nil {
		t.Fatalf("run once: %v", err)
	}
	if report.UpstreamGone != 0 || report.Pushed != 0 {
		t.Fatalf("report = %+v, removed source cursors must stay inert", report)
	}
	if len(writer.deletes) != 0 || len(control.upsertCalls) != 0 {
		t.Fatalf("removed source cursors must not delete or rewrite: deletes=%+v upserts=%+v", writer.deletes, control.upsertCalls)
	}
}

func TestMultiSourceEvictIsolatesOtherSourceCursors(t *testing.T) {
	proxy := &fakeProxyClient{
		lists: map[string][]SkillDetail{
			"public":   {},
			"internal": {listItem("alpha", "1.0.0")},
		},
	}
	control := &fakeControlClient{
		runtime: multiSourceRuntime(5,
			[]Target{testTarget("oaf-demo")},
			runtimeSourceFixture(1, testSourceOneURL, "public"),
			runtimeSourceFixture(2, testSourceTwoURL, "internal"),
		),
		cursors: []Cursor{
			{Source: 1, Namespace: "public", SkillName: "alpha", Target: "oaf-demo", State: stateApplied, ResolvedVersion: "1.0.0", AppliedVersion: "1.0.0", AppliedName: "alpha-platform"},
			{Source: 2, Namespace: "internal", SkillName: "alpha", Target: "oaf-demo", State: stateApplied, ResolvedVersion: "1.0.0", AppliedVersion: "1.0.0", AppliedName: "alpha-src2"},
		},
	}
	writer := &fakeBatchWriter{}
	cfg := multiSourceConfig()
	cfg.Evict = true
	syncer, _ := newRoundSyncer(cfg, proxy, control, writer)
	report, err := syncer.RunOnce(context.Background())
	if err != nil {
		t.Fatalf("run once: %v", err)
	}
	if report.UpstreamGone != 1 || report.Hits != 1 {
		t.Fatalf("report = %+v, want only the vanished source candidate evicted", report)
	}
	if len(writer.deletes) != 1 || writer.deletes[0] != "alpha-platform" {
		t.Fatalf("deletes = %+v, want only the vanished source skill", writer.deletes)
	}
	rows := rowsBySource(control)
	if len(rows[1]) != 1 || rows[1][0].State != stateEvicted {
		t.Fatalf("source 1 rows = %+v, want evicted", rows[1])
	}
	if len(rows[2]) != 0 {
		t.Fatalf("source 2 rows = %+v, the other source cursor must stay untouched", rows[2])
	}
}

func TestMultiSourceSourceAbortKeepsOtherSourceProgress(t *testing.T) {
	proxy := &fakeProxyClient{
		lists:     map[string][]SkillDetail{"public": {listItem("alpha", "1.0.0")}},
		details:   map[string]SkillDetail{"public|alpha": onlineDetail("1.0.0")},
		downloads: map[string]ZipResult{"public|alpha": zipResultFor(t, "1.0.0")},
		listErrors: map[string]error{
			"internal": ErrProxyAuth,
		},
	}
	control := &fakeControlClient{runtime: multiSourceRuntime(4,
		[]Target{testTarget("oaf-demo")},
		runtimeSourceFixture(1, testSourceOneURL, "public"),
		runtimeSourceFixture(2, testSourceTwoURL, "internal"),
	)}
	writer := &fakeBatchWriter{}
	syncer, buffer := newRoundSyncer(multiSourceConfig(), proxy, control, writer)
	report, err := syncer.RunOnce(context.Background())
	if err != nil {
		t.Fatalf("a single aborted source must not fail the cycle: %v", err)
	}
	if report.Pushed != 1 || report.Sources != 2 {
		t.Fatalf("report = %+v, want the healthy source to finish", report)
	}
	if len(control.upsertCalls) != 1 {
		t.Fatalf("upsert calls = %d, want only the healthy source flushed", len(control.upsertCalls))
	}
	if rows := rowsBySource(control); len(rows[2]) != 0 {
		t.Fatalf("aborted source must not write cursors: %+v", rows[2])
	}
	text := syncer.metrics.Render()
	expected := []string{
		`nacos_skill_sync_cycle_total{result="partial"} 1`,
		`nacos_skill_sync_source_rounds_total{result="list_failed"} 1`,
		`nacos_skill_sync_source_rounds_total{result="ok"} 1`,
		`nacos_skill_sync_upstream_total{result="auth"} 1`,
	}
	for _, sample := range expected {
		if !strings.Contains(text, sample) {
			t.Fatalf("metrics missing %q:\n%s", sample, text)
		}
	}
	if !strings.Contains(buffer.String(), "action=list_failed") || !strings.Contains(buffer.String(), "source=2") {
		t.Fatalf("logs missing the aborted source detail: %s", buffer.String())
	}
}

func TestClaimTableFirstSourceWinsPerTarget(t *testing.T) {
	targetA := testTarget("oaf-a")
	targetB := testTarget("oaf-b")
	claims := newClaimTable()
	claims.claim(1, []SkillDetail{listItem("alpha", "1.0.0"), {Name: "beta", Enable: false, OnlineCnt: 1}, {Name: "omega", Enable: true}}, []Target{targetA})
	claims.claim(2, []SkillDetail{listItem("alpha", "1.0.0"), listItem("gamma", "1.0.0")}, []Target{targetA, targetB})
	if got := claims.owner("alpha", targetA.Service); got != 1 {
		t.Fatalf("alpha owner on target A = %d, want the first claiming source", got)
	}
	if got := claims.owner("alpha", targetB.Service); got != 2 {
		t.Fatalf("alpha owner on target B = %d, want the only source covering target B", got)
	}
	if got := claims.owner("beta", targetA.Service); got != 0 {
		t.Fatalf("beta owner = %d, want 0 for a disabled skill", got)
	}
	if got := claims.owner("omega", targetA.Service); got != 0 {
		t.Fatalf("omega owner = %d, want 0 for a skill without online versions", got)
	}
	if got := claims.owner("gamma", targetA.Service); got != 2 {
		t.Fatalf("gamma owner = %d, want the only claiming source", got)
	}
	if got := claims.owner("delta", targetA.Service); got != 0 {
		t.Fatalf("unclaimed skill owner = %d, want 0", got)
	}
	if got := claims.owner("alpha", "oaf-c"); got != 0 {
		t.Fatalf("owner on an uncovered target = %d, want 0", got)
	}
}

func TestMultiSourceDisabledSkillDoesNotBlockLowerPrioritySource(t *testing.T) {
	proxy := &fakeProxyClient{
		lists: map[string][]SkillDetail{
			"public":   {{Name: "shared", Enable: false, OnlineCnt: 1, Labels: map[string]string{latestLabelName: "1.0.0"}}, listItem("alpha", "1.0.0")},
			"internal": {listItem("shared", "1.0.0")},
		},
		details: map[string]SkillDetail{
			"public|alpha":    namedDetail("alpha", "1.0.0"),
			"internal|shared": namedDetail("shared", "1.0.0"),
		},
		downloads: map[string]ZipResult{
			"public|alpha":    zipResultFor(t, "1.0.0"),
			"internal|shared": zipResultFor(t, "1.0.0"),
		},
	}
	control := &fakeControlClient{runtime: multiSourceRuntime(4,
		[]Target{testTarget("oaf-demo")},
		runtimeSourceFixture(1, testSourceOneURL, "public"),
		runtimeSourceFixture(2, testSourceTwoURL, "internal"),
	)}
	writer := &fakeBatchWriter{}
	syncer, _ := newRoundSyncer(multiSourceConfig(), proxy, control, writer)
	report, err := syncer.RunOnce(context.Background())
	if err != nil {
		t.Fatalf("run once: %v", err)
	}
	if report.Pushed != 2 || report.BlockedConflict != 0 {
		t.Fatalf("report = %+v, want both alpha and shared pushed without conflict", report)
	}
	if hasMetricSample(syncer.metrics.Render(), "nacos_skill_sync_conflict_total") {
		t.Fatal("disabled skill must not raise conflict metrics")
	}
	rows := rowsBySource(control)
	if len(rows[2]) != 1 || rows[2][0].State != stateApplied || rows[2][0].SkillName != "shared" {
		t.Fatalf("source 2 rows = %+v, want applied shared", rows[2])
	}
}

func TestMultiSourceBudgetExhaustedSkipsRemainingSources(t *testing.T) {
	proxy := &fakeProxyClient{
		lists: map[string][]SkillDetail{
			"public":   {listItem("alpha", "1.0.0")},
			"internal": {listItem("beta", "1.0.0")},
			"extra":    {listItem("gamma", "1.0.0")},
		},
		details: map[string]SkillDetail{
			"public|alpha":  onlineDetail("1.0.0"),
			"internal|beta": namedDetail("beta", "1.0.0"),
			"extra|gamma":   namedDetail("gamma", "1.0.0"),
		},
		downloads: map[string]ZipResult{
			"public|alpha":  zipResultFor(t, "1.0.0"),
			"internal|beta": zipResultFor(t, "1.0.0"),
			"extra|gamma":   zipResultFor(t, "1.0.0"),
		},
	}
	control := &fakeControlClient{runtime: multiSourceRuntime(4,
		[]Target{testTarget("oaf-demo")},
		runtimeSourceFixture(1, testSourceOneURL, "public"),
		runtimeSourceFixture(2, testSourceTwoURL, "internal"),
		runtimeSourceFixture(3, "http://proxy-c.test:18080", "extra"),
	)}
	writer := &fakeBatchWriter{}
	cfg := multiSourceConfig()
	cfg.RoundTimeout = 100 * time.Millisecond
	syncer, buffer := newRoundSyncer(cfg, proxy, control, writer)
	report, err := syncer.RunOnce(context.Background())
	if err != nil {
		t.Fatalf("budget skip must not fail the cycle: %v", err)
	}
	if report.Pushed != 1 {
		t.Fatalf("report = %+v, want only the first source completed", report)
	}
	if len(control.upsertCalls) != 1 {
		t.Fatalf("upsert calls = %d, want the finished source flushed before the budget stop", len(control.upsertCalls))
	}
	if rows := rowsBySource(control); len(rows[1]) != 1 {
		t.Fatalf("source 1 rows = %+v, want the finished source persisted", rows[1])
	}
	text := syncer.metrics.Render()
	expected := []string{
		`nacos_skill_sync_source_rounds_total{result="ok"} 1`,
		`nacos_skill_sync_source_rounds_total{result="budget_exhausted"} 2`,
		`nacos_skill_sync_cycle_total{result="partial"} 1`,
	}
	for _, sample := range expected {
		if !strings.Contains(text, sample) {
			t.Fatalf("metrics missing %q:\n%s", sample, text)
		}
	}
	if !strings.Contains(buffer.String(), "action=source_skipped") || !strings.Contains(buffer.String(), "gateReason=budget_exhausted") {
		t.Fatalf("logs missing the budget skip: %s", buffer.String())
	}
}

func TestMultiSourceCursorUpsertFailureIsolatesSource(t *testing.T) {
	proxy := &fakeProxyClient{
		lists:     map[string][]SkillDetail{"public": {listItem("alpha", "1.0.0")}},
		details:   map[string]SkillDetail{"public|alpha": onlineDetail("1.0.0")},
		downloads: map[string]ZipResult{"public|alpha": zipResultFor(t, "1.0.0")},
	}
	control := &fakeControlClient{
		runtime: multiSourceRuntime(4,
			[]Target{testTarget("oaf-demo")},
			runtimeSourceFixture(1, testSourceOneURL, "public"),
		),
		upsertErr: errors.New("control PUT /cursor: status 500"),
	}
	writer := &fakeBatchWriter{}
	syncer, buffer := newRoundSyncer(multiSourceConfig(), proxy, control, writer)
	report, err := syncer.RunOnce(context.Background())
	if err == nil {
		t.Fatal("cursor upsert failure must fail the single source round")
	}
	if report.Pushed != 1 {
		t.Fatalf("report = %+v, want the push to be reported", report)
	}
	text := syncer.metrics.Render()
	if !strings.Contains(text, `nacos_skill_sync_source_rounds_total{result="cursor_upsert_failed"} 1`) {
		t.Fatalf("metrics missing cursor_upsert_failed:\n%s", text)
	}
	if !strings.Contains(text, `nacos_skill_sync_cycle_total{result="error"} 1`) {
		t.Fatalf("metrics missing error cycle:\n%s", text)
	}
	if !strings.Contains(buffer.String(), "action=cursor_upsert") {
		t.Fatalf("logs missing cursor_upsert: %s", buffer.String())
	}
}

func rowTargetSet(rows []Cursor) map[string]string {
	out := map[string]string{}
	for _, row := range rows {
		out[row.Target] = row.State
	}
	return out
}

func TestResolveSourcesV4TargetsArePerSourceAndSorted(t *testing.T) {
	syncer := sourcesSyncer(testConfig())
	targetA := testTarget("oaf-a")
	targetB := testTarget("oaf-b")
	runtime := RuntimeResponse{
		SchemaVersion: 4,
		Sources: []RuntimeSource{
			runtimeSourceWithTargets(runtimeSourceFixture(1, testSourceOneURL, "public"), targetB, targetA),
			runtimeSourceFixture(2, testSourceTwoURL, "internal"),
		},
		Targets: []Target{targetA, targetB},
	}
	sources, problems := syncer.resolveSources(runtime)
	if len(problems) != 0 || len(sources) != 2 {
		t.Fatalf("sources = %+v problems = %+v, want two valid sources", sources, problems)
	}
	if len(sources[0].Targets) != 2 || sources[0].Targets[0].Service != "oaf-a" || sources[0].Targets[1].Service != "oaf-b" {
		t.Fatalf("source 1 targets = %+v, want oaf-a then oaf-b", sources[0].Targets)
	}
	if sources[1].Targets == nil || len(sources[1].Targets) != 0 {
		t.Fatalf("source 2 targets = %#v, want a non-nil empty slice", sources[1].Targets)
	}
	runtime.SchemaVersion = 3
	sources, problems = syncer.resolveSources(runtime)
	if len(problems) != 0 || len(sources) != 2 {
		t.Fatalf("sources = %+v problems = %+v, want two valid legacy sources", sources, problems)
	}
	for _, source := range sources {
		if len(source.Targets) != 2 || source.Targets[0].Service != "oaf-a" || source.Targets[1].Service != "oaf-b" {
			t.Fatalf("source %d targets = %+v, want the shared top-level targets on schemaVersion 3", source.ID, source.Targets)
		}
	}
}

func TestResolveSourcesSingleSourceCarriesTopLevelTargets(t *testing.T) {
	syncer := sourcesSyncer(testConfig())
	runtime := RuntimeResponse{
		SchemaVersion: 2,
		Config: &RuntimeConfig{
			ProxyBaseURL: testSourceOneURL, Namespace: "team-b", Username: "reader-ro",
			Password: testProxySecret, ProxyTimeout: "45s",
		},
		Targets: []Target{testTarget("oaf-b"), testTarget("oaf-a")},
	}
	sources, problems := syncer.resolveSources(runtime)
	if len(problems) != 0 || len(sources) != 1 {
		t.Fatalf("sources = %+v problems = %+v, want one legacy source", sources, problems)
	}
	if len(sources[0].Targets) != 2 || sources[0].Targets[0].Service != "oaf-a" || sources[0].Targets[1].Service != "oaf-b" {
		t.Fatalf("targets = %+v, want the sorted top-level targets", sources[0].Targets)
	}
}

func TestMultiSourceV4SyncsPerSourceTargets(t *testing.T) {
	proxy := &fakeProxyClient{
		lists: map[string][]SkillDetail{
			"public":   {listItem("alpha", "1.0.0")},
			"internal": {listItem("gamma", "1.0.0")},
		},
		details: map[string]SkillDetail{
			"public|alpha":   onlineDetail("1.0.0"),
			"internal|gamma": namedDetail("gamma", "1.0.0"),
		},
		downloads: map[string]ZipResult{
			"public|alpha":   zipResultFor(t, "1.0.0"),
			"internal|gamma": zipResultFor(t, "1.0.0"),
		},
	}
	targetA := testTarget("oaf-a")
	targetB := testTarget("oaf-b")
	control := &fakeControlClient{runtime: multiSourceRuntimeV4(4,
		[]Target{targetA, targetB},
		runtimeSourceWithTargets(runtimeSourceFixture(1, testSourceOneURL, "public"), targetA),
		runtimeSourceWithTargets(runtimeSourceFixture(2, testSourceTwoURL, "internal"), targetB),
	)}
	writer := &fakeBatchWriter{}
	syncer, _ := newRoundSyncer(multiSourceConfig(), proxy, control, writer)
	report, err := syncer.RunOnce(context.Background())
	if err != nil {
		t.Fatalf("run once: %v", err)
	}
	if report.Pushed != 2 || report.Batches != 2 || report.Targets != 2 || report.BlockedConflict != 0 {
		t.Fatalf("report = %+v, want one push per source on its own target", report)
	}
	if len(control.upsertCalls) != 2 {
		t.Fatalf("upsert calls = %d, want one batch per source", len(control.upsertCalls))
	}
	rows := rowsBySource(control)
	if len(rows[1]) != 1 || rows[1][0].Target != "oaf-a" || rows[1][0].SkillName != "alpha" || rows[1][0].State != stateApplied {
		t.Fatalf("source 1 rows = %+v, want alpha applied on oaf-a only", rows[1])
	}
	if len(rows[2]) != 1 || rows[2][0].Target != "oaf-b" || rows[2][0].SkillName != "gamma" || rows[2][0].State != stateApplied {
		t.Fatalf("source 2 rows = %+v, want gamma applied on oaf-b only", rows[2])
	}
	text := syncer.metrics.Render()
	expected := []string{
		"nacos_skill_sync_targets 2",
		`nacos_skill_sync_source_rounds_total{result="ok"} 2`,
		`nacos_skill_sync_cycle_total{result="ok"} 1`,
	}
	for _, sample := range expected {
		if !strings.Contains(text, sample) {
			t.Fatalf("metrics missing %q:\n%s", sample, text)
		}
	}
}

func TestMultiSourceV4SameSkillOnDisjointTargetsIsNotConflict(t *testing.T) {
	proxy := &fakeProxyClient{
		lists: map[string][]SkillDetail{
			"public":   {listItem("shared", "1.0.0")},
			"internal": {listItem("shared", "1.0.0")},
		},
		details: map[string]SkillDetail{
			"public|shared":   namedDetail("shared", "1.0.0"),
			"internal|shared": namedDetail("shared", "1.0.0"),
		},
		downloads: map[string]ZipResult{
			"public|shared":   zipResultFor(t, "1.0.0"),
			"internal|shared": zipResultFor(t, "1.0.0"),
		},
	}
	targetA := testTarget("oaf-a")
	targetB := testTarget("oaf-b")
	control := &fakeControlClient{runtime: multiSourceRuntimeV4(4,
		[]Target{targetA, targetB},
		runtimeSourceWithTargets(runtimeSourceFixture(1, testSourceOneURL, "public"), targetA),
		runtimeSourceWithTargets(runtimeSourceFixture(2, testSourceTwoURL, "internal"), targetB),
	)}
	writer := &fakeBatchWriter{}
	syncer, _ := newRoundSyncer(multiSourceConfig(), proxy, control, writer)
	report, err := syncer.RunOnce(context.Background())
	if err != nil {
		t.Fatalf("run once: %v", err)
	}
	if report.Pushed != 2 || report.Batches != 2 || report.BlockedConflict != 0 || report.Blocked != 0 {
		t.Fatalf("report = %+v, want both sources pushing the same skill name", report)
	}
	if proxy.downloadCalls != 2 {
		t.Fatalf("download calls = %d, want both sources to download", proxy.downloadCalls)
	}
	rows := rowsBySource(control)
	if len(rows[1]) != 1 || rows[1][0].Target != "oaf-a" || rows[1][0].State != stateApplied {
		t.Fatalf("source 1 rows = %+v, want applied shared on oaf-a", rows[1])
	}
	if len(rows[2]) != 1 || rows[2][0].Target != "oaf-b" || rows[2][0].State != stateApplied {
		t.Fatalf("source 2 rows = %+v, want applied shared on oaf-b", rows[2])
	}
	text := syncer.metrics.Render()
	if hasMetricSample(text, "nacos_skill_sync_conflict_total") {
		t.Fatalf("disjoint targets must not report conflicts:\n%s", text)
	}
	if strings.Contains(text, `nacos_skill_sync_upstream_total{result="name_conflict"}`) {
		t.Fatalf("disjoint targets must not report name_conflict:\n%s", text)
	}
}

func TestMultiSourceV4SharedTargetConflictFirstWins(t *testing.T) {
	proxy := &fakeProxyClient{
		lists: map[string][]SkillDetail{
			"public":   {listItem("shared", "1.0.0")},
			"internal": {listItem("shared", "1.0.0")},
		},
		details: map[string]SkillDetail{
			"public|shared":   namedDetail("shared", "1.0.0"),
			"internal|shared": namedDetail("shared", "1.0.0"),
		},
		downloads: map[string]ZipResult{
			"public|shared":   zipResultFor(t, "1.0.0"),
			"internal|shared": zipResultFor(t, "1.0.0"),
		},
	}
	targetA := testTarget("oaf-a")
	control := &fakeControlClient{runtime: multiSourceRuntimeV4(4,
		[]Target{targetA},
		runtimeSourceWithTargets(runtimeSourceFixture(1, testSourceOneURL, "public"), targetA),
		runtimeSourceWithTargets(runtimeSourceFixture(2, testSourceTwoURL, "internal"), targetA),
	)}
	writer := &fakeBatchWriter{}
	syncer, buffer := newRoundSyncer(multiSourceConfig(), proxy, control, writer)
	report, err := syncer.RunOnce(context.Background())
	if err != nil {
		t.Fatalf("run once: %v", err)
	}
	if report.Pushed != 1 || report.BlockedConflict != 1 || report.Blocked != 1 {
		t.Fatalf("report = %+v, want one pushed and one blocked conflict on the shared target", report)
	}
	rows := rowsBySource(control)
	if len(rows[1]) != 1 || rows[1][0].State != stateApplied || rows[1][0].Target != "oaf-a" {
		t.Fatalf("source 1 rows = %+v, want applied shared on oaf-a", rows[1])
	}
	if len(rows[2]) != 1 || rows[2][0].State != stateBlockedConflict || rows[2][0].Target != "oaf-a" || rows[2][0].SkillName != "shared" {
		t.Fatalf("source 2 rows = %+v, want blocked_conflict on oaf-a", rows[2])
	}
	if !strings.Contains(rows[2][0].LastError, "name_conflict: owned by source 1") {
		t.Fatalf("conflict lastError = %q, want the owner reference", rows[2][0].LastError)
	}
	text := syncer.metrics.Render()
	if !strings.Contains(text, "nacos_skill_sync_conflict_total 1") {
		t.Fatalf("metrics missing conflict_total:\n%s", text)
	}
	if !strings.Contains(buffer.String(), "gateReason=name_conflict") {
		t.Fatalf("logs missing conflict gate reason: %s", buffer.String())
	}
}

func TestMultiSourceV4SourceWithoutTargetsIsSkipped(t *testing.T) {
	proxy := &fakeProxyClient{
		lists: map[string][]SkillDetail{
			"public":   {listItem("alpha", "1.0.0")},
			"internal": {listItem("beta", "1.0.0")},
		},
		details: map[string]SkillDetail{
			"public|alpha":  onlineDetail("1.0.0"),
			"internal|beta": namedDetail("beta", "1.0.0"),
		},
		downloads: map[string]ZipResult{
			"public|alpha":  zipResultFor(t, "1.0.0"),
			"internal|beta": zipResultFor(t, "1.0.0"),
		},
	}
	targetA := testTarget("oaf-a")
	control := &fakeControlClient{runtime: multiSourceRuntimeV4(4,
		[]Target{targetA},
		runtimeSourceWithTargets(runtimeSourceFixture(1, testSourceOneURL, "public"), targetA),
		runtimeSourceFixture(2, testSourceTwoURL, "internal"),
	)}
	writer := &fakeBatchWriter{}
	syncer, buffer := newRoundSyncer(multiSourceConfig(), proxy, control, writer)
	report, err := syncer.RunOnce(context.Background())
	if err != nil {
		t.Fatalf("skipping a targetless source must not fail the cycle: %v", err)
	}
	if report.Sources != 2 || report.Pushed != 1 || report.Targets != 1 || report.SourcesInvalid != 0 {
		t.Fatalf("report = %+v, want the bound source to finish and the targetless source skipped", report)
	}
	if proxy.listCalls != 1 || proxy.detailCalls != 1 || proxy.downloadCalls != 1 {
		t.Fatalf("proxy calls list=%d detail=%d download=%d, want only the bound source", proxy.listCalls, proxy.detailCalls, proxy.downloadCalls)
	}
	if len(control.upsertCalls) != 1 {
		t.Fatalf("upsert calls = %d, want only the bound source flushed", len(control.upsertCalls))
	}
	rows := rowsBySource(control)
	if len(rows[1]) != 1 || rows[1][0].Target != "oaf-a" {
		t.Fatalf("source 1 rows = %+v, want alpha applied on oaf-a", rows[1])
	}
	if len(rows[2]) != 0 {
		t.Fatalf("source 2 rows = %+v, targetless source must not write cursors", rows[2])
	}
	text := syncer.metrics.Render()
	expected := []string{
		`nacos_skill_sync_source_rounds_total{result="no_targets"} 1`,
		`nacos_skill_sync_source_rounds_total{result="ok"} 1`,
		`nacos_skill_sync_cycle_total{result="ok"} 1`,
		"nacos_skill_sync_targets 1",
	}
	for _, sample := range expected {
		if !strings.Contains(text, sample) {
			t.Fatalf("metrics missing %q:\n%s", sample, text)
		}
	}
	if strings.Contains(text, `nacos_skill_sync_cycle_total{result="partial"}`) || strings.Contains(text, `nacos_skill_sync_cycle_total{result="error"}`) {
		t.Fatalf("targetless skip must keep the cycle ok:\n%s", text)
	}
	logText := buffer.String()
	for _, want := range []string{"action=source_skipped", "source=2", "gateReason=no_targets", "no target services bound to source"} {
		if !strings.Contains(logText, want) {
			t.Fatalf("logs missing %q: %s", want, logText)
		}
	}
}

func TestMultiSourceV4AllSourcesWithoutTargetsGoesTargetsEmpty(t *testing.T) {
	proxy := &fakeProxyClient{}
	control := &fakeControlClient{runtime: multiSourceRuntimeV4(4,
		[]Target{testTarget("oaf-a")},
		runtimeSourceFixture(1, testSourceOneURL, "public"),
		runtimeSourceFixture(2, testSourceTwoURL, "internal"),
	)}
	writer := &fakeBatchWriter{}
	syncer, buffer := newRoundSyncer(multiSourceConfig(), proxy, control, writer)
	report, err := syncer.RunOnce(context.Background())
	if err != nil {
		t.Fatalf("run once: %v", err)
	}
	if report.Targets != 0 || report.Sources != 2 {
		t.Fatalf("report = %+v, want two sources and zero effective targets", report)
	}
	if proxy.listCalls != 0 || proxy.detailCalls != 0 || proxy.downloadCalls != 0 {
		t.Fatalf("proxy must not be called: list=%d detail=%d download=%d", proxy.listCalls, proxy.detailCalls, proxy.downloadCalls)
	}
	if len(control.upsertCalls) != 0 {
		t.Fatalf("cursor upsert must be skipped: %+v", control.upsertCalls)
	}
	if len(writer.batches) != 0 || len(writer.deletes) != 0 {
		t.Fatalf("writer must not be called: %+v %+v", writer.batches, writer.deletes)
	}
	text := syncer.metrics.Render()
	if !strings.Contains(text, `nacos_skill_sync_cycle_total{result="ok"} 1`) {
		t.Fatalf("metrics missing ok cycle:\n%s", text)
	}
	if !strings.Contains(text, "nacos_skill_sync_targets 0") {
		t.Fatalf("metrics missing zero targets gauge:\n%s", text)
	}
	if hasMetricSample(text, "nacos_skill_sync_source_rounds_total") {
		t.Fatalf("targets_empty must not run source rounds:\n%s", text)
	}
	if !strings.Contains(buffer.String(), "action=targets_empty") {
		t.Fatalf("logs missing targets_empty: %s", buffer.String())
	}
}

func TestMultiSourceV4TargetsGaugeCountsUniqueServices(t *testing.T) {
	targetA := testTarget("oaf-a")
	targetB := testTarget("oaf-b")
	cases := []struct {
		name        string
		sourceOne   []Target
		sourceTwo   []Target
		wantGauge   string
		wantTargets int
	}{
		{name: "shared service", sourceOne: []Target{targetA}, sourceTwo: []Target{targetA}, wantGauge: "nacos_skill_sync_targets 1", wantTargets: 1},
		{name: "disjoint services", sourceOne: []Target{targetA}, sourceTwo: []Target{targetB}, wantGauge: "nacos_skill_sync_targets 2", wantTargets: 2},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			proxy := &fakeProxyClient{
				lists: map[string][]SkillDetail{
					"public":   {listItem("alpha", "1.0.0")},
					"internal": {listItem("beta", "1.0.0")},
				},
				details: map[string]SkillDetail{
					"public|alpha":  onlineDetail("1.0.0"),
					"internal|beta": namedDetail("beta", "1.0.0"),
				},
				downloads: map[string]ZipResult{
					"public|alpha":  zipResultFor(t, "1.0.0"),
					"internal|beta": zipResultFor(t, "1.0.0"),
				},
			}
			control := &fakeControlClient{runtime: multiSourceRuntimeV4(4,
				[]Target{targetA, targetB},
				runtimeSourceWithTargets(runtimeSourceFixture(1, testSourceOneURL, "public"), tc.sourceOne...),
				runtimeSourceWithTargets(runtimeSourceFixture(2, testSourceTwoURL, "internal"), tc.sourceTwo...),
			)}
			writer := &fakeBatchWriter{}
			syncer, _ := newRoundSyncer(multiSourceConfig(), proxy, control, writer)
			report, err := syncer.RunOnce(context.Background())
			if err != nil {
				t.Fatalf("run once: %v", err)
			}
			if report.Pushed != 2 || report.Targets != tc.wantTargets {
				t.Fatalf("report = %+v, want two pushes across %d unique targets", report, tc.wantTargets)
			}
			text := syncer.metrics.Render()
			if !strings.Contains(text, tc.wantGauge) {
				t.Fatalf("metrics missing %q:\n%s", tc.wantGauge, text)
			}
		})
	}
}

func TestMultiSourceV3FallbackSharesTopLevelTargets(t *testing.T) {
	proxy := &fakeProxyClient{
		lists: map[string][]SkillDetail{
			"public":   {listItem("alpha", "1.0.0")},
			"internal": {listItem("beta", "1.0.0")},
		},
		details: map[string]SkillDetail{
			"public|alpha":  onlineDetail("1.0.0"),
			"internal|beta": namedDetail("beta", "1.0.0"),
		},
		downloads: map[string]ZipResult{
			"public|alpha":  zipResultFor(t, "1.0.0"),
			"internal|beta": zipResultFor(t, "1.0.0"),
		},
	}
	targetA := testTarget("oaf-a")
	targetB := testTarget("oaf-b")
	runtime := multiSourceRuntime(4,
		[]Target{targetA, targetB},
		runtimeSourceWithTargets(runtimeSourceFixture(1, testSourceOneURL, "public"), targetA),
		runtimeSourceWithTargets(runtimeSourceFixture(2, testSourceTwoURL, "internal"), targetB),
	)
	if runtime.SchemaVersion != 3 {
		t.Fatalf("schemaVersion = %d, want the legacy schemaVersion 3 fixture", runtime.SchemaVersion)
	}
	control := &fakeControlClient{runtime: runtime}
	writer := &fakeBatchWriter{}
	syncer, _ := newRoundSyncer(multiSourceConfig(), proxy, control, writer)
	report, err := syncer.RunOnce(context.Background())
	if err != nil {
		t.Fatalf("run once: %v", err)
	}
	if report.Pushed != 4 || report.Batches != 4 || report.Targets != 2 {
		t.Fatalf("report = %+v, want two sources times two shared top-level targets", report)
	}
	if proxy.listCalls != 2 || proxy.downloadCalls != 4 {
		t.Fatalf("proxy calls list=%d download=%d, want both sources on both targets", proxy.listCalls, proxy.downloadCalls)
	}
	rows := rowsBySource(control)
	first := rowTargetSet(rows[1])
	if len(rows[1]) != 2 || first["oaf-a"] != stateApplied || first["oaf-b"] != stateApplied {
		t.Fatalf("source 1 rows = %+v, want alpha applied on both top-level targets", rows[1])
	}
	second := rowTargetSet(rows[2])
	if len(rows[2]) != 2 || second["oaf-a"] != stateApplied || second["oaf-b"] != stateApplied {
		t.Fatalf("source 2 rows = %+v, want beta applied on both top-level targets", rows[2])
	}
	text := syncer.metrics.Render()
	if !strings.Contains(text, "nacos_skill_sync_targets 2") {
		t.Fatalf("metrics missing unique targets gauge:\n%s", text)
	}
}
