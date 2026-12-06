package service

import (
	"strings"
	"testing"
)

func TestRewriteSkillFrontmatterNamePreservesInlineDashes(t *testing.T) {
	raw := "---\nname: old-skill\ndescription: Search the web --- fast\n---\nBody text here.\n"
	out := string(rewriteSkillFrontmatterName([]byte(raw), "new-skill"))
	if !strings.Contains(out, "name: new-skill") {
		t.Fatalf("expected rewritten name, got %q", out)
	}
	if !strings.Contains(out, "Search the web --- fast") {
		t.Fatalf("expected inline --- preserved in description, got %q", out)
	}
	if strings.Contains(out, "--- fast") && !strings.Contains(out, "Search the web --- fast") {
		t.Fatalf("fragment leaked into body: %q", out)
	}
}
