package service

import (
	"errors"
	"testing"

	"gopkg.in/yaml.v3"

	"agent-manager/backend/internal/store"
)

func TestExportValuesSlashS3PrefixFallsBackToDerived(t *testing.T) {
	in := &exportRenderInput{
		OrderNo:      "EXP-20261214-0001",
		Svc:          &store.ServiceEntity{K8sName: "oaf-demo", DisplayName: "demo"},
		Workspace:    &store.Workspace{Slug: "ws1"},
		Pkg:          &store.OafPackage{Slug: "acme/demo", Version: "1.0.0"},
		Mark:         &store.ExportPackageMarkEntity{Marker: "1.0.0-e1", Checksum: "abc123", PackageVersion: "1.0.0"},
		Merged:       map[string]string{
			"SKILL_STORAGE_TYPE":      "s3",
			"SKILL_STORAGE_S3_PREFIX": "/",
			"FILE_STORAGE_TYPE":       "s3",
			"FILE_STORAGE_S3_PREFIX":  " /// ",
		},
		Req:          &ExportOrderRequest{Replicas: 1, BaseImage: "img:1"},
		ChartVersion: defaultExportChartVersion,
	}
	raw, err := renderExportValues(in)
	if err != nil {
		t.Fatalf("renderExportValues failed: %v", err)
	}
	var doc map[string]any
	if err := yaml.Unmarshal([]byte(raw), &doc); err != nil {
		t.Fatalf("unmarshal values.yaml failed: %v", err)
	}
	envMap, _ := doc["env"].(map[string]any)
	if envMap["SKILL_STORAGE_S3_PREFIX"] != "oaf-skills/ws1/demo" {
		t.Fatalf("expected derived SKILL_STORAGE_S3_PREFIX, got %v", envMap["SKILL_STORAGE_S3_PREFIX"])
	}
	if envMap["FILE_STORAGE_S3_PREFIX"] != "oaf-files/ws1/demo" {
		t.Fatalf("expected derived FILE_STORAGE_S3_PREFIX, got %v", envMap["FILE_STORAGE_S3_PREFIX"])
	}
}

func TestUpdateSkillDraftAndVersionContentIdempotentOnSameContent(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	content := "---\nname: idemp-skill\ndescription: desc\n---\n# body\n"
	sk, err := core.CreateSkillFromMarkdown(7, 1, "idemp-skill", "idemp-skill", "desc", nil, content, false)
	if err != nil {
		t.Fatal(err)
	}
	if err := core.UpdateSkillDraft(7, sk.ID, content); err != nil {
		t.Fatalf("UpdateSkillDraft with identical content failed: %v", err)
	}
	var draft store.SkillVersion
	if err := core.DB.Where("skill_id = ? AND status = ?", sk.ID, SkillVerDraft).First(&draft).Error; err != nil {
		t.Fatal(err)
	}
	if _, err := core.UpdateSkillVersionContent(7, sk.ID, draft.ID, content, nil); err != nil {
		t.Fatalf("UpdateSkillVersionContent with identical content failed: %v", err)
	}
}

func TestUpdatePlatformConfigValidatesSkillsyncKeys(t *testing.T) {
	core, _, _ := newTestCore(t)
	if _, err := core.UpdatePlatformConfig(map[string]string{"SKILLSYNC_MODE": "bogus"}); !errors.Is(err, ErrInvalidForm) {
		t.Fatalf("expected ErrInvalidForm for invalid SKILLSYNC_MODE, got %v", err)
	}
	if _, err := core.UpdatePlatformConfig(map[string]string{"SKILLSYNC_HOST_ROOT": "relative/path"}); !errors.Is(err, ErrInvalidForm) {
		t.Fatalf("expected ErrInvalidForm for relative SKILLSYNC_HOST_ROOT, got %v", err)
	}
	if _, err := core.UpdatePlatformConfig(map[string]string{"SKILLSYNC_HOST_ROOT": "/etc"}); !errors.Is(err, ErrInvalidForm) {
		t.Fatalf("expected ErrInvalidForm for system SKILLSYNC_HOST_ROOT, got %v", err)
	}
	if _, err := core.UpdatePlatformConfig(map[string]string{
		"SKILLSYNC_MODE":      "hostpath",
		"SKILLSYNC_HOST_ROOT": "/var/lib/agent-skills",
	}); err != nil {
		t.Fatalf("expected valid skillsync platform config to succeed, got %v", err)
	}
}
