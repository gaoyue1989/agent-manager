package store

import (
	"testing"
	"time"

	"github.com/glebarez/sqlite"
	"gorm.io/gorm"
)

func newSkillSyncMigrateDB(t *testing.T) *gorm.DB {
	t.Helper()
	db, err := gorm.Open(sqlite.Open(":memory:"), &gorm.Config{})
	if err != nil {
		t.Fatal(err)
	}
	if sqlDB, err := db.DB(); err == nil {
		sqlDB.SetMaxOpenConns(1)
	}
	if err := db.AutoMigrate(&OafPackage{}, &ServiceEntity{}, &ServiceEvent{},
		&PlatformConfigEntity{}, &PlatformConfigEvent{},
		&User{}, &Workspace{}, &WorkspaceMember{}, &ApiKey{},
		&ModelConnection{}, &ModelDelivery{},
		&Skill{}, &SkillVersion{}, &SkillRelease{}, &SkillMarketSource{}, &SkillMarketItem{},
		&ExportOrderEntity{}, &ExportPackageMarkEntity{}, &WorkspaceRuntimeDefaultEntity{},
		&NacosSkillSyncConfig{}, &NacosSkillSyncSource{}, &NacosSkillCursor{}, &ServiceSkillBinding{}); err != nil {
		t.Fatal(err)
	}
	return db
}

func insertLegacySkillSyncConfig(t *testing.T, db *gorm.DB, version int64, updatedBy string, updatedAt time.Time) {
	t.Helper()
	err := db.Exec("INSERT INTO nacos_skill_sync_config (id, proxy_base_url, namespace, username, password_cipher, proxy_timeout, version, updated_by, updated_at) VALUES (1, ?, ?, ?, ?, ?, ?, ?, ?)",
		"http://proxy.internal:18080", "public", "reader-ro", "cipher-value", "30s", version, updatedBy, updatedAt).Error
	if err != nil {
		t.Fatal(err)
	}
}

func TestBackfillSkillSyncTargetServicesFromLegacyBindings(t *testing.T) {
	db := newSkillSyncMigrateDB(t)
	stamp := time.Date(2026, 12, 1, 8, 0, 0, 0, time.UTC)
	insertLegacySkillSyncConfig(t, db, 3, "alice", stamp)
	binding := ServiceSkillBinding{ServiceK8sName: "oaf-verify-agent", SkillNamespace: "public", SkillName: "brand-guidelines", VersionPin: "1.0.0", Mode: "apply", Enabled: true}
	if err := db.Create(&binding).Error; err != nil {
		t.Fatal(err)
	}
	if err := Backfill(db, "", ""); err != nil {
		t.Fatalf("backfill: %v", err)
	}
	row := NacosSkillSyncConfig{}
	if err := db.First(&row, 1).Error; err != nil {
		t.Fatal(err)
	}
	if row.TargetServices != `["oaf-verify-agent"]` {
		t.Fatalf("target_services = %q, want [\"oaf-verify-agent\"]", row.TargetServices)
	}
	if row.Version != 3 || row.UpdatedBy != "alice" || !row.UpdatedAt.Equal(stamp) {
		t.Fatalf("row metadata changed: version=%d updatedBy=%q updatedAt=%s", row.Version, row.UpdatedBy, row.UpdatedAt)
	}
}

func TestBackfillSkillSyncTargetServicesIsIdempotent(t *testing.T) {
	db := newSkillSyncMigrateDB(t)
	stamp := time.Date(2026, 12, 1, 8, 0, 0, 0, time.UTC)
	insertLegacySkillSyncConfig(t, db, 3, "alice", stamp)
	bindings := []ServiceSkillBinding{
		{ServiceK8sName: "oaf-b", SkillNamespace: "public", SkillName: "alpha", VersionPin: "1.0.0", Mode: "apply", Enabled: true},
		{ServiceK8sName: "oaf-a", SkillNamespace: "public", SkillName: "alpha", VersionPin: "1.0.0", Mode: "apply", Enabled: true},
		{ServiceK8sName: "oaf-a", SkillNamespace: "public", SkillName: "beta", VersionPin: "1.0.0", Mode: "apply", Enabled: true},
	}
	if err := db.Create(&bindings).Error; err != nil {
		t.Fatal(err)
	}
	if err := Backfill(db, "", ""); err != nil {
		t.Fatalf("first backfill: %v", err)
	}
	before := NacosSkillSyncConfig{}
	if err := db.First(&before, 1).Error; err != nil {
		t.Fatal(err)
	}
	if before.TargetServices != `["oaf-a","oaf-b"]` {
		t.Fatalf("target_services = %q, want sorted distinct [oaf-a oaf-b]", before.TargetServices)
	}
	if err := Backfill(db, "", ""); err != nil {
		t.Fatalf("second backfill: %v", err)
	}
	after := NacosSkillSyncConfig{}
	if err := db.First(&after, 1).Error; err != nil {
		t.Fatal(err)
	}
	if after.TargetServices != before.TargetServices || after.Version != before.Version || !after.UpdatedAt.Equal(before.UpdatedAt) {
		t.Fatalf("second backfill changed row: before=%+v after=%+v", before, after)
	}
}

func TestBackfillSkillSyncTargetServicesSkipsWhenAlreadySet(t *testing.T) {
	db := newSkillSyncMigrateDB(t)
	row := NacosSkillSyncConfig{ID: 1, ProxyBaseURL: "http://proxy.internal:18080", Namespace: "public", Username: "reader-ro", PasswordCipher: "cipher-value", ProxyTimeout: "30s", TargetServices: `["oaf-custom"]`, Version: 4, UpdatedBy: "bob", UpdatedAt: time.Now().UTC()}
	if err := db.Create(&row).Error; err != nil {
		t.Fatal(err)
	}
	binding := ServiceSkillBinding{ServiceK8sName: "oaf-verify-agent", SkillNamespace: "public", SkillName: "brand-guidelines", VersionPin: "1.0.0", Mode: "apply", Enabled: true}
	if err := db.Create(&binding).Error; err != nil {
		t.Fatal(err)
	}
	if err := Backfill(db, "", ""); err != nil {
		t.Fatalf("backfill: %v", err)
	}
	after := NacosSkillSyncConfig{}
	if err := db.First(&after, 1).Error; err != nil {
		t.Fatal(err)
	}
	if after.TargetServices != `["oaf-custom"]` || after.Version != 4 || after.UpdatedBy != "bob" {
		t.Fatalf("row = %+v, want existing target_services preserved", after)
	}
}

func TestBackfillSkillSyncTargetServicesNoopWithoutConfigRow(t *testing.T) {
	db := newSkillSyncMigrateDB(t)
	binding := ServiceSkillBinding{ServiceK8sName: "oaf-verify-agent", SkillNamespace: "public", SkillName: "brand-guidelines", VersionPin: "1.0.0", Mode: "apply", Enabled: true}
	if err := db.Create(&binding).Error; err != nil {
		t.Fatal(err)
	}
	if err := Backfill(db, "", ""); err != nil {
		t.Fatalf("backfill: %v", err)
	}
	var count int64
	if err := db.Model(&NacosSkillSyncConfig{}).Count(&count).Error; err != nil {
		t.Fatal(err)
	}
	if count != 0 {
		t.Fatalf("config rows = %d, want 0", count)
	}
}

func TestBackfillSkillSyncTargetServicesNoopWithoutBindings(t *testing.T) {
	db := newSkillSyncMigrateDB(t)
	insertLegacySkillSyncConfig(t, db, 1, "alice", time.Now().UTC())
	if err := Backfill(db, "", ""); err != nil {
		t.Fatalf("backfill: %v", err)
	}
	row := NacosSkillSyncConfig{}
	if err := db.First(&row, 1).Error; err != nil {
		t.Fatal(err)
	}
	if row.TargetServices != "" {
		t.Fatalf("target_services = %q, want empty string when there are no bindings", row.TargetServices)
	}
	if row.Version != 1 || row.UpdatedBy != "alice" {
		t.Fatalf("row metadata changed: %+v", row)
	}
	var nullCount int64
	if err := db.Model(&NacosSkillSyncConfig{}).Where("target_services IS NULL").Count(&nullCount).Error; err != nil {
		t.Fatal(err)
	}
	if nullCount != 0 {
		t.Fatalf("NULL target_services rows = %d, want normalized to empty string", nullCount)
	}
}

func TestBackfillSkillSyncTargetServicesSkipsMissingConfigTable(t *testing.T) {
	db, err := gorm.Open(sqlite.Open(":memory:"), &gorm.Config{})
	if err != nil {
		t.Fatal(err)
	}
	if sqlDB, err := db.DB(); err == nil {
		sqlDB.SetMaxOpenConns(1)
	}
	if err := db.AutoMigrate(&ServiceEntity{}); err != nil {
		t.Fatal(err)
	}
	if db.Migrator().HasTable(&NacosSkillSyncConfig{}) {
		t.Fatal("fixture must not create nacos_skill_sync_config")
	}
	if err := backfillSkillSyncTargetServices(db); err != nil {
		t.Fatalf("backfill helper: %v", err)
	}
	if db.Migrator().HasTable(&NacosSkillSyncConfig{}) {
		t.Fatal("backfill helper must not create nacos_skill_sync_config")
	}
}
