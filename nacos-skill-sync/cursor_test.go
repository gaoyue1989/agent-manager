package main

import (
	"context"
	"strings"
	"testing"
)

func TestCursorRowsCarryConfiguredNamespace(t *testing.T) {
	proxy := &fakeProxyClient{
		lists:     map[string][]SkillDetail{"public": {{Name: "alpha", Enable: true, Labels: map[string]string{latestLabelName: "1.0.0"}}}},
		details:   map[string]SkillDetail{"public|alpha": onlineDetail("1.0.0")},
		downloads: map[string]ZipResult{"public|alpha": zipResultFor(t, "1.0.0")},
	}
	control := &fakeControlClient{targets: TargetsResponse{Targets: []Target{testTarget("oaf-demo")}}}
	writer := &fakeBatchWriter{}
	cfg := testConfig()
	cfg.Namespace = "public"
	cfg.Apply = true
	cfg.Allowlist = []string{"*"}
	syncer, _ := newRoundSyncer(cfg, proxy, control, writer)
	if _, err := syncer.RunOnce(context.Background()); err != nil {
		t.Fatalf("run once: %v", err)
	}
	if len(proxy.namespaces) == 0 || proxy.namespaces[0] != "public" {
		t.Fatalf("proxy namespaces = %v, want public first", proxy.namespaces)
	}
	rows := control.upsertedRows()
	if len(rows) != 1 || rows[0].Namespace != "public" {
		t.Fatalf("rows = %+v, want one published row", rows)
	}
}

func TestCursorRowsNeverCarryEmptyNamespace(t *testing.T) {
	proxy := &fakeProxyClient{
		lists:     map[string][]SkillDetail{"public": {{Name: "alpha", Enable: true, Labels: map[string]string{latestLabelName: "1.0.0"}}}},
		details:   map[string]SkillDetail{"public|alpha": onlineDetail("1.0.0")},
		downloads: map[string]ZipResult{"public|alpha": zipResultFor(t, "1.0.0")},
	}
	control := &fakeControlClient{targets: TargetsResponse{Targets: []Target{testTarget("oaf-demo")}}}
	writer := &fakeBatchWriter{}
	cfg := testConfig()
	cfg.Namespace = "public"
	cfg.Apply = true
	cfg.Allowlist = []string{"*"}
	syncer, _ := newRoundSyncer(cfg, proxy, control, writer)
	if _, err := syncer.RunOnce(context.Background()); err != nil {
		t.Fatalf("run once: %v", err)
	}
	for _, row := range control.upsertedRows() {
		if strings.TrimSpace(row.Namespace) == "" {
			t.Fatalf("cursor row with empty namespace: %+v", row)
		}
	}
}

func TestCursorRowsUseSingleConfiguredNamespace(t *testing.T) {
	proxy := &fakeProxyClient{
		lists:     map[string][]SkillDetail{"team-b": {{Name: "alpha", Enable: true, Labels: map[string]string{latestLabelName: "1.0.0"}}}},
		details:   map[string]SkillDetail{"team-b|alpha": onlineDetail("1.0.0")},
		downloads: map[string]ZipResult{"team-b|alpha": zipResultFor(t, "1.0.0")},
	}
	control := &fakeControlClient{targets: TargetsResponse{Targets: []Target{testTarget("oaf-demo")}}}
	writer := &fakeBatchWriter{}
	cfg := testConfig()
	cfg.Namespace = "team-b"
	cfg.Apply = true
	cfg.Allowlist = []string{"*"}
	syncer, _ := newRoundSyncer(cfg, proxy, control, writer)
	if _, err := syncer.RunOnce(context.Background()); err != nil {
		t.Fatalf("run once: %v", err)
	}
	rows := control.upsertedRows()
	if len(rows) != 1 || rows[0].Namespace != "team-b" {
		t.Fatalf("rows = %+v, want configured team-b", rows)
	}
}

func TestCursorStateTransitions(t *testing.T) {
	cases := []struct {
		name        string
		list        []SkillDetail
		detail      SkillDetail
		config      func(*Config)
		cursor      Cursor
		wantState   string
		wantEvicted bool
	}{
		{
			name:      "applied_to_pending_on_new_version_dry_run",
			list:      []SkillDetail{{Name: "alpha", Enable: true, Labels: map[string]string{latestLabelName: "2.0.0"}}},
			detail:    onlineDetail("2.0.0"),
			cursor:    Cursor{Namespace: "public", SkillName: "alpha", Target: "oaf-demo", State: stateApplied, ResolvedVersion: "1.0.0", AppliedVersion: "1.0.0", AppliedName: "alpha"},
			wantState: statePending,
		},
		{
			name:      "applied_to_upstream_missing",
			list:      []SkillDetail{},
			cursor:    Cursor{Namespace: "public", SkillName: "alpha", Target: "oaf-demo", State: stateApplied, ResolvedVersion: "1.0.0", AppliedVersion: "1.0.0", AppliedName: "alpha"},
			wantState: stateUpstreamMissing,
		},
		{
			name: "applied_to_evicted_when_evict_enabled",
			list: []SkillDetail{},
			config: func(cfg *Config) {
				cfg.Apply = true
				cfg.Evict = true
				cfg.Allowlist = []string{"*"}
			},
			cursor:      Cursor{Namespace: "public", SkillName: "alpha", Target: "oaf-demo", State: stateApplied, ResolvedVersion: "1.0.0", AppliedVersion: "1.0.0", AppliedName: "alpha-platform"},
			wantState:   stateEvicted,
			wantEvicted: true,
		},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			proxy := &fakeProxyClient{
				lists:     map[string][]SkillDetail{"public": tc.list},
				details:   map[string]SkillDetail{"public|alpha": tc.detail},
				downloads: map[string]ZipResult{"public|alpha": zipResultFor(t, "1.0.0")},
			}
			control := &fakeControlClient{
				targets: TargetsResponse{Targets: []Target{testTarget("oaf-demo")}},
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
			if gotEvict := len(writer.deletes) > 0; gotEvict != tc.wantEvicted {
				t.Fatalf("evicted = %t, want %t (deletes=%+v)", gotEvict, tc.wantEvicted, writer.deletes)
			}
			if tc.wantEvicted && writer.deletes[0] != tc.cursor.AppliedName {
				t.Fatalf("delete target = %q, want platform side name %q", writer.deletes[0], tc.cursor.AppliedName)
			}
		})
	}
}

func TestCursorGateBlockedRowsAbsentFromUpsertBody(t *testing.T) {
	detail := onlineDetail("1.0.0")
	detail.Versions = []VersionInfo{{Version: "1.0.0", Status: "reviewing"}}
	proxy := &fakeProxyClient{
		lists:   map[string][]SkillDetail{"public": {{Name: "alpha", Enable: true, Labels: map[string]string{latestLabelName: "1.0.0"}}}},
		details: map[string]SkillDetail{"public|alpha": detail},
	}
	control := &fakeControlClient{
		targets: TargetsResponse{Targets: []Target{testTarget("oaf-demo")}},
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
