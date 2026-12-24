package main

import (
	"fmt"
	"net/http"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"
)

const (
	metricCycleTotal        = "nacos_skill_sync_cycle_total"
	metricCycleDuration     = "nacos_skill_sync_cycle_duration_seconds"
	metricLastSuccess       = "nacos_skill_sync_last_success_timestamp_seconds"
	metricTargets           = "nacos_skill_sync_targets"
	metricPending           = "nacos_skill_sync_pending"
	metricSkillTotal        = "nacos_skill_sync_skill_total"
	metricUpstreamTotal     = "nacos_skill_sync_upstream_total"
	metricTargetUnavailable = "nacos_skill_sync_target_unavailable_total"
	metricBatchTotal        = "nacos_skill_sync_batch_total"
	metricConfigVersion     = "nacos_skill_sync_config_version"
	metricDiscovered        = "nacos_skill_sync_discovered"
	metricSources           = "nacos_skill_sync_sources"
	metricSourceRounds      = "nacos_skill_sync_source_rounds_total"
	metricSourceInvalid     = "nacos_skill_sync_source_invalid_total"
	metricConflictTotal     = "nacos_skill_sync_conflict_total"
)

type metricDefinition struct {
	name      string
	kind      string
	labelKeys []string
}

var metricDefinitions = []metricDefinition{
	{name: metricCycleTotal, kind: "counter", labelKeys: []string{"result"}},
	{name: metricCycleDuration, kind: "gauge"},
	{name: metricLastSuccess, kind: "gauge"},
	{name: metricTargets, kind: "gauge"},
	{name: metricPending, kind: "gauge"},
	{name: metricSkillTotal, kind: "counter", labelKeys: []string{"action"}},
	{name: metricUpstreamTotal, kind: "counter", labelKeys: []string{"result"}},
	{name: metricTargetUnavailable, kind: "counter", labelKeys: []string{"reason"}},
	{name: metricBatchTotal, kind: "counter", labelKeys: []string{"service", "result"}},
	{name: metricConfigVersion, kind: "gauge"},
	{name: metricDiscovered, kind: "gauge"},
	{name: metricSources, kind: "gauge"},
	{name: metricSourceRounds, kind: "counter", labelKeys: []string{"result"}},
	{name: metricSourceInvalid, kind: "counter", labelKeys: []string{"reason"}},
	{name: metricConflictTotal, kind: "counter"},
}

type Metrics struct {
	mu      sync.Mutex
	samples map[string]float64
}

func NewMetrics() *Metrics {
	return &Metrics{samples: map[string]float64{}}
}

func metricSampleKey(name string, labelKeys []string, labelValues []string) string {
	if len(labelKeys) == 0 {
		return name
	}
	parts := make([]string, 0, len(labelKeys))
	for i, key := range labelKeys {
		value := ""
		if i < len(labelValues) {
			value = labelValues[i]
		}
		parts = append(parts, fmt.Sprintf("%s=%q", key, value))
	}
	return name + "{" + strings.Join(parts, ",") + "}"
}

func (m *Metrics) addSample(name string, labelKeys []string, labelValues []string, delta float64) {
	m.mu.Lock()
	defer m.mu.Unlock()
	m.samples[metricSampleKey(name, labelKeys, labelValues)] += delta
}

func (m *Metrics) setSample(name string, labelKeys []string, labelValues []string, value float64) {
	m.mu.Lock()
	defer m.mu.Unlock()
	m.samples[metricSampleKey(name, labelKeys, labelValues)] = value
}

func (m *Metrics) CycleTotal(result string) {
	m.addSample(metricCycleTotal, []string{"result"}, []string{result}, 1)
}

func (m *Metrics) CycleDuration(d time.Duration) {
	m.setSample(metricCycleDuration, nil, nil, d.Seconds())
}

func (m *Metrics) LastSuccess(at time.Time) {
	m.setSample(metricLastSuccess, nil, nil, float64(at.Unix()))
}

func (m *Metrics) Targets(count int) {
	m.setSample(metricTargets, nil, nil, float64(count))
}

func (m *Metrics) Pending(count int) {
	m.setSample(metricPending, nil, nil, float64(count))
}

func (m *Metrics) SkillTotal(action string) {
	m.addSample(metricSkillTotal, []string{"action"}, []string{action}, 1)
}

func (m *Metrics) UpstreamTotal(result string) {
	m.addSample(metricUpstreamTotal, []string{"result"}, []string{result}, 1)
}

func (m *Metrics) TargetUnavailable(reason string) {
	m.addSample(metricTargetUnavailable, []string{"reason"}, []string{reason}, 1)
}

func (m *Metrics) BatchTotal(service, result string) {
	m.addSample(metricBatchTotal, []string{"service", "result"}, []string{service, result}, 1)
}

func (m *Metrics) ConfigVersion(version int64) {
	m.setSample(metricConfigVersion, nil, nil, float64(version))
}

func (m *Metrics) Discovered(count int) {
	m.setSample(metricDiscovered, nil, nil, float64(count))
}

func (m *Metrics) Sources(count int) {
	m.setSample(metricSources, nil, nil, float64(count))
}

func (m *Metrics) SourceRound(result string) {
	m.addSample(metricSourceRounds, []string{"result"}, []string{result}, 1)
}

func (m *Metrics) SourceInvalid(reason string) {
	m.addSample(metricSourceInvalid, []string{"reason"}, []string{reason}, 1)
}

func (m *Metrics) ConflictTotal() {
	m.addSample(metricConflictTotal, nil, nil, 1)
}

func (m *Metrics) sampleKeysFor(name string) []string {
	m.mu.Lock()
	defer m.mu.Unlock()
	keys := []string{}
	for key := range m.samples {
		if key == name || strings.HasPrefix(key, name+"{") {
			keys = append(keys, key)
		}
	}
	sort.Strings(keys)
	return keys
}

func (m *Metrics) Render() string {
	var builder strings.Builder
	for _, definition := range metricDefinitions {
		builder.WriteString("# TYPE " + definition.name + " " + definition.kind + "\n")
		for _, key := range m.sampleKeysFor(definition.name) {
			m.mu.Lock()
			value := m.samples[key]
			m.mu.Unlock()
			builder.WriteString(key + " " + formatMetricValue(value) + "\n")
		}
	}
	return builder.String()
}

func formatMetricValue(value float64) string {
	if value == float64(int64(value)) {
		return strconv.FormatInt(int64(value), 10)
	}
	return strconv.FormatFloat(value, 'g', -1, 64)
}

func handleHealthz(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(http.StatusOK)
	_, _ = w.Write([]byte(`{"status":"up"}`))
}

func handleMetrics(metrics *Metrics) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "text/plain; version=0.0.4; charset=utf-8")
		w.WriteHeader(http.StatusOK)
		_, _ = w.Write([]byte(metrics.Render()))
	}
}
