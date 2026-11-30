package store

import (
	"net/url"
	"strings"
	"testing"
)

func TestNormalizeMySQLDSN(t *testing.T) {
	got := NormalizeMySQLDSN("oaf:pass@tcp(mysql:3306)/oaf_platform?charset=utf8mb4&parseTime=True&loc=Local")
	parts := strings.SplitN(got, "?", 2)
	if len(parts) != 2 {
		t.Fatalf("expected query string, got %q", got)
	}
	q, err := url.ParseQuery(parts[1])
	if err != nil {
		t.Fatalf("parse query: %v", err)
	}
	if q.Get("loc") != "UTC" {
		t.Fatalf("expected loc=UTC, got %q", q.Get("loc"))
	}
	if q.Get("time_zone") != "'+00:00'" {
		t.Fatalf("expected time_zone=+00:00, got %q", q.Get("time_zone"))
	}
	if q.Get("parseTime") != "True" || q.Get("charset") != "utf8mb4" {
		t.Fatalf("unexpected params: %v", q)
	}

	bare := NormalizeMySQLDSN("oaf:pass@tcp(mysql:3306)/oaf_platform")
	if !strings.Contains(bare, "loc=UTC") || !strings.Contains(bare, "parseTime=True") {
		t.Fatalf("expected UTC params on bare DSN, got %q", bare)
	}
}
