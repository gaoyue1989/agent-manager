package store

import (
	"fmt"
	"time"

	mysqldriver "github.com/go-sql-driver/mysql"
	"gorm.io/driver/mysql"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

func NormalizeMySQLDSN(dsn string) (string, error) {
	if dsn == "" {
		return "", nil
	}
	cfg, err := mysqldriver.ParseDSN(dsn)
	if err != nil {
		return "", fmt.Errorf("parse mysql dsn: %w", err)
	}
	cfg.ParseTime = true
	cfg.Loc = time.UTC
	if cfg.Params == nil {
		cfg.Params = map[string]string{}
	}
	cfg.Params["time_zone"] = "'+00:00'"
	return cfg.FormatDSN(), nil
}

// Open 连接 MySQL 并自动迁移全部表。
func Open(dsn string) (*gorm.DB, error) {
	normalized, err := NormalizeMySQLDSN(dsn)
	if err != nil {
		return nil, err
	}
	db, err := gorm.Open(mysql.Open(normalized), &gorm.Config{
		Logger:  logger.Default.LogMode(logger.Warn),
		NowFunc: func() time.Time { return time.Now().UTC() },
	})
	if err != nil {
		return nil, err
	}
	// (slug, version) 唯一索引的存量重复行归一（issue #172）必须先于 AutoMigrate：
	// 重复行会让索引创建失败启动即挂；幂等，无重复行零写入
	if err := dedupPackageVersions(db); err != nil {
		return nil, fmt.Errorf("dedup package versions: %w", err)
	}
	if err := reshapeSkillSyncCursorKey(db); err != nil {
		return nil, fmt.Errorf("reshape skill sync cursor key: %w", err)
	}
	if err := db.AutoMigrate(&OafPackage{}, &ServiceEntity{}, &ServiceEvent{},
		&PlatformConfigEntity{}, &PlatformConfigEvent{},
		&User{}, &Workspace{}, &WorkspaceMember{}, &ApiKey{},
		&ModelConnection{}, &ModelDelivery{}, &McpConnector{}, &AgentIntegration{},
		&Skill{}, &SkillVersion{}, &SkillRelease{}, &SkillMarketSource{}, &SkillMarketItem{},
		&ExportOrderEntity{}, &ExportPackageMarkEntity{}, &WorkspaceRuntimeDefaultEntity{},
		&SandboxPoolConfigEntity{}, &NacosSkillCursor{}, &ServiceSkillBinding{},
		&NacosSkillSyncConfig{}, &NacosSkillSyncSource{}); err != nil {
		return nil, err
	}
	return db, nil
}
