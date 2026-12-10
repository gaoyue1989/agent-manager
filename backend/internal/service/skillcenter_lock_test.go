package service

import (
	"bytes"
	"strings"
	"testing"
	"time"

	"agent-manager/backend/internal/store"
)

func TestSkillOpsLockSerializes(t *testing.T) {
	c, _, cleanup := newTestCore(t)
	defer cleanup()
	s, err := c.CreateSkillFromMarkdown(7, 1, "lock-probe", "lock-probe", "d", nil, "body v1", false)
	if err != nil {
		t.Fatal(err)
	}
	var v store.SkillVersion
	if err := c.DB.Where("skill_id = ?", s.ID).Order("id DESC").First(&v).Error; err != nil {
		t.Fatal(err)
	}
	draftEdit := "---\nname: lock-probe\ndescription: d\n---\n"
	zipBytes, err := buildZipBytes(map[string][]byte{
		"SKILL.md": []byte(draftEdit + "# zip body"),
	})
	if err != nil {
		t.Fatal(err)
	}

	unlock := c.lockSkillOps(s.ID)
	done := make(chan error, 1)
	go func() { done <- c.UpdateSkillDraft(7, s.ID, draftEdit+"body v2") }()
	select {
	case err := <-done:
		unlock()
		t.Fatalf("UpdateSkillDraft bypassed skill lock while held (err=%v)", err)
	case <-time.After(80 * time.Millisecond):
	}
	unlock()
	if err := <-done; err != nil {
		t.Fatalf("UpdateSkillDraft after unlock: %v", err)
	}
	got, err := c.GetSkillVersionContent(7, s.ID, v.ID)
	if err != nil || !strings.Contains(got, "body v2") {
		t.Fatalf("draft content not updated: got=%q err=%v", got, err)
	}

	unlock = c.lockSkillOps(s.ID)
	done2 := make(chan error, 1)
	go func() {
		_, err := c.UpdateSkillVersionContent(7, s.ID, v.ID, draftEdit+"body v3", nil)
		done2 <- err
	}()
	select {
	case err := <-done2:
		unlock()
		t.Fatalf("UpdateSkillVersionContent bypassed skill lock while held (err=%v)", err)
	case <-time.After(80 * time.Millisecond):
	}
	unlock()
	if err := <-done2; err != nil {
		t.Fatalf("UpdateSkillVersionContent after unlock: %v", err)
	}

	unlock = c.lockSkillOps(s.ID)
	done3 := make(chan error, 1)
	go func() {
		_, _, err := c.UploadSkillVersionZip(7, s.ID, v.ID, "s.zip", bytes.NewReader(zipBytes), "")
		done3 <- err
	}()
	select {
	case err := <-done3:
		unlock()
		t.Fatalf("UploadSkillVersionZip bypassed skill lock while held (err=%v)", err)
	case <-time.After(80 * time.Millisecond):
	}
	unlock()
	if err := <-done3; err != nil {
		t.Fatalf("UploadSkillVersionZip after unlock: %v", err)
	}

	unlock = c.lockSkillOps(s.ID)
	done4 := make(chan error, 1)
	go func() {
		_, err := c.PublishSkillVersion(7, s.ID, v.ID)
		done4 <- err
	}()
	select {
	case err := <-done4:
		unlock()
		t.Fatalf("PublishSkillVersion bypassed skill lock while held (err=%v)", err)
	case <-time.After(80 * time.Millisecond):
	}
	unlock()
	if err := <-done4; err != nil {
		t.Fatalf("PublishSkillVersion after unlock: %v", err)
	}
	var published store.SkillVersion
	if err := c.DB.First(&published, v.ID).Error; err != nil {
		t.Fatal(err)
	}
	if published.Status != SkillVerPublished {
		t.Fatalf("version status=%s, want %s", published.Status, SkillVerPublished)
	}
}
