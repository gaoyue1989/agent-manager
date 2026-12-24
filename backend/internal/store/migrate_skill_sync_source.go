package store

import (
	"encoding/json"
	"errors"
	"log"
	"strings"

	"gorm.io/gorm"
	"gorm.io/gorm/clause"
)

const (
	nacosSkillCursorTable       = "nacos_skill_cursor"
	nacosSkillCursorLegacyTable = "nacos_skill_cursor_legacy"
	nacosSkillCursorStateIndex  = "idx_cursor_state"
	legacySkillSyncSourceID     = uint(1)
	nacosSkillCursorCopySQL     = "INSERT INTO nacos_skill_cursor (source_id, namespace, skill_name, target_service, md5, resolved_version, applied_version, applied_md5, applied_name, state, last_error, updated_at) SELECT 1, l.namespace, l.skill_name, l.target_service, l.md5, l.resolved_version, l.applied_version, l.applied_md5, l.applied_name, l.state, l.last_error, l.updated_at FROM nacos_skill_cursor_legacy l WHERE NOT EXISTS (SELECT 1 FROM nacos_skill_cursor c WHERE c.source_id = 1 AND c.namespace = l.namespace AND c.skill_name = l.skill_name AND c.target_service = l.target_service)"
)

func reshapeSkillSyncCursorKey(db *gorm.DB) error {
	migrator := db.Migrator()
	current := &NacosSkillCursor{}
	if migrator.HasTable(current) && migrator.HasColumn(current, "source_id") {
		return finishLegacyNacosSkillCursorMigration(db)
	}
	if migrator.HasTable(nacosSkillCursorLegacyTable) && !migrator.HasTable(current) {
		if err := migrator.RenameTable(nacosSkillCursorLegacyTable, nacosSkillCursorTable); err != nil {
			return err
		}
	}
	if migrator.HasTable(nacosSkillCursorLegacyTable) && migrator.HasTable(current) {
		if err := migrator.DropTable(nacosSkillCursorLegacyTable); err != nil {
			return err
		}
	}
	if !migrator.HasTable(current) {
		return nil
	}
	if err := migrator.RenameTable(nacosSkillCursorTable, nacosSkillCursorLegacyTable); err != nil {
		return err
	}
	if err := releaseNacosSkillCursorStateIndex(db); err != nil {
		return err
	}
	if err := migrator.CreateTable(current); err != nil {
		return err
	}
	if err := db.Exec(nacosSkillCursorCopySQL).Error; err != nil {
		return err
	}
	return migrator.DropTable(nacosSkillCursorLegacyTable)
}

func finishLegacyNacosSkillCursorMigration(db *gorm.DB) error {
	if !db.Migrator().HasTable(nacosSkillCursorLegacyTable) {
		return nil
	}
	if err := db.Exec(nacosSkillCursorCopySQL).Error; err != nil {
		return err
	}
	return db.Migrator().DropTable(nacosSkillCursorLegacyTable)
}

func releaseNacosSkillCursorStateIndex(db *gorm.DB) error {
	if db.Dialector.Name() != "sqlite" {
		return nil
	}
	return db.Exec("DROP INDEX IF EXISTS ?", clause.Column{Name: nacosSkillCursorStateIndex}).Error
}

func importLegacySkillSyncSource(tx *gorm.DB) error {
	if !tx.Migrator().HasTable(&NacosSkillSyncSource{}) {
		return nil
	}
	var existing int64
	if err := tx.Model(&NacosSkillSyncSource{}).Count(&existing).Error; err != nil {
		return err
	}
	if existing > 0 {
		return nil
	}
	cfg := NacosSkillSyncConfig{}
	if err := tx.Where("id = ?", legacySkillSyncSourceID).Take(&cfg).Error; err != nil {
		if errors.Is(err, gorm.ErrRecordNotFound) {
			return nil
		}
		return err
	}
	if cfg.ProxyBaseURL == "" || cfg.Username == "" || cfg.PasswordCipher == "" {
		return nil
	}
	targetServices := strings.TrimSpace(cfg.TargetServices)
	if targetServices == "" {
		targetServices = "[]"
	}
	source := NacosSkillSyncSource{
		ID:             legacySkillSyncSourceID,
		SortOrder:      0,
		ProxyBaseURL:   cfg.ProxyBaseURL,
		Namespace:      cfg.Namespace,
		Username:       cfg.Username,
		PasswordCipher: cfg.PasswordCipher,
		ProxyTimeout:   cfg.ProxyTimeout,
		TargetServices: targetServices,
		CreatedAt:      cfg.UpdatedAt,
		UpdatedAt:      cfg.UpdatedAt,
	}
	return tx.Create(&source).Error
}

func parseSkillSyncTargetServicesJSON(raw string) []string {
	trimmed := strings.TrimSpace(raw)
	if trimmed == "" {
		return []string{}
	}
	parsed := []string{}
	if err := json.Unmarshal([]byte(trimmed), &parsed); err != nil {
		return []string{}
	}
	if parsed == nil {
		return []string{}
	}
	return parsed
}

func encodeSkillSyncTargetServices(names []string) string {
	if names == nil {
		names = []string{}
	}
	encoded, err := json.Marshal(names)
	if err != nil {
		return "[]"
	}
	return string(encoded)
}

func backfillSkillSyncSourceTargetServices(tx *gorm.DB) error {
	if !tx.Migrator().HasTable(&NacosSkillSyncSource{}) {
		return nil
	}
	if !tx.Migrator().HasColumn(&NacosSkillSyncSource{}, "target_services") {
		return nil
	}
	var nullCount int64
	if err := tx.Model(&NacosSkillSyncSource{}).
		Where("target_services IS NULL").
		Count(&nullCount).Error; err != nil {
		return err
	}
	if nullCount == 0 {
		return nil
	}
	parentTargets := []string{}
	var cfg NacosSkillSyncConfig
	err := tx.Select("id, target_services").Where("id = ?", legacySkillSyncSourceID).Take(&cfg).Error
	if err != nil {
		if !errors.Is(err, gorm.ErrRecordNotFound) {
			return err
		}
	} else {
		parentTargets = parseSkillSyncTargetServicesJSON(cfg.TargetServices)
	}
	rows := []NacosSkillSyncSource{}
	if err := tx.Order("sort_order asc, id asc").Find(&rows).Error; err != nil {
		return err
	}
	if len(rows) == 0 {
		return nil
	}
	firstJSON := encodeSkillSyncTargetServices(parentTargets)
	for index, row := range rows {
		value := "[]"
		if index == 0 {
			value = firstJSON
		}
		if err := tx.Model(&NacosSkillSyncSource{}).Where("id = ?", row.ID).
			UpdateColumn("target_services", value).Error; err != nil {
			return err
		}
	}
	log.Printf("[migrate] skill-sync source target_services backfilled: first source id=%d targets=%v other sources=%d",
		rows[0].ID, parentTargets, len(rows)-1)
	return nil
}
