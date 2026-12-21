package main

import (
	"context"
	"errors"
	"io"
	"log"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

func discardLogger() *log.Logger { return log.New(io.Discard, "", 0) }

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

func TestMetricsRenderListsAllNineMetrics(t *testing.T) {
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
	}
	for _, name := range names {
		if !strings.Contains(text, "# TYPE "+name+" ") {
			t.Fatalf("rendered metrics missing %s:\n%s", name, text)
		}
	}
	if !strings.Contains(text, "nacos_skill_sync_targets 3") {
		t.Fatalf("rendered metrics missing targets gauge:\n%s", text)
	}
	if !strings.Contains(text, "nacos_skill_sync_last_success_timestamp_seconds 1700000000") {
		t.Fatalf("rendered metrics missing last success gauge:\n%s", text)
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
	for _, result := range []string{"ok", "not_found", "auth", "config", "retry", "error", "disabled", "label_missing", "version_missing", "version_not_online"} {
		metrics.UpstreamTotal(result)
	}
	for _, reason := range []string{"not_s3", "unreachable", "read_only"} {
		metrics.TargetUnavailable(reason)
	}
	metrics.BatchTotal("oaf-demo", "ok")
	metrics.BatchTotal("oaf-demo", "failed")
	metrics.CycleTotal("ok")
	metrics.CycleTotal("error")
	text := metrics.Render()
	expectedSamples := []string{
		`nacos_skill_sync_skill_total{action="blocked"} 1`,
		`nacos_skill_sync_skill_total{action="would_push"} 1`,
		`nacos_skill_sync_upstream_total{result="version_not_online"} 1`,
		`nacos_skill_sync_upstream_total{result="disabled"} 1`,
		`nacos_skill_sync_target_unavailable_total{reason="read_only"} 1`,
		`nacos_skill_sync_batch_total{service="oaf-demo",result="failed"} 1`,
		`nacos_skill_sync_cycle_total{result="error"} 1`,
	}
	for _, sample := range expectedSamples {
		if !strings.Contains(text, sample) {
			t.Fatalf("rendered metrics missing sample %q:\n%s", sample, text)
		}
	}
}

func TestRunWithOnceSucceedsExitsZero(t *testing.T) {
	logPath := filepath.Join(t.TempDir(), "sync.log")
	env := validEnv()
	env[envOnce] = "true"
	env[envLog] = logPath
	if code := runWith(envGetter(env)); code != 0 {
		t.Fatalf("exit code = %d, want 0", code)
	}
}

func TestRunWithMissingProxyBaseURLExitsZero(t *testing.T) {
	env := validEnv()
	delete(env, envProxyBaseURL)
	env[envLog] = filepath.Join(t.TempDir(), "sync.log")
	if code := runWith(envGetter(env)); code != 0 {
		t.Fatalf("exit code = %d, want 0", code)
	}
	content, err := os.ReadFile(env[envLog])
	if err != nil {
		t.Fatalf("read log: %v", err)
	}
	if !strings.Contains(string(content), "nacos skill sync disabled, exiting") {
		t.Fatalf("disabled log line missing: %q", string(content))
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
	logPath := filepath.Join(t.TempDir(), "sync.log")
	env := validEnv()
	env[envOnce] = "true"
	env[envLog] = logPath
	env[envProxyPassword] = "s3cr3t-pass"
	env[envProxyUsername] = "reader-ro"
	if code := runWith(envGetter(env)); code != 0 {
		t.Fatalf("exit code = %d, want 0", code)
	}
	content, err := os.ReadFile(logPath)
	if err != nil {
		t.Fatalf("read log: %v", err)
	}
	text := string(content)
	if strings.Contains(text, "s3cr3t-pass") {
		t.Fatalf("startup log leaked password: %q", text)
	}
	if strings.Contains(text, "reader-ro") {
		t.Fatalf("startup log leaked username: %q", text)
	}
	if !strings.Contains(text, "hasProxyCreds=true") {
		t.Fatalf("startup log missing credential marker: %q", text)
	}
}
