package main

import (
	"net/http"
	"testing"
	"time"
)

func TestNewProxyHTTPTransportIgnoresEnvironmentProxy(t *testing.T) {
	t.Setenv("HTTP_PROXY", "http://127.0.0.1:1")
	t.Setenv("HTTPS_PROXY", "http://127.0.0.1:1")
	transport := newProxyHTTPTransport()
	if transport.Proxy != nil {
		t.Fatal("transport.Proxy is set, want nil")
	}
	client := newProxyHTTPClient(proxySettings{BaseURL: "http://nacos-skill-proxy.example", Timeout: time.Second})
	clientTransport, ok := client.client.Transport.(*http.Transport)
	if !ok {
		t.Fatalf("client transport type = %T, want *http.Transport", client.client.Transport)
	}
	if clientTransport.Proxy != nil {
		t.Fatal("client transport proxy is set, want nil")
	}
}
