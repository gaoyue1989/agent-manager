package service

import (
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

func TestProbeURLAndIPValidation(t *testing.T) {
	prev := allowLoopbackProbeForTest
	allowLoopbackProbeForTest = false
	t.Cleanup(func() { allowLoopbackProbeForTest = prev })

	blockedURLs := []string{
		"http://127.0.0.1:8080/mcp",
		"http://localhost:8080/mcp",
		"http://sub.localhost./mcp",
		"http://0.0.0.0:8080/mcp",
		"http://169.254.169.254/latest/meta-data/",
		"http://[::1]:8080/mcp",
		"http://[::]:8080/mcp",
		"http://[fe80::1]/mcp",
		"http://[::ffff:127.0.0.1]:8080/mcp",
		"ftp://example.com/mcp",
		"not-a-url",
	}
	for _, raw := range blockedURLs {
		if err := validateProbeURL(raw); err == nil {
			t.Errorf("expected validateProbeURL(%q) to fail, got nil", raw)
		}
	}

	allowedURLs := []string{
		"http://10.244.0.10:8100/mcp",
		"https://8.8.8.8/v1",
		"https://api.example.com/v1",
	}
	for _, raw := range allowedURLs {
		if err := validateProbeURL(raw); err != nil {
			t.Errorf("expected validateProbeURL(%q) to succeed, got %v", raw, err)
		}
	}

	if err := checkProbeIP(net.ParseIP("169.254.1.1")); err == nil || !strings.Contains(err.Error(), "link-local") {
		t.Errorf("expected link-local error, got %v", err)
	}
	if err := checkProbeIP(net.ParseIP("::ffff:127.0.0.1")); err == nil || !strings.Contains(err.Error(), "loopback") {
		t.Errorf("expected loopback error for ipv4-mapped ipv6, got %v", err)
	}
}

func TestProbeHTTPClientBlocksRedirects(t *testing.T) {
	prev := allowLoopbackProbeForTest
	allowLoopbackProbeForTest = true
	t.Cleanup(func() { allowLoopbackProbeForTest = prev })

	targetHit := false
	target := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		targetHit = true
		w.WriteHeader(http.StatusOK)
	}))
	defer target.Close()

	redirector := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		http.Redirect(w, r, target.URL, http.StatusFound)
	}))
	defer redirector.Close()

	client := newProbeHTTPClient(5)
	resp, err := client.Get(redirector.URL)
	if err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusFound {
		t.Fatalf("expected 302 without following redirect, got %d", resp.StatusCode)
	}
	if targetHit {
		t.Fatalf("redirect target should not have been requested")
	}
}

func TestProbeHTTPClientIgnoresEnvProxyForSSRF(t *testing.T) {
	prev := allowLoopbackProbeForTest
	allowLoopbackProbeForTest = false
	t.Cleanup(func() { allowLoopbackProbeForTest = prev })

	proxyHit := false
	proxySrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		proxyHit = true
		w.WriteHeader(http.StatusOK)
		_, _ = w.Write([]byte("proxied-secret"))
	}))
	defer proxySrv.Close()

	t.Setenv("HTTP_PROXY", proxySrv.URL)
	t.Setenv("HTTPS_PROXY", proxySrv.URL)
	t.Setenv("NO_PROXY", "")

	client := newProbeHTTPClient(5)
	for _, raw := range []string{"http://127.0.0.1:8080/mcp", "http://localhost:8080/mcp", "http://169.254.169.254/latest/meta-data/"} {
		resp, err := client.Get(raw)
		if resp != nil {
			resp.Body.Close()
		}
		if err == nil {
			t.Fatalf("expected SSRF block for %s even with HTTP_PROXY set, got nil error", raw)
		}
	}
	if proxyHit {
		t.Fatalf("probe client must not route requests through HTTP_PROXY")
	}
}

func TestProbeHTTPClientDropsEnvProxyFunc(t *testing.T) {
	prev := allowLoopbackProbeForTest
	allowLoopbackProbeForTest = false
	t.Cleanup(func() { allowLoopbackProbeForTest = prev })

	proxyHit := false
	proxySrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		proxyHit = true
		w.WriteHeader(http.StatusOK)
	}))
	defer proxySrv.Close()

	t.Setenv("HTTP_PROXY", proxySrv.URL)
	t.Setenv("HTTPS_PROXY", proxySrv.URL)
	t.Setenv("NO_PROXY", "")

	client := newProbeHTTPClient(5)
	transport, ok := client.Transport.(*http.Transport)
	if !ok {
		t.Fatalf("expected *http.Transport, got %T", client.Transport)
	}
	if transport.Proxy != nil {
		t.Errorf("probe transport must drop the Proxy func cloned from http.DefaultTransport, got %T", transport.Proxy)
	}

	_, err := client.Get("http://169.254.169.254/latest/meta-data/")
	if err == nil {
		t.Fatalf("expected link-local target to be blocked")
	}
	if !strings.Contains(err.Error(), "link-local") || strings.Contains(err.Error(), "loopback") {
		t.Errorf("expected the target itself to be rejected as link-local, got %v", err)
	}
	if proxyHit {
		t.Errorf("probe client must not route requests through HTTP_PROXY")
	}
}
