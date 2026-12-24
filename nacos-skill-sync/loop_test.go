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
	"sort"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

const testProxySecret = "s3cr3t" + "-pass"

func discardLogger() *log.Logger { return log.New(io.Discard, "", 0) }

type fakeProxyClient struct {
	details         map[string]SkillDetail
	detailErrors    map[string]error
	downloads       map[string]ZipResult
	downloadErrors  map[string]error
	lists           map[string][]SkillDetail
	listPages       map[string][]SkillListPage
	listErrors      map[string]error
	listPageSizeCap int
	detailCalls     int
	downloadCalls   int
	listCalls       int
	namespaces      []string
	downloadKeys    []string
	detailBlock     bool
	listBlock       bool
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

func (f *fakeProxyClient) List(ctx context.Context, namespace string, pageNo, pageSize int) (SkillListPage, error) {
	f.listCalls++
	if f.listBlock {
		<-ctx.Done()
		return SkillListPage{}, ctx.Err()
	}
	if err := f.listErrors[namespace]; err != nil {
		return SkillListPage{}, err
	}
	if pages, ok := f.listPages[namespace]; ok {
		for _, page := range pages {
			if page.PageNo == pageNo {
				return page, nil
			}
		}
		expected := 0
		size := 0
		if len(pages) > 0 {
			expected = pages[0].Total
			size = pages[0].PageSize
		}
		return SkillListPage{Total: expected, PageNo: pageNo, PageSize: size, Skills: []SkillDetail{}}, nil
	}
	items, ok := f.lists[namespace]
	if !ok {
		items = f.derivedList(namespace)
	}
	if f.listPageSizeCap > 0 && pageSize > f.listPageSizeCap {
		pageSize = f.listPageSizeCap
	}
	total := len(items)
	start := (pageNo - 1) * pageSize
	if start > total {
		start = total
	}
	end := start + pageSize
	if end > total {
		end = total
	}
	skills := append([]SkillDetail{}, items[start:end]...)
	if skills == nil {
		skills = []SkillDetail{}
	}
	return SkillListPage{Total: total, PageNo: pageNo, PageSize: pageSize, Skills: skills}, nil
}

func (f *fakeProxyClient) derivedList(namespace string) []SkillDetail {
	prefix := namespace + "|"
	names := map[string]bool{}
	for key := range f.details {
		if strings.HasPrefix(key, prefix) {
			names[strings.TrimPrefix(key, prefix)] = true
		}
	}
	for key := range f.detailErrors {
		if strings.HasPrefix(key, prefix) {
			names[strings.TrimPrefix(key, prefix)] = true
		}
	}
	out := make([]SkillDetail, 0, len(names))
	for name := range names {
		detail, ok := f.details[prefix+name]
		if !ok {
			out = append(out, SkillDetail{Name: name, Enable: true, Labels: map[string]string{}})
			continue
		}
		item := detail
		item.Versions = nil
		if item.Labels == nil {
			item.Labels = map[string]string{}
		}
		out = append(out, item)
	}
	sort.Slice(out, func(i, j int) bool { return out[i].Name < out[j].Name })
	return out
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
	out := RuntimeResponse{SchemaVersion: 2, Targets: f.targets.Targets}
	if f.runtime != nil {
		out = *f.runtime
		if out.Targets == nil {
			out.Targets = []Target{}
		}
		for i := range out.Sources {
			if out.Sources[i].Targets == nil {
				out.Sources[i].Targets = []Target{}
			}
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
	if len(f.pushErrors) > 0 {
		err := f.pushErrors[0]
		f.pushErrors = f.pushErrors[1:]
		return BatchResult{}, err
	}
	f.batches = append(f.batches, append([]ZipFile{}, zips...))
	result := f.result
	if result.Revision == 0 {
		result.Revision = 1
	}
	if result.Count == 0 {
		result.Count = len(zips)
	}
	return result, nil
}

func (f *fakeBatchWriter) DeleteSkill(ctx context.Context, baseURL, appliedName string) error {
	if f.deleteErr != nil {
		return f.deleteErr
	}
	f.deletes = append(f.deletes, appliedName)
	return nil
}

func testConfig() Config {
	return Config{
		Namespace:     "public",
		MaxBatch:      defaultMaxBatch,
		MaxBatchBytes: defaultMaxBatchBytes,
		MaxZipBytes:   defaultMaxZipBytes,
		ProxyTimeout:  defaultProxyTimeout,
		RoundTimeout:  5 * time.Second,
		ProxyPassword: testProxySecret,
	}
}

func testTarget(service string) Target {
	return Target{
		Service:     service,
		ShortName:   strings.TrimPrefix(service, "oaf-"),
		BaseURL:     httpURL(service + "-svc.test.svc.cluster.local:8100"),
		StorageType: storageTypeS3,
		SyncEnabled: true,
	}
}

func onlineDetail(version string) SkillDetail {
	return SkillDetail{
		Name:     "alpha",
		Enable:   true,
		Labels:   map[string]string{latestLabelName: version},
		Versions: []VersionInfo{{Version: version, Status: versionStatusOnline}},
	}
}

func listItem(name, latest string) SkillDetail {
	labels := map[string]string{}
	if latest != "" {
		labels[latestLabelName] = latest
	}
	return SkillDetail{Name: name, Enable: true, Labels: labels}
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
	syncer.proxy = proxy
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
				"schemaVersion": 2,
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

func TestMetricsRenderListsAllFifteenMetrics(t *testing.T) {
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
	metrics.Discovered(7)
	metrics.Sources(2)
	metrics.SourceRound(sourceRoundOK)
	metrics.SourceInvalid(sourceReasonConfigInvalid)
	metrics.ConflictTotal()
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
		"nacos_skill_sync_discovered",
		"nacos_skill_sync_sources",
		"nacos_skill_sync_source_rounds_total",
		"nacos_skill_sync_source_invalid_total",
		"nacos_skill_sync_conflict_total",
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
	if !strings.Contains(text, "nacos_skill_sync_discovered 7") {
		t.Fatalf("rendered metrics missing discovered gauge:\n%s", text)
	}
	if !strings.Contains(text, "nacos_skill_sync_sources 2") {
		t.Fatalf("rendered metrics missing sources gauge:\n%s", text)
	}
	if !strings.Contains(text, `nacos_skill_sync_source_rounds_total{result="ok"} 1`) {
		t.Fatalf("rendered metrics missing source rounds counter:\n%s", text)
	}
	if !strings.Contains(text, `nacos_skill_sync_source_invalid_total{reason="config_invalid"} 1`) {
		t.Fatalf("rendered metrics missing source invalid counter:\n%s", text)
	}
	if !strings.Contains(text, "nacos_skill_sync_conflict_total 1") {
		t.Fatalf("rendered metrics missing conflict counter:\n%s", text)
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
	for _, result := range []string{"ok", "not_found", "auth", "config", "retry", "error", "disabled", "version_missing", "version_not_online", "name_conflict"} {
		metrics.UpstreamTotal(result)
	}
	for _, reason := range []string{"not_s3", "unreachable", "read_only"} {
		metrics.TargetUnavailable(reason)
	}
	metrics.BatchTotal("oaf-demo", "ok")
	metrics.BatchTotal("oaf-demo", "failed")
	metrics.CycleTotal("ok")
	metrics.CycleTotal("error")
	metrics.CycleTotal(cycleResultPartial)
	text := metrics.Render()
	expectedSamples := []string{
		`nacos_skill_sync_skill_total{action="blocked"} 1`,
		`nacos_skill_sync_skill_total{action="would_push"} 1`,
		`nacos_skill_sync_upstream_total{result="version_not_online"} 1`,
		`nacos_skill_sync_upstream_total{result="disabled"} 1`,
		`nacos_skill_sync_upstream_total{result="name_conflict"} 1`,
		`nacos_skill_sync_target_unavailable_total{reason="read_only"} 1`,
		`nacos_skill_sync_batch_total{service="oaf-demo",result="failed"} 1`,
		`nacos_skill_sync_cycle_total{result="error"} 1`,
		`nacos_skill_sync_cycle_total{result="partial"} 1`,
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
	env[envProxyPassword] = testProxySecret
	env[envProxyUsername] = "reader-ro"
	if code := runWith(envGetter(env)); code != 0 {
		t.Fatalf("exit code = %d, want 0", code)
	}
	content, err := os.ReadFile(logPath)
	if err != nil {
		t.Fatalf("read log: %v", err)
	}
	text := string(content)
	if strings.Contains(text, testProxySecret) {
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
	if proxy.listCalls != 1 {
		t.Fatalf("list calls = %d, want 1", proxy.listCalls)
	}
	text := syncer.metrics.Render()
	if !strings.Contains(text, "nacos_skill_sync_discovered 0") {
		t.Fatalf("metrics missing discovered gauge: %s", text)
	}
}

func TestRoundSyncsAllDiscoveredSkills(t *testing.T) {
	proxy := &fakeProxyClient{
		lists: map[string][]SkillDetail{"public": {
			listItem("alpha", "1.0.0"),
			listItem("beta", "1.0.0"),
		}},
		details: map[string]SkillDetail{
			"public|alpha": onlineDetail("1.0.0"),
			"public|beta":  {Name: "beta", Enable: true, Labels: map[string]string{latestLabelName: "1.0.0"}, Versions: []VersionInfo{{Version: "1.0.0", Status: versionStatusOnline}}},
		},
		downloads: map[string]ZipResult{
			"public|alpha": zipResultFor(t, "1.0.0"),
			"public|beta":  zipResultFor(t, "1.0.0"),
		},
	}
	control := &fakeControlClient{targets: TargetsResponse{Targets: []Target{testTarget("oaf-demo")}}}
	writer := &fakeBatchWriter{}
	cfg := testConfig()
	cfg.Apply = true
	cfg.Allowlist = []string{"*"}
	syncer, _ := newRoundSyncer(cfg, proxy, control, writer)
	report, err := syncer.RunOnce(context.Background())
	if err != nil {
		t.Fatalf("run once: %v", err)
	}
	if report.Skills != 2 || report.Pushed != 2 || report.Batches != 1 || report.Discovered != 2 {
		t.Fatalf("report = %+v, want 2 skills pushed in one batch", report)
	}
	rows := control.upsertedRows()
	if len(rows) != 2 {
		t.Fatalf("rows = %+v, want 2 applied cursors", rows)
	}
	for _, row := range rows {
		if row.State != stateApplied || row.Namespace != "public" {
			t.Fatalf("row = %+v, want applied in public", row)
		}
	}
}

func TestRoundHitFastPathSkipsDetail(t *testing.T) {
	proxy := &fakeProxyClient{
		lists: map[string][]SkillDetail{"public": {listItem("alpha", "1.0.0")}},
	}
	control := &fakeControlClient{
		targets: TargetsResponse{Targets: []Target{testTarget("oaf-demo")}},
		cursors: []Cursor{{Namespace: "public", SkillName: "alpha", Target: "oaf-demo", State: stateApplied, ResolvedVersion: "1.0.0", AppliedVersion: "1.0.0", AppliedName: "alpha"}},
	}
	writer := &fakeBatchWriter{}
	cfg := testConfig()
	cfg.Apply = true
	cfg.Allowlist = []string{"*"}
	syncer, _ := newRoundSyncer(cfg, proxy, control, writer)
	report, err := syncer.RunOnce(context.Background())
	if err != nil {
		t.Fatalf("run once: %v", err)
	}
	if report.Hits != 1 || report.Pushed != 0 {
		t.Fatalf("report = %+v, want one hit", report)
	}
	if proxy.detailCalls != 0 {
		t.Fatalf("fast path must not call Detail, calls = %d", proxy.detailCalls)
	}
	if len(control.upsertCalls) != 0 {
		t.Fatalf("hit must not write cursors, got %+v", control.upsertCalls)
	}
}

func TestRoundHitFastPathSkippedWhenLatestChanged(t *testing.T) {
	proxy := &fakeProxyClient{
		lists: map[string][]SkillDetail{"public": {listItem("alpha", "2.0.0")}},
		details: map[string]SkillDetail{
			"public|alpha": {Name: "alpha", Enable: true, Labels: map[string]string{latestLabelName: "2.0.0"}, Versions: []VersionInfo{{Version: "1.0.0", Status: versionStatusOnline}, {Version: "2.0.0", Status: versionStatusOnline}}},
		},
		downloads: map[string]ZipResult{"public|alpha": zipResultFor(t, "2.0.0")},
	}
	control := &fakeControlClient{
		targets: TargetsResponse{Targets: []Target{testTarget("oaf-demo")}},
		cursors: []Cursor{{Namespace: "public", SkillName: "alpha", Target: "oaf-demo", State: stateApplied, ResolvedVersion: "1.0.0", AppliedVersion: "1.0.0", AppliedName: "alpha"}},
	}
	writer := &fakeBatchWriter{}
	cfg := testConfig()
	cfg.Apply = true
	cfg.Allowlist = []string{"*"}
	syncer, _ := newRoundSyncer(cfg, proxy, control, writer)
	report, err := syncer.RunOnce(context.Background())
	if err != nil {
		t.Fatalf("run once: %v", err)
	}
	if proxy.detailCalls != 1 {
		t.Fatalf("changed latest must trigger Detail, calls = %d", proxy.detailCalls)
	}
	if report.Pushed != 1 || report.Hits != 0 {
		t.Fatalf("report = %+v, want pushed", report)
	}
	if proxy.downloadKeys[0] != "public|alpha" {
		t.Fatalf("download key = %q", proxy.downloadKeys[0])
	}
}

func TestRoundDisabledBlocksWithoutDetail(t *testing.T) {
	disabled := listItem("alpha", "1.0.0")
	disabled.Enable = false
	proxy := &fakeProxyClient{lists: map[string][]SkillDetail{"public": {disabled}}}
	control := &fakeControlClient{
		targets: TargetsResponse{Targets: []Target{testTarget("oaf-demo")}},
		cursors: []Cursor{{Namespace: "public", SkillName: "alpha", Target: "oaf-demo", State: stateApplied, ResolvedVersion: "0.9.0", AppliedVersion: "1.0.0", AppliedName: "alpha"}},
	}
	writer := &fakeBatchWriter{}
	cfg := testConfig()
	cfg.Apply = true
	cfg.Allowlist = []string{"*"}
	syncer, _ := newRoundSyncer(cfg, proxy, control, writer)
	report, err := syncer.RunOnce(context.Background())
	if err != nil {
		t.Fatalf("run once: %v", err)
	}
	if report.Blocked != 1 || report.BlockedDisabled != 1 || report.Pushed != 0 {
		t.Fatalf("report = %+v, want one blocked disabled", report)
	}
	if proxy.detailCalls != 0 {
		t.Fatalf("disabled list item must not call Detail, calls = %d", proxy.detailCalls)
	}
	if len(control.upsertCalls) != 0 {
		t.Fatalf("blocked item must not write cursors, got %+v", control.upsertCalls)
	}
	text := syncer.metrics.Render()
	if !strings.Contains(text, `nacos_skill_sync_upstream_total{result="disabled"} 1`) {
		t.Fatalf("metrics missing disabled result: %s", text)
	}
	if !strings.Contains(text, `nacos_skill_sync_skill_total{action="blocked"} 1`) {
		t.Fatalf("metrics missing blocked action: %s", text)
	}
}

func TestRoundDetail20004IsFailureNotEvict(t *testing.T) {
	proxy := &fakeProxyClient{
		lists:        map[string][]SkillDetail{"public": {listItem("alpha", "1.0.0")}},
		detailErrors: map[string]error{"public|alpha": ErrUpstreamNotFound},
	}
	control := &fakeControlClient{
		targets: TargetsResponse{Targets: []Target{testTarget("oaf-demo")}},
		cursors: []Cursor{{Namespace: "public", SkillName: "alpha", Target: "oaf-demo", State: stateApplied, ResolvedVersion: "0.9.0", AppliedVersion: "1.0.0", AppliedName: "alpha-platform"}},
	}
	writer := &fakeBatchWriter{}
	cfg := testConfig()
	cfg.Apply = true
	cfg.Evict = true
	cfg.Allowlist = []string{"*"}
	syncer, _ := newRoundSyncer(cfg, proxy, control, writer)
	report, err := syncer.RunOnce(context.Background())
	if err != nil {
		t.Fatalf("run once: %v", err)
	}
	if report.Failed != 1 || report.UpstreamGone != 0 || report.Pushed != 0 {
		t.Fatalf("report = %+v, want one failed without upstream gone", report)
	}
	if len(writer.deletes) != 0 {
		t.Fatalf("Detail 20004 must not trigger delete, got %+v", writer.deletes)
	}
	if len(control.upsertCalls) != 0 {
		t.Fatalf("Detail 20004 must not write cursors, got %+v", control.upsertCalls)
	}
	text := syncer.metrics.Render()
	if !strings.Contains(text, `nacos_skill_sync_upstream_total{result="error"} 1`) {
		t.Fatalf("metrics missing error result: %s", text)
	}
	if !strings.Contains(text, `nacos_skill_sync_skill_total{action="push_failed"} 1`) {
		t.Fatalf("metrics missing push_failed action: %s", text)
	}
}

func TestRoundAbsentSkillMarksUpstreamMissing(t *testing.T) {
	proxy := &fakeProxyClient{lists: map[string][]SkillDetail{"public": {}}}
	control := &fakeControlClient{
		targets: TargetsResponse{Targets: []Target{testTarget("oaf-demo")}},
		cursors: []Cursor{{Namespace: "public", SkillName: "alpha", Target: "oaf-demo", State: stateApplied, ResolvedVersion: "1.0.0", AppliedVersion: "1.0.0", AppliedName: "alpha-platform"}},
	}
	writer := &fakeBatchWriter{}
	cfg := testConfig()
	cfg.Apply = true
	cfg.Evict = false
	cfg.Allowlist = []string{"*"}
	syncer, _ := newRoundSyncer(cfg, proxy, control, writer)
	report, err := syncer.RunOnce(context.Background())
	if err != nil {
		t.Fatalf("run once: %v", err)
	}
	if report.UpstreamGone != 1 {
		t.Fatalf("report = %+v, want one upstream gone", report)
	}
	if len(writer.deletes) != 0 {
		t.Fatalf("evict disabled must not DELETE, got %+v", writer.deletes)
	}
	rows := control.upsertedRows()
	if len(rows) != 1 || rows[0].State != stateUpstreamMissing {
		t.Fatalf("rows = %+v, want upstream_missing", rows)
	}
	text := syncer.metrics.Render()
	if !strings.Contains(text, `nacos_skill_sync_upstream_total{result="not_found"} 1`) {
		t.Fatalf("metrics missing not_found result: %s", text)
	}
	if !strings.Contains(text, `nacos_skill_sync_skill_total{action="upstream_missing"} 1`) {
		t.Fatalf("metrics missing upstream_missing action: %s", text)
	}
}

func TestRoundAbsentSkillEvictsWithGates(t *testing.T) {
	proxy := &fakeProxyClient{lists: map[string][]SkillDetail{"public": {}}}
	control := &fakeControlClient{
		targets: TargetsResponse{Targets: []Target{testTarget("oaf-demo")}},
		cursors: []Cursor{{Namespace: "public", SkillName: "alpha", Target: "oaf-demo", State: stateApplied, ResolvedVersion: "1.0.0", AppliedVersion: "1.0.0", AppliedName: "alpha-platform"}},
	}
	writer := &fakeBatchWriter{}
	cfg := testConfig()
	cfg.Apply = true
	cfg.Evict = true
	cfg.Allowlist = []string{"*"}
	syncer, _ := newRoundSyncer(cfg, proxy, control, writer)
	report, err := syncer.RunOnce(context.Background())
	if err != nil {
		t.Fatalf("run once: %v", err)
	}
	if report.UpstreamGone != 1 {
		t.Fatalf("report = %+v, want one upstream gone", report)
	}
	if len(writer.deletes) != 1 || writer.deletes[0] != "alpha-platform" {
		t.Fatalf("deletes = %+v, want platform side applied name", writer.deletes)
	}
	rows := control.upsertedRows()
	if len(rows) != 1 || rows[0].State != stateEvicted {
		t.Fatalf("rows = %+v, want evicted", rows)
	}
	text := syncer.metrics.Render()
	if !strings.Contains(text, `nacos_skill_sync_skill_total{action="evicted"} 1`) {
		t.Fatalf("metrics missing evicted action: %s", text)
	}
}

func TestRoundAbsentSkillSkipsEvictedRow(t *testing.T) {
	proxy := &fakeProxyClient{lists: map[string][]SkillDetail{"public": {}}}
	control := &fakeControlClient{
		targets: TargetsResponse{Targets: []Target{testTarget("oaf-demo")}},
		cursors: []Cursor{{Namespace: "public", SkillName: "alpha", Target: "oaf-demo", State: stateEvicted, ResolvedVersion: "1.0.0", AppliedVersion: "1.0.0", AppliedName: "alpha-platform"}},
	}
	writer := &fakeBatchWriter{}
	cfg := testConfig()
	cfg.Apply = true
	cfg.Evict = true
	cfg.Allowlist = []string{"*"}
	syncer, _ := newRoundSyncer(cfg, proxy, control, writer)
	report, err := syncer.RunOnce(context.Background())
	if err != nil {
		t.Fatalf("run once: %v", err)
	}
	if report.UpstreamGone != 0 {
		t.Fatalf("evicted row must be skipped, report = %+v", report)
	}
	if len(writer.deletes) != 0 || len(control.upsertCalls) != 0 {
		t.Fatalf("evicted row must not delete or upsert: %+v %+v", writer.deletes, control.upsertCalls)
	}
}

func TestRoundAbsentSkillSkipsWhenTargetUnavailable(t *testing.T) {
	target := testTarget("oaf-demo")
	target.StorageType = storageTypeLocal
	target.SyncEnabled = false
	proxy := &fakeProxyClient{lists: map[string][]SkillDetail{"public": {listItem("beta", "1.0.0")}}}
	control := &fakeControlClient{
		targets: TargetsResponse{Targets: []Target{target}},
		cursors: []Cursor{{Namespace: "public", SkillName: "alpha", Target: "oaf-demo", State: stateApplied, ResolvedVersion: "1.0.0", AppliedVersion: "1.0.0", AppliedName: "alpha-platform"}},
	}
	writer := &fakeBatchWriter{}
	cfg := testConfig()
	cfg.Apply = true
	cfg.Evict = true
	cfg.Allowlist = []string{"*"}
	syncer, _ := newRoundSyncer(cfg, proxy, control, writer)
	report, err := syncer.RunOnce(context.Background())
	if err != nil {
		t.Fatalf("run once: %v", err)
	}
	if report.UpstreamGone != 0 || report.SkippedNotS3 != 1 {
		t.Fatalf("report = %+v, want one skipped and no upstream gone", report)
	}
	if len(writer.deletes) != 0 || len(control.upsertCalls) != 0 {
		t.Fatalf("unavailable target must not delete or upsert: %+v %+v", writer.deletes, control.upsertCalls)
	}
}

func TestRoundListFailureAbortsRound(t *testing.T) {
	proxy := &fakeProxyClient{listErrors: map[string]error{"public": &TransientError{Code: "net", Message: "boom"}}}
	control := &fakeControlClient{
		targets: TargetsResponse{Targets: []Target{testTarget("oaf-demo")}},
		cursors: []Cursor{{Namespace: "public", SkillName: "alpha", Target: "oaf-demo", State: stateApplied, ResolvedVersion: "1.0.0", AppliedVersion: "1.0.0", AppliedName: "alpha-platform"}},
	}
	writer := &fakeBatchWriter{}
	cfg := testConfig()
	cfg.Apply = true
	cfg.Evict = true
	cfg.Allowlist = []string{"*"}
	syncer, buffer := newRoundSyncer(cfg, proxy, control, writer)
	report, err := syncer.RunOnce(context.Background())
	if err == nil {
		t.Fatalf("list failure must abort round, report = %+v", report)
	}
	if !errors.Is(err, ErrListIncomplete) {
		var transient *TransientError
		if !errors.As(err, &transient) {
			t.Fatalf("err = %v, want transient list failure preserved", err)
		}
	}
	if proxy.listCalls != 1 || proxy.detailCalls != 0 || proxy.downloadCalls != 0 {
		t.Fatalf("list failure must skip detail/download: list=%d detail=%d download=%d", proxy.listCalls, proxy.detailCalls, proxy.downloadCalls)
	}
	if len(writer.batches) != 0 || len(writer.deletes) != 0 || len(control.upsertCalls) != 0 {
		t.Fatalf("list failure must leave zero side effects: batches=%+v deletes=%+v upserts=%+v", writer.batches, writer.deletes, control.upsertCalls)
	}
	text := syncer.metrics.Render()
	if !strings.Contains(text, `nacos_skill_sync_cycle_total{result="error"} 1`) {
		t.Fatalf("metrics missing error cycle: %s", text)
	}
	if !strings.Contains(text, `nacos_skill_sync_upstream_total{result="error"} 1`) {
		t.Fatalf("metrics missing error upstream result: %s", text)
	}
	if !strings.Contains(buffer.String(), "action=list_failed") {
		t.Fatalf("logs missing list_failed: %s", buffer.String())
	}
}

func TestRoundListAuthFailureAbortsRound(t *testing.T) {
	proxy := &fakeProxyClient{listErrors: map[string]error{"public": ErrProxyAuth}}
	control := &fakeControlClient{
		targets: TargetsResponse{Targets: []Target{testTarget("oaf-demo")}},
		cursors: []Cursor{{Namespace: "public", SkillName: "alpha", Target: "oaf-demo", State: stateApplied, ResolvedVersion: "1.0.0", AppliedVersion: "1.0.0", AppliedName: "alpha"}},
	}
	writer := &fakeBatchWriter{}
	cfg := testConfig()
	cfg.Apply = true
	cfg.Allowlist = []string{"*"}
	syncer, _ := newRoundSyncer(cfg, proxy, control, writer)
	if _, err := syncer.RunOnce(context.Background()); !errors.Is(err, ErrProxyAuth) {
		t.Fatalf("want ErrProxyAuth, got %v", err)
	}
	if len(control.upsertCalls) != 0 || len(writer.deletes) != 0 {
		t.Fatalf("auth failure must leave zero side effects: %+v %+v", control.upsertCalls, writer.deletes)
	}
	text := syncer.metrics.Render()
	if !strings.Contains(text, `nacos_skill_sync_upstream_total{result="auth"} 1`) {
		t.Fatalf("metrics missing auth result: %s", text)
	}
}

func TestRoundListIncompleteDoesNotEvict(t *testing.T) {
	proxy := &fakeProxyClient{listPages: map[string][]SkillListPage{"public": {{
		Total: 174, PageNo: 1, PageSize: 100, Skills: []SkillDetail{},
	}}}}
	control := &fakeControlClient{
		targets: TargetsResponse{Targets: []Target{testTarget("oaf-demo")}},
		cursors: []Cursor{{Namespace: "public", SkillName: "alpha", Target: "oaf-demo", State: stateApplied, ResolvedVersion: "1.0.0", AppliedVersion: "1.0.0", AppliedName: "alpha-platform"}},
	}
	writer := &fakeBatchWriter{}
	cfg := testConfig()
	cfg.Apply = true
	cfg.Evict = true
	cfg.Allowlist = []string{"*"}
	syncer, buffer := newRoundSyncer(cfg, proxy, control, writer)
	if _, err := syncer.RunOnce(context.Background()); !errors.Is(err, ErrListIncomplete) {
		t.Fatalf("want ErrListIncomplete, got %v", err)
	}
	if len(writer.deletes) != 0 || len(control.upsertCalls) != 0 || len(writer.batches) != 0 {
		t.Fatalf("incomplete list must have zero side effects: deletes=%+v upserts=%+v batches=%+v", writer.deletes, control.upsertCalls, writer.batches)
	}
	if !strings.Contains(buffer.String(), "action=list_failed") {
		t.Fatalf("logs missing list_failed: %s", buffer.String())
	}
	text := syncer.metrics.Render()
	if !strings.Contains(text, `nacos_skill_sync_upstream_total{result="error"} 1`) {
		t.Fatalf("metrics missing error result: %s", text)
	}
}

func TestRoundEmptyListEvictsOnlySameNamespace(t *testing.T) {
	proxy := &fakeProxyClient{lists: map[string][]SkillDetail{"public": {}}}
	control := &fakeControlClient{
		targets: TargetsResponse{Targets: []Target{testTarget("oaf-demo")}},
		cursors: []Cursor{
			{Namespace: "public", SkillName: "alpha", Target: "oaf-demo", State: stateApplied, ResolvedVersion: "1.0.0", AppliedVersion: "1.0.0", AppliedName: "alpha-platform"},
			{Namespace: "other-ns", SkillName: "alpha", Target: "oaf-demo", State: stateApplied, ResolvedVersion: "1.0.0", AppliedVersion: "1.0.0", AppliedName: "alpha-platform"},
		},
	}
	writer := &fakeBatchWriter{}
	cfg := testConfig()
	cfg.Apply = true
	cfg.Evict = true
	cfg.Allowlist = []string{"*"}
	syncer, _ := newRoundSyncer(cfg, proxy, control, writer)
	report, err := syncer.RunOnce(context.Background())
	if err != nil {
		t.Fatalf("run once: %v", err)
	}
	if report.UpstreamGone != 1 {
		t.Fatalf("report = %+v, want only same-namespace row evicted", report)
	}
	if len(writer.deletes) != 1 || writer.deletes[0] != "alpha-platform" {
		t.Fatalf("deletes = %+v, want one", writer.deletes)
	}
	rows := control.upsertedRows()
	if len(rows) != 1 || rows[0].Namespace != "public" || rows[0].State != stateEvicted {
		t.Fatalf("rows = %+v, want only public evicted", rows)
	}
}

func TestRoundEvictBurstLimitRefuses(t *testing.T) {
	proxy := &fakeProxyClient{lists: map[string][]SkillDetail{"public": {}}}
	cursors := make([]Cursor, 0, 51)
	for i := 0; i < 51; i++ {
		name := "skill-" + strconv.Itoa(i)
		cursors = append(cursors, Cursor{Namespace: "public", SkillName: name, Target: "oaf-demo", State: stateApplied, ResolvedVersion: "1.0.0", AppliedVersion: "1.0.0", AppliedName: name})
	}
	control := &fakeControlClient{
		targets: TargetsResponse{Targets: []Target{testTarget("oaf-demo")}},
		cursors: cursors,
	}
	writer := &fakeBatchWriter{}
	cfg := testConfig()
	cfg.Apply = true
	cfg.Evict = true
	cfg.Allowlist = []string{"*"}
	syncer, buffer := newRoundSyncer(cfg, proxy, control, writer)
	report, err := syncer.RunOnce(context.Background())
	if err != nil {
		t.Fatalf("run once: %v", err)
	}
	if report.UpstreamGone != 0 {
		t.Fatalf("burst must refuse all evictions, report = %+v", report)
	}
	if len(writer.deletes) != 0 || len(control.upsertCalls) != 0 {
		t.Fatalf("burst must leave zero deletes/upserts: %+v %+v", writer.deletes, control.upsertCalls)
	}
	logText := buffer.String()
	if !strings.Contains(logText, "action=evict_refused") || !strings.Contains(logText, "gateReason=evict_burst_limit") || !strings.Contains(logText, "count=51") {
		t.Fatalf("logs missing evict_refused detail: %s", logText)
	}
}

func TestRoundListNotFoundRecordsError(t *testing.T) {
	proxy := &fakeProxyClient{listErrors: map[string]error{"public": ErrUpstreamNotFound}}
	control := &fakeControlClient{
		targets: TargetsResponse{Targets: []Target{testTarget("oaf-demo")}},
		cursors: []Cursor{{Namespace: "public", SkillName: "alpha", Target: "oaf-demo", State: stateApplied, ResolvedVersion: "1.0.0", AppliedVersion: "1.0.0", AppliedName: "alpha-platform"}},
	}
	writer := &fakeBatchWriter{}
	cfg := testConfig()
	cfg.Apply = true
	cfg.Evict = true
	cfg.Allowlist = []string{"*"}
	syncer, buffer := newRoundSyncer(cfg, proxy, control, writer)
	report, err := syncer.RunOnce(context.Background())
	if err == nil {
		t.Fatalf("list 20004 must abort round, report = %+v", report)
	}
	if !errors.Is(err, ErrUpstreamNotFound) {
		t.Fatalf("err = %v, want ErrUpstreamNotFound preserved", err)
	}
	if len(writer.batches) != 0 || len(writer.deletes) != 0 || len(control.upsertCalls) != 0 {
		t.Fatalf("list 20004 must leave zero side effects: batches=%+v deletes=%+v upserts=%+v", writer.batches, writer.deletes, control.upsertCalls)
	}
	text := syncer.metrics.Render()
	if !strings.Contains(text, `nacos_skill_sync_upstream_total{result="error"} 1`) {
		t.Fatalf("metrics missing error result: %s", text)
	}
	if strings.Contains(text, `nacos_skill_sync_upstream_total{result="not_found"}`) {
		t.Fatalf("list 20004 must not be recorded as not_found: %s", text)
	}
	if !strings.Contains(buffer.String(), "action=list_failed") {
		t.Fatalf("logs missing list_failed: %s", buffer.String())
	}
}

func TestRoundListFailureResetsDiscoveredGauge(t *testing.T) {
	proxy := &fakeProxyClient{
		lists:   map[string][]SkillDetail{"public": {listItem("alpha", "1.0.0"), listItem("beta", "1.0.0")}},
		details: map[string]SkillDetail{"public|alpha": onlineDetail("1.0.0")},
	}
	control := &fakeControlClient{targets: TargetsResponse{Targets: []Target{testTarget("oaf-demo")}}}
	writer := &fakeBatchWriter{}
	cfg := testConfig()
	syncer, _ := newRoundSyncer(cfg, proxy, control, writer)
	if _, err := syncer.RunOnce(context.Background()); err != nil {
		t.Fatalf("first round: %v", err)
	}
	if text := syncer.metrics.Render(); !strings.Contains(text, "nacos_skill_sync_discovered 2") {
		t.Fatalf("first round gauge missing: %s", text)
	}
	proxy.listErrors = map[string]error{"public": &TransientError{Code: "500", Message: "boom"}}
	if _, err := syncer.RunOnce(context.Background()); err == nil {
		t.Fatal("second round list failure must return error")
	}
	text := syncer.metrics.Render()
	if !strings.Contains(text, "nacos_skill_sync_discovered 0") {
		t.Fatalf("failed round must reset discovered gauge to 0: %s", text)
	}
}

func TestRoundEvictBurstAllowsExactlyFifty(t *testing.T) {
	proxy := &fakeProxyClient{lists: map[string][]SkillDetail{"public": {}}}
	cursors := make([]Cursor, 0, 50)
	for i := 0; i < 50; i++ {
		name := "skill-" + strconv.Itoa(i)
		cursors = append(cursors, Cursor{Namespace: "public", SkillName: name, Target: "oaf-demo", State: stateApplied, ResolvedVersion: "1.0.0", AppliedVersion: "1.0.0", AppliedName: name})
	}
	control := &fakeControlClient{
		targets: TargetsResponse{Targets: []Target{testTarget("oaf-demo")}},
		cursors: cursors,
	}
	writer := &fakeBatchWriter{}
	cfg := testConfig()
	cfg.Apply = true
	cfg.Evict = true
	cfg.Allowlist = []string{"*"}
	syncer, buffer := newRoundSyncer(cfg, proxy, control, writer)
	report, err := syncer.RunOnce(context.Background())
	if err != nil {
		t.Fatalf("run once: %v", err)
	}
	if report.UpstreamGone != 50 {
		t.Fatalf("report = %+v, want 50 upstream_gone candidates", report)
	}
	if len(writer.deletes) != 50 {
		t.Fatalf("deletes = %d, want 50 at the burst boundary", len(writer.deletes))
	}
	rows := control.upsertedRows()
	if len(rows) != 50 {
		t.Fatalf("rows = %d, want 50 evicted cursors", len(rows))
	}
	for _, row := range rows {
		if row.State != stateEvicted {
			t.Fatalf("row = %+v, want evicted", row)
		}
	}
	if strings.Contains(buffer.String(), "action=evict_refused") {
		t.Fatalf("boundary of 50 candidates must not refuse: %s", buffer.String())
	}
}

func TestRoundEvictBurstRefusesFiftyOne(t *testing.T) {
	proxy := &fakeProxyClient{lists: map[string][]SkillDetail{"public": {}}}
	cursors := make([]Cursor, 0, 51)
	for i := 0; i < 51; i++ {
		name := "skill-" + strconv.Itoa(i)
		cursors = append(cursors, Cursor{Namespace: "public", SkillName: name, Target: "oaf-demo", State: stateApplied, ResolvedVersion: "1.0.0", AppliedVersion: "1.0.0", AppliedName: name})
	}
	control := &fakeControlClient{
		targets: TargetsResponse{Targets: []Target{testTarget("oaf-demo")}},
		cursors: cursors,
	}
	writer := &fakeBatchWriter{}
	cfg := testConfig()
	cfg.Apply = true
	cfg.Evict = true
	cfg.Allowlist = []string{"*"}
	syncer, buffer := newRoundSyncer(cfg, proxy, control, writer)
	report, err := syncer.RunOnce(context.Background())
	if err != nil {
		t.Fatalf("run once: %v", err)
	}
	if report.UpstreamGone != 0 || len(writer.deletes) != 0 || len(control.upsertCalls) != 0 {
		t.Fatalf("51 candidates must be refused with zero deletes/upserts: report=%+v deletes=%+v upserts=%+v", report, writer.deletes, control.upsertCalls)
	}
	if !strings.Contains(buffer.String(), "action=evict_refused") || !strings.Contains(buffer.String(), "count=51") {
		t.Fatalf("logs missing evict_refused count=51: %s", buffer.String())
	}
}

func TestRoundMultiTargetSharesDetailCache(t *testing.T) {
	proxy := &fakeProxyClient{
		lists: map[string][]SkillDetail{"public": {listItem("alpha", "1.0.0")}},
		details: map[string]SkillDetail{
			"public|alpha": onlineDetail("1.0.0"),
		},
		downloads: map[string]ZipResult{"public|alpha": zipResultFor(t, "1.0.0")},
	}
	control := &fakeControlClient{
		targets: TargetsResponse{Targets: []Target{testTarget("oaf-b"), testTarget("oaf-a")}},
	}
	writer := &fakeBatchWriter{}
	cfg := testConfig()
	cfg.Apply = true
	cfg.Allowlist = []string{"*"}
	syncer, _ := newRoundSyncer(cfg, proxy, control, writer)
	report, err := syncer.RunOnce(context.Background())
	if err != nil {
		t.Fatalf("run once: %v", err)
	}
	if proxy.listCalls != 1 {
		t.Fatalf("list calls = %d, want 1 shared across targets", proxy.listCalls)
	}
	if proxy.detailCalls != 1 {
		t.Fatalf("detail calls = %d, want 1 cached across targets", proxy.detailCalls)
	}
	if proxy.downloadCalls != 2 {
		t.Fatalf("download calls = %d, want 2 (one per target)", proxy.downloadCalls)
	}
	if report.Pushed != 2 || report.Batches != 2 {
		t.Fatalf("report = %+v, want 2 pushed batches", report)
	}
	rows := control.upsertedRows()
	if len(rows) != 2 {
		t.Fatalf("rows = %+v, want two target cursors", rows)
	}
}

func TestRoundDiscoveredMetricAndLog(t *testing.T) {
	proxy := &fakeProxyClient{
		lists: map[string][]SkillDetail{"public": {
			listItem("alpha", "1.0.0"),
			listItem("beta", "1.0.0"),
			listItem("gamma", "1.0.0"),
		}},
		listPageSizeCap: 2,
	}
	control := &fakeControlClient{targets: TargetsResponse{Targets: []Target{testTarget("oaf-demo")}}}
	writer := &fakeBatchWriter{}
	cfg := testConfig()
	syncer, buffer := newRoundSyncer(cfg, proxy, control, writer)
	report, err := syncer.RunOnce(context.Background())
	if err != nil {
		t.Fatalf("run once: %v", err)
	}
	if report.Discovered != 3 {
		t.Fatalf("report = %+v, want discovered 3", report)
	}
	if proxy.listCalls != 2 {
		t.Fatalf("list calls = %d, want 2 pages", proxy.listCalls)
	}
	text := syncer.metrics.Render()
	if !strings.Contains(text, "nacos_skill_sync_discovered 3") {
		t.Fatalf("metrics missing discovered gauge: %s", text)
	}
	if !strings.Contains(buffer.String(), "action=skills_discovered") || !strings.Contains(buffer.String(), "count=3") || !strings.Contains(buffer.String(), "pages=2") {
		t.Fatalf("logs missing skills_discovered: %s", buffer.String())
	}
	if !strings.Contains(buffer.String(), "action=round_summary") || !strings.Contains(buffer.String(), "discovered=3") {
		t.Fatalf("logs missing round_summary discovered: %s", buffer.String())
	}
}

func TestRunOnceAbortsRoundOnProxyAuthAndSkipsCursorUpsert(t *testing.T) {
	proxy := &fakeProxyClient{
		lists:        map[string][]SkillDetail{"public": {listItem("alpha", "1.0.0")}},
		detailErrors: map[string]error{"public|alpha": ErrProxyAuth},
	}
	control := &fakeControlClient{targets: TargetsResponse{Targets: []Target{testTarget("oaf-demo")}}}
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
	if strings.Contains(buffer.String(), testProxySecret) {
		t.Fatalf("log leaked password: %s", buffer.String())
	}
}

func TestRunOnceAbortsRoundOnProxyConfigAndNeverEvicts(t *testing.T) {
	proxy := &fakeProxyClient{
		lists:        map[string][]SkillDetail{"public": {listItem("alpha", "1.0.0")}},
		detailErrors: map[string]error{"public|alpha": ErrProxyConfig},
	}
	control := &fakeControlClient{
		targets: TargetsResponse{Targets: []Target{testTarget("oaf-demo")}},
		cursors: []Cursor{{Namespace: "public", SkillName: "alpha", Target: "oaf-demo", State: stateApplied, ResolvedVersion: "0.9.0", AppliedName: "alpha"}},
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
	transient := &TransientError{Code: "net", Message: "dial tcp: connection refused"}
	proxy := &fakeProxyClient{
		lists:        map[string][]SkillDetail{"public": {listItem("alpha", "1.0.0")}},
		detailErrors: map[string]error{"public|alpha": transient},
	}
	control := &fakeControlClient{
		targets: TargetsResponse{Targets: []Target{testTarget("oaf-demo")}},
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
	leaky := &TransientError{Code: "403", Message: "login failed for " + testProxySecret}
	proxy := &fakeProxyClient{
		lists:        map[string][]SkillDetail{"public": {listItem("alpha", "1.0.0")}},
		detailErrors: map[string]error{"public|alpha": leaky},
	}
	control := &fakeControlClient{targets: TargetsResponse{Targets: []Target{testTarget("oaf-demo")}}}
	writer := &fakeBatchWriter{}
	cfg := testConfig()
	cfg.Apply = true
	cfg.Allowlist = []string{"*"}
	syncer, buffer := newRoundSyncer(cfg, proxy, control, writer)
	if _, err := syncer.RunOnce(context.Background()); err != nil {
		t.Fatalf("run once: %v", err)
	}
	if strings.Contains(buffer.String(), testProxySecret) {
		t.Fatalf("log buffer leaked password: %s", buffer.String())
	}
	if !strings.Contains(buffer.String(), "***") {
		t.Fatalf("log buffer missing redaction marker: %s", buffer.String())
	}
}

func TestRunOnceMetricsCoverRoundOutcome(t *testing.T) {
	proxy := &fakeProxyClient{
		lists:     map[string][]SkillDetail{"public": {listItem("alpha", "1.0.0")}},
		details:   map[string]SkillDetail{"public|alpha": onlineDetail("1.0.0")},
		downloads: map[string]ZipResult{"public|alpha": zipResultFor(t, "1.0.0")},
	}
	control := &fakeControlClient{targets: TargetsResponse{Targets: []Target{testTarget("oaf-demo")}}}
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
		"nacos_skill_sync_discovered 1",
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
	proxy := &fakeProxyClient{
		lists:       map[string][]SkillDetail{"public": {listItem("alpha", "1.0.0")}},
		detailBlock: true,
	}
	control := &fakeControlClient{targets: TargetsResponse{Targets: []Target{testTarget("oaf-demo")}}}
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

func TestRunOnceAllowlistServiceWildcardPushesAllSkills(t *testing.T) {
	proxy := &fakeProxyClient{
		lists: map[string][]SkillDetail{"public": {listItem("alpha", "1.0.0"), listItem("beta", "1.0.0")}},
		details: map[string]SkillDetail{
			"public|alpha": onlineDetail("1.0.0"),
			"public|beta":  {Name: "beta", Enable: true, Labels: map[string]string{latestLabelName: "1.0.0"}, Versions: []VersionInfo{{Version: "1.0.0", Status: versionStatusOnline}}},
		},
		downloads: map[string]ZipResult{
			"public|alpha": zipResultFor(t, "1.0.0"),
			"public|beta":  zipResultFor(t, "1.0.0"),
		},
	}
	control := &fakeControlClient{targets: TargetsResponse{Targets: []Target{testTarget("oaf-demo")}}}
	writer := &fakeBatchWriter{}
	cfg := testConfig()
	cfg.Apply = true
	cfg.Allowlist = []string{"oaf-demo/*"}
	syncer, _ := newRoundSyncer(cfg, proxy, control, writer)
	report, err := syncer.RunOnce(context.Background())
	if err != nil {
		t.Fatalf("run once: %v", err)
	}
	if report.Pushed != 2 || report.Batches != 1 {
		t.Fatalf("report = %+v, want two skills in one batch", report)
	}
	if len(control.upsertedRows()) != 2 {
		t.Fatalf("rows = %+v, want 2 applied cursors", control.upsertedRows())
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
