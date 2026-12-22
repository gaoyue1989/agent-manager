package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"log"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

func discardLogger() *log.Logger { return log.New(io.Discard, "", 0) }

type fakeProxyClient struct {
	details        map[string]SkillDetail
	detailErrors   map[string]error
	downloads      map[string]ZipResult
	downloadErrors map[string]error
	detailCalls    int
	downloadCalls  int
	namespaces     []string
	downloadKeys   []string
	detailBlock    bool
}

func (f *fakeProxyClient) Detail(ctx context.Context, namespace, skillName string) (SkillDetail, error) {
	f.detailCalls++
	f.namespaces = append(f.namespaces, namespace)
	if f.detailBlock {
		<-ctx.Done()
		return SkillDetail{}, ctx.Err()
	}
	key := namespace + "|" + skillName
	if err := f.detailErrors[key]; err != nil {
		return SkillDetail{}, err
	}
	if detail, ok := f.details[key]; ok {
		return detail, nil
	}
	return SkillDetail{}, ErrUpstreamNotFound
}

func (f *fakeProxyClient) Download(ctx context.Context, namespace, skillName, version string) (ZipResult, error) {
	f.downloadCalls++
	key := namespace + "|" + skillName
	f.downloadKeys = append(f.downloadKeys, key)
	if err := f.downloadErrors[key]; err != nil {
		return ZipResult{}, err
	}
	if result, ok := f.downloads[key]; ok {
		return result, nil
	}
	return ZipResult{}, ErrUpstreamNotFound
}

type fakeControlClient struct {
	targets      TargetsResponse
	runtime      *RuntimeResponse
	runtimeErr   error
	cursors      []Cursor
	cursorsErr   error
	upsertErr    error
	upsertCalls  [][]Cursor
	targetCalls  int
	cursorFilter CursorFilter
}

func (f *fakeControlClient) Runtime(ctx context.Context) (RuntimeResponse, error) {
	f.targetCalls++
	out := RuntimeResponse{SchemaVersion: 1, Targets: f.targets.Targets}
	if f.runtime != nil {
		out = *f.runtime
		if out.Targets == nil {
			out.Targets = []Target{}
		}
	}
	return out, f.runtimeErr
}

func (f *fakeControlClient) Cursors(ctx context.Context, filter CursorFilter) ([]Cursor, error) {
	f.cursorFilter = filter
	if f.cursorsErr != nil {
		return nil, f.cursorsErr
	}
	return f.cursors, nil
}

func (f *fakeControlClient) UpsertCursors(ctx context.Context, rows []Cursor) (int, error) {
	if f.upsertErr != nil {
		return 0, f.upsertErr
	}
	f.upsertCalls = append(f.upsertCalls, append([]Cursor{}, rows...))
	return len(rows), nil
}

func (f *fakeControlClient) upsertedRows() []Cursor {
	rows := []Cursor{}
	for _, batch := range f.upsertCalls {
		rows = append(rows, batch...)
	}
	return rows
}

type fakeBatchWriter struct {
	pushErrors []error
	batches    [][]ZipFile
	deletes    []string
	deleteErr  error
	result     BatchResult
}

func (f *fakeBatchWriter) PushBatch(ctx context.Context, baseURL string, zips []ZipFile) (BatchResult, error) {
	f.batches = append(f.batches, append([]ZipFile{}, zips...))
	if len(f.pushErrors) > 0 {
		err := f.pushErrors[0]
		f.pushErrors = f.pushErrors[1:]
		if err != nil {
			return BatchResult{}, err
		}
	}
	result := f.result
	if result.Count == 0 {
		result.Count = len(zips)
	}
	if result.Revision == 0 {
		result.Revision = 1
	}
	return result, nil
}

func (f *fakeBatchWriter) DeleteSkill(ctx context.Context, baseURL, appliedName string) error {
	f.deletes = append(f.deletes, appliedName)
	return f.deleteErr
}

func testConfig() Config {
	return Config{
		Namespace:     "public",
		MaxBatch:      defaultMaxBatch,
		MaxBatchBytes: defaultMaxBatchBytes,
		MaxZipBytes:   defaultMaxZipBytes,
		RoundTimeout:  5 * time.Second,
		ProxyPassword: "s3cr3t-pass",
	}
}

func testTarget(service string, refs ...SkillRef) Target {
	return Target{
		Service:     service,
		ShortName:   strings.TrimPrefix(service, "oaf-"),
		BaseURL:     httpURL(service + "-svc.test.svc.cluster.local:8100"),
		StorageType: storageTypeS3,
		SyncEnabled: true,
		Skills:      refs,
	}
}

func onlineDetail(version string) SkillDetail {
	return SkillDetail{
		Name:     "alpha",
		Enable:   true,
		Labels:   map[string]string{"stable": version},
		Versions: []VersionInfo{{Version: version, Status: versionStatusOnline}},
	}
}

func zipResultFor(t *testing.T, version string) ZipResult {
	t.Helper()
	payload := zipPayload(t, map[string]string{"SKILL.md": "---\nname: alpha\n---\nbody"})
	return ZipResult{
		Bytes:           payload,
		MD5:             "0123456789abcdef0123456789abcdef",
		MD5FromHeader:   true,
		ResolvedVersion: version,
		ContentType:     "application/zip",
	}
}

func newRoundSyncer(cfg Config, proxy ProxyClient, control ControlClient, writer BatchWriter) (*Syncer, *bytes.Buffer) {
	buffer := &bytes.Buffer{}
	syncer := &Syncer{
		cfg:     cfg,
		proxy:   proxy,
		control: control,
		writer:  writer,
		metrics: NewMetrics(),
		log:     log.New(buffer, "", 0),
	}
	syncer.envProxy, syncer.envProxyOK = settingsFromEnv(cfg)
	if !syncer.envProxyOK {
		syncer.envProxy = proxySettings{
			BaseURL:   "http://proxy.test:18080",
			Username:  "proxy-user",
			Password:  cfg.ProxyPassword,
			Namespace: cfg.Namespace,
			Timeout:   cfg.ProxyTimeout,
		}
		syncer.envProxyOK = true
	}
	syncer.envProxy = normalizeProxySettings(syncer.envProxy)
	syncer.proxyFingerprint = syncer.envProxy.fingerprint()
	syncer.runtimeSource = runtimeSourceEnv
	syncer.buildProxy = func(proxySettings) ProxyClient { return proxy }
	return syncer, buffer
}

func controlStub(t *testing.T, targets []interface{}) *httptest.Server {
	t.Helper()
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch {
		case strings.HasSuffix(r.URL.Path, "/runtime"):
			writeControlEnvelope(t, w, map[string]interface{}{
				"schemaVersion": 1,
				"generatedAt":   "2026-01-01T00:00:00Z",
				"configVersion": 0,
				"config":        nil,
				"targets":       targets,
			})
		case strings.HasSuffix(r.URL.Path, "/cursor"):
			writeControlEnvelope(t, w, map[string]interface{}{"schemaVersion": 1, "rows": []interface{}{}})
		default:
			w.WriteHeader(http.StatusNotFound)
		}
	}))
	t.Cleanup(server.Close)
	return server
}

func writeControlEnvelope(t *testing.T, w http.ResponseWriter, data interface{}) {
	t.Helper()
	body, err := json.Marshal(map[string]interface{}{"code": 0, "message": "ok", "data": data})
	if err != nil {
		t.Fatalf("marshal control envelope: %v", err)
	}
	w.Header().Set("Content-Type", "application/json")
	_, _ = w.Write(body)
}

func TestLoopRunsOneRoundAtATime(t *testing.T) {
	syncer := &Syncer{cfg: Config{Interval: time.Millisecond, Jitter: 0}, log: discardLogger(), metrics: NewMetrics()}
	var inFlight, maxInFlight int32
	syncer.round = func(ctx context.Context) (CycleReport, error) {
		current := atomic.AddInt32(&inFlight, 1)
		for {
			previous := atomic.LoadInt32(&maxInFlight)
			if current <= previous || atomic.CompareAndSwapInt32(&maxInFlight, previous, current) {
				break
			}
		}
		time.Sleep(20 * time.Millisecond)
		atomic.AddInt32(&inFlight, -1)
		return CycleReport{}, nil
	}
	ctx, cancel := context.WithTimeout(context.Background(), 200*time.Millisecond)
	defer cancel()
	var group sync.WaitGroup
	for i := 0; i < 3; i++ {
		group.Add(1)
		go func() {
			defer group.Done()
			syncer.Loop(ctx)
		}()
	}
	group.Wait()
	if got := atomic.LoadInt32(&maxInFlight); got != 1 {
		t.Fatalf("max concurrent rounds = %d, want 1", got)
	}
	if got := atomic.LoadInt32(&inFlight); got != 0 {
		t.Fatalf("in-flight counter = %d, want 0", got)
	}
}

func TestLoopBackoffGrowsAndCaps(t *testing.T) {
	waits := []time.Duration{}
	syncer := &Syncer{cfg: Config{Interval: 10 * time.Second, Jitter: 0}, log: discardLogger(), metrics: NewMetrics()}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	syncer.wait = func(_ context.Context, d time.Duration) {
		waits = append(waits, d)
		if len(waits) >= 12 {
			cancel()
		}
	}
	syncer.round = func(context.Context) (CycleReport, error) { return CycleReport{}, errors.New("boom") }
	syncer.Loop(ctx)
	got := []time.Duration{}
	for _, wait := range waits {
		if wait > 0 {
			got = append(got, wait)
		}
	}
	want := []time.Duration{20 * time.Second, 40 * time.Second, 80 * time.Second, 160 * time.Second, 160 * time.Second, 160 * time.Second}
	if len(got) < len(want) {
		t.Fatalf("backoff waits = %v, want at least %v", got, want)
	}
	for i, expected := range want {
		if got[i] != expected {
			t.Fatalf("backoff wait[%d] = %s, want %s", i, got[i], expected)
		}
	}
}

func TestLoopResetsFailuresAfterSuccess(t *testing.T) {
	syncer := &Syncer{cfg: Config{Interval: time.Second, Jitter: 0}, log: discardLogger(), metrics: NewMetrics()}
	rounds := 0
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	syncer.wait = func(_ context.Context, _ time.Duration) {
		if syncer.failures == 0 && rounds > 0 {
			cancel()
		}
	}
	syncer.round = func(context.Context) (CycleReport, error) {
		rounds++
		if rounds == 1 {
			return CycleReport{}, errors.New("boom")
		}
		return CycleReport{}, nil
	}
	syncer.Loop(ctx)
	if syncer.failures != 0 {
		t.Fatalf("failures = %d, want 0 after a successful round", syncer.failures)
	}
}

func TestBackoffZeroBase(t *testing.T) {
	if got := backoff(0, 3); got != 0 {
		t.Fatalf("backoff(0,3) = %s, want 0", got)
	}
}

func TestJitterWithinBounds(t *testing.T) {
	if got := jitter(0); got != 0 {
		t.Fatalf("jitter(0) = %s, want 0", got)
	}
	window := 3 * time.Second
	for i := 0; i < 200; i++ {
		got := jitter(window)
		if got < 0 || got >= window {
			t.Fatalf("jitter(%s) = %s, out of range", window, got)
		}
	}
}

func TestMetricsRenderListsAllTenMetrics(t *testing.T) {
	metrics := NewMetrics()
	metrics.CycleTotal("ok")
	metrics.CycleDuration(2 * time.Second)
	metrics.LastSuccess(time.Unix(1700000000, 0))
	metrics.Targets(3)
	metrics.Pending(4)
	metrics.SkillTotal("hit")
	metrics.UpstreamTotal("ok")
	metrics.TargetUnavailable("not_s3")
	metrics.BatchTotal("oaf-demo", "ok")
	metrics.ConfigVersion(2)
	text := metrics.Render()
	names := []string{
		"nacos_skill_sync_cycle_total",
		"nacos_skill_sync_cycle_duration_seconds",
		"nacos_skill_sync_last_success_timestamp_seconds",
		"nacos_skill_sync_targets",
		"nacos_skill_sync_pending",
		"nacos_skill_sync_skill_total",
		"nacos_skill_sync_upstream_total",
		"nacos_skill_sync_target_unavailable_total",
		"nacos_skill_sync_batch_total",
		"nacos_skill_sync_config_version",
	}
	for _, name := range names {
		if !strings.Contains(text, "# TYPE "+name+" ") {
			t.Fatalf("rendered metrics missing %s:\n%s", name, text)
		}
	}
	if !strings.Contains(text, "nacos_skill_sync_targets 3") {
		t.Fatalf("rendered metrics missing targets gauge:\n%s", text)
	}
	if !strings.Contains(text, "nacos_skill_sync_config_version 2") {
		t.Fatalf("rendered metrics missing config version gauge:\n%s", text)
	}
	if !strings.Contains(text, "nacos_skill_sync_last_success_timestamp_seconds 1700000000") {
		t.Fatalf("rendered metrics missing last success gauge:\n%s", text)
	}
}

func TestMetricsLabelValuesFollowContract(t *testing.T) {
	metrics := NewMetrics()
	for _, action := range []string{
		"hit", "would_push", "pushed", "push_failed", "would_evict",
		"evicted", "skipped_not_s3", "upstream_missing", "blocked",
	} {
		metrics.SkillTotal(action)
	}
	for _, result := range []string{"ok", "not_found", "auth", "config", "retry", "error", "disabled", "label_missing", "version_missing", "version_not_online"} {
		metrics.UpstreamTotal(result)
	}
	for _, reason := range []string{"not_s3", "unreachable", "read_only"} {
		metrics.TargetUnavailable(reason)
	}
	metrics.BatchTotal("oaf-demo", "ok")
	metrics.BatchTotal("oaf-demo", "failed")
	metrics.CycleTotal("ok")
	metrics.CycleTotal("error")
	text := metrics.Render()
	expectedSamples := []string{
		`nacos_skill_sync_skill_total{action="blocked"} 1`,
		`nacos_skill_sync_skill_total{action="would_push"} 1`,
		`nacos_skill_sync_upstream_total{result="version_not_online"} 1`,
		`nacos_skill_sync_upstream_total{result="disabled"} 1`,
		`nacos_skill_sync_target_unavailable_total{reason="read_only"} 1`,
		`nacos_skill_sync_batch_total{service="oaf-demo",result="failed"} 1`,
		`nacos_skill_sync_cycle_total{result="error"} 1`,
	}
	for _, sample := range expectedSamples {
		if !strings.Contains(text, sample) {
			t.Fatalf("rendered metrics missing sample %q:\n%s", sample, text)
		}
	}
}

func TestRunWithOnceSucceedsExitsZero(t *testing.T) {
	server := controlStub(t, []interface{}{})
	logPath := filepath.Join(t.TempDir(), "sync.log")
	env := validEnv()
	env[envControlURL] = server.URL
	env[envOnce] = "true"
	env[envLog] = logPath
	if code := runWith(envGetter(env)); code != 0 {
		t.Fatalf("exit code = %d, want 0", code)
	}
}

func TestRunWithOnceFailureExitsOne(t *testing.T) {
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusInternalServerError)
	}))
	t.Cleanup(server.Close)
	env := validEnv()
	env[envControlURL] = server.URL
	env[envOnce] = "true"
	env[envLog] = filepath.Join(t.TempDir(), "sync.log")
	if code := runWith(envGetter(env)); code != 1 {
		t.Fatalf("exit code = %d, want 1 for a failed once round", code)
	}
}

func TestRunWithNoProxyConfigAndNoControlConfigGoesIdle(t *testing.T) {
	server := controlStub(t, []interface{}{})
	env := validEnv()
	delete(env, envProxyBaseURL)
	delete(env, envProxyUsername)
	delete(env, envProxyPassword)
	env[envControlURL] = server.URL
	env[envOnce] = "true"
	env[envLog] = filepath.Join(t.TempDir(), "sync.log")
	if code := runWith(envGetter(env)); code != 0 {
		t.Fatalf("exit code = %d, want 0 for an idle round", code)
	}
	content, err := os.ReadFile(env[envLog])
	if err != nil {
		t.Fatalf("read log: %v", err)
	}
	if !strings.Contains(string(content), "action=config_missing") {
		t.Fatalf("idle round log missing config_missing: %q", string(content))
	}
}

func TestRunWithInvalidConfigurationExitsOne(t *testing.T) {
	env := validEnv()
	env[envProxyTimeout] = "20s"
	env[envLog] = filepath.Join(t.TempDir(), "sync.log")
	if code := runWith(envGetter(env)); code != 1 {
		t.Fatalf("exit code = %d, want 1", code)
	}
}

func TestRunWithStartupLogOmitsPassword(t *testing.T) {
	server := controlStub(t, []interface{}{})
	logPath := filepath.Join(t.TempDir(), "sync.log")
	env := validEnv()
	env[envControlURL] = server.URL
	env[envOnce] = "true"
	env[envLog] = logPath
	env[envProxyPassword] = "s3cr3t-pass"
	env[envProxyUsername] = "reader-ro"
	if code := runWith(envGetter(env)); code != 0 {
		t.Fatalf("exit code = %d, want 0", code)
	}
	content, err := os.ReadFile(logPath)
	if err != nil {
		t.Fatalf("read log: %v", err)
	}
	text := string(content)
	if strings.Contains(text, "s3cr3t-pass") {
		t.Fatalf("startup log leaked password: %q", text)
	}
	if strings.Contains(text, "reader-ro") {
		t.Fatalf("startup log leaked username: %q", text)
	}
	if !strings.Contains(text, "hasProxyCreds=true") {
		t.Fatalf("startup log missing credential marker: %q", text)
	}
}

func TestRunOnceZeroTargetsSkipsProxyAndCursorWrites(t *testing.T) {
	proxy := &fakeProxyClient{}
	control := &fakeControlClient{targets: TargetsResponse{Targets: []Target{}}}
	writer := &fakeBatchWriter{}
	syncer, _ := newRoundSyncer(testConfig(), proxy, control, writer)
	report, err := syncer.RunOnce(context.Background())
	if err != nil {
		t.Fatalf("run once: %v", err)
	}
	if report.Targets != 0 {
		t.Fatalf("report targets = %d, want 0", report.Targets)
	}
	if proxy.detailCalls != 0 || proxy.downloadCalls != 0 {
		t.Fatalf("proxy must not be called: detail=%d download=%d", proxy.detailCalls, proxy.downloadCalls)
	}
	if len(control.upsertCalls) != 0 {
		t.Fatalf("cursor upsert must be skipped: %+v", control.upsertCalls)
	}
	if len(writer.batches) != 0 || len(writer.deletes) != 0 {
		t.Fatalf("writer must not be called: %+v %+v", writer.batches, writer.deletes)
	}
	text := syncer.metrics.Render()
	if !strings.Contains(text, `nacos_skill_sync_cycle_total{result="ok"} 1`) {
		t.Fatalf("metrics missing ok cycle: %s", text)
	}
	if !strings.Contains(text, "nacos_skill_sync_targets 0") {
		t.Fatalf("metrics missing zero targets gauge: %s", text)
	}
}

func TestRunOnceFetchesCursorsWithoutFilter(t *testing.T) {
	proxy := &fakeProxyClient{}
	control := &fakeControlClient{targets: TargetsResponse{Targets: []Target{testTarget("oaf-demo")}}}
	writer := &fakeBatchWriter{}
	syncer, _ := newRoundSyncer(testConfig(), proxy, control, writer)
	if _, err := syncer.RunOnce(context.Background()); err != nil {
		t.Fatalf("run once: %v", err)
	}
	if control.cursorFilter != (CursorFilter{}) {
		t.Fatalf("cursor filter = %+v, want empty filter for a full snapshot", control.cursorFilter)
	}
}

func TestRunOnceAbortsRoundOnProxyAuthAndSkipsCursorUpsert(t *testing.T) {
	ref := SkillRef{Name: "alpha", Version: "1.0.0", Mode: modeApply}
	proxy := &fakeProxyClient{detailErrors: map[string]error{"public|alpha": ErrProxyAuth}}
	control := &fakeControlClient{targets: TargetsResponse{Targets: []Target{testTarget("oaf-demo", ref)}}}
	writer := &fakeBatchWriter{}
	cfg := testConfig()
	cfg.Apply = true
	cfg.Allowlist = []string{"*"}
	syncer, buffer := newRoundSyncer(cfg, proxy, control, writer)
	if _, err := syncer.RunOnce(context.Background()); !errors.Is(err, ErrProxyAuth) {
		t.Fatalf("want ErrProxyAuth, got %v", err)
	}
	if len(control.upsertCalls) != 0 {
		t.Fatalf("fail-closed round must skip UpsertCursors entirely, got %+v", control.upsertCalls)
	}
	if len(writer.deletes) != 0 {
		t.Fatalf("fail-closed round must not delete, got %+v", writer.deletes)
	}
	text := syncer.metrics.Render()
	if !strings.Contains(text, `nacos_skill_sync_cycle_total{result="error"} 1`) {
		t.Fatalf("metrics missing error cycle: %s", text)
	}
	if !strings.Contains(text, `nacos_skill_sync_upstream_total{result="auth"} 1`) {
		t.Fatalf("metrics missing auth upstream result: %s", text)
	}
	if strings.Contains(buffer.String(), "s3cr3t-pass") {
		t.Fatalf("log leaked password: %s", buffer.String())
	}
}

func TestRunOnceAbortsRoundOnProxyConfigAndNeverEvicts(t *testing.T) {
	ref := SkillRef{Name: "alpha", Version: "1.0.0", Mode: modeApply}
	proxy := &fakeProxyClient{detailErrors: map[string]error{"public|alpha": ErrProxyConfig}}
	control := &fakeControlClient{
		targets: TargetsResponse{Targets: []Target{testTarget("oaf-demo", ref)}},
		cursors: []Cursor{{Namespace: "public", SkillName: "alpha", Target: "oaf-demo", State: stateApplied, AppliedName: "alpha"}},
	}
	writer := &fakeBatchWriter{}
	cfg := testConfig()
	cfg.Apply = true
	cfg.Evict = true
	cfg.Allowlist = []string{"*"}
	syncer, _ := newRoundSyncer(cfg, proxy, control, writer)
	if _, err := syncer.RunOnce(context.Background()); !errors.Is(err, ErrProxyConfig) {
		t.Fatalf("want ErrProxyConfig, got %v", err)
	}
	if len(writer.deletes) != 0 {
		t.Fatalf("proxy config error must never trigger DELETE, got %+v", writer.deletes)
	}
	if len(control.upsertCalls) != 0 {
		t.Fatalf("fail-closed round must skip UpsertCursors, got %+v", control.upsertCalls)
	}
	text := syncer.metrics.Render()
	if !strings.Contains(text, `nacos_skill_sync_upstream_total{result="config"} 1`) {
		t.Fatalf("metrics missing config upstream result: %s", text)
	}
}

func TestRunOnceProxyUnreachableKeepsCursorsUntouched(t *testing.T) {
	ref := SkillRef{Name: "alpha", Version: "1.0.0", Mode: modeApply}
	transient := &TransientError{Code: "net", Message: "dial tcp: connection refused"}
	proxy := &fakeProxyClient{detailErrors: map[string]error{"public|alpha": transient}}
	control := &fakeControlClient{
		targets: TargetsResponse{Targets: []Target{testTarget("oaf-demo", ref)}},
		cursors: []Cursor{{Namespace: "public", SkillName: "alpha", Target: "oaf-demo", State: stateApplied, AppliedName: "alpha", ResolvedVersion: "0.9.0"}},
	}
	writer := &fakeBatchWriter{}
	cfg := testConfig()
	cfg.Apply = true
	cfg.Evict = true
	cfg.Allowlist = []string{"*"}
	syncer, _ := newRoundSyncer(cfg, proxy, control, writer)
	report, err := syncer.RunOnce(context.Background())
	if err != nil {
		t.Fatalf("transient proxy failure must not fail the round: %v", err)
	}
	if report.Failed != 1 {
		t.Fatalf("report failed = %d, want 1", report.Failed)
	}
	if len(control.upsertCalls) != 0 {
		t.Fatalf("transient failure must not write cursors, got %+v", control.upsertCalls)
	}
	if len(writer.deletes) != 0 || len(writer.batches) != 0 {
		t.Fatalf("transient failure must not write to targets: %+v %+v", writer.deletes, writer.batches)
	}
	text := syncer.metrics.Render()
	if !strings.Contains(text, `nacos_skill_sync_upstream_total{result="error"} 1`) {
		t.Fatalf("metrics missing error upstream result: %s", text)
	}
}

func TestRunOnceLogsNeverContainPassword(t *testing.T) {
	ref := SkillRef{Name: "alpha", Version: "1.0.0", Mode: modeApply}
	leaky := &TransientError{Code: "403", Message: "login failed for s3cr3t-pass"}
	proxy := &fakeProxyClient{detailErrors: map[string]error{"public|alpha": leaky}}
	control := &fakeControlClient{targets: TargetsResponse{Targets: []Target{testTarget("oaf-demo", ref)}}}
	writer := &fakeBatchWriter{}
	cfg := testConfig()
	cfg.Apply = true
	cfg.Allowlist = []string{"*"}
	syncer, buffer := newRoundSyncer(cfg, proxy, control, writer)
	if _, err := syncer.RunOnce(context.Background()); err != nil {
		t.Fatalf("run once: %v", err)
	}
	if strings.Contains(buffer.String(), "s3cr3t-pass") {
		t.Fatalf("log buffer leaked password: %s", buffer.String())
	}
	if !strings.Contains(buffer.String(), "***") {
		t.Fatalf("log buffer missing redaction marker: %s", buffer.String())
	}
}

func TestRunOnceMetricsCoverRoundOutcome(t *testing.T) {
	refs := []SkillRef{{Name: "alpha", Version: "1.0.0", Mode: modeApply}}
	proxy := &fakeProxyClient{
		details:   map[string]SkillDetail{"public|alpha": onlineDetail("1.0.0")},
		downloads: map[string]ZipResult{"public|alpha": zipResultFor(t, "1.0.0")},
	}
	control := &fakeControlClient{targets: TargetsResponse{Targets: []Target{testTarget("oaf-demo", refs...)}}}
	writer := &fakeBatchWriter{}
	cfg := testConfig()
	cfg.Apply = true
	cfg.Allowlist = []string{"oaf-demo/alpha"}
	syncer, _ := newRoundSyncer(cfg, proxy, control, writer)
	report, err := syncer.RunOnce(context.Background())
	if err != nil {
		t.Fatalf("run once: %v", err)
	}
	if report.Pushed != 1 || report.Batches != 1 || report.Targets != 1 || report.Skills != 1 {
		t.Fatalf("report = %+v", report)
	}
	text := syncer.metrics.Render()
	expected := []string{
		"nacos_skill_sync_targets 1",
		`nacos_skill_sync_skill_total{action="pushed"} 1`,
		`nacos_skill_sync_batch_total{service="oaf-demo",result="ok"} 1`,
		`nacos_skill_sync_upstream_total{result="ok"} 2`,
		`nacos_skill_sync_cycle_total{result="ok"} 1`,
	}
	for _, sample := range expected {
		if !strings.Contains(text, sample) {
			t.Fatalf("metrics missing %q:\n%s", sample, text)
		}
	}
	if !strings.Contains(text, "nacos_skill_sync_last_success_timestamp_seconds ") {
		t.Fatalf("metrics missing last success gauge:\n%s", text)
	}
}

func TestRunOnceRoundTimeoutAbortsWithoutCursorWrites(t *testing.T) {
	proxy := &fakeProxyClient{detailBlock: true}
	control := &fakeControlClient{targets: TargetsResponse{Targets: []Target{testTarget("oaf-demo", SkillRef{Name: "alpha", Version: "1.0.0", Mode: modeApply})}}}
	writer := &fakeBatchWriter{}
	cfg := testConfig()
	cfg.Apply = true
	cfg.Allowlist = []string{"*"}
	cfg.RoundTimeout = 40 * time.Millisecond
	syncer, buffer := newRoundSyncer(cfg, proxy, control, writer)
	report, err := syncer.RunOnce(context.Background())
	if !errors.Is(err, context.DeadlineExceeded) {
		t.Fatalf("want deadline exceeded, got %v (report=%+v)", err, report)
	}
	if len(control.upsertCalls) != 0 {
		t.Fatalf("round timeout must skip cursor upsert, got %+v", control.upsertedRows())
	}
	text := syncer.metrics.Render()
	if !strings.Contains(text, `nacos_skill_sync_cycle_total{result="error"} 1`) {
		t.Fatalf("metrics missing error cycle:\n%s", text)
	}
	if strings.Contains(text, `nacos_skill_sync_cycle_total{result="ok"}`) {
		t.Fatalf("round timeout must not count as ok cycle:\n%s", text)
	}
	if hasMetricSample(text, "nacos_skill_sync_last_success_timestamp_seconds") {
		t.Fatalf("round timeout must not refresh last success:\n%s", text)
	}
	if !strings.Contains(buffer.String(), "action=round_aborted") {
		t.Fatalf("logs missing round_aborted: %s", buffer.String())
	}
}

func hasMetricSample(text, name string) bool {
	for _, line := range strings.Split(text, "\n") {
		if strings.HasPrefix(line, name+" ") {
			return true
		}
	}
	return false
}
