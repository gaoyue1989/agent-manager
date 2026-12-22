package main

import (
	"context"
	"errors"
	"log"
	"math/rand"
	"sort"
	"strconv"
	"strings"
	"sync/atomic"
	"time"
)

const (
	maxBackoffShift        = 4
	maxBackoffFloor        = 5 * time.Minute
	suspectedGetBodyReason = "suspected_get_body_not_forwarded"
)

type CycleReport struct {
	Targets, Skills, Hits, Pushed, Failed, SkippedNotS3, UpstreamGone, WouldPush int
	Blocked, BlockedDisabled, BlockedNotOnline, Discovered                       int
	Batches                                                                      int
	Duration                                                                     time.Duration
}

type Syncer struct {
	cfg      Config
	proxy    ProxyClient
	control  ControlClient
	writer   BatchWriter
	metrics  *Metrics
	log      *log.Logger
	running  atomic.Bool
	failures int
	cycle    int
	round    func(context.Context) (CycleReport, error)
	wait     func(context.Context, time.Duration)

	envProxy         proxySettings
	envProxyOK       bool
	buildProxy       func(proxySettings) ProxyClient
	proxyFingerprint string
	runtimeSource    string
	configVersion    int64
}

func buildSyncer(cfg Config, metrics *Metrics, logger *log.Logger) *Syncer {
	syncer := &Syncer{
		cfg:     cfg,
		control: newControlClient(cfg),
		writer:  newBatchWriter(cfg),
		metrics: metrics,
		log:     logger,
		wait:    sleepCtx,
	}
	syncer.buildProxy = func(settings proxySettings) ProxyClient {
		client := newProxyHTTPClient(settings)
		client.onRetry = func() { metrics.UpstreamTotal(upstreamResultRetry) }
		return client
	}
	syncer.envProxy, syncer.envProxyOK = settingsFromEnv(cfg)
	if syncer.envProxyOK {
		syncer.proxy = syncer.buildProxy(syncer.envProxy)
		syncer.proxyFingerprint = syncer.envProxy.fingerprint()
		syncer.runtimeSource = runtimeSourceEnv
	}
	return syncer
}

func sleepCtx(ctx context.Context, d time.Duration) {
	if d <= 0 {
		return
	}
	timer := time.NewTimer(d)
	defer timer.Stop()
	select {
	case <-ctx.Done():
	case <-timer.C:
	}
}

func jitter(d time.Duration) time.Duration {
	if d <= 0 {
		return 0
	}
	return time.Duration(rand.Int63n(int64(d)))
}

func backoff(base time.Duration, failures int) time.Duration {
	if base <= 0 {
		return 0
	}
	shift := failures
	if shift < 1 {
		shift = 1
	}
	if shift > maxBackoffShift {
		shift = maxBackoffShift
	}
	wait := base << uint(shift)
	ceiling := base << uint(maxBackoffShift)
	if ceiling < maxBackoffFloor {
		ceiling = maxBackoffFloor
	}
	if wait > ceiling {
		return ceiling
	}
	return wait
}

func stamp() string {
	return time.Now().UTC().Format(time.RFC3339)
}

func durationMillis(d time.Duration) string {
	return strconv.FormatInt(d.Milliseconds(), 10)
}

func (s *Syncer) writeLog(entry logEntry) {
	entry.cycle = s.cycle
	entry.err = redactSecret(entry.err, s.cfg.ProxyPassword)
	s.log.Print(entry.render())
}

func (s *Syncer) executeRound(ctx context.Context) (CycleReport, error) {
	if s.round != nil {
		return s.round(ctx)
	}
	return s.RunOnce(ctx)
}

func (s *Syncer) waitFor(ctx context.Context, d time.Duration) {
	if s.wait != nil {
		s.wait(ctx, d)
		return
	}
	sleepCtx(ctx, d)
}

func (s *Syncer) Loop(ctx context.Context) {
	for ctx.Err() == nil {
		s.waitFor(ctx, jitter(s.cfg.Jitter))
		if ctx.Err() != nil {
			return
		}
		if !s.running.CompareAndSwap(false, true) {
			s.waitFor(ctx, s.cfg.Interval)
			continue
		}
		_, err := s.executeRound(ctx)
		s.running.Store(false)
		if err != nil {
			s.failures++
			wait := backoff(s.cfg.Interval, s.failures)
			s.log.Printf("%s failures=%d backoff=%s", logEntry{
				level: levelError,
				err:   redactSecret(err.Error(), s.cfg.ProxyPassword),
			}.render(), s.failures, wait)
			s.waitFor(ctx, wait)
			continue
		}
		s.failures = 0
		s.waitFor(ctx, s.cfg.Interval)
	}
}

func (s *Syncer) planOptions() PlanOptions {
	return PlanOptions{Apply: s.cfg.Apply, Allowlist: s.cfg.Allowlist, Namespace: s.cfg.Namespace, Evict: s.cfg.Evict}
}

func (s *Syncer) finishCycle(report *CycleReport, started time.Time, result string, pending int) {
	elapsed := time.Since(started)
	report.Duration = elapsed
	s.metrics.CycleTotal(result)
	s.metrics.CycleDuration(elapsed)
	s.metrics.Pending(pending)
	if result == upstreamResultOK {
		s.metrics.LastSuccess(time.Now().UTC())
	}
}

func (s *Syncer) resolveRuntime(resp RuntimeResponse) (proxySettings, bool, error) {
	if resp.Config != nil {
		settings, err := settingsFromControl(resp.Config)
		if err != nil {
			return proxySettings{}, false, err
		}
		return settings, true, nil
	}
	if s.envProxyOK {
		return s.envProxy, true, nil
	}
	return proxySettings{}, false, nil
}

func (s *Syncer) applySettings(next proxySettings, version int64) {
	fingerprint := next.fingerprint()
	if s.proxy != nil && fingerprint == s.proxyFingerprint {
		return
	}
	s.proxy = s.buildProxy(next)
	s.proxyFingerprint = fingerprint
	s.runtimeSource = sourceOf(version)
	s.cfg.ProxyBaseURL = next.BaseURL
	s.cfg.ProxyUsername = next.Username
	s.cfg.ProxyPassword = next.Password
	s.cfg.Namespace = next.Namespace
	s.cfg.ProxyTimeout = next.Timeout
	s.configVersion = version
	s.writeLog(logEntry{
		action:     "config_applied",
		gateReason: s.runtimeSource,
		revision:   strconv.FormatInt(version, 10),
		namespace:  next.Namespace,
		durationMs: durationMillis(next.Timeout),
	})
}

func (s *Syncer) RunOnce(ctx context.Context) (CycleReport, error) {
	started := time.Now()
	report := CycleReport{}
	s.cycle++
	s.metrics.Discovered(0)
	roundCtx, cancel := context.WithTimeout(ctx, s.cfg.RoundTimeout)
	defer cancel()
	runtime, err := s.control.Runtime(roundCtx)
	if errors.Is(err, ErrRuntimeUnsupported) {
		runtime.Config = nil
		err = nil
	}
	if err != nil {
		s.finishCycle(&report, started, upstreamResultError, 0)
		s.writeLog(logEntry{level: levelError, action: "targets", err: err.Error()})
		return report, err
	}
	next, ok, resolveErr := s.resolveRuntime(runtime)
	if resolveErr != nil {
		s.metrics.UpstreamTotal(upstreamResultConfig)
		s.finishCycle(&report, started, upstreamResultError, 0)
		s.writeLog(logEntry{level: levelError, action: "config_invalid", err: resolveErr.Error()})
		return report, resolveErr
	}
	if !ok {
		s.runtimeSource = ""
		s.metrics.ConfigVersion(0)
		s.writeLog(logEntry{action: "config_missing", durationMs: durationMillis(time.Since(started))})
		s.finishCycle(&report, started, upstreamResultIdle, 0)
		return report, nil
	}
	s.applySettings(next, runtime.ConfigVersion)
	s.metrics.ConfigVersion(runtime.ConfigVersion)
	s.metrics.Targets(len(runtime.Targets))
	if len(runtime.Targets) == 0 {
		s.writeLog(logEntry{action: "targets_empty", durationMs: durationMillis(time.Since(started))})
		s.finishCycle(&report, started, upstreamResultOK, 0)
		return report, nil
	}
	report.Targets = len(runtime.Targets)
	cursors, err := s.control.Cursors(roundCtx, CursorFilter{})
	if err != nil {
		s.finishCycle(&report, started, upstreamResultError, 0)
		s.writeLog(logEntry{level: levelError, action: "cursors", err: err.Error()})
		return report, err
	}
	index := newCursorIndex(cursors)
	changes := newCursorChanges()
	skillSet, err := discoverSkills(roundCtx, s.proxy, s.cfg.Namespace)
	if err != nil {
		listResult := upstreamResultError
		if errors.Is(err, ErrProxyAuth) {
			listResult = upstreamResultAuth
		}
		if errors.Is(err, ErrProxyConfig) {
			listResult = upstreamResultConfig
		}
		s.metrics.UpstreamTotal(listResult)
		s.finishCycle(&report, started, upstreamResultError, 0)
		s.writeLog(logEntry{
			level: levelError, action: "list_failed", namespace: s.cfg.Namespace,
			gateReason: abortReason(err), err: err.Error(),
		})
		return report, err
	}
	report.Discovered = len(skillSet.Skills)
	s.metrics.Discovered(len(skillSet.Skills))
	s.writeLog(logEntry{
		action: "skills_discovered", namespace: s.cfg.Namespace,
		count: strconv.Itoa(len(skillSet.Skills)), pages: strconv.Itoa(skillSet.Pages),
	})
	cache := newDetailCache()
	ordered := make([]Target, len(runtime.Targets))
	copy(ordered, runtime.Targets)
	sort.SliceStable(ordered, func(i, j int) bool { return ordered[i].Service < ordered[j].Service })
	for _, target := range ordered {
		if err := s.syncTarget(roundCtx, target, skillSet, index, changes, cache, &report); err != nil {
			s.finishCycle(&report, started, upstreamResultError, 0)
			s.writeLog(logEntry{level: levelError, action: "round_aborted", service: target.Service, err: err.Error()})
			return report, err
		}
	}
	if roundCtx.Err() != nil {
		s.finishCycle(&report, started, upstreamResultError, 0)
		s.writeLog(logEntry{level: levelError, action: "round_aborted", err: roundCtx.Err().Error()})
		return report, roundCtx.Err()
	}
	pending := countPending(index, changes)
	if rows := changes.list(); len(rows) > 0 {
		if _, err := s.control.UpsertCursors(roundCtx, rows); err != nil {
			s.finishCycle(&report, started, upstreamResultError, pending)
			s.writeLog(logEntry{level: levelError, action: "cursor_upsert", err: err.Error()})
			return report, err
		}
	}
	s.finishCycle(&report, started, upstreamResultOK, pending)
	s.log.Printf("ts=%s level=%s cycle=%d action=round_summary targets=%d skills=%d hits=%d pushed=%d wouldPush=%d blocked=%d failed=%d skipped=%d batches=%d discovered=%d durationMs=%s",
		stamp(), levelInfo, s.cycle, report.Targets, report.Skills, report.Hits, report.Pushed,
		report.WouldPush, report.Blocked, report.Failed, report.SkippedNotS3, report.Batches,
		report.Discovered, durationMillis(report.Duration))
	return report, nil
}

func observedVersions(detail SkillDetail) string {
	parts := make([]string, 0, len(detail.Versions))
	for _, info := range detail.Versions {
		parts = append(parts, info.Version+":"+info.Status)
	}
	return strings.Join(parts, ",")
}

func abortReason(err error) string {
	if strings.Contains(err.Error(), "缺少必填参数") {
		return suspectedGetBodyReason
	}
	return ""
}

func (s *Syncer) syncTarget(ctx context.Context, target Target, set SkillSet, index cursorIndex, changes *cursorChanges, cache *detailCache, report *CycleReport) error {
	if target.StorageType != storageTypeS3 || !target.SyncEnabled {
		reason := unavailableNotS3
		if target.StorageType == storageTypeS3 {
			reason = unavailableUnreach
		}
		s.metrics.TargetUnavailable(reason)
		for _, item := range set.Skills {
			report.Skills++
			report.SkippedNotS3++
			s.metrics.SkillTotal(string(ActionSkippedNotS3))
			s.writeLog(logEntry{
				action: string(ActionSkippedNotS3), service: target.Service, skill: item.Name,
				namespace: s.cfg.Namespace, gateReason: reason,
			})
		}
		return nil
	}
	pending := []pendingSkill{}
	for _, item := range set.Skills {
		name := item.Name
		key := cursorKey{Namespace: s.cfg.Namespace, SkillName: name, Target: target.Service}
		current := index.get(key)
		report.Skills++
		if !item.Enable {
			s.recordBlocked(target, name, Decision{Action: ActionBlocked, Reason: gateReasonDisabled, EffectiveNS: s.cfg.Namespace}, item, report)
			continue
		}
		latest := strings.TrimSpace(item.Labels[latestLabelName])
		if latest != "" && current.State == stateApplied && current.ResolvedVersion == latest {
			report.Hits++
			s.metrics.SkillTotal(string(ActionHit))
			s.metrics.UpstreamTotal(upstreamResultOK)
			s.writeLog(logEntry{
				action: string(ActionHit), service: target.Service, skill: name,
				namespace: s.cfg.Namespace, resolvedVersion: latest, appliedVersion: current.AppliedVersion,
			})
			continue
		}
		detail, detailErr := cache.get(ctx, s.proxy, s.cfg.Namespace, name)
		if detailErr != nil {
			if errors.Is(detailErr, ErrProxyAuth) || errors.Is(detailErr, ErrProxyConfig) {
				s.metrics.UpstreamTotal(upstreamResultForError(detailErr))
				s.writeLog(logEntry{
					level: levelError, action: "round_aborted", service: target.Service,
					skill: name, namespace: s.cfg.Namespace, gateReason: abortReason(detailErr), err: detailErr.Error(),
				})
				return detailErr
			}
			report.Failed++
			s.metrics.SkillTotal(string(ActionPushFailed))
			s.metrics.UpstreamTotal(upstreamResultError)
			s.writeLog(logEntry{
				level: levelWarn, action: string(ActionPushFailed), service: target.Service,
				skill: name, namespace: s.cfg.Namespace, err: detailErr.Error(),
			})
			continue
		}
		decision := Decide(target, name, detail, nil, current, s.planOptions())
		switch decision.Action {
		case ActionBlocked:
			s.recordBlocked(target, name, decision, detail, report)
			continue
		case ActionHit:
			report.Hits++
			s.metrics.SkillTotal(string(ActionHit))
			s.metrics.UpstreamTotal(upstreamResultOK)
			s.writeLog(logEntry{
				action: string(ActionHit), service: target.Service, skill: name, namespace: decision.EffectiveNS,
				resolvedVersion: decision.Resolved, appliedVersion: current.AppliedVersion,
			})
			continue
		case ActionUpstreamGone, ActionWouldEvict:
			s.handleEvict(ctx, target, name, key, current, decision, changes, report)
			continue
		}
		if !decision.NeedPush {
			report.WouldPush++
			s.metrics.SkillTotal(string(ActionWouldPush))
			s.metrics.UpstreamTotal(upstreamResultOK)
			row := current
			row.Namespace = key.Namespace
			row.SkillName = key.SkillName
			row.Target = key.Target
			row.ResolvedVersion = decision.Resolved
			row.State = statePending
			row.LastError = ""
			changes.set(key, row)
			s.writeLog(logEntry{
				action: string(ActionWouldPush), service: target.Service, skill: name, namespace: decision.EffectiveNS,
				resolvedVersion: decision.Resolved, gateReason: decision.Reason,
			})
			continue
		}
		s.metrics.UpstreamTotal(upstreamResultOK)
		zipResult, downloadErr := s.proxy.Download(ctx, s.cfg.Namespace, name, decision.Resolved)
		if downloadErr != nil {
			if errors.Is(downloadErr, ErrUpstreamNotFound) {
				s.handleEvict(ctx, target, name, key, current, Decide(target, name, SkillDetail{}, downloadErr, current, s.planOptions()), changes, report)
				continue
			}
			if errors.Is(downloadErr, ErrProxyAuth) || errors.Is(downloadErr, ErrProxyConfig) {
				s.metrics.UpstreamTotal(upstreamResultForError(downloadErr))
				s.writeLog(logEntry{
					level: levelError, action: "round_aborted", service: target.Service, skill: name,
					namespace: s.cfg.Namespace, gateReason: abortReason(downloadErr), err: downloadErr.Error(),
				})
				return downloadErr
			}
			report.Failed++
			s.metrics.UpstreamTotal(upstreamResultError)
			s.writeLog(logEntry{
				level: levelWarn, action: string(ActionPushFailed), service: target.Service, skill: name,
				namespace: s.cfg.Namespace, err: downloadErr.Error(),
			})
			continue
		}
		s.metrics.UpstreamTotal(upstreamResultOK)
		if zipResult.ResolvedVersion != decision.Resolved {
			s.writeLog(logEntry{
				level: levelWarn, action: "resolved_version_mismatch", service: target.Service, skill: name,
				namespace: s.cfg.Namespace, resolvedVersion: zipResult.ResolvedVersion, observedVersion: decision.Resolved,
			})
		}
		if err := checkZip(name, zipResult.Bytes, s.cfg.MaxZipBytes); err != nil {
			report.Failed++
			s.metrics.SkillTotal(string(ActionPushFailed))
			row := current
			row.Namespace = key.Namespace
			row.SkillName = key.SkillName
			row.Target = key.Target
			row.ResolvedVersion = decision.Resolved
			row.State = stateFailed
			row.LastError = err.Error()
			changes.set(key, row)
			s.writeLog(logEntry{
				level: levelWarn, action: string(ActionPushFailed), service: target.Service, skill: name,
				namespace: s.cfg.Namespace, resolvedVersion: decision.Resolved, err: err.Error(),
			})
			continue
		}
		md5Source := md5SourceLocal
		if zipResult.MD5FromHeader {
			md5Source = md5SourceHeader
		}
		pending = append(pending, pendingSkill{
			key:             key,
			file:            ZipFile{Name: name, Body: zipResult.Bytes},
			md5:             zipResult.MD5,
			md5Source:       md5Source,
			resolvedVersion: decision.Resolved,
			appliedVersion:  zipResult.ResolvedVersion,
			current:         current,
		})
	}
	if err := s.handleAbsent(ctx, target, set, index, changes, report); err != nil {
		return err
	}
	return s.pushPending(ctx, target, pending, changes, report)
}

func (s *Syncer) handleAbsent(ctx context.Context, target Target, set SkillSet, index cursorIndex, changes *cursorChanges, report *CycleReport) error {
	known := make(map[string]bool, len(set.Skills))
	for _, item := range set.Skills {
		known[item.Name] = true
	}
	names := []string{}
	for key, row := range index {
		if key.Target != target.Service || key.Namespace != s.cfg.Namespace {
			continue
		}
		if row.State == stateEvicted || row.AppliedName == "" {
			continue
		}
		if known[key.SkillName] {
			continue
		}
		names = append(names, key.SkillName)
	}
	sort.Strings(names)
	if len(names) > evictBurstLimit {
		s.writeLog(logEntry{
			level: levelWarn, action: "evict_refused", service: target.Service,
			namespace: s.cfg.Namespace, gateReason: "evict_burst_limit", count: strconv.Itoa(len(names)),
		})
		return nil
	}
	for _, name := range names {
		key := cursorKey{Namespace: s.cfg.Namespace, SkillName: name, Target: target.Service}
		current := index.get(key)
		decision := Decide(target, name, SkillDetail{}, ErrUpstreamNotFound, current, s.planOptions())
		s.handleEvict(ctx, target, name, key, current, decision, changes, report)
	}
	return nil
}

func (s *Syncer) recordBlocked(target Target, name string, decision Decision, detail SkillDetail, report *CycleReport) {
	report.Blocked++
	if decision.Reason == gateReasonDisabled {
		report.BlockedDisabled++
	}
	if strings.HasPrefix(decision.Reason, gateReasonStatusPrefix) || decision.Reason == gateReasonNoOnlineVersion {
		report.BlockedNotOnline++
	}
	s.metrics.SkillTotal(string(ActionBlocked))
	s.metrics.UpstreamTotal(gateResultKey(decision.Reason))
	s.writeLog(logEntry{
		action: string(ActionBlocked), service: target.Service, skill: name, namespace: decision.EffectiveNS,
		resolvedVersion: decision.Resolved, observedVersion: observedVersions(detail), gateReason: decision.Reason,
	})
}

func (s *Syncer) handleEvict(ctx context.Context, target Target, name string, key cursorKey, current Cursor, decision Decision, changes *cursorChanges, report *CycleReport) {
	report.UpstreamGone++
	s.metrics.UpstreamTotal(upstreamResultMissing)
	row := current
	row.Namespace = key.Namespace
	row.SkillName = key.SkillName
	row.Target = key.Target
	if !decision.NeedEvict {
		row.State = stateUpstreamMissing
		row.LastError = ""
		changes.set(key, row)
		s.metrics.SkillTotal(string(ActionUpstreamGone))
		s.writeLog(logEntry{
			action: string(ActionUpstreamGone), service: target.Service, skill: name, namespace: key.Namespace,
			appliedVersion: current.AppliedVersion, gateReason: reasonNotFound,
		})
		return
	}
	if err := s.writer.DeleteSkill(ctx, target.BaseURL, current.AppliedName); err != nil {
		row.State = stateUpstreamMissing
		row.LastError = err.Error()
		changes.set(key, row)
		report.Failed++
		s.metrics.SkillTotal(string(ActionUpstreamGone))
		s.writeLog(logEntry{
			level: levelWarn, action: string(ActionUpstreamGone), service: target.Service, skill: name,
			namespace: key.Namespace, appliedVersion: current.AppliedVersion, err: err.Error(),
		})
		return
	}
	row.State = stateEvicted
	row.LastError = ""
	changes.set(key, row)
	s.metrics.SkillTotal(string(ActionEvicted))
	s.writeLog(logEntry{
		action: string(ActionEvicted), service: target.Service, skill: name, namespace: key.Namespace,
		appliedVersion: current.AppliedVersion, gateReason: reasonNotFound,
	})
}

func (s *Syncer) pushPending(ctx context.Context, target Target, pending []pendingSkill, changes *cursorChanges, report *CycleReport) error {
	for _, batch := range chunkZips(pending, s.cfg.MaxBatch, s.cfg.MaxBatchBytes) {
		report.Batches++
		zips := make([]ZipFile, 0, len(batch))
		for _, item := range batch {
			zips = append(zips, item.file)
		}
		result, err := s.writer.PushBatch(ctx, target.BaseURL, zips)
		if err != nil {
			s.metrics.BatchTotal(target.Service, "failed")
			if errors.Is(err, ErrTargetReadOnly) {
				s.metrics.TargetUnavailable(unavailableReadOnly)
				for _, item := range batch {
					row := item.current
					row.Namespace = item.key.Namespace
					row.SkillName = item.key.SkillName
					row.Target = item.key.Target
					row.State = stateSkippedNotS3
					row.LastError = err.Error()
					changes.set(item.key, row)
					report.SkippedNotS3++
					s.metrics.SkillTotal(string(ActionSkippedNotS3))
					s.writeLog(logEntry{
						action: string(ActionSkippedNotS3), service: target.Service, skill: item.file.Name,
						namespace: item.key.Namespace, gateReason: unavailableReadOnly,
					})
				}
				return nil
			}
			for _, item := range batch {
				row := item.current
				row.Namespace = item.key.Namespace
				row.SkillName = item.key.SkillName
				row.Target = item.key.Target
				row.ResolvedVersion = item.resolvedVersion
				row.State = stateFailed
				row.LastError = err.Error()
				changes.set(item.key, row)
				report.Failed++
				s.metrics.SkillTotal(string(ActionPushFailed))
				s.writeLog(logEntry{
					level: levelWarn, action: string(ActionPushFailed), service: target.Service,
					skill: item.file.Name, namespace: item.key.Namespace, resolvedVersion: item.resolvedVersion,
					batchSize: strconv.Itoa(len(batch)), err: err.Error(),
				})
			}
			continue
		}
		s.metrics.BatchTotal(target.Service, upstreamResultOK)
		for index, item := range batch {
			appliedName := item.file.Name
			if index < len(result.Names) && strings.TrimSpace(result.Names[index]) != "" {
				appliedName = strings.TrimSpace(result.Names[index])
			}
			row := item.current
			row.Namespace = item.key.Namespace
			row.SkillName = item.key.SkillName
			row.Target = item.key.Target
			row.MD5 = item.md5
			row.ResolvedVersion = item.resolvedVersion
			row.AppliedVersion = item.appliedVersion
			row.AppliedMD5 = item.md5
			row.AppliedName = appliedName
			row.State = stateApplied
			row.LastError = ""
			changes.set(item.key, row)
			report.Pushed++
			s.metrics.SkillTotal(string(ActionPushed))
			s.writeLog(logEntry{
				action: string(ActionPushed), service: target.Service, skill: item.file.Name,
				namespace: item.key.Namespace, resolvedVersion: item.resolvedVersion,
				appliedVersion: item.appliedVersion, md5: item.md5, md5Source: item.md5Source,
				batchSize: strconv.Itoa(len(batch)), revision: strconv.FormatInt(result.Revision, 10),
			})
		}
	}
	return nil
}
