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

func TestResolvePinAllowsVersionPinOnOnlineVersion(t *testing.T) {
	detail := detailWith(true, map[string]string{"stable": "1.2.0"}, []VersionInfo{
		{Version: "1.0.0", Status: "editing"},
		{Version: "1.2.0", Status: "online"},
	})
	gate := ResolvePin(detail, Pin{Version: "1.2.0"})
	if !gate.Allowed || gate.ResolvedVersion != "1.2.0" || gate.Reason != "" {
		t.Fatalf("gate = %+v, want allowed on 1.2.0", gate)
	}
}

func TestResolvePinAllowsLabelPinFromLabels(t *testing.T) {
	detail := detailWith(true, map[string]string{"stable": "1.2.0"}, []VersionInfo{
		{Version: "1.2.0", Status: "online"},
	})
	gate := ResolvePin(detail, Pin{Label: "stable"})
	if !gate.Allowed || gate.ResolvedVersion != "1.2.0" {
		t.Fatalf("gate = %+v, want allowed resolved from label", gate)
	}
}

func TestResolvePinBlocksMissingLabel(t *testing.T) {
	detail := detailWith(true, map[string]string{"beta": "1.0.0"}, []VersionInfo{
		{Version: "1.0.0", Status: "online"},
	})
	gate := ResolvePin(detail, Pin{Label: "stable"})
	if gate.Allowed || gate.Reason != gateReasonLabelMissing {
		t.Fatalf("gate = %+v, want label_missing", gate)
	}
}

func TestResolvePinBlocksVersionMissing(t *testing.T) {
	detail := detailWith(true, nil, []VersionInfo{{Version: "1.0.0", Status: "online"}})
	gate := ResolvePin(detail, Pin{Version: "9.9.9"})
	if gate.Allowed || gate.Reason != gateReasonVersionMissing {
		t.Fatalf("gate = %+v, want version_missing", gate)
	}
	if gate.ResolvedVersion != "9.9.9" {
		t.Fatalf("resolved version = %q, want the pinned value echoed", gate.ResolvedVersion)
	}
}

func TestResolvePinBlocksEditingStatus(t *testing.T) {
	detail := detailWith(true, nil, []VersionInfo{{Version: "1.0.0", Status: "editing"}})
	gate := ResolvePin(detail, Pin{Version: "1.0.0"})
	if gate.Allowed || gate.Reason != "status_editing" {
		t.Fatalf("gate = %+v, want status_editing", gate)
	}
}

func TestResolvePinBlocksReviewingStatus(t *testing.T) {
	detail := detailWith(true, map[string]string{"stable": "1.0.0"}, []VersionInfo{{Version: "1.0.0", Status: "reviewing"}})
	gate := ResolvePin(detail, Pin{Label: "stable"})
	if gate.Allowed || gate.Reason != "status_reviewing" {
		t.Fatalf("gate = %+v, want status_reviewing", gate)
	}
}

func TestResolvePinBlocksDisabledBeforePinResolution(t *testing.T) {
	detail := detailWith(false, nil, []VersionInfo{{Version: "1.0.0", Status: "online"}})
	gate := ResolvePin(detail, Pin{Label: "stable"})
	if gate.Allowed || gate.Reason != gateReasonDisabled {
		t.Fatalf("gate = %+v, want disabled to win over label_missing", gate)
	}
}

func TestResolvePinBlocksWhenVersionsEmpty(t *testing.T) {
	detail := detailWith(true, map[string]string{"stable": "1.0.0"}, nil)
	gate := ResolvePin(detail, Pin{Label: "stable"})
	if gate.Allowed || gate.Reason != gateReasonVersionMissing {
		t.Fatalf("gate = %+v, want version_missing for empty versions", gate)
	}
}

func TestResolvePinBlocksEmptyStatus(t *testing.T) {
	detail := detailWith(true, nil, []VersionInfo{{Version: "1.0.0", Status: ""}})
	gate := ResolvePin(detail, Pin{Version: "1.0.0"})
	if gate.Allowed || gate.Reason != "status_unknown" {
		t.Fatalf("gate = %+v, want status_unknown for empty status", gate)
	}
}
