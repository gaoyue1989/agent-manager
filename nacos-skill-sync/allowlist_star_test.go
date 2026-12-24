package main

import "testing"

func TestParseAllowlistRejectsStarStarEntry(t *testing.T) {
	if entries, err := parseAllowlist("*/*"); err == nil {
		t.Fatalf("entry */* accepted as %v, want error", entries)
	}
	if entries, err := parseAllowlist("oaf-demo/*,*/*"); err == nil {
		t.Fatalf("mixed entry with */* accepted as %v, want error", entries)
	}
	if entries, err := parseAllowlist("oaf-demo/*, *"); err != nil || len(entries) != 2 {
		t.Fatalf("valid entries = %v err = %v, want accepted", entries, err)
	}
}
