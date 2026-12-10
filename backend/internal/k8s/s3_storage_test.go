package k8s

import (
	"testing"

	corev1 "k8s.io/api/core/v1"
)

func TestDeploymentS3SkillsAndFilesMounts(t *testing.T) {
	p := testParams()
	p.Env = map[string]string{
		"SKILL_STORAGE_TYPE": "s3",
		"FILE_STORAGE_TYPE":  "s3",
	}

	d := Deployment(p)
	cs := d.Spec.Template.Spec.Containers[0]

	mounts := map[string]corev1.VolumeMount{}
	for _, vm := range cs.VolumeMounts {
		mounts[vm.MountPath] = vm
	}

	if vm, ok := mounts[SkillsCacheMountPath]; !ok || vm.ReadOnly || vm.SubPath != "" || vm.Name != SkillsCacheVolumeName {
		t.Fatalf("unexpected /config/skills mount: %+v", vm)
	}
	if vm, ok := mounts[OafPackageMountPath]; !ok || !vm.ReadOnly || vm.SubPath != p.SubPath {
		t.Fatalf("unexpected /oaf-package mount: %+v", vm)
	}
	if vm, ok := mounts[FilesMountPath]; !ok || vm.ReadOnly || vm.SubPath != "" || vm.Name != FilesEmptyDirVolumeName {
		t.Fatalf("unexpected /data/files mount under S3 files mode: %+v", vm)
	}

	envs := map[string]string{}
	for _, e := range cs.Env {
		envs[e.Name] = e.Value
	}
	if envs["SKILL_STAGING_DIR"] != "/oaf-package/skills" {
		t.Fatalf("expected default SKILL_STAGING_DIR, got %q", envs["SKILL_STAGING_DIR"])
	}
	if envs["OAF_PACKAGE_VERSION"] != p.SubPath {
		t.Fatalf("expected default OAF_PACKAGE_VERSION=%q, got %q", p.SubPath, envs["OAF_PACKAGE_VERSION"])
	}
	if envs["SKILL_STORAGE_S3_PREFIX"] != "oaf-skills/"+p.K8sName {
		t.Fatalf("expected default SKILL_STORAGE_S3_PREFIX, got %q", envs["SKILL_STORAGE_S3_PREFIX"])
	}
	if envs["FILE_STORAGE_S3_PREFIX"] != "oaf-files/"+p.K8sName {
		t.Fatalf("expected default FILE_STORAGE_S3_PREFIX, got %q", envs["FILE_STORAGE_S3_PREFIX"])
	}

	b, err := NewDeploymentBuilder("")
	if err != nil {
		t.Fatalf("NewDeploymentBuilder: %v", err)
	}
	if _, err := b.Build(p); err != nil {
		t.Fatalf("Build with S3 skills+files must pass validation: %v", err)
	}
}

func TestDeploymentS3PrefixExplicitSlashDerived(t *testing.T) {
	p := testParams()
	p.Env = map[string]string{
		"SKILL_STORAGE_TYPE": "s3", "FILE_STORAGE_TYPE": "s3",
		"SKILL_STORAGE_S3_PREFIX": "/", "FILE_STORAGE_S3_PREFIX": "/",
	}
	d := Deployment(p)
	cs := d.Spec.Template.Spec.Containers[0]
	envs := map[string]string{}
	for _, e := range cs.Env {
		envs[e.Name] = e.Value
	}
	if envs["SKILL_STORAGE_S3_PREFIX"] != "oaf-skills/"+p.K8sName {
		t.Fatalf("slash-only SKILL prefix must derive per-service default, got %q", envs["SKILL_STORAGE_S3_PREFIX"])
	}
	if envs["FILE_STORAGE_S3_PREFIX"] != "oaf-files/"+p.K8sName {
		t.Fatalf("slash-only FILE prefix must derive per-service default, got %q", envs["FILE_STORAGE_S3_PREFIX"])
	}
}

func TestDeploymentS3PrefixExplicitValuePassthrough(t *testing.T) {
	p := testParams()
	p.Env = map[string]string{
		"SKILL_STORAGE_TYPE": "s3", "FILE_STORAGE_TYPE": "s3",
		"SKILL_STORAGE_S3_PREFIX": "skills/custom", "FILE_STORAGE_S3_PREFIX": "files/custom",
	}
	d := Deployment(p)
	for _, e := range d.Spec.Template.Spec.Containers[0].Env {
		if e.Name == "SKILL_STORAGE_S3_PREFIX" || e.Name == "FILE_STORAGE_S3_PREFIX" {
			t.Fatalf("explicit prefix must not be overridden by inline derived env: %s=%q", e.Name, e.Value)
		}
	}
	cm := EnvConfigMap(p)
	if cm.Data["SKILL_STORAGE_S3_PREFIX"] != "skills/custom" || cm.Data["FILE_STORAGE_S3_PREFIX"] != "files/custom" {
		t.Fatalf("explicit prefix must pass through verbatim in env ConfigMap, got SKILL=%q FILE=%q",
			cm.Data["SKILL_STORAGE_S3_PREFIX"], cm.Data["FILE_STORAGE_S3_PREFIX"])
	}
}

func TestDeploymentDefaultLocalModeUnchanged(t *testing.T) {
	p := testParams()
	d := Deployment(p)
	cs := d.Spec.Template.Spec.Containers[0]
	for _, vm := range cs.VolumeMounts {
		if vm.MountPath == SkillsCacheMountPath || vm.MountPath == OafPackageMountPath {
			t.Fatalf("local mode must not mount %s", vm.MountPath)
		}
		if vm.MountPath == FilesMountPath && (vm.SubPath != FilesSubPath || vm.Name != FilesVolumeName) {
			t.Fatalf("local mode /data/files mount altered: %+v", vm)
		}
	}
}
