package service

import (
	"encoding/json"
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
	skillSyncSchemaVersion   = 1
	skillSyncCursorRowLimit  = 200
	skillSyncBindingLimit    = 500
	skillSyncLastErrorLimit  = 512
	skillSyncModeDryRun      = "dry-run"
	skillSyncModeApply       = "apply"
	skillSyncStorageS3       = "s3"
	skillSyncStorageLocal    = "local"
	skillSyncLabelPinLimit   = 32
	skillSyncNoteLimit       = 255
	skillSyncTargetLimit     = 63
	skillSyncMD5Length       = 32
	skillSyncStatePending    = "pending"
	skillSyncStateApplied    = "applied"
	skillSyncStateFailed     = "failed"
	skillSyncStateMissing    = "upstream_missing"
	skillSyncStateEvicted    = "evicted"
	skillSyncStateSkippedNot = "skipped_not_s3"

	skillSyncConfigRowID         = uint(1)
	skillSyncProxyBaseURLLimit   = 512
	skillSyncUsernameLimit       = 128
	skillSyncPasswordLimit       = 256
	skillSyncTimeoutLimit        = 16
	skillSyncOperatorLimit       = 64
	skillSyncDefaultNamespace    = "public"
	skillSyncDefaultProxyTimeout = 30 * time.Second
	skillSyncMinProxyTimeout     = 20 * time.Second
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
	}
)

type SkillSyncSkillRef struct {
	Namespace string `json:"namespace"`
	Name      string `json:"name"`
	Version   string `json:"version"`
	Label     string `json:"label"`
	Mode      string `json:"mode"`
}

type SkillSyncTarget struct {
	Service     string              `json:"service"`
	ShortName   string              `json:"shortName"`
	WorkspaceID uint64              `json:"workspaceId"`
	BaseURL     string              `json:"baseUrl"`
	StorageType string              `json:"storageType"`
	SyncEnabled bool                `json:"syncEnabled"`
	Skills      []SkillSyncSkillRef `json:"skills"`
}

type SkillSyncTargets struct {
	SchemaVersion int               `json:"schemaVersion"`
	GeneratedAt   string            `json:"generatedAt"`
	Targets       []SkillSyncTarget `json:"targets"`
}

type SkillSyncCursorFilter struct {
	Namespace string
	Skill     string
	State     string
}

type SkillSyncCursorInput struct {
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

type SkillSyncBindingInput struct {
	ServiceK8sName string `json:"serviceK8sName"`
	SkillNamespace string `json:"skillNamespace"`
	SkillName      string `json:"skillName"`
	VersionPin     string `json:"versionPin"`
	LabelPin       string `json:"labelPin"`
	Mode           string `json:"mode"`
	Enabled        *bool  `json:"enabled"`
	Note           string `json:"note"`
}

type SkillSyncBindingsInput struct {
	Bindings []SkillSyncBindingInput `json:"bindings"`
	DryRun   bool                    `json:"dryRun"`
}

func emptySkillSyncTargets() SkillSyncTargets {
	return SkillSyncTargets{
		SchemaVersion: skillSyncSchemaVersion,
		GeneratedAt:   time.Now().UTC().Format(time.RFC3339),
		Targets:       []SkillSyncTarget{},
	}
}

func (c *Core) SkillSyncTargets(includeDisabled bool) (SkillSyncTargets, error) {
	out := emptySkillSyncTargets()
	services := []store.ServiceEntity{}
	if err := c.DB.Order("k8s_name asc").Find(&services).Error; err != nil {
		return out, err
	}
	bindings := []store.ServiceSkillBinding{}
	if err := c.DB.Order("service_k8s_name asc, skill_namespace asc, skill_name asc").Find(&bindings).Error; err != nil {
		return out, err
	}
	grouped := map[string][]store.ServiceSkillBinding{}
	for _, binding := range bindings {
		if !binding.Enabled && !includeDisabled {
			continue
		}
		grouped[binding.ServiceK8sName] = append(grouped[binding.ServiceK8sName], binding)
	}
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
		if !syncEnabled && !includeDisabled {
			continue
		}
		shortName := svc.ShortName
		if shortName == "" {
			shortName = k8s.ShortName(svc.K8sName)
		}
		target := SkillSyncTarget{
			Service:     svc.K8sName,
			ShortName:   shortName,
			WorkspaceID: uint64(svc.WorkspaceID),
			BaseURL:     baseURL,
			StorageType: storageType,
			SyncEnabled: syncEnabled,
			Skills:      []SkillSyncSkillRef{},
		}
		for _, binding := range grouped[svc.K8sName] {
			target.Skills = append(target.Skills, SkillSyncSkillRef{
				Namespace: binding.SkillNamespace,
				Name:      binding.SkillName,
				Version:   binding.VersionPin,
				Label:     binding.LabelPin,
				Mode:      binding.Mode,
			})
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
	if err := query.Order("namespace asc, skill_name asc, target_service asc").Find(&rows).Error; err != nil {
		return nil, err
	}
	return rows, nil
}

func (c *Core) SkillSyncUpsertCursors(rows []SkillSyncCursorInput) (int, error) {
	if len(rows) > skillSyncCursorRowLimit {
		return 0, fmt.Errorf("%w: rows must be at most %d", ErrInvalidForm, skillSyncCursorRowLimit)
	}
	now := time.Now().UTC()
	models := make([]store.NacosSkillCursor, 0, len(rows))
	for index, input := range rows {
		if err := validateSkillSyncCursorInput(input); err != nil {
			return 0, fmt.Errorf("%w: rows[%d]: %v", ErrInvalidForm, index, err)
		}
		models = append(models, store.NacosSkillCursor{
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
	if len(models) == 0 {
		return 0, nil
	}
	err := c.DB.Transaction(func(tx *gorm.DB) error {
		return tx.Clauses(clause.OnConflict{
			Columns: []clause.Column{{Name: "namespace"}, {Name: "skill_name"}, {Name: "target_service"}},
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

func (c *Core) SkillSyncBindings() ([]store.ServiceSkillBinding, error) {
	rows := []store.ServiceSkillBinding{}
	if err := c.DB.Order("service_k8s_name asc, skill_namespace asc, skill_name asc").Find(&rows).Error; err != nil {
		return nil, err
	}
	return rows, nil
}

func (c *Core) SkillSyncPutBindings(in SkillSyncBindingsInput) (int, SkillSyncTargets, error) {
	empty := emptySkillSyncTargets()
	if len(in.Bindings) > skillSyncBindingLimit {
		return 0, empty, fmt.Errorf("%w: bindings must be at most %d", ErrInvalidForm, skillSyncBindingLimit)
	}
	services := []store.ServiceEntity{}
	if err := c.DB.Find(&services).Error; err != nil {
		return 0, empty, err
	}
	known := map[string]bool{}
	for _, svc := range services {
		known[svc.K8sName] = true
	}
	seen := map[string]bool{}
	models := make([]store.ServiceSkillBinding, 0, len(in.Bindings))
	for index, binding := range in.Bindings {
		if err := validateSkillSyncBindingInput(binding, known, seen); err != nil {
			return 0, empty, fmt.Errorf("%w: bindings[%d]: %v", ErrInvalidForm, index, err)
		}
		enabled := true
		if binding.Enabled != nil {
			enabled = *binding.Enabled
		}
		mode := binding.Mode
		if mode == "" {
			mode = skillSyncModeDryRun
		}
		models = append(models, store.ServiceSkillBinding{
			ServiceK8sName: binding.ServiceK8sName,
			SkillNamespace: binding.SkillNamespace,
			SkillName:      binding.SkillName,
			VersionPin:     binding.VersionPin,
			LabelPin:       binding.LabelPin,
			Mode:           mode,
			Enabled:        enabled,
			Note:           binding.Note,
		})
	}
	if !in.DryRun {
		err := c.DB.Transaction(func(tx *gorm.DB) error {
			if err := tx.Where("id > 0").Delete(&store.ServiceSkillBinding{}).Error; err != nil {
				return err
			}
			if len(models) == 0 {
				return nil
			}
			return tx.Create(&models).Error
		})
		if err != nil {
			return 0, empty, err
		}
	}
	targets, err := c.SkillSyncTargets(false)
	if err != nil {
		return 0, empty, err
	}
	return len(models), targets, nil
}

func validateSkillSyncBindingInput(binding SkillSyncBindingInput, known map[string]bool, seen map[string]bool) error {
	if !known[binding.ServiceK8sName] {
		return fmt.Errorf("service %q does not exist", binding.ServiceK8sName)
	}
	if err := validateSkillName(binding.SkillName); err != nil {
		return err
	}
	if binding.SkillNamespace != "" && !skillSyncNamespacePattern.MatchString(binding.SkillNamespace) {
		return fmt.Errorf("skillNamespace %q must match %s or be empty", binding.SkillNamespace, skillSyncNamespacePattern.String())
	}
	if (binding.VersionPin == "") == (binding.LabelPin == "") {
		return fmt.Errorf("exactly one of versionPin and labelPin is required")
	}
	if binding.VersionPin != "" && !skillVersionRe.MatchString(binding.VersionPin) {
		return fmt.Errorf("versionPin %q must match %s", binding.VersionPin, skillVersionRe.String())
	}
	if utf8.RuneCountInString(binding.LabelPin) > skillSyncLabelPinLimit {
		return fmt.Errorf("labelPin must be at most %d chars", skillSyncLabelPinLimit)
	}
	if binding.Mode != "" && binding.Mode != skillSyncModeDryRun && binding.Mode != skillSyncModeApply {
		return fmt.Errorf("mode %q must be %s or %s", binding.Mode, skillSyncModeDryRun, skillSyncModeApply)
	}
	if utf8.RuneCountInString(binding.Note) > skillSyncNoteLimit {
		return fmt.Errorf("note must be at most %d chars", skillSyncNoteLimit)
	}
	key := binding.ServiceK8sName + "|" + binding.SkillNamespace + "|" + binding.SkillName
	if seen[key] {
		return fmt.Errorf("duplicate binding for %s", key)
	}
	seen[key] = true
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
