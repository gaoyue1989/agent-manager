package store

import (
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"log"
	"time"

	"gorm.io/gorm"
)

// Backfill 存量数据幂等回填（设计 §6.3）：仅写平台自有表，不碰任何业务 K8s 资源。
// 启动顺序 = Open(AutoMigrate) → Backfill → 路由装配；全部步骤逐条幂等，二次启动零写入。
// adminUser/adminPassword 为空时不种子用户（空库无 admin 属部署配置问题，warn 不阻断启动）。
func Backfill(db *gorm.DB, adminUser, adminPassword string) error {
	return db.Transaction(func(tx *gorm.DB) error {
		// 1) users 空表 → 种子 admin（一次性；两者齐备才生效）
		var userCnt int64
		if err := tx.Model(&User{}).Count(&userCnt).Error; err != nil {
			return err
		}
		var seedAdmin User
		if userCnt == 0 && adminUser != "" && adminPassword != "" {
			hash, err := HashPassword(adminPassword)
			if err != nil {
				return fmt.Errorf("seed admin: %w", err)
			}
			seedAdmin = User{Username: adminUser, PasswordHash: hash,
				DisplayName: "平台管理员", Role: "admin", Status: "active"}
			if err := tx.Create(&seedAdmin).Error; err != nil {
				return err
			}
			log.Printf("[migrate] seeded initial admin %q", adminUser)
		}
		// 2) slug=default 工作空间只建一次，owner 指向种子 admin（若有）
		var defWS Workspace
		err := tx.Where("slug = ?", "default").First(&defWS).Error
		if err != nil {
			if err != gorm.ErrRecordNotFound {
				return err
			}
			defWS = Workspace{Slug: "default", Name: "default",
				Description: "存量服务归属（对普通用户不可见，由管理员纳管再分配）",
				OwnerUserID: seedAdmin.ID, Status: "active", QuotaJSON: "{}"}
			if err := tx.Create(&defWS).Error; err != nil {
				return err
			}
			if seedAdmin.ID > 0 {
				if err := tx.Create(&WorkspaceMember{WorkspaceID: defWS.ID,
					UserID: seedAdmin.ID, Role: "owner"}).Error; err != nil {
					return err
				}
			}
			log.Printf("[migrate] created default workspace (id=%d)", defWS.ID)
		}
		// 3) 未归属服务 → default 空间（决议 2：用户侧不可见，admin 经纳管再分配）。
		// 注意 NULL：AutoMigrate 对既有表新增列时旧行填 NULL（非 0），两种形态都要回填
		if err := tx.Model(&ServiceEntity{}).
			Where("workspace_id IS NULL OR workspace_id = 0").
			Update("workspace_id", defWS.ID).Error; err != nil {
			return err
		}
		// 4) oaf_packages：决议 7 语义 0=公共包；AutoMigrate 对存量表加列旧行为 NULL
		// （与 services 同坑，部署实测：旧包版本链在 console 不可见）——NULL 归一为 0
		if err := tx.Model(&OafPackage{}).
			Where("workspace_id IS NULL").
			Update("workspace_id", 0).Error; err != nil {
			return err
		}
		// 5) oaf_packages：(slug, version) 唯一索引的存量重复行归一（issue #172）
		// 已前移到 Open（AutoMigrate 之前，见 dedupPackageVersions）——重复行会让
		// 唯一索引创建失败启动即挂

		// 6) Skill 中心：内置市场源种子（多源预留 §6.3 决议 8——一期仅 builtin 一行，
		// registry 外部源只建模型不开放；按 key 幂等，二次启动零写入）
		var mktSrc int64
		if err := tx.Model(&SkillMarketSource{}).Where("`key` = ?", "builtin").Count(&mktSrc).Error; err != nil {
			return err
		}
		if mktSrc == 0 {
			if err := tx.Create(&SkillMarketSource{Key: "builtin", Name: "平台精选",
				Type: "builtin", Enabled: true, Sort: 0}).Error; err != nil {
				return err
			}
			log.Printf("[migrate] seeded builtin skill market source")
		}

		// 7) export_orders：marker 独立小列存量回填（issue #234）。新行由 CreateExportOrder
		// 落列，存量行从 request_json 快照解析 marker 回填。仅 SELECT id+request_json 两列
		// （不拖 values_yaml/manifest_json mediumtext/json 大列，避免启动回填把存量每行大
		// 产物拉进内存）；仅对解析出非空 marker 的行 UPDATE——解析失败/快照为空不报错不落写
		// （与旧列表「快照损坏容忍留空」语义一致）。幂等：已回填行不再命中 Where 条件，
		// 坏快照行零 UPDATE（仅重扫，写副作用严格为零）；仅写平台自有表（原则一）。
		var stale []ExportOrderEntity
		if err := tx.Model(&ExportOrderEntity{}).
			Where("marker IS NULL OR marker = ''").
			Select("id, request_json").Find(&stale).Error; err != nil {
			return err
		}
		for i := range stale {
			var snap exportOrderMarkerOnly
			if err := json.Unmarshal([]byte(stale[i].RequestJSON), &snap); err != nil || snap.Marker == "" {
				continue // 坏快照/空 marker 行容忍：留空，不报错不落写
			}
			// UpdateColumn 而非 Update：Update 经 callbacks 按 AutoUpdateTime 自动回写
			// updated_at，会把存量行「更新时间」一次性改写为启动时刻（详情 JSON updatedAt
			// 与前端状态卡可见）；回填只补展示列，不得篡改状态变更时间痕迹（先例
			// exportorder.go ExportOrderDownload UpdateColumn("manifest_json", …)）
			if err := tx.Model(&ExportOrderEntity{}).Where("id = ?", stale[i].ID).
				UpdateColumn("marker", snap.Marker).Error; err != nil {
				return err
			}
		}

		// 8) 导出资产归属对齐（issue #235）：只迁 services.workspace_id 的历史纳管在
		// export_package_marks / export_orders 留下旧空间残留（NULL 形态同上：AutoMigrate
		// 加列旧行填 NULL），表现为「标记可见可选但创建导出单恒归属不匹配」的死路。按
		// service_id JOIN 对齐为服务当前归属；幂等——已一致行零写入。BindService 修复只管
		// 未来操作，存量死路数据靠本步收敛
		alignExportToService := func(tbl interface{}, name string) error {
			// 服务当前归属子查询（WHERE 比对与 SET 赋值各建独立实例，规避 GORM 子查询对象复用）
			subAt := func() *gorm.DB {
				return tx.Model(&ServiceEntity{}).Select("services.workspace_id").
					Where("services.id = " + name + ".service_id")
			}
			res := tx.Model(tbl).
				Where("workspace_id IS NULL OR workspace_id != (?)", subAt()).
				Update("workspace_id", gorm.Expr("(?)", subAt()))
			if res.Error != nil {
				return res.Error
			}
			if res.RowsAffected > 0 {
				log.Printf("[migrate] aligned %d rows in %s to owning service workspace", res.RowsAffected, name)
			}
			return nil
		}
		if err := alignExportToService(&ExportPackageMarkEntity{}, "export_package_marks"); err != nil {
			return err
		}
		if err := alignExportToService(&ExportOrderEntity{}, "export_orders"); err != nil {
			return err
		}

		// 9) model_deliveries.is_default 存量回填（issue #387）：默认连接判定从「env
		// LLM_* 字符串匹配全空间服务」改为 is_default 持久标记后，存量行（AutoMigrate
		// 加列旧行填 NULL，同 services.workspace_id 坑）需按服务 env 归一。规则与 service
		// 层手动下发归一（modelconn.go normalizeDeliveryDefaults）唯一同一：解析 svc env
		// LLM_MODEL+LLM_BASE_URL，在本服务 delivery 行 join connections 范围内匹配
		// model_id+base_url，按 connection_id ASC 只置首个命中行 true（同 modelId+baseUrl
		// 多行只标首行，避免编辑回显双 default 触发 marked>1 400）、命中时本服务其余行置
		// false；env 不匹配（无 LLM_* 或无命中行）则本服务全部行不动。已有显式
		// is_default=true 行的服务整服务跳过（issue #487：显式默认是用户选择，同
		// modelId+baseUrl 多连接时不得被翻回最小 connection_id，否则删除守卫错位），
		// 仅归一尚无默认标记的存量服务。幂等：候选 WHERE 含 is_default IS NULL（三值
		// 逻辑下 = false 不命中 NULL 行，先例步骤 3/4），true/false 行均不命中候选，
		// 二轮启动零写入。仅写平台自有表（原则一）。
		// 先清孤儿行：旧版服务 Delete 事务只清 ServiceEvent+svc、从不清理
		// model_deliveries，存量库必有孤儿行——下方逐服务 First 回查 services 会对
		// 孤儿 service_id 报 ErrRecordNotFound 使整个事务回滚（Backfill 错误 → main.go
		// log.Fatalf 启动即挂）；清理语义与服务删除链路（publish.go Delete）同源
		if err := tx.Where("service_id NOT IN (SELECT id FROM services)").
			Delete(&ModelDelivery{}).Error; err != nil {
			return err
		}
		var svcIDs []uint
		if err := tx.Model(&ModelDelivery{}).Distinct("service_id").Pluck("service_id", &svcIDs).Error; err != nil {
			return err
		}
		for _, sid := range svcIDs {
			var svc ServiceEntity
			if err := tx.Select("id, env_json").First(&svc, sid).Error; err != nil {
				return err
			}
			var explicitDefaults int64
			if err := tx.Model(&ModelDelivery{}).
				Where("service_id = ? AND is_default = ?", sid, true).
				Count(&explicitDefaults).Error; err != nil {
				return err
			}
			if explicitDefaults > 0 {
				continue
			}
			var env map[string]string
			_ = json.Unmarshal([]byte(svc.EnvJSON), &env)
			var matched []uint
			if err := tx.Table("model_deliveries AS md").
				Joins("JOIN model_connections mc ON mc.id = md.connection_id").
				Where("md.service_id = ? AND mc.model_id = ? AND mc.base_url = ?",
					sid, env["LLM_MODEL"], env["LLM_BASE_URL"]).
				Order("md.connection_id ASC").
				Pluck("md.id", &matched).Error; err != nil {
				return err
			}
			if len(matched) == 0 {
				continue
			}
			if err := tx.Model(&ModelDelivery{}).
				Where("id = ? AND (is_default IS NULL OR is_default = ?)", matched[0], false).
				Update("is_default", true).Error; err != nil {
				return err
			}
			if err := tx.Model(&ModelDelivery{}).
				Where("service_id = ? AND id <> ? AND (is_default IS NULL OR is_default = ?)",
					sid, matched[0], true).
				Update("is_default", false).Error; err != nil {
				return err
			}
		}
		if err := backfillSkillSyncTargetServices(tx); err != nil {
			return err
		}
		if err := importLegacySkillSyncSource(tx); err != nil {
			return err
		}
		if err := backfillSkillSyncSourceTargetServices(tx); err != nil {
			return err
		}
		return nil
	})
}

func backfillSkillSyncTargetServices(tx *gorm.DB) error {
	if !tx.Migrator().HasTable(&NacosSkillSyncConfig{}) {
		return nil
	}
	if err := tx.Model(&NacosSkillSyncConfig{}).
		Where("target_services IS NULL").
		UpdateColumn("target_services", "").Error; err != nil {
		return err
	}
	var row NacosSkillSyncConfig
	if err := tx.Select("id, target_services").Where("id = ?", 1).Take(&row).Error; err != nil {
		if err == gorm.ErrRecordNotFound {
			return nil
		}
		return err
	}
	if row.TargetServices != "" {
		return nil
	}
	names := []string{}
	if err := tx.Model(&ServiceSkillBinding{}).
		Distinct("service_k8s_name").
		Order("service_k8s_name asc").
		Pluck("service_k8s_name", &names).Error; err != nil {
		return err
	}
	if len(names) == 0 {
		return nil
	}
	if len(names) > 20 {
		names = names[:20]
	}
	encoded, err := json.Marshal(names)
	if err != nil {
		return err
	}
	if err := tx.Model(&NacosSkillSyncConfig{}).
		Where("id = ?", 1).
		UpdateColumn("target_services", string(encoded)).Error; err != nil {
		return err
	}
	log.Printf("[migrate] skill-sync target_services backfilled from legacy bindings: %v", names)
	return nil
}

// exportOrderMarkerOnly request_json 快照的最小解析结构（Backfill 第 7 步专用）：
// 只取 marker 字段，env/secretKeys 等其余键忽略。
type exportOrderMarkerOnly struct {
	Marker string `json:"marker"`
}

// dedupPackageVersions (slug, version) 唯一索引的存量重复行归一（issue #172）。
// 必须在 AutoMigrate 之前执行：重复行会让唯一索引创建失败启动即挂。
// 保留同组最早一行（版本链起点/被引用概率最高），后续行 version 加 ".fix{N}"
// 后缀让位——历史黑盒测试产生的重复节点按 id 先后可区分。
// 幂等：正常库无重复行，二次启动零写入。仅写平台自有表。
func dedupPackageVersions(db *gorm.DB) error {
	// 全新库（CI / 新环境）尚未建表：直接跳过，交给随后的 AutoMigrate 建表。
	// 存量库仍需在 AutoMigrate 前归一重复行，否则唯一索引创建失败启动即挂。
	if !db.Migrator().HasTable(&OafPackage{}) {
		return nil
	}
	type dupRow struct {
		ID   uint
		Slug string
	}
	var dupGroups []dupRow
	if err := db.Model(&OafPackage{}).
		Select("MIN(id) as id, slug").
		Group("slug, version").
		Having("COUNT(*) > 1").
		Scan(&dupGroups).Error; err != nil {
		return err
	}
	for _, g := range dupGroups {
		var recs []OafPackage
		if err := db.Where("slug = ?", g.Slug).
			Order("id ASC").Find(&recs).Error; err != nil {
			return err
		}
		// 同 slug 内按 version 分桶：桶内首行（最早 id）保持，后续行顺延加后缀
		seen := map[string]int{}
		for _, r := range recs {
			n, ok := seen[r.Version]
			seen[r.Version] = n + 1
			if !ok {
				continue
			}
			if err := db.Model(&OafPackage{}).Where("id = ?", r.ID).
				Update("version", fmt.Sprintf("%s.fix%d", r.Version, n)).Error; err != nil {
				return err
			}
			log.Printf("[migrate] normalized duplicate package slug=%s version=%s id=%d -> %s.fix%d",
				r.Slug, r.Version, r.ID, r.Version, n)
		}
	}
	return nil
}

// NewSlug 生成 ws-{8 hex} 形态的工作空间 slug（冲突重试由调用方负责）。
func NewSlug() string {
	b := make([]byte, 4)
	if _, err := rand.Read(b); err != nil {
		return fmt.Sprintf("ws-%08x", uint32(time.Now().UnixNano()%1e8))
	}
	return "ws-" + hex.EncodeToString(b)
}
