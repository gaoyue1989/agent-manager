package store

import (
	"fmt"
	"testing"
	"time"

	"github.com/glebarez/sqlite"
	"gorm.io/gorm"
)

var legacyNacosSkillCursorStates = []string{"pending", "applied", "failed", "upstream_missing", "evicted", "skipped_not_s3"}

func legacyNacosSkillCursorDDL(table string) string {
	return "CREATE TABLE " + table + " (namespace text NOT NULL, skill_name text NOT NULL, target_service text NOT NULL, md5 text, resolved_version text, applied_version text, applied_md5 text, applied_name text, state text, last_error text, updated_at datetime, PRIMARY KEY (namespace, skill_name, target_service))"
}

func newLegacyNacosSkillCursorDB(t *testing.T) *gorm.DB {
	t.Helper()
	db, err := gorm.Open(sqlite.Open(":memory:"), &gorm.Config{})
	if err != nil {
		t.Fatal(err)
	}
	if sqlDB, err := db.DB(); err == nil {
		sqlDB.SetMaxOpenConns(1)
	}
	if err := db.Exec(legacyNacosSkillCursorDDL(nacosSkillCursorTable)).Error; err != nil {
		t.Fatal(err)
	}
	return db
}

func seedLegacyNacosSkillCursors(t *testing.T, db *gorm.DB, total int) []NacosSkillCursor {
	t.Helper()
	stamp := time.Date(2026, 12, 1, 8, 0, 0, 0, time.UTC)
	rows := make([]NacosSkillCursor, 0, total)
	for i := 0; i < total; i++ {
		row := NacosSkillCursor{
			Namespace:       "public",
			SkillName:       fmt.Sprintf("skill-%03d", i),
			TargetService:   fmt.Sprintf("oaf-target-%d", i%3),
			MD5:             fmt.Sprintf("%032x", i),
			ResolvedVersion: "1.0.0",
			AppliedVersion:  fmt.Sprintf("1.0.%d", i),
			AppliedMD5:      fmt.Sprintf("%032x", i+1),
			AppliedName:     fmt.Sprintf("skill-%03d", i),
			State:           legacyNacosSkillCursorStates[i%len(legacyNacosSkillCursorStates)],
			LastError:       fmt.Sprintf("legacy error %d", i),
			UpdatedAt:       stamp.Add(time.Duration(i) * time.Second),
		}
		err := db.Exec("INSERT INTO nacos_skill_cursor (namespace, skill_name, target_service, md5, resolved_version, applied_version, applied_md5, applied_name, state, last_error, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
			row.Namespace, row.SkillName, row.TargetService, row.MD5, row.ResolvedVersion,
			row.AppliedVersion, row.AppliedMD5, row.AppliedName, row.State, row.LastError, row.UpdatedAt).Error
		if err != nil {
			t.Fatal(err)
		}
		rows = append(rows, row)
	}
	return rows
}

func TestReshapeSkillSyncCursorKeyMigratesLegacyRows(t *testing.T) {
	db := newLegacyNacosSkillCursorDB(t)
	seeded := seedLegacyNacosSkillCursors(t, db, 174)
	if err := reshapeSkillSyncCursorKey(db); err != nil {
		t.Fatalf("reshape: %v", err)
	}
	if db.Migrator().HasTable(nacosSkillCursorLegacyTable) {
		t.Fatal("legacy cursor table must be dropped after reshape")
	}
	if !db.Migrator().HasColumn(&NacosSkillCursor{}, "source_id") {
		t.Fatal("source_id column missing after reshape")
	}
	rows := []NacosSkillCursor{}
	if err := db.Order("skill_name asc").Find(&rows).Error; err != nil {
		t.Fatal(err)
	}
	if len(rows) != len(seeded) {
		t.Fatalf("cursor rows = %d, want %d", len(rows), len(seeded))
	}
	for i, row := range rows {
		want := seeded[i]
		if row.SourceID != 1 {
			t.Fatalf("row %d source_id = %d, want 1", i, row.SourceID)
		}
		if row.Namespace != want.Namespace || row.SkillName != want.SkillName ||
			row.TargetService != want.TargetService || row.MD5 != want.MD5 ||
			row.ResolvedVersion != want.ResolvedVersion || row.AppliedVersion != want.AppliedVersion ||
			row.AppliedMD5 != want.AppliedMD5 || row.AppliedName != want.AppliedName ||
			row.State != want.State || row.LastError != want.LastError ||
			!row.UpdatedAt.Equal(want.UpdatedAt) {
			t.Fatalf("row %d = %+v, want %+v", i, row, want)
		}
	}
	sameName := NacosSkillCursor{
		SourceID: 2, Namespace: rows[0].Namespace, SkillName: rows[0].SkillName,
		TargetService: rows[0].TargetService, State: "applied", UpdatedAt: time.Now().UTC(),
	}
	if err := db.Create(&sameName).Error; err != nil {
		t.Fatalf("composite primary key must include source_id: %v", err)
	}
	duplicate := NacosSkillCursor{
		SourceID: 2, Namespace: rows[0].Namespace, SkillName: rows[0].SkillName,
		TargetService: rows[0].TargetService, State: "failed", UpdatedAt: time.Now().UTC(),
	}
	if err := db.Create(&duplicate).Error; err == nil {
		t.Fatal("duplicate (source_id, namespace, skill_name, target_service) must be rejected")
	}
	var count int64
	if err := db.Model(&NacosSkillCursor{}).Count(&count).Error; err != nil {
		t.Fatal(err)
	}
	if count != int64(len(seeded)+1) {
		t.Fatalf("cursor rows = %d, want %d", count, len(seeded)+1)
	}
}

func TestReshapeSkillSyncCursorKeyIsIdempotent(t *testing.T) {
	db := newLegacyNacosSkillCursorDB(t)
	seedLegacyNacosSkillCursors(t, db, 20)
	if err := reshapeSkillSyncCursorKey(db); err != nil {
		t.Fatalf("first reshape: %v", err)
	}
	before := []NacosSkillCursor{}
	if err := db.Order("skill_name asc").Find(&before).Error; err != nil {
		t.Fatal(err)
	}
	if err := reshapeSkillSyncCursorKey(db); err != nil {
		t.Fatalf("second reshape: %v", err)
	}
	after := []NacosSkillCursor{}
	if err := db.Order("skill_name asc").Find(&after).Error; err != nil {
		t.Fatal(err)
	}
	if len(after) != len(before) {
		t.Fatalf("second reshape changed row count: %d -> %d", len(before), len(after))
	}
	for i := range before {
		if before[i].SourceID != after[i].SourceID || before[i].Namespace != after[i].Namespace ||
			before[i].SkillName != after[i].SkillName || before[i].TargetService != after[i].TargetService ||
			before[i].State != after[i].State || before[i].LastError != after[i].LastError ||
			!before[i].UpdatedAt.Equal(after[i].UpdatedAt) {
			t.Fatalf("second reshape changed row %d: %+v -> %+v", i, before[i], after[i])
		}
	}
	if db.Migrator().HasTable(nacosSkillCursorLegacyTable) {
		t.Fatal("second reshape must not leave a legacy table")
	}
}

func TestReshapeSkillSyncCursorKeyRecoversFromRenamedLegacyTable(t *testing.T) {
	db := newLegacyNacosSkillCursorDB(t)
	seedLegacyNacosSkillCursors(t, db, 6)
	if err := db.Exec("ALTER TABLE nacos_skill_cursor RENAME TO nacos_skill_cursor_legacy").Error; err != nil {
		t.Fatal(err)
	}
	if err := reshapeSkillSyncCursorKey(db); err != nil {
		t.Fatalf("reshape: %v", err)
	}
	if db.Migrator().HasTable(nacosSkillCursorLegacyTable) {
		t.Fatal("legacy table must be dropped after recovery")
	}
	rows := []NacosSkillCursor{}
	if err := db.Find(&rows).Error; err != nil {
		t.Fatal(err)
	}
	if len(rows) != 6 {
		t.Fatalf("rows = %d, want 6 recovered rows", len(rows))
	}
	for _, row := range rows {
		if row.SourceID != 1 {
			t.Fatalf("recovered row source_id = %d, want 1", row.SourceID)
		}
	}
}

func TestReshapeSkillSyncCursorKeyDropsStaleLegacyTableWhenShapeIsCurrent(t *testing.T) {
	db := newSkillSyncMigrateDB(t)
	row := NacosSkillCursor{SourceID: 1, Namespace: "public", SkillName: "alpha", TargetService: "oaf-demo", State: "applied", UpdatedAt: time.Now().UTC()}
	if err := db.Create(&row).Error; err != nil {
		t.Fatal(err)
	}
	if err := db.Exec(legacyNacosSkillCursorDDL(nacosSkillCursorLegacyTable)).Error; err != nil {
		t.Fatal(err)
	}
	stale := NacosSkillCursor{Namespace: "public", SkillName: "stale", TargetService: "oaf-demo", State: "applied", UpdatedAt: time.Now().UTC()}
	if err := db.Exec("INSERT INTO nacos_skill_cursor_legacy (namespace, skill_name, target_service, state, updated_at) VALUES (?, ?, ?, ?, ?)",
		stale.Namespace, stale.SkillName, stale.TargetService, stale.State, stale.UpdatedAt).Error; err != nil {
		t.Fatal(err)
	}
	if err := reshapeSkillSyncCursorKey(db); err != nil {
		t.Fatalf("reshape: %v", err)
	}
	if db.Migrator().HasTable(nacosSkillCursorLegacyTable) {
		t.Fatal("stale legacy table must be dropped when the live table is already reshaped")
	}
	rows := []NacosSkillCursor{}
	if err := db.Find(&rows).Error; err != nil {
		t.Fatal(err)
	}
	if len(rows) != 1 || rows[0].SkillName != "alpha" || rows[0].SourceID != 1 {
		t.Fatalf("live rows = %+v, want the already reshaped row preserved", rows)
	}
}

func TestReshapeSkillSyncCursorKeySkipsFreshDatabase(t *testing.T) {
	db, err := gorm.Open(sqlite.Open(":memory:"), &gorm.Config{})
	if err != nil {
		t.Fatal(err)
	}
	if sqlDB, err := db.DB(); err == nil {
		sqlDB.SetMaxOpenConns(1)
	}
	if err := reshapeSkillSyncCursorKey(db); err != nil {
		t.Fatalf("reshape on empty database: %v", err)
	}
	if db.Migrator().HasTable(&NacosSkillCursor{}) {
		t.Fatal("reshape must not create nacos_skill_cursor on a fresh database")
	}
	if err := db.AutoMigrate(&NacosSkillCursor{}); err != nil {
		t.Fatal(err)
	}
	if !db.Migrator().HasColumn(&NacosSkillCursor{}, "source_id") {
		t.Fatal("AutoMigrate must create source_id on a fresh database")
	}
	first := NacosSkillCursor{SourceID: 1, Namespace: "public", SkillName: "alpha", TargetService: "oaf-demo", State: "applied", UpdatedAt: time.Now().UTC()}
	if err := db.Create(&first).Error; err != nil {
		t.Fatal(err)
	}
	second := NacosSkillCursor{SourceID: 2, Namespace: "public", SkillName: "alpha", TargetService: "oaf-demo", State: "applied", UpdatedAt: time.Now().UTC()}
	if err := db.Create(&second).Error; err != nil {
		t.Fatalf("fresh schema must allow the same cursor key on another source: %v", err)
	}
}

func TestImportLegacySkillSyncSourceCreatesFirstSource(t *testing.T) {
	db := newSkillSyncMigrateDB(t)
	stamp := time.Date(2026, 12, 1, 8, 0, 0, 0, time.UTC)
	insertLegacySkillSyncConfig(t, db, 3, "alice", stamp)
	if err := db.Model(&NacosSkillSyncConfig{}).Where("id = ?", 1).
		UpdateColumn("target_services", `["oaf-demo"]`).Error; err != nil {
		t.Fatal(err)
	}
	if err := importLegacySkillSyncSource(db); err != nil {
		t.Fatalf("import: %v", err)
	}
	sources := []NacosSkillSyncSource{}
	if err := db.Order("id asc").Find(&sources).Error; err != nil {
		t.Fatal(err)
	}
	if len(sources) != 1 {
		t.Fatalf("sources = %d, want 1", len(sources))
	}
	source := sources[0]
	if source.ID != 1 || source.SortOrder != 0 {
		t.Fatalf("source = %+v, want id=1 sortOrder=0", source)
	}
	if source.ProxyBaseURL != "http://proxy.internal:18080" || source.Namespace != "public" ||
		source.Username != "reader-ro" || source.PasswordCipher != "cipher-value" ||
		source.ProxyTimeout != "30s" {
		t.Fatalf("source = %+v, want legacy config columns", source)
	}
	if !source.CreatedAt.Equal(stamp) || !source.UpdatedAt.Equal(stamp) {
		t.Fatalf("source timestamps = %s/%s, want %s", source.CreatedAt, source.UpdatedAt, stamp)
	}
	cfg := NacosSkillSyncConfig{}
	if err := db.First(&cfg, 1).Error; err != nil {
		t.Fatal(err)
	}
	if cfg.TargetServices != `["oaf-demo"]` || cfg.Version != 3 || cfg.UpdatedBy != "alice" || !cfg.UpdatedAt.Equal(stamp) {
		t.Fatalf("config row changed: %+v", cfg)
	}
	if err := importLegacySkillSyncSource(db); err != nil {
		t.Fatalf("second import: %v", err)
	}
	var count int64
	if err := db.Model(&NacosSkillSyncSource{}).Count(&count).Error; err != nil {
		t.Fatal(err)
	}
	if count != 1 {
		t.Fatalf("sources after second import = %d, want 1", count)
	}
}

func TestImportLegacySkillSyncSourceSkipsWhenSourceExists(t *testing.T) {
	db := newSkillSyncMigrateDB(t)
	insertLegacySkillSyncConfig(t, db, 3, "alice", time.Now().UTC())
	existing := NacosSkillSyncSource{ID: 5, SortOrder: 0, ProxyBaseURL: "http://other.internal:18080", Namespace: "team-a", Username: "other-ro", PasswordCipher: "other-cipher", ProxyTimeout: "45s"}
	if err := db.Create(&existing).Error; err != nil {
		t.Fatal(err)
	}
	if err := importLegacySkillSyncSource(db); err != nil {
		t.Fatalf("import: %v", err)
	}
	sources := []NacosSkillSyncSource{}
	if err := db.Order("id asc").Find(&sources).Error; err != nil {
		t.Fatal(err)
	}
	if len(sources) != 1 || sources[0].ID != 5 || sources[0].ProxyBaseURL != "http://other.internal:18080" {
		t.Fatalf("sources = %+v, want the existing row untouched", sources)
	}
}

func TestImportLegacySkillSyncSourceSkipsIncompleteLegacyConfig(t *testing.T) {
	cases := []struct {
		name   string
		mutate func(*NacosSkillSyncConfig)
	}{
		{"missing_proxy_base_url", func(row *NacosSkillSyncConfig) { row.ProxyBaseURL = "" }},
		{"missing_username", func(row *NacosSkillSyncConfig) { row.Username = "" }},
		{"missing_password_cipher", func(row *NacosSkillSyncConfig) { row.PasswordCipher = "" }},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			db := newSkillSyncMigrateDB(t)
			row := NacosSkillSyncConfig{ID: 1, ProxyBaseURL: "http://proxy.internal:18080", Namespace: "public", Username: "reader-ro", PasswordCipher: "cipher-value", ProxyTimeout: "30s", TargetServices: `["oaf-demo"]`, Version: 2, UpdatedBy: "alice", UpdatedAt: time.Now().UTC()}
			tc.mutate(&row)
			if err := db.Create(&row).Error; err != nil {
				t.Fatal(err)
			}
			if err := importLegacySkillSyncSource(db); err != nil {
				t.Fatalf("import: %v", err)
			}
			var count int64
			if err := db.Model(&NacosSkillSyncSource{}).Count(&count).Error; err != nil {
				t.Fatal(err)
			}
			if count != 0 {
				t.Fatalf("sources = %d, want 0 for incomplete legacy config", count)
			}
		})
	}
}

func TestImportLegacySkillSyncSourceSkipsWithoutConfigRow(t *testing.T) {
	db := newSkillSyncMigrateDB(t)
	if err := importLegacySkillSyncSource(db); err != nil {
		t.Fatalf("import: %v", err)
	}
	var count int64
	if err := db.Model(&NacosSkillSyncSource{}).Count(&count).Error; err != nil {
		t.Fatal(err)
	}
	if count != 0 {
		t.Fatalf("sources = %d, want 0 without a config row", count)
	}
}

func TestImportLegacySkillSyncSourceSkipsWithoutSourceTable(t *testing.T) {
	db, err := gorm.Open(sqlite.Open(":memory:"), &gorm.Config{})
	if err != nil {
		t.Fatal(err)
	}
	if sqlDB, err := db.DB(); err == nil {
		sqlDB.SetMaxOpenConns(1)
	}
	if err := db.AutoMigrate(&NacosSkillSyncConfig{}); err != nil {
		t.Fatal(err)
	}
	if db.Migrator().HasTable(&NacosSkillSyncSource{}) {
		t.Fatal("fixture must not create nacos_skill_sync_source")
	}
	if err := importLegacySkillSyncSource(db); err != nil {
		t.Fatalf("import helper: %v", err)
	}
	if db.Migrator().HasTable(&NacosSkillSyncSource{}) {
		t.Fatal("import helper must not create nacos_skill_sync_source")
	}
}

func TestBackfillImportsLegacySkillSyncSource(t *testing.T) {
	db := newSkillSyncMigrateDB(t)
	insertLegacySkillSyncConfig(t, db, 3, "alice", time.Date(2026, 12, 1, 8, 0, 0, 0, time.UTC))
	if err := Backfill(db, "", ""); err != nil {
		t.Fatalf("backfill: %v", err)
	}
	sources := []NacosSkillSyncSource{}
	if err := db.Order("id asc").Find(&sources).Error; err != nil {
		t.Fatal(err)
	}
	if len(sources) != 1 || sources[0].ID != 1 || sources[0].Username != "reader-ro" {
		t.Fatalf("sources = %+v, want backfilled id=1 source", sources)
	}
	if err := Backfill(db, "", ""); err != nil {
		t.Fatalf("second backfill: %v", err)
	}
	var count int64
	if err := db.Model(&NacosSkillSyncSource{}).Count(&count).Error; err != nil {
		t.Fatal(err)
	}
	if count != 1 {
		t.Fatalf("sources after second backfill = %d, want 1", count)
	}
}
