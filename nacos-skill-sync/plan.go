package main

import (
	"errors"
	"strings"
)

type Action string

const (
	ActionHit          Action = "hit"
	ActionWouldPush    Action = "would_push"
	ActionPushed       Action = "pushed"
	ActionPushFailed   Action = "push_failed"
	ActionWouldEvict   Action = "would_evict"
	ActionEvicted      Action = "evicted"
	ActionSkippedNotS3 Action = "skipped_not_s3"
	ActionUpstreamGone Action = "upstream_missing"
	ActionBlocked      Action = "blocked"
)

const (
	modeApply             = "apply"
	modeDryRun            = "dry-run"
	storageTypeS3         = "s3"
	storageTypeLocal      = "local"
	upstreamResultOK      = "ok"
	upstreamResultMissing = "not_found"
	upstreamResultAuth    = "auth"
	upstreamResultConfig  = "config"
	upstreamResultRetry   = "retry"
	upstreamResultError   = "error"
	upstreamResultIdle    = "idle"
	upstreamNotOnline     = "version_not_online"
	gateReasonConflict    = "binding_conflict"
	reasonNotAllowlisted  = "not_allowlisted"
	reasonApplyDisabled   = "apply_disabled"
	reasonModeDryRun      = "mode_dry_run"
	reasonUpstreamError   = "upstream_error"
	reasonNotFound        = "not_found"
	unavailableNotS3      = "not_s3"
	unavailableUnreach    = "unreachable"
	unavailableReadOnly   = "read_only"
	md5SourceLocal        = "local"
	md5SourceHeader       = "header"
)

type PlanOptions struct {
	Apply     bool
	Allowlist []string
	Namespace string
	Evict     bool
}

type Decision struct {
	Action       Action
	Reason       string
	EffectiveNS  string
	Resolved     string
	NeedDownload bool
	NeedPush     bool
	NeedEvict    bool
}

func effectiveNamespace(ref SkillRef, global string) string {
	if namespace := strings.TrimSpace(ref.Namespace); namespace != "" {
		return namespace
	}
	return global
}

func allowlisted(allowlist []string, service, skill string) bool {
	entry := service + "/" + skill
	for _, item := range allowlist {
		if item == allowlistAny || item == entry {
			return true
		}
	}
	return false
}

func Decide(target Target, ref SkillRef, detail SkillDetail, detailErr error, cur Cursor, opts PlanOptions) Decision {
	decision := Decision{EffectiveNS: effectiveNamespace(ref, opts.Namespace)}
	if detailErr != nil {
		if errors.Is(detailErr, ErrUpstreamNotFound) {
			decision.Action = ActionUpstreamGone
			decision.Reason = reasonNotFound
			if opts.Evict && opts.Apply && allowlisted(opts.Allowlist, target.Service, ref.Name) && cur.AppliedName != "" {
				decision.Action = ActionWouldEvict
				decision.NeedEvict = true
			}
			return decision
		}
		decision.Action = ActionBlocked
		decision.Reason = reasonUpstreamError
		return decision
	}
	gate := ResolvePin(detail, Pin{Version: ref.Version, Label: ref.Label})
	if !gate.Allowed {
		decision.Action = ActionBlocked
		decision.Reason = gate.Reason
		return decision
	}
	decision.Resolved = gate.ResolvedVersion
	if cur.State == stateApplied && cur.ResolvedVersion == gate.ResolvedVersion {
		decision.Action = ActionHit
		return decision
	}
	decision.Action = ActionWouldPush
	if !opts.Apply {
		decision.Reason = reasonApplyDisabled
		return decision
	}
	if !allowlisted(opts.Allowlist, target.Service, ref.Name) {
		decision.Reason = reasonNotAllowlisted
		return decision
	}
	if ref.Mode != modeApply {
		decision.Reason = reasonModeDryRun
		return decision
	}
	decision.NeedDownload = true
	decision.NeedPush = true
	return decision
}

func gateResultKey(reason string) string {
	switch reason {
	case gateReasonDisabled, gateReasonLabelMissing, gateReasonVersionMissing:
		return reason
	}
	if strings.HasPrefix(reason, gateReasonStatusPrefix) {
		return upstreamNotOnline
	}
	return upstreamResultConfig
}

func upstreamResultForError(err error) string {
	switch {
	case errors.Is(err, ErrUpstreamNotFound):
		return upstreamResultMissing
	case errors.Is(err, ErrProxyAuth):
		return upstreamResultAuth
	case errors.Is(err, ErrProxyConfig):
		return upstreamResultConfig
	}
	return upstreamResultError
}
