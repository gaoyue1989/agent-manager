package service

import (
	"encoding/json"
	"errors"
	"fmt"
	"strings"
	"testing"
	"time"

	"agent-manager/backend/internal/store"
)

func seedSyncService(t *testing.T, core *Core, k8sName, status, clusterURL, envJSON string) {
	t.Helper()
	svc := store.ServiceEntity{
		K8sName:    k8sName,
		Status:     status,
		ClusterURL: clusterURL,
		EnvJSON:    envJSON,
		ShortName:  strings.TrimPrefix(k8sName, "oaf-"),
	}
	if err := core.DB.Create(&svc).Error; err != nil {
		t.Fatal(err)
	}
}

func seedSkillSyncConfigTargets(t *testing.T, core *Core, targets ...string) {
	t.Helper()
	raw, err := json.Marshal(targets)
	if err != nil {
		t.Fatal(err)
	}
	row := store.NacosSkillSyncConfig{
		ID:             1,
		ProxyBaseURL:   "http://proxy.internal:18080",
		Namespace:      "public",
		Username:       "reader-ro",
		PasswordCipher: "cipher",
		ProxyTimeout:   "30s",
		TargetServices: string(raw),
		Version:        1,
		UpdatedBy:      "admin",
		UpdatedAt:      time.Now().UTC(),
	}
	if err := core.DB.Create(&row).Error; err != nil {
		t.Fatal(err)
	}
}

func seedSkillSyncSourceRow(t *testing.T, core *Core, sortOrder int, baseURL, namespace, username, cipher string) store.NacosSkillSyncSource {
	t.Helper()
	row := store.NacosSkillSyncSource{
		SortOrder:      sortOrder,
		ProxyBaseURL:   baseURL,
		Namespace:      namespace,
		Username:       username,
		PasswordCipher: cipher,
		ProxyTimeout:   "30s",
		CreatedAt:      time.Now().UTC(),
		UpdatedAt:      time.Now().UTC(),
	}
	if err := core.DB.Create(&row).Error; err != nil {
		t.Fatal(err)
	}
	return row
}

func seedDefaultSkillSyncSource(t *testing.T, core *Core) store.NacosSkillSyncSource {
	t.Helper()
	return seedSkillSyncSourceRow(t, core, 0, "http://proxy.internal:18080", "public", "reader-ro", "cipher")
}

func findTarget(targets SkillSyncTargets, service string) (SkillSyncTarget, bool) {
	for _, target := range targets.Targets {
		if target.Service == service {
			return target, true
		}
	}
	return SkillSyncTarget{}, false
}

func TestSkillSyncTargetsStorageTypeAndSyncEnabled(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	seedSyncService(t, core, "oaf-s3-running", store.StatusRunning, "http://oaf-s3-running-svc.test.svc.cluster.local:8100", `{"SKILL_STORAGE_TYPE":"s3"}`)
	seedSyncService(t, core, "oaf-local-running", store.StatusRunning, "http://oaf-local-running-svc.test.svc.cluster.local:8100", `{}`)
	seedSyncService(t, core, "oaf-s3-stopped", store.StatusStopped, "http://oaf-s3-stopped-svc.test.svc.cluster.local:8100", `{"SKILL_STORAGE_TYPE":"s3"}`)
	seedSkillSyncConfigTargets(t, core, "oaf-s3-running", "oaf-local-running", "oaf-s3-stopped")
	targets, err := core.SkillSyncTargets(true)
	if err != nil {
		t.Fatalf("targets: %v", err)
	}
	if targets.SchemaVersion != 2 || targets.GeneratedAt == "" {
		t.Fatalf("targets envelope invalid: %+v", targets)
	}
	cases := []struct {
		service     string
		storageType string
		syncEnabled bool
	}{
		{"oaf-s3-running", "s3", true},
		{"oaf-local-running", "local", false},
		{"oaf-s3-stopped", "s3", false},
	}
	for _, tc := range cases {
		target, ok := findTarget(targets, tc.service)
		if !ok {
			t.Fatalf("target %s missing", tc.service)
		}
		if target.StorageType != tc.storageType {
			t.Fatalf("target %s storageType = %q, want %q", tc.service, target.StorageType, tc.storageType)
		}
		if target.SyncEnabled != tc.syncEnabled {
			t.Fatalf("target %s syncEnabled = %t, want %t", tc.service, target.SyncEnabled, tc.syncEnabled)
		}
		if target.WorkspaceID != 0 {
			t.Fatalf("target %s workspaceId = %d, want 0", tc.service, target.WorkspaceID)
		}
	}
}

func TestSkillSyncTargetsDefaultsToSyncEnabledOnly(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	seedSyncService(t, core, "oaf-s3-running", store.StatusRunning, "http://oaf-s3-running-svc.test.svc.cluster.local:8100", `{"SKILL_STORAGE_TYPE":"s3"}`)
	seedSyncService(t, core, "oaf-local-running", store.StatusRunning, "http://oaf-local-running-svc.test.svc.cluster.local:8100", `{}`)
	seedSkillSyncConfigTargets(t, core, "oaf-s3-running", "oaf-local-running")
	targets, err := core.SkillSyncTargets(false)
	if err != nil {
		t.Fatalf("targets: %v", err)
	}
	if len(targets.Targets) != 1 || targets.Targets[0].Service != "oaf-s3-running" {
		t.Fatalf("default targets = %+v, want only oaf-s3-running", targets.Targets)
	}
}

func TestSkillSyncTargetsPrefersClusterURL(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	seedSyncService(t, core, "oaf-custom", store.StatusRunning, "http://10.0.0.9:8100", `{"SKILL_STORAGE_TYPE":"s3"}`)
	seedSkillSyncConfigTargets(t, core, "oaf-custom")
	targets, err := core.SkillSyncTargets(false)
	if err != nil {
		t.Fatalf("targets: %v", err)
	}
	if len(targets.Targets) != 1 || targets.Targets[0].BaseURL != "http://10.0.0.9:8100" {
		t.Fatalf("baseUrl = %+v, want ClusterURL to win", targets.Targets)
	}
}

func TestSkillSyncTargetsDerivesBaseURLWhenClusterURLEmpty(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	seedSyncService(t, core, "oaf-demo", store.StatusRunning, "", `{"SKILL_STORAGE_TYPE":"s3"}`)
	seedSkillSyncConfigTargets(t, core, "oaf-demo")
	targets, err := core.SkillSyncTargets(false)
	if err != nil {
		t.Fatalf("targets: %v", err)
	}
	if len(targets.Targets) != 1 {
		t.Fatalf("targets = %+v, want 1", targets.Targets)
	}
	want := "http://oaf-demo-svc.test.svc.cluster.local:8100"
	if targets.Targets[0].BaseURL != want {
		t.Fatalf("baseUrl = %q, want %q", targets.Targets[0].BaseURL, want)
	}
	if targets.Targets[0].ShortName != "demo" {
		t.Fatalf("shortName = %q, want demo", targets.Targets[0].ShortName)
	}
}

func TestSkillSyncTargetsInvalidEnvJSONDoesNotFail(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	seedSyncService(t, core, "oaf-broken", store.StatusRunning, "http://oaf-broken-svc.test.svc.cluster.local:8100", `{"SKILL_STORAGE_TYPE":`)
	seedSkillSyncConfigTargets(t, core, "oaf-broken")
	targets, err := core.SkillSyncTargets(true)
	if err != nil {
		t.Fatalf("targets must not fail on bad env json: %v", err)
	}
	target, ok := findTarget(targets, "oaf-broken")
	if !ok {
		t.Fatal("broken-env target missing")
	}
	if target.StorageType != "local" || target.SyncEnabled {
		t.Fatalf("broken env must degrade to local/disabled, got %+v", target)
	}
}

func TestSkillSyncTargetsSelectsOnlyConfiguredServices(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	seedSyncService(t, core, "oaf-a", store.StatusRunning, "http://oaf-a-svc.test.svc.cluster.local:8100", `{"SKILL_STORAGE_TYPE":"s3"}`)
	seedSyncService(t, core, "oaf-b", store.StatusRunning, "http://oaf-b-svc.test.svc.cluster.local:8100", `{"SKILL_STORAGE_TYPE":"s3"}`)
	seedSyncService(t, core, "oaf-c", store.StatusRunning, "http://oaf-c-svc.test.svc.cluster.local:8100", `{"SKILL_STORAGE_TYPE":"s3"}`)
	seedSkillSyncConfigTargets(t, core, "oaf-c", "oaf-a")
	targets, err := core.SkillSyncTargets(false)
	if err != nil {
		t.Fatalf("targets: %v", err)
	}
	if len(targets.Targets) != 2 {
		t.Fatalf("targets = %+v, want 2", targets.Targets)
	}
	if targets.Targets[0].Service != "oaf-a" || targets.Targets[1].Service != "oaf-c" {
		t.Fatalf("targets = %+v, want oaf-a then oaf-c in k8s_name order", targets.Targets)
	}
}

func TestSkillSyncTargetsSkipsUnreadyUnlessIncludeDisabled(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	seedSyncService(t, core, "oaf-stopped", store.StatusStopped, "http://oaf-stopped-svc.test.svc.cluster.local:8100", `{"SKILL_STORAGE_TYPE":"s3"}`)
	seedSkillSyncConfigTargets(t, core, "oaf-stopped")
	enabledOnly, err := core.SkillSyncTargets(false)
	if err != nil {
		t.Fatalf("targets: %v", err)
	}
	if len(enabledOnly.Targets) != 0 {
		t.Fatalf("enabled-only targets = %+v, want empty", enabledOnly.Targets)
	}
	withDisabled, err := core.SkillSyncTargets(true)
	if err != nil {
		t.Fatalf("targets: %v", err)
	}
	if len(withDisabled.Targets) != 1 || withDisabled.Targets[0].SyncEnabled {
		t.Fatalf("includeDisabled targets = %+v, want one unsynced row", withDisabled.Targets)
	}
}

func TestSkillSyncTargetsEmptyWhenUnconfigured(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	seedSyncService(t, core, "oaf-demo", store.StatusRunning, "http://oaf-demo-svc.test.svc.cluster.local:8100", `{"SKILL_STORAGE_TYPE":"s3"}`)
	targets, err := core.SkillSyncTargets(true)
	if err != nil {
		t.Fatalf("targets: %v", err)
	}
	if len(targets.Targets) != 0 || targets.SchemaVersion != 2 {
		t.Fatalf("targets = %+v, want empty list and schemaVersion 2", targets)
	}
}

func TestSkillSyncTargetsIgnoresMissingService(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	seedSyncService(t, core, "oaf-a", store.StatusRunning, "http://oaf-a-svc.test.svc.cluster.local:8100", `{"SKILL_STORAGE_TYPE":"s3"}`)
	seedSkillSyncConfigTargets(t, core, "oaf-a", "oaf-missing")
	targets, err := core.SkillSyncTargets(true)
	if err != nil {
		t.Fatalf("targets: %v", err)
	}
	if len(targets.Targets) != 1 || targets.Targets[0].Service != "oaf-a" {
		t.Fatalf("targets = %+v, want only oaf-a", targets.Targets)
	}
}

func TestSkillSyncTargetsMarksNotS3AsIncludeDisabledRow(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	seedSyncService(t, core, "oaf-local", store.StatusRunning, "http://oaf-local-svc.test.svc.cluster.local:8100", `{}`)
	seedSkillSyncConfigTargets(t, core, "oaf-local")
	enabledOnly, err := core.SkillSyncTargets(false)
	if err != nil {
		t.Fatalf("targets: %v", err)
	}
	if len(enabledOnly.Targets) != 0 {
		t.Fatalf("enabled-only targets = %+v, want empty", enabledOnly.Targets)
	}
	withDisabled, err := core.SkillSyncTargets(true)
	if err != nil {
		t.Fatalf("targets: %v", err)
	}
	if len(withDisabled.Targets) != 1 {
		t.Fatalf("targets = %+v, want one row", withDisabled.Targets)
	}
	target := withDisabled.Targets[0]
	if target.Service != "oaf-local" || target.StorageType != "local" || target.SyncEnabled {
		t.Fatalf("target = %+v, want local/unsynced row", target)
	}
}

func TestSkillSyncTargetsSchemaVersionIsTwo(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	seedSyncService(t, core, "oaf-demo", store.StatusRunning, "http://oaf-demo-svc.test.svc.cluster.local:8100", `{"SKILL_STORAGE_TYPE":"s3"}`)
	seedSkillSyncConfigTargets(t, core, "oaf-demo")
	targets, err := core.SkillSyncTargets(false)
	if err != nil {
		t.Fatalf("targets: %v", err)
	}
	if targets.SchemaVersion != 2 {
		t.Fatalf("schemaVersion = %d, want 2", targets.SchemaVersion)
	}
}

func cursorInput(namespace, skill, target string) SkillSyncCursorInput {
	return SkillSyncCursorInput{
		Namespace:       namespace,
		SkillName:       skill,
		Target:          target,
		MD5:             "0123456789abcdef0123456789abcdef",
		ResolvedVersion: "1.0.0",
		AppliedVersion:  "1.0.0",
		AppliedMD5:      "0123456789abcdef0123456789abcdef",
		AppliedName:     skill,
		State:           "applied",
	}
}

func TestSkillSyncUpsertCursorsInsertsThenUpdates(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	seedDefaultSkillSyncSource(t, core)
	first := cursorInput("public", "alpha", "oaf-demo")
	count, err := core.SkillSyncUpsertCursors([]SkillSyncCursorInput{first})
	if err != nil || count != 1 {
		t.Fatalf("first upsert count=%d err=%v", count, err)
	}
	before := store.NacosSkillCursor{}
	if err := core.DB.Where("namespace = ? AND skill_name = ? AND target_service = ?", "public", "alpha", "oaf-demo").First(&before).Error; err != nil {
		t.Fatal(err)
	}
	if before.SourceID != 1 {
		t.Fatalf("stored cursor source = %d, want the default source id 1", before.SourceID)
	}
	if before.State != "applied" || before.MD5 != first.MD5 {
		t.Fatalf("stored cursor = %+v", before)
	}
	time.Sleep(5 * time.Millisecond)
	second := first
	second.State = "failed"
	second.LastError = "batch rejected"
	second.ResolvedVersion = "2.0.0"
	count, err = core.SkillSyncUpsertCursors([]SkillSyncCursorInput{second})
	if err != nil || count != 1 {
		t.Fatalf("second upsert count=%d err=%v", count, err)
	}
	rows := []store.NacosSkillCursor{}
	if err := core.DB.Find(&rows).Error; err != nil {
		t.Fatal(err)
	}
	if len(rows) != 1 {
		t.Fatalf("rows = %d, want 1 after upsert on composite key", len(rows))
	}
	if rows[0].State != "failed" || rows[0].ResolvedVersion != "2.0.0" || rows[0].LastError != "batch rejected" {
		t.Fatalf("updated row = %+v", rows[0])
	}
	if !rows[0].UpdatedAt.After(before.UpdatedAt) {
		t.Fatalf("updatedAt did not advance: before=%s after=%s", before.UpdatedAt, rows[0].UpdatedAt)
	}
}

func TestSkillSyncUpsertCursorsRejectsUnknownState(t *testing.T) {
	for _, state := range []string{"blocked", "disabled", "", "running"} {
		input := cursorInput("public", "alpha", "oaf-demo")
		input.State = state
		t.Run("state_"+state, func(t *testing.T) {
			core, _, cleanup := newTestCore(t)
			defer cleanup()
			seedDefaultSkillSyncSource(t, core)
			_, err := core.SkillSyncUpsertCursors([]SkillSyncCursorInput{input})
			if !errors.Is(err, ErrInvalidForm) {
				t.Fatalf("state %q: want ErrInvalidForm, got %v", state, err)
			}
		})
	}
}

func TestSkillSyncUpsertCursorsRejectsEmptyNamespaceAndBadMD5(t *testing.T) {
	cases := []struct {
		name   string
		mutate func(*SkillSyncCursorInput)
	}{
		{"empty_namespace", func(in *SkillSyncCursorInput) { in.Namespace = "" }},
		{"namespace_with_space", func(in *SkillSyncCursorInput) { in.Namespace = "team a" }},
		{"bad_md5", func(in *SkillSyncCursorInput) { in.MD5 = "xyz" }},
		{"bad_applied_md5", func(in *SkillSyncCursorInput) { in.AppliedMD5 = "short" }},
		{"empty_target", func(in *SkillSyncCursorInput) { in.Target = "" }},
		{"bad_skill_name", func(in *SkillSyncCursorInput) { in.SkillName = "Bad_Name" }},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			core, _, cleanup := newTestCore(t)
			defer cleanup()
			seedDefaultSkillSyncSource(t, core)
			input := cursorInput("public", "alpha", "oaf-demo")
			tc.mutate(&input)
			if _, err := core.SkillSyncUpsertCursors([]SkillSyncCursorInput{input}); !errors.Is(err, ErrInvalidForm) {
				t.Fatalf("want ErrInvalidForm, got %v", err)
			}
		})
	}
}

func TestSkillSyncUpsertCursorsRejectsTooManyRows(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	seedDefaultSkillSyncSource(t, core)
	rows := make([]SkillSyncCursorInput, 0, skillSyncCursorRowLimit+1)
	for i := 0; i < skillSyncCursorRowLimit+1; i++ {
		rows = append(rows, cursorInput("public", "alpha", "oaf-demo"))
	}
	if _, err := core.SkillSyncUpsertCursors(rows); !errors.Is(err, ErrInvalidForm) {
		t.Fatalf("want ErrInvalidForm for %d rows, got %v", len(rows), err)
	}
}

func TestSkillSyncUpsertCursorsAcceptsFiveHundredRows(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	seedDefaultSkillSyncSource(t, core)
	rows := make([]SkillSyncCursorInput, 0, skillSyncCursorRowLimit)
	for i := 0; i < skillSyncCursorRowLimit; i++ {
		input := cursorInput("public", "alpha", "oaf-demo")
		input.Source = 1
		input.Target = fmt.Sprintf("oaf-target-%d", i)
		rows = append(rows, input)
	}
	count, err := core.SkillSyncUpsertCursors(rows)
	if err != nil || count != skillSyncCursorRowLimit {
		t.Fatalf("upsert count=%d err=%v, want %d", count, err, skillSyncCursorRowLimit)
	}
}

func TestSkillSyncUpsertCursorsTruncatesLongLastError(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	seedDefaultSkillSyncSource(t, core)
	input := cursorInput("public", "alpha", "oaf-demo")
	input.State = "failed"
	input.LastError = strings.Repeat("错", 400)
	count, err := core.SkillSyncUpsertCursors([]SkillSyncCursorInput{input})
	if err != nil || count != 1 {
		t.Fatalf("upsert count=%d err=%v", count, err)
	}
	row := store.NacosSkillCursor{}
	if err := core.DB.First(&row).Error; err != nil {
		t.Fatal(err)
	}
	if len(row.LastError) > skillSyncLastErrorLimit {
		t.Fatalf("lastError length = %d, want <= %d", len(row.LastError), skillSyncLastErrorLimit)
	}
	if row.LastError == "" {
		t.Fatal("lastError must keep a truncated prefix")
	}
}

func TestSkillSyncCursorsFilterAndOrder(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	seedDefaultSkillSyncSource(t, core)
	rows := []SkillSyncCursorInput{
		cursorInput("public", "beta", "oaf-b"),
		cursorInput("public", "alpha", "oaf-b"),
		cursorInput("team-a", "alpha", "oaf-a"),
	}
	rows[2].State = "failed"
	if _, err := core.SkillSyncUpsertCursors(rows); err != nil {
		t.Fatal(err)
	}
	all, err := core.SkillSyncCursors(SkillSyncCursorFilter{})
	if err != nil {
		t.Fatal(err)
	}
	if len(all) != 3 {
		t.Fatalf("rows = %d, want 3", len(all))
	}
	if all[0].Namespace != "public" || all[0].SkillName != "alpha" || all[2].Namespace != "team-a" {
		t.Fatalf("order not stable: %+v", all)
	}
	filtered, err := core.SkillSyncCursors(SkillSyncCursorFilter{Namespace: "team-a", State: "failed"})
	if err != nil {
		t.Fatal(err)
	}
	if len(filtered) != 1 || filtered[0].TargetService != "oaf-a" {
		t.Fatalf("filtered = %+v, want single team-a row", filtered)
	}
}

func TestSkillSyncUpsertCursorsDefaultsSourceToFirstSource(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	other := seedSkillSyncSourceRow(t, core, 1, "http://proxy-b.internal:18080", "team-b", "reader-b", "cipher-b")
	primary := seedSkillSyncSourceRow(t, core, 0, "http://proxy-a.internal:18080", "team-a", "reader-a", "cipher-a")
	if _, err := core.SkillSyncUpsertCursors([]SkillSyncCursorInput{cursorInput("public", "alpha", "oaf-demo")}); err != nil {
		t.Fatalf("upsert without source: %v", err)
	}
	rows := []store.NacosSkillCursor{}
	if err := core.DB.Find(&rows).Error; err != nil {
		t.Fatal(err)
	}
	if len(rows) != 1 || rows[0].SourceID != primary.ID {
		t.Fatalf("rows = %+v, want source_id %d", rows, primary.ID)
	}
	explicit := cursorInput("public", "alpha", "oaf-demo")
	explicit.Source = int64(other.ID)
	if _, err := core.SkillSyncUpsertCursors([]SkillSyncCursorInput{explicit}); err != nil {
		t.Fatalf("upsert with explicit source: %v", err)
	}
	var count int64
	if err := core.DB.Model(&store.NacosSkillCursor{}).Count(&count).Error; err != nil {
		t.Fatal(err)
	}
	if count != 2 {
		t.Fatalf("cursor rows = %d, want 2 (same key on two sources)", count)
	}
}

func TestSkillSyncUpsertCursorsRejectsDefaultSourceWithoutAnySource(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	_, err := core.SkillSyncUpsertCursors([]SkillSyncCursorInput{cursorInput("public", "alpha", "oaf-demo")})
	if !errors.Is(err, ErrInvalidForm) || !strings.Contains(err.Error(), "no skill-sync source configured") {
		t.Fatalf("want ErrInvalidForm mentioning no skill-sync source configured, got %v", err)
	}
}

func TestSkillSyncUpsertCursorsRejectsNegativeSource(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	seedDefaultSkillSyncSource(t, core)
	input := cursorInput("public", "alpha", "oaf-demo")
	input.Source = -1
	if _, err := core.SkillSyncUpsertCursors([]SkillSyncCursorInput{input}); !errors.Is(err, ErrInvalidForm) {
		t.Fatalf("want ErrInvalidForm for negative source, got %v", err)
	}
}

func TestSkillSyncUpsertCursorsRejectsUnknownSource(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	seedDefaultSkillSyncSource(t, core)
	input := cursorInput("public", "alpha", "oaf-demo")
	input.Source = 4242
	_, err := core.SkillSyncUpsertCursors([]SkillSyncCursorInput{input})
	if !errors.Is(err, ErrInvalidForm) || !strings.Contains(err.Error(), "source 4242 not found") {
		t.Fatalf("want ErrInvalidForm mentioning source 4242 not found, got %v", err)
	}
	rows := []store.NacosSkillCursor{}
	if err := core.DB.Find(&rows).Error; err != nil {
		t.Fatal(err)
	}
	if len(rows) != 0 {
		t.Fatalf("rows = %+v, want no ghost cursor written", rows)
	}
}

func TestSkillSyncUpsertCursorsAcceptsBlockedConflictState(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	seedDefaultSkillSyncSource(t, core)
	input := cursorInput("public", "alpha", "oaf-demo")
	input.State = "blocked_conflict"
	input.LastError = "name_conflict: owned by source 1"
	if _, err := core.SkillSyncUpsertCursors([]SkillSyncCursorInput{input}); err != nil {
		t.Fatalf("blocked_conflict must be accepted: %v", err)
	}
	rows := []store.NacosSkillCursor{}
	if err := core.DB.Find(&rows).Error; err != nil {
		t.Fatal(err)
	}
	if len(rows) != 1 || rows[0].State != "blocked_conflict" {
		t.Fatalf("rows = %+v, want blocked_conflict row", rows)
	}
}

func TestSkillSyncCursorsFilterBySourceAndOrderBySource(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	first := seedSkillSyncSourceRow(t, core, 0, "http://proxy-a.internal:18080", "team-a", "reader-a", "cipher-a")
	second := seedSkillSyncSourceRow(t, core, 1, "http://proxy-b.internal:18080", "team-b", "reader-b", "cipher-b")
	rows := []SkillSyncCursorInput{cursorInput("public", "alpha", "oaf-demo"), cursorInput("public", "alpha", "oaf-demo")}
	rows[0].Source = int64(second.ID)
	rows[1].Source = int64(first.ID)
	if _, err := core.SkillSyncUpsertCursors(rows); err != nil {
		t.Fatal(err)
	}
	all, err := core.SkillSyncCursors(SkillSyncCursorFilter{})
	if err != nil {
		t.Fatal(err)
	}
	if len(all) != 2 || all[0].SourceID != first.ID || all[1].SourceID != second.ID {
		t.Fatalf("order = %+v, want source_id ascending", all)
	}
	filtered, err := core.SkillSyncCursors(SkillSyncCursorFilter{Source: int64(second.ID)})
	if err != nil {
		t.Fatal(err)
	}
	if len(filtered) != 1 || filtered[0].SourceID != second.ID {
		t.Fatalf("filtered = %+v, want only the second source row", filtered)
	}
	updated := cursorInput("public", "alpha", "oaf-demo")
	updated.Source = int64(first.ID)
	updated.State = "failed"
	if _, err := core.SkillSyncUpsertCursors([]SkillSyncCursorInput{updated}); err != nil {
		t.Fatal(err)
	}
	var count int64
	if err := core.DB.Model(&store.NacosSkillCursor{}).Count(&count).Error; err != nil {
		t.Fatal(err)
	}
	if count != 2 {
		t.Fatalf("cursor rows = %d, want 2 (upsert must not merge across sources)", count)
	}
	bySource, err := core.SkillSyncCursors(SkillSyncCursorFilter{Source: int64(second.ID)})
	if err != nil {
		t.Fatal(err)
	}
	if len(bySource) != 1 || bySource[0].State != "applied" {
		t.Fatalf("second source row = %+v, want the untouched applied row", bySource)
	}
}
