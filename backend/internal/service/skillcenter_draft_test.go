package service

import (
	"archive/zip"
	"encoding/json"
	"bytes"
	"errors"
	"io"
	"strings"
	"testing"

	"agent-manager/backend/internal/store"
)

// TestUpdateSkillDraftJSONDefaults 回归：Markdown 编辑在工作区无 draft 时新建版本，
// MySQL JSON 列（content_json/files_json）不接受空串——新建时必须落合法 JSON 默认值。
// E2E（kind + MySQL）首次暴露该问题；sqlite 宽松，需在单测里显式断言字段形态。
func TestUpdateSkillDraftJSONDefaults(t *testing.T) {
	c, _, cleanup := newTestCore(t)
	defer cleanup()
	s, err := c.CreateSkillFromMarkdown(7, 1, "draft-probe", "d", "d", nil, "body v1", false)
	if err != nil {
		t.Fatal(err)
	}
	var v1 store.SkillVersion
	if err := c.DB.First(&v1, s.LatestVersionID).Error; err != nil {
		t.Fatal(err)
	}
	if _, err := c.PublishSkillVersion(7, s.ID, v1.ID); err != nil {
		t.Fatal(err)
	}
	v2, err := c.CreateSkillVersion(7, s.ID, v1.ID, "", "v2")
	if err != nil {
		t.Fatal(err)
	}
	if _, err := c.PublishSkillVersion(7, s.ID, v2.ID); err != nil {
		t.Fatal(err)
	}
	content := "body v3"
	if _, err := c.UpdateSkill(7, s.ID, UpdateSkillInput{Content: &content}); err != nil {
		t.Fatal(err)
	}
	vers, err := c.ListSkillVersions(7, s.ID)
	if err != nil {
		t.Fatal(err)
	}
	var draft *store.SkillVersion
	for i := range vers {
		if vers[i].Version == "1.0.2" {
			draft = &vers[i]
			break
		}
	}
	if draft == nil {
		t.Fatalf("expected new draft 1.0.2, got %+v", vers)
	}
	if draft.Status != SkillVerDraft {
		t.Fatalf("1.0.2 status=%s want draft", draft.Status)
	}
	if draft.FilesJSON != "[]" {
		t.Fatalf("files_json default=%q want []", draft.FilesJSON)
	}
	if !json.Valid([]byte(draft.ContentJSON)) {
		t.Fatalf("content_json is not valid JSON: %q", draft.ContentJSON)
	}
	if draft.ContentJSON == "" || !strings.Contains(draft.ContentJSON, "body v3") {
		t.Fatalf("content_json missing edited content: %q", draft.ContentJSON)
	}
}

func TestUpdateSkillValidatesContentBeforeSavingMetadataAndImmutable409(t *testing.T) {
	c, _, cleanup := newTestCore(t)
	defer cleanup()
	s, err := c.CreateSkillFromMarkdown(7, 1, "atomic-probe", "initial-desc", "initial-desc", nil, "---\nname: atomic-probe\n---\nbody v1\n", false)
	if err != nil {
		t.Fatal(err)
	}
	var v1 store.SkillVersion
	if err := c.DB.First(&v1, s.LatestVersionID).Error; err != nil {
		t.Fatal(err)
	}
	if _, err := c.PublishSkillVersion(7, s.ID, v1.ID); err != nil {
		t.Fatal(err)
	}

	newDesc := "mutated-despite-400"
	badContent := "---\nname: wrong-name\n---\nbody\n"
	if _, err := c.UpdateSkill(7, s.ID, UpdateSkillInput{Description: &newDesc, Content: &badContent}); err == nil {
		t.Fatal("expected error for mismatched frontmatter name")
	}
	reloaded, err := c.GetSkill(s.ID)
	if err != nil {
		t.Fatal(err)
	}
	if reloaded.Description != "initial-desc" {
		t.Fatalf("metadata mutated despite 400: got %q, want initial-desc", reloaded.Description)
	}

	if _, err := c.UpdateSkillVersionContent(7, s.ID, v1.ID, "body", nil); !errors.Is(err, ErrSkillVersionImmutable) {
		t.Fatalf("UpdateSkillVersionContent on published version: got %v, want ErrSkillVersionImmutable", err)
	}
	if _, _, err := c.UploadSkillVersionZip(7, s.ID, v1.ID, "a.zip", strings.NewReader(""), ""); !errors.Is(err, ErrSkillVersionImmutable) {
		t.Fatalf("UploadSkillVersionZip on published version: got %v, want ErrSkillVersionImmutable", err)
	}
}

func TestUpdateSkillDraftIdempotentWithMySQLFormattedJSON(t *testing.T) {
	c, _, cleanup := newTestCore(t)
	defer cleanup()
	body := "---\nname: mysql-json-probe\n---\nhello\n"
	s, err := c.CreateSkillFromMarkdown(7, 1, "mysql-json-probe", "d", "d", nil, body, false)
	if err != nil {
		t.Fatal(err)
	}
	var v1 store.SkillVersion
	if err := c.DB.First(&v1, s.LatestVersionID).Error; err != nil {
		t.Fatal(err)
	}
	spacedContent := `{"content": "---\nname: mysql-json-probe\n---\nhello\n"}`
	if err := c.DB.Model(&store.SkillVersion{}).Where("id = ?", v1.ID).Update("content_json", spacedContent).Error; err != nil {
		t.Fatal(err)
	}
	if err := c.UpdateSkillDraft(7, s.ID, body); err != nil {
		t.Fatalf("UpdateSkillDraft with MySQL-formatted JSON failed: %v", err)
	}
	if _, err := c.UpdateSkillVersionContent(7, s.ID, v1.ID, body, nil); err != nil {
		t.Fatalf("UpdateSkillVersionContent with MySQL-formatted JSON failed: %v", err)
	}
}

// TestUploadSkillVersionZipReuploadOnPublishedRejected 已发布版本的 zip 重复上传必须拒绝，
// 且版本内容不得被触碰。既有幂等用例（TestUploadSkillVersionZipIdempotentReupload）的
// 版本从未发布，不经过任何守卫；本用例覆盖「已发布 + zip 重复上传」语义组合的整条防御链：
// 入口守卫（加载版本后、解析 zip 前，skillcenter.go:953-954）与幂等早退路径内的 status
// 复核（重读 cur 后的 ErrSkillVersionImmutable，skillcenter.go:1041-1043）。两条守卫返回
// 同一 wrapped error，删任一条仍被另一条兜住、删整条链本用例必失败（变异验证过）；
// 其中 1041-1043 单独而言是多副本 TOCTOU 竞态防御，单进程内被 lockSkillOps 互斥屏蔽，
// 无法绕开入口守卫确定性命中，接受为单测盲区。不同内容 zip 的完整性断言（下载内容与
// DB Checksum 不变）则单独钉死入口守卫「先于 FS.ReplaceZipTo 拦截」的语义。
func TestUploadSkillVersionZipReuploadOnPublishedRejected(t *testing.T) {
	c, _, cleanup := newTestCore(t)
	defer cleanup()
	s, err := c.CreateSkillFromMarkdown(7, 1, "zip-idem-pub-probe", "d", "d", nil, "---\nname: zip-idem-pub-probe\n---\nhello\n", false)
	if err != nil {
		t.Fatal(err)
	}
	var v1 store.SkillVersion
	if err := c.DB.First(&v1, s.LatestVersionID).Error; err != nil {
		t.Fatal(err)
	}
	zipBytes := buildTestZip(map[string]string{
		"SKILL.md": "---\nname: zip-idem-pub-probe\n---\nhello zip\n",
	})
	if _, _, err := c.UploadSkillVersionZip(7, s.ID, v1.ID, "pack.zip", bytes.NewReader(zipBytes), "init"); err != nil {
		t.Fatalf("first UploadSkillVersionZip failed: %v", err)
	}
	if err := c.DB.First(&v1, v1.ID).Error; err != nil {
		t.Fatal(err)
	}
	if _, err := c.PublishSkillVersion(7, s.ID, v1.ID); err != nil {
		t.Fatal(err)
	}
	if _, _, err := c.UploadSkillVersionZip(7, s.ID, v1.ID, "pack.zip", bytes.NewReader(zipBytes), "init"); !errors.Is(err, ErrSkillVersionImmutable) {
		t.Fatalf("re-upload same zip on published version: got %v, want ErrSkillVersionImmutable", err)
	}
	// 不同内容 zip 同样必须被拒绝，且已发布版本的存储内容不得被触碰：
	// 入口守卫在 zip 解析与 FS.ReplaceZipTo 之前拦截；守卫若缺失，ReplaceZipTo 会先
	// 用新内容覆写存储目录，随后的 Updates 分支守卫虽仍报错，但磁盘内容已被污染。
	corruptBytes := buildTestZip(map[string]string{
		"SKILL.md": "---\nname: zip-idem-pub-probe\n---\nhello zip CORRUPTED\n",
	})
	if _, _, err := c.UploadSkillVersionZip(7, s.ID, v1.ID, "pack2.zip", bytes.NewReader(corruptBytes), ""); !errors.Is(err, ErrSkillVersionImmutable) {
		t.Fatalf("upload different zip on published version: got %v, want ErrSkillVersionImmutable", err)
	}
	_, downloaded, err := c.SkillVersionDownload(7, s.ID, v1.ID)
	if err != nil {
		t.Fatal(err)
	}
	zr, err := zip.NewReader(bytes.NewReader(downloaded), int64(len(downloaded)))
	if err != nil {
		t.Fatal(err)
	}
	var skillMd string
	for _, f := range zr.File {
		if f.Name != "skills/zip-idem-pub-probe/SKILL.md" {
			continue
		}
		rc, err := f.Open()
		if err != nil {
			t.Fatal(err)
		}
		b, err := io.ReadAll(rc)
		rc.Close()
		if err != nil {
			t.Fatal(err)
		}
		skillMd = string(b)
	}
	if skillMd != "---\nname: zip-idem-pub-probe\n---\nhello zip\n" {
		t.Fatalf("published version storage corrupted by rejected upload: SKILL.md=%q", skillMd)
	}
	var after store.SkillVersion
	if err := c.DB.First(&after, v1.ID).Error; err != nil {
		t.Fatal(err)
	}
	if after.Checksum != v1.Checksum || after.StorageDir != v1.StorageDir {
		t.Fatalf("published version mutated by rejected upload: checksum %q->%q, storage_dir %q->%q",
			v1.Checksum, after.Checksum, v1.StorageDir, after.StorageDir)
	}
}

func TestUploadSkillVersionZipIdempotentReupload(t *testing.T) {
	c, _, cleanup := newTestCore(t)
	defer cleanup()
	s, err := c.CreateSkillFromMarkdown(7, 1, "zip-idem-probe", "d", "d", nil, "---\nname: zip-idem-probe\n---\nhello\n", false)
	if err != nil {
		t.Fatal(err)
	}
	var v1 store.SkillVersion
	if err := c.DB.First(&v1, s.LatestVersionID).Error; err != nil {
		t.Fatal(err)
	}
	zipBytes := buildTestZip(map[string]string{
		"SKILL.md": "---\nname: zip-idem-probe\n---\nhello zip\n",
	})
	if _, _, err := c.UploadSkillVersionZip(7, s.ID, v1.ID, "pack.zip", bytes.NewReader(zipBytes), "init"); err != nil {
		t.Fatalf("first UploadSkillVersionZip failed: %v", err)
	}
	if _, _, err := c.UploadSkillVersionZip(7, s.ID, v1.ID, "pack.zip", bytes.NewReader(zipBytes), "init"); err != nil {
		t.Fatalf("second identical UploadSkillVersionZip failed: %v", err)
	}
}
