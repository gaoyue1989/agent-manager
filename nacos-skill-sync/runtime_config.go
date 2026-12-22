package main

import (
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"fmt"
	"net/url"
	"strings"
	"time"
)

const (
	runtimeSourceControl = "control"
	runtimeSourceEnv     = "env"
	settingsBaseURLLimit = 512
	settingsUserLimit    = 128
	settingsPasswordMax  = 256
	fingerprintLength    = 16
	fingerprintSeparator = "\x00"
)

type proxySettings struct {
	BaseURL   string
	Username  string
	Password  string
	Namespace string
	Timeout   time.Duration
}

func (p proxySettings) fingerprint() string {
	material := strings.Join([]string{
		p.BaseURL, p.Username, p.Password, p.Namespace, p.Timeout.String(),
	}, fingerprintSeparator)
	sum := sha256.Sum256([]byte(material))
	return hex.EncodeToString(sum[:])[:fingerprintLength]
}

func (p proxySettings) validate() error {
	if len(p.BaseURL) > settingsBaseURLLimit {
		return fmt.Errorf("proxy base url must be at most %d bytes", settingsBaseURLLimit)
	}
	parsed, err := url.Parse(p.BaseURL)
	if err != nil {
		return errors.New("proxy base url is not a valid url")
	}
	if parsed.Scheme != "http" && parsed.Scheme != "https" {
		return errors.New("proxy base url scheme must be http or https")
	}
	if parsed.Host == "" {
		return errors.New("proxy base url host is required")
	}
	if p.Username == "" {
		return errors.New("proxy username is required")
	}
	if len(p.Username) > settingsUserLimit {
		return fmt.Errorf("proxy username must be at most %d bytes", settingsUserLimit)
	}
	if strings.TrimSpace(p.Password) == "" {
		return errors.New("proxy password is required")
	}
	if len(p.Password) > settingsPasswordMax {
		return fmt.Errorf("proxy password must be at most %d bytes", settingsPasswordMax)
	}
	if !namespacePattern.MatchString(p.Namespace) {
		return fmt.Errorf("namespace %q must match %s", p.Namespace, namespacePattern.String())
	}
	if p.Timeout <= minProxyTimeout {
		return fmt.Errorf("proxy timeout must be greater than %s", minProxyTimeout)
	}
	return nil
}

func normalizeProxySettings(p proxySettings) proxySettings {
	p.BaseURL = strings.TrimRight(strings.TrimSpace(p.BaseURL), "/")
	p.Username = strings.TrimSpace(p.Username)
	if strings.TrimSpace(p.Namespace) == "" {
		p.Namespace = defaultNamespace
	}
	p.Namespace = strings.TrimSpace(p.Namespace)
	return p
}

func settingsFromEnv(cfg Config) (proxySettings, bool) {
	if strings.TrimSpace(cfg.ProxyBaseURL) == "" || strings.TrimSpace(cfg.ProxyUsername) == "" || strings.TrimSpace(cfg.ProxyPassword) == "" {
		return proxySettings{}, false
	}
	namespace := strings.TrimSpace(cfg.Namespace)
	if namespace == "" {
		namespace = defaultNamespace
	}
	return proxySettings{
		BaseURL:   cfg.ProxyBaseURL,
		Username:  cfg.ProxyUsername,
		Password:  cfg.ProxyPassword,
		Namespace: namespace,
		Timeout:   cfg.ProxyTimeout,
	}, true
}

func settingsFromControl(rc *RuntimeConfig) (proxySettings, error) {
	settings := normalizeProxySettings(proxySettings{
		BaseURL:   rc.ProxyBaseURL,
		Username:  rc.Username,
		Password:  rc.Password,
		Namespace: rc.Namespace,
	})
	raw := strings.TrimSpace(rc.ProxyTimeout)
	if raw == "" {
		return proxySettings{}, errors.New("proxy timeout is required")
	}
	timeout, err := time.ParseDuration(raw)
	if err != nil {
		return proxySettings{}, fmt.Errorf("proxy timeout %q is not a duration", raw)
	}
	settings.Timeout = timeout
	if err := settings.validate(); err != nil {
		return proxySettings{}, err
	}
	return settings, nil
}

func sourceOf(version int64) string {
	if version > 0 {
		return runtimeSourceControl
	}
	return runtimeSourceEnv
}
