package service

import (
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
	targets, err := core.SkillSyncTargets(true)
	if err != nil {
		t.Fatalf("targets: %v", err)
	}
	if targets.SchemaVersion != 1 || targets.GeneratedAt == "" {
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

func TestSkillSyncTargetsExposesSkillNamespaceLiteral(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	seedSyncService(t, core, "oaf-demo", store.StatusRunning, "http://oaf-demo-svc.test.svc.cluster.local:8100", `{"SKILL_STORAGE_TYPE":"s3"}`)
	bindings := []store.ServiceSkillBinding{
		{ServiceK8sName: "oaf-demo", SkillNamespace: "", SkillName: "alpha", VersionPin: "1.0.0", Mode: "dry-run", Enabled: true},
		{ServiceK8sName: "oaf-demo", SkillNamespace: "team-a", SkillName: "beta", LabelPin: "stable", Mode: "apply", Enabled: true},
	}
	if err := core.DB.Create(&bindings).Error; err != nil {
		t.Fatal(err)
	}
	targets, err := core.SkillSyncTargets(false)
	if err != nil {
		t.Fatalf("targets: %v", err)
	}
	if len(targets.Targets) != 1 || len(targets.Targets[0].Skills) != 2 {
		t.Fatalf("targets = %+v, want one target with two skills", targets.Targets)
	}
	skills := targets.Targets[0].Skills
	if skills[0].Namespace != "" || skills[0].Name != "alpha" || skills[0].Version != "1.0.0" || skills[0].Mode != "dry-run" {
		t.Fatalf("skills[0] = %+v, want empty namespace literal and version pin", skills[0])
	}
	if skills[1].Namespace != "team-a" || skills[1].Label != "stable" || skills[1].Mode != "apply" {
		t.Fatalf("skills[1] = %+v, want team-a label pin", skills[1])
	}
}

func bindingInput(service, namespace, skill string) SkillSyncBindingInput {
	return SkillSyncBindingInput{
		ServiceK8sName: service,
		SkillNamespace: namespace,
		SkillName:      skill,
		VersionPin:     "1.0.0",
		Mode:           "apply",
	}
}

func TestSkillSyncPutBindingsRejectsInvalidInput(t *testing.T) {
	cases := []struct {
		name     string
		build    func() []SkillSyncBindingInput
		contains string
	}{
		{
			name: "both_pins_empty",
			build: func() []SkillSyncBindingInput {
				input := bindingInput("oaf-demo", "", "alpha")
				input.VersionPin = ""
				return []SkillSyncBindingInput{input}
			},
			contains: "versionPin",
		},
		{
			name: "both_pins_set",
			build: func() []SkillSyncBindingInput {
				input := bindingInput("oaf-demo", "", "alpha")
				input.LabelPin = "stable"
				return []SkillSyncBindingInput{input}
			},
			contains: "versionPin",
		},
		{
			name: "version_pin_not_semver",
			build: func() []SkillSyncBindingInput {
				input := bindingInput("oaf-demo", "", "alpha")
				input.VersionPin = "1.2"
				return []SkillSyncBindingInput{input}
			},
			contains: "versionPin",
		},
		{
			name: "mode_invalid",
			build: func() []SkillSyncBindingInput {
				input := bindingInput("oaf-demo", "", "alpha")
				input.Mode = "force"
				return []SkillSyncBindingInput{input}
			},
			contains: "mode",
		},
		{
			name: "unknown_service",
			build: func() []SkillSyncBindingInput {
				return []SkillSyncBindingInput{bindingInput("oaf-missing", "", "alpha")}
			},
			contains: "does not exist",
		},
		{
			name: "duplicate_binding",
			build: func() []SkillSyncBindingInput {
				return []SkillSyncBindingInput{
					bindingInput("oaf-demo", "team-a", "alpha"),
					bindingInput("oaf-demo", "team-a", "alpha"),
				}
			},
			contains: "duplicate",
		},
		{
			name: "skill_namespace_invalid",
			build: func() []SkillSyncBindingInput {
				return []SkillSyncBindingInput{bindingInput("oaf-demo", "team a", "alpha")}
			},
			contains: "skillNamespace",
		},
		{
			name: "skill_name_invalid",
			build: func() []SkillSyncBindingInput {
				return []SkillSyncBindingInput{bindingInput("oaf-demo", "", "Bad_Name")}
			},
			contains: "skill name",
		},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			core, _, cleanup := newTestCore(t)
			defer cleanup()
			seedSyncService(t, core, "oaf-demo", store.StatusRunning, "http://oaf-demo-svc.test.svc.cluster.local:8100", `{"SKILL_STORAGE_TYPE":"s3"}`)
			_, _, err := core.SkillSyncPutBindings(SkillSyncBindingsInput{Bindings: tc.build()})
			if !errors.Is(err, ErrInvalidForm) {
				t.Fatalf("want ErrInvalidForm, got %v", err)
			}
			if !strings.Contains(err.Error(), tc.contains) {
				t.Fatalf("error %q does not mention %q", err.Error(), tc.contains)
			}
			count := int64(0)
			if err := core.DB.Model(&store.ServiceSkillBinding{}).Count(&count).Error; err != nil {
				t.Fatal(err)
			}
			if count != 0 {
				t.Fatalf("invalid input must not persist rows, got %d", count)
			}
		})
	}
}

func TestSkillSyncPutBindingsAcceptsLabelPinAndEmptyNamespace(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	seedSyncService(t, core, "oaf-demo", store.StatusRunning, "http://oaf-demo-svc.test.svc.cluster.local:8100", `{"SKILL_STORAGE_TYPE":"s3"}`)
	input := bindingInput("oaf-demo", "", "alpha")
	input.VersionPin = ""
	input.LabelPin = "stable"
	input.Mode = ""
	count, targets, err := core.SkillSyncPutBindings(SkillSyncBindingsInput{Bindings: []SkillSyncBindingInput{input}})
	if err != nil {
		t.Fatalf("put bindings: %v", err)
	}
	if count != 1 {
		t.Fatalf("count = %d, want 1", count)
	}
	if len(targets.Targets) != 1 || len(targets.Targets[0].Skills) != 1 {
		t.Fatalf("targets = %+v, want one skill", targets.Targets)
	}
	if targets.Targets[0].Skills[0].Label != "stable" || targets.Targets[0].Skills[0].Mode != "dry-run" {
		t.Fatalf("skill ref = %+v, want label pin and dry-run default mode", targets.Targets[0].Skills[0])
	}
	stored := store.ServiceSkillBinding{}
	if err := core.DB.First(&stored).Error; err != nil {
		t.Fatal(err)
	}
	if !stored.Enabled || stored.SkillNamespace != "" || stored.Mode != "dry-run" {
		t.Fatalf("stored binding = %+v, want enabled with empty namespace and dry-run mode", stored)
	}
}

func TestSkillSyncPutBindingsReplacesWholeTable(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	seedSyncService(t, core, "oaf-demo", store.StatusRunning, "http://oaf-demo-svc.test.svc.cluster.local:8100", `{"SKILL_STORAGE_TYPE":"s3"}`)
	first := []SkillSyncBindingInput{bindingInput("oaf-demo", "", "alpha"), bindingInput("oaf-demo", "team-a", "beta")}
	if _, _, err := core.SkillSyncPutBindings(SkillSyncBindingsInput{Bindings: first}); err != nil {
		t.Fatalf("first put: %v", err)
	}
	second := []SkillSyncBindingInput{bindingInput("oaf-demo", "", "gamma")}
	count, targets, err := core.SkillSyncPutBindings(SkillSyncBindingsInput{Bindings: second})
	if err != nil {
		t.Fatalf("second put: %v", err)
	}
	if count != 1 {
		t.Fatalf("count = %d, want 1", count)
	}
	rows := []store.ServiceSkillBinding{}
	if err := core.DB.Find(&rows).Error; err != nil {
		t.Fatal(err)
	}
	if len(rows) != 1 || rows[0].SkillName != "gamma" {
		t.Fatalf("rows = %+v, want only gamma after replacement", rows)
	}
	if len(targets.Targets) != 1 || len(targets.Targets[0].Skills) != 1 || targets.Targets[0].Skills[0].Name != "gamma" {
		t.Fatalf("targets after replacement = %+v, want gamma only", targets.Targets)
	}
}

func TestSkillSyncPutBindingsDryRunDoesNotPersist(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	seedSyncService(t, core, "oaf-demo", store.StatusRunning, "http://oaf-demo-svc.test.svc.cluster.local:8100", `{"SKILL_STORAGE_TYPE":"s3"}`)
	existing := store.ServiceSkillBinding{ServiceK8sName: "oaf-demo", SkillNamespace: "", SkillName: "keep", VersionPin: "9.9.9", Mode: "apply", Enabled: true}
	if err := core.DB.Create(&existing).Error; err != nil {
		t.Fatal(err)
	}
	count, _, err := core.SkillSyncPutBindings(SkillSyncBindingsInput{
		Bindings: []SkillSyncBindingInput{bindingInput("oaf-demo", "", "alpha")},
		DryRun:   true,
	})
	if err != nil {
		t.Fatalf("dry run: %v", err)
	}
	if count != 1 {
		t.Fatalf("dry run count = %d, want 1", count)
	}
	rows := []store.ServiceSkillBinding{}
	if err := core.DB.Find(&rows).Error; err != nil {
		t.Fatal(err)
	}
	if len(rows) != 1 || rows[0].SkillName != "keep" {
		t.Fatalf("dry run must not touch table, got %+v", rows)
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
