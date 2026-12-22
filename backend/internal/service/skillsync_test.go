package service

import (
	"encoding/json"
	"errors"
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
	first := cursorInput("public", "alpha", "oaf-demo")
	count, err := core.SkillSyncUpsertCursors([]SkillSyncCursorInput{first})
	if err != nil || count != 1 {
		t.Fatalf("first upsert count=%d err=%v", count, err)
	}
	before := store.NacosSkillCursor{}
	if err := core.DB.Where("namespace = ? AND skill_name = ? AND target_service = ?", "public", "alpha", "oaf-demo").First(&before).Error; err != nil {
		t.Fatal(err)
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
	rows := make([]SkillSyncCursorInput, 0, 201)
	for i := 0; i < 201; i++ {
		rows = append(rows, cursorInput("public", "alpha", "oaf-demo"))
	}
	if _, err := core.SkillSyncUpsertCursors(rows); !errors.Is(err, ErrInvalidForm) {
		t.Fatalf("want ErrInvalidForm for 201 rows, got %v", err)
	}
}

func TestSkillSyncUpsertCursorsTruncatesLongLastError(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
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
