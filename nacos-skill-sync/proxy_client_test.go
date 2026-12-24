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

type proxyCall struct {
	method      string
	path        string
	query       url.Values
	contentType string
	formFields  map[string]string
}

type proxyRecorder struct {
	mu    sync.Mutex
	calls []proxyCall
}

func (r *proxyRecorder) record(request *http.Request) {
	call := proxyCall{
		method:      request.Method,
		path:        request.URL.Path,
		query:       request.URL.Query(),
		contentType: request.Header.Get("Content-Type"),
		formFields:  map[string]string{},
	}
	if _, params, err := mime.ParseMediaType(call.contentType); err == nil {
		if boundary, ok := params["boundary"]; ok {
			reader := multipart.NewReader(request.Body, boundary)
			for {
				part, err := reader.NextPart()
				if err != nil {
					break
				}
				payload, _ := io.ReadAll(part)
				call.formFields[part.FormName()] = string(payload)
			}
		}
	}
	r.mu.Lock()
	defer r.mu.Unlock()
	r.calls = append(r.calls, call)
}

func (r *proxyRecorder) count() int {
	r.mu.Lock()
	defer r.mu.Unlock()
	return len(r.calls)
}

func (r *proxyRecorder) last() proxyCall {
	r.mu.Lock()
	defer r.mu.Unlock()
	if len(r.calls) == 0 {
		return proxyCall{}
	}
	return r.calls[len(r.calls)-1]
}

func newTestProxyClient(t *testing.T, handler http.HandlerFunc) (*proxyHTTPClient, *proxyRecorder) {
	t.Helper()
	recorder := &proxyRecorder{}
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		recorder.record(r)
		handler(w, r)
	}))
	t.Cleanup(server.Close)
	client := &proxyHTTPClient{
		baseURL:  server.URL,
		username: "reader",
		password: "s3cr3t-pass",
		client:   server.Client(),
		retries:  defaultProxyRetries,
		backoff:  proxyBackoff,
		sleep:    func(context.Context, time.Duration) {},
	}
	return client, recorder
}

func writeJSONEnvelope(t *testing.T, w http.ResponseWriter, code string, message string, data interface{}) {
	t.Helper()
	payload := map[string]interface{}{"code": code, "message": message}
	if data != nil {
		payload["data"] = data
	}
	body, err := json.Marshal(payload)
	if err != nil {
		t.Fatalf("marshal envelope: %v", err)
	}
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(http.StatusOK)
	_, _ = w.Write(body)
}

func detailFixture() map[string]interface{} {
	return map[string]interface{}{
		"namespaceId": "public",
		"name":        "alpha",
		"description": "demo skill",
		"enable":      true,
		"labels":      map[string]string{"stable": "1.2.0"},
		"versions": []map[string]interface{}{
			{"version": "1.0.0", "status": "editing"},
			{"version": "1.2.0", "status": "online"},
		},
	}
}

func TestProxyDetailParsesEnvelope(t *testing.T) {
	client, recorder := newTestProxyClient(t, func(w http.ResponseWriter, r *http.Request) {
		writeJSONEnvelope(t, w, "0", "ok", detailFixture())
	})
	detail, err := client.Detail(context.Background(), "public", "alpha")
	if err != nil {
		t.Fatalf("detail: %v", err)
	}
	if !detail.Enable || detail.Name != "alpha" || detail.NamespaceID != "public" {
		t.Fatalf("detail = %+v", detail)
	}
	if detail.Labels["stable"] != "1.2.0" {
		t.Fatalf("labels = %v, want stable=1.2.0", detail.Labels)
	}
	if len(detail.Versions) != 2 || detail.Versions[1].Status != "online" {
		t.Fatalf("versions = %+v", detail.Versions)
	}
	if recorder.count() != 1 {
		t.Fatalf("calls = %d, want 1", recorder.count())
	}
	call := recorder.last()
	if call.path != detailPath {
		t.Fatalf("path = %q, want %q", call.path, detailPath)
	}
	if call.query.Get("namespaceId") != "public" || call.query.Get("skillName") != "alpha" {
		t.Fatalf("query = %v", call.query)
	}
	if call.query.Get("version") != "" {
		t.Fatalf("detail must not send version, query = %v", call.query)
	}
}

func TestProxyDetailErrorMapping(t *testing.T) {
	cases := []struct {
		name      string
		body      string
		wantCalls int
		check     func(error) bool
	}{
		{
			name:      "numeric_code_is_transient",
			body:      `{"code":0,"message":"ok"}`,
			wantCalls: 4,
			check:     isTransient,
		},
		{
			name:      "code_20004_is_upstream_not_found",
			body:      `{"code":"20004","message":"skill not found"}`,
			wantCalls: 1,
			check:     func(err error) bool { return errors.Is(err, ErrUpstreamNotFound) },
		},
		{
			name:      "code_403_is_proxy_auth",
			body:      `{"code":"403","message":"forbidden"}`,
			wantCalls: 1,
			check:     func(err error) bool { return errors.Is(err, ErrProxyAuth) },
		},
		{
			name:      "code_401_is_proxy_auth",
			body:      `{"code":"401","message":"unauthorized"}`,
			wantCalls: 1,
			check:     func(err error) bool { return errors.Is(err, ErrProxyAuth) },
		},
		{
			name:      "code_400_is_proxy_config",
			body:      `{"code":"400","message":"缺少必填参数: password"}`,
			wantCalls: 1,
			check: func(err error) bool {
				return errors.Is(err, ErrProxyConfig) && strings.Contains(err.Error(), "缺少必填参数")
			},
		},
		{
			name:      "code_404_is_proxy_config_not_upstream_missing",
			body:      `{"code":"404","message":"no handler"}`,
			wantCalls: 1,
			check: func(err error) bool {
				return errors.Is(err, ErrProxyConfig) && !errors.Is(err, ErrUpstreamNotFound)
			},
		},
		{
			name:      "code_405_is_proxy_config",
			body:      `{"code":"405","message":"method not allowed"}`,
			wantCalls: 1,
			check:     func(err error) bool { return errors.Is(err, ErrProxyConfig) },
		},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			client, recorder := newTestProxyClient(t, func(w http.ResponseWriter, r *http.Request) {
				w.Header().Set("Content-Type", "application/json")
				_, _ = w.Write([]byte(tc.body))
			})
			_, err := client.Detail(context.Background(), "public", "alpha")
			if err == nil {
				t.Fatal("want error")
			}
			if !tc.check(err) {
				t.Fatalf("unexpected error: %v", err)
			}
			if recorder.count() != tc.wantCalls {
				t.Fatalf("calls = %d, want %d", recorder.count(), tc.wantCalls)
			}
		})
	}
}

func TestProxyDetailRetriesTransientCodes(t *testing.T) {
	for _, code := range []string{"502", "500"} {
		t.Run("code_"+code, func(t *testing.T) {
			client, recorder := newTestProxyClient(t, func(w http.ResponseWriter, r *http.Request) {
				w.Header().Set("Content-Type", "application/json")
				_, _ = w.Write([]byte(`{"code":"` + code + `","message":"upstream error"}`))
			})
			sleeps := []time.Duration{}
			client.sleep = func(_ context.Context, d time.Duration) { sleeps = append(sleeps, d) }
			_, err := client.Detail(context.Background(), "public", "alpha")
			if !isTransient(err) {
				t.Fatalf("want transient error, got %v", err)
			}
			if recorder.count() != 4 {
				t.Fatalf("calls = %d, want 4 (1 + 3 retries)", recorder.count())
			}
			want := []time.Duration{time.Second, 2 * time.Second, 4 * time.Second}
			if len(sleeps) != len(want) {
				t.Fatalf("sleeps = %v, want %v", sleeps, want)
			}
			for i, expected := range want {
				if sleeps[i] != expected {
					t.Fatalf("sleeps[%d] = %s, want %s", i, sleeps[i], expected)
				}
			}
		})
	}
}

func TestProxyDetailRetryThenSucceeds(t *testing.T) {
	attempts := 0
	client, recorder := newTestProxyClient(t, func(w http.ResponseWriter, r *http.Request) {
		attempts++
		if attempts <= 3 {
			w.Header().Set("Content-Type", "application/json")
			_, _ = w.Write([]byte(`{"code":"502","message":"upstream error"}`))
			return
		}
		writeJSONEnvelope(t, w, "0", "ok", detailFixture())
	})
	retries := 0
	client.onRetry = func() { retries++ }
	detail, err := client.Detail(context.Background(), "public", "alpha")
	if err != nil {
		t.Fatalf("detail: %v", err)
	}
	if detail.Name != "alpha" {
		t.Fatalf("detail = %+v", detail)
	}
	if recorder.count() != 4 {
		t.Fatalf("calls = %d, want 4", recorder.count())
	}
	if retries != 3 {
		t.Fatalf("retry callbacks = %d, want 3", retries)
	}
}

func TestProxyDetailNon2xxStatusIsTransient(t *testing.T) {
	client, _ := newTestProxyClient(t, func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusGatewayTimeout)
	})
	client.retries = 0
	_, err := client.Detail(context.Background(), "public", "alpha")
	var transient *TransientError
	if !errors.As(err, &transient) {
		t.Fatalf("want TransientError, got %v", err)
	}
	if transient.Status != http.StatusGatewayTimeout {
		t.Fatalf("status = %d, want 504", transient.Status)
	}
}

func zipPayload(t *testing.T, files map[string]string) []byte {
	t.Helper()
	payload, err := buildZipBytes(files)
	if err != nil {
		t.Fatalf("build zip: %v", err)
	}
	return payload
}

func writeZipResponse(t *testing.T, w http.ResponseWriter, contentType string, payload []byte, md5Header string, versionHeader string) {
	t.Helper()
	w.Header().Set("Content-Type", contentType)
	if md5Header != "" {
		w.Header().Set(md5HeaderName, md5Header)
	}
	if versionHeader != "" {
		w.Header().Set(resolvedVersionHeaderName, versionHeader)
	}
	w.WriteHeader(http.StatusOK)
	_, _ = w.Write(payload)
}

func TestProxyDownloadReturnsZipBytes(t *testing.T) {
	payload := zipPayload(t, map[string]string{"SKILL.md": "---\nname: alpha\n---\nbody"})
	client, recorder := newTestProxyClient(t, func(w http.ResponseWriter, r *http.Request) {
		writeZipResponse(t, w, "application/zip", payload, "", "")
	})
	result, err := client.Download(context.Background(), "public", "alpha", "1.2.0")
	if err != nil {
		t.Fatalf("download: %v", err)
	}
	if string(result.Bytes) != string(payload) {
		t.Fatalf("bytes mismatch, got %d bytes", len(result.Bytes))
	}
	if result.ContentType != "application/zip" {
		t.Fatalf("content type = %q", result.ContentType)
	}
	call := recorder.last()
	if call.path != downloadPath {
		t.Fatalf("path = %q, want %q", call.path, downloadPath)
	}
	if call.query.Get("version") != "1.2.0" || call.query.Get("skillName") != "alpha" || call.query.Get("namespaceId") != "public" {
		t.Fatalf("query = %v", call.query)
	}
}

func TestProxyDownloadZipContentTypeWithParameters(t *testing.T) {
	payload := zipPayload(t, map[string]string{"SKILL.md": "body"})
	client, _ := newTestProxyClient(t, func(w http.ResponseWriter, r *http.Request) {
		writeZipResponse(t, w, "application/zip;charset=UTF-8", payload, "", "")
	})
	result, err := client.Download(context.Background(), "public", "alpha", "1.0.0")
	if err != nil {
		t.Fatalf("download: %v", err)
	}
	if len(result.Bytes) != len(payload) {
		t.Fatalf("bytes = %d, want %d", len(result.Bytes), len(payload))
	}
}

func TestProxyDownloadJSONEnvelopeErrors(t *testing.T) {
	cases := []struct {
		name  string
		body  string
		check func(error) bool
	}{
		{
			name:  "download_json_20004_is_upstream_not_found",
			body:  `{"code":"20004","message":"version not found"}`,
			check: func(err error) bool { return errors.Is(err, ErrUpstreamNotFound) },
		},
		{
			name:  "download_json_400_is_proxy_config",
			body:  `{"code":"400","message":"缺少必填参数: version"}`,
			check: func(err error) bool { return errors.Is(err, ErrProxyConfig) },
		},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			client, _ := newTestProxyClient(t, func(w http.ResponseWriter, r *http.Request) {
				w.Header().Set("Content-Type", "application/json")
				_, _ = w.Write([]byte(tc.body))
			})
			result, err := client.Download(context.Background(), "public", "alpha", "1.0.0")
			if !tc.check(err) {
				t.Fatalf("unexpected error: %v", err)
			}
			if len(result.Bytes) != 0 {
				t.Fatalf("json envelope must never be treated as zip bytes, got %d", len(result.Bytes))
			}
		})
	}
}

func TestProxyDownloadMD5FromHeader(t *testing.T) {
	payload := zipPayload(t, map[string]string{"SKILL.md": "body"})
	headerMD5 := "0123456789abcdef0123456789abcdef"
	client, _ := newTestProxyClient(t, func(w http.ResponseWriter, r *http.Request) {
		writeZipResponse(t, w, "application/zip", payload, headerMD5, "")
	})
	result, err := client.Download(context.Background(), "public", "alpha", "1.0.0")
	if err != nil {
		t.Fatalf("download: %v", err)
	}
	if result.MD5 != headerMD5 || !result.MD5FromHeader {
		t.Fatalf("md5 = %q fromHeader=%t, want header value", result.MD5, result.MD5FromHeader)
	}
}

func TestProxyDownloadMD5ComputedLocallyWhenHeaderMissing(t *testing.T) {
	payload := zipPayload(t, map[string]string{"SKILL.md": "body"})
	client, _ := newTestProxyClient(t, func(w http.ResponseWriter, r *http.Request) {
		writeZipResponse(t, w, "application/zip", payload, "", "")
	})
	result, err := client.Download(context.Background(), "public", "alpha", "1.0.0")
	if err != nil {
		t.Fatalf("download: %v", err)
	}
	if result.MD5FromHeader {
		t.Fatal("md5 must be computed locally when header missing")
	}
	if len(result.MD5) != 32 || !md5HexPattern.MatchString(result.MD5) {
		t.Fatalf("local md5 = %q, want 32 hex chars", result.MD5)
	}
}

func TestProxyDownloadResolvedVersionFromHeader(t *testing.T) {
	payload := zipPayload(t, map[string]string{"SKILL.md": "body"})
	client, _ := newTestProxyClient(t, func(w http.ResponseWriter, r *http.Request) {
		writeZipResponse(t, w, "application/zip", payload, "", "1.9.0")
	})
	result, err := client.Download(context.Background(), "public", "alpha", "1.0.0")
	if err != nil {
		t.Fatalf("download: %v", err)
	}
	if result.ResolvedVersion != "1.9.0" {
		t.Fatalf("resolved version = %q, want header value 1.9.0", result.ResolvedVersion)
	}
}

func TestProxyDownloadResolvedVersionFallsBackToRequested(t *testing.T) {
	payload := zipPayload(t, map[string]string{"SKILL.md": "body"})
	client, _ := newTestProxyClient(t, func(w http.ResponseWriter, r *http.Request) {
		writeZipResponse(t, w, "application/zip", payload, "", "")
	})
	result, err := client.Download(context.Background(), "public", "alpha", "1.0.0")
	if err != nil {
		t.Fatalf("download: %v", err)
	}
	if result.ResolvedVersion != "1.0.0" {
		t.Fatalf("resolved version = %q, want requested version", result.ResolvedVersion)
	}
}

func TestProxyCredentialsTravelInMultipartBodyOnly(t *testing.T) {
	client, recorder := newTestProxyClient(t, func(w http.ResponseWriter, r *http.Request) {
		writeJSONEnvelope(t, w, "0", "ok", detailFixture())
	})
	if _, err := client.Detail(context.Background(), "public", "alpha"); err != nil {
		t.Fatalf("detail: %v", err)
	}
	call := recorder.last()
	if call.method != http.MethodGet {
		t.Fatalf("method = %q, want GET", call.method)
	}
	if !strings.HasPrefix(call.contentType, "multipart/form-data") {
		t.Fatalf("content type = %q, want multipart/form-data", call.contentType)
	}
	if call.formFields["username"] != "reader" || call.formFields["password"] != "s3cr3t-pass" {
		t.Fatalf("form fields = %v, want username and password", call.formFields)
	}
	if call.query.Get("password") != "" || call.query.Get("username") != "" {
		t.Fatalf("credentials must never appear in query: %v", call.query)
	}
	raw := call.query.Encode()
	if strings.Contains(raw, "s3cr3t-pass") || strings.Contains(raw, "reader") {
		t.Fatalf("query leaked credentials: %q", raw)
	}
}

func TestProxyRequestTimeoutIsTransientNetError(t *testing.T) {
	client, _ := newTestProxyClient(t, func(w http.ResponseWriter, r *http.Request) {
		select {
		case <-time.After(2 * time.Second):
		case <-r.Context().Done():
			return
		}
		writeJSONEnvelope(t, w, "0", "ok", detailFixture())
	})
	client.client = &http.Client{Timeout: 100 * time.Millisecond}
	client.retries = 0
	_, err := client.Detail(context.Background(), "public", "alpha")
	var transient *TransientError
	if !errors.As(err, &transient) {
		t.Fatalf("want TransientError, got %v", err)
	}
	if transient.Code != "net" {
		t.Fatalf("code = %q, want net", transient.Code)
	}
}

func TestProxyBackoffSequenceCaps(t *testing.T) {
	want := []time.Duration{time.Second, 2 * time.Second, 4 * time.Second}
	for i, expected := range want {
		if got := proxyBackoff(i); got != expected {
			t.Fatalf("proxyBackoff(%d) = %s, want %s", i, got, expected)
		}
	}
	if got := proxyBackoff(9); got != maxProxyBackoff {
		t.Fatalf("proxyBackoff(9) = %s, want %s", got, maxProxyBackoff)
	}
}

func TestProxyClientDoesNotFollowRedirects(t *testing.T) {
	targetHit := false
	target := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		targetHit = true
		w.WriteHeader(http.StatusOK)
	}))
	defer target.Close()
	redirector := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		http.Redirect(w, r, target.URL, http.StatusTemporaryRedirect)
	}))
	defer redirector.Close()
	client := newProxyHTTPClient(proxySettings{BaseURL: redirector.URL, Username: "reader", Password: "reader-secret", Timeout: 5 * time.Second})
	client.retries = 0
	client.sleep = func(context.Context, time.Duration) {}
	if _, err := client.List(context.Background(), "public", 1, 10); err == nil {
		t.Fatal("redirect response must fail the request")
	}
	if targetHit {
		t.Fatal("proxy client must not follow redirects")
	}
}

func TestProxyTargetValidationRejectsSensitiveHosts(t *testing.T) {
	blocked := []string{
		"http://169.254.169.254:18080",
		"http://[fe80::1]:18080",
		"http://0.0.0.0:18080",
		"http://[::]:18080",
		"http://224.0.0.1:18080",
		"http://metadata.google.internal",
	}
	for _, raw := range blocked {
		if _, err := normalizeBaseURL(raw); err == nil {
			t.Fatalf("normalizeBaseURL(%q) must be rejected", raw)
		}
		if _, err := settingsFromControl(&RuntimeConfig{ProxyBaseURL: raw, Username: "reader", Password: "reader-secret", ProxyTimeout: "30s"}); err == nil {
			t.Fatalf("settingsFromControl(%q) must be rejected", raw)
		}
	}
	allowed := []string{"http://127.0.0.1:18080", "http://10.244.0.10:18080", "https://nacos-skill-proxy.agent-platform.svc.cluster.local:18080"}
	for _, raw := range allowed {
		if _, err := normalizeBaseURL(raw); err != nil {
			t.Fatalf("normalizeBaseURL(%q) must pass, got %v", raw, err)
		}
	}
}

func TestSyncerRedactsControlToken(t *testing.T) {
	syncer := &Syncer{cfg: Config{ControlToken: "control-token-value", ProxyPassword: "proxy-secret-value"}}
	got := syncer.redactAll("token=control-token-value proxy=proxy-secret-value")
	if strings.Contains(got, "control-token-value") || strings.Contains(got, "proxy-secret-value") {
		t.Fatalf("redacted text still leaks a secret: %q", got)
	}
}
