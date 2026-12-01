package store

import (
	"testing"
	"time"

	mysqldriver "github.com/go-sql-driver/mysql"
)

func TestNormalizeMySQLDSN(t *testing.T) {
	got, err := NormalizeMySQLDSN("oaf:pass@tcp(mysql:3306)/oaf_platform?charset=utf8mb4&parseTime=True&loc=Local")
	if err != nil {
		t.Fatalf("unexpected err: %v", err)
	}
	cfg, err := mysqldriver.ParseDSN(got)
	if err != nil {
		t.Fatalf("parse normalized dsn: %v", err)
	}
	if cfg.Loc != time.UTC || !cfg.ParseTime {
		t.Fatalf("expected UTC and parseTime=true, got loc=%v parseTime=%v", cfg.Loc, cfg.ParseTime)
	}
	if cfg.Params["time_zone"] != "'+00:00'" || cfg.Params["charset"] != "utf8mb4" {
		t.Fatalf("unexpected params: %v", cfg.Params)
	}

	bare, err := NormalizeMySQLDSN("oaf:pass@tcp(mysql:3306)/oaf_platform")
	if err != nil {
		t.Fatalf("unexpected err on bare DSN: %v", err)
	}
	bareCfg, err := mysqldriver.ParseDSN(bare)
	if err != nil {
		t.Fatalf("parse bare normalized dsn: %v", err)
	}
	if bareCfg.Loc != time.UTC || !bareCfg.ParseTime || bareCfg.Params["time_zone"] != "'+00:00'" {
		t.Fatalf("expected UTC params on bare DSN, got %q", bare)
	}

	withQuestionMark, err := NormalizeMySQLDSN("oaf:p?ss@tcp(mysql:3306)/oaf_platform?charset=utf8mb4&tls=true")
	if err != nil {
		t.Fatalf("password with question mark failed: %v", err)
	}
	qmCfg, err := mysqldriver.ParseDSN(withQuestionMark)
	if err != nil {
		t.Fatalf("parse normalized question-mark dsn: %v", err)
	}
	if qmCfg.Passwd != "p?ss" || qmCfg.DBName != "oaf_platform" || qmCfg.TLSConfig != "true" || qmCfg.Params["charset"] != "utf8mb4" {
		t.Fatalf("unexpected parsed config for question-mark password: %+v", qmCfg)
	}

	if _, err := NormalizeMySQLDSN("oaf:pass@tcp(mysql:3306)/oaf_platform?charset=utf8mb4&tls=true&x=%zz"); err == nil {
		t.Fatal("expected error for invalid URL escape in DSN params")
	}
}
