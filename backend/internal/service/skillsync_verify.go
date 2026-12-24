package service

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"mime/multipart"
	"net"
	"net/http"
	"net/url"
	"strings"
	"time"

	"gorm.io/gorm"

	"agent-manager/backend/internal/store"
)

const (
	skillSyncVerifyStatusOK           = "ok"
	skillSyncVerifyStatusAuthFailed   = "auth_failed"
	skillSyncVerifyStatusConfigError  = "config_error"
	skillSyncVerifyStatusNotFound     = "not_found"
	skillSyncVerifyStatusTimeout      = "timeout"
	skillSyncVerifyStatusNetworkError = "network_error"
	skillSyncVerifyStatusUpstream     = "upstream_error"
	skillSyncVerifyListPath           = "/api/nacos/ai/skills/list"
	skillSyncVerifyBodyLimit          = int64(1) << 20
	skillSyncVerifyMessageLimit       = 160
	skillSyncVerifySecretMinLength    = 4
	skillSyncVerifyMaxTimeout         = 10 * time.Second
	skillSyncVerifyMinTimeout         = 2 * time.Second
	skillSyncVerifyCodeOK             = "0"
	skillSyncVerifyCodeNotFound       = "20004"
	skillSyncVerifyCodeUnauthorized   = "401"
	skillSyncVerifyCodeForbidden      = "403"
	skillSyncVerifyCodeBadRequest     = "400"
	skillSyncVerifyCodePathNotFound   = "404"
	skillSyncVerifyCodeNotAllowed     = "405"
	skillSyncVerifyRedacted           = "<redacted>"
	skillSyncDialTimeout              = 10 * time.Second
)

type SkillSyncVerifyInput struct {
	SourceID     *int64 `json:"sourceId"`
	ProxyBaseURL string `json:"proxyBaseUrl"`
	Namespace    string `json:"namespace"`
	Username     string `json:"username"`
	Password     string `json:"password"`
	ProxyTimeout string `json:"proxyTimeout"`
}

type SkillSyncVerifyResult struct {
	OK           bool   `json:"ok"`
	Status       string `json:"status"`
	Message      string `json:"message"`
	SkillCount   int    `json:"skillCount"`
	DurationMs   int64  `json:"durationMs"`
	HTTPStatus   int    `json:"httpStatus"`
	UpstreamCode string `json:"upstreamCode"`
	CheckedAt    string `json:"checkedAt"`
}

type skillSyncVerifyCode string

type skillSyncVerifyEnvelope struct {
	Code    skillSyncVerifyCode `json:"code"`
	Message string              `json:"message"`
	Data    json.RawMessage     `json:"data"`
}

type skillSyncVerifyListData struct {
	Total *int `json:"total"`
}

type skillSyncVerifyClient struct {
	client    *http.Client
	baseURL   string
	namespace string
	username  string
	password  string
	timeout   time.Duration
}

func (code *skillSyncVerifyCode) UnmarshalJSON(raw []byte) error {
	trimmed := strings.TrimSpace(string(raw))
	if trimmed == "" || trimmed == "null" {
		*code = ""
		return nil
	}
	if trimmed[0] == '"' {
		var text string
		if err := json.Unmarshal(raw, &text); err != nil {
			return err
		}
		*code = skillSyncVerifyCode(text)
		return nil
	}
	var number json.Number
	if err := json.Unmarshal(raw, &number); err != nil {
		return err
	}
	*code = skillSyncVerifyCode(number.String())
	return nil
}

func verifySkillSyncSourceID(sourceID *int64) int64 {
	if sourceID == nil || *sourceID < 0 {
		return 0
	}
	return *sourceID
}

func (c *Core) SkillSyncVerify(in SkillSyncVerifyInput) (SkillSyncVerifyResult, error) {
	normalized, err := normalizeSkillSyncVerifyInput(in)
	if err != nil {
		return SkillSyncVerifyResult{}, err
	}
	password := normalized.Password
	if password == "" {
		resolved, resolveErr := c.skillSyncVerifyStoredPassword(in.SourceID, normalized.ProxyBaseURL, normalized.Username)
		if resolveErr != nil {
			return SkillSyncVerifyResult{}, resolveErr
		}
		password = resolved
	}
	timeout, err := time.ParseDuration(normalized.ProxyTimeout)
	if err != nil {
		return SkillSyncVerifyResult{}, fmt.Errorf("%w: proxyTimeout %q is not a duration", ErrInvalidForm, normalized.ProxyTimeout)
	}
	if timeout > skillSyncVerifyMaxTimeout {
		timeout = skillSyncVerifyMaxTimeout
	}
	if timeout < skillSyncVerifyMinTimeout {
		timeout = skillSyncVerifyMinTimeout
	}
	client := skillSyncVerifyClient{
		client:    newSkillSyncHTTPClient(timeout),
		baseURL:   normalized.ProxyBaseURL,
		namespace: normalized.Namespace,
		username:  normalized.Username,
		password:  password,
		timeout:   timeout,
	}
	result := client.run()
	log.Printf("skill-sync verify: source=%d status=%s durationMs=%d httpStatus=%d",
		verifySkillSyncSourceID(in.SourceID), result.Status, result.DurationMs, result.HTTPStatus)
	return result, nil
}

func newSkillSyncHTTPClient(timeout time.Duration) *http.Client {
	dialer := &net.Dialer{Timeout: skillSyncDialTimeout, KeepAlive: skillSyncDialTimeout}
	transport := http.DefaultTransport.(*http.Transport).Clone()
	transport.Proxy = nil
	transport.DialContext = func(ctx context.Context, network, addr string) (net.Conn, error) {
		host, port, err := net.SplitHostPort(addr)
		if err != nil {
			return nil, err
		}
		if err := validateSkillSyncTargetHost(host); err != nil {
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
			if err := checkSkillSyncTargetIP(ipAddr.IP); err != nil {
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
	return &http.Client{
		Timeout:       timeout,
		Transport:     transport,
		CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
	}
}

func normalizeSkillSyncVerifyInput(in SkillSyncVerifyInput) (SkillSyncSourceInput, error) {
	out := SkillSyncSourceInput{}
	if in.SourceID != nil && *in.SourceID < 0 {
		return out, fmt.Errorf("%w: sourceId must not be negative", ErrInvalidForm)
	}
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
	return out, nil
}

func (c *Core) skillSyncVerifyStoredPassword(sourceID *int64, baseURL, username string) (string, error) {
	if sourceID == nil || *sourceID <= 0 {
		return "", fmt.Errorf("%w: password is required", ErrInvalidForm)
	}
	row := store.NacosSkillSyncSource{}
	err := c.DB.Where("id = ?", *sourceID).Take(&row).Error
	if errors.Is(err, gorm.ErrRecordNotFound) {
		return "", fmt.Errorf("%w: source %d not found", ErrInvalidForm, *sourceID)
	}
	if err != nil {
		return "", err
	}
	if baseURL != row.ProxyBaseURL || username != row.Username {
		return "", fmt.Errorf("%w: password is required when endpoint or username differs from the stored source", ErrInvalidForm)
	}
	if row.PasswordCipher == "" {
		return "", ErrSkillSyncConfigUnreadable
	}
	key, err := c.skillSyncKey()
	if err != nil {
		return "", err
	}
	return decryptSkillSyncSecret(key, row.PasswordCipher)
}

func (v skillSyncVerifyClient) run() SkillSyncVerifyResult {
	startedAt := time.Now()
	result := v.execute()
	result.DurationMs = time.Since(startedAt).Milliseconds()
	result.CheckedAt = startedAt.UTC().Format(time.RFC3339)
	result.OK = result.Status == skillSyncVerifyStatusOK
	result.Message = v.sanitizeMessage(result.Message)
	return result
}

func (v skillSyncVerifyClient) execute() SkillSyncVerifyResult {
	request, err := v.buildRequest()
	if err != nil {
		return SkillSyncVerifyResult{
			Status:  skillSyncVerifyStatusUpstream,
			Message: "无法构造请求：" + err.Error(),
		}
	}
	response, err := v.client.Do(request)
	if err != nil {
		return v.classifyTransportError(err)
	}
	defer response.Body.Close()
	body, err := io.ReadAll(io.LimitReader(response.Body, skillSyncVerifyBodyLimit))
	if err != nil {
		return v.classifyTransportError(err)
	}
	return v.classify(response.StatusCode, body)
}

func (v skillSyncVerifyClient) buildRequest() (*http.Request, error) {
	var body bytes.Buffer
	writer := multipart.NewWriter(&body)
	if err := writer.WriteField("username", v.username); err != nil {
		return nil, err
	}
	if err := writer.WriteField("password", v.password); err != nil {
		return nil, err
	}
	if err := writer.Close(); err != nil {
		return nil, err
	}
	query := url.Values{}
	query.Set("namespaceId", v.namespace)
	query.Set("pageNo", "1")
	query.Set("pageSize", "1")
	request, err := http.NewRequest(http.MethodGet, v.baseURL+skillSyncVerifyListPath+"?"+query.Encode(), &body)
	if err != nil {
		return nil, err
	}
	request.Header.Set("Content-Type", writer.FormDataContentType())
	return request, nil
}

func (v skillSyncVerifyClient) classify(httpStatus int, body []byte) SkillSyncVerifyResult {
	result := SkillSyncVerifyResult{HTTPStatus: httpStatus}
	var envelope skillSyncVerifyEnvelope
	decodeErr := json.Unmarshal(body, &envelope)
	unexpectedStatus := httpStatus < 200 || httpStatus >= 300
	if decodeErr != nil || envelope.Code == "" {
		result.Status = skillSyncVerifyStatusUpstream
		if unexpectedStatus {
			result.Message = fmt.Sprintf("上游返回 HTTP %d", httpStatus)
			return result
		}
		if decodeErr != nil {
			result.Message = "上游返回未预期响应：无法解析响应体"
			return result
		}
		result.Message = "上游返回未预期响应：缺少信封 code"
		return result
	}
	result.UpstreamCode = string(envelope.Code)
	switch string(envelope.Code) {
	case skillSyncVerifyCodeOK:
		return v.classifyList(result, envelope.Data)
	case skillSyncVerifyCodeUnauthorized, skillSyncVerifyCodeForbidden:
		result.Status = skillSyncVerifyStatusAuthFailed
		result.Message = fmt.Sprintf("认证失败：上游返回 code=%s（用户名、密码或权限不匹配）", envelope.Code)
	case skillSyncVerifyCodeBadRequest, skillSyncVerifyCodePathNotFound, skillSyncVerifyCodeNotAllowed:
		result.Status = skillSyncVerifyStatusConfigError
		result.Message = fmt.Sprintf("上游拒绝请求：code=%s（请求或部署配置有误，请检查 proxy 地址与 namespace）", envelope.Code)
	case skillSyncVerifyCodeNotFound:
		result.Status = skillSyncVerifyStatusNotFound
		result.Message = "上游返回 20004：namespace 或技能不存在"
	default:
		result.Status = skillSyncVerifyStatusUpstream
		result.Message = fmt.Sprintf("上游返回未预期响应：code=%s", envelope.Code)
	}
	return result
}

func (v skillSyncVerifyClient) classifyList(result SkillSyncVerifyResult, data json.RawMessage) SkillSyncVerifyResult {
	list := skillSyncVerifyListData{}
	if err := json.Unmarshal(data, &list); err != nil || list.Total == nil || *list.Total < 0 {
		result.Status = skillSyncVerifyStatusUpstream
		result.Message = "上游列表响应不完整"
		return result
	}
	result.Status = skillSyncVerifyStatusOK
	result.SkillCount = *list.Total
	result.Message = fmt.Sprintf("连接成功，凭据有效，namespace `%s` 下共 %d 个技能", v.namespace, *list.Total)
	return result
}

func (v skillSyncVerifyClient) classifyTransportError(err error) SkillSyncVerifyResult {
	if errors.Is(err, context.DeadlineExceeded) {
		return v.timeoutResult()
	}
	var netErr net.Error
	if errors.As(err, &netErr) && netErr.Timeout() {
		return v.timeoutResult()
	}
	cause := err
	var urlErr *url.Error
	if errors.As(err, &urlErr) && urlErr.Err != nil {
		cause = urlErr.Err
	}
	return SkillSyncVerifyResult{
		Status:  skillSyncVerifyStatusNetworkError,
		Message: "无法连接上游：" + cause.Error(),
	}
}

func (v skillSyncVerifyClient) timeoutResult() SkillSyncVerifyResult {
	return SkillSyncVerifyResult{
		Status:  skillSyncVerifyStatusTimeout,
		Message: fmt.Sprintf("请求超时（>%s）", v.timeout),
	}
}

func (v skillSyncVerifyClient) sanitizeMessage(raw string) string {
	cleaned := strings.Map(func(r rune) rune {
		if r < 0x20 {
			return -1
		}
		return r
	}, raw)
	if len(v.password) >= skillSyncVerifySecretMinLength {
		cleaned = strings.ReplaceAll(cleaned, v.password, skillSyncVerifyRedacted)
	}
	runes := []rune(cleaned)
	if len(runes) > skillSyncVerifyMessageLimit {
		return string(runes[:skillSyncVerifyMessageLimit])
	}
	return cleaned
}
