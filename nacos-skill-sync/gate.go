package main

import "strings"

const (
	gateReasonDisabled       = "disabled"
	gateReasonLabelMissing   = "label_missing"
	gateReasonVersionMissing = "version_missing"
	gateReasonStatusPrefix   = "status_"
	gateReasonStatusUnknown  = "unknown"
	versionStatusOnline      = "online"
)

type Pin struct {
	Version string
	Label   string
}

type GateResult struct {
	Allowed         bool
	Reason          string
	ResolvedVersion string
}

func ResolvePin(detail SkillDetail, pin Pin) GateResult {
	if !detail.Enable {
		return GateResult{Reason: gateReasonDisabled}
	}
	resolved := strings.TrimSpace(pin.Version)
	if resolved == "" && strings.TrimSpace(pin.Label) != "" {
		value, ok := detail.Labels[strings.TrimSpace(pin.Label)]
		if !ok || strings.TrimSpace(value) == "" {
			return GateResult{Reason: gateReasonLabelMissing}
		}
		resolved = strings.TrimSpace(value)
	}
	info, ok := findVersion(detail.Versions, resolved)
	if !ok {
		return GateResult{Reason: gateReasonVersionMissing, ResolvedVersion: resolved}
	}
	status := strings.TrimSpace(info.Status)
	if status != versionStatusOnline {
		if status == "" {
			status = gateReasonStatusUnknown
		}
		return GateResult{Reason: gateReasonStatusPrefix + status, ResolvedVersion: resolved}
	}
	return GateResult{Allowed: true, ResolvedVersion: resolved}
}

func findVersion(versions []VersionInfo, version string) (VersionInfo, bool) {
	if version == "" {
		return VersionInfo{}, false
	}
	for _, info := range versions {
		if strings.TrimSpace(info.Version) == version {
			return info, true
		}
	}
	return VersionInfo{}, false
}
