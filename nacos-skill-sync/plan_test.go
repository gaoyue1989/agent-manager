package main

import (
	"context"
	"errors"
	"strings"
	"testing"
)

func TestDecideHitSkipsDownloadAndPush(t *testing.T) {
	proxy := &fakeProxyClient{
		details:   map[string]SkillDetail{"public|alpha": onlineDetail("1.0.0")},
		downloads: map[string]ZipResult{"public|alpha": zipResultFor(t, "1.0.0")},
	}
	control := &fakeControlClient{
		targets: TargetsResponse{Targets: []Target{testTarget("oaf-demo", SkillRef{Name: "alpha", Version: "1.0.0", Mode: modeApply})}},
		cursors: []Cursor{{Namespace: "public", SkillName: "alpha", Target: "oaf-demo", State: stateApplied, ResolvedVersion: "1.0.0", AppliedVersion: "1.0.0", AppliedName: "alpha"}},
	}
	writer := &fakeBatchWriter{}
	cfg := testConfig()
	cfg.Apply = true
	cfg.Allowlist = []string{"*"}
	syncer, _ := newRoundSyncer(cfg, proxy, control, writer)
	report, err := syncer.RunOnce(context.Background())
	if err != nil {
		t.Fatalf("run once: %v", err)
	}
	if report.Hits != 1 || report.Pushed != 0 || report.WouldPush != 0 {
		t.Fatalf("report = %+v, want a single hit", report)
	}
	if proxy.downloadCalls != 0 {
		t.Fatalf("hit must not download, calls = %d", proxy.downloadCalls)
	}
	if len(writer.batches) != 0 {
		t.Fatalf("hit must not push, batches = %+v", writer.batches)
	}
	if len(control.upsertCalls) != 0 {
		t.Fatalf("hit must not write cursors, got %+v", control.upsertCalls)
	}
}

func TestDecideVersionChangeWouldPushInDryRun(t *testing.T) {
	proxy := &fakeProxyClient{details: map[string]SkillDetail{"public|alpha": onlineDetail("2.0.0")}}
	control := &fakeControlClient{
		targets: TargetsResponse{Targets: []Target{testTarget("oaf-demo", SkillRef{Name: "alpha", Label: "stable", Mode: modeApply})}},
		cursors: []Cursor{{Namespace: "public", SkillName: "alpha", Target: "oaf-demo", State: stateApplied, ResolvedVersion: "1.0.0", AppliedVersion: "1.0.0", MD5: "ffffffffffffffffffffffffffffffff"}},
	}
	writer := &fakeBatchWriter{}
	syncer, _ := newRoundSyncer(testConfig(), proxy, control, writer)
	report, err := syncer.RunOnce(context.Background())
	if err != nil {
		t.Fatalf("run once: %v", err)
	}
	if report.WouldPush != 1 || report.Pushed != 0 {
		t.Fatalf("report = %+v, want would_push", report)
	}
	if proxy.downloadCalls != 0 {
		t.Fatalf("dry-run must not download, calls = %d", proxy.downloadCalls)
	}
	rows := control.upsertedRows()
	if len(rows) != 1 {
		t.Fatalf("upsert rows = %+v, want the resolved version update", rows)
	}
	if rows[0].ResolvedVersion != "2.0.0" || rows[0].State != statePending {
		t.Fatalf("row = %+v, want resolvedVersion=2.0.0 state=pending", rows[0])
	}
	if rows[0].MD5 != "ffffffffffffffffffffffffffffffff" {
		t.Fatalf("dry-run must keep the previous md5, got %q", rows[0].MD5)
	}
	if rows[0].AppliedVersion != "1.0.0" {
		t.Fatalf("dry-run must keep applied fields, got %+v", rows[0])
	}
}

func TestDecideGateBlockedNeverDownloadsOrWritesCursor(t *testing.T) {
	disabled := onlineDetail("1.0.0")
	disabled.Enable = false
	proxy := &fakeProxyClient{
		details:   map[string]SkillDetail{"public|alpha": disabled},
		downloads: map[string]ZipResult{"public|alpha": zipResultFor(t, "1.0.0")},
	}
	control := &fakeControlClient{targets: TargetsResponse{Targets: []Target{testTarget("oaf-demo", SkillRef{Name: "alpha", Version: "1.0.0", Mode: modeApply})}}}
	writer := &fakeBatchWriter{}
	cfg := testConfig()
	cfg.Apply = true
	cfg.Allowlist = []string{"*"}
	syncer, _ := newRoundSyncer(cfg, proxy, control, writer)
	report, err := syncer.RunOnce(context.Background())
	if err != nil {
		t.Fatalf("run once: %v", err)
	}
	if report.Blocked != 1 || report.BlockedDisabled != 1 {
		t.Fatalf("report = %+v, want one blocked disabled", report)
	}
	if proxy.downloadCalls != 0 {
		t.Fatalf("blocked skill must not download, calls = %d", proxy.downloadCalls)
	}
	if len(control.upsertCalls) != 0 {
		t.Fatalf("blocked skill must not write any cursor field, got %+v", control.upsertCalls)
	}
	text := syncer.metrics.Render()
	if !strings.Contains(text, `nacos_skill_sync_upstream_total{result="disabled"} 1`) {
		t.Fatalf("metrics missing disabled result: %s", text)
	}
	if !strings.Contains(text, `nacos_skill_sync_skill_total{action="blocked"} 1`) {
		t.Fatalf("metrics missing blocked action: %s", text)
	}
}

func TestDecideGateBlockedOnReviewingVersion(t *testing.T) {
	reviewing := SkillDetail{
		Name:     "alpha",
		Enable:   true,
		Labels:   map[string]string{"stable": "1.0.0"},
		Versions: []VersionInfo{{Version: "1.0.0", Status: "reviewing"}},
	}
	proxy := &fakeProxyClient{details: map[string]SkillDetail{"public|alpha": reviewing}}
	control := &fakeControlClient{targets: TargetsResponse{Targets: []Target{testTarget("oaf-demo", SkillRef{Name: "alpha", Label: "stable", Mode: modeApply})}}}
	writer := &fakeBatchWriter{}
	cfg := testConfig()
	cfg.Apply = true
	cfg.Allowlist = []string{"*"}
	syncer, _ := newRoundSyncer(cfg, proxy, control, writer)
	report, err := syncer.RunOnce(context.Background())
	if err != nil {
		t.Fatalf("run once: %v", err)
	}
	if report.BlockedNotOnline != 1 {
		t.Fatalf("report = %+v, want one blocked not-online", report)
	}
	if proxy.downloadCalls != 0 {
		t.Fatalf("reviewing version must not download, calls = %d", proxy.downloadCalls)
	}
	if len(control.upsertCalls) != 0 {
		t.Fatalf("reviewing version must not write cursors, got %+v", control.upsertCalls)
	}
	text := syncer.metrics.Render()
	if !strings.Contains(text, `nacos_skill_sync_upstream_total{result="version_not_online"} 1`) {
		t.Fatalf("metrics missing version_not_online result: %s", text)
	}
}

func TestDecideNonS3TargetSkipsDetailCalls(t *testing.T) {
	target := testTarget("oaf-demo", SkillRef{Name: "alpha", Version: "1.0.0", Mode: modeApply})
	target.StorageType = storageTypeLocal
	target.SyncEnabled = false
	proxy := &fakeProxyClient{}
	control := &fakeControlClient{targets: TargetsResponse{Targets: []Target{target}}}
	writer := &fakeBatchWriter{}
	syncer, _ := newRoundSyncer(testConfig(), proxy, control, writer)
	report, err := syncer.RunOnce(context.Background())
	if err != nil {
		t.Fatalf("run once: %v", err)
	}
	if report.SkippedNotS3 != 1 {
		t.Fatalf("report = %+v, want one skipped_not_s3", report)
	}
	if proxy.detailCalls != 0 {
		t.Fatalf("non-s3 target must not call Detail, calls = %d", proxy.detailCalls)
	}
	if len(writer.batches) != 0 || len(control.upsertCalls) != 0 {
		t.Fatalf("non-s3 target must not write: %+v %+v", writer.batches, control.upsertCalls)
	}
	text := syncer.metrics.Render()
	if !strings.Contains(text, `nacos_skill_sync_target_unavailable_total{reason="not_s3"} 1`) {
		t.Fatalf("metrics missing not_s3 reason: %s", text)
	}
}

func TestDecideSyncDisabledTargetSkipsDetailCalls(t *testing.T) {
	target := testTarget("oaf-demo", SkillRef{Name: "alpha", Version: "1.0.0", Mode: modeApply})
	target.SyncEnabled = false
	proxy := &fakeProxyClient{}
	control := &fakeControlClient{targets: TargetsResponse{Targets: []Target{target}}}
	writer := &fakeBatchWriter{}
	syncer, _ := newRoundSyncer(testConfig(), proxy, control, writer)
	report, err := syncer.RunOnce(context.Background())
	if err != nil {
		t.Fatalf("run once: %v", err)
	}
	if report.SkippedNotS3 != 1 {
		t.Fatalf("report = %+v, want one skipped_not_s3", report)
	}
	if proxy.detailCalls != 0 {
		t.Fatalf("sync-disabled target must not call Detail, calls = %d", proxy.detailCalls)
	}
	text := syncer.metrics.Render()
	if !strings.Contains(text, `nacos_skill_sync_target_unavailable_total{reason="unreachable"} 1`) {
		t.Fatalf("metrics missing unreachable reason: %s", text)
	}
}

func TestDecideAllowlistMissDegradesToWouldPush(t *testing.T) {
	proxy := &fakeProxyClient{
		details:   map[string]SkillDetail{"public|alpha": onlineDetail("1.0.0")},
		downloads: map[string]ZipResult{"public|alpha": zipResultFor(t, "1.0.0")},
	}
	control := &fakeControlClient{targets: TargetsResponse{Targets: []Target{testTarget("oaf-demo", SkillRef{Name: "alpha", Version: "1.0.0", Mode: modeApply})}}}
	writer := &fakeBatchWriter{}
	cfg := testConfig()
	cfg.Apply = true
	cfg.Allowlist = []string{"oaf-other/alpha"}
	syncer, _ := newRoundSyncer(cfg, proxy, control, writer)
	report, err := syncer.RunOnce(context.Background())
	if err != nil {
		t.Fatalf("run once: %v", err)
	}
	if report.WouldPush != 1 || report.Pushed != 0 {
		t.Fatalf("report = %+v, want would_push", report)
	}
	if proxy.downloadCalls != 0 || len(writer.batches) != 0 {
		t.Fatalf("allowlist miss must stay dry-run: downloads=%d batches=%+v", proxy.downloadCalls, writer.batches)
	}
	rows := control.upsertedRows()
	if len(rows) != 1 || rows[0].ResolvedVersion != "1.0.0" || rows[0].State != statePending {
		t.Fatalf("rows = %+v, want resolved version only", rows)
	}
}

func TestDecideAllowlistHitPushesAndMarksApplied(t *testing.T) {
	proxy := &fakeProxyClient{
		details:   map[string]SkillDetail{"public|alpha": onlineDetail("1.0.0")},
		downloads: map[string]ZipResult{"public|alpha": zipResultFor(t, "1.0.0")},
	}
	control := &fakeControlClient{targets: TargetsResponse{Targets: []Target{testTarget("oaf-demo", SkillRef{Name: "alpha", Version: "1.0.0", Mode: modeApply})}}}
	writer := &fakeBatchWriter{}
	cfg := testConfig()
	cfg.Apply = true
	cfg.Allowlist = []string{"oaf-demo/alpha"}
	syncer, _ := newRoundSyncer(cfg, proxy, control, writer)
	report, err := syncer.RunOnce(context.Background())
	if err != nil {
		t.Fatalf("run once: %v", err)
	}
	if report.Pushed != 1 || report.Batches != 1 {
		t.Fatalf("report = %+v, want one pushed batch", report)
	}
	if proxy.downloadCalls != 1 {
		t.Fatalf("download calls = %d, want 1", proxy.downloadCalls)
	}
	if len(writer.batches) != 1 || len(writer.batches[0]) != 1 || writer.batches[0][0].Name != "alpha" {
		t.Fatalf("batches = %+v", writer.batches)
	}
	rows := control.upsertedRows()
	if len(rows) != 1 {
		t.Fatalf("rows = %+v, want one applied row", rows)
	}
	if rows[0].State != stateApplied || rows[0].AppliedVersion != "1.0.0" || rows[0].AppliedName != "alpha" {
		t.Fatalf("row = %+v", rows[0])
	}
	if rows[0].MD5 != rows[0].AppliedMD5 || rows[0].MD5 == "" {
		t.Fatalf("row md5 fields = %+v", rows[0])
	}
}

func TestDecideUpstreamMissingWithoutEvictWritesNoDelete(t *testing.T) {
	proxy := &fakeProxyClient{detailErrors: map[string]error{"public|alpha": ErrUpstreamNotFound}}
	control := &fakeControlClient{
		targets: TargetsResponse{Targets: []Target{testTarget("oaf-demo", SkillRef{Name: "alpha", Version: "1.0.0", Mode: modeApply})}},
		cursors: []Cursor{{Namespace: "public", SkillName: "alpha", Target: "oaf-demo", State: stateApplied, AppliedName: "alpha", AppliedVersion: "1.0.0"}},
	}
	writer := &fakeBatchWriter{}
	cfg := testConfig()
	cfg.Apply = true
	cfg.Evict = false
	cfg.Allowlist = []string{"*"}
	syncer, _ := newRoundSyncer(cfg, proxy, control, writer)
	report, err := syncer.RunOnce(context.Background())
	if err != nil {
		t.Fatalf("run once: %v", err)
	}
	if report.UpstreamGone != 1 {
		t.Fatalf("report = %+v, want one upstream_missing", report)
	}
	if len(writer.deletes) != 0 {
		t.Fatalf("evict disabled must not DELETE, got %+v", writer.deletes)
	}
	rows := control.upsertedRows()
	if len(rows) != 1 || rows[0].State != stateUpstreamMissing {
		t.Fatalf("rows = %+v, want upstream_missing state", rows)
	}
	text := syncer.metrics.Render()
	if !strings.Contains(text, `nacos_skill_sync_upstream_total{result="not_found"} 1`) {
		t.Fatalf("metrics missing not_found result: %s", text)
	}
	if !strings.Contains(text, `nacos_skill_sync_skill_total{action="upstream_missing"} 1`) {
		t.Fatalf("metrics missing upstream_missing action: %s", text)
	}
}

func TestDecideProxyConfigErrorNeverEvicts(t *testing.T) {
	target := testTarget("oaf-demo", SkillRef{Name: "alpha", Version: "1.0.0", Mode: modeApply})
	ref := target.Skills[0]
	cur := Cursor{Namespace: "public", SkillName: "alpha", Target: "oaf-demo", State: stateApplied, AppliedName: "alpha"}
	opts := PlanOptions{Apply: true, Allowlist: []string{"*"}, Namespace: "public", Evict: true}
	decision := Decide(target, ref, SkillDetail{}, ErrProxyConfig, cur, opts)
	if decision.NeedEvict {
		t.Fatalf("proxy config error must never set NeedEvict: %+v", decision)
	}
	if decision.Action == ActionUpstreamGone || decision.Action == ActionWouldEvict {
		t.Fatalf("proxy config error must not look like upstream_missing: %+v", decision)
	}
	missing := Decide(target, ref, SkillDetail{}, ErrUpstreamNotFound, cur, opts)
	if !missing.NeedEvict || missing.Action != ActionWouldEvict {
		t.Fatalf("only code 20004 may set NeedEvict: %+v", missing)
	}
}

func TestEffectiveNamespaceResolution(t *testing.T) {
	if got := effectiveNamespace(SkillRef{Namespace: ""}, "public"); got != "public" {
		t.Fatalf("empty binding namespace = %q, want global default", got)
	}
	if got := effectiveNamespace(SkillRef{Namespace: "team-a"}, "public"); got != "team-a" {
		t.Fatalf("explicit binding namespace = %q, want team-a", got)
	}
	if got := effectiveNamespace(SkillRef{Namespace: "  "}, "team-b"); got != "team-b" {
		t.Fatalf("blank binding namespace = %q, want global default", got)
	}
}

func TestAllowlistMatching(t *testing.T) {
	if !allowlisted([]string{"*"}, "oaf-demo", "alpha") {
		t.Fatal("wildcard must match any skill")
	}
	if !allowlisted([]string{"oaf-other/x", "oaf-demo/alpha"}, "oaf-demo", "alpha") {
		t.Fatal("exact entry must match")
	}
	if allowlisted([]string{"oaf-demo/beta"}, "oaf-demo", "alpha") {
		t.Fatal("unrelated entry must not match")
	}
	if allowlisted(nil, "oaf-demo", "alpha") {
		t.Fatal("empty allowlist must not match")
	}
}

func TestGateResultKeyMapping(t *testing.T) {
	cases := map[string]string{
		gateReasonDisabled:       "disabled",
		gateReasonLabelMissing:   "label_missing",
		gateReasonVersionMissing: "version_missing",
		"status_reviewing":       "version_not_online",
		"status_editing":         "version_not_online",
		"status_unknown":         "version_not_online",
		"anything_else":          "config",
	}
	for reason, want := range cases {
		if got := gateResultKey(reason); got != want {
			t.Fatalf("gateResultKey(%q) = %q, want %q", reason, got, want)
		}
	}
}

func TestUpstreamResultForErrorMapping(t *testing.T) {
	if got := upstreamResultForError(ErrUpstreamNotFound); got != "not_found" {
		t.Fatalf("not found mapping = %q", got)
	}
	if got := upstreamResultForError(ErrProxyAuth); got != "auth" {
		t.Fatalf("auth mapping = %q", got)
	}
	if got := upstreamResultForError(ErrProxyConfig); got != "config" {
		t.Fatalf("config mapping = %q", got)
	}
	if got := upstreamResultForError(errors.New("boom")); got != "error" {
		t.Fatalf("unknown mapping = %q", got)
	}
}
