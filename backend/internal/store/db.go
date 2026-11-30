package store

import (
	"fmt"
	"net/url"
	"strings"
	"time"

	"gorm.io/driver/mysql"
	"gorm.io/gorm"
	"gorm.io/gorm/logger"
)

func NormalizeMySQLDSN(dsn string) string {
	if dsn == "" {
		return dsn
	}
	idx := strings.IndexByte(dsn, '?')
	base := dsn
	var q url.Values
	if idx >= 0 {
		base = dsn[:idx]
		parsed, err := url.ParseQuery(dsn[idx+1:])
		if err == nil {
			q = parsed
		}
	}
	if q == nil {
		q = url.Values{}
	}
	q.Set("parseTime", "True")
	q.Set("loc", "UTC")
	q.Set("time_zone", "'+00:00'")
	return base + "?" + q.Encode()
}

// Open 连接 MySQL 并自动迁移全部表。
func Open(dsn string) (*gorm.DB, error) {
	db, err := gorm.Open(mysql.Open(NormalizeMySQLDSN(dsn)), &gorm.Config{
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
	if err := db.AutoMigrate(&OafPackage{}, &ServiceEntity{}, &ServiceEvent{},
		&PlatformConfigEntity{}, &PlatformConfigEvent{},
		&User{}, &Workspace{}, &WorkspaceMember{}, &ApiKey{},
		&ModelConnection{}, &ModelDelivery{}, &McpConnector{}, &AgentIntegration{},
		&Skill{}, &SkillVersion{}, &SkillRelease{}, &SkillMarketSource{}, &SkillMarketItem{},
		&ExportOrderEntity{}, &ExportPackageMarkEntity{}, &WorkspaceRuntimeDefaultEntity{},
		&SandboxPoolConfigEntity{}); err != nil {
		return nil, err
	}
	return db, nil
}
