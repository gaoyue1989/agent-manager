package service

import (
	"context"
	"fmt"
	"strings"
	"testing"

	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"

	"agent-manager/backend/internal/store"
)

func TestIssue943_S3CredentialsRoutedToSecret(t *testing.T) {
	plain, secret := splitUserEnv(map[string]string{
		"SKILL_STORAGE_TYPE":          "s3",
		"SKILL_STORAGE_S3_ACCESS_KEY": "ak-skill",
		"SKILL_STORAGE_S3_SECRET_KEY": "sk-skill",
		"FILE_STORAGE_S3_ACCESS_KEY":  "ak-file",
		"FILE_STORAGE_S3_SECRET_KEY":  "sk-file",
	}, nil)
	if plain["SKILL_STORAGE_TYPE"] != "s3" {
		t.Fatalf("expected SKILL_STORAGE_TYPE in plain, got %v", plain)
	}
	for _, k := range []string{
		"SKILL_STORAGE_S3_ACCESS_KEY", "SKILL_STORAGE_S3_SECRET_KEY",
		"FILE_STORAGE_S3_ACCESS_KEY", "FILE_STORAGE_S3_SECRET_KEY",
	} {
		if _, ok := plain[k]; ok {
			t.Errorf("%s leaked to plain env", k)
		}
		if secret[k] == "" {
			t.Errorf("%s missing from secret env", k)
		}
	}
}

func TestIssue957_UpdateEnvS3DerivedKeySetsRestartedAtAnnotation(t *testing.T) {
	core, fk, done := newTestCore(t)
	defer done()
	pkg := uploadTestPkg(t, core, "")
	svc := publishToRegisterFailed(t, core, fk, pkg.ID, "s3-restarted")

	_, err := core.UpdateEnv(svc.ID, map[string]string{
		"SKILL_STORAGE_TYPE":      "s3",
		"OAF_PACKAGE_VERSION":     "v1",
		"SKILL_STORAGE_S3_PREFIX": "skills/v1",
		"LLM_MODEL_ID":            "m1",
	}, nil)
	if err != nil {
		t.Fatalf("first UpdateEnv: %v", err)
	}
	_ = fk.SetReady("test", svc.K8sName, 1)
	waitForStatus(t, core, svc.ID, store.StatusRegisterFailed)

	_, err = core.UpdateEnv(svc.ID, map[string]string{
		"SKILL_STORAGE_TYPE":      "s3",
		"OAF_PACKAGE_VERSION":     "v2",
		"SKILL_STORAGE_S3_PREFIX": "skills/v2",
		"LLM_MODEL_ID":            "m2",
	}, nil)
	if err != nil {
		t.Fatalf("second UpdateEnv: %v", err)
	}
	after, err := fk.CS().AppsV1().Deployments("test").Get(context.Background(), svc.K8sName, metav1.GetOptions{})
	if err != nil {
		t.Fatalf("get deployment after: %v", err)
	}
	if after.Spec.Template.Annotations["kubectl.kubernetes.io/restartedAt"] == "" {
		t.Fatalf("expected kubectl.kubernetes.io/restartedAt annotation after UpdateEnv changing S3 derived keys")
	}
}

func TestIssue948_RepublishCountsOpenVikingAutoInjectedKey(t *testing.T) {
	core, fk, done := newTestCore(t)
	defer done()
	pkg := uploadTestPkg(t, core, "")
	svc := publishToRegisterFailed(t, core, fk, pkg.ID, "vk-limit")
	core.Viking = NewVikingAdmin(true, "http://127.0.0.1:1", "root-key")

	env64 := map[string]string{}
	for i := 0; i < MaxEnvKeys; i++ {
		env64[fmt.Sprintf("USER_KEY_%02d", i)] = "val"
	}
	if _, err := core.Republish(svc.ID, RepublishOptions{Env: env64}); err == nil || !strings.Contains(err.Error(), "too many env keys") {
		t.Fatalf("expected Republish with 64 user keys + OpenViking auto-key to fail MaxEnvKeys check, got err=%v", err)
	}
}

func TestIssue961_ExportValuesIncludesCustomSkillStagingDir(t *testing.T) {
	in := &exportRenderInput{
		OrderNo:   "EXP-961",
		Svc:       &store.ServiceEntity{K8sName: "oaf-ws1-demo", Image: "img:1"},
		Workspace: &store.Workspace{Slug: "ws1", Name: "WS1"},
		Pkg:       &store.OafPackage{Name: "pkg1", Version: "1.0.0"},
		Mark:      &store.ExportPackageMarkEntity{Marker: "v1", Checksum: "abc123"},
		Req:       &ExportOrderRequest{Replicas: 1, BaseImage: "img:1"},
		Merged: map[string]string{
			"SKILL_STORAGE_TYPE":          "s3",
			"SKILL_STAGING_DIR":           "/oaf-package/skills",
			"SKILL_STORAGE_S3_ACCESS_KEY": "ak-1",
			"SKILL_STORAGE_S3_SECRET_KEY": "sk-1",
		},
		OafImageRef:  "reg/pkg:v1",
		ChartVersion: "0.2.0",
	}
	out, err := renderExportValues(in)
	if err != nil {
		t.Fatalf("renderExportValues: %v", err)
	}
	if !strings.Contains(out, "stagingDir: /oaf-package/skills") {
		t.Fatalf("expected skillsStorage.stagingDir in exported values.yaml, got:\n%s", out)
	}
	if !strings.Contains(out, "secretEnv:") || !strings.Contains(out, "SKILL_STORAGE_S3_SECRET_KEY:") {
		t.Fatalf("expected SKILL_STORAGE_S3_SECRET_KEY under secretEnv, got:\n%s", out)
	}
}
