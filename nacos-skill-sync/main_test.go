package main

import (
	"strings"
	"testing"
	"time"
)

const slash = "/"

func httpURL(host string) string { return "http:" + slash + slash + host }

func validEnv() map[string]string {
	return map[string]string{
		envProxyBaseURL:  httpURL("nacos-skill-proxy.agent-platform.svc.cluster.local:18080"),
		envProxyUsername: "reader",
		envProxyPassword: "s3cr3t-pass",
		envControlURL:    httpURL("platform-backend.agent-platform.svc.cluster.local:8080"),
		envControlToken:  "control-token",
	}
}

func envGetter(env map[string]string) func(string) string {
	return func(key string) string { return env[key] }
}

func TestLoadConfigAllowsEmptyProxyBaseURL(t *testing.T) {
	env := validEnv()
	delete(env, envProxyBaseURL)
	cfg, err := loadConfig(envGetter(env))
	if err != nil {
		t.Fatalf("want nil error for empty proxy base url, got %v", err)
	}
	if cfg.ProxyBaseURL != "" {
		t.Fatalf("proxy base url = %q, want empty", cfg.ProxyBaseURL)
	}
}

func TestLoadConfigAllowsEmptyProxyUsername(t *testing.T) {
	env := validEnv()
	delete(env, envProxyUsername)
	cfg, err := loadConfig(envGetter(env))
	if err != nil {
		t.Fatalf("want nil error for empty proxy username, got %v", err)
	}
	if cfg.ProxyUsername != "" {
		t.Fatalf("proxy username = %q, want empty", cfg.ProxyUsername)
	}
}

func TestLoadConfigAllowsEmptyProxyPassword(t *testing.T) {
	env := validEnv()
	env[envProxyPassword] = "   "
	cfg, err := loadConfig(envGetter(env))
	if err != nil {
		t.Fatalf("want nil error for empty proxy password, got %v", err)
	}
	if cfg.ProxyPassword != "" {
		t.Fatalf("proxy password = %q, want empty", cfg.ProxyPassword)
	}
}

func TestLoadConfigRejectsMissingControlURL(t *testing.T) {
	env := validEnv()
	delete(env, envControlURL)
	if _, err := loadConfig(envGetter(env)); err == nil {
		t.Fatal("want error for missing control url")
	}
}

func TestLoadConfigRejectsMissingControlToken(t *testing.T) {
	env := validEnv()
	delete(env, envControlToken)
	if _, err := loadConfig(envGetter(env)); err == nil {
		t.Fatal("want error for missing control token")
	}
}

func TestLoadConfigDefaults(t *testing.T) {
	cfg, err := loadConfig(envGetter(validEnv()))
	if err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	if cfg.Namespace != defaultNamespace {
		t.Fatalf("namespace = %q, want %q", cfg.Namespace, defaultNamespace)
	}
	if cfg.ProxyTimeout != defaultProxyTimeout {
		t.Fatalf("proxy timeout = %s, want %s", cfg.ProxyTimeout, defaultProxyTimeout)
	}
	if cfg.ControlTimeout != defaultControlTimeout {
		t.Fatalf("control timeout = %s, want %s", cfg.ControlTimeout, defaultControlTimeout)
	}
	if cfg.Interval != defaultInterval {
		t.Fatalf("interval = %s, want %s", cfg.Interval, defaultInterval)
	}
	if cfg.Jitter != defaultJitter {
		t.Fatalf("jitter = %s, want %s", cfg.Jitter, defaultJitter)
	}
	if cfg.RoundTimeout != defaultRoundTimeout {
		t.Fatalf("round timeout = %s, want %s", cfg.RoundTimeout, defaultRoundTimeout)
	}
	if cfg.MaxBatch != defaultMaxBatch {
		t.Fatalf("max batch = %d, want %d", cfg.MaxBatch, defaultMaxBatch)
	}
	if cfg.MaxBatchBytes != defaultMaxBatchBytes {
		t.Fatalf("max batch bytes = %d, want %d", cfg.MaxBatchBytes, defaultMaxBatchBytes)
	}
	if cfg.MaxZipBytes != defaultMaxZipBytes {
		t.Fatalf("max zip bytes = %d, want %d", cfg.MaxZipBytes, defaultMaxZipBytes)
	}
	if cfg.HTTPAddr != defaultHTTPAddr {
		t.Fatalf("http addr = %q, want %q", cfg.HTTPAddr, defaultHTTPAddr)
	}
	if !cfg.Apply || cfg.Evict || cfg.Once {
		t.Fatalf("defaults must be apply=true evict=false once=false, got apply=%t evict=%t once=%t", cfg.Apply, cfg.Evict, cfg.Once)
	}
	if len(cfg.Allowlist) != 1 || cfg.Allowlist[0] != allowlistAny {
		t.Fatalf("allowlist = %v, want [*]", cfg.Allowlist)
	}
}

func TestLoadConfigEmptyNamespaceFallsBackToPublic(t *testing.T) {
	env := validEnv()
	env[envNamespace] = ""
	cfg, err := loadConfig(envGetter(env))
	if err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	if cfg.Namespace != "public" {
		t.Fatalf("namespace = %q, want public", cfg.Namespace)
	}
}

func TestLoadConfigAcceptsNamespaceOverride(t *testing.T) {
	env := validEnv()
	env[envNamespace] = "team-a"
	cfg, err := loadConfig(envGetter(env))
	if err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	if cfg.Namespace != "team-a" {
		t.Fatalf("namespace = %q, want team-a", cfg.Namespace)
	}
}

func TestLoadConfigNormalizesProxyBaseURL(t *testing.T) {
	env := validEnv()
	env[envProxyBaseURL] = " " + httpURL("proxy.local:18080") + slash + slash + " "
	cfg, err := loadConfig(envGetter(env))
	if err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	if cfg.ProxyBaseURL != httpURL("proxy.local:18080") {
		t.Fatalf("proxy base url = %q, want trailing slash trimmed", cfg.ProxyBaseURL)
	}
}

func TestLoadConfigRejectsInvalidValues(t *testing.T) {
	cases := []struct {
		name  string
		key   string
		value string
	}{
		{"namespace_with_space", envNamespace, "team a"},
		{"namespace_with_slash", envNamespace, "team/a"},
		{"namespace_with_question_mark", envNamespace, "team?a"},
		{"namespace_with_cjk", envNamespace, "团队空间"},
		{"namespace_too_long", envNamespace, strings.Repeat("a", 129)},
		{"namespace_leading_dash", envNamespace, "-team"},
		{"proxy_timeout_equal_20s", envProxyTimeout, "20s"},
		{"proxy_timeout_below_20s", envProxyTimeout, "10s"},
		{"proxy_timeout_unparsable", envProxyTimeout, "abc"},
		{"interval_below_10s", envInterval, "5s"},
		{"interval_unparsable", envInterval, "abc"},
		{"jitter_negative", envJitter, "-1s"},
		{"round_timeout_zero", envRoundTimeout, "0s"},
		{"round_timeout_negative", envRoundTimeout, "-5s"},
		{"control_timeout_zero", envControlTimeout, "0s"},
		{"max_batch_zero", envMaxBatch, "0"},
		{"max_batch_over_limit", envMaxBatch, "21"},
		{"max_batch_unparsable", envMaxBatch, "many"},
		{"apply_not_bool", envApply, "yes"},
		{"evict_not_bool", envEvict, "1"},
		{"once_not_bool", envOnce, "on"},
		{"allowlist_missing_slash", envAllowlist, "oaf-demo"},
		{"allowlist_trailing_slash", envAllowlist, "oaf-demo/"},
		{"max_batch_bytes_zero", envMaxBatchBytes, "0"},
		{"max_batch_bytes_negative", envMaxBatchBytes, "-1"},
		{"max_zip_bytes_zero", envMaxZipBytes, "0"},
		{"max_zip_bytes_unparsable", envMaxZipBytes, "big"},
		{"proxy_base_url_without_scheme", envProxyBaseURL, "proxy.local:18080"},
		{"proxy_base_url_without_host", envProxyBaseURL, "http:" + slash + slash},
		{"proxy_base_url_unsupported_scheme", envProxyBaseURL, "ftp:" + slash + slash + "proxy.local"},
		{"control_url_without_scheme", envControlURL, "platform-backend:8080"},
		{"control_url_without_host", envControlURL, "http:" + slash + slash},
		{"proxy_username_too_long", envProxyUsername, strings.Repeat("u", 129)},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			env := validEnv()
			env[tc.key] = tc.value
			if _, err := loadConfig(envGetter(env)); err == nil {
				t.Fatalf("want error for %s=%q", tc.key, tc.value)
			}
		})
	}
}

func TestLoadConfigAcceptsBoundaryValues(t *testing.T) {
	env := validEnv()
	env[envProxyTimeout] = "21s"
	env[envInterval] = "10s"
	env[envJitter] = "0s"
	env[envRoundTimeout] = "1s"
	env[envControlTimeout] = "1s"
	env[envMaxBatch] = "1"
	env[envMaxBatchBytes] = "1"
	env[envMaxZipBytes] = "1"
	env[envApply] = "TRUE"
	env[envEvict] = "False"
	env[envOnce] = "true"
	env[envNamespace] = strings.Repeat("a", 128)
	cfg, err := loadConfig(envGetter(env))
	if err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	if cfg.ProxyTimeout != 21*time.Second {
		t.Fatalf("proxy timeout = %s, want 21s", cfg.ProxyTimeout)
	}
	if cfg.Interval != 10*time.Second {
		t.Fatalf("interval = %s, want 10s", cfg.Interval)
	}
	if !cfg.Apply || cfg.Evict || !cfg.Once {
		t.Fatalf("boolean parsing wrong: apply=%t evict=%t once=%t", cfg.Apply, cfg.Evict, cfg.Once)
	}
	if cfg.MaxBatch != 1 {
		t.Fatalf("max batch = %d, want 1", cfg.MaxBatch)
	}
}

func TestParseAllowlistEntries(t *testing.T) {
	entries, err := parseAllowlist(" oaf-demo/demo-skill , * , oaf-other/other-skill ,, ")
	if err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	want := []string{"oaf-demo/demo-skill", "*", "oaf-other/other-skill"}
	if len(entries) != len(want) {
		t.Fatalf("entries = %v, want %v", entries, want)
	}
	for i, entry := range want {
		if entries[i] != entry {
			t.Fatalf("entries[%d] = %q, want %q", i, entries[i], entry)
		}
	}
}

func TestParseAllowlistEmptyStaysEmpty(t *testing.T) {
	entries, err := parseAllowlist("")
	if err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	if len(entries) != 0 {
		t.Fatalf("entries = %v, want empty", entries)
	}
}

func TestParseAllowlistAcceptsServiceWildcard(t *testing.T) {
	entries, err := parseAllowlist("oaf-demo/*, oaf-other/alpha")
	if err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	if len(entries) != 2 || entries[0] != "oaf-demo/*" || entries[1] != "oaf-other/alpha" {
		t.Fatalf("entries = %v, want service wildcard kept", entries)
	}
}

func TestParseAllowlistRejectsWildcardService(t *testing.T) {
	for _, raw := range []string{"*/alpha", "*/ skill"} {
		if entries, err := parseAllowlist(raw); err == nil {
			t.Fatalf("entry %q accepted as %v, want error", raw, entries)
		}
	}
}

func TestRedactSecretReplacesPassword(t *testing.T) {
	got := redactSecret("request failed password=hunter2 retry", "hunter2")
	if strings.Contains(got, "hunter2") {
		t.Fatalf("redacted message still contains secret: %q", got)
	}
	if !strings.Contains(got, "***") {
		t.Fatalf("redacted message missing mask: %q", got)
	}
}

func TestRedactSecretSkipsShortSecrets(t *testing.T) {
	raw := "parsing oaf-demo"
	if got := redactSecret(raw, "p"); got != raw {
		t.Fatalf("one byte secret must be left alone, got %q", got)
	}
	if got := redactSecret(raw, "ars"); got != raw {
		t.Fatalf("three byte secret must be left alone, got %q", got)
	}
	if got := redactSecret(raw, ""); got != raw {
		t.Fatalf("empty secret must be left alone, got %q", got)
	}
	if got := redactSecret(raw, "pars"); got != "***ing oaf-demo" {
		t.Fatalf("four byte secret must be replaced, got %q", got)
	}
}
