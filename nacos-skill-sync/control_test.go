package main

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"sync"
	"testing"
)

type controlRequest struct {
	method string
	path   string
	query  url.Values
	auth   string
	body   []byte
}

type controlRecorder struct {
	mu       sync.Mutex
	requests []controlRequest
}

func (r *controlRecorder) record(request *http.Request) {
	body, _ := io.ReadAll(request.Body)
	r.mu.Lock()
	defer r.mu.Unlock()
	r.requests = append(r.requests, controlRequest{
		method: request.Method,
		path:   request.URL.Path,
		query:  request.URL.Query(),
		auth:   request.Header.Get("Authorization"),
		body:   body,
	})
}

func (r *controlRecorder) count() int {
	r.mu.Lock()
	defer r.mu.Unlock()
	return len(r.requests)
}

func (r *controlRecorder) last() controlRequest {
	r.mu.Lock()
	defer r.mu.Unlock()
	if len(r.requests) == 0 {
		return controlRequest{}
	}
	return r.requests[len(r.requests)-1]
}

func newControlTestClient(t *testing.T, handler http.HandlerFunc) (*controlHTTPClient, *controlRecorder) {
	t.Helper()
	recorder := &controlRecorder{}
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		recorder.record(r)
		handler(w, r)
	}))
	t.Cleanup(server.Close)
	return &controlHTTPClient{
		baseURL: server.URL,
		token:   "control-token",
		client:  server.Client(),
		batch:   controlBatchRows,
	}, recorder
}

func TestControlRuntimeParsesInheritedNamespace(t *testing.T) {
	client, recorder := newControlTestClient(t, func(w http.ResponseWriter, r *http.Request) {
		writeControlEnvelope(t, w, map[string]interface{}{
			"schemaVersion": 2,
			"generatedAt":   "2026-01-01T00:00:00Z",
			"configVersion": 3,
			"config": map[string]interface{}{
				"proxyBaseUrl": "http://proxy.internal:18080",
				"namespace":    "public",
				"username":     "reader-ro",
				"password":     "runtime-pw",
				"proxyTimeout": "30s",
			},
			"targets": []map[string]interface{}{{
				"service":     "oaf-demo",
				"shortName":   "demo",
				"workspaceId": 7,
				"baseUrl":     httpURL("oaf-demo-svc.test.svc.cluster.local:8100"),
				"storageType": "s3",
				"syncEnabled": true,
			}},
		})
	})
	response, err := client.Runtime(context.Background())
	if err != nil {
		t.Fatalf("runtime: %v", err)
	}
	if response.ConfigVersion != 3 {
		t.Fatalf("configVersion = %d, want 3", response.ConfigVersion)
	}
	if response.Config == nil || response.Config.Password != "runtime-pw" || response.Config.ProxyTimeout != "30s" {
		t.Fatalf("config = %+v", response.Config)
	}
	if len(response.Targets) != 1 {
		t.Fatalf("targets = %+v", response.Targets)
	}
	target := response.Targets[0]
	if target.Service != "oaf-demo" || !target.SyncEnabled || target.StorageType != "s3" || target.WorkspaceID != 7 {
		t.Fatalf("target = %+v", target)
	}
	if target.ShortName != "demo" || target.BaseURL == "" {
		t.Fatalf("target = %+v", target)
	}
	if response.SchemaVersion != 2 {
		t.Fatalf("schemaVersion = %d, want 2", response.SchemaVersion)
	}
	call := recorder.last()
	if call.path != runtimePath || call.method != http.MethodGet {
		t.Fatalf("request = %s %s", call.method, call.path)
	}
	if call.auth != "Bearer control-token" {
		t.Fatalf("authorization header = %q", call.auth)
	}
}

func TestControlRuntimeEmptyListIsNotNil(t *testing.T) {
	client, _ := newControlTestClient(t, func(w http.ResponseWriter, r *http.Request) {
		writeControlEnvelope(t, w, map[string]interface{}{
			"schemaVersion": 2, "generatedAt": "2026-01-01T00:00:00Z", "configVersion": 0, "config": nil, "targets": []interface{}{},
		})
	})
	response, err := client.Runtime(context.Background())
	if err != nil {
		t.Fatalf("runtime: %v", err)
	}
	if response.Config != nil {
		t.Fatalf("config = %+v, want nil", response.Config)
	}
	if response.Targets == nil || len(response.Targets) != 0 {
		t.Fatalf("targets = %#v, want empty slice", response.Targets)
	}
}

func TestControlRuntimeUnsupportedOn404(t *testing.T) {
	client, recorder := newControlTestClient(t, func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case runtimePath:
			w.WriteHeader(http.StatusNotFound)
			_, _ = w.Write([]byte(`{"code":404,"message":"no such path"}`))
		case targetsPath:
			writeControlEnvelope(t, w, map[string]interface{}{
				"schemaVersion": 2,
				"generatedAt":   "2026-01-01T00:00:00Z",
				"targets":       []map[string]interface{}{{"service": "oaf-demo", "storageType": "s3", "syncEnabled": true}},
			})
		default:
			w.WriteHeader(http.StatusNotFound)
		}
	})
	response, err := client.Runtime(context.Background())
	if !errors.Is(err, ErrRuntimeUnsupported) {
		t.Fatalf("err = %v, want ErrRuntimeUnsupported", err)
	}
	if response.Config != nil {
		t.Fatalf("config = %+v, want nil on unsupported runtime", response.Config)
	}
	if len(response.Targets) != 1 || response.Targets[0].Service != "oaf-demo" {
		t.Fatalf("targets = %+v, want fallback to /targets", response.Targets)
	}
	if recorder.count() != 2 {
		t.Fatalf("requests = %d, want runtime + targets fallback", recorder.count())
	}
}

func TestControlRuntimeUnsupportedOn405(t *testing.T) {
	client, _ := newControlTestClient(t, func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case runtimePath:
			w.WriteHeader(http.StatusMethodNotAllowed)
		default:
			writeControlEnvelope(t, w, map[string]interface{}{
				"schemaVersion": 2,
				"generatedAt":   "2026-01-01T00:00:00Z",
				"targets":       []interface{}{},
			})
		}
	})
	response, err := client.Runtime(context.Background())
	if !errors.Is(err, ErrRuntimeUnsupported) {
		t.Fatalf("err = %v, want ErrRuntimeUnsupported", err)
	}
	if response.Targets == nil || len(response.Targets) != 0 {
		t.Fatalf("targets = %#v, want empty slice from the fallback", response.Targets)
	}
}

func TestControlRuntimeTargetsFallbackErrorIsNotUnsupported(t *testing.T) {
	client, recorder := newControlTestClient(t, func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case runtimePath:
			w.WriteHeader(http.StatusNotFound)
			_, _ = w.Write([]byte(`{"code":404,"message":"no such path"}`))
		default:
			w.WriteHeader(http.StatusInternalServerError)
			_, _ = w.Write([]byte(`{"code":500,"message":"boom"}`))
		}
	})
	response, err := client.Runtime(context.Background())
	if err == nil {
		t.Fatal("want error when the targets fallback also fails")
	}
	if errors.Is(err, ErrRuntimeUnsupported) {
		t.Fatalf("targets fallback failure must not stay classified as unsupported: %v", err)
	}
	var statusErr *controlStatusError
	if !errors.As(err, &statusErr) {
		t.Fatalf("err = %v, want the targets *controlStatusError preserved", err)
	}
	if statusErr.Status != http.StatusInternalServerError {
		t.Fatalf("preserved status = %d, want 500", statusErr.Status)
	}
	if response.Config != nil || len(response.Targets) != 0 {
		t.Fatalf("response = %+v, want empty runtime response", response)
	}
	if recorder.count() != 2 {
		t.Fatalf("requests = %d, want runtime + targets fallback", recorder.count())
	}
}

func TestControlRuntimeStatusErrorCarriesStatus(t *testing.T) {
	client, _ := newControlTestClient(t, func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusInternalServerError)
		_, _ = w.Write([]byte(`{"code":500,"message":"boom"}`))
	})
	_, err := client.Runtime(context.Background())
	if err == nil {
		t.Fatal("want error for backend 500")
	}
	if errors.Is(err, ErrRuntimeUnsupported) {
		t.Fatalf("500 must not be classified as unsupported: %v", err)
	}
	var statusErr *controlStatusError
	if !errors.As(err, &statusErr) {
		t.Fatalf("err = %v, want *controlStatusError", err)
	}
	if statusErr.Status != http.StatusInternalServerError {
		t.Fatalf("status = %d, want 500", statusErr.Status)
	}
}

func TestControlCursorsQueryParameters(t *testing.T) {
	client, recorder := newControlTestClient(t, func(w http.ResponseWriter, r *http.Request) {
		writeControlEnvelope(t, w, map[string]interface{}{"schemaVersion": 1, "rows": []interface{}{}})
	})
	if _, err := client.Cursors(context.Background(), CursorFilter{}); err != nil {
		t.Fatalf("cursors: %v", err)
	}
	if got := recorder.last().query.Encode(); got != "" {
		t.Fatalf("empty filter must send no query params, got %q", got)
	}
	if _, err := client.Cursors(context.Background(), CursorFilter{Namespace: "public", Skill: "alpha", State: "applied"}); err != nil {
		t.Fatalf("cursors: %v", err)
	}
	query := recorder.last().query
	if query.Get("namespace") != "public" || query.Get("skill") != "alpha" || query.Get("state") != "applied" {
		t.Fatalf("query = %v, want all filters passed through", query)
	}
	if query.Get("source") != "" {
		t.Fatalf("query = %v, want no source filter by default", query)
	}
	if _, err := client.Cursors(context.Background(), CursorFilter{Source: 2}); err != nil {
		t.Fatalf("cursors: %v", err)
	}
	if got := recorder.last().query.Get("source"); got != "2" {
		t.Fatalf("source query = %q, want 2", got)
	}
}

func TestControlCursorsParsesRows(t *testing.T) {
	client, _ := newControlTestClient(t, func(w http.ResponseWriter, r *http.Request) {
		writeControlEnvelope(t, w, map[string]interface{}{
			"schemaVersion": 1,
			"rows": []map[string]interface{}{{
				"namespace":       "public",
				"skillName":       "alpha",
				"target":          "oaf-demo",
				"md5":             "0123456789abcdef0123456789abcdef",
				"resolvedVersion": "1.0.0",
				"appliedVersion":  "1.0.0",
				"appliedMd5":      "0123456789abcdef0123456789abcdef",
				"appliedName":     "alpha",
				"state":           "applied",
				"lastError":       "",
			}},
		})
	})
	rows, err := client.Cursors(context.Background(), CursorFilter{})
	if err != nil {
		t.Fatalf("cursors: %v", err)
	}
	if len(rows) != 1 || rows[0].Target != "oaf-demo" || rows[0].State != "applied" {
		t.Fatalf("rows = %+v", rows)
	}
}

func TestControlUpsertCursorsSingleBatchOf500(t *testing.T) {
	client, recorder := newControlTestClient(t, func(w http.ResponseWriter, r *http.Request) {
		writeControlEnvelope(t, w, map[string]interface{}{"upserted": 500})
	})
	rows := make([]Cursor, 0, 500)
	for i := 0; i < 500; i++ {
		rows = append(rows, Cursor{Source: singleSourceID, Namespace: "public", SkillName: "alpha", Target: "oaf-demo", State: stateApplied})
	}
	upserted, err := client.UpsertCursors(context.Background(), rows)
	if err != nil {
		t.Fatalf("upsert: %v", err)
	}
	if upserted != 500 {
		t.Fatalf("upserted = %d, want 500", upserted)
	}
	if recorder.count() != 1 {
		t.Fatalf("requests = %d, want 1 for 500 rows", recorder.count())
	}
	call := recorder.last()
	if call.method != http.MethodPut || call.path != cursorPath {
		t.Fatalf("request = %s %s", call.method, call.path)
	}
	var payload struct {
		SchemaVersion int      `json:"schemaVersion"`
		Rows          []Cursor `json:"rows"`
	}
	if err := json.Unmarshal(call.body, &payload); err != nil {
		t.Fatalf("decode body: %v", err)
	}
	if payload.SchemaVersion != 2 || len(payload.Rows) != 500 {
		t.Fatalf("payload = %+v, want schemaVersion 2 with 500 rows", payload)
	}
	if payload.Rows[0].Source != singleSourceID {
		t.Fatalf("row source = %d, want the cursor source carried in the payload", payload.Rows[0].Source)
	}
}

func TestControlUpsertCursorsSplitsIntoBatches(t *testing.T) {
	client, recorder := newControlTestClient(t, func(w http.ResponseWriter, r *http.Request) {
		writeControlEnvelope(t, w, map[string]interface{}{"upserted": 0})
	})
	rows := make([]Cursor, 0, 750)
	for i := 0; i < 750; i++ {
		rows = append(rows, Cursor{Source: singleSourceID, Namespace: "public", SkillName: "alpha", Target: "oaf-demo", State: stateApplied})
	}
	if _, err := client.UpsertCursors(context.Background(), rows); err != nil {
		t.Fatalf("upsert: %v", err)
	}
	if recorder.count() != 2 {
		t.Fatalf("requests = %d, want 2 batches", recorder.count())
	}
	sizes := []int{}
	for _, request := range recorder.requests {
		var payload struct {
			Rows []Cursor `json:"rows"`
		}
		if err := json.Unmarshal(request.body, &payload); err != nil {
			t.Fatalf("decode body: %v", err)
		}
		sizes = append(sizes, len(payload.Rows))
	}
	if sizes[0] != 500 || sizes[1] != 250 {
		t.Fatalf("batch sizes = %v, want 500 and 250", sizes)
	}
}

func TestControlRuntimeParsesSources(t *testing.T) {
	client, _ := newControlTestClient(t, func(w http.ResponseWriter, r *http.Request) {
		writeControlEnvelope(t, w, map[string]interface{}{
			"schemaVersion": 3,
			"generatedAt":   "2026-01-01T00:00:00Z",
			"configVersion": 7,
			"sources": []map[string]interface{}{
				{
					"id": 1, "proxyBaseUrl": "http://proxy-a.internal:18080", "namespace": "public",
					"username": "reader-a", "password": "pw-a", "proxyTimeout": "30s",
				},
				{
					"id": 2, "proxyBaseUrl": "http://proxy-b.internal:18080", "namespace": "internal",
					"username": "reader-b", "password": "pw-b", "proxyTimeout": "45s",
				},
			},
			"config": map[string]interface{}{
				"proxyBaseUrl": "http://proxy-a.internal:18080", "namespace": "public",
				"username": "reader-a", "password": "pw-a", "proxyTimeout": "30s",
			},
			"targets": []interface{}{},
		})
	})
	response, err := client.Runtime(context.Background())
	if err != nil {
		t.Fatalf("runtime: %v", err)
	}
	if response.SchemaVersion != 3 {
		t.Fatalf("schemaVersion = %d, want 3", response.SchemaVersion)
	}
	if len(response.Sources) != 2 {
		t.Fatalf("sources = %+v, want 2", response.Sources)
	}
	if response.Sources[0].ID != 1 || response.Sources[0].Namespace != "public" || response.Sources[0].Password != "pw-a" {
		t.Fatalf("sources[0] = %+v", response.Sources[0])
	}
	if response.Sources[1].ID != 2 || response.Sources[1].Namespace != "internal" || response.Sources[1].ProxyTimeout != "45s" {
		t.Fatalf("sources[1] = %+v", response.Sources[1])
	}
	if response.Config == nil || response.Config.Username != "reader-a" {
		t.Fatalf("config mirror = %+v, want the first source mirror", response.Config)
	}
}

func TestControlRuntimeParsesPerSourceTargets(t *testing.T) {
	client, _ := newControlTestClient(t, func(w http.ResponseWriter, r *http.Request) {
		writeControlEnvelope(t, w, map[string]interface{}{
			"schemaVersion": 4,
			"generatedAt":   "2026-01-01T00:00:00Z",
			"configVersion": 9,
			"sources": []map[string]interface{}{
				{
					"id": 1, "proxyBaseUrl": "http://proxy-a.internal:18080", "namespace": "public",
					"username": "reader-a", "password": "pw-a", "proxyTimeout": "30s",
					"targets": []map[string]interface{}{
						{"service": "oaf-a", "shortName": "a", "workspaceId": 1, "baseUrl": httpURL("oaf-a.test:8100"), "storageType": "s3", "syncEnabled": true},
						{"service": "oaf-b", "shortName": "b", "workspaceId": 2, "baseUrl": httpURL("oaf-b.test:8100"), "storageType": "s3", "syncEnabled": true},
					},
				},
				{
					"id": 2, "proxyBaseUrl": "http://proxy-b.internal:18080", "namespace": "internal",
					"username": "reader-b", "password": "pw-b", "proxyTimeout": "45s",
				},
			},
			"config": map[string]interface{}{
				"proxyBaseUrl": "http://proxy-a.internal:18080", "namespace": "public",
				"username": "reader-a", "password": "pw-a", "proxyTimeout": "30s",
			},
			"targets": []map[string]interface{}{
				{"service": "oaf-a", "shortName": "a", "workspaceId": 1, "baseUrl": httpURL("oaf-a.test:8100"), "storageType": "s3", "syncEnabled": true},
				{"service": "oaf-b", "shortName": "b", "workspaceId": 2, "baseUrl": httpURL("oaf-b.test:8100"), "storageType": "s3", "syncEnabled": true},
			},
		})
	})
	response, err := client.Runtime(context.Background())
	if err != nil {
		t.Fatalf("runtime: %v", err)
	}
	if response.SchemaVersion != 4 {
		t.Fatalf("schemaVersion = %d, want 4", response.SchemaVersion)
	}
	if len(response.Sources) != 2 {
		t.Fatalf("sources = %+v, want 2", response.Sources)
	}
	if len(response.Sources[0].Targets) != 2 || response.Sources[0].Targets[0].Service != "oaf-a" || response.Sources[0].Targets[1].Service != "oaf-b" {
		t.Fatalf("source 1 targets = %+v, want oaf-a and oaf-b", response.Sources[0].Targets)
	}
	if !response.Sources[0].Targets[0].SyncEnabled || response.Sources[0].Targets[0].BaseURL == "" {
		t.Fatalf("source 1 target = %+v, want the full target payload", response.Sources[0].Targets[0])
	}
	if response.Sources[1].Targets == nil || len(response.Sources[1].Targets) != 0 {
		t.Fatalf("source 2 targets = %#v, want a non-nil empty slice", response.Sources[1].Targets)
	}
	if len(response.Targets) != 2 {
		t.Fatalf("top-level targets = %+v, want the compatibility union", response.Targets)
	}
}

func TestControlRuntimeSourcesAreNeverNil(t *testing.T) {
	client, _ := newControlTestClient(t, func(w http.ResponseWriter, r *http.Request) {
		writeControlEnvelope(t, w, map[string]interface{}{
			"schemaVersion": 2, "generatedAt": "2026-01-01T00:00:00Z", "configVersion": 0, "config": nil, "targets": []interface{}{},
		})
	})
	response, err := client.Runtime(context.Background())
	if err != nil {
		t.Fatalf("runtime: %v", err)
	}
	if response.Sources == nil || len(response.Sources) != 0 {
		t.Fatalf("sources = %#v, want an empty slice for legacy runtimes", response.Sources)
	}
}

func TestControlCursorsParsesSource(t *testing.T) {
	client, _ := newControlTestClient(t, func(w http.ResponseWriter, r *http.Request) {
		writeControlEnvelope(t, w, map[string]interface{}{
			"schemaVersion": 2,
			"rows": []map[string]interface{}{
				{"source": 1, "namespace": "public", "skillName": "alpha", "target": "oaf-demo", "state": "applied"},
				{"source": 2, "namespace": "internal", "skillName": "alpha", "target": "oaf-demo", "state": "blocked_conflict", "lastError": "name_conflict: owned by source 1"},
			},
		})
	})
	rows, err := client.Cursors(context.Background(), CursorFilter{})
	if err != nil {
		t.Fatalf("cursors: %v", err)
	}
	if len(rows) != 2 {
		t.Fatalf("rows = %+v, want 2", rows)
	}
	if rows[0].Source != 1 || rows[1].Source != 2 {
		t.Fatalf("row sources = %+v, want both sources parsed", rows)
	}
	if rows[1].State != stateBlockedConflict {
		t.Fatalf("state = %q, want blocked_conflict carried through", rows[1].State)
	}
}

func TestControlBackendErrorIsReturned(t *testing.T) {
	client, _ := newControlTestClient(t, func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusInternalServerError)
		_, _ = w.Write([]byte(`{"code":500,"message":"boom"}`))
	})
	if _, err := client.Runtime(context.Background()); err == nil {
		t.Fatal("want error for backend 500")
	}
	if _, err := client.Cursors(context.Background(), CursorFilter{}); err == nil {
		t.Fatal("want error for backend 500 on cursor get")
	}
	if _, err := client.UpsertCursors(context.Background(), []Cursor{{Namespace: "public"}}); err == nil {
		t.Fatal("want error for backend 500 on cursor put")
	}
}

func TestControlEnvelopeErrorCodeIsReturned(t *testing.T) {
	client, _ := newControlTestClient(t, func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"code":400,"message":"invalid form: rows must be at most 500"}`))
	})
	_, err := client.UpsertCursors(context.Background(), []Cursor{{Namespace: "public"}})
	if err == nil || !strings.Contains(err.Error(), "invalid form") {
		t.Fatalf("want envelope error surfaced, got %v", err)
	}
}
