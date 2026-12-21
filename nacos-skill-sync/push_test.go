package main

import (
	"context"
	"errors"
	"io"
	"mime"
	"mime/multipart"
	"net/http"
	"net/http/httptest"
	"strconv"
	"strings"
	"sync"
	"testing"
)

type pushRequest struct {
	method     string
	path       string
	filenames  []string
	fieldNames []string
}

type pushRecorder struct {
	mu       sync.Mutex
	base     string
	requests []pushRequest
}

func (r *pushRecorder) record(request *http.Request) {
	entry := pushRequest{method: request.Method, path: request.URL.Path}
	if _, params, err := mime.ParseMediaType(request.Header.Get("Content-Type")); err == nil {
		if boundary, ok := params["boundary"]; ok {
			reader := multipart.NewReader(request.Body, boundary)
			for {
				part, err := reader.NextPart()
				if err != nil {
					break
				}
				entry.fieldNames = append(entry.fieldNames, part.FormName())
				entry.filenames = append(entry.filenames, part.FileName())
				_, _ = io.ReadAll(part)
			}
		}
	}
	r.mu.Lock()
	defer r.mu.Unlock()
	r.requests = append(r.requests, entry)
}

func (r *pushRecorder) count() int {
	r.mu.Lock()
	defer r.mu.Unlock()
	return len(r.requests)
}

func (r *pushRecorder) last() pushRequest {
	r.mu.Lock()
	defer r.mu.Unlock()
	if len(r.requests) == 0 {
		return pushRequest{}
	}
	return r.requests[len(r.requests)-1]
}

func newPushTestWriter(t *testing.T, handler http.HandlerFunc) (*pushHTTPWriter, *pushRecorder) {
	t.Helper()
	recorder := &pushRecorder{}
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		recorder.record(r)
		handler(w, r)
	}))
	recorder.base = server.URL
	t.Cleanup(server.Close)
	return &pushHTTPWriter{client: server.Client()}, recorder
}

func pendingItems(count int, size int) []pendingSkill {
	items := make([]pendingSkill, 0, count)
	for i := 0; i < count; i++ {
		name := "skill-" + string(rune('a'+i%26)) + string(rune('a'+i/26))
		items = append(items, pendingSkill{
			key:  cursorKey{Namespace: "public", SkillName: name, Target: "oaf-demo"},
			file: ZipFile{Name: name, Body: make([]byte, size)},
		})
	}
	return items
}

func TestChunkZipsRespectsCountLimit(t *testing.T) {
	items := pendingItems(45, 16)
	batches := chunkZips(items, defaultMaxBatch, defaultMaxBatchBytes)
	if len(batches) != 3 {
		t.Fatalf("batches = %d, want 3", len(batches))
	}
	sizes := []int{len(batches[0]), len(batches[1]), len(batches[2])}
	if sizes[0] != 20 || sizes[1] != 20 || sizes[2] != 5 {
		t.Fatalf("batch sizes = %v, want 20/20/5", sizes)
	}
}

func TestChunkZipsRespectsByteLimit(t *testing.T) {
	items := pendingItems(6, int(8<<20))
	batches := chunkZips(items, defaultMaxBatch, defaultMaxBatchBytes)
	if len(batches) != 2 {
		t.Fatalf("batches = %d, want 2", len(batches))
	}
	if len(batches[0]) != 4 || len(batches[1]) != 2 {
		t.Fatalf("batch sizes = %d/%d, want 4/2", len(batches[0]), len(batches[1]))
	}
}

func TestChunkZipsDeduplicatesNames(t *testing.T) {
	items := []pendingSkill{
		{key: cursorKey{Namespace: "public", SkillName: "alpha", Target: "oaf-demo"}, file: ZipFile{Name: "alpha", Body: []byte("a")}},
		{key: cursorKey{Namespace: "team-a", SkillName: "alpha", Target: "oaf-demo"}, file: ZipFile{Name: "alpha", Body: []byte("a")}},
		{key: cursorKey{Namespace: "public", SkillName: "beta", Target: "oaf-demo"}, file: ZipFile{Name: "beta", Body: []byte("b")}},
	}
	batches := chunkZips(items, defaultMaxBatch, defaultMaxBatchBytes)
	if len(batches) != 1 {
		t.Fatalf("batches = %d, want 1", len(batches))
	}
	if len(batches[0]) != 2 {
		t.Fatalf("batch size = %d, want 2 after dedupe", len(batches[0]))
	}
	seen := map[string]bool{}
	for _, item := range batches[0] {
		if seen[item.file.Name] {
			t.Fatalf("duplicate name %q inside a single batch", item.file.Name)
		}
		seen[item.file.Name] = true
	}
}

func TestChunkZipsEmptyInput(t *testing.T) {
	if batches := chunkZips(nil, defaultMaxBatch, defaultMaxBatchBytes); len(batches) != 0 {
		t.Fatalf("batches = %+v, want none", batches)
	}
}

func TestPushBatchParsesRevision(t *testing.T) {
	writer, recorder := newPushTestWriter(t, func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"names":["alpha-platform"],"count":1,"revision":7}`))
	})
	result, err := writer.PushBatch(context.Background(), recorder.base, []ZipFile{{Name: "alpha", Body: []byte("zip")}})
	if err != nil {
		t.Fatalf("push: %v", err)
	}
	if result.Revision != 7 || result.Count != 1 || len(result.Names) != 1 || result.Names[0] != "alpha-platform" {
		t.Fatalf("result = %+v", result)
	}
	call := recorder.last()
	if call.method != http.MethodPost || call.path != batchPath {
		t.Fatalf("request = %s %s", call.method, call.path)
	}
	if len(call.fieldNames) != 1 || call.fieldNames[0] != batchFieldName {
		t.Fatalf("multipart field names = %v, want files", call.fieldNames)
	}
	if len(call.filenames) != 1 || call.filenames[0] != "alpha.zip" {
		t.Fatalf("multipart filenames = %v, want alpha.zip", call.filenames)
	}
}

func TestPushBatchForbiddenReturnsReadOnly(t *testing.T) {
	writer, recorder := newPushTestWriter(t, func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusForbidden)
		_, _ = w.Write([]byte(`{"code":403,"message":"read_only"}`))
	})
	_, err := writer.PushBatch(context.Background(), recorder.base, []ZipFile{{Name: "alpha", Body: []byte("zip")}})
	if !errors.Is(err, ErrTargetReadOnly) {
		t.Fatalf("want ErrTargetReadOnly, got %v", err)
	}
}

func TestPushBatchRejectedStatuses(t *testing.T) {
	for _, status := range []int{http.StatusBadRequest, http.StatusRequestEntityTooLarge, http.StatusInternalServerError} {
		writer, recorder := newPushTestWriter(t, func(w http.ResponseWriter, r *http.Request) {
			w.WriteHeader(status)
			_, _ = w.Write([]byte(`{"code":` + strconv.Itoa(status) + `,"message":"upload_failed"}`))
		})
		_, err := writer.PushBatch(context.Background(), recorder.base, []ZipFile{{Name: "alpha", Body: []byte("zip")}})
		var statusErr *pushStatusError
		if !errors.As(err, &statusErr) {
			t.Fatalf("status %d: want pushStatusError, got %v", status, err)
		}
		if statusErr.Status != status {
			t.Fatalf("status = %d, want %d", statusErr.Status, status)
		}
	}
}

func TestDeleteSkillCallsPathEscapedName(t *testing.T) {
	writer, recorder := newPushTestWriter(t, func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"code":0,"message":"ok"}`))
	})
	if err := writer.DeleteSkill(context.Background(), recorder.base, "alpha-platform"); err != nil {
		t.Fatalf("delete: %v", err)
	}
	call := recorder.last()
	if call.method != http.MethodDelete {
		t.Fatalf("method = %q, want DELETE", call.method)
	}
	if call.path != skillsPath+"/alpha-platform" {
		t.Fatalf("path = %q, want %s/alpha-platform", call.path, skillsPath)
	}
}

func TestDeleteSkillNonOKReturnsError(t *testing.T) {
	writer, recorder := newPushTestWriter(t, func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusNotFound)
		_, _ = w.Write([]byte(`{"code":404,"message":"skill not found"}`))
	})
	if err := writer.DeleteSkill(context.Background(), recorder.base, "alpha-platform"); err == nil {
		t.Fatal("want error for non-200 delete")
	}
}

func TestPushTargetReadOnlyMarksSkippedNotS3(t *testing.T) {
	proxy := &fakeProxyClient{
		details:   map[string]SkillDetail{"public|alpha": onlineDetail("1.0.0")},
		downloads: map[string]ZipResult{"public|alpha": zipResultFor(t, "1.0.0")},
	}
	control := &fakeControlClient{targets: TargetsResponse{Targets: []Target{testTarget("oaf-demo", SkillRef{Name: "alpha", Version: "1.0.0", Mode: modeApply})}}}
	writer := &fakeBatchWriter{pushErrors: []error{ErrTargetReadOnly}}
	cfg := testConfig()
	cfg.Apply = true
	cfg.Allowlist = []string{"*"}
	syncer, _ := newRoundSyncer(cfg, proxy, control, writer)
	report, err := syncer.RunOnce(context.Background())
	if err != nil {
		t.Fatalf("run once: %v", err)
	}
	if report.SkippedNotS3 != 1 {
		t.Fatalf("report = %+v, want one skipped_not_s3", report)
	}
	rows := control.upsertedRows()
	if len(rows) != 1 || rows[0].State != stateSkippedNotS3 {
		t.Fatalf("rows = %+v, want skipped_not_s3", rows)
	}
	text := syncer.metrics.Render()
	if !strings.Contains(text, `nacos_skill_sync_target_unavailable_total{reason="read_only"} 1`) {
		t.Fatalf("metrics missing read_only reason: %s", text)
	}
	if !strings.Contains(text, `nacos_skill_sync_batch_total{service="oaf-demo",result="failed"} 1`) {
		t.Fatalf("metrics missing failed batch: %s", text)
	}
}

func TestPushFailureMarksFailedWithLastError(t *testing.T) {
	for _, status := range []int{http.StatusBadRequest, http.StatusRequestEntityTooLarge} {
		proxy := &fakeProxyClient{
			details:   map[string]SkillDetail{"public|alpha": onlineDetail("1.0.0")},
			downloads: map[string]ZipResult{"public|alpha": zipResultFor(t, "1.0.0")},
		}
		control := &fakeControlClient{targets: TargetsResponse{Targets: []Target{testTarget("oaf-demo", SkillRef{Name: "alpha", Version: "1.0.0", Mode: modeApply})}}}
		writer := &fakeBatchWriter{pushErrors: []error{&pushStatusError{Status: status, Message: "upload_failed"}}}
		cfg := testConfig()
		cfg.Apply = true
		cfg.Allowlist = []string{"*"}
		syncer, _ := newRoundSyncer(cfg, proxy, control, writer)
		report, err := syncer.RunOnce(context.Background())
		if err != nil {
			t.Fatalf("status %d: run once: %v", status, err)
		}
		if report.Failed != 1 || report.Pushed != 0 {
			t.Fatalf("status %d: report = %+v, want one failure", status, report)
		}
		rows := control.upsertedRows()
		if len(rows) != 1 || rows[0].State != stateFailed {
			t.Fatalf("status %d: rows = %+v, want failed state", status, rows)
		}
		if !strings.Contains(rows[0].LastError, "upload_failed") {
			t.Fatalf("status %d: lastError = %q, want target message", status, rows[0].LastError)
		}
	}
}

func TestPushDeleteSuccessMarksEvicted(t *testing.T) {
	proxy := &fakeProxyClient{detailErrors: map[string]error{"public|alpha": ErrUpstreamNotFound}}
	control := &fakeControlClient{
		targets: TargetsResponse{Targets: []Target{testTarget("oaf-demo", SkillRef{Name: "alpha", Version: "1.0.0", Mode: modeApply})}},
		cursors: []Cursor{{Namespace: "public", SkillName: "alpha", Target: "oaf-demo", State: stateApplied, AppliedName: "alpha-platform", AppliedVersion: "1.0.0"}},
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
		t.Fatalf("report = %+v, want one upstream_missing candidate", report)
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

func TestPushDeleteFailureKeepsUpstreamMissing(t *testing.T) {
	proxy := &fakeProxyClient{detailErrors: map[string]error{"public|alpha": ErrUpstreamNotFound}}
	control := &fakeControlClient{
		targets: TargetsResponse{Targets: []Target{testTarget("oaf-demo", SkillRef{Name: "alpha", Version: "1.0.0", Mode: modeApply})}},
		cursors: []Cursor{{Namespace: "public", SkillName: "alpha", Target: "oaf-demo", State: stateApplied, AppliedName: "alpha-platform"}},
	}
	writer := &fakeBatchWriter{deleteErr: &pushStatusError{Status: http.StatusInternalServerError, Message: "delete failed"}}
	cfg := testConfig()
	cfg.Apply = true
	cfg.Evict = true
	cfg.Allowlist = []string{"*"}
	syncer, _ := newRoundSyncer(cfg, proxy, control, writer)
	if _, err := syncer.RunOnce(context.Background()); err != nil {
		t.Fatalf("run once: %v", err)
	}
	rows := control.upsertedRows()
	if len(rows) != 1 || rows[0].State != stateUpstreamMissing {
		t.Fatalf("rows = %+v, want upstream_missing kept", rows)
	}
	if !strings.Contains(rows[0].LastError, "delete failed") {
		t.Fatalf("lastError = %q, want delete failure recorded", rows[0].LastError)
	}
}

func TestPushEvictDisabledSkipsDeleteCall(t *testing.T) {
	proxy := &fakeProxyClient{detailErrors: map[string]error{"public|alpha": ErrUpstreamNotFound}}
	control := &fakeControlClient{
		targets: TargetsResponse{Targets: []Target{testTarget("oaf-demo", SkillRef{Name: "alpha", Version: "1.0.0", Mode: modeApply})}},
		cursors: []Cursor{{Namespace: "public", SkillName: "alpha", Target: "oaf-demo", State: stateApplied, AppliedName: "alpha-platform"}},
	}
	writer := &fakeBatchWriter{}
	cfg := testConfig()
	cfg.Apply = true
	cfg.Evict = false
	cfg.Allowlist = []string{"*"}
	syncer, _ := newRoundSyncer(cfg, proxy, control, writer)
	if _, err := syncer.RunOnce(context.Background()); err != nil {
		t.Fatalf("run once: %v", err)
	}
	if len(writer.deletes) != 0 {
		t.Fatalf("evict disabled must issue zero delete requests, got %+v", writer.deletes)
	}
	rows := control.upsertedRows()
	if len(rows) != 1 || rows[0].State != stateUpstreamMissing {
		t.Fatalf("rows = %+v, want upstream_missing", rows)
	}
}

func TestPushEvictRequiresAllowlistHit(t *testing.T) {
	proxy := &fakeProxyClient{detailErrors: map[string]error{"public|alpha": ErrUpstreamNotFound}}
	control := &fakeControlClient{
		targets: TargetsResponse{Targets: []Target{testTarget("oaf-demo", SkillRef{Name: "alpha", Version: "1.0.0", Mode: modeApply})}},
		cursors: []Cursor{{Namespace: "public", SkillName: "alpha", Target: "oaf-demo", State: stateApplied, AppliedName: "alpha-platform"}},
	}
	writer := &fakeBatchWriter{}
	cfg := testConfig()
	cfg.Apply = true
	cfg.Evict = true
	cfg.Allowlist = []string{"oaf-other/alpha"}
	syncer, _ := newRoundSyncer(cfg, proxy, control, writer)
	if _, err := syncer.RunOnce(context.Background()); err != nil {
		t.Fatalf("run once: %v", err)
	}
	if len(writer.deletes) != 0 {
		t.Fatalf("allowlist miss must block delete, got %+v", writer.deletes)
	}
}
