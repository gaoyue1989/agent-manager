package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strconv"
	"strings"
)

const (
	targetsPath          = "/api/v1/admin/skill-sync/targets"
	runtimePath          = "/api/v1/admin/skill-sync/runtime"
	cursorPath           = "/api/v1/admin/skill-sync/cursor"
	controlBatchRows     = 500
	maxControlBodyBytes  = int64(16) << 20
	controlSchemaVersion = 2
	errorSnippetLimit    = 256
)

var ErrRuntimeUnsupported = errors.New("control runtime endpoint not available")

type controlStatusError struct {
	Status int
	Path   string
	Body   string
}

func (e *controlStatusError) Error() string {
	return fmt.Sprintf("control %s: status %d body=%s", e.Path, e.Status, e.Body)
}

func (e *controlStatusError) unsupported() bool {
	return e.Status == http.StatusNotFound || e.Status == http.StatusMethodNotAllowed
}

type Target struct {
	Service     string `json:"service"`
	ShortName   string `json:"shortName"`
	WorkspaceID uint64 `json:"workspaceId"`
	BaseURL     string `json:"baseUrl"`
	StorageType string `json:"storageType"`
	SyncEnabled bool   `json:"syncEnabled"`
}

type TargetsResponse struct {
	SchemaVersion int      `json:"schemaVersion"`
	GeneratedAt   string   `json:"generatedAt"`
	Targets       []Target `json:"targets"`
}

type RuntimeConfig struct {
	ProxyBaseURL string `json:"proxyBaseUrl"`
	Namespace    string `json:"namespace"`
	Username     string `json:"username"`
	Password     string `json:"password"`
	ProxyTimeout string `json:"proxyTimeout"`
}

type RuntimeSource struct {
	ID           uint64   `json:"id"`
	ProxyBaseURL string   `json:"proxyBaseUrl"`
	Namespace    string   `json:"namespace"`
	Username     string   `json:"username"`
	Password     string   `json:"password"`
	ProxyTimeout string   `json:"proxyTimeout"`
	Targets      []Target `json:"targets"`
}

type RuntimeResponse struct {
	SchemaVersion int             `json:"schemaVersion"`
	GeneratedAt   string          `json:"generatedAt"`
	ConfigVersion int64           `json:"configVersion"`
	Sources       []RuntimeSource `json:"sources"`
	Config        *RuntimeConfig  `json:"config"`
	Targets       []Target        `json:"targets"`
}

type Cursor struct {
	Source          uint64 `json:"source"`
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

type CursorFilter struct {
	Source    uint64
	Namespace string
	Skill     string
	State     string
}

type ControlClient interface {
	Runtime(ctx context.Context) (RuntimeResponse, error)
	Cursors(ctx context.Context, filter CursorFilter) ([]Cursor, error)
	UpsertCursors(ctx context.Context, rows []Cursor) (int, error)
}

type controlEnvelope struct {
	Code    int             `json:"code"`
	Message string          `json:"message"`
	Data    json.RawMessage `json:"data"`
}

type controlHTTPClient struct {
	baseURL string
	token   string
	client  *http.Client
	batch   int
}

func newControlClient(cfg Config) *controlHTTPClient {
	return &controlHTTPClient{
		baseURL: strings.TrimRight(cfg.ControlURL, "/"),
		token:   cfg.ControlToken,
		client:  &http.Client{Timeout: cfg.ControlTimeout},
		batch:   controlBatchRows,
	}
}

func (c *controlHTTPClient) do(ctx context.Context, method, path string, query url.Values, payload interface{}) (json.RawMessage, error) {
	var body io.Reader
	if payload != nil {
		encoded, err := json.Marshal(payload)
		if err != nil {
			return nil, fmt.Errorf("control %s %s: encode: %w", method, path, err)
		}
		body = bytes.NewReader(encoded)
	}
	target := c.baseURL + path
	if encoded := query.Encode(); encoded != "" {
		target += "?" + encoded
	}
	request, err := http.NewRequestWithContext(ctx, method, target, body)
	if err != nil {
		return nil, fmt.Errorf("control %s %s: %w", method, path, err)
	}
	request.Header.Set("Authorization", "Bearer "+c.token)
	if payload != nil {
		request.Header.Set("Content-Type", "application/json")
	}
	response, err := c.client.Do(request)
	if err != nil {
		return nil, fmt.Errorf("control %s %s: %w", method, path, err)
	}
	defer response.Body.Close()
	raw, err := io.ReadAll(io.LimitReader(response.Body, maxControlBodyBytes))
	if err != nil {
		return nil, fmt.Errorf("control %s %s: read: %w", method, path, err)
	}
	if response.StatusCode != http.StatusOK {
		return nil, &controlStatusError{Status: response.StatusCode, Path: method + " " + path, Body: snippet(raw)}
	}
	var envelope controlEnvelope
	if err := json.Unmarshal(raw, &envelope); err != nil {
		return nil, fmt.Errorf("control %s %s: decode: %w", method, path, err)
	}
	if envelope.Code != 0 {
		return nil, fmt.Errorf("control %s %s: code=%d message=%s", method, path, envelope.Code, envelope.Message)
	}
	return envelope.Data, nil
}

func snippet(raw []byte) string {
	trimmed := strings.TrimSpace(string(raw))
	if len(trimmed) > errorSnippetLimit {
		return trimmed[:errorSnippetLimit]
	}
	return trimmed
}

func (c *controlHTTPClient) Runtime(ctx context.Context) (RuntimeResponse, error) {
	out := RuntimeResponse{}
	data, err := c.do(ctx, http.MethodGet, runtimePath, nil, nil)
	if err != nil {
		var statusErr *controlStatusError
		if errors.As(err, &statusErr) && statusErr.unsupported() {
			targets, targetsErr := c.targets(ctx)
			if targetsErr != nil {
				return out, fmt.Errorf("control runtime unsupported (status %d), targets fallback failed: %w", statusErr.Status, targetsErr)
			}
			out.Targets = targets
			return out, fmt.Errorf("%w: status %d", ErrRuntimeUnsupported, statusErr.Status)
		}
		return out, err
	}
	if err := json.Unmarshal(data, &out); err != nil {
		return RuntimeResponse{}, fmt.Errorf("decode runtime: %w", err)
	}
	if out.Targets == nil {
		out.Targets = []Target{}
	}
	if out.Sources == nil {
		out.Sources = []RuntimeSource{}
	}
	for i := range out.Sources {
		if out.Sources[i].Targets == nil {
			out.Sources[i].Targets = []Target{}
		}
	}
	return out, nil
}

func (c *controlHTTPClient) targets(ctx context.Context) ([]Target, error) {
	out := TargetsResponse{}
	data, err := c.do(ctx, http.MethodGet, targetsPath, nil, nil)
	if err != nil {
		return nil, err
	}
	if err := json.Unmarshal(data, &out); err != nil {
		return nil, fmt.Errorf("decode targets: %w", err)
	}
	if out.Targets == nil {
		out.Targets = []Target{}
	}
	return out.Targets, nil
}

func (c *controlHTTPClient) Cursors(ctx context.Context, filter CursorFilter) ([]Cursor, error) {
	query := url.Values{}
	if filter.Source > 0 {
		query.Set("source", strconv.FormatUint(filter.Source, 10))
	}
	if filter.Namespace != "" {
		query.Set("namespace", filter.Namespace)
	}
	if filter.Skill != "" {
		query.Set("skill", filter.Skill)
	}
	if filter.State != "" {
		query.Set("state", filter.State)
	}
	data, err := c.do(ctx, http.MethodGet, cursorPath, query, nil)
	if err != nil {
		return nil, err
	}
	var out struct {
		SchemaVersion int      `json:"schemaVersion"`
		Rows          []Cursor `json:"rows"`
	}
	if err := json.Unmarshal(data, &out); err != nil {
		return nil, fmt.Errorf("decode cursor: %w", err)
	}
	if out.Rows == nil {
		out.Rows = []Cursor{}
	}
	return out.Rows, nil
}

func (c *controlHTTPClient) UpsertCursors(ctx context.Context, rows []Cursor) (int, error) {
	total := 0
	size := c.batch
	if size <= 0 {
		size = controlBatchRows
	}
	for start := 0; start < len(rows); start += size {
		end := start + size
		if end > len(rows) {
			end = len(rows)
		}
		payload := struct {
			SchemaVersion int      `json:"schemaVersion"`
			Rows          []Cursor `json:"rows"`
		}{SchemaVersion: controlSchemaVersion, Rows: rows[start:end]}
		data, err := c.do(ctx, http.MethodPut, cursorPath, nil, payload)
		if err != nil {
			return total, err
		}
		var out struct {
			Upserted int `json:"upserted"`
		}
		if err := json.Unmarshal(data, &out); err != nil {
			return total, fmt.Errorf("decode cursor upsert: %w", err)
		}
		total += out.Upserted
	}
	return total, nil
}
