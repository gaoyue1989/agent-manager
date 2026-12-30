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

func TestReshapeSkillSyncCursorKeyRecoversLegacyRowsWhenShapeIsCurrent(t *testing.T) {
	db := newSkillSyncMigrateDB(t)
	row := NacosSkillCursor{SourceID: 1, Namespace: "public", SkillName: "alpha", TargetService: "oaf-demo", State: "applied", UpdatedAt: time.Now().UTC()}
	if err := db.Create(&row).Error; err != nil {
		t.Fatal(err)
	}
	if err := db.Exec(legacyNacosSkillCursorDDL(nacosSkillCursorLegacyTable)).Error; err != nil {
		t.Fatal(err)
	}
	leftover := NacosSkillCursor{Namespace: "public", SkillName: "leftover", TargetService: "oaf-demo", State: "applied", UpdatedAt: time.Now().UTC()}
	if err := db.Exec("INSERT INTO nacos_skill_cursor_legacy (namespace, skill_name, target_service, state, updated_at) VALUES (?, ?, ?, ?, ?)",
		leftover.Namespace, leftover.SkillName, leftover.TargetService, leftover.State, leftover.UpdatedAt).Error; err != nil {
		t.Fatal(err)
	}
	if err := reshapeSkillSyncCursorKey(db); err != nil {
		t.Fatalf("reshape: %v", err)
	}
	if db.Migrator().HasTable(nacosSkillCursorLegacyTable) {
		t.Fatal("legacy table must be dropped after the leftover rows are copied")
	}
	rows := []NacosSkillCursor{}
	if err := db.Order("skill_name asc").Find(&rows).Error; err != nil {
		t.Fatal(err)
	}
	if len(rows) != 2 || rows[0].SkillName != "alpha" || rows[1].SkillName != "leftover" || rows[1].SourceID != 1 {
		t.Fatalf("live rows = %+v, want the existing row plus the recovered leftover", rows)
	}
}

func TestReshapeSkillSyncCursorKeyResumesInterruptedCopy(t *testing.T) {
	db := newLegacyNacosSkillCursorDB(t)
	seeded := seedLegacyNacosSkillCursors(t, db, 10)
	if err := db.Exec("ALTER TABLE nacos_skill_cursor RENAME TO nacos_skill_cursor_legacy").Error; err != nil {
		t.Fatal(err)
	}
	if err := db.Migrator().CreateTable(&NacosSkillCursor{}); err != nil {
		t.Fatal(err)
	}
	partial := seeded[0]
	if err := db.Exec("INSERT INTO nacos_skill_cursor (source_id, namespace, skill_name, target_service, md5, resolved_version, applied_version, applied_md5, applied_name, state, last_error, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
		1, partial.Namespace, partial.SkillName, partial.TargetService, partial.MD5, partial.ResolvedVersion,
		partial.AppliedVersion, partial.AppliedMD5, partial.AppliedName, partial.State, partial.LastError, partial.UpdatedAt).Error; err != nil {
		t.Fatal(err)
	}
	if err := reshapeSkillSyncCursorKey(db); err != nil {
		t.Fatalf("reshape: %v", err)
	}
	if db.Migrator().HasTable(nacosSkillCursorLegacyTable) {
		t.Fatal("legacy table must be dropped after recovery")
	}
	rows := []NacosSkillCursor{}
	if err := db.Order("skill_name asc").Find(&rows).Error; err != nil {
		t.Fatal(err)
	}
	if len(rows) != len(seeded) {
		t.Fatalf("rows = %d, want all %d rows recovered after an interrupted copy", len(rows), len(seeded))
	}
	for _, row := range rows {
		if row.SourceID != 1 {
			t.Fatalf("recovered row source_id = %d, want 1", row.SourceID)
		}
	}
	if err := reshapeSkillSyncCursorKey(db); err != nil {
		t.Fatalf("second reshape: %v", err)
	}
	again := []NacosSkillCursor{}
	if err := db.Find(&again).Error; err != nil {
		t.Fatal(err)
	}
	if len(again) != len(seeded) {
		t.Fatalf("second reshape changed row count: %d -> %d", len(seeded), len(again))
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
	if source.TargetServices != `["oaf-demo"]` {
		t.Fatalf("source target_services = %q, want [\"oaf-demo\"]", source.TargetServices)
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
	if sources[0].TargetServices != "[]" {
		t.Fatalf("source target_services = %q, want [] when legacy config has no targets", sources[0].TargetServices)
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

func insertRawSkillSyncSourceRow(t *testing.T, db *gorm.DB, id uint, sortOrder int, targetServices interface{}, updatedAt time.Time) {
	t.Helper()
	err := db.Exec("INSERT INTO nacos_skill_sync_source (id, sort_order, proxy_base_url, namespace, username, password_cipher, proxy_timeout, target_services, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
		id, sortOrder, fmt.Sprintf("http://proxy-%d.internal:18080", id), fmt.Sprintf("ns-%d", id),
		fmt.Sprintf("reader-%d", id), "cipher-value", "30s", targetServices, updatedAt, updatedAt).Error
	if err != nil {
		t.Fatal(err)
	}
}

func TestBackfillSkillSyncSourceTargetServicesFromNullRows(t *testing.T) {
	db := newSkillSyncMigrateDB(t)
	stamp := time.Date(2026, 12, 1, 8, 0, 0, 0, time.UTC)
	parent := NacosSkillSyncConfig{ID: 1, ProxyBaseURL: "http://proxy.internal:18080", Namespace: "public", Username: "reader-ro", PasswordCipher: "cipher-value", ProxyTimeout: "30s", TargetServices: `["oaf-a","oaf-b"]`, Version: 5, UpdatedBy: "alice", UpdatedAt: stamp}
	if err := db.Create(&parent).Error; err != nil {
		t.Fatal(err)
	}
	insertRawSkillSyncSourceRow(t, db, 10, 1, nil, stamp)
	insertRawSkillSyncSourceRow(t, db, 20, 0, nil, stamp)
	if err := backfillSkillSyncSourceTargetServices(db); err != nil {
		t.Fatalf("backfill: %v", err)
	}
	rows := []NacosSkillSyncSource{}
	if err := db.Order("sort_order asc, id asc").Find(&rows).Error; err != nil {
		t.Fatal(err)
	}
	if len(rows) != 2 {
		t.Fatalf("sources = %d, want 2", len(rows))
	}
	if rows[0].ID != 20 || rows[0].TargetServices != `["oaf-a","oaf-b"]` {
		t.Fatalf("first source = %+v, want id 20 with parent targets", rows[0])
	}
	if rows[1].ID != 10 || rows[1].TargetServices != "[]" {
		t.Fatalf("second source = %+v, want id 10 with []", rows[1])
	}
	for _, row := range rows {
		if !row.UpdatedAt.Equal(stamp) {
			t.Fatalf("source %d updated_at = %s, want %s untouched", row.ID, row.UpdatedAt, stamp)
		}
	}
	var nullCount int64
	if err := db.Model(&NacosSkillSyncSource{}).Where("target_services IS NULL").Count(&nullCount).Error; err != nil {
		t.Fatal(err)
	}
	if nullCount != 0 {
		t.Fatalf("NULL target_services rows = %d, want 0", nullCount)
	}
	if err := db.Model(&NacosSkillSyncSource{}).Where("id = ?", 10).
		UpdateColumn("target_services", `["oaf-sentinel"]`).Error; err != nil {
		t.Fatal(err)
	}
	if err := backfillSkillSyncSourceTargetServices(db); err != nil {
		t.Fatalf("second backfill: %v", err)
	}
	after := []NacosSkillSyncSource{}
	if err := db.Order("sort_order asc, id asc").Find(&after).Error; err != nil {
		t.Fatal(err)
	}
	if after[0].ID != 20 || after[0].TargetServices != `["oaf-a","oaf-b"]` || after[1].ID != 10 || after[1].TargetServices != `["oaf-sentinel"]` {
		t.Fatalf("second backfill wrote rows: %+v", after)
	}
	for _, row := range after {
		if !row.UpdatedAt.Equal(stamp) {
			t.Fatalf("second backfill updated source %d updated_at = %s, want %s", row.ID, row.UpdatedAt, stamp)
		}
	}
}

func TestBackfillSkillSyncSourceTargetServicesKeepsExplicitValues(t *testing.T) {
	db := newSkillSyncMigrateDB(t)
	stamp := time.Date(2026, 12, 1, 8, 0, 0, 0, time.UTC)
	parent := NacosSkillSyncConfig{ID: 1, ProxyBaseURL: "http://proxy.internal:18080", Namespace: "public", Username: "reader-ro", PasswordCipher: "cipher-value", ProxyTimeout: "30s", TargetServices: `["oaf-a"]`, Version: 5, UpdatedBy: "alice", UpdatedAt: stamp}
	if err := db.Create(&parent).Error; err != nil {
		t.Fatal(err)
	}
	insertRawSkillSyncSourceRow(t, db, 1, 0, "[]", stamp)
	insertRawSkillSyncSourceRow(t, db, 2, 1, "", stamp)
	insertRawSkillSyncSourceRow(t, db, 3, 2, `["oaf-keep"]`, stamp)
	if err := backfillSkillSyncSourceTargetServices(db); err != nil {
		t.Fatalf("backfill: %v", err)
	}
	rows := []NacosSkillSyncSource{}
	if err := db.Order("sort_order asc, id asc").Find(&rows).Error; err != nil {
		t.Fatal(err)
	}
	if len(rows) != 3 {
		t.Fatalf("sources = %d, want 3", len(rows))
	}
	if rows[0].TargetServices != "[]" || rows[1].TargetServices != "" || rows[2].TargetServices != `["oaf-keep"]` {
		t.Fatalf("explicit target_services overwritten: %q/%q/%q", rows[0].TargetServices, rows[1].TargetServices, rows[2].TargetServices)
	}
	for _, row := range rows {
		if !row.UpdatedAt.Equal(stamp) {
			t.Fatalf("source %d updated_at = %s, want %s untouched", row.ID, row.UpdatedAt, stamp)
		}
	}
	after := NacosSkillSyncConfig{}
	if err := db.First(&after, 1).Error; err != nil {
		t.Fatal(err)
	}
	if after.TargetServices != `["oaf-a"]` || after.Version != 5 || after.UpdatedBy != "alice" || !after.UpdatedAt.Equal(stamp) {
		t.Fatalf("parent row changed: %+v", after)
	}
}

func TestBackfillSkillSyncSourceTargetServicesSkipsMissingSourceTable(t *testing.T) {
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
	if err := backfillSkillSyncSourceTargetServices(db); err != nil {
		t.Fatalf("backfill helper: %v", err)
	}
	if db.Migrator().HasTable(&NacosSkillSyncSource{}) {
		t.Fatal("backfill helper must not create nacos_skill_sync_source")
	}
}

func TestBackfillThroughBackfillFillsNullSourceTargetServices(t *testing.T) {
	db := newSkillSyncMigrateDB(t)
	stamp := time.Date(2026, 12, 1, 8, 0, 0, 0, time.UTC)
	parent := NacosSkillSyncConfig{ID: 1, ProxyBaseURL: "http://proxy.internal:18080", Namespace: "public", Username: "reader-ro", PasswordCipher: "cipher-value", ProxyTimeout: "30s", TargetServices: `["oaf-a","oaf-b"]`, Version: 5, UpdatedBy: "alice", UpdatedAt: stamp}
	if err := db.Create(&parent).Error; err != nil {
		t.Fatal(err)
	}
	insertRawSkillSyncSourceRow(t, db, 1, 0, nil, stamp)
	insertRawSkillSyncSourceRow(t, db, 2, 1, nil, stamp)
	if err := Backfill(db, "", ""); err != nil {
		t.Fatalf("backfill: %v", err)
	}
	rows := []NacosSkillSyncSource{}
	if err := db.Order("sort_order asc, id asc").Find(&rows).Error; err != nil {
		t.Fatal(err)
	}
	if len(rows) != 2 {
		t.Fatalf("sources = %d, want 2", len(rows))
	}
	if rows[0].ID != 1 || rows[0].TargetServices != `["oaf-a","oaf-b"]` {
		t.Fatalf("source[0] = %+v, want parent targets", rows[0])
	}
	if rows[1].ID != 2 || rows[1].TargetServices != "[]" {
		t.Fatalf("source[1] = %+v, want []", rows[1])
	}
	if !rows[0].UpdatedAt.Equal(stamp) || !rows[1].UpdatedAt.Equal(stamp) {
		t.Fatalf("source updated_at changed: %s/%s, want %s", rows[0].UpdatedAt, rows[1].UpdatedAt, stamp)
	}
}
