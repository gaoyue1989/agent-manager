package service

import (
	"context"
	"testing"

	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"

	"agent-manager/backend/internal/store"
)

func TestStorageLayoutChanged(t *testing.T) {
	cases := []struct {
		name   string
		oldEnv map[string]string
		newEnv map[string]string
		want   bool
	}{
		{
			name:   "both local unchanged",
			oldEnv: map[string]string{"LOG_LEVEL": "info"},
			newEnv: map[string]string{"LOG_LEVEL": "debug"},
			want:   false,
		},
		{
			name:   "local to s3 skills",
			oldEnv: map[string]string{},
			newEnv: map[string]string{"SKILL_STORAGE_TYPE": "s3"},
			want:   true,
		},
		{
			name:   "s3 skills to local",
			oldEnv: map[string]string{"SKILL_STORAGE_TYPE": "s3"},
			newEnv: map[string]string{"SKILL_STORAGE_TYPE": "local"},
			want:   true,
		},
		{
			name:   "local to s3 files",
			oldEnv: map[string]string{},
			newEnv: map[string]string{"FILE_STORAGE_TYPE": "s3"},
			want:   true,
		},
		{
			name:   "s3 skills staging dir changed",
			oldEnv: map[string]string{"SKILL_STORAGE_TYPE": "s3", "SKILL_STAGING_DIR": "/a"},
			newEnv: map[string]string{"SKILL_STORAGE_TYPE": "s3", "SKILL_STAGING_DIR": "/b"},
			want:   true,
		},
		{
			name:   "s3 skills package version changed",
			oldEnv: map[string]string{"SKILL_STORAGE_TYPE": "s3", "OAF_PACKAGE_VERSION": "v1"},
			newEnv: map[string]string{"SKILL_STORAGE_TYPE": "s3", "OAF_PACKAGE_VERSION": "v2"},
			want:   true,
		},
		{
			name:   "s3 skills prefix changed",
			oldEnv: map[string]string{"SKILL_STORAGE_TYPE": "s3", "SKILL_STORAGE_S3_PREFIX": "skills/a"},
			newEnv: map[string]string{"SKILL_STORAGE_TYPE": "s3", "SKILL_STORAGE_S3_PREFIX": "skills/b"},
			want:   true,
		},
		{
			name:   "s3 files prefix changed",
			oldEnv: map[string]string{"FILE_STORAGE_TYPE": "s3", "FILE_STORAGE_S3_PREFIX": "oaf-files/a"},
			newEnv: map[string]string{"FILE_STORAGE_TYPE": "s3", "FILE_STORAGE_S3_PREFIX": "oaf-files/b"},
			want:   true,
		},
		{
			name:   "s3 skills unrelated env changed",
			oldEnv: map[string]string{"SKILL_STORAGE_TYPE": "s3", "OAF_PACKAGE_VERSION": "v1", "LOG_LEVEL": "info"},
			newEnv: map[string]string{"SKILL_STORAGE_TYPE": "s3", "OAF_PACKAGE_VERSION": "v1", "LOG_LEVEL": "debug"},
			want:   false,
		},
		{
			name:   "local ignores s3 derived keys",
			oldEnv: map[string]string{"OAF_PACKAGE_VERSION": "v1"},
			newEnv: map[string]string{"OAF_PACKAGE_VERSION": "v2"},
			want:   false,
		},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			if got := storageLayoutChanged(tc.oldEnv, tc.newEnv); got != tc.want {
				t.Fatalf("storageLayoutChanged=%v, want %v", got, tc.want)
			}
		})
	}
}

func TestUpdateEnvStorageLayoutUsesEnsureDeploymentWithoutDoubleRestart(t *testing.T) {
	core, fk, done := newTestCore(t)
	defer done()
	pkg := uploadTestPkg(t, core, "")
	svc := publishToRegisterFailed(t, core, fk, pkg.ID, "s3-toggle")

	depBefore, err := fk.CS().AppsV1().Deployments("test").Get(context.Background(), svc.K8sName, metav1.GetOptions{})
	if err != nil {
		t.Fatalf("get deployment before: %v", err)
	}
	for _, v := range depBefore.Spec.Template.Spec.Volumes {
		if v.Name == "skills-cache" {
			t.Fatalf("local deployment must not have skills-cache volume")
		}
	}

	_, err = core.UpdateEnv(svc.ID, map[string]string{
		"SKILL_STORAGE_TYPE":      "s3",
		"SKILL_STORAGE_S3_PREFIX": "skills/s3-toggle",
		"OAF_PACKAGE_VERSION":     "v1",
	}, nil)
	if err != nil {
		t.Fatalf("update env to s3: %v", err)
	}

	if got := len(fk.Restarts()); got != 0 {
		t.Fatalf("storage layout change must not call RestartDeployment on top of EnsureDeployment, got %d restarts", got)
	}

	depAfter, err := fk.CS().AppsV1().Deployments("test").Get(context.Background(), svc.K8sName, metav1.GetOptions{})
	if err != nil {
		t.Fatalf("get deployment after: %v", err)
	}
	hasSkillsVol := false
	for _, v := range depAfter.Spec.Template.Spec.Volumes {
		if v.Name == "skills-cache" && v.EmptyDir != nil {
			hasSkillsVol = true
		}
	}
	if !hasSkillsVol {
		t.Fatalf("s3 deployment must mount skills-cache emptyDir volume")
	}

	_ = fk.SetReady("test", svc.K8sName, 1)
	waitForStatus(t, core, svc.ID, store.StatusRegisterFailed)

	_, err = core.UpdateEnv(svc.ID, map[string]string{
		"SKILL_STORAGE_TYPE":      "s3",
		"SKILL_STORAGE_S3_PREFIX": "skills/s3-toggle",
		"OAF_PACKAGE_VERSION":     "v1",
		"LOG_LEVEL":               "debug",
	}, nil)
	if err != nil {
		t.Fatalf("update unrelated env: %v", err)
	}
	if got := len(fk.Restarts()); got != 1 {
		t.Fatalf("non-layout env update must call RestartDeployment once, got %d", got)
	}
}
