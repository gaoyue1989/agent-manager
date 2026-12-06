// Skill 中心单测（2026-10-19）：Markdown/zip 创建、版本管理（不可变/发布/下线/重新上线）、
// 启停/删除引用校验、市场安装（内置源）与幂等、Agent 使用情况聚合（最后生成包解析）。
package service

import (
	"archive/zip"
	"bytes"
	"encoding/json"
	"errors"
	"fmt"
	"strings"
	"testing"

	"agent-manager/backend/internal/store"
)

// createSkillFixture 直接落一份技能资产 + 已发布版本（不走创建 API，专注被测路径）。
func createSkillFixture(t *testing.T, c *Core, wsID uint, name string) *store.Skill {
	t.Helper()
	s := store.Skill{WorkspaceID: wsID, Name: name, DisplayName: name, Description: "desc " + name,
		TagsJSON: `["tag1"]`, Source: "zip", Enabled: true, Status: "active"}
	ver := store.SkillVersion{Version: "1.0.0", Status: SkillVerPublished, Changelog: "fixture"}
	if err := c.DB.Create(&s).Error; err != nil {
		t.Fatal(err)
	}
	ver.SkillID = s.ID
	if err := c.DB.Create(&ver).Error; err != nil {
		t.Fatal(err)
	}
	if err := c.DB.Model(&s).Update("latest_version_id", ver.ID).Error; err != nil {
		t.Fatal(err)
	}
	return &s
}

func TestCreateSkillFromMarkdown(t *testing.T) {
	c, _, cleanup := newTestCore(t)
	defer cleanup()
	s, err := c.CreateSkillFromMarkdown(7, 1, "release-checklist", "发布清单", "发布前检查", []string{"发布", " 发布 "}, "---\nname: release-checklist\ndescription: x\n---\nbody", true)
	if err != nil {
		t.Fatal(err)
	}
	if s.Source != "markdown" || s.Status != "active" || !s.Enabled {
		t.Fatalf("unexpected skill: %+v", s)
	}
	if s.TagsJSON != `["发布"]` { // 去重去空白
		t.Fatalf("tags normalized wrong: %s", s.TagsJSON)
	}
	var ver store.SkillVersion
	if err := c.DB.First(&ver, s.LatestVersionID).Error; err != nil {
		t.Fatal(err)
	}
	if ver.Status != SkillVerPublished || ver.Version != "1.0.0" {
		t.Fatalf("expected published 1.0.0, got %s %s", ver.Status, ver.Version)
	}
	// 重名冲突
	if _, err := c.CreateSkillFromMarkdown(7, 1, "release-checklist", "", "d", nil, "x", false); err == nil || !strings.Contains(err.Error(), "already exists") {
		t.Fatalf("expected conflict, got %v", err)
	}
	// 非法名
	if _, err := c.CreateSkillFromMarkdown(7, 1, "Bad_Name", "", "d", nil, "x", false); err == nil {
		t.Fatal("expected invalid name rejected")
	}
	// 空 markdown
	if _, err := c.CreateSkillFromMarkdown(7, 1, "empty-ok", "", "d", nil, "  ", false); err == nil {
		t.Fatal("expected empty content rejected")
	}
}

func TestCreateSkillFromZip(t *testing.T) {
	c, _, cleanup := newTestCore(t)
	defer cleanup()
	zipBytes, _ := buildZipBytes(map[string][]byte{
		"skills/webapp-testing/SKILL.md":     []byte("---\nname: webapp-testing\ndescription: toolkit for web apps\n---\nbody"),
		"skills/webapp-testing/scripts/a.sh": []byte("#!/bin/sh\necho hi"),
	})
	s, warnings, err := c.CreateSkillFromZip(7, 1, "w.zip", bytes.NewReader(zipBytes), "", "", "", nil, true)
	if err != nil {
		t.Fatal(err)
	}
	if s.Name != "webapp-testing" || s.Source != "zip" {
		t.Fatalf("unexpected: %+v", s)
	}
	// 描述从 SKILL.md frontmatter 回填
	if s.Description != "toolkit for web apps" {
		t.Fatalf("desc not backfilled: %q", s.Description)
	}
	if len(warnings) != 0 {
		t.Fatalf("expected no warnings, got %v", warnings)
	}
	// PVC 解包落位
	if _, err := c.FS.ReadFile(fmt.Sprintf("skills/%d/1.0.0", s.ID), "skills/webapp-testing/SKILL.md"); err != nil {
		t.Fatalf("zip not extracted to PVC: %v", err)
	}
	// 文件清单
	var ver store.SkillVersion
	c.DB.First(&ver, s.LatestVersionID)
	if !strings.Contains(ver.FilesJSON, "scripts/a.sh") {
		t.Fatalf("files json missing script: %s", ver.FilesJSON)
	}
	// 无 skills/ 目录 → 400
	bad, _ := buildZipBytes(map[string][]byte{"AGENTS.md": []byte("x")})
	if _, _, err := c.CreateSkillFromZip(7, 1, "b.zip", bytes.NewReader(bad), "", "", "", nil, false); err == nil {
		t.Fatal("expected zip without skills/ rejected")
	}
	// 无 SKILL.md → 400 拒绝（#626）
	noMdSkill, _ := buildZipBytes(map[string][]byte{
		"skills/broken/README.md": []byte("no SKILL.md"),
	})
	if _, _, err := c.CreateSkillFromZip(7, 1, "b2.zip", bytes.NewReader(noMdSkill), "", "", "desc", nil, false); err == nil {
		t.Fatal("expected zip without SKILL.md rejected")
	}
	// 不合规 SKILL.md（有文件但缺 frontmatter）→ warnings 不阻断
	badMdSkill, _ := buildZipBytes(map[string][]byte{
		"skills/broken/SKILL.md": []byte("# no frontmatter"),
	})
	_, warnings, err = c.CreateSkillFromZip(7, 1, "b3.zip", bytes.NewReader(badMdSkill), "", "", "desc", nil, false)
	if err != nil {
		t.Fatal(err)
	}
	if len(warnings) == 0 {
		t.Fatalf("expected compliance warning for non-compliant SKILL.md")
	}
}

func TestSkillVersionLifecycle(t *testing.T) {
	c, _, cleanup := newTestCore(t)
	defer cleanup()
	s := createSkillFixture(t, c, 7, "lifecycle")
	// 创建新版本（默认 patch+1）
	v2, err := c.CreateSkillVersion(7, s.ID, s.LatestVersionID, "", "second")
	if err != nil {
		t.Fatal(err)
	}
	if v2.Version != "1.0.1" || v2.Status != SkillVerDraft {
		t.Fatalf("unexpected v2: %+v", v2)
	}
	// 手填非法版本
	if _, err := c.CreateSkillVersion(7, s.ID, v2.ID, "not-sem", ""); err == nil {
		t.Fatal("expected invalid version rejected")
	}
	// 撞版本
	if _, err := c.CreateSkillVersion(7, s.ID, v2.ID, "1.0.0", ""); err == nil || !strings.Contains(err.Error(), "already exists") {
		t.Fatalf("expected version conflict, got %v", err)
	}
	// 发布 → published
	pub, err := c.PublishSkillVersion(7, s.ID, v2.ID)
	if err != nil {
		t.Fatal(err)
	}
	if pub.Status != SkillVerPublished {
		t.Fatalf("not published: %s", pub.Status)
	}
	// 正式版本不可再发布/下线外动作
	if _, err := c.PublishSkillVersion(7, s.ID, v2.ID); err == nil {
		t.Fatal("expected re-publish rejected")
	}
	// 发布记录审计
	var relCnt int64
	c.DB.Model(&store.SkillRelease{}).Where("skill_id = ? AND version_id = ? AND action = ?", s.ID, v2.ID, "publish").Count(&relCnt)
	if relCnt != 1 {
		t.Fatalf("expected 1 release record, got %d", relCnt)
	}
	// 下线 → 重新上线
	if _, err := c.OfflineSkillVersion(7, s.ID, v2.ID); err != nil {
		t.Fatal(err)
	}
	if _, err := c.RelineSkillVersion(7, s.ID, v2.ID); err != nil {
		t.Fatal(err)
	}
	// 跨空间隔离
	if _, err := c.PublishSkillVersion(99, s.ID, v2.ID); err == nil {
		t.Fatal("expected cross-workspace rejected")
	}
}

func TestSkillEnableDelete(t *testing.T) {
	c, _, cleanup := newTestCore(t)
	defer cleanup()
	s := createSkillFixture(t, c, 7, "deletable")
	// 无引用 → 删除成功
	if err := c.DeleteSkill(7, s.ID); err != nil {
		t.Fatal(err)
	}
	var cnt int64
	c.DB.Model(&store.Skill{}).Where("id = ?", s.ID).Count(&cnt)
	if cnt != 0 {
		t.Fatal("skill not deleted")
	}
	// 有引用（Agent 运行包 frontmatter 声明命中技能名）→ 409
	s2 := createSkillFixture(t, c, 7, "referenced")
	md := strings.Replace(testAgentsMD, "agentKey: demo", "agentKey: ref-demo", 1)
	md = strings.Replace(md, "description: Demo agent", "description: ref demo", 1)
	// 注入 skills 声明
	md = strings.Replace(md, "---\nname: Demo", "---\nname: Demo\nskills:\n  - name: referenced\n    source: local\n    version: 1.0.0", 1)
	if _, err := c.Packages.RegisterGeneratedFrom(7, nil, map[string][]byte{"AGENTS.md": []byte(md)}, ""); err != nil {
		t.Skipf("package registration failed (fixture env): %v", err)
	}
	var pkg store.OafPackage
	c.DB.Order("id DESC").First(&pkg)
	if err := c.DB.Create(&store.ServiceEntity{K8sName: "ref-demo-svc", DisplayName: "引用方", PackageID: pkg.ID,
		WorkspaceID: 7, Status: store.StatusRunning, Replicas: 1, ShortName: "ref-demo"}).Error; err != nil {
		t.Fatal(err)
	}
	err := c.DeleteSkill(7, s2.ID)
	if err == nil || !strings.Contains(err.Error(), "referenced by agents") {
		t.Fatalf("expected referenced rejection, got %v", err)
	}
	// 停用
	disabled, err := c.SetSkillEnabled(7, s2.ID, false)
	if err != nil {
		t.Fatal(err)
	}
	if disabled.Status != "disabled" || disabled.Enabled {
		t.Fatalf("unexpected: %+v", disabled)
	}
}

func TestSkillMarketInstall(t *testing.T) {
	c, _, cleanup := newTestCore(t)
	defer cleanup()
	// 种子市场源 + 条目（bundle zip 落 PVC）
	if err := c.DB.Create(&store.SkillMarketSource{Key: "builtin", Name: "平台精选", Type: "builtin", Enabled: true}).Error; err != nil {
		t.Fatal(err)
	}
	bundle, _ := buildZipBytes(map[string][]byte{
		"skills/code-review/SKILL.md": []byte("---\nname: code-review\ndescription: review rules\n---\nbody"),
	})
	if _, _, err := c.FS.WriteZipTo("market/builtin/code-review.zip", bundle); err != nil {
		t.Fatal(err)
	}
	if err := c.DB.Create(&store.SkillMarketItem{SourceID: 1, Key: "code-review", DisplayName: "代码评审",
		Description: "review rules", BundleDir: "market/builtin/code-review.zip", Enabled: true, Downloads: 5}).Error; err != nil {
		t.Fatal(err)
	}
	s, err := c.InstallMarketSkill(7, 1, "builtin", "code-review")
	if err != nil {
		t.Fatal(err)
	}
	if s.Source != "market" || s.SourceName != "平台精选" || s.Name != "code-review" {
		t.Fatalf("unexpected: %+v", s)
	}
	var ver store.SkillVersion
	c.DB.First(&ver, s.LatestVersionID)
	if ver.Status != SkillVerPublished {
		t.Fatalf("installed skill not published: %s", ver.Status)
	}
	// 下载计数 +1
	var item store.SkillMarketItem
	c.DB.First(&item, 1)
	if item.Downloads != 6 {
		t.Fatalf("downloads not incremented: %d", item.Downloads)
	}
	// 重复安装 → 409 语义
	if _, err := c.InstallMarketSkill(7, 1, "builtin", "code-review"); err == nil || !strings.Contains(err.Error(), "already installed") {
		t.Fatalf("expected conflict, got %v", err)
	}
	// registry 源不可用
	if err := c.DB.Create(&store.SkillMarketSource{Key: "team", Name: "团队市场", Type: "registry", Enabled: true}).Error; err != nil {
		t.Fatal(err)
	}
	if _, err := c.InstallMarketSkill(7, 1, "team", "x"); err == nil {
		t.Fatal("expected registry source rejected")
	}
	// 广场条目含已安装标记
	items, err := c.ListMarketItems(7, "builtin", "")
	if err != nil {
		t.Fatal(err)
	}
	if len(items) != 1 || items[0].InstalledSkillID != s.ID || items[0].InstalledVersion == "" {
		t.Fatalf("installed marker missing: %+v", items)
	}
}

func TestConsoleSkillUsages(t *testing.T) {
	c, _, cleanup := newTestCore(t)
	defer cleanup()
	// 技能资产（空间 7）：最新发布 1.2.0
	s := store.Skill{WorkspaceID: 7, Name: "ticket-escalation", Description: "d", Source: "market", Enabled: true, Status: "active"}
	c.DB.Create(&s)
	v := store.SkillVersion{SkillID: s.ID, Version: "1.2.0", Status: SkillVerPublished}
	c.DB.Create(&v)
	c.DB.Model(&s).Update("latest_version_id", v.ID)
	// 生成包含 skills 声明 + 未声明目录技能
	md := strings.Replace(testAgentsMD, "agentKey: demo", "agentKey: usage-demo", 1)
	md = strings.Replace(md, "---\nname: Demo", "---\nname: Demo\nskills:\n  - name: ticket-escalation\n    source: local\n    version: 1.2.0", 1)
	pkg, err := c.Packages.RegisterGeneratedFrom(7, nil, map[string][]byte{
		"AGENTS.md":                  []byte(md),
		"skills/extra-only/SKILL.md": []byte("---\nname: extra-only\ndescription: dir only\n---\nbody"),
	}, "")
	if err != nil {
		t.Skipf("package registration failed (fixture env): %v", err)
	}
	if err := c.DB.Create(&store.ServiceEntity{K8sName: "usage-demo-svc", DisplayName: "使用方Agent", PackageID: pkg.ID,
		WorkspaceID: 7, Status: store.StatusRunning, Replicas: 1, ShortName: "usage-demo"}).Error; err != nil {
		t.Fatal(err)
	}
	list, err := c.ConsoleSkillUsages(7, "")
	if err != nil {
		t.Fatal(err)
	}
	if len(list) != 1 {
		t.Fatalf("expected 1 agent row, got %d", len(list))
	}
	row := list[0]
	if row.PackageID != pkg.ID || row.SkillCount != 2 {
		t.Fatalf("unexpected row: %+v", row)
	}
	byName := map[string]SkillUsageRef{}
	for _, r := range row.Skills {
		byName[r.Name] = r
	}
	decl := byName["ticket-escalation"]
	if !decl.Declared || decl.DeclaredVersion != "1.2.0" || decl.MatchedSkillID != s.ID || decl.MatchedVersion != "1.2.0" {
		t.Fatalf("declared ref wrong: %+v", decl)
	}
	dirOnly := byName["extra-only"]
	if dirOnly.Declared || dirOnly.MatchedSkillID != 0 {
		t.Fatalf("dir-only ref wrong: %+v", dirOnly)
	}
	// 详情：含描述与合规 issues
	detail, err := c.ConsoleSkillUsageDetail(7, row.AgentID)
	if err != nil {
		t.Fatal(err)
	}
	if len(detail.Items) != 2 {
		t.Fatalf("expected 2 detail items, got %d", len(detail.Items))
	}
	for _, it := range detail.Items {
		if it.Description == "" {
			t.Fatalf("description missing for %s", it.Name)
		}
		if it.Issues == nil {
			t.Fatal("issues must serialize as [] not null")
		}
	}
	// keyword 按技能名命中（Agent 名不含 sql）
	if l2, _ := c.ConsoleSkillUsages(7, "ticket-escalation"); len(l2) != 1 {
		t.Fatalf("keyword by skill name failed: %d", len(l2))
	}
}

func TestSkillVersionDownload(t *testing.T) {
	c, _, cleanup := newTestCore(t)
	defer cleanup()
	zipBytes, _ := buildZipBytes(map[string][]byte{
		"skills/dl-skill/SKILL.md": []byte("---\nname: dl-skill\ndescription: dl\n---\nbody"),
	})
	s, _, err := c.CreateSkillFromZip(7, 1, "d.zip", bytes.NewReader(zipBytes), "", "", "", nil, true)
	if err != nil {
		t.Fatal(err)
	}
	filename, data, err := c.SkillVersionDownload(7, s.ID, s.LatestVersionID)
	if err != nil {
		t.Fatal(err)
	}
	if !strings.HasPrefix(filename, "dl-skill-1.0.0") || len(data) == 0 {
		t.Fatalf("unexpected download: %s %d bytes", filename, len(data))
	}
	// markdown 形态导出
	m, err := c.CreateSkillFromMarkdown(7, 1, "dl-md", "", "desc", nil, "---\nname: dl-md\ndescription: desc\n---\nbody", true)
	if err != nil {
		t.Fatal(err)
	}
	_, mdata, err := c.SkillVersionDownload(7, m.ID, m.LatestVersionID)
	if err != nil {
		t.Fatal(err)
	}
	if !bytes.Contains(mdata, []byte("skills/dl-md/SKILL.md")) {
		t.Fatalf("markdown export missing skill structure: %d bytes", len(mdata))
	}
}

// TestCreateSkillFromZipLayouts 真实技能包三种布局归一（2026-10-20）：
// A) skills/<name>/SKILL.md（OAF 风格）；B) 根 SKILL.md（标准技能包 + _meta.json）；
// C) 单层目录 <dir>/SKILL.md。名称优先级：表单 > 布局目录 > frontmatter > zip 文件名。
func TestCreateSkillFromZipLayouts(t *testing.T) {
	c, _, cleanup := newTestCore(t)
	defer cleanup()

	// B) 根 SKILL.md（用户上传的 weather 包同构）
	rootZip, _ := buildZipBytes(map[string][]byte{
		"SKILL.md":   []byte("---\nname: weather\ndescription: Get current weather and forecasts\nhomepage: https://wttr.in/:help\n---\n# Weather\ncurl wttr.in\n"),
		"_meta.json": []byte(`{"slug":"weather","version":"1.0.0"}`),
	})
	s, warns, err := c.CreateSkillFromZip(7, 1, "01-weather-1.0.0.zip", bytes.NewReader(rootZip), "", "", "", nil, true)
	if err != nil {
		t.Fatalf("root SKILL.md layout rejected: %v", err)
	}
	if s.Name != "weather" || s.Description != "Get current weather and forecasts" {
		t.Fatalf("unexpected root-layout skill: name=%q desc=%q", s.Name, s.Description)
	}
	if len(warns) != 0 {
		t.Fatalf("expected no warnings, got %v", warns)
	}
	// 归一化落盘：skills/weather/SKILL.md + _meta.json 作为资源
	if _, err := c.FS.ReadFile(fmt.Sprintf("skills/%d/1.0.0", s.ID), "skills/weather/SKILL.md"); err != nil {
		t.Fatalf("normalized SKILL.md missing: %v", err)
	}
	if _, err := c.FS.ReadFile(fmt.Sprintf("skills/%d/1.0.0", s.ID), "skills/weather/_meta.json"); err != nil {
		t.Fatalf("resource file missing: %v", err)
	}

	// C) 单层目录布局，且无 frontmatter name → 用目录名
	dirZip, _ := buildZipBytes(map[string][]byte{
		"my-skill/SKILL.md":       []byte("---\ndescription: dir layout\n---\nbody"),
		"my-skill/scripts/run.sh": []byte("#!/bin/sh\n"),
	})
	s2, _, err := c.CreateSkillFromZip(7, 1, "whatever.zip", bytes.NewReader(dirZip), "", "", "", nil, true)
	if err != nil {
		t.Fatalf("single-dir layout rejected: %v", err)
	}
	if s2.Name != "my-skill" {
		t.Fatalf("expected dir name, got %q", s2.Name)
	}

	// B 无 frontmatter name → 回落 zip 文件名净化（01-weather-1.0.0 → 01-weather-1-0-0）
	noNameZip, _ := buildZipBytes(map[string][]byte{
		"SKILL.md": []byte("---\ndescription: no name here\n---\nbody"),
	})
	s3, _, err := c.CreateSkillFromZip(7, 1, "01-weather-1.0.0.zip", bytes.NewReader(noNameZip), "", "", "", nil, true)
	if err != nil {
		t.Fatalf("filename fallback rejected: %v", err)
	}
	if s3.Name != "01-weather-1-0-0" {
		t.Fatalf("expected sanitized filename, got %q", s3.Name)
	}

	// 显式 name 覆盖布局/文件名（但必须合法）
	s4, _, err := c.CreateSkillFromZip(7, 1, "x.zip", bytes.NewReader(rootZip), "weather-copy", "", "", nil, false)
	if err != nil {
		t.Fatalf("explicit name rejected: %v", err)
	}
	if s4.Name != "weather-copy" {
		t.Fatalf("explicit name not applied: %q", s4.Name)
	}
	// 重写落盘回读（rewriteSkillFrontmatterName）：frontmatter name 变异为表单名，
	// description/homepage/body 不得丢失（重写丢 body 的静默数据损坏回归）
	s4md, err := c.FS.ReadFile(fmt.Sprintf("skills/%d/1.0.0", s4.ID), "skills/weather-copy/SKILL.md")
	if err != nil {
		t.Fatalf("s4 SKILL.md missing: %v", err)
	}
	for _, frag := range []string{"name: weather-copy", "description: Get current weather and forecasts",
		"homepage: https://wttr.in/:help", "---\n# Weather\ncurl wttr.in\n"} {
		if !strings.Contains(string(s4md), frag) {
			t.Fatalf("s4 SKILL.md missing %q:\n%s", frag, string(s4md))
		}
	}

	// 完全无 SKILL.md → 400（错误文案列出三种布局）
	bad, _ := buildZipBytes(map[string][]byte{"README.md": []byte("no skill")})
	_, _, err = c.CreateSkillFromZip(7, 1, "bad.zip", bytes.NewReader(bad), "", "", "", nil, false)
	if err == nil || !strings.Contains(err.Error(), "SKILL.md at root") {
		t.Fatalf("expected layout guidance error, got %v", err)
	}
}

// TestCreateSkillFromZipWrappedLayouts 包装层 / 压缩元数据 / 多技能 zip（2026-11-25）：
// 上传方常把技能文件夹再套一层包装目录（wrapper/<dir>/SKILL.md）、整包被 macOS 压缩带入
// __MACOSX/._*/.DS_Store 元数据条目，或一个 zip 内含多个 skills/<name>——布局识别必须归一，
// 且元数据条目不得落盘。
func TestCreateSkillFromZipWrappedLayouts(t *testing.T) {
	skillMD := func(name string) []byte {
		return []byte("---\nname: " + name + "\ndescription: " + name + " desc\n---\nbody")
	}
	treePaths := func(c *Core, dir string) []string {
		t.Helper()
		tree, err := c.FS.Tree(dir)
		if err != nil {
			t.Fatal(err)
		}
		var out []string
		var walk func(ents []store.FileEntry)
		walk = func(ents []store.FileEntry) {
			for _, e := range ents {
				if e.IsDir {
					walk(e.Children)
					continue
				}
				out = append(out, e.Path)
			}
		}
		walk(tree)
		return out
	}
	cases := []struct {
		name     string
		files    map[string][]byte
		wantName string
	}{
		{"wrapper-above-single-dir", map[string][]byte{
			"wrapper/my-skill/SKILL.md":     skillMD("my-skill"),
			"wrapper/my-skill/scripts/a.sh": []byte("#!/bin/sh\n"),
		}, "my-skill"},
		{"wrapper-around-skills-layout", map[string][]byte{
			"pkg/skills/foo/SKILL.md": skillMD("foo"),
		}, "foo"},
		{"macos-metadata-mixed", map[string][]byte{
			"skills/bar/SKILL.md":            skillMD("bar"),
			"__MACOSX/skills/bar/._SKILL.md": []byte("junk"),
			".DS_Store":                      []byte("junk"),
		}, "bar"},
		{"macos-metadata-single-dir", map[string][]byte{
			"baz/SKILL.md":            skillMD("baz"),
			"__MACOSX/baz/._SKILL.md": []byte("junk"),
		}, "baz"},
	}
	for i, tc := range cases {
		zipBytes, err := buildZipBytes(tc.files)
		if err != nil {
			t.Fatal(err)
		}
		c, _, cleanup := newTestCore(t)
		s, _, err := c.CreateSkillFromZip(uint(i+1), 1, "x.zip", bytes.NewReader(zipBytes), "", "", "", nil, false)
		if err != nil {
			cleanup()
			t.Fatalf("%s rejected: %v", tc.name, err)
		}
		if s.Name != tc.wantName {
			cleanup()
			t.Fatalf("%s: name=%q want %q", tc.name, s.Name, tc.wantName)
		}
		files := treePaths(c, fmt.Sprintf("skills/%d/1.0.0", s.ID))
		if len(files) == 0 {
			cleanup()
			t.Fatalf("%s: nothing stored", tc.name)
		}
		for _, p := range files {
			if strings.HasPrefix(p, "skills/"+tc.wantName+"/") {
				continue
			}
			cleanup()
			t.Fatalf("%s: unexpected stored file %q", tc.name, p)
		}
		cleanup()
	}

	// 多技能 zip：表单 name 选定其一；不指定则 400 并列出候选
	multi, _ := buildZipBytes(map[string][]byte{
		"skills/alpha/SKILL.md": skillMD("alpha"),
		"skills/beta/SKILL.md":  skillMD("beta"),
	})
	c, _, cleanup := newTestCore(t)
	defer cleanup()
	if _, _, err := c.CreateSkillFromZip(9, 1, "multi.zip", bytes.NewReader(multi), "", "", "", nil, false); err == nil ||
		!strings.Contains(err.Error(), "multiple skill directories") || !strings.Contains(err.Error(), "alpha") {
		t.Fatalf("expected ambiguity error listing candidates, got %v", err)
	}
	s, _, err := c.CreateSkillFromZip(9, 1, "multi.zip", bytes.NewReader(multi), "beta", "", "", nil, false)
	if err != nil {
		t.Fatalf("selecting skill by name rejected: %v", err)
	}
	if s.Name != "beta" {
		t.Fatalf("expected beta, got %q", s.Name)
	}
	for _, p := range treePaths(c, fmt.Sprintf("skills/%d/1.0.0", s.ID)) {
		if !strings.HasPrefix(p, "skills/beta/") {
			t.Fatalf("unexpected stored file %q", p)
		}
	}
}

func TestCreateSkillFromZipHardening626_627_628(t *testing.T) {
	c, _, done := newTestCore(t)
	defer done()
	ws := seedWs(t, c, "ws-zip-hardening", "zip硬化")
	makeZipBytes := func(t *testing.T, entries map[string]string) []byte {
		t.Helper()
		var buf bytes.Buffer
		zw := zip.NewWriter(&buf)
		for k, v := range entries {
			w, err := zw.Create(k)
			if err != nil {
				t.Fatal(err)
			}
			if _, err := w.Write([]byte(v)); err != nil {
				t.Fatal(err)
			}
		}
		if err := zw.Close(); err != nil {
			t.Fatal(err)
		}
		return buf.Bytes()
	}
	skillMD := "---\nname: demo-skill\ndescription: test skill\n---\n# Demo\n"

	dotSlashZip := makeZipBytes(t, map[string]string{
		"./SKILL.md":       skillMD,
		"./scripts/run.sh": "echo hi",
	})
	sk1, _, err := c.CreateSkillFromZip(ws.ID, 1, "my-skill.zip", bytes.NewReader(dotSlashZip), "", "", "", nil, true)
	if err != nil {
		t.Fatalf("#628 ./ prefix zip failed: %v", err)
	}
	if sk1.Name != "demo-skill" {
		t.Fatalf("expected demo-skill, got %q", sk1.Name)
	}

	nestedMacZip := makeZipBytes(t, map[string]string{
		"outer/nested-skill/SKILL.md":     "---\nname: nested-skill\ndescription: nested\n---\n# N\n",
		"outer/__MACOSX/meta.txt":         "junk",
		"outer/nested-skill/scripts/a.sh": "echo ok",
	})
	sk2, _, err := c.CreateSkillFromZip(ws.ID, 1, "nested.zip", bytes.NewReader(nestedMacZip), "", "", "", nil, true)
	if err != nil {
		t.Fatalf("#628 nested __MACOSX zip failed: %v", err)
	}
	if sk2.Name != "nested-skill" {
		t.Fatalf("expected nested-skill, got %q", sk2.Name)
	}

	traversalZip := makeZipBytes(t, map[string]string{
		"wrapper/SKILL.md":                       "---\nname: legit\ndescription: d\n---\n# ok\n",
		"wrapper/sub/../../evil-sibling/pwn.txt": "pwn",
	})
	if _, _, err := c.CreateSkillFromZip(ws.ID, 1, "trav.zip", bytes.NewReader(traversalZip), "legit", "", "", nil, true); err == nil {
		t.Fatalf("#627 expected zip with .. segment to be rejected")
	}

	noMdZip := makeZipBytes(t, map[string]string{
		"skills/no-md-skill/notes.txt": "hello",
	})
	if _, _, err := c.CreateSkillFromZip(ws.ID, 1, "nomd.zip", bytes.NewReader(noMdZip), "", "desc", "", nil, true); err == nil {
		t.Fatalf("#626 expected skills/ zip without SKILL.md to be rejected")
	}

	skillsDirZip := makeZipBytes(t, map[string]string{
		"skills/SKILL.md":       "---\nname: skills\ndescription: d\n---\n# ok\n",
		"skills/scripts/run.sh": "echo ok",
	})
	sk3, _, err := c.CreateSkillFromZip(ws.ID, 1, "skills.zip", bytes.NewReader(skillsDirZip), "", "", "", nil, true)
	if err != nil {
		t.Fatalf("#626 C-layout skills/ zip failed: %v", err)
	}
	if sk3.Name != "skills" {
		t.Fatalf("expected skills, got %q", sk3.Name)
	}
}

func TestSkillVersionUploadZipAndUpdateContent(t *testing.T) {
	core, _, cleanup := newTestCore(t)
	defer cleanup()
	ws := store.Workspace{Name: "ws-ver-test", Slug: "ws-ver-test"}
	if err := core.DB.Create(&ws).Error; err != nil {
		t.Fatalf("create workspace: %v", err)
	}
	zipV1 := buildTestZip(map[string]string{
		"SKILL.md": "---\nname: demo-ver\ndescription: v1 desc\n---\n# v1 body\n",
	})
	skill, _, err := core.CreateSkillFromZip(ws.ID, 1, "v1.zip", bytes.NewReader(zipV1), "demo-ver", "", "", nil, true)
	if err != nil {
		t.Fatalf("CreateSkillFromZip: %v", err)
	}
	vers, err := core.ListSkillVersions(ws.ID, skill.ID)
	if err != nil || len(vers) != 1 {
		t.Fatalf("ListSkillVersions: %v len=%d", err, len(vers))
	}
	pubVer := vers[0]
	if _, err := core.UpdateSkillVersionContent(ws.ID, skill.ID, pubVer.ID, "nope", nil); !errors.Is(err, ErrSkillVersionImmutable) {
		t.Fatalf("expected ErrSkillVersionImmutable editing published version, got %v", err)
	}
	draft, err := core.CreateSkillVersion(ws.ID, skill.ID, pubVer.ID, "1.0.1", "init draft")
	if err != nil {
		t.Fatalf("CreateSkillVersion: %v", err)
	}
	zipV2 := buildTestZip(map[string]string{
		"SKILL.md":     "---\nname: demo-ver\ndescription: v2 desc\n---\n# v2 zip body\n",
		"scripts/a.sh": "echo hi\n",
	})
	updated, _, err := core.UploadSkillVersionZip(ws.ID, skill.ID, draft.ID, "v2.zip", bytes.NewReader(zipV2), "upload v2 zip")
	if err != nil {
		t.Fatalf("UploadSkillVersionZip: %v", err)
	}
	if updated.Checksum == pubVer.Checksum {
		t.Fatalf("expected checksum to change after uploading new zip")
	}
	gotContent, err := core.GetSkillVersionContent(ws.ID, skill.ID, draft.ID)
	if err != nil || !strings.Contains(gotContent, "# v2 zip body") {
		t.Fatalf("GetSkillVersionContent after zip upload: err=%v content=%q", err, gotContent)
	}
	cl := "edited markdown"
	if _, err := core.UpdateSkillVersionContent(ws.ID, skill.ID, draft.ID, "# edited v2 body", &cl); err != nil {
		t.Fatalf("UpdateSkillVersionContent: %v", err)
	}
	gotEdited, err := core.GetSkillVersionContent(ws.ID, skill.ID, draft.ID)
	if err != nil || gotEdited != "# edited v2 body" {
		t.Fatalf("GetSkillVersionContent after edit: err=%v content=%q", err, gotEdited)
	}
	pubContent, err := core.GetSkillVersionContent(ws.ID, skill.ID, pubVer.ID)
	if err != nil || !strings.Contains(pubContent, "# v1 body") {
		t.Fatalf("published version content must remain immutable, got err=%v content=%q", err, pubContent)
	}
}

func TestSkillDraftEditConsistencyAndValidation(t *testing.T) {
	c, _, cleanup := newTestCore(t)
	defer cleanup()
	ws := store.Workspace{Slug: "ws-sk-792", Name: "ws-sk-792"}
	if err := c.DB.Create(&ws).Error; err != nil {
		t.Fatal(err)
	}
	s, err := c.CreateSkillFromMarkdown(ws.ID, 1, "md-skill", "MD", "desc", nil, "---\nname: md-skill\ndescription: desc\n---\n# v1", false)
	if err != nil {
		t.Fatalf("create md: %v", err)
	}
	var v1 store.SkillVersion
	if err := c.DB.Where("skill_id = ?", s.ID).Order("id DESC").First(&v1).Error; err != nil {
		t.Fatal(err)
	}
	zipBytes, err := buildZipBytes(map[string][]byte{
		"SKILL.md": []byte("---\nname: md-skill\ndescription: from zip\n---\n# zip body"),
	})
	if err != nil {
		t.Fatal(err)
	}
	if _, _, err := c.UploadSkillVersionZip(ws.ID, s.ID, v1.ID, "s.zip", bytes.NewReader(zipBytes), "upload zip"); err != nil {
		t.Fatalf("upload zip on md skill: %v", err)
	}
	if err := c.UpdateSkillDraft(ws.ID, s.ID, "---\nname: md-skill\ndescription: edited\n---\n# updated"); err != nil {
		t.Fatalf("UpdateSkillDraft after zip: %v", err)
	}
	got, err := c.GetSkillVersionContent(ws.ID, s.ID, v1.ID)
	if err != nil || !strings.Contains(got, "# updated") {
		t.Fatalf("expected updated content, got=%q err=%v", got, err)
	}
	if _, err := c.UpdateSkillVersionContent(ws.ID, s.ID, v1.ID, "---\nname: hijacked\ndescription: bad\n---\n# bad", nil); !errors.Is(err, ErrInvalidForm) {
		t.Fatalf("mismatched frontmatter name must fail, got %v", err)
	}
	if _, err := c.UpdateSkillVersionContent(ws.ID, s.ID, v1.ID, strings.Repeat("a", (256<<10)+10), nil); !errors.Is(err, ErrInvalidForm) {
		t.Fatalf("oversized content must fail, got %v", err)
	}
	gotAfter, err := c.GetSkillVersionContent(ws.ID, s.ID, v1.ID)
	if err != nil || !strings.Contains(gotAfter, "# updated") {
		t.Fatalf("previous draft must remain intact after rejected edit, got=%q err=%v", gotAfter, err)
	}
}

func TestUploadSkillVersionZipPersistsValidJSON828(t *testing.T) {
	c, _, cleanup := newTestCore(t)
	defer cleanup()
	ws := store.Workspace{Slug: "ws-sk-828", Name: "ws-sk-828"}
	if err := c.DB.Create(&ws).Error; err != nil {
		t.Fatal(err)
	}
	s, err := c.CreateSkillFromMarkdown(ws.ID, 1, "zip-json-828", "Zip", "md", nil, "---\nname: zip-json-828\ndescription: md\n---\n# md\n", false)
	if err != nil {
		t.Fatalf("create skill: %v", err)
	}
	var v store.SkillVersion
	if err := c.DB.Where("skill_id = ?", s.ID).Order("id DESC").First(&v).Error; err != nil {
		t.Fatal(err)
	}
	rawZip, err := buildZipBytes(map[string][]byte{
		"SKILL.md": []byte("---\nname: zip-json-828\ndescription: zip\n---\n# zip\n"),
	})
	if err != nil {
		t.Fatal(err)
	}
	updated, _, err := c.UploadSkillVersionZip(ws.ID, s.ID, v.ID, "zip-json-828.zip", bytes.NewReader(rawZip), "")
	if err != nil {
		t.Fatalf("upload zip: %v", err)
	}
	if !json.Valid([]byte(updated.ContentJSON)) {
		t.Fatalf("expected valid JSON content_json, got %q", updated.ContentJSON)
	}
	var dbVer store.SkillVersion
	if err := c.DB.First(&dbVer, v.ID).Error; err != nil {
		t.Fatalf("reload version: %v", err)
	}
	if !json.Valid([]byte(dbVer.ContentJSON)) {
		t.Fatalf("expected persisted valid JSON content_json, got %q", dbVer.ContentJSON)
	}
}

func TestUpdateSkillDraftValidatesPureMarkdown839(t *testing.T) {
	c, _, cleanup := newTestCore(t)
	defer cleanup()
	ws := store.Workspace{Slug: "ws-sk-839", Name: "ws-sk-839"}
	if err := c.DB.Create(&ws).Error; err != nil {
		t.Fatal(err)
	}
	s, err := c.CreateSkillFromMarkdown(ws.ID, 1, "pure-md-839", "PureMD", "v1", nil, "---\nname: pure-md-839\ndescription: v1\n---\n# v1\n", false)
	if err != nil {
		t.Fatalf("create skill: %v", err)
	}
	if err := c.UpdateSkillDraft(ws.ID, s.ID, "   "); !errors.Is(err, ErrInvalidForm) {
		t.Fatalf("expected ErrInvalidForm on blank content, got %v", err)
	}
	big := "---\nname: pure-md-839\ndescription: big\n---\n" + strings.Repeat("a", 300<<10)
	if err := c.UpdateSkillDraft(ws.ID, s.ID, big); !errors.Is(err, ErrInvalidForm) {
		t.Fatalf("expected ErrInvalidForm on >256KB content, got %v", err)
	}
	hijacked := "---\nname: wrong-name\ndescription: bad\n---\n# bad\n"
	if err := c.UpdateSkillDraft(ws.ID, s.ID, hijacked); !errors.Is(err, ErrInvalidForm) {
		t.Fatalf("expected ErrInvalidForm on mismatched frontmatter name, got %v", err)
	}
	valid := "---\nname: pure-md-839\ndescription: v2\n---\n# v2\n"
	if err := c.UpdateSkillDraft(ws.ID, s.ID, valid); err != nil {
		t.Fatalf("expected valid pure markdown update to succeed: %v", err)
	}
}

func TestCreateSkillValidatesAndNormalizesFrontmatterName915(t *testing.T) {
	c, _, cleanup := newTestCore(t)
	defer cleanup()
	ws := store.Workspace{Slug: "ws-sk-915", Name: "ws-sk-915"}
	if err := c.DB.Create(&ws).Error; err != nil {
		t.Fatal(err)
	}

	_, err := c.CreateSkillFromMarkdown(ws.ID, 1, "target-skill", "Target", "desc", nil, "---\nname: other-skill\ndescription: desc\n---\n# body\n", false)
	if !errors.Is(err, ErrInvalidForm) {
		t.Fatalf("expected ErrInvalidForm for mismatched frontmatter name on markdown create, got %v", err)
	}

	zipBytes, err := buildZipBytes(map[string][]byte{
		"SKILL.md": []byte("---\nname: weather\ndescription: weather desc\n---\n# weather\n"),
	})
	if err != nil {
		t.Fatal(err)
	}
	s, _, err := c.CreateSkillFromZip(ws.ID, 1, "weather.zip", bytes.NewReader(zipBytes), "weather-renamed", "Weather Renamed", "", nil, false)
	if err != nil {
		t.Fatalf("CreateSkillFromZip override name failed: %v", err)
	}
	vers, err := c.ListSkillVersions(ws.ID, s.ID)
	if err != nil || len(vers) == 0 {
		t.Fatalf("ListSkillVersions failed: %v", err)
	}
	content, err := c.GetSkillVersionContent(ws.ID, s.ID, vers[0].ID)
	if err != nil {
		t.Fatalf("GetSkillVersionContent failed: %v", err)
	}
	fmName, _, ok := parseSkillFrontmatter(content)
	if !ok || fmName != "weather-renamed" {
		t.Fatalf("expected rewritten frontmatter name weather-renamed, got ok=%v name=%q content=%q", ok, fmName, content)
	}
	if _, err := c.UpdateSkillVersionContent(ws.ID, s.ID, vers[0].ID, content+"\nmore\n", nil); err != nil {
		t.Fatalf("expected editing normalized zip skill content to succeed, got %v", err)
	}
}
