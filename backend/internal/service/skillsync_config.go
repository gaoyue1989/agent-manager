package service

import (
	"encoding/json"
	"errors"
	"fmt"
	"log"
	"net"
	"net/url"
	"strings"
	"time"
	"unicode/utf8"

	"gorm.io/gorm"
	"gorm.io/gorm/clause"

	"agent-manager/backend/internal/store"
)

const skillSyncMetadataHost = "metadata.google.internal"

var ErrSkillSyncConfigConflict = errors.New("skill-sync config version conflict (concurrent save)")

type SkillSyncConfigView struct {
	Configured         bool                  `json:"configured"`
	Sources            []SkillSyncSourceView `json:"sources"`
	ProxyBaseURL       string                `json:"proxyBaseUrl"`
	Namespace          string                `json:"namespace"`
	Username           string                `json:"username"`
	PasswordConfigured bool                  `json:"passwordConfigured"`
	ProxyTimeout       string                `json:"proxyTimeout"`
	TargetServices     []string              `json:"targetServices"`
	Version            int64                 `json:"version"`
	UpdatedBy          string                `json:"updatedBy"`
	UpdatedAt          string                `json:"updatedAt"`
}

type SkillSyncSourceView struct {
	ID                 int64    `json:"id"`
	Name               string   `json:"name"`
	ProxyBaseURL       string   `json:"proxyBaseUrl"`
	Namespace          string   `json:"namespace"`
	Username           string   `json:"username"`
	PasswordConfigured bool     `json:"passwordConfigured"`
	ProxyTimeout       string   `json:"proxyTimeout"`
	SortOrder          int      `json:"sortOrder"`
	TargetServices     []string `json:"targetServices"`
}

type SkillSyncConfigInput struct {
	Sources        []SkillSyncSourceInput `json:"sources"`
	ProxyBaseURL   string                 `json:"proxyBaseUrl"`
	Namespace      string                 `json:"namespace"`
	Username       string                 `json:"username"`
	Password       string                 `json:"password"`
	ProxyTimeout   string                 `json:"proxyTimeout"`
	TargetServices []string               `json:"targetServices"`
	Version        *int64                 `json:"version"`
}

type SkillSyncSourceInput struct {
	ID             int64    `json:"id"`
	Name           *string  `json:"name"`
	ProxyBaseURL   string   `json:"proxyBaseUrl"`
	Namespace      string   `json:"namespace"`
	Username       string   `json:"username"`
	Password       string   `json:"password"`
	ProxyTimeout   string   `json:"proxyTimeout"`
	TargetServices []string `json:"targetServices"`
}

type SkillSyncRuntimeConfig struct {
	ProxyBaseURL string `json:"proxyBaseUrl"`
	Namespace    string `json:"namespace"`
	Username     string `json:"username"`
	Password     string `json:"password"`
	ProxyTimeout string `json:"proxyTimeout"`
}

type SkillSyncRuntimeSource struct {
	ID           int64             `json:"id"`
	ProxyBaseURL string            `json:"proxyBaseUrl"`
	Namespace    string            `json:"namespace"`
	Username     string            `json:"username"`
	Password     string            `json:"password"`
	ProxyTimeout string            `json:"proxyTimeout"`
	Targets      []SkillSyncTarget `json:"targets"`
}

type SkillSyncRuntimeView struct {
	SchemaVersion int                      `json:"schemaVersion"`
	GeneratedAt   string                   `json:"generatedAt"`
	ConfigVersion int64                    `json:"configVersion"`
	Sources       []SkillSyncRuntimeSource `json:"sources"`
	Config        *SkillSyncRuntimeConfig  `json:"config"`
	Targets       []SkillSyncTarget        `json:"targets"`
}

type skillSyncNormalizedSource struct {
	id             int64
	name           string
	nameProvided   bool
	proxyBaseURL   string
	namespace      string
	username       string
	password       string
	proxyTimeout   string
	targetServices []string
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

func (c *Core) skillSyncSourceRows(db *gorm.DB) ([]store.NacosSkillSyncSource, error) {
	rows := []store.NacosSkillSyncSource{}
	if err := db.Order("sort_order asc, id asc").Find(&rows).Error; err != nil {
		return nil, err
	}
	return rows, nil
}

func (c *Core) skillSyncDefaultSourceID() (uint, error) {
	row := store.NacosSkillSyncSource{}
	err := c.DB.Order("sort_order asc, id asc").Take(&row).Error
	if err == nil {
		return row.ID, nil
	}
	if errors.Is(err, gorm.ErrRecordNotFound) {
		return 0, errors.New("no skill-sync source configured")
	}
	return 0, err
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

func mergeSkillSyncTargetServices(sources []store.NacosSkillSyncSource) []string {
	out := []string{}
	seen := map[string]bool{}
	for _, source := range sources {
		for _, name := range parseSkillSyncTargetServices(source.TargetServices) {
			if seen[name] {
				continue
			}
			seen[name] = true
			out = append(out, name)
		}
	}
	return out
}

func skillSyncSourceView(row store.NacosSkillSyncSource) SkillSyncSourceView {
	return SkillSyncSourceView{
		ID:                 int64(row.ID),
		Name:               row.Name,
		ProxyBaseURL:       row.ProxyBaseURL,
		Namespace:          row.Namespace,
		Username:           row.Username,
		PasswordConfigured: row.PasswordCipher != "",
		ProxyTimeout:       row.ProxyTimeout,
		SortOrder:          row.SortOrder,
		TargetServices:     parseSkillSyncTargetServices(row.TargetServices),
	}
}

func skillSyncConfigView(row store.NacosSkillSyncConfig, sources []store.NacosSkillSyncSource) SkillSyncConfigView {
	view := SkillSyncConfigView{
		Configured:     true,
		Sources:        make([]SkillSyncSourceView, 0, len(sources)),
		TargetServices: parseSkillSyncTargetServices(row.TargetServices),
		Version:        row.Version,
		UpdatedBy:      row.UpdatedBy,
		UpdatedAt:      row.UpdatedAt.UTC().Format(time.RFC3339),
	}
	if len(sources) > 0 {
		view.TargetServices = mergeSkillSyncTargetServices(sources)
	}
	for _, source := range sources {
		view.Sources = append(view.Sources, skillSyncSourceView(source))
	}
	if len(sources) > 0 {
		first := sources[0]
		view.ProxyBaseURL = first.ProxyBaseURL
		view.Namespace = first.Namespace
		view.Username = first.Username
		view.PasswordConfigured = first.PasswordCipher != ""
		view.ProxyTimeout = first.ProxyTimeout
		return view
	}
	view.ProxyBaseURL = row.ProxyBaseURL
	view.Namespace = row.Namespace
	view.Username = row.Username
	view.PasswordConfigured = row.PasswordCipher != ""
	view.ProxyTimeout = row.ProxyTimeout
	return view
}

func (c *Core) SkillSyncConfig() (SkillSyncConfigView, error) {
	view := SkillSyncConfigView{Sources: []SkillSyncSourceView{}, TargetServices: []string{}}
	row, found, err := c.skillSyncConfigRow(c.DB, false)
	if err != nil {
		return view, err
	}
	if !found {
		return view, nil
	}
	sources, err := c.skillSyncSourceRows(c.DB)
	if err != nil {
		return view, err
	}
	return skillSyncConfigView(row, sources), nil
}

func (c *Core) SkillSyncPutConfig(in SkillSyncConfigInput, operator string) (SkillSyncConfigView, error) {
	view := SkillSyncConfigView{Sources: []SkillSyncSourceView{}, TargetServices: []string{}}
	if in.Version == nil {
		return view, fmt.Errorf("%w: version is required", ErrInvalidForm)
	}
	key, err := c.skillSyncKey()
	if err != nil {
		return view, err
	}
	expected := *in.Version
	saved := store.NacosSkillSyncConfig{}
	persisted := []store.NacosSkillSyncSource{}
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
		existing, listErr := c.skillSyncSourceRows(tx)
		if listErr != nil {
			return listErr
		}
		inputs, inputErr := skillSyncConfigSourceInputs(in, existing)
		if inputErr != nil {
			return inputErr
		}
		perSourceTargets, targetErr := normalizeSkillSyncSourceTargetServices(inputs)
		if targetErr != nil {
			return targetErr
		}
		unionTargets := unionSkillSyncTargetServices(perSourceTargets)
		if existErr := validateSkillSyncSourceTargetServices(tx, perSourceTargets); existErr != nil {
			return existErr
		}
		existingByID := make(map[uint]store.NacosSkillSyncSource, len(existing))
		for _, row := range existing {
			existingByID[row.ID] = row
		}
		now := time.Now().UTC()
		normalized := make([]skillSyncNormalizedSource, 0, len(inputs))
		ciphertexts := make([]string, 0, len(inputs))
		seenID := map[int64]int{}
		seenName := map[string]int{}
		seenEndpoint := map[string]int{}
		for index, raw := range inputs {
			item, normErr := normalizeSkillSyncSourceInput(index, raw)
			if normErr != nil {
				return normErr
			}
			item.targetServices = perSourceTargets[index]
			ciphertext := ""
			if item.id > 0 {
				stored, ok := existingByID[uint(item.id)]
				if !ok {
					return fmt.Errorf("%w: sources[%d]: source id %d not found", ErrInvalidForm, index, item.id)
				}
				if prev, duplicated := seenID[item.id]; duplicated {
					return fmt.Errorf("%w: sources[%d]: source id %d is duplicated with sources[%d]", ErrInvalidForm, index, item.id, prev)
				}
				seenID[item.id] = index
				if !item.nameProvided {
					item.name = stored.Name
				}
				ciphertext = stored.PasswordCipher
				if item.password == "" && ciphertext == "" {
					return fmt.Errorf("%w: sources[%d]: password is required", ErrInvalidForm, index)
				}
			} else if item.password == "" {
				return fmt.Errorf("%w: sources[%d]: password is required for new source", ErrInvalidForm, index)
			}
			if item.name != "" {
				if prev, duplicated := seenName[item.name]; duplicated {
					return fmt.Errorf("%w: sources[%d]: name %q is duplicated with sources[%d]", ErrInvalidForm, index, item.name, prev)
				}
				seenName[item.name] = index
			}
			endpointKey := item.proxyBaseURL + "\x00" + item.namespace
			if prev, duplicated := seenEndpoint[endpointKey]; duplicated {
				return fmt.Errorf("%w: sources[%d]: proxyBaseUrl and namespace are duplicated with sources[%d]", ErrInvalidForm, index, prev)
			}
			seenEndpoint[endpointKey] = index
			if item.password != "" {
				encrypted, encryptErr := encryptSkillSyncSecret(key, item.password)
				if encryptErr != nil {
					return encryptErr
				}
				ciphertext = encrypted
			}
			normalized = append(normalized, item)
			ciphertexts = append(ciphertexts, ciphertext)
		}
		kept := make([]uint, 0, len(normalized))
		rows := make([]store.NacosSkillSyncSource, 0, len(normalized))
		for index, item := range normalized {
			row := store.NacosSkillSyncSource{
				Name:           item.name,
				SortOrder:      index,
				ProxyBaseURL:   item.proxyBaseURL,
				Namespace:      item.namespace,
				Username:       item.username,
				PasswordCipher: ciphertexts[index],
				ProxyTimeout:   item.proxyTimeout,
				TargetServices: mustJSON(item.targetServices),
				UpdatedAt:      now,
			}
			if item.id > 0 {
				row.ID = uint(item.id)
				row.CreatedAt = existingByID[row.ID].CreatedAt
				if updateErr := tx.Model(&store.NacosSkillSyncSource{}).Where("id = ?", row.ID).
					Updates(map[string]interface{}{
						"name":            row.Name,
						"sort_order":      index,
						"proxy_base_url":  row.ProxyBaseURL,
						"namespace":       row.Namespace,
						"username":        row.Username,
						"password_cipher": row.PasswordCipher,
						"proxy_timeout":   row.ProxyTimeout,
						"target_services": row.TargetServices,
						"updated_at":      now,
					}).Error; updateErr != nil {
					return updateErr
				}
			} else {
				row.CreatedAt = now
				if createErr := tx.Create(&row).Error; createErr != nil {
					return createErr
				}
			}
			kept = append(kept, row.ID)
			rows = append(rows, row)
		}
		if deleteErr := tx.Where("id NOT IN ?", kept).Delete(&store.NacosSkillSyncSource{}).Error; deleteErr != nil {
			return deleteErr
		}
		if cursorErr := tx.Where("source_id NOT IN ?", kept).Delete(&store.NacosSkillCursor{}).Error; cursorErr != nil {
			return cursorErr
		}
		first := rows[0]
		next := store.NacosSkillSyncConfig{
			ID:             skillSyncConfigRowID,
			ProxyBaseURL:   first.ProxyBaseURL,
			Namespace:      first.Namespace,
			Username:       first.Username,
			PasswordCipher: first.PasswordCipher,
			ProxyTimeout:   first.ProxyTimeout,
			TargetServices: mustJSON(unionTargets),
			Version:        currentVersion + 1,
			UpdatedBy:      truncateToBytes(operator, skillSyncOperatorLimit),
			UpdatedAt:      now,
		}
		if !found {
			if createErr := tx.Create(&next).Error; createErr != nil {
				if _, exists, lookupErr := c.skillSyncConfigRow(tx, false); lookupErr == nil && exists {
					return fmt.Errorf("%w: config was created concurrently", ErrSkillSyncConfigConflict)
				}
				return createErr
			}
			saved = next
			persisted = rows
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
		persisted = rows
		return nil
	})
	if err != nil {
		return view, err
	}
	return skillSyncConfigView(saved, persisted), nil
}

func skillSyncConfigSourceInputs(in SkillSyncConfigInput, existing []store.NacosSkillSyncSource) ([]SkillSyncSourceInput, error) {
	if len(in.Sources) == 0 {
		if strings.TrimSpace(in.ProxyBaseURL) == "" {
			return nil, fmt.Errorf("%w: sources must contain at least 1 source", ErrInvalidForm)
		}
		if len(existing) > 1 {
			return nil, fmt.Errorf("%w: sources is required when multiple sources configured", ErrInvalidForm)
		}
		legacy := SkillSyncSourceInput{
			ProxyBaseURL:   in.ProxyBaseURL,
			Namespace:      in.Namespace,
			Username:       in.Username,
			Password:       in.Password,
			ProxyTimeout:   in.ProxyTimeout,
			TargetServices: in.TargetServices,
		}
		if len(existing) == 1 {
			legacy.ID = int64(existing[0].ID)
		}
		return []SkillSyncSourceInput{legacy}, nil
	}
	if len(in.Sources) > skillSyncSourceLimit {
		return nil, fmt.Errorf("%w: sources must be at most %d sources", ErrInvalidForm, skillSyncSourceLimit)
	}
	inputs := make([]SkillSyncSourceInput, len(in.Sources))
	copy(inputs, in.Sources)
	allTargetsMissing := true
	for _, source := range inputs {
		if source.TargetServices != nil {
			allTargetsMissing = false
			break
		}
	}
	if allTargetsMissing && len(in.TargetServices) > 0 {
		inputs[0].TargetServices = in.TargetServices
	}
	return inputs, nil
}

func normalizeSkillSyncSourceInput(index int, in SkillSyncSourceInput) (skillSyncNormalizedSource, error) {
	out := skillSyncNormalizedSource{id: in.ID}
	if in.ID < 0 {
		return out, fmt.Errorf("%w: sources[%d]: source id must not be negative", ErrInvalidForm, index)
	}
	if in.Name != nil {
		name := strings.TrimSpace(*in.Name)
		if utf8.RuneCountInString(name) > skillSyncSourceNameLimit {
			return out, fmt.Errorf("%w: sources[%d]: name must be at most %d chars", ErrInvalidForm, index, skillSyncSourceNameLimit)
		}
		out.name = name
		out.nameProvided = true
	}
	baseURL, err := normalizeSkillSyncBaseURL(in.ProxyBaseURL)
	if err != nil {
		return out, fmt.Errorf("%w: sources[%d]: proxyBaseUrl %v", ErrInvalidForm, index, err)
	}
	out.proxyBaseURL = baseURL
	namespace := strings.TrimSpace(in.Namespace)
	if namespace == "" {
		namespace = skillSyncDefaultNamespace
	}
	if !skillSyncNamespacePattern.MatchString(namespace) {
		return out, fmt.Errorf("%w: sources[%d]: namespace %q must match %s", ErrInvalidForm, index, namespace, skillSyncNamespacePattern.String())
	}
	out.namespace = namespace
	username := strings.TrimSpace(in.Username)
	if username == "" {
		return out, fmt.Errorf("%w: sources[%d]: username is required", ErrInvalidForm, index)
	}
	if len(username) > skillSyncUsernameLimit {
		return out, fmt.Errorf("%w: sources[%d]: username must be at most %d bytes", ErrInvalidForm, index, skillSyncUsernameLimit)
	}
	out.username = username
	if strings.TrimSpace(in.Password) == "" {
		out.password = ""
	} else {
		if len(in.Password) > skillSyncPasswordLimit {
			return out, fmt.Errorf("%w: sources[%d]: password must be at most %d bytes", ErrInvalidForm, index, skillSyncPasswordLimit)
		}
		out.password = in.Password
	}
	timeout, err := normalizeSkillSyncProxyTimeout(in.ProxyTimeout)
	if err != nil {
		return out, fmt.Errorf("%w: sources[%d]: %v", ErrInvalidForm, index, err)
	}
	out.proxyTimeout = timeout
	return out, nil
}

func normalizeSkillSyncSourceTargetServices(sources []SkillSyncSourceInput) ([][]string, error) {
	out := make([][]string, 0, len(sources))
	owner := map[string]int{}
	for index, source := range sources {
		raw := source.TargetServices
		if len(raw) > skillSyncTargetServiceLimit {
			return nil, fmt.Errorf("%w: sources[%d]: targetServices must be at most %d services", ErrInvalidForm, index, skillSyncTargetServiceLimit)
		}
		names := []string{}
		seen := map[string]bool{}
		for j, item := range raw {
			name := strings.TrimSpace(item)
			if name == "" {
				return nil, fmt.Errorf("%w: sources[%d]: targetServices[%d] must not be empty", ErrInvalidForm, index, j)
			}
			if utf8.RuneCountInString(name) > skillSyncTargetLimit {
				return nil, fmt.Errorf("%w: sources[%d]: targetServices[%d] must be at most %d chars", ErrInvalidForm, index, j, skillSyncTargetLimit)
			}
			if seen[name] {
				return nil, fmt.Errorf("%w: sources[%d]: targetServices[%d] %q is duplicated", ErrInvalidForm, index, j, name)
			}
			if previous, ok := owner[name]; ok {
				return nil, fmt.Errorf("%w: sources[%d]: targetServices[%d] %q is already bound to sources[%d]", ErrInvalidForm, index, j, name, previous)
			}
			seen[name] = true
			owner[name] = index
			names = append(names, name)
		}
		out = append(out, names)
	}
	return out, nil
}

func unionSkillSyncTargetServices(perSource [][]string) []string {
	out := []string{}
	seen := map[string]bool{}
	for _, names := range perSource {
		for _, name := range names {
			if seen[name] {
				continue
			}
			seen[name] = true
			out = append(out, name)
		}
	}
	return out
}

func validateSkillSyncSourceTargetServices(db *gorm.DB, perSource [][]string) error {
	known := []string{}
	if err := db.Model(&store.ServiceEntity{}).Pluck("k8s_name", &known).Error; err != nil {
		return err
	}
	exists := make(map[string]bool, len(known))
	for _, name := range known {
		exists[name] = true
	}
	for index, names := range perSource {
		for j, name := range names {
			if !exists[name] {
				return fmt.Errorf("%w: sources[%d]: targetServices[%d]: service %q does not exist", ErrInvalidForm, index, j, name)
			}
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
	if err := validateSkillSyncTargetHost(parsed.Hostname()); err != nil {
		return "", err
	}
	return trimmed, nil
}

func checkSkillSyncTargetIP(ip net.IP) error {
	if v4 := ip.To4(); v4 != nil {
		ip = v4
	}
	if ip.IsLinkLocalUnicast() || ip.IsLinkLocalMulticast() || ip.IsUnspecified() || ip.IsMulticast() {
		return fmt.Errorf("points to a blocked address %s", ip.String())
	}
	return nil
}

func validateSkillSyncTargetHost(host string) error {
	lower := strings.ToLower(strings.TrimSuffix(strings.TrimSpace(host), "."))
	if lower == skillSyncMetadataHost {
		return fmt.Errorf("points to a blocked host %q", lower)
	}
	if ip := net.ParseIP(lower); ip != nil {
		return checkSkillSyncTargetIP(ip)
	}
	return nil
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
		SchemaVersion: skillSyncRuntimeSchemaVersion,
		GeneratedAt:   time.Now().UTC().Format(time.RFC3339),
		Sources:       []SkillSyncRuntimeSource{},
		Targets:       []SkillSyncTarget{},
	}
	err := c.DB.Transaction(func(tx *gorm.DB) error {
		row, found, rowErr := c.skillSyncConfigRow(tx, false)
		if rowErr != nil {
			return rowErr
		}
		if found {
			out.ConfigVersion = row.Version
		}
		sources, listErr := c.skillSyncSourceRows(tx)
		if listErr != nil {
			return listErr
		}
		if len(sources) == 0 {
			targets, targetErr := c.skillSyncTargets(tx, false)
			if targetErr != nil {
				return targetErr
			}
			out.Targets = targets.Targets
			return nil
		}
		key, keyErr := c.skillSyncKey()
		if keyErr != nil {
			return keyErr
		}
		for _, source := range sources {
			if source.PasswordCipher == "" {
				return ErrSkillSyncConfigUnreadable
			}
			plaintext, decryptErr := decryptSkillSyncSecret(key, source.PasswordCipher)
			if decryptErr != nil {
				return decryptErr
			}
			out.Sources = append(out.Sources, SkillSyncRuntimeSource{
				ID:           int64(source.ID),
				ProxyBaseURL: source.ProxyBaseURL,
				Namespace:    source.Namespace,
				Username:     source.Username,
				Password:     plaintext,
				ProxyTimeout: source.ProxyTimeout,
				Targets:      []SkillSyncTarget{},
			})
		}
		_, targetMap, mapErr := c.skillSyncServiceTargetRows(tx)
		if mapErr != nil {
			return mapErr
		}
		top := []SkillSyncTarget{}
		seen := map[string]bool{}
		for index, source := range sources {
			resolved := []SkillSyncTarget{}
			for _, name := range parseSkillSyncTargetServices(source.TargetServices) {
				target, ok := targetMap[name]
				if !ok || !target.SyncEnabled {
					continue
				}
				resolved = append(resolved, target)
				if seen[name] {
					continue
				}
				seen[name] = true
				top = append(top, target)
			}
			out.Sources[index].Targets = resolved
		}
		out.Targets = top
		first := out.Sources[0]
		out.Config = &SkillSyncRuntimeConfig{
			ProxyBaseURL: first.ProxyBaseURL,
			Namespace:    first.Namespace,
			Username:     first.Username,
			Password:     first.Password,
			ProxyTimeout: first.ProxyTimeout,
		}
		return nil
	})
	if err != nil {
		return out, err
	}
	return out, nil
}
