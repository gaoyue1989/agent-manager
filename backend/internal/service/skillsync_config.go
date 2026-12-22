package service

import (
	"encoding/json"
	"errors"
	"fmt"
	"log"
	"net/url"
	"strings"
	"time"
	"unicode/utf8"

	"gorm.io/gorm"
	"gorm.io/gorm/clause"

	"agent-manager/backend/internal/store"
)

var ErrSkillSyncConfigConflict = errors.New("skill-sync config version conflict (concurrent save)")

type SkillSyncConfigView struct {
	Configured         bool     `json:"configured"`
	ProxyBaseURL       string   `json:"proxyBaseUrl"`
	Namespace          string   `json:"namespace"`
	Username           string   `json:"username"`
	PasswordConfigured bool     `json:"passwordConfigured"`
	ProxyTimeout       string   `json:"proxyTimeout"`
	TargetServices     []string `json:"targetServices"`
	Version            int64    `json:"version"`
	UpdatedBy          string   `json:"updatedBy"`
	UpdatedAt          string   `json:"updatedAt"`
}

type SkillSyncConfigInput struct {
	ProxyBaseURL   string   `json:"proxyBaseUrl"`
	Namespace      string   `json:"namespace"`
	Username       string   `json:"username"`
	Password       string   `json:"password"`
	ProxyTimeout   string   `json:"proxyTimeout"`
	TargetServices []string `json:"targetServices"`
	Version        *int64   `json:"version"`
}

type SkillSyncRuntimeConfig struct {
	ProxyBaseURL string `json:"proxyBaseUrl"`
	Namespace    string `json:"namespace"`
	Username     string `json:"username"`
	Password     string `json:"password"`
	ProxyTimeout string `json:"proxyTimeout"`
}

type SkillSyncRuntimeView struct {
	SchemaVersion int                     `json:"schemaVersion"`
	GeneratedAt   string                  `json:"generatedAt"`
	ConfigVersion int64                   `json:"configVersion"`
	Config        *SkillSyncRuntimeConfig `json:"config"`
	Targets       []SkillSyncTarget       `json:"targets"`
}

func (c *Core) skillSyncKey() ([]byte, error) {
	return skillSyncKeyMaterial(c.SkillSyncSecretKey)
}

func (c *Core) skillSyncConfigRow(db *gorm.DB, forUpdate bool) (store.NacosSkillSyncConfig, bool, error) {
	row := store.NacosSkillSyncConfig{}
	query := db
	if forUpdate {
		query = query.Clauses(clause.Locking{Strength: "UPDATE"})
	}
	err := query.Where("id = ?", skillSyncConfigRowID).Take(&row).Error
	if err == nil {
		return row, true, nil
	}
	if errors.Is(err, gorm.ErrRecordNotFound) {
		return store.NacosSkillSyncConfig{}, false, nil
	}
	return store.NacosSkillSyncConfig{}, false, err
}

func parseSkillSyncTargetServices(raw string) []string {
	out := []string{}
	trimmed := strings.TrimSpace(raw)
	if trimmed == "" {
		return out
	}
	if err := json.Unmarshal([]byte(trimmed), &out); err != nil {
		log.Printf("skill sync config: target_services json invalid: %v", err)
		return []string{}
	}
	if out == nil {
		return []string{}
	}
	return out
}

func skillSyncConfigView(row store.NacosSkillSyncConfig) SkillSyncConfigView {
	return SkillSyncConfigView{
		Configured:         true,
		ProxyBaseURL:       row.ProxyBaseURL,
		Namespace:          row.Namespace,
		Username:           row.Username,
		PasswordConfigured: row.PasswordCipher != "",
		ProxyTimeout:       row.ProxyTimeout,
		TargetServices:     parseSkillSyncTargetServices(row.TargetServices),
		Version:            row.Version,
		UpdatedBy:          row.UpdatedBy,
		UpdatedAt:          row.UpdatedAt.UTC().Format(time.RFC3339),
	}
}

func (c *Core) SkillSyncConfig() (SkillSyncConfigView, error) {
	view := SkillSyncConfigView{TargetServices: []string{}}
	row, found, err := c.skillSyncConfigRow(c.DB, false)
	if err != nil {
		return view, err
	}
	if !found {
		return view, nil
	}
	return skillSyncConfigView(row), nil
}

func (c *Core) SkillSyncPutConfig(in SkillSyncConfigInput, operator string) (SkillSyncConfigView, error) {
	view := SkillSyncConfigView{}
	if in.Version == nil {
		return view, fmt.Errorf("%w: version is required", ErrInvalidForm)
	}
	normalized, err := validateSkillSyncConfigInput(in)
	if err != nil {
		return view, err
	}
	if err := c.validateSkillSyncTargetServices(normalized.TargetServices); err != nil {
		return view, err
	}
	key, err := c.skillSyncKey()
	if err != nil {
		return view, err
	}
	expected := *in.Version
	saved := store.NacosSkillSyncConfig{}
	err = c.DB.Transaction(func(tx *gorm.DB) error {
		current, found, rowErr := c.skillSyncConfigRow(tx, true)
		if rowErr != nil {
			return rowErr
		}
		currentVersion := int64(0)
		if found {
			currentVersion = current.Version
		}
		if expected != currentVersion {
			return fmt.Errorf("%w: current version is %d", ErrSkillSyncConfigConflict, currentVersion)
		}
		cipher := current.PasswordCipher
		if normalized.Password != "" {
			encrypted, encryptErr := encryptSkillSyncSecret(key, normalized.Password)
			if encryptErr != nil {
				return encryptErr
			}
			cipher = encrypted
		}
		if cipher == "" {
			return fmt.Errorf("%w: password is required on first save", ErrInvalidForm)
		}
		next := store.NacosSkillSyncConfig{
			ID:             skillSyncConfigRowID,
			ProxyBaseURL:   normalized.ProxyBaseURL,
			Namespace:      normalized.Namespace,
			Username:       normalized.Username,
			PasswordCipher: cipher,
			ProxyTimeout:   normalized.ProxyTimeout,
			TargetServices: mustJSON(normalized.TargetServices),
			Version:        currentVersion + 1,
			UpdatedBy:      truncateToBytes(operator, skillSyncOperatorLimit),
			UpdatedAt:      time.Now().UTC(),
		}
		if !found {
			if createErr := tx.Create(&next).Error; createErr != nil {
				return createErr
			}
			saved = next
			return nil
		}
		result := tx.Model(&store.NacosSkillSyncConfig{}).
			Where("id = ? AND version = ?", skillSyncConfigRowID, currentVersion).
			Updates(map[string]interface{}{
				"proxy_base_url":  next.ProxyBaseURL,
				"namespace":       next.Namespace,
				"username":        next.Username,
				"password_cipher": next.PasswordCipher,
				"proxy_timeout":   next.ProxyTimeout,
				"target_services": next.TargetServices,
				"version":         next.Version,
				"updated_by":      next.UpdatedBy,
				"updated_at":      next.UpdatedAt,
			})
		if result.Error != nil {
			return result.Error
		}
		if result.RowsAffected == 0 {
			return fmt.Errorf("%w: row changed during save", ErrSkillSyncConfigConflict)
		}
		saved = next
		return nil
	})
	if err != nil {
		return view, err
	}
	return skillSyncConfigView(saved), nil
}

func validateSkillSyncConfigInput(in SkillSyncConfigInput) (SkillSyncConfigInput, error) {
	out := SkillSyncConfigInput{}
	baseURL, err := normalizeSkillSyncBaseURL(in.ProxyBaseURL)
	if err != nil {
		return out, fmt.Errorf("%w: proxyBaseUrl %v", ErrInvalidForm, err)
	}
	out.ProxyBaseURL = baseURL
	namespace := strings.TrimSpace(in.Namespace)
	if namespace == "" {
		namespace = skillSyncDefaultNamespace
	}
	if !skillSyncNamespacePattern.MatchString(namespace) {
		return out, fmt.Errorf("%w: namespace %q must match %s", ErrInvalidForm, namespace, skillSyncNamespacePattern.String())
	}
	out.Namespace = namespace
	username := strings.TrimSpace(in.Username)
	if username == "" {
		return out, fmt.Errorf("%w: username is required", ErrInvalidForm)
	}
	if len(username) > skillSyncUsernameLimit {
		return out, fmt.Errorf("%w: username must be at most %d bytes", ErrInvalidForm, skillSyncUsernameLimit)
	}
	out.Username = username
	if strings.TrimSpace(in.Password) == "" {
		out.Password = ""
	} else {
		if len(in.Password) > skillSyncPasswordLimit {
			return out, fmt.Errorf("%w: password must be at most %d bytes", ErrInvalidForm, skillSyncPasswordLimit)
		}
		out.Password = in.Password
	}
	timeout, err := normalizeSkillSyncProxyTimeout(in.ProxyTimeout)
	if err != nil {
		return out, fmt.Errorf("%w: %v", ErrInvalidForm, err)
	}
	out.ProxyTimeout = timeout
	targetServices, err := normalizeSkillSyncTargetServices(in.TargetServices)
	if err != nil {
		return out, fmt.Errorf("%w: %v", ErrInvalidForm, err)
	}
	out.TargetServices = targetServices
	return out, nil
}

func normalizeSkillSyncTargetServices(raw []string) ([]string, error) {
	if len(raw) == 0 {
		return nil, errors.New("targetServices must contain at least 1 service")
	}
	if len(raw) > skillSyncTargetServiceLimit {
		return nil, fmt.Errorf("targetServices must be at most %d services", skillSyncTargetServiceLimit)
	}
	names := make([]string, 0, len(raw))
	seen := map[string]bool{}
	for index, item := range raw {
		name := strings.TrimSpace(item)
		if name == "" {
			return nil, fmt.Errorf("targetServices[%d] must not be empty", index)
		}
		if utf8.RuneCountInString(name) > skillSyncTargetLimit {
			return nil, fmt.Errorf("targetServices[%d] must be at most %d chars", index, skillSyncTargetLimit)
		}
		if seen[name] {
			return nil, fmt.Errorf("targetServices[%d] %q is duplicated", index, name)
		}
		seen[name] = true
		names = append(names, name)
	}
	return names, nil
}

func (c *Core) validateSkillSyncTargetServices(names []string) error {
	known := []string{}
	if err := c.DB.Model(&store.ServiceEntity{}).Pluck("k8s_name", &known).Error; err != nil {
		return err
	}
	exists := make(map[string]bool, len(known))
	for _, name := range known {
		exists[name] = true
	}
	for index, name := range names {
		if !exists[name] {
			return fmt.Errorf("%w: targetServices[%d]: service %q does not exist", ErrInvalidForm, index, name)
		}
	}
	return nil
}

func normalizeSkillSyncBaseURL(raw string) (string, error) {
	trimmed := strings.TrimRight(strings.TrimSpace(raw), "/")
	if trimmed == "" {
		return "", errors.New("is required")
	}
	if len(trimmed) > skillSyncProxyBaseURLLimit {
		return "", fmt.Errorf("must be at most %d bytes", skillSyncProxyBaseURLLimit)
	}
	parsed, err := url.Parse(trimmed)
	if err != nil {
		return "", errors.New("is not a valid url")
	}
	if parsed.Scheme != "http" && parsed.Scheme != "https" {
		return "", errors.New("scheme must be http or https")
	}
	if parsed.Host == "" {
		return "", errors.New("host is required")
	}
	return trimmed, nil
}

func normalizeSkillSyncProxyTimeout(raw string) (string, error) {
	trimmed := strings.TrimSpace(raw)
	if trimmed == "" {
		return skillSyncDefaultProxyTimeout.String(), nil
	}
	if len(trimmed) > skillSyncTimeoutLimit {
		return "", fmt.Errorf("proxyTimeout must be at most %d bytes", skillSyncTimeoutLimit)
	}
	parsed, err := time.ParseDuration(trimmed)
	if err != nil {
		return "", fmt.Errorf("proxyTimeout %q is not a duration", trimmed)
	}
	if parsed <= skillSyncMinProxyTimeout {
		return "", fmt.Errorf("proxyTimeout must be greater than %s", skillSyncMinProxyTimeout)
	}
	return parsed.String(), nil
}

func (c *Core) SkillSyncRuntime() (SkillSyncRuntimeView, error) {
	out := SkillSyncRuntimeView{
		SchemaVersion: skillSyncSchemaVersion,
		GeneratedAt:   time.Now().UTC().Format(time.RFC3339),
		Targets:       []SkillSyncTarget{},
	}
	row, found, err := c.skillSyncConfigRow(c.DB, false)
	if err != nil {
		return out, err
	}
	if found {
		if row.PasswordCipher == "" {
			return out, ErrSkillSyncConfigUnreadable
		}
		key, keyErr := c.skillSyncKey()
		if keyErr != nil {
			return out, keyErr
		}
		plaintext, decryptErr := decryptSkillSyncSecret(key, row.PasswordCipher)
		if decryptErr != nil {
			return out, decryptErr
		}
		out.ConfigVersion = row.Version
		out.Config = &SkillSyncRuntimeConfig{
			ProxyBaseURL: row.ProxyBaseURL,
			Namespace:    row.Namespace,
			Username:     row.Username,
			Password:     plaintext,
			ProxyTimeout: row.ProxyTimeout,
		}
	}
	targets, err := c.SkillSyncTargets(false)
	if err != nil {
		return out, err
	}
	out.Targets = targets.Targets
	return out, nil
}
