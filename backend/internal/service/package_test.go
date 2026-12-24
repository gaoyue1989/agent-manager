package service

import (
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

// 被服务引用的包禁止删除（REST DELETE /packages/:id 依赖 ErrPackageInUse → 400）。
func TestPackageDeleteInUse(t *testing.T) {
	core, fk, done := newTestCore(t)
	defer done()
	pkg := uploadTestPkg(t, core, "")
	svc := publishToRegisterFailed(t, core, fk, pkg.ID, "")

	if err := core.Packages.Delete(pkg.ID); !errors.Is(err, ErrPackageInUse) {
		t.Fatalf("expect ErrPackageInUse, got %v", err)
	}
	// 引用释放后可删除（目录已随最后一个服务清理，RemoveAll 幂等）
	if err := core.Delete(svc.ID); err != nil {
		t.Fatal(err)
	}
	if err := core.Packages.Delete(pkg.ID); err != nil {
		t.Fatalf("delete after last ref released: %v", err)
	}
	if _, err := core.Packages.Get(pkg.ID); err == nil {
		t.Fatal("package row should be gone")
	}
}

func TestPackageListKeywordFilter(t *testing.T) {
	core, _, done := newTestCore(t)
	defer done()
	uploadTestPkg(t, core, "")
	uploadTestPkg(t, core, "2")

	all, err := core.Packages.List("", "")
	if err != nil || len(all) != 2 {
		t.Fatalf("list all: %v n=%d", err, len(all))
	}
	// slug 后缀 2 的包 slug=acme/demo2，按关键字过滤应命中 1 条
	hit, err := core.Packages.List("demo2", "")
	if err != nil || len(hit) != 1 {
		t.Fatalf("filter acme2: %v n=%d", err, len(hit))
	}
	miss, err := core.Packages.List("no-such-keyword", "")
	if err != nil || len(miss) != 0 {
		t.Fatalf("filter miss: %v n=%d", err, len(miss))
	}
}

// 上传时 AGENTS.md frontmatter 嵌套 model.name 不得覆盖顶层 name
// （与 agent-framework 侧 33f1aa1 修复保持语义一致）。
func TestPackageUploadNestedModelNameParity(t *testing.T) {
	core, _, done := newTestCore(t)
	defer done()
	md := strings.Replace(testAgentsMD,
		"version: 1.0.0",
		"version: 1.0.0\nmodel:\n  provider: openai\n  name: gpt-x", 1)
	rec, err := core.Packages.Upload("demo.zip", bytesReader(buildTestZip(map[string]string{"AGENTS.md": md})))
	if err != nil {
		t.Fatalf("upload: %v", err)
	}
	if rec.Name != "Demo" {
		t.Fatalf("nested model.name must not override top-level name, got %q", rec.Name)
	}
}

// TestUploadSkillDirWarnings issue #163：上传包内异常 skills/ 目录写入 warnings
// （不阻断上传）；合法技能无告警。
func TestUploadSkillDirWarnings(t *testing.T) {
	core, _, done := newTestCore(t)
	defer done()
	rec, err := core.Packages.Upload("edge.zip", bytesReader(buildTestZip(map[string]string{
		"AGENTS.md":                      testAgentsMD,
		"skills/webapp-testing/SKILL.md": "---\nname: webapp-testing\ndescription: toolkit\n---\nbody",
		"skills/broken/README.md":        "no SKILL.md",
		"skills/nofm/SKILL.md":           "body only",
	})))
	if err != nil {
		t.Fatalf("upload: %v", err)
	}
	var warnings []string
	if err := json.Unmarshal([]byte(rec.WarningsJSON), &warnings); err != nil {
		t.Fatalf("warnings json: %v (%s)", err, rec.WarningsJSON)
	}
	joined := strings.Join(warnings, "\n")
	for _, want := range []string{`skill "broken"`, `skill "nofm"`} {
		if !strings.Contains(joined, want) {
			t.Fatalf("warnings missing %q: %s", want, joined)
		}
	}
	if strings.Contains(joined, "webapp-testing") {
		t.Fatalf("valid skill must not warn: %s", joined)
	}
}

// 新建包统一预建空 skills/ 目录（上传链路）：S3 技能模式下业务 Pod 的 /config 按
// subPath 只读挂载包目录，同时把 emptyDir 挂到 /config/skills，挂载点目录必须预先
// 存在于只读包目录中（否则 runc mkdir 失败：read-only file system）。
func TestUploadPrecreatesSkillsDir(t *testing.T) {
	core, _, done := newTestCore(t)
	defer done()
	pkg := uploadTestPkg(t, core, "")
	info, err := os.Stat(filepath.Join(core.FS.PackageDir(pkg.DirPath), "skills"))
	if err != nil || !info.IsDir() {
		t.Fatalf("uploaded package should precreate skills dir: info=%v err=%v", info, err)
	}
	tree, err := core.Packages.Tree(pkg)
	if err != nil {
		t.Fatal(err)
	}
	found := false
	for _, e := range tree {
		if e.IsDir && e.Name == "skills" {
			found = true
		}
	}
	if !found {
		t.Fatalf("package tree should expose skills dir: %+v", tree)
	}
}
