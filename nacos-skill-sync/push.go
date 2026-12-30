package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"mime/multipart"
	"net/http"
	"net/url"
	"sort"
	"strings"
)

const (
	batchPath          = "/skills/batch"
	skillsPath         = "/skills"
	batchFieldName     = "files"
	pushResponseLimit  = int64(1) << 20
	zipFileSuffix      = ".zip"
	pushStatusReadOnly = http.StatusForbidden
)

var (
	ErrTargetReadOnly = errors.New("push: target service is read-only (403)")
	ErrTargetRejected = errors.New("push: target rejected the batch")
)

type ZipFile struct {
	Name string
	Body []byte
}

type BatchResult struct {
	Names    []string `json:"names"`
	Count    int      `json:"count"`
	Revision int64    `json:"revision"`
}

type BatchWriter interface {
	PushBatch(ctx context.Context, baseURL string, zips []ZipFile) (BatchResult, error)
	DeleteSkill(ctx context.Context, baseURL, appliedName string) error
}

type pushStatusError struct {
	Status  int
	Message string
}

func (e *pushStatusError) Error() string {
	return fmt.Sprintf("push: target status=%d message=%s", e.Status, e.Message)
}

type pushHTTPWriter struct {
	client *http.Client
}

func newBatchWriter(cfg Config) *pushHTTPWriter {
	return &pushHTTPWriter{client: &http.Client{Timeout: cfg.ControlTimeout}}
}

func (w *pushHTTPWriter) PushBatch(ctx context.Context, baseURL string, zips []ZipFile) (BatchResult, error) {
	result := BatchResult{}
	if len(zips) == 0 {
		return result, nil
	}
	var body bytes.Buffer
	writer := multipart.NewWriter(&body)
	for _, zipFile := range zips {
		part, err := writer.CreateFormFile(batchFieldName, zipFile.Name+zipFileSuffix)
		if err != nil {
			return result, err
		}
		if _, err := part.Write(zipFile.Body); err != nil {
			return result, err
		}
	}
	if err := writer.Close(); err != nil {
		return result, err
	}
	target := strings.TrimRight(baseURL, "/") + batchPath
	request, err := http.NewRequestWithContext(ctx, http.MethodPost, target, &body)
	if err != nil {
		return result, err
	}
	request.Header.Set("Content-Type", writer.FormDataContentType())
	response, err := w.client.Do(request)
	if err != nil {
		return result, err
	}
	defer response.Body.Close()
	raw, err := io.ReadAll(io.LimitReader(response.Body, pushResponseLimit))
	if err != nil {
		return result, err
	}
	if response.StatusCode == pushStatusReadOnly {
		return result, ErrTargetReadOnly
	}
	if response.StatusCode != http.StatusOK {
		return result, &pushStatusError{Status: response.StatusCode, Message: snippet(raw)}
	}
	if err := json.Unmarshal(raw, &result); err != nil {
		return result, fmt.Errorf("push: decode batch response: %w", err)
	}
	return result, nil
}

func (w *pushHTTPWriter) DeleteSkill(ctx context.Context, baseURL, appliedName string) error {
	target := strings.TrimRight(baseURL, "/") + skillsPath + "/" + url.PathEscape(appliedName)
	request, err := http.NewRequestWithContext(ctx, http.MethodDelete, target, nil)
	if err != nil {
		return err
	}
	response, err := w.client.Do(request)
	if err != nil {
		return err
	}
	defer response.Body.Close()
	raw, err := io.ReadAll(io.LimitReader(response.Body, pushResponseLimit))
	if err != nil {
		return err
	}
	if response.StatusCode != http.StatusOK {
		return &pushStatusError{Status: response.StatusCode, Message: snippet(raw)}
	}
	return nil
}

type pendingSkill struct {
	key             cursorKey
	file            ZipFile
	md5             string
	md5Source       string
	resolvedVersion string
	appliedVersion  string
	current         Cursor
}

func chunkZips(items []pendingSkill, maxCount int, maxBytes int64) [][]pendingSkill {
	if maxCount <= 0 {
		maxCount = defaultMaxBatch
	}
	ordered := make([]pendingSkill, len(items))
	copy(ordered, items)
	sort.SliceStable(ordered, func(i, j int) bool { return ordered[i].file.Name < ordered[j].file.Name })
	batches := [][]pendingSkill{}
	current := []pendingSkill{}
	seen := map[string]bool{}
	var used int64
	for _, item := range ordered {
		if seen[item.file.Name] {
			continue
		}
		size := int64(len(item.file.Body))
		if len(current) > 0 && (len(current) >= maxCount || (maxBytes > 0 && used+size > maxBytes)) {
			batches = append(batches, current)
			current = []pendingSkill{}
			used = 0
		}
		seen[item.file.Name] = true
		current = append(current, item)
		used += size
	}
	if len(current) > 0 {
		batches = append(batches, current)
	}
	return batches
}
