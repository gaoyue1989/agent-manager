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

func TestParseAndRewriteSkillFrontmatterCRLF(t *testing.T) {
	raw := "---\r\nname: old\r\ndescription: d\r\n---\r\nbody"
	name, desc, ok := parseSkillFrontmatter(raw)
	if !ok || name != "old" || desc != "d" {
		t.Fatalf("parseSkillFrontmatter(CRLF) = (%q, %q, %v)", name, desc, ok)
	}
	out := string(rewriteSkillFrontmatterName([]byte(raw), "new-skill"))
	want := "---\nname: new-skill\ndescription: d\n---\nbody"
	if out != want {
		t.Fatalf("rewrite CRLF = %q, want %q", out, want)
	}
	if strings.ContainsRune(out, '\r') {
		t.Fatalf("rewritten output must not retain \\r: %q", out)
	}
}

func TestSplitSkillFrontmatterClosingDashesAtEOF(t *testing.T) {
	s := "---\nname: a\n---"
	fm, rest, ok := splitSkillFrontmatter(s)
	if !ok || fm != "name: a\n" || rest != "" {
		t.Fatalf("splitSkillFrontmatter(EOF closing ---) = (%q, %q, %v)", fm, rest, ok)
	}
	name, _, ok := parseSkillFrontmatter(s)
	if !ok || name != "a" {
		t.Fatalf("parseSkillFrontmatter = (%q, %v)", name, ok)
	}
	out := string(rewriteSkillFrontmatterName([]byte(s), "new"))
	if out != "---\nname: new\n---" {
		t.Fatalf("rewrite = %q, want %q", out, "---\nname: new\n---")
	}
	if n, _, ok2 := parseSkillFrontmatter(out); !ok2 || n != "new" {
		t.Fatalf("rewritten not re-parseable: (%q, %v)", n, ok2)
	}
}

func TestParseSkillFrontmatterRejectsLeadingSpaceBeforeOpeningDashes(t *testing.T) {
	if _, _, ok := parseSkillFrontmatter(" ---\nname: x\n---\n"); ok {
		t.Fatal("frontmatter with leading space before opening --- must be rejected")
	}
}
