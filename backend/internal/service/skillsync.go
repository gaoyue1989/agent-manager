package service

import (
	"encoding/json"
	"errors"
	"fmt"
	"log"
	"regexp"
	"strings"
	"time"
	"unicode/utf8"

	"gorm.io/gorm"
	"gorm.io/gorm/clause"

	"agent-manager/backend/internal/k8s"
	"agent-manager/backend/internal/store"
)

const (
	skillSyncTargetsSchemaVersion = 2
	skillSyncRuntimeSchemaVersion = 4
	skillSyncCursorSchemaVersion  = 2
	skillSyncCursorRowLimit       = 500
	skillSyncLastErrorLimit       = 512
	skillSyncStorageS3            = "s3"
	skillSyncStorageLocal         = "local"
	skillSyncTargetLimit          = 63
	skillSyncTargetServiceLimit   = 20
	skillSyncMD5Length            = 32
	skillSyncStatePending         = "pending"
	skillSyncStateApplied         = "applied"
	skillSyncStateFailed          = "failed"
	skillSyncStateMissing         = "upstream_missing"
	skillSyncStateEvicted         = "evicted"
	skillSyncStateSkippedNot      = "skipped_not_s3"
	skillSyncStateConflict        = "blocked_conflict"
	skillSyncConfigRowID          = uint(1)
	skillSyncSourceLimit          = 10
	skillSyncSourceNameLimit      = 64
	skillSyncProxyBaseURLLimit    = 512
	skillSyncUsernameLimit        = 128
	skillSyncPasswordLimit        = 256
	skillSyncTimeoutLimit         = 16
	skillSyncOperatorLimit        = 64
	skillSyncDefaultNamespace     = "public"
	skillSyncDefaultProxyTimeout  = 30 * time.Second
	skillSyncMinProxyTimeout      = 20 * time.Second
)

var (
	skillSyncNamespacePattern = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$`)
	skillSyncMD5Pattern       = regexp.MustCompile(`^[0-9a-fA-F]{32}$`)
	skillSyncStates           = map[string]bool{
		skillSyncStatePending:    true,
		skillSyncStateApplied:    true,
		skillSyncStateFailed:     true,
		skillSyncStateMissing:    true,
		skillSyncStateEvicted:    true,
		skillSyncStateSkippedNot: true,
		skillSyncStateConflict:   true,
	}
)

type SkillSyncTarget struct {
	Service     string `json:"service"`
	ShortName   string `json:"shortName"`
	WorkspaceID uint64 `json:"workspaceId"`
	BaseURL     string `json:"baseUrl"`
	StorageType string `json:"storageType"`
	SyncEnabled bool   `json:"syncEnabled"`
}

type SkillSyncTargets struct {
	SchemaVersion int               `json:"schemaVersion"`
	GeneratedAt   string            `json:"generatedAt"`
	Targets       []SkillSyncTarget `json:"targets"`
}

type SkillSyncCursorFilter struct {
	Source    int64
	Namespace string
	Skill     string
	State     string
}

type SkillSyncCursorInput struct {
	Source          int64  `json:"source"`
	Namespace       string `json:"namespace"`
	SkillName       string `json:"skillName"`
	Target          string `json:"target"`
	MD5             string `json:"md5"`
	ResolvedVersion string `json:"resolvedVersion"`
	AppliedVersion  string `json:"appliedVersion"`
	AppliedMD5      string `json:"appliedMd5"`
	AppliedName     string `json:"appliedName"`
	State           string `json:"state"`
	LastError       string `json:"lastError"`
}

func emptySkillSyncTargets() SkillSyncTargets {
	return SkillSyncTargets{
		SchemaVersion: skillSyncTargetsSchemaVersion,
		GeneratedAt:   time.Now().UTC().Format(time.RFC3339),
		Targets:       []SkillSyncTarget{},
	}
}

func (c *Core) skillSyncSelectedTargetServices(db *gorm.DB) ([]string, error) {
	sources, err := c.skillSyncSourceRows(db)
	if err != nil {
		return nil, err
	}
	if len(sources) > 0 {
		return mergeSkillSyncTargetServices(sources), nil
	}
	row, found, err := c.skillSyncConfigRow(db, false)
	if err != nil {
		return nil, err
	}
	if !found {
		return []string{}, nil
	}
	return parseSkillSyncTargetServices(row.TargetServices), nil
}

func (c *Core) skillSyncServiceTargetRows(db *gorm.DB) ([]store.ServiceEntity, map[string]SkillSyncTarget, error) {
	services := []store.ServiceEntity{}
	if err := db.Order("k8s_name asc").Find(&services).Error; err != nil {
		return nil, nil, err
	}
	targets := make(map[string]SkillSyncTarget, len(services))
	for _, svc := range services {
		env, envErr := decodeServiceEnv(svc.EnvJSON)
		if envErr != nil {
			log.Printf("skill sync targets: service %s env json invalid: %v", svc.K8sName, envErr)
		}
		storageType := skillSyncStorageLocal
		if k8s.S3SkillsEnabled(env) {
			storageType = skillSyncStorageS3
		}
		baseURL := svc.ClusterURL
		if baseURL == "" {
			baseURL = fmt.Sprintf("http://%s-svc.%s.svc.cluster.local:%d", svc.K8sName, c.Cfg.Namespace, k8s.AgentPort)
		}
		syncEnabled := storageType == skillSyncStorageS3 && svc.Status == store.StatusRunning && baseURL != ""
		shortName := svc.ShortName
		if shortName == "" {
			shortName = k8s.ShortName(svc.K8sName)
		}
		targets[svc.K8sName] = SkillSyncTarget{
			Service:     svc.K8sName,
			ShortName:   shortName,
			WorkspaceID: uint64(svc.WorkspaceID),
			BaseURL:     baseURL,
			StorageType: storageType,
			SyncEnabled: syncEnabled,
		}
	}
	return services, targets, nil
}

func (c *Core) SkillSyncTargets(includeDisabled bool) (SkillSyncTargets, error) {
	return c.skillSyncTargets(c.DB, includeDisabled)
}

func (c *Core) skillSyncTargets(db *gorm.DB, includeDisabled bool) (SkillSyncTargets, error) {
	out := emptySkillSyncTargets()
	names, err := c.skillSyncSelectedTargetServices(db)
	if err != nil {
		return out, err
	}
	if len(names) == 0 {
		return out, nil
	}
	selected := make(map[string]bool, len(names))
	for _, name := range names {
		selected[name] = true
	}
	services, targetMap, err := c.skillSyncServiceTargetRows(db)
	if err != nil {
		return out, err
	}
	for _, svc := range services {
		if !selected[svc.K8sName] {
			continue
		}
		target := targetMap[svc.K8sName]
		if !target.SyncEnabled && !includeDisabled {
			continue
		}
		out.Targets = append(out.Targets, target)
	}
	return out, nil
}

func decodeServiceEnv(raw string) (map[string]string, error) {
	env := map[string]string{}
	if strings.TrimSpace(raw) == "" {
		return env, nil
	}
	if err := json.Unmarshal([]byte(raw), &env); err != nil {
		return map[string]string{}, err
	}
	return env, nil
}

func (c *Core) SkillSyncCursors(filter SkillSyncCursorFilter) ([]store.NacosSkillCursor, error) {
	query := c.DB.Model(&store.NacosSkillCursor{})
	if filter.Source > 0 {
		query = query.Where("source_id = ?", filter.Source)
	}
	if filter.Namespace != "" {
		query = query.Where("namespace = ?", filter.Namespace)
	}
	if filter.Skill != "" {
		query = query.Where("skill_name = ?", filter.Skill)
	}
	if filter.State != "" {
		query = query.Where("state = ?", filter.State)
	}
	rows := []store.NacosSkillCursor{}
	if err := query.Order("source_id asc, namespace asc, skill_name asc, target_service asc").Find(&rows).Error; err != nil {
		return nil, err
	}
	return rows, nil
}

func (c *Core) SkillSyncUpsertCursors(rows []SkillSyncCursorInput) (int, error) {
	if len(rows) > skillSyncCursorRowLimit {
		return 0, fmt.Errorf("%w: rows must be at most %d", ErrInvalidForm, skillSyncCursorRowLimit)
	}
	if len(rows) == 0 {
		return 0, nil
	}
	now := time.Now().UTC()
	defaultSourceID := uint(0)
	models := make([]store.NacosSkillCursor, 0, len(rows))
	for index, input := range rows {
		if err := validateSkillSyncCursorInput(input); err != nil {
			return 0, fmt.Errorf("%w: rows[%d]: %v", ErrInvalidForm, index, err)
		}
		sourceID := uint(input.Source)
		if sourceID == 0 {
			if defaultSourceID == 0 {
				resolved, resolveErr := c.skillSyncDefaultSourceID()
				if resolveErr != nil {
					return 0, fmt.Errorf("%w: rows[%d]: %v", ErrInvalidForm, index, resolveErr)
				}
				defaultSourceID = resolved
			}
			sourceID = defaultSourceID
		}
		models = append(models, store.NacosSkillCursor{
			SourceID:        sourceID,
			Namespace:       input.Namespace,
			SkillName:       input.SkillName,
			TargetService:   input.Target,
			MD5:             input.MD5,
			ResolvedVersion: input.ResolvedVersion,
			AppliedVersion:  input.AppliedVersion,
			AppliedMD5:      input.AppliedMD5,
			AppliedName:     input.AppliedName,
			State:           input.State,
			LastError:       truncateToBytes(input.LastError, skillSyncLastErrorLimit),
			UpdatedAt:       now,
		})
	}
	err := c.DB.Transaction(func(tx *gorm.DB) error {
		ids := make([]uint, 0, len(models))
		seen := make(map[uint]bool, len(models))
		for _, model := range models {
			if seen[model.SourceID] {
				continue
			}
			seen[model.SourceID] = true
			ids = append(ids, model.SourceID)
		}
		found := []uint{}
		if err := tx.Model(&store.NacosSkillSyncSource{}).Where("id IN ?", ids).Pluck("id", &found).Error; err != nil {
			return err
		}
		known := make(map[uint]bool, len(found))
		for _, id := range found {
			known[id] = true
		}
		for index, model := range models {
			if !known[model.SourceID] {
				return fmt.Errorf("%w: rows[%d]: source %d not found", ErrInvalidForm, index, model.SourceID)
			}
		}
		return tx.Clauses(clause.OnConflict{
			Columns: []clause.Column{{Name: "source_id"}, {Name: "namespace"}, {Name: "skill_name"}, {Name: "target_service"}},
			DoUpdates: clause.AssignmentColumns([]string{
				"md5", "resolved_version", "applied_version", "applied_md5", "applied_name", "state", "last_error", "updated_at",
			}),
		}).Create(&models).Error
	})
	if err != nil {
		return 0, err
	}
	return len(models), nil
}

func validateSkillSyncCursorInput(input SkillSyncCursorInput) error {
	if input.Source < 0 {
		return errors.New("source must not be negative")
	}
	if !skillSyncNamespacePattern.MatchString(input.Namespace) {
		return fmt.Errorf("namespace %q must match %s", input.Namespace, skillSyncNamespacePattern.String())
	}
	if err := validateSkillName(input.SkillName); err != nil {
		return err
	}
	if strings.TrimSpace(input.Target) == "" || utf8.RuneCountInString(input.Target) > skillSyncTargetLimit {
		return fmt.Errorf("target must be 1-%d chars", skillSyncTargetLimit)
	}
	if !skillSyncStates[input.State] {
		return fmt.Errorf("state %q is not allowed", input.State)
	}
	if input.MD5 != "" && !skillSyncMD5Pattern.MatchString(input.MD5) {
		return fmt.Errorf("md5 must be %d hex chars", skillSyncMD5Length)
	}
	if input.AppliedMD5 != "" && !skillSyncMD5Pattern.MatchString(input.AppliedMD5) {
		return fmt.Errorf("appliedMd5 must be %d hex chars", skillSyncMD5Length)
	}
	return nil
}

func truncateToBytes(raw string, limit int) string {
	if len(raw) <= limit {
		return raw
	}
	cut := limit
	for cut > 0 && !utf8.RuneStart(raw[cut]) {
		cut--
	}
	return raw[:cut]
}
