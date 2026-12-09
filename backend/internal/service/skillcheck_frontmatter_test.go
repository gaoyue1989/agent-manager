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

func TestSplitSkillFrontmatterIgnoresIndentedDashes(t *testing.T) {
	raw := "---\nname: old-skill\ndescription: |\n  Step 1: check config\n  ---\n  Step 2: deploy\n---\nReal body.\n"
	name, desc, ok := parseSkillFrontmatter(raw)
	if !ok || name != "old-skill" {
		t.Fatalf("parseSkillFrontmatter = (%q, %q, %v)", name, desc, ok)
	}
	if !strings.Contains(desc, "Step 2: deploy") {
		t.Fatalf("description truncated at indented ---: %q", desc)
	}
	rewritten := string(rewriteSkillFrontmatterName([]byte(raw), "new-skill"))
	name2, desc2, ok2 := parseSkillFrontmatter(rewritten)
	if !ok2 || name2 != "new-skill" || !strings.Contains(desc2, "Step 2: deploy") {
		t.Fatalf("rewritten parse = (%q, %q, %v)\n%s", name2, desc2, ok2, rewritten)
	}
	if !strings.HasSuffix(rewritten, "\n---\nReal body.\n") {
		t.Fatalf("rewritten body corrupted:\n%s", rewritten)
	}
}
