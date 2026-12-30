package main

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"mime"
	"mime/multipart"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"sync"
	"testing"
	"time"
)

const listTestUser = "reader" + "-user"
const listTestCredential = "s3cr3t" + "-" + "list"

type listCall struct {
	method      string
	path        string
	query       url.Values
	contentType string
	fields      map[string]string
}

type listCallLog struct {
	mu    sync.Mutex
	calls []listCall
}

func (l *listCallLog) record(request *http.Request) {
	entry := listCall{
		method:      request.Method,
		path:        request.URL.Path,
		query:       request.URL.Query(),
		contentType: request.Header.Get("Content-Type"),
		fields:      map[string]string{},
	}
	if _, params, err := mime.ParseMediaType(entry.contentType); err == nil {
		if boundary, ok := params["boundary"]; ok {
			reader := multipart.NewReader(request.Body, boundary)
			for {
				part, err := reader.NextPart()
				if err != nil {
					break
				}
				raw, _ := io.ReadAll(part)
				entry.fields[part.FormName()] = string(raw)
			}
		}
	}
	l.mu.Lock()
	defer l.mu.Unlock()
	l.calls = append(l.calls, entry)
}

func (l *listCallLog) count() int {
	l.mu.Lock()
	defer l.mu.Unlock()
	return len(l.calls)
}

func (l *listCallLog) first() listCall {
	l.mu.Lock()
	defer l.mu.Unlock()
	if len(l.calls) == 0 {
		return listCall{}
	}
	return l.calls[0]
}

func newListTestClient(t *testing.T, handler http.HandlerFunc) (*proxyHTTPClient, *listCallLog) {
	t.Helper()
	log := &listCallLog{}
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		log.record(r)
		handler(w, r)
	}))
	t.Cleanup(server.Close)
	client := &proxyHTTPClient{
		baseURL:  server.URL,
		username: listTestUser,
		password: listTestCredential,
		client:   server.Client(),
		retries:  defaultProxyRetries,
		backoff:  func(int) time.Duration { return 0 },
		sleep:    func(context.Context, time.Duration) {},
	}
	return client, log
}

func writeListEnvelope(t *testing.T, w http.ResponseWriter, code, message string, data interface{}) {
	t.Helper()
	encoded, err := json.Marshal(data)
	if err != nil {
		t.Fatalf("encode data: %v", err)
	}
	envelope := map[string]interface{}{"code": code, "message": message, "data": json.RawMessage(encoded)}
	payload, err := json.Marshal(envelope)
	if err != nil {
		t.Fatalf("encode envelope: %v", err)
	}
	w.Header().Set("Content-Type", "application/json")
	_, _ = w.Write(payload)
}

func listPageFixture() map[string]interface{} {
	return map[string]interface{}{
		"total":    174,
		"pageNo":   1,
		"pageSize": 100,
		"skills": []map[string]interface{}{{
			"namespaceId":      "public",
			"name":             "alpha",
			"description":      "alpha skill",
			"updateTime":       int64(1710000000),
			"owner":            "ops",
			"enable":           true,
			"bizTags":          []string{"tag-a"},
			"from":             "local",
			"scope":            "private",
			"labels":           map[string]string{"latest": "1.2.0"},
			"editingVersion":   nil,
			"reviewingVersion": nil,
			"onlineCnt":        1,
			"downloadCount":    3,
		}},
	}
}

func TestProxyListUsesGetWithMultipartBodyAndQuery(t *testing.T) {
	client, log := newListTestClient(t, func(w http.ResponseWriter, r *http.Request) {
		writeListEnvelope(t, w, "0", "ok", listPageFixture())
	})
	if _, err := client.List(context.Background(), "public", 2, 100); err != nil {
		t.Fatalf("list: %v", err)
	}
	if log.count() != 1 {
		t.Fatalf("calls = %d, want 1", log.count())
	}
	call := log.first()
	if call.method != http.MethodGet {
		t.Fatalf("method = %q, want GET", call.method)
	}
	if call.path != listPath {
		t.Fatalf("path = %q, want %s", call.path, listPath)
	}
	keys := []string{}
	for key := range call.query {
		keys = append(keys, key)
	}
	if len(keys) != 3 {
		t.Fatalf("query keys = %v, want namespaceId/pageNo/pageSize only", keys)
	}
	if call.query.Get("namespaceId") != "public" || call.query.Get("pageNo") != "2" || call.query.Get("pageSize") != "100" {
		t.Fatalf("query = %v", call.query)
	}
	mediaType, _, err := mime.ParseMediaType(call.contentType)
	if err != nil || mediaType != "multipart/form-data" {
		t.Fatalf("content type = %q, want multipart/form-data", call.contentType)
	}
	if call.fields["username"] != listTestUser || call.fields["password"] != listTestCredential {
		t.Fatalf("multipart fields = %v, want credentials in body", call.fields)
	}
}

func TestProxyListDecodesRealContract(t *testing.T) {
	client, _ := newListTestClient(t, func(w http.ResponseWriter, r *http.Request) {
		writeListEnvelope(t, w, "0", "ok", listPageFixture())
	})
	page, err := client.List(context.Background(), "public", 1, 100)
	if err != nil {
		t.Fatalf("list: %v", err)
	}
	if page.Total != 174 || page.PageNo != 1 || page.PageSize != 100 {
		t.Fatalf("page = %+v, want total 174 page 1 size 100", page)
	}
	if len(page.Skills) != 1 {
		t.Fatalf("skills = %+v, want 1 item", page.Skills)
	}
	item := page.Skills[0]
	if item.NamespaceID != "public" || item.Name != "alpha" || !item.Enable || item.Description != "alpha skill" {
		t.Fatalf("item = %+v", item)
	}
	if item.Labels["latest"] != "1.2.0" || item.OnlineCnt != 1 || item.DownloadCount != 3 || item.Owner != "ops" {
		t.Fatalf("item fields = %+v", item)
	}
	if item.Versions != nil {
		t.Fatalf("versions = %+v, want nil for list items", item.Versions)
	}
}

func TestProxyListClassifiesAuth(t *testing.T) {
	for _, code := range []string{"401", "403"} {
		client, log := newListTestClient(t, func(w http.ResponseWriter, r *http.Request) {
			writeListEnvelope(t, w, code, "denied", map[string]interface{}{})
		})
		_, err := client.List(context.Background(), "public", 1, 100)
		if !errors.Is(err, ErrProxyAuth) {
			t.Fatalf("code %s: err = %v, want ErrProxyAuth", code, err)
		}
		if log.count() != 1 {
			t.Fatalf("code %s: calls = %d, want no retry", code, log.count())
		}
	}
}

func TestProxyListClassifiesConfig(t *testing.T) {
	for _, code := range []string{"400", "404", "405"} {
		client, log := newListTestClient(t, func(w http.ResponseWriter, r *http.Request) {
			writeListEnvelope(t, w, code, "bad request", map[string]interface{}{})
		})
		_, err := client.List(context.Background(), "public", 0, 100)
		if !errors.Is(err, ErrProxyConfig) {
			t.Fatalf("code %s: err = %v, want ErrProxyConfig", code, err)
		}
		if log.count() != 1 {
			t.Fatalf("code %s: calls = %d, want no retry", code, log.count())
		}
	}
}

func TestProxyListRetriesTransientThreeTimes(t *testing.T) {
	attempts := 0
	client, log := newListTestClient(t, func(w http.ResponseWriter, r *http.Request) {
		attempts++
		if attempts <= 3 {
			w.WriteHeader(http.StatusBadGateway)
			return
		}
		writeListEnvelope(t, w, "0", "ok", listPageFixture())
	})
	retriesSeen := 0
	client.onRetry = func() { retriesSeen++ }
	page, err := client.List(context.Background(), "public", 1, 100)
	if err != nil {
		t.Fatalf("list: %v", err)
	}
	if log.count() != 4 || retriesSeen != 3 {
		t.Fatalf("calls = %d onRetry = %d, want 4 calls and 3 retries", log.count(), retriesSeen)
	}
	if page.Total != 174 {
		t.Fatalf("page = %+v, want decoded page", page)
	}
}

func TestProxyListTransientExhausted(t *testing.T) {
	client, log := newListTestClient(t, func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusBadGateway)
	})
	_, err := client.List(context.Background(), "public", 1, 100)
	var transient *TransientError
	if !errors.As(err, &transient) {
		t.Fatalf("err = %v, want TransientError", err)
	}
	if log.count() != 4 {
		t.Fatalf("calls = %d, want 4 attempts", log.count())
	}
}

func TestProxyListDecodeErrorIsTransient(t *testing.T) {
	client, log := newListTestClient(t, func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte("not-json"))
	})
	_, err := client.List(context.Background(), "public", 1, 100)
	var transient *TransientError
	if !errors.As(err, &transient) {
		t.Fatalf("err = %v, want TransientError", err)
	}
	if transient.Code != "decode" {
		t.Fatalf("code = %q, want decode", transient.Code)
	}
	if log.count() != 4 {
		t.Fatalf("calls = %d, want retries on decode error", log.count())
	}
}

func TestProxyListEnvelopeMessageSurfaced(t *testing.T) {
	client, _ := newListTestClient(t, func(w http.ResponseWriter, r *http.Request) {
		writeListEnvelope(t, w, "20002", "parameter validate error", "Required parameter 'pageNo' should be positive integer")
	})
	_, err := client.List(context.Background(), "public", 0, 100)
	var transient *TransientError
	if !errors.As(err, &transient) {
		t.Fatalf("err = %v, want TransientError for unknown code", err)
	}
	if transient.Code != "20002" || !strings.Contains(transient.Message, "parameter validate error") {
		t.Fatalf("transient = %+v", transient)
	}
}
