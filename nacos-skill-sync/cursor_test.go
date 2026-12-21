package main

import (
	"context"
	"strings"
	"testing"
)

func TestCursorEffectiveNamespaceInheritsGlobalDefault(t *testing.T) {
	proxy := &fakeProxyClient{
		details:   map[string]SkillDetail{"public|alpha": onlineDetail("1.0.0")},
		downloads: map[string]ZipResult{"public|alpha": zipResultFor(t, "1.0.0")},
	}
	control := &fakeControlClient{
		targets: TargetsResponse{Targets: []Target{testTarget("oaf-demo", SkillRef{Namespace: "", Name: "alpha", Version: "1.0.0", Mode: modeApply})}},
	}
	writer := &fakeBatchWriter{}
	cfg := testConfig()
	cfg.Namespace = "public"
	cfg.Apply = true
	cfg.Allowlist = []string{"*"}
	syncer, _ := newRoundSyncer(cfg, proxy, control, writer)
	if _, err := syncer.RunOnce(context.Background()); err != nil {
		t.Fatalf("run once: %v", err)
	}
	if len(proxy.namespaces) != 1 || proxy.namespaces[0] != "public" {
		t.Fatalf("proxy namespaces = %v, want inherited public", proxy.namespaces)
	}
	rows := control.upsertedRows()
	if len(rows) != 1 {
		t.Fatalf("rows = %+v, want one row", rows)
	}
	if rows[0].Namespace != "public" {
		t.Fatalf("cursor namespace = %q, want effective public", rows[0].Namespace)
	}
}

func TestCursorEffectiveNamespaceOverridesGlobalDefault(t *testing.T) {
	proxy := &fakeProxyClient{
		details:   map[string]SkillDetail{"team-a|alpha": onlineDetail("1.0.0")},
		downloads: map[string]ZipResult{"team-a|alpha": zipResultFor(t, "1.0.0")},
	}
	control := &fakeControlClient{
		targets: TargetsResponse{Targets: []Target{testTarget("oaf-demo", SkillRef{Namespace: "team-a", Name: "alpha", Version: "1.0.0", Mode: modeApply})}},
	}
	writer := &fakeBatchWriter{}
	cfg := testConfig()
	cfg.Namespace = "public"
	cfg.Apply = true
	cfg.Allowlist = []string{"*"}
	syncer, _ := newRoundSyncer(cfg, proxy, control, writer)
	if _, err := syncer.RunOnce(context.Background()); err != nil {
		t.Fatalf("run once: %v", err)
	}
	if len(proxy.namespaces) != 1 || proxy.namespaces[0] != "team-a" {
		t.Fatalf("proxy namespaces = %v, want team-a override", proxy.namespaces)
	}
	rows := control.upsertedRows()
	if len(rows) != 1 || rows[0].Namespace != "team-a" {
		t.Fatalf("rows = %+v, want effective team-a", rows)
	}
}

func TestCursorRowsNeverCarryEmptyNamespace(t *testing.T) {
	proxy := &fakeProxyClient{details: map[string]SkillDetail{"public|alpha": onlineDetail("1.0.0")}}
	control := &fakeControlClient{
		targets: TargetsResponse{Targets: []Target{testTarget("oaf-demo", SkillRef{Namespace: "", Name: "alpha", Version: "1.0.0", Mode: modeApply})}},
	}
	writer := &fakeBatchWriter{}
	syncer, _ := newRoundSyncer(testConfig(), proxy, control, writer)
	if _, err := syncer.RunOnce(context.Background()); err != nil {
		t.Fatalf("run once: %v", err)
	}
	for _, row := range control.upsertedRows() {
		if strings.TrimSpace(row.Namespace) == "" {
			t.Fatalf("cursor row with empty namespace: %+v", row)
		}
	}
}

func TestCursorBindingConflictBlocksSecondReference(t *testing.T) {
	proxy := &fakeProxyClient{details: map[string]SkillDetail{"public|alpha": onlineDetail("1.0.0")}}
	control := &fakeControlClient{
		targets: TargetsResponse{Targets: []Target{testTarget("oaf-demo",
			SkillRef{Namespace: "", Name: "alpha", Version: "1.0.0", Mode: modeApply},
			SkillRef{Namespace: "public", Name: "alpha", Version: "1.0.0", Mode: modeApply},
		)}},
	}
	writer := &fakeBatchWriter{}
	syncer, _ := newRoundSyncer(testConfig(), proxy, control, writer)
	report, err := syncer.RunOnce(context.Background())
	if err != nil {
		t.Fatalf("run once: %v", err)
	}
	if report.Conflicts != 1 || report.Blocked != 1 {
		t.Fatalf("report = %+v, want one conflict blocked", report)
	}
	if proxy.detailCalls != 1 {
		t.Fatalf("conflicting reference must not be probed, detail calls = %d", proxy.detailCalls)
	}
	rows := control.upsertedRows()
	if len(rows) != 1 {
		t.Fatalf("rows = %+v, want only the first claim", rows)
	}
	if rows[0].Namespace != "public" {
		t.Fatalf("claim row namespace = %q", rows[0].Namespace)
	}
	text := syncer.metrics.Render()
	if !strings.Contains(text, `nacos_skill_sync_upstream_total{result="config"} 1`) {
		t.Fatalf("metrics missing config result for conflict: %s", text)
	}
	if !strings.Contains(text, `nacos_skill_sync_skill_total{action="blocked"} 1`) {
		t.Fatalf("metrics missing blocked action for conflict: %s", text)
	}
}

func TestCursorStateTransitions(t *testing.T) {
	cases := []struct {
		name       string
		detail     SkillDetail
		detailErr  error
		refVersion string
		config     func(*Config)
		cursor     Cursor
		wantState  string
		wantEvi    bool
	}{
		{
			name:       "applied_to_pending_on_new_version_dry_run",
			detail:     onlineDetail("2.0.0"),
			refVersion: "2.0.0",
			cursor:     Cursor{Namespace: "public", SkillName: "alpha", Target: "oaf-demo", State: stateApplied, ResolvedVersion: "1.0.0", AppliedVersion: "1.0.0", AppliedName: "alpha"},
			wantState:  statePending,
		},
		{
			name:      "applied_to_upstream_missing",
			detailErr: ErrUpstreamNotFound,
			cursor:    Cursor{Namespace: "public", SkillName: "alpha", Target: "oaf-demo", State: stateApplied, ResolvedVersion: "1.0.0", AppliedVersion: "1.0.0", AppliedName: "alpha"},
			wantState: stateUpstreamMissing,
		},
		{
			name:      "applied_to_evicted_when_evict_enabled",
			detailErr: ErrUpstreamNotFound,
			config: func(cfg *Config) {
				cfg.Apply = true
				cfg.Evict = true
				cfg.Allowlist = []string{"*"}
			},
			cursor:    Cursor{Namespace: "public", SkillName: "alpha", Target: "oaf-demo", State: stateApplied, ResolvedVersion: "1.0.0", AppliedVersion: "1.0.0", AppliedName: "alpha-platform"},
			wantState: stateEvicted,
			wantEvi:   true,
		},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			proxy := &fakeProxyClient{
				details:      map[string]SkillDetail{"public|alpha": tc.detail},
				detailErrors: map[string]error{},
			}
			if tc.detailErr != nil {
				proxy.detailErrors["public|alpha"] = tc.detailErr
			}
			control := &fakeControlClient{
				targets: TargetsResponse{Targets: []Target{testTarget("oaf-demo", SkillRef{Name: "alpha", Version: pinnedVersion(tc.refVersion), Mode: modeApply})}},
				cursors: []Cursor{tc.cursor},
			}
			writer := &fakeBatchWriter{}
			cfg := testConfig()
			if tc.config != nil {
				tc.config(&cfg)
			}
			syncer, _ := newRoundSyncer(cfg, proxy, control, writer)
			if _, err := syncer.RunOnce(context.Background()); err != nil {
				t.Fatalf("run once: %v", err)
			}
			rows := control.upsertedRows()
			if len(rows) != 1 {
				t.Fatalf("rows = %+v, want one state transition", rows)
			}
			if rows[0].State != tc.wantState {
				t.Fatalf("state = %q, want %q", rows[0].State, tc.wantState)
			}
			if gotEvi := len(writer.deletes) > 0; gotEvi != tc.wantEvi {
				t.Fatalf("evicted = %t, want %t (deletes=%+v)", gotEvi, tc.wantEvi, writer.deletes)
			}
			if tc.wantEvi && writer.deletes[0] != tc.cursor.AppliedName {
				t.Fatalf("delete target = %q, want platform side name %q", writer.deletes[0], tc.cursor.AppliedName)
			}
		})
	}
}

func TestCursorGateBlockedRowsAbsentFromUpsertBody(t *testing.T) {
	detail := onlineDetail("1.0.0")
	detail.Labels = map[string]string{}
	proxy := &fakeProxyClient{details: map[string]SkillDetail{"public|alpha": detail}}
	control := &fakeControlClient{
		targets: TargetsResponse{Targets: []Target{testTarget("oaf-demo", SkillRef{Name: "alpha", Label: "stable", Mode: modeApply})}},
		cursors: []Cursor{{Namespace: "public", SkillName: "alpha", Target: "oaf-demo", State: stateApplied, ResolvedVersion: "0.9.0"}},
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
	if report.Blocked != 1 {
		t.Fatalf("report = %+v, want one blocked", report)
	}
	if len(control.upsertCalls) != 0 {
		t.Fatalf("gate-blocked rows must not reach the upsert body: %+v", control.upsertedRows())
	}
}

func TestCursorChangesDeduplicatesWithinRound(t *testing.T) {
	changes := newCursorChanges()
	key := cursorKey{Namespace: "public", SkillName: "alpha", Target: "oaf-demo"}
	changes.set(key, Cursor{Namespace: "public", SkillName: "alpha", Target: "oaf-demo", State: statePending})
	changes.set(key, Cursor{Namespace: "public", SkillName: "alpha", Target: "oaf-demo", State: stateApplied})
	if changes.len() != 1 {
		t.Fatalf("changes len = %d, want 1 deduplicated row", changes.len())
	}
	rows := changes.list()
	if len(rows) != 1 || rows[0].State != stateApplied {
		t.Fatalf("rows = %+v, want last write to win", rows)
	}
}

func TestCursorIndexLookup(t *testing.T) {
	rows := []Cursor{{Namespace: "public", SkillName: "alpha", Target: "oaf-demo", State: stateApplied}}
	index := newCursorIndex(rows)
	if got := index.get(cursorKey{Namespace: "public", SkillName: "alpha", Target: "oaf-demo"}); got.State != stateApplied {
		t.Fatalf("index lookup = %+v", got)
	}
	if got := index.get(cursorKey{Namespace: "public", SkillName: "beta", Target: "oaf-demo"}); got.State != "" {
		t.Fatalf("missing key must yield zero cursor, got %+v", got)
	}
}

func TestCountPendingIncludesFailedAndPending(t *testing.T) {
	index := newCursorIndex([]Cursor{
		{Namespace: "public", SkillName: "alpha", Target: "oaf-demo", State: stateApplied},
		{Namespace: "public", SkillName: "beta", Target: "oaf-demo", State: statePending},
		{Namespace: "public", SkillName: "gamma", Target: "oaf-demo", State: stateFailed},
	})
	changes := newCursorChanges()
	changes.set(cursorKey{Namespace: "public", SkillName: "delta", Target: "oaf-demo"}, Cursor{
		Namespace: "public", SkillName: "delta", Target: "oaf-demo", State: statePending,
	})
	if got := countPending(index, changes); got != 3 {
		t.Fatalf("pending = %d, want 3", got)
	}
}

func pinnedVersion(version string) string {
	if strings.TrimSpace(version) == "" {
		return "1.0.0"
	}
	return version
}
