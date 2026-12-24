package service

import (
	"errors"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"agent-manager/backend/internal/store"
)

func verifyInput(baseURL string) SkillSyncVerifyInput {
	return SkillSyncVerifyInput{
		ProxyBaseURL: baseURL,
		Namespace:    "public",
		Username:     "reader-ro",
		Password:     testSyncPageSecret,
		ProxyTimeout: "30s",
	}
}

func seedVerifySource(t *testing.T, core *Core, password string) store.NacosSkillSyncSource {
	t.Helper()
	key, err := core.skillSyncKey()
	if err != nil {
		t.Fatal(err)
	}
	ciphertext, err := encryptSkillSyncSecret(key, password)
	if err != nil {
		t.Fatal(err)
	}
	return seedSkillSyncSourceRow(t, core, 0, "http://proxy-a.internal:18080", "public", "reader-ro", ciphertext)
}

func newVerifyProxy(t *testing.T, handler http.HandlerFunc) *httptest.Server {
	t.Helper()
	server := httptest.NewServer(handler)
	t.Cleanup(server.Close)
	return server
}

func writeVerifyJSON(w http.ResponseWriter, body string) {
	if body == "" {
		body = `{}`
	}
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(http.StatusOK)
	_, _ = w.Write([]byte(body))
}

func TestSkillSyncVerifySuccessAndRequestShape(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	server := newVerifyProxy(t, func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/api/nacos/ai/skills/list" {
			t.Errorf("path = %q, want /api/nacos/ai/skills/list", r.URL.Path)
		}
		if r.Method != http.MethodGet {
			t.Errorf("method = %q, want GET", r.Method)
		}
		if err := r.ParseMultipartForm(1 << 20); err != nil {
			t.Errorf("parse multipart body: %v", err)
		}
		if got := r.FormValue("username"); got != "reader-ro" {
			t.Errorf("multipart username = %q, want reader-ro", got)
		}
		if got := r.FormValue("password"); got != testSyncPageSecret {
			t.Errorf("multipart password = %q, want %q", got, testSyncPageSecret)
		}
		query := r.URL.Query()
		if query.Get("namespaceId") != "public" {
			t.Errorf("namespaceId = %q, want public", query.Get("namespaceId"))
		}
		if query.Get("pageNo") != "1" || query.Get("pageSize") != "1" {
			t.Errorf("paging query = %v, want pageNo=1 and pageSize=1", query)
		}
		if _, ok := query["password"]; ok {
			t.Errorf("credentials must stay out of the query: %v", query)
		}
		if _, ok := query["username"]; ok {
			t.Errorf("credentials must stay out of the query: %v", query)
		}
		writeVerifyJSON(w, `{"code":"0","message":"ok","data":{"total":7,"skills":[]}}`)
	})
	result, err := core.SkillSyncVerify(verifyInput(server.URL))
	if err != nil {
		t.Fatalf("verify: %v", err)
	}
	if !result.OK || result.Status != skillSyncVerifyStatusOK {
		t.Fatalf("result = %+v, want ok", result)
	}
	if result.SkillCount != 7 {
		t.Fatalf("skillCount = %d, want 7", result.SkillCount)
	}
	if result.HTTPStatus != http.StatusOK {
		t.Fatalf("httpStatus = %d, want 200", result.HTTPStatus)
	}
	if result.UpstreamCode != "0" {
		t.Fatalf("upstreamCode = %q, want 0", result.UpstreamCode)
	}
	if result.DurationMs < 0 || result.DurationMs > 5000 {
		t.Fatalf("durationMs = %d, want a plausible measurement", result.DurationMs)
	}
	if _, parseErr := time.Parse(time.RFC3339, result.CheckedAt); parseErr != nil {
		t.Fatalf("checkedAt = %q, want RFC3339", result.CheckedAt)
	}
	if !strings.Contains(result.Message, "7") || !strings.Contains(result.Message, "public") {
		t.Fatalf("message = %q, want skill count and namespace", result.Message)
	}
}

func TestSkillSyncVerifyClassifiesUpstreamEnvelopes(t *testing.T) {
	cases := []struct {
		name       string
		body       string
		wantStatus string
		wantCode   string
	}{
		{name: "code_401", body: `{"code":"401","message":"unauthorized"}`, wantStatus: skillSyncVerifyStatusAuthFailed, wantCode: "401"},
		{name: "code_403", body: `{"code":"403","message":"forbidden"}`, wantStatus: skillSyncVerifyStatusAuthFailed, wantCode: "403"},
		{name: "code_400", body: `{"code":"400","message":"bad request"}`, wantStatus: skillSyncVerifyStatusConfigError, wantCode: "400"},
		{name: "code_404", body: `{"code":"404","message":"no path"}`, wantStatus: skillSyncVerifyStatusConfigError, wantCode: "404"},
		{name: "code_405", body: `{"code":"405","message":"no method"}`, wantStatus: skillSyncVerifyStatusConfigError, wantCode: "405"},
		{name: "code_20004", body: `{"code":"20004","message":"not found"}`, wantStatus: skillSyncVerifyStatusNotFound, wantCode: "20004"},
		{name: "code_500", body: `{"code":"500","message":"boom"}`, wantStatus: skillSyncVerifyStatusUpstream, wantCode: "500"},
		{name: "numeric_code", body: `{"code":403,"message":"forbidden"}`, wantStatus: skillSyncVerifyStatusAuthFailed, wantCode: "403"},
		{name: "invalid_json", body: `not-json`, wantStatus: skillSyncVerifyStatusUpstream},
		{name: "missing_envelope_code", body: `{"message":"?"}`, wantStatus: skillSyncVerifyStatusUpstream},
		{name: "missing_total", body: `{"code":"0","data":{}}`, wantStatus: skillSyncVerifyStatusUpstream, wantCode: "0"},
		{name: "negative_total", body: `{"code":"0","data":{"total":-1}}`, wantStatus: skillSyncVerifyStatusUpstream, wantCode: "0"},
		{name: "zero_total_is_ok", body: `{"code":"0","data":{"total":0}}`, wantStatus: skillSyncVerifyStatusOK, wantCode: "0"},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			core, _, cleanup := newTestCore(t)
			defer cleanup()
			server := newVerifyProxy(t, func(w http.ResponseWriter, r *http.Request) {
				writeVerifyJSON(w, tc.body)
			})
			result, err := core.SkillSyncVerify(verifyInput(server.URL))
			if err != nil {
				t.Fatalf("verify: %v", err)
			}
			if result.Status != tc.wantStatus {
				t.Fatalf("status = %q, want %q (message %q)", result.Status, tc.wantStatus, result.Message)
			}
			if result.UpstreamCode != tc.wantCode {
				t.Fatalf("upstreamCode = %q, want %q", result.UpstreamCode, tc.wantCode)
			}
			if result.OK != (tc.wantStatus == skillSyncVerifyStatusOK) {
				t.Fatalf("ok = %t, want %t", result.OK, tc.wantStatus == skillSyncVerifyStatusOK)
			}
			if result.Message == "" {
				t.Fatal("message must not be empty")
			}
			if tc.wantStatus != skillSyncVerifyStatusOK && result.SkillCount != 0 {
				t.Fatalf("skillCount = %d, want 0", result.SkillCount)
			}
			if len([]rune(result.Message)) > skillSyncVerifyMessageLimit {
				t.Fatalf("message length = %d, want <= %d", len([]rune(result.Message)), skillSyncVerifyMessageLimit)
			}
		})
	}
}

func TestSkillSyncVerifyClassifiesUpstreamHTTPStatus(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	server := newVerifyProxy(t, func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusBadGateway)
		_, _ = w.Write([]byte("<html>bad gateway</html>"))
	})
	result, err := core.SkillSyncVerify(verifyInput(server.URL))
	if err != nil {
		t.Fatalf("verify: %v", err)
	}
	if result.Status != skillSyncVerifyStatusUpstream {
		t.Fatalf("status = %q, want %q", result.Status, skillSyncVerifyStatusUpstream)
	}
	if result.HTTPStatus != http.StatusBadGateway {
		t.Fatalf("httpStatus = %d, want 502", result.HTTPStatus)
	}
	if !strings.Contains(result.Message, "502") {
		t.Fatalf("message = %q, want it to mention HTTP 502", result.Message)
	}
}

func TestSkillSyncVerifyNetworkError(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {}))
	target := server.URL
	server.Close()
	result, err := core.SkillSyncVerify(verifyInput(target))
	if err != nil {
		t.Fatalf("verify: %v", err)
	}
	if result.Status != skillSyncVerifyStatusNetworkError {
		t.Fatalf("status = %q, want %q (message %q)", result.Status, skillSyncVerifyStatusNetworkError, result.Message)
	}
	if result.HTTPStatus != 0 {
		t.Fatalf("httpStatus = %d, want 0", result.HTTPStatus)
	}
	if strings.Contains(result.Message, "namespaceId") {
		t.Fatalf("message = %q, must not echo the request query", result.Message)
	}
}

func TestSkillSyncVerifyTimeoutIsCappedAtTenSeconds(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	server := newVerifyProxy(t, func(w http.ResponseWriter, r *http.Request) {
		select {
		case <-time.After(30 * time.Second):
		case <-r.Context().Done():
		}
	})
	input := verifyInput(server.URL)
	input.ProxyTimeout = "60s"
	startedAt := time.Now()
	result, err := core.SkillSyncVerify(input)
	elapsed := time.Since(startedAt)
	if err != nil {
		t.Fatalf("verify: %v", err)
	}
	if result.Status != skillSyncVerifyStatusTimeout {
		t.Fatalf("status = %q, want %q (message %q)", result.Status, skillSyncVerifyStatusTimeout, result.Message)
	}
	if result.HTTPStatus != 0 {
		t.Fatalf("httpStatus = %d, want 0", result.HTTPStatus)
	}
	if elapsed > 15*time.Second {
		t.Fatalf("verify took %s, want the 10s cap to apply", elapsed)
	}
	if !strings.Contains(result.Message, "10s") {
		t.Fatalf("message = %q, want it to mention the capped timeout", result.Message)
	}
}

func TestSkillSyncVerifyReusesStoredPasswordForSameEndpoint(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	server := newVerifyProxy(t, func(w http.ResponseWriter, r *http.Request) {
		if err := r.ParseMultipartForm(1 << 20); err != nil {
			t.Errorf("parse multipart body: %v", err)
		}
		if got := r.FormValue("password"); got != "stored-secret-value" {
			t.Errorf("multipart password = %q, want the stored plaintext", got)
		}
		writeVerifyJSON(w, `{"code":"0","data":{"total":1}}`)
	})
	key, err := core.skillSyncKey()
	if err != nil {
		t.Fatal(err)
	}
	ciphertext, err := encryptSkillSyncSecret(key, "stored-secret-value")
	if err != nil {
		t.Fatal(err)
	}
	seeded := seedSkillSyncSourceRow(t, core, 0, server.URL, "public", "reader-ro", ciphertext)
	sourceID := int64(seeded.ID)
	input := SkillSyncVerifyInput{
		SourceID:     &sourceID,
		ProxyBaseURL: server.URL + "/",
		Namespace:    "team-a",
		Username:     "reader-ro",
		Password:     "",
		ProxyTimeout: "30s",
	}
	result, err := core.SkillSyncVerify(input)
	if err != nil {
		t.Fatalf("verify with stored password: %v", err)
	}
	if result.Status != skillSyncVerifyStatusOK || !result.OK {
		t.Fatalf("result = %+v, want ok", result)
	}
}

func TestSkillSyncVerifyOverridePasswordWinsOverSourceID(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	seeded := seedVerifySource(t, core, "stored-secret-value")
	server := newVerifyProxy(t, func(w http.ResponseWriter, r *http.Request) {
		if err := r.ParseMultipartForm(1 << 20); err != nil {
			t.Errorf("parse multipart body: %v", err)
		}
		if got := r.FormValue("password"); got != "form-secret-value" {
			t.Errorf("multipart password = %q, want the form override", got)
		}
		writeVerifyJSON(w, `{"code":"0","data":{"total":1}}`)
	})
	sourceID := int64(seeded.ID)
	input := verifyInput(server.URL)
	input.SourceID = &sourceID
	input.Password = "form-secret-value"
	result, err := core.SkillSyncVerify(input)
	if err != nil {
		t.Fatalf("verify with override password: %v", err)
	}
	if result.Status != skillSyncVerifyStatusOK {
		t.Fatalf("result = %+v, want ok", result)
	}
}

func TestSkillSyncVerifyRejectsStoredPasswordReuse(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	seeded := seedVerifySource(t, core, "stored-secret-value")
	sourceID := int64(seeded.ID)
	unknownID := int64(4242)
	cases := []struct {
		name    string
		input   SkillSyncVerifyInput
		message string
	}{
		{name: "endpoint_differs", input: SkillSyncVerifyInput{SourceID: &sourceID, ProxyBaseURL: "http://proxy-b.internal:18080", Namespace: "public", Username: "reader-ro"}, message: "password is required when endpoint or username differs"},
		{name: "username_differs", input: SkillSyncVerifyInput{SourceID: &sourceID, ProxyBaseURL: "http://proxy-a.internal:18080", Namespace: "public", Username: "reader-other"}, message: "password is required when endpoint or username differs"},
		{name: "source_not_found", input: SkillSyncVerifyInput{SourceID: &unknownID, ProxyBaseURL: "http://proxy-a.internal:18080", Namespace: "public", Username: "reader-ro"}, message: "source 4242 not found"},
		{name: "missing_source_id", input: SkillSyncVerifyInput{ProxyBaseURL: "http://proxy-a.internal:18080", Namespace: "public", Username: "reader-ro"}, message: "password is required"},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			if _, err := core.SkillSyncVerify(tc.input); !errors.Is(err, ErrInvalidForm) {
				t.Fatalf("want ErrInvalidForm, got %v", err)
			} else if !strings.Contains(err.Error(), tc.message) {
				t.Fatalf("error = %q, want it to mention %q", err.Error(), tc.message)
			}
		})
	}
}

func TestSkillSyncVerifyRejectsInvalidInput(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	negative := int64(-1)
	cases := []struct {
		name   string
		mutate func(*SkillSyncVerifyInput)
	}{
		{"missing_base_url", func(in *SkillSyncVerifyInput) { in.ProxyBaseURL = "" }},
		{"bad_scheme", func(in *SkillSyncVerifyInput) { in.ProxyBaseURL = "ftp://proxy.internal" }},
		{"missing_username", func(in *SkillSyncVerifyInput) { in.Username = "  " }},
		{"username_too_long", func(in *SkillSyncVerifyInput) { in.Username = strings.Repeat("a", skillSyncUsernameLimit+1) }},
		{"bad_namespace", func(in *SkillSyncVerifyInput) { in.Namespace = "bad namespace" }},
		{"password_too_long", func(in *SkillSyncVerifyInput) { in.Password = strings.Repeat("a", skillSyncPasswordLimit+1) }},
		{"timeout_too_small", func(in *SkillSyncVerifyInput) { in.ProxyTimeout = "20s" }},
		{"timeout_not_duration", func(in *SkillSyncVerifyInput) { in.ProxyTimeout = "soon" }},
		{"negative_source_id", func(in *SkillSyncVerifyInput) { in.SourceID = &negative }},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			input := verifyInput("http://proxy-a.internal:18080")
			tc.mutate(&input)
			if _, err := core.SkillSyncVerify(input); !errors.Is(err, ErrInvalidForm) {
				t.Fatalf("want ErrInvalidForm, got %v", err)
			}
		})
	}
}

func TestSkillSyncVerifySanitizesAndTruncatesMessage(t *testing.T) {
	client := skillSyncVerifyClient{password: "super-secret-password"}
	raw := "connect failed for super-secret-password\n\twith control chars"
	cleaned := client.sanitizeMessage(raw)
	if strings.Contains(cleaned, "super-secret-password") {
		t.Fatalf("message = %q, must redact the password", cleaned)
	}
	if !strings.Contains(cleaned, skillSyncVerifyRedacted) {
		t.Fatalf("message = %q, want the redaction marker", cleaned)
	}
	if strings.ContainsAny(cleaned, "\n\t") {
		t.Fatalf("message = %q, must drop control characters", cleaned)
	}
	shortClient := skillSyncVerifyClient{password: "abc"}
	if got := shortClient.sanitizeMessage("abc stays readable"); got != "abc stays readable" {
		t.Fatalf("message = %q, want short secrets left alone", got)
	}
	long := client.sanitizeMessage(strings.Repeat("长", skillSyncVerifyMessageLimit*2))
	if count := len([]rune(long)); count > skillSyncVerifyMessageLimit {
		t.Fatalf("message length = %d, want <= %d runes", count, skillSyncVerifyMessageLimit)
	}
}

func TestSkillSyncVerifyNeverEchoesPasswordOrQuery(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	server := newVerifyProxy(t, func(w http.ResponseWriter, r *http.Request) {
		writeVerifyJSON(w, `{"code":"403","message":"forbidden for `+testSyncPageSecret+`"}`)
	})
	result, err := core.SkillSyncVerify(verifyInput(server.URL))
	if err != nil {
		t.Fatalf("verify: %v", err)
	}
	joined := result.Message + result.UpstreamCode + result.Status + result.CheckedAt
	if strings.Contains(joined, testSyncPageSecret) {
		t.Fatalf("result = %+v, must not echo the password", result)
	}
	if strings.Contains(joined, "namespaceId") || strings.Contains(joined, server.URL) {
		t.Fatalf("result = %+v, must not echo the request url or query", result)
	}
	if result.Status != skillSyncVerifyStatusAuthFailed || result.UpstreamCode != "403" {
		t.Fatalf("result = %+v, want auth_failed with upstream code 403", result)
	}
}

func TestSkillSyncVerifyDoesNotFollowRedirects(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	targetHit := false
	target := newVerifyProxy(t, func(w http.ResponseWriter, r *http.Request) {
		targetHit = true
		writeVerifyJSON(w, `{"code":"0","message":"ok","data":{"total":1}}`)
	})
	redirector := newVerifyProxy(t, func(w http.ResponseWriter, r *http.Request) {
		http.Redirect(w, r, target.URL, http.StatusTemporaryRedirect)
	})
	result, err := core.SkillSyncVerify(verifyInput(redirector.URL))
	if err != nil {
		t.Fatalf("verify: %v", err)
	}
	if result.OK || result.HTTPStatus != http.StatusTemporaryRedirect {
		t.Fatalf("result = %+v, want a non-ok 307 result without following", result)
	}
	if targetHit {
		t.Fatal("verify must not follow redirects with credentials")
	}
}

func TestSkillSyncVerifyRejectsBlockedTargets(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	blocked := []string{
		"http://169.254.169.254:18080",
		"http://[fe80::1]:18080",
		"http://0.0.0.0:18080",
		"http://[::]:18080",
		"http://224.0.0.1:18080",
		"http://metadata.google.internal",
	}
	for _, base := range blocked {
		if _, err := core.SkillSyncVerify(verifyInput(base)); !errors.Is(err, ErrInvalidForm) {
			t.Fatalf("SkillSyncVerify(%q) err = %v, want ErrInvalidForm", base, err)
		}
	}
	for _, base := range []string{"http://127.0.0.1:18080", "http://proxy-a.internal:18080", "http://10.244.0.10:18080"} {
		if _, err := normalizeSkillSyncBaseURL(base); err != nil {
			t.Fatalf("normalizeSkillSyncBaseURL(%q) = %v, want allowed", base, err)
		}
	}
}
