package main

import (
	"context"
	"errors"
	"fmt"
	"log"
	"net"
	"net/http"
	"net/url"
	"os"
	"os/signal"
	"regexp"
	"strconv"
	"strings"
	"syscall"
	"time"
)

var buildSHA = "unknown"

const (
	envProxyBaseURL   = "NACOS_SYNC_PROXY_BASE_URL"
	envProxyUsername  = "NACOS_SYNC_PROXY_USERNAME"
	envProxyPassword  = "NACOS_SYNC_PROXY_PASSWORD"
	envNamespace      = "NACOS_SYNC_NAMESPACE"
	envProxyTimeout   = "NACOS_SYNC_PROXY_TIMEOUT"
	envControlURL     = "NACOS_SYNC_CONTROL_URL"
	envControlToken   = "NACOS_SYNC_CONTROL_TOKEN"
	envInterval       = "NACOS_SYNC_INTERVAL"
	envJitter         = "NACOS_SYNC_JITTER"
	envRoundTimeout   = "NACOS_SYNC_ROUND_TIMEOUT"
	envControlTimeout = "NACOS_SYNC_TIMEOUT"
	envApply          = "NACOS_SYNC_APPLY"
	envAllowlist      = "NACOS_SYNC_ALLOWLIST"
	envEvict          = "NACOS_SYNC_EVICT"
	envMaxBatch       = "NACOS_SYNC_MAX_BATCH"
	envMaxBatchBytes  = "NACOS_SYNC_MAX_BATCH_BYTES"
	envMaxZipBytes    = "NACOS_SYNC_MAX_ZIP_BYTES"
	envHTTPAddr       = "NACOS_SYNC_HTTP_ADDR"
	envOnce           = "NACOS_SYNC_ONCE"
	envLog            = "NACOS_SYNC_LOG"
)

const (
	defaultNamespace      = "public"
	defaultProxyTimeout   = 30 * time.Second
	defaultControlTimeout = 30 * time.Second
	defaultInterval       = 60 * time.Second
	defaultJitter         = 10 * time.Second
	defaultRoundTimeout   = 120 * time.Second
	defaultMaxBatch       = 20
	defaultMaxBatchBytes  = int64(32) << 20
	defaultMaxZipBytes    = int64(20) << 20
	defaultHTTPAddr       = ":9090"
	defaultApply          = true
	minProxyTimeout       = 20 * time.Second
	minInterval           = 10 * time.Second
	maxBatchLimit         = 20
	minRedactSecretLen    = 4
	maxProxyUsernameBytes = 128
	logTargetStderr       = "stderr"
	allowlistAny          = "*"
	levelInfo             = "INFO"
	levelWarn             = "WARN"
	levelError            = "ERROR"
)

var (
	namespacePattern = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$`)
)

type Config struct {
	ProxyBaseURL   string
	ProxyUsername  string
	ProxyPassword  string
	Namespace      string
	ProxyTimeout   time.Duration
	ControlURL     string
	ControlToken   string
	ControlTimeout time.Duration
	Interval       time.Duration
	Jitter         time.Duration
	RoundTimeout   time.Duration
	Apply          bool
	Allowlist      []string
	Evict          bool
	MaxBatch       int
	MaxBatchBytes  int64
	MaxZipBytes    int64
	HTTPAddr       string
	Once           bool
	LogPath        string
}

func loadConfig(getenv func(string) string) (Config, error) {
	cfg := Config{
		Namespace:      defaultNamespace,
		ProxyTimeout:   defaultProxyTimeout,
		ControlTimeout: defaultControlTimeout,
		Interval:       defaultInterval,
		Jitter:         defaultJitter,
		RoundTimeout:   defaultRoundTimeout,
		MaxBatch:       defaultMaxBatch,
		MaxBatchBytes:  defaultMaxBatchBytes,
		MaxZipBytes:    defaultMaxZipBytes,
		HTTPAddr:       defaultHTTPAddr,
		Allowlist:      []string{allowlistAny},
		LogPath:        strings.TrimSpace(getenv(envLog)),
	}
	base := strings.TrimSpace(getenv(envProxyBaseURL))
	if base != "" {
		normalized, err := normalizeBaseURL(base)
		if err != nil {
			return cfg, fmt.Errorf("invalid %s %q: %v", envProxyBaseURL, base, err)
		}
		cfg.ProxyBaseURL = normalized
	}
	username := strings.TrimSpace(getenv(envProxyUsername))
	if username != "" {
		if len(username) > maxProxyUsernameBytes {
			return cfg, fmt.Errorf("invalid %s: must be at most %d bytes", envProxyUsername, maxProxyUsernameBytes)
		}
		cfg.ProxyUsername = username
	}
	password := getenv(envProxyPassword)
	if strings.TrimSpace(password) != "" {
		cfg.ProxyPassword = password
	}

	controlRaw := strings.TrimSpace(getenv(envControlURL))
	if controlRaw == "" {
		return cfg, fmt.Errorf("invalid %s: value is required", envControlURL)
	}
	controlURL, err := normalizeBaseURL(controlRaw)
	if err != nil {
		return cfg, fmt.Errorf("invalid %s %q: %v", envControlURL, controlRaw, err)
	}
	cfg.ControlURL = controlURL
	cfg.ControlToken = strings.TrimSpace(getenv(envControlToken))
	if cfg.ControlToken == "" {
		return cfg, fmt.Errorf("invalid %s: value is required", envControlToken)
	}

	namespace := strings.TrimSpace(getenv(envNamespace))
	if namespace == "" {
		namespace = defaultNamespace
	}
	if !namespacePattern.MatchString(namespace) {
		return cfg, fmt.Errorf("invalid %s %q: must match %s", envNamespace, namespace, namespacePattern.String())
	}
	cfg.Namespace = namespace

	if err := applyDuration(getenv, envProxyTimeout, &cfg.ProxyTimeout, func(d time.Duration) bool {
		return d > minProxyTimeout
	}, fmt.Sprintf("must be greater than %s", minProxyTimeout)); err != nil {
		return cfg, err
	}
	if err := applyDuration(getenv, envInterval, &cfg.Interval, func(d time.Duration) bool {
		return d >= minInterval
	}, fmt.Sprintf("must be at least %s", minInterval)); err != nil {
		return cfg, err
	}
	if err := applyDuration(getenv, envJitter, &cfg.Jitter, func(d time.Duration) bool {
		return d >= 0
	}, "must not be negative"); err != nil {
		return cfg, err
	}
	if err := applyDuration(getenv, envRoundTimeout, &cfg.RoundTimeout, positiveDuration, "must be positive"); err != nil {
		return cfg, err
	}
	if err := applyDuration(getenv, envControlTimeout, &cfg.ControlTimeout, positiveDuration, "must be positive"); err != nil {
		return cfg, err
	}

	if cfg.Apply, err = parseBoolEnv(getenv, envApply, defaultApply); err != nil {
		return cfg, err
	}
	if cfg.Evict, err = parseBoolEnv(getenv, envEvict, false); err != nil {
		return cfg, err
	}
	if cfg.Once, err = parseBoolEnv(getenv, envOnce, false); err != nil {
		return cfg, err
	}
	if rawAllowlist := strings.TrimSpace(getenv(envAllowlist)); rawAllowlist != "" {
		if cfg.Allowlist, err = parseAllowlist(rawAllowlist); err != nil {
			return cfg, err
		}
	}

	if err := applyInt(getenv, envMaxBatch, &cfg.MaxBatch, func(n int) bool {
		return n >= 1 && n <= maxBatchLimit
	}, fmt.Sprintf("must be between 1 and %d", maxBatchLimit)); err != nil {
		return cfg, err
	}
	if err := applyInt64(getenv, envMaxBatchBytes, &cfg.MaxBatchBytes, positiveInt64, "must be positive"); err != nil {
		return cfg, err
	}
	if err := applyInt64(getenv, envMaxZipBytes, &cfg.MaxZipBytes, positiveInt64, "must be positive"); err != nil {
		return cfg, err
	}

	addr := strings.TrimSpace(getenv(envHTTPAddr))
	if addr != "" {
		cfg.HTTPAddr = addr
	}
	return cfg, nil
}

func positiveDuration(d time.Duration) bool { return d > 0 }

func positiveInt64(n int64) bool { return n > 0 }

func applyDuration(getenv func(string) string, name string, target *time.Duration, accept func(time.Duration) bool, rule string) error {
	raw := strings.TrimSpace(getenv(name))
	if raw == "" {
		return nil
	}
	value, err := time.ParseDuration(raw)
	if err != nil {
		return fmt.Errorf("invalid %s %q: %v", name, raw, err)
	}
	if !accept(value) {
		return fmt.Errorf("invalid %s %q: %s", name, raw, rule)
	}
	*target = value
	return nil
}

func applyInt(getenv func(string) string, name string, target *int, accept func(int) bool, rule string) error {
	raw := strings.TrimSpace(getenv(name))
	if raw == "" {
		return nil
	}
	value, err := strconv.Atoi(raw)
	if err != nil {
		return fmt.Errorf("invalid %s %q: %v", name, raw, err)
	}
	if !accept(value) {
		return fmt.Errorf("invalid %s %q: %s", name, raw, rule)
	}
	*target = value
	return nil
}

func applyInt64(getenv func(string) string, name string, target *int64, accept func(int64) bool, rule string) error {
	raw := strings.TrimSpace(getenv(name))
	if raw == "" {
		return nil
	}
	value, err := strconv.ParseInt(raw, 10, 64)
	if err != nil {
		return fmt.Errorf("invalid %s %q: %v", name, raw, err)
	}
	if !accept(value) {
		return fmt.Errorf("invalid %s %q: %s", name, raw, rule)
	}
	*target = value
	return nil
}

func parseBoolEnv(getenv func(string) string, name string, fallback bool) (bool, error) {
	raw := strings.TrimSpace(getenv(name))
	if raw == "" {
		return fallback, nil
	}
	if strings.EqualFold(raw, "true") {
		return true, nil
	}
	if strings.EqualFold(raw, "false") {
		return false, nil
	}
	return fallback, fmt.Errorf("invalid %s %q: must be true or false", name, raw)
}

func parseAllowlist(raw string) ([]string, error) {
	entries := []string{}
	for _, item := range strings.Split(raw, ",") {
		trimmed := strings.TrimSpace(item)
		if trimmed == "" {
			continue
		}
		if trimmed == allowlistAny {
			entries = append(entries, allowlistAny)
			continue
		}
		parts := strings.Split(trimmed, "/")
		if len(parts) != 2 || strings.TrimSpace(parts[0]) == "" || strings.TrimSpace(parts[1]) == "" {
			return nil, fmt.Errorf("invalid %s entry %q: must be service/skill, service/* or %s", envAllowlist, trimmed, allowlistAny)
		}
		service := strings.TrimSpace(parts[0])
		skill := strings.TrimSpace(parts[1])
		if service == allowlistAny {
			return nil, fmt.Errorf("invalid %s entry %q: must be service/skill, service/* or %s", envAllowlist, trimmed, allowlistAny)
		}
		entries = append(entries, service+"/"+skill)
	}
	return entries, nil
}

func normalizeBaseURL(raw string) (string, error) {
	trimmed := strings.TrimRight(strings.TrimSpace(raw), "/")
	parsed, err := url.Parse(trimmed)
	if err != nil {
		return "", err
	}
	if parsed.Scheme != "http" && parsed.Scheme != "https" {
		return "", errors.New("scheme must be http or https")
	}
	if parsed.Host == "" {
		return "", errors.New("host is required")
	}
	if err := checkProxyTargetHost(parsed.Hostname()); err != nil {
		return "", err
	}
	return trimmed, nil
}

func newLogger(path string) (*log.Logger, error) {
	flags := log.Ldate | log.Ltime | log.LUTC
	if path == "" || path == logTargetStderr {
		return log.New(os.Stderr, "nacos-skill-sync: ", flags), nil
	}
	file, err := os.OpenFile(path, os.O_CREATE|os.O_APPEND|os.O_WRONLY, 0o644)
	if err != nil {
		return nil, err
	}
	return log.New(file, "nacos-skill-sync: ", flags), nil
}

func redactSecret(raw, secret string) string {
	if raw == "" || len(secret) < minRedactSecretLen {
		return raw
	}
	return strings.ReplaceAll(raw, secret, "***")
}

func redactConfigSecrets(raw string, cfg Config) string {
	return redactSecret(redactSecret(raw, cfg.ProxyPassword), cfg.ControlToken)
}

type logEntry struct {
	level           string
	cycle           int
	source          string
	action          string
	service         string
	skill           string
	namespace       string
	count           string
	pages           string
	resolvedVersion string
	observedVersion string
	gateReason      string
	appliedVersion  string
	md5             string
	md5Source       string
	proxyCode       string
	batchSize       string
	revision        string
	durationMs      string
	err             string
}

func (e logEntry) render() string {
	level := e.level
	if level == "" {
		level = levelInfo
	}
	parts := []string{"ts=" + time.Now().UTC().Format(time.RFC3339), "level=" + level}
	add := func(key, value string) {
		if value != "" {
			parts = append(parts, key+"="+value)
		}
	}
	if e.cycle > 0 {
		add("cycle", strconv.Itoa(e.cycle))
	}
	add("source", e.source)
	add("action", e.action)
	add("service", e.service)
	add("skill", e.skill)
	add("namespace", e.namespace)
	add("count", e.count)
	add("pages", e.pages)
	add("resolvedVersion", e.resolvedVersion)
	add("observedVersion", e.observedVersion)
	add("gateReason", e.gateReason)
	add("appliedVersion", e.appliedVersion)
	add("md5", e.md5)
	add("md5Source", e.md5Source)
	add("proxyCode", e.proxyCode)
	add("batchSize", e.batchSize)
	add("revision", e.revision)
	add("durationMs", e.durationMs)
	add("err", e.err)
	return strings.Join(parts, " ")
}

func startMetricsServer(ctx context.Context, addr string, metrics *Metrics) (*http.Server, error) {
	listener, err := net.Listen("tcp", addr)
	if err != nil {
		return nil, err
	}
	mux := http.NewServeMux()
	mux.HandleFunc("/healthz", handleHealthz)
	mux.HandleFunc("/metrics", handleMetrics(metrics))
	server := &http.Server{Addr: addr, Handler: mux, ReadHeaderTimeout: 5 * time.Second}
	go func() {
		<-ctx.Done()
		shutdownCtx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		defer cancel()
		_ = server.Shutdown(shutdownCtx)
	}()
	go func() {
		_ = server.Serve(listener)
	}()
	return server, nil
}

func main() {
	os.Exit(runWith(os.Getenv))
}

func runWith(getenv func(string) string) int {
	cfg, err := loadConfig(getenv)
	logger, logErr := newLogger(cfg.LogPath)
	if logErr != nil {
		fmt.Fprintf(os.Stderr, "nacos-skill-sync: log target %q: %v\n", cfg.LogPath, logErr)
		return 1
	}
	if err != nil {
		logger.Printf("invalid configuration: %s", redactConfigSecrets(err.Error(), cfg))
		return 1
	}
	metrics := NewMetrics()
	syncer := buildSyncer(cfg, metrics, logger)
	logger.Printf("starting build=%s proxyBase=%s hasProxyCreds=%t proxyUserLen=%d namespace=%s control=%s interval=%s jitter=%s proxyTimeout=%s controlTimeout=%s roundTimeout=%s apply=%t allowlist=%d evict=%t maxBatch=%d maxBatchBytes=%d maxZipBytes=%d httpAddr=%s once=%t",
		buildSHA, cfg.ProxyBaseURL, syncer.envProxyOK, len(cfg.ProxyUsername), cfg.Namespace, cfg.ControlURL,
		cfg.Interval, cfg.Jitter, cfg.ProxyTimeout, cfg.ControlTimeout, cfg.RoundTimeout,
		cfg.Apply, len(cfg.Allowlist), cfg.Evict, cfg.MaxBatch, cfg.MaxBatchBytes, cfg.MaxZipBytes,
		cfg.HTTPAddr, cfg.Once)
	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGINT, syscall.SIGTERM)
	defer stop()
	if cfg.Once {
		if _, err := syncer.RunOnce(ctx); err != nil {
			logger.Printf("once cycle failed err=%s", redactConfigSecrets(err.Error(), cfg))
			return 1
		}
		return 0
	}
	if _, err := startMetricsServer(ctx, cfg.HTTPAddr, metrics); err != nil {
		logger.Printf("level=%s httpAddr=%s err=%s", levelError, cfg.HTTPAddr, redactConfigSecrets(err.Error(), cfg))
		return 1
	}
	syncer.Loop(ctx)
	return 0
}
