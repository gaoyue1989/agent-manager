package main

import "testing"

func detailWith(enable bool, labels map[string]string, versions []VersionInfo) SkillDetail {
	return SkillDetail{
		NamespaceID: "public",
		Name:        "alpha",
		Enable:      enable,
		Labels:      labels,
		Versions:    versions,
	}
}

func TestResolveLatestUsesLatestLabel(t *testing.T) {
	detail := detailWith(true, map[string]string{"latest": "1.2.0"}, []VersionInfo{
		{Version: "1.0.0", Status: "editing"},
		{Version: "1.2.0", Status: "online"},
	})
	gate := ResolveLatest(detail)
	if !gate.Allowed || gate.ResolvedVersion != "1.2.0" || gate.Reason != "" {
		t.Fatalf("gate = %+v, want allowed on 1.2.0", gate)
	}
}

func TestResolveLatestBlocksDisabled(t *testing.T) {
	detail := detailWith(false, map[string]string{"latest": "1.0.0"}, []VersionInfo{{Version: "1.0.0", Status: "online"}})
	gate := ResolveLatest(detail)
	if gate.Allowed || gate.Reason != gateReasonDisabled {
		t.Fatalf("gate = %+v, want disabled", gate)
	}
}

func TestResolveLatestBlocksVersionMissing(t *testing.T) {
	detail := detailWith(true, map[string]string{"latest": "9.9.9"}, []VersionInfo{{Version: "1.0.0", Status: "online"}})
	gate := ResolveLatest(detail)
	if gate.Allowed || gate.Reason != gateReasonVersionMissing || gate.ResolvedVersion != "9.9.9" {
		t.Fatalf("gate = %+v, want version_missing echoed", gate)
	}
}

func TestResolveLatestBlocksNotOnline(t *testing.T) {
	detail := detailWith(true, map[string]string{"latest": "1.0.0"}, []VersionInfo{{Version: "1.0.0", Status: "reviewing"}})
	gate := ResolveLatest(detail)
	if gate.Allowed || gate.Reason != "status_reviewing" {
		t.Fatalf("gate = %+v, want status_reviewing", gate)
	}
}

func TestResolveLatestStatusEmptyBecomesUnknown(t *testing.T) {
	detail := detailWith(true, map[string]string{"latest": "1.0.0"}, []VersionInfo{{Version: "1.0.0", Status: ""}})
	gate := ResolveLatest(detail)
	if gate.Allowed || gate.Reason != "status_unknown" {
		t.Fatalf("gate = %+v, want status_unknown", gate)
	}
}

func TestResolveLatestBlocksWhenVersionsEmpty(t *testing.T) {
	detail := detailWith(true, map[string]string{"latest": "1.0.0"}, nil)
	gate := ResolveLatest(detail)
	if gate.Allowed || gate.Reason != gateReasonVersionMissing {
		t.Fatalf("gate = %+v, want version_missing for empty versions", gate)
	}
}

func TestResolveLatestFallsBackToHighestOnline(t *testing.T) {
	detail := detailWith(true, map[string]string{}, []VersionInfo{
		{Version: "1.0.0", Status: "online"},
		{Version: "1.10.0", Status: "online"},
		{Version: "1.9.0", Status: "online"},
	})
	gate := ResolveLatest(detail)
	if !gate.Allowed || gate.ResolvedVersion != "1.10.0" {
		t.Fatalf("gate = %+v, want 1.10.0 numeric semver order", gate)
	}
}

func TestResolveLatestFallbackIgnoresOfflineAndNonSemver(t *testing.T) {
	detail := detailWith(true, map[string]string{}, []VersionInfo{
		{Version: "1.0.0", Status: "online"},
		{Version: "1.10.0", Status: "online"},
		{Version: "1.9.0", Status: "online"},
		{Version: "2.0.0", Status: "reviewing"},
		{Version: "v2", Status: "online"},
	})
	gate := ResolveLatest(detail)
	if !gate.Allowed || gate.ResolvedVersion != "1.10.0" {
		t.Fatalf("gate = %+v, want semver online versions to outrank non-semver and offline", gate)
	}
}

func TestResolveLatestNoLatestNoOnlineIsBlocked(t *testing.T) {
	detail := detailWith(true, map[string]string{}, []VersionInfo{{Version: "1.0.0", Status: "reviewing"}})
	gate := ResolveLatest(detail)
	if gate.Allowed || gate.Reason != gateReasonNoOnlineVersion {
		t.Fatalf("gate = %+v, want no_online_version", gate)
	}
}

func TestCompareVersions(t *testing.T) {
	cases := []struct {
		a, b string
		want int
	}{
		{"1.0.0", "1.0.1", -1},
		{"1.9.0", "1.10.0", -1},
		{"01.0.0", "1.0.0", 0},
		{"1.0.0", "release-2", 1},
		{"abc", "abd", -1},
		{"1.2.3", "1.2.3", 0},
		{"2.0.0", "1.9.9", 1},
	}
	for _, tc := range cases {
		if got := compareVersions(tc.a, tc.b); got != tc.want {
			t.Fatalf("compareVersions(%q, %q) = %d, want %d", tc.a, tc.b, got, tc.want)
		}
	}
}
