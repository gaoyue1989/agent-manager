package main

import (
	"bytes"
	"context"
	"crypto/md5"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"mime/multipart"
	"net"
	"net/http"
	"net/url"
	"regexp"
	"strconv"
	"strings"
	"time"
)

const (
	detailPath                = "/api/nacos/ai/skills"
	listPath                  = "/api/nacos/ai/skills/list"
	downloadPath              = "/api/nacos/ai/skills/version/download"
	defaultProxyRetries       = 3
	maxProxyBodyBytes         = int64(64) << 20
	maxEnvelopeBytes          = int64(1) << 20
	maxProxyBackoff           = 30 * time.Second
	md5HeaderName             = "X-Nacos-Skill-Md5"
	resolvedVersionHeaderName = "X-Nacos-Skill-Resolved-Version"
	proxyCodeOK               = "0"
	proxyCodeNotFound         = "20004"
	proxyCodeUnauthorized     = "401"
	proxyCodeForbidden        = "403"
	proxyCodeBadRequest       = "400"
	proxyCodePathNotFound     = "404"
	proxyCodeMethodNotAllowed = "405"
	proxyDialTimeout          = 10 * time.Second
	proxyDialKeepAlive        = 30 * time.Second
	metadataHostName          = "metadata.google.internal"
)

var md5HexPattern = regexp.MustCompile(`^[0-9a-f]{32}$`)

type ProxyEnvelope struct {
	Code    string          `json:"code"`
	Message string          `json:"message"`
	Data    json.RawMessage `json:"data"`
}

type VersionInfo struct {
	Version       string `json:"version"`
	Status        string `json:"status"`
	Author        string `json:"author"`
	CommitMsg     string `json:"commitMsg"`
	CreateTime    int64  `json:"createTime"`
	UpdateTime    int64  `json:"updateTime"`
	DownloadCount int    `json:"downloadCount"`
}

type SkillDetail struct {
	NamespaceID      string            `json:"namespaceId"`
	Name             string            `json:"name"`
	Description      string            `json:"description"`
	UpdateTime       int64             `json:"updateTime"`
	Owner            string            `json:"owner"`
	Enable           bool              `json:"enable"`
	BizTags          []string          `json:"bizTags"`
	From             string            `json:"from"`
	Scope            string            `json:"scope"`
	Labels           map[string]string `json:"labels"`
	EditingVersion   *string           `json:"editingVersion"`
	ReviewingVersion *string           `json:"reviewingVersion"`
	OnlineCnt        int               `json:"onlineCnt"`
	DownloadCount    int               `json:"downloadCount"`
	Versions         []VersionInfo     `json:"versions"`
}

type ZipResult struct {
	Bytes           []byte
	MD5             string
	MD5FromHeader   bool
	ResolvedVersion string
	ContentType     string
}

type SkillListPage struct {
	Total    int           `json:"total"`
	PageNo   int           `json:"pageNo"`
	PageSize int           `json:"pageSize"`
	Skills   []SkillDetail `json:"skills"`
}

type ProxyClient interface {
	Detail(ctx context.Context, namespace, skillName string) (SkillDetail, error)
	Download(ctx context.Context, namespace, skillName, version string) (ZipResult, error)
	List(ctx context.Context, namespace string, pageNo, pageSize int) (SkillListPage, error)
}

type TransientError struct {
	Code    string
	Status  int
	Message string
}

func (e *TransientError) Error() string {
	return fmt.Sprintf("proxy transient error code=%s status=%d message=%s", e.Code, e.Status, e.Message)
}

var (
	ErrUpstreamNotFound = errors.New("proxy: upstream skill not found (code=20004)")
	ErrProxyAuth        = errors.New("proxy: nacos login/permission failed (code=403/401)")
	ErrProxyConfig      = errors.New("proxy: request or deployment error (code=400/404/405)")
	ErrListIncomplete   = errors.New("proxy: skill list incomplete or inconsistent")
)

type proxyHTTPClient struct {
	baseURL  string
	username string
	password string
	client   *http.Client
	retries  int
	backoff  func(attempt int) time.Duration
	sleep    func(context.Context, time.Duration)
	onRetry  func()
}

func newProxyHTTPClient(settings proxySettings) *proxyHTTPClient {
	return &proxyHTTPClient{
		baseURL:  strings.TrimRight(settings.BaseURL, "/"),
		username: settings.Username,
		password: settings.Password,
		client: &http.Client{
			Timeout:       settings.Timeout,
			Transport:     newProxyHTTPTransport(),
			CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
		},
		retries: defaultProxyRetries,
		backoff: proxyBackoff,
		sleep:   sleepCtx,
	}
}

func checkProxyTargetIP(ip net.IP) error {
	if v4 := ip.To4(); v4 != nil {
		ip = v4
	}
	if ip.IsLinkLocalUnicast() || ip.IsLinkLocalMulticast() || ip.IsUnspecified() || ip.IsMulticast() {
		return fmt.Errorf("proxy target ip %s is not allowed", ip.String())
	}
	return nil
}

func checkProxyTargetHost(host string) error {
	lower := strings.ToLower(strings.TrimSuffix(strings.TrimSpace(host), "."))
	if lower == metadataHostName {
		return fmt.Errorf("proxy target host %q is not allowed", lower)
	}
	if ip := net.ParseIP(lower); ip != nil {
		return checkProxyTargetIP(ip)
	}
	return nil
}

func newProxyHTTPTransport() *http.Transport {
	dialer := &net.Dialer{Timeout: proxyDialTimeout, KeepAlive: proxyDialKeepAlive}
	transport := http.DefaultTransport.(*http.Transport).Clone()
	transport.Proxy = nil
	transport.DialContext = func(ctx context.Context, network, addr string) (net.Conn, error) {
		host, port, err := net.SplitHostPort(addr)
		if err != nil {
			return nil, err
		}
		if err := checkProxyTargetHost(host); err != nil {
			return nil, err
		}
		if ip := net.ParseIP(host); ip != nil {
			return dialer.DialContext(ctx, network, net.JoinHostPort(ip.String(), port))
		}
		ips, err := net.DefaultResolver.LookupIPAddr(ctx, host)
		if err != nil {
			return nil, err
		}
		for _, ipAddr := range ips {
			if err := checkProxyTargetIP(ipAddr.IP); err != nil {
				return nil, err
			}
		}
		var lastErr error
		for _, ipAddr := range ips {
			conn, err := dialer.DialContext(ctx, network, net.JoinHostPort(ipAddr.IP.String(), port))
			if err == nil {
				return conn, nil
			}
			lastErr = err
		}
		if lastErr != nil {
			return nil, lastErr
		}
		return nil, fmt.Errorf("no address resolved for %s", host)
	}
	return transport
}

func proxyBackoff(attempt int) time.Duration {
	if attempt < 0 {
		attempt = 0
	}
	wait := time.Second << uint(attempt)
	if wait > maxProxyBackoff {
		wait = maxProxyBackoff
	}
	return wait
}

func isTransient(err error) bool {
	var transient *TransientError
	return errors.As(err, &transient)
}

func (c *proxyHTTPClient) withRetry(ctx context.Context, attempt func() error) error {
	var lastErr error
	for index := 0; index <= c.retries; index++ {
		if index > 0 {
			if c.onRetry != nil {
				c.onRetry()
			}
			if c.sleep != nil {
				c.sleep(ctx, c.backoff(index-1))
			}
			if ctx.Err() != nil {
				return ctx.Err()
			}
		}
		lastErr = attempt()
		if lastErr == nil {
			return nil
		}
		if !isTransient(lastErr) {
			return lastErr
		}
	}
	return lastErr
}

func (c *proxyHTTPClient) newRequest(ctx context.Context, path string, query url.Values) (*http.Request, error) {
	var body bytes.Buffer
	writer := multipart.NewWriter(&body)
	if err := writer.WriteField("username", c.username); err != nil {
		return nil, err
	}
	if err := writer.WriteField("password", c.password); err != nil {
		return nil, err
	}
	if err := writer.Close(); err != nil {
		return nil, err
	}
	target := c.baseURL + path
	if encoded := query.Encode(); encoded != "" {
		target += "?" + encoded
	}
	request, err := http.NewRequestWithContext(ctx, http.MethodGet, target, &body)
	if err != nil {
		return nil, err
	}
	request.Header.Set("Content-Type", writer.FormDataContentType())
	return request, nil
}

func (c *proxyHTTPClient) fetch(ctx context.Context, path string, query url.Values) ([]byte, error) {
	request, err := c.newRequest(ctx, path, query)
	if err != nil {
		return nil, &TransientError{Code: "request", Message: err.Error()}
	}
	response, err := c.client.Do(request)
	if err != nil {
		return nil, &TransientError{Code: "net", Message: err.Error()}
	}
	defer response.Body.Close()
	if response.StatusCode < 200 || response.StatusCode >= 300 {
		_, _ = io.Copy(io.Discard, io.LimitReader(response.Body, maxEnvelopeBytes))
		return nil, &TransientError{
			Code:    "net",
			Status:  response.StatusCode,
			Message: fmt.Sprintf("unexpected status %d", response.StatusCode),
		}
	}
	body, err := io.ReadAll(io.LimitReader(response.Body, maxProxyBodyBytes))
	if err != nil {
		return nil, &TransientError{Code: "net", Message: err.Error()}
	}
	return body, nil
}

func decodeEnvelope(body []byte) (ProxyEnvelope, error) {
	var envelope ProxyEnvelope
	if err := json.Unmarshal(body, &envelope); err != nil {
		return envelope, &TransientError{Code: "decode", Message: err.Error()}
	}
	return envelope, nil
}

func classifyEnvelope(envelope ProxyEnvelope) error {
	switch envelope.Code {
	case proxyCodeOK:
		return nil
	case proxyCodeNotFound:
		return ErrUpstreamNotFound
	case proxyCodeUnauthorized, proxyCodeForbidden:
		return ErrProxyAuth
	case proxyCodeBadRequest, proxyCodePathNotFound, proxyCodeMethodNotAllowed:
		return fmt.Errorf("%w: code=%s message=%s", ErrProxyConfig, envelope.Code, envelope.Message)
	}
	return &TransientError{Code: envelope.Code, Message: envelope.Message}
}

func (c *proxyHTTPClient) Detail(ctx context.Context, namespace, skillName string) (SkillDetail, error) {
	var out SkillDetail
	query := url.Values{}
	query.Set("namespaceId", namespace)
	query.Set("skillName", skillName)
	err := c.withRetry(ctx, func() error {
		body, err := c.fetch(ctx, detailPath, query)
		if err != nil {
			return err
		}
		envelope, err := decodeEnvelope(body)
		if err != nil {
			return err
		}
		if err := classifyEnvelope(envelope); err != nil {
			return err
		}
		var detail SkillDetail
		if err := json.Unmarshal(envelope.Data, &detail); err != nil {
			return &TransientError{Code: "decode", Message: err.Error()}
		}
		out = detail
		return nil
	})
	return out, err
}

func (c *proxyHTTPClient) List(ctx context.Context, namespace string, pageNo, pageSize int) (SkillListPage, error) {
	var out SkillListPage
	query := url.Values{}
	query.Set("namespaceId", namespace)
	query.Set("pageNo", strconv.Itoa(pageNo))
	query.Set("pageSize", strconv.Itoa(pageSize))
	err := c.withRetry(ctx, func() error {
		body, err := c.fetch(ctx, listPath, query)
		if err != nil {
			return err
		}
		envelope, err := decodeEnvelope(body)
		if err != nil {
			return err
		}
		if err := classifyEnvelope(envelope); err != nil {
			return err
		}
		page := SkillListPage{}
		if err := json.Unmarshal(envelope.Data, &page); err != nil {
			return &TransientError{Code: "decode", Message: err.Error()}
		}
		out = page
		return nil
	})
	return out, err
}

func (c *proxyHTTPClient) Download(ctx context.Context, namespace, skillName, version string) (ZipResult, error) {
	var out ZipResult
	query := url.Values{}
	query.Set("namespaceId", namespace)
	query.Set("skillName", skillName)
	query.Set("version", version)
	err := c.withRetry(ctx, func() error {
		result, err := c.downloadOnce(ctx, query, version)
		if err != nil {
			return err
		}
		out = result
		return nil
	})
	return out, err
}

func (c *proxyHTTPClient) downloadOnce(ctx context.Context, query url.Values, requestedVersion string) (ZipResult, error) {
	var out ZipResult
	request, err := c.newRequest(ctx, downloadPath, query)
	if err != nil {
		return out, &TransientError{Code: "request", Message: err.Error()}
	}
	response, err := c.client.Do(request)
	if err != nil {
		return out, &TransientError{Code: "net", Message: err.Error()}
	}
	defer response.Body.Close()
	if response.StatusCode < 200 || response.StatusCode >= 300 {
		_, _ = io.Copy(io.Discard, io.LimitReader(response.Body, maxEnvelopeBytes))
		return out, &TransientError{
			Code:    "net",
			Status:  response.StatusCode,
			Message: fmt.Sprintf("unexpected status %d", response.StatusCode),
		}
	}
	contentType := response.Header.Get("Content-Type")
	if isZipContentType(contentType) {
		payload, err := io.ReadAll(io.LimitReader(response.Body, maxProxyBodyBytes))
		if err != nil {
			return out, &TransientError{Code: "net", Message: err.Error()}
		}
		out.Bytes = payload
		out.ContentType = contentType
		out.MD5, out.MD5FromHeader = resolveMD5(response.Header.Get(md5HeaderName), payload)
		out.ResolvedVersion = resolveVersion(response.Header.Get(resolvedVersionHeaderName), requestedVersion)
		return out, nil
	}
	body, err := io.ReadAll(io.LimitReader(response.Body, maxEnvelopeBytes))
	if err != nil {
		return out, &TransientError{Code: "net", Message: err.Error()}
	}
	envelope, err := decodeEnvelope(body)
	if err != nil {
		return out, err
	}
	if err := classifyEnvelope(envelope); err != nil {
		return out, err
	}
	return out, &TransientError{Code: "not_zip", Message: "download response is not a zip archive"}
}

func isZipContentType(contentType string) bool {
	return strings.HasPrefix(strings.ToLower(strings.TrimSpace(contentType)), "application/zip")
}

func resolveMD5(header string, payload []byte) (string, bool) {
	value := strings.ToLower(strings.TrimSpace(header))
	if md5HexPattern.MatchString(value) {
		return value, true
	}
	sum := md5.Sum(payload)
	return hex.EncodeToString(sum[:]), false
}

func resolveVersion(header, requested string) string {
	value := strings.TrimSpace(header)
	if value != "" {
		return value
	}
	return requested
}
