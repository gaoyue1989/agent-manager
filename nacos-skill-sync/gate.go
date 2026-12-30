package main

import (
	"regexp"
	"strconv"
	"strings"
)

const (
	gateReasonDisabled        = "disabled"
	gateReasonVersionMissing  = "version_missing"
	gateReasonStatusPrefix    = "status_"
	gateReasonStatusUnknown   = "unknown"
	gateReasonNoOnlineVersion = "no_online_version"
	versionStatusOnline       = "online"
	latestLabelName           = "latest"
)

var versionSemverPattern = regexp.MustCompile(`^([0-9]+)\.([0-9]+)\.([0-9]+)$`)

type GateResult struct {
	Allowed         bool
	Reason          string
	ResolvedVersion string
}

func ResolveLatest(detail SkillDetail) GateResult {
	if !detail.Enable {
		return GateResult{Reason: gateReasonDisabled}
	}
	latest := strings.TrimSpace(detail.Labels[latestLabelName])
	if latest != "" {
		info, ok := findVersion(detail.Versions, latest)
		if !ok {
			return GateResult{Reason: gateReasonVersionMissing, ResolvedVersion: latest}
		}
		status := strings.TrimSpace(info.Status)
		if status != versionStatusOnline {
			if status == "" {
				status = gateReasonStatusUnknown
			}
			return GateResult{Reason: gateReasonStatusPrefix + status, ResolvedVersion: latest}
		}
		return GateResult{Allowed: true, ResolvedVersion: latest}
	}
	best := highestOnlineVersion(detail.Versions)
	if best == "" {
		return GateResult{Reason: gateReasonNoOnlineVersion}
	}
	return GateResult{Allowed: true, ResolvedVersion: best}
}

func highestOnlineVersion(versions []VersionInfo) string {
	best := ""
	for _, info := range versions {
		if strings.TrimSpace(info.Status) != versionStatusOnline {
			continue
		}
		version := strings.TrimSpace(info.Version)
		if version == "" {
			continue
		}
		if best == "" || compareVersions(version, best) > 0 {
			best = version
		}
	}
	return best
}

func compareVersions(a, b string) int {
	a = strings.TrimSpace(a)
	b = strings.TrimSpace(b)
	left := versionSemverPattern.FindStringSubmatch(a)
	right := versionSemverPattern.FindStringSubmatch(b)
	switch {
	case left != nil && right != nil:
		for i := 1; i <= 3; i++ {
			lv, _ := strconv.Atoi(left[i])
			rv, _ := strconv.Atoi(right[i])
			if lv < rv {
				return -1
			}
			if lv > rv {
				return 1
			}
		}
		return 0
	case left != nil:
		return 1
	case right != nil:
		return -1
	}
	return strings.Compare(a, b)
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
