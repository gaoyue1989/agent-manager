package main

import "testing"

func TestDecideHitSkipsDownloadAndPush(t *testing.T) {
	detail := onlineDetail("1.0.0")
	cur := Cursor{State: stateApplied, ResolvedVersion: "1.0.0", AppliedVersion: "1.0.0"}
	decision := Decide(testTarget("oaf-demo"), "alpha", detail, nil, cur, PlanOptions{Apply: true, Allowlist: []string{"*"}, Namespace: "public"})
	if decision.Action != ActionHit {
		t.Fatalf("decision = %+v, want hit", decision)
	}
	if decision.NeedDownload || decision.NeedPush {
		t.Fatalf("hit must not need download/push: %+v", decision)
	}
}

func TestDecideVersionGapWouldPush(t *testing.T) {
	detail := onlineDetail("2.0.0")
	cur := Cursor{State: stateApplied, ResolvedVersion: "1.0.0", AppliedVersion: "1.0.0"}
	decision := Decide(testTarget("oaf-demo"), "alpha", detail, nil, cur, PlanOptions{Apply: true, Allowlist: []string{"*"}, Namespace: "public"})
	if decision.Action != ActionWouldPush || !decision.NeedPush || !decision.NeedDownload {
		t.Fatalf("decision = %+v, want would_push with download/push", decision)
	}
	if decision.Resolved != "2.0.0" {
		t.Fatalf("resolved = %q, want 2.0.0", decision.Resolved)
	}
}

func TestDecideApplyDisabledReason(t *testing.T) {
	detail := onlineDetail("1.0.0")
	decision := Decide(testTarget("oaf-demo"), "alpha", detail, nil, Cursor{}, PlanOptions{Apply: false, Allowlist: []string{"*"}, Namespace: "public"})
	if decision.Action != ActionWouldPush || decision.NeedPush || decision.Reason != reasonApplyDisabled {
		t.Fatalf("decision = %+v, want would_push blocked by apply_disabled", decision)
	}
}

func TestDecideAllowlistMissReason(t *testing.T) {
	detail := onlineDetail("1.0.0")
	decision := Decide(testTarget("oaf-demo"), "alpha", detail, nil, Cursor{}, PlanOptions{Apply: true, Allowlist: []string{"oaf-other/alpha"}, Namespace: "public"})
	if decision.Action != ActionWouldPush || decision.NeedPush || decision.Reason != reasonNotAllowlisted {
		t.Fatalf("decision = %+v, want would_push blocked by not_allowlisted", decision)
	}
}

func TestDecideDisabledBlocked(t *testing.T) {
	detail := onlineDetail("1.0.0")
	detail.Enable = false
	decision := Decide(testTarget("oaf-demo"), "alpha", detail, nil, Cursor{}, PlanOptions{Apply: true, Allowlist: []string{"*"}, Namespace: "public"})
	if decision.Action != ActionBlocked || decision.Reason != gateReasonDisabled {
		t.Fatalf("decision = %+v, want blocked disabled", decision)
	}
}

func TestDecideNotOnlineBlocked(t *testing.T) {
	detail := onlineDetail("1.0.0")
	detail.Versions = []VersionInfo{{Version: "1.0.0", Status: "reviewing"}}
	decision := Decide(testTarget("oaf-demo"), "alpha", detail, nil, Cursor{}, PlanOptions{Apply: true, Allowlist: []string{"*"}, Namespace: "public"})
	if decision.Action != ActionBlocked || decision.Reason != "status_reviewing" {
		t.Fatalf("decision = %+v, want blocked status_reviewing", decision)
	}
}

func TestDecideProxyConfigErrorNeverEvicts(t *testing.T) {
	target := testTarget("oaf-demo")
	cur := Cursor{State: stateApplied, AppliedName: "alpha"}
	opts := PlanOptions{Apply: true, Allowlist: []string{"*"}, Namespace: "public", Evict: true}
	decision := Decide(target, "alpha", SkillDetail{}, ErrProxyConfig, cur, opts)
	if decision.NeedEvict {
		t.Fatalf("proxy config error must never set NeedEvict: %+v", decision)
	}
	if decision.Action == ActionUpstreamGone || decision.Action == ActionWouldEvict {
		t.Fatalf("proxy config error must not look like upstream_missing: %+v", decision)
	}
	missing := Decide(target, "alpha", SkillDetail{}, ErrUpstreamNotFound, cur, opts)
	if !missing.NeedEvict || missing.Action != ActionWouldEvict {
		t.Fatalf("only upstream not found may set NeedEvict: %+v", missing)
	}
}

func TestDecideUpstreamNotFoundWithoutEvictNeedsNoDelete(t *testing.T) {
	target := testTarget("oaf-demo")
	cur := Cursor{State: stateApplied, AppliedName: "alpha"}
	opts := PlanOptions{Apply: true, Allowlist: []string{"*"}, Namespace: "public", Evict: false}
	decision := Decide(target, "alpha", SkillDetail{}, ErrUpstreamNotFound, cur, opts)
	if decision.Action != ActionUpstreamGone || decision.NeedEvict {
		t.Fatalf("decision = %+v, want upstream gone without evict", decision)
	}
	noName := Decide(target, "alpha", SkillDetail{}, ErrUpstreamNotFound, Cursor{}, PlanOptions{Apply: true, Allowlist: []string{"*"}, Namespace: "public", Evict: true})
	if noName.NeedEvict {
		t.Fatalf("missing appliedName must not evict: %+v", noName)
	}
	notAllow := Decide(target, "alpha", SkillDetail{}, ErrUpstreamNotFound, cur, PlanOptions{Apply: true, Allowlist: []string{"oaf-other/alpha"}, Namespace: "public", Evict: true})
	if notAllow.NeedEvict {
		t.Fatalf("allowlist miss must not evict: %+v", notAllow)
	}
	noApply := Decide(target, "alpha", SkillDetail{}, ErrUpstreamNotFound, cur, PlanOptions{Apply: false, Allowlist: []string{"*"}, Namespace: "public", Evict: true})
	if noApply.NeedEvict {
		t.Fatalf("apply disabled must not evict: %+v", noApply)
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

func TestAllowlistMatchesServiceWildcard(t *testing.T) {
	if !allowlisted([]string{"oaf-demo/*"}, "oaf-demo", "alpha") {
		t.Fatal("service wildcard must match every skill of that service")
	}
	if !allowlisted([]string{"oaf-demo/*"}, "oaf-demo", "beta") {
		t.Fatal("service wildcard must match a second skill")
	}
}

func TestAllowlistGlobalStarMatchesAll(t *testing.T) {
	for _, skill := range []string{"alpha", "beta", "gamma"} {
		if !allowlisted([]string{"*"}, "oaf-demo", skill) {
			t.Fatalf("global star must match %s", skill)
		}
	}
}

func TestAllowlistExactEntryDoesNotMatchSibling(t *testing.T) {
	if allowlisted([]string{"oaf-demo/alpha"}, "oaf-demo", "beta") {
		t.Fatal("exact entry must not match sibling skill")
	}
	if allowlisted([]string{"oaf-demo/*"}, "oaf-other", "alpha") {
		t.Fatal("service wildcard must not match another service")
	}
}

func TestGateResultKeyMapping(t *testing.T) {
	cases := map[string]string{
		gateReasonDisabled:        "disabled",
		gateReasonVersionMissing:  "version_missing",
		gateReasonNoOnlineVersion: "version_not_online",
		gateReasonNameConflict:    "name_conflict",
		"status_reviewing":        "version_not_online",
		"status_editing":          "version_not_online",
		"status_unknown":          "version_not_online",
		"anything_else":           "config",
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
	if got := upstreamResultForError(ErrListIncomplete); got != "error" {
		t.Fatalf("list incomplete mapping = %q", got)
	}
}

func TestSourceRoundContractConstants(t *testing.T) {
	if sourceRoundOK != "ok" || sourceReasonConfigInvalid != "config_invalid" {
		t.Fatalf("source round ok/config constants drifted: %q %q", sourceRoundOK, sourceReasonConfigInvalid)
	}
	if sourceReasonListFailed != "list_failed" || sourceReasonRoundAborted != "round_aborted" {
		t.Fatalf("source round list/abort constants drifted: %q %q", sourceReasonListFailed, sourceReasonRoundAborted)
	}
	if sourceReasonBudgetExhausted != "budget_exhausted" || sourceReasonCursorUpsertFailed != "cursor_upsert_failed" {
		t.Fatalf("source round budget/cursor constants drifted: %q %q", sourceReasonBudgetExhausted, sourceReasonCursorUpsertFailed)
	}
	if stateBlockedConflict != "blocked_conflict" || gateResultKey(gateReasonNameConflict) != "name_conflict" {
		t.Fatalf("conflict contract drifted: state=%q result=%q", stateBlockedConflict, gateResultKey(gateReasonNameConflict))
	}
	if cycleResultPartial != "partial" || upstreamResultConflict != "name_conflict" {
		t.Fatalf("cycle/upstream contract drifted: %q %q", cycleResultPartial, upstreamResultConflict)
	}
}
