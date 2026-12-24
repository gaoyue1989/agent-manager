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
	minSourceBudget        = 10 * time.Second
	unboundedBudget        = time.Duration(1) << 62
)

type CycleReport struct {
	Targets          int
	Skills           int
	Hits             int
	Pushed           int
	Failed           int
	SkippedNotS3     int
	UpstreamGone     int
	WouldPush        int
	Blocked          int
	BlockedDisabled  int
	BlockedNotOnline int
	Discovered       int
	Sources          int
	SourcesInvalid   int
	BlockedConflict  int
	Batches          int
	Duration         time.Duration
}

type sourceRoundError struct {
	Result string
	Err    error
}

func (e *sourceRoundError) Error() string {
	return e.Err.Error()
}

func (e *sourceRoundError) Unwrap() error {
	return e.Err
}

func sourceRoundResult(err error) string {
	var roundErr *sourceRoundError
	if errors.As(err, &roundErr) {
		return roundErr.Result
	}
	return sourceReasonRoundAborted
}

type claimTable struct {
	owners map[string]map[string]uint64
}

func newClaimTable() *claimTable {
	return &claimTable{owners: map[string]map[string]uint64{}}
}

func (c *claimTable) claim(id uint64, skills []SkillDetail, targets []Target) {
	for _, item := range skills {
		if !claimableSkill(item) {
			continue
		}
		byTarget := c.owners[item.Name]
		if byTarget == nil {
			byTarget = map[string]uint64{}
			c.owners[item.Name] = byTarget
		}
		for _, target := range targets {
			if _, exists := byTarget[target.Service]; exists {
				continue
			}
			byTarget[target.Service] = id
		}
	}
}

func claimableSkill(item SkillDetail) bool {
	if !item.Enable {
		return false
	}
	return item.OnlineCnt > 0 || strings.TrimSpace(item.Labels[latestLabelName]) != ""
}

func (c *claimTable) owner(name, targetService string) uint64 {
	return c.owners[name][targetService]
}

type Syncer struct {
	cfg         Config
	sources     map[uint64]*sourceRuntime
	sourceOrder []uint64
	control     ControlClient
	writer      BatchWriter
	metrics     *Metrics
	log         *log.Logger
	running     atomic.Bool
	failures    int
	cycle       int
	round       func(context.Context) (CycleReport, error)
	wait        func(context.Context, time.Duration)

	envProxy         proxySettings
	envProxyOK       bool
	buildProxy       func(proxySettings) ProxyClient
	proxy            ProxyClient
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

func sourceID(id uint64) string {
	return strconv.FormatUint(id, 10)
}

func (s *Syncer) redactAll(text string) string {
	out := redactConfigSecrets(text, s.cfg)
	if s.envProxyOK {
		out = redactSecret(out, s.envProxy.Password)
	}
	for _, source := range s.sources {
		if source == nil {
			continue
		}
		out = redactSecret(out, source.Settings.Password)
	}
	return out
}

func (s *Syncer) writeLog(entry logEntry) {
	entry.cycle = s.cycle
	entry.err = s.redactAll(entry.err)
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
				err:   s.redactAll(err.Error()),
			}.render(), s.failures, wait)
			s.waitFor(ctx, wait)
			continue
		}
		s.failures = 0
		s.waitFor(ctx, s.cfg.Interval)
	}
}

func (s *Syncer) planOptions(source sourceRuntime) PlanOptions {
	return PlanOptions{
		Apply:     s.cfg.Apply,
		Allowlist: s.cfg.Allowlist,
		Namespace: source.Settings.Namespace,
		Evict:     s.cfg.Evict,
	}
}

func (s *Syncer) finishCycle(report *CycleReport, started time.Time, result string, pending int) {
	elapsed := time.Since(started)
	report.Duration = elapsed
	s.metrics.CycleTotal(result)
	s.metrics.CycleDuration(elapsed)
	s.metrics.Pending(pending)
	if result == upstreamResultOK || result == cycleResultPartial {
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

func (s *Syncer) applySources(sources []sourceRuntime, version int64) {
	if s.sources == nil {
		s.sources = map[uint64]*sourceRuntime{}
	}
	active := make(map[uint64]bool, len(sources))
	order := make([]uint64, 0, len(sources))
	for index := range sources {
		item := sources[index]
		active[item.ID] = true
		order = append(order, item.ID)
		if existing, ok := s.sources[item.ID]; ok && existing != nil && existing.Proxy != nil && existing.Fingerprint == item.Fingerprint {
			continue
		}
		next := item
		reused := false
		if s.proxy != nil && s.proxyFingerprint == item.Fingerprint {
			next.Proxy = s.proxy
			reused = true
		} else {
			next.Proxy = s.buildProxy(item.Settings)
		}
		s.sources[item.ID] = &next
		if !reused {
			s.writeLog(logEntry{
				action:     "config_applied",
				gateReason: sourceOf(version),
				source:     sourceID(item.ID),
				revision:   strconv.FormatInt(version, 10),
				namespace:  item.Settings.Namespace,
				durationMs: durationMillis(item.Settings.Timeout),
			})
		}
	}
	for id := range s.sources {
		if !active[id] {
			delete(s.sources, id)
		}
	}
	s.sourceOrder = order
	s.runtimeSource = sourceOf(version)
	s.configVersion = version
	if len(sources) == 0 {
		return
	}
	first := sources[0].Settings
	if entry, ok := s.sources[sources[0].ID]; ok && entry != nil {
		s.proxy = entry.Proxy
		s.proxyFingerprint = entry.Fingerprint
	}
	s.cfg.ProxyBaseURL = first.BaseURL
	s.cfg.ProxyUsername = first.Username
	s.cfg.ProxyPassword = first.Password
	s.cfg.Namespace = first.Namespace
	s.cfg.ProxyTimeout = first.Timeout
}

func (s *Syncer) applySettings(next proxySettings, version int64) {
	s.applySources([]sourceRuntime{{ID: singleSourceID, Settings: next, Fingerprint: next.fingerprint()}}, version)
}

func remainingBudget(ctx context.Context) time.Duration {
	deadline, ok := ctx.Deadline()
	if !ok {
		return unboundedBudget
	}
	return time.Until(deadline)
}

func orderedTargets(targets []Target) []Target {
	ordered := make([]Target, len(targets))
	copy(ordered, targets)
	sort.SliceStable(ordered, func(i, j int) bool { return ordered[i].Service < ordered[j].Service })
	return ordered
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
		runtime.Sources = nil
		err = nil
	}
	if err != nil {
		s.finishCycle(&report, started, upstreamResultError, 0)
		s.writeLog(logEntry{level: levelError, action: "targets", err: err.Error()})
		return report, err
	}
	sources, problems := s.resolveSources(runtime)
	report.SourcesInvalid = len(problems)
	for _, problem := range problems {
		s.metrics.SourceInvalid(problem.Reason)
		s.writeLog(logEntry{
			level: levelError, action: "source_invalid", source: sourceID(problem.ID),
			gateReason: problem.Reason, err: problem.Err.Error(),
		})
	}
	if len(sources) == 0 {
		if len(problems) > 0 {
			s.metrics.Sources(0)
			s.metrics.UpstreamTotal(upstreamResultConfig)
			s.finishCycle(&report, started, upstreamResultError, 0)
			s.writeLog(logEntry{level: levelError, action: "config_invalid", err: problems[0].Err.Error()})
			return report, problems[0].Err
		}
		s.runtimeSource = ""
		s.metrics.ConfigVersion(0)
		s.metrics.Sources(0)
		s.writeLog(logEntry{action: "config_missing", durationMs: durationMillis(time.Since(started))})
		s.finishCycle(&report, started, upstreamResultIdle, 0)
		return report, nil
	}
	s.applySources(sources, runtime.ConfigVersion)
	for i := range sources {
		if entry, ok := s.sources[sources[i].ID]; ok && entry != nil {
			sources[i].Proxy = entry.Proxy
		}
	}
	s.metrics.ConfigVersion(runtime.ConfigVersion)
	s.metrics.Sources(len(sources))
	targetCount := 0
	seenTargets := map[string]bool{}
	for _, source := range sources {
		for _, target := range source.Targets {
			if seenTargets[target.Service] {
				continue
			}
			seenTargets[target.Service] = true
			targetCount++
		}
	}
	s.metrics.Targets(targetCount)
	report.Sources = len(sources)
	result := upstreamResultOK
	if report.SourcesInvalid > 0 {
		result = cycleResultPartial
	}
	if targetCount == 0 {
		s.writeLog(logEntry{action: "targets_empty", durationMs: durationMillis(time.Since(started))})
		s.finishCycle(&report, started, result, 0)
		return report, nil
	}
	report.Targets = targetCount
	cursors, err := s.control.Cursors(roundCtx, CursorFilter{})
	if err != nil {
		s.finishCycle(&report, started, upstreamResultError, 0)
		s.writeLog(logEntry{level: levelError, action: "cursors", err: err.Error()})
		return report, err
	}
	index := newCursorIndex(cursors)
	tracker := newPendingTracker(index)
	claims := newClaimTable()
	failures := 0
	successes := 0
	var firstErr error
	for position, source := range sources {
		if len(source.Targets) == 0 {
			s.metrics.SourceRound(sourceReasonNoTargets)
			s.writeLog(logEntry{
				level: levelWarn, action: "source_skipped", source: sourceID(source.ID),
				gateReason: sourceReasonNoTargets,
				err:        "no target services bound to source",
			})
			continue
		}
		if position > 0 && remainingBudget(roundCtx) < minSourceBudget {
			s.metrics.SourceRound(sourceReasonBudgetExhausted)
			s.writeLog(logEntry{
				level: levelWarn, action: "source_skipped", source: sourceID(source.ID),
				gateReason: sourceReasonBudgetExhausted,
				err:        "remaining round budget is below " + minSourceBudget.String(),
			})
			failures++
			if firstErr == nil {
				firstErr = errors.New("round budget exhausted before source " + sourceID(source.ID))
			}
			continue
		}
		changes := newCursorChanges()
		if roundErr := s.runSourceRound(roundCtx, source, index, changes, claims, &report); roundErr != nil {
			s.metrics.SourceRound(sourceRoundResult(roundErr))
			failures++
			if firstErr == nil {
				firstErr = roundErr
			}
			continue
		}
		if flushErr := s.flushCursors(roundCtx, changes); flushErr != nil {
			s.metrics.SourceRound(sourceReasonCursorUpsertFailed)
			s.writeLog(logEntry{
				level: levelError, action: "cursor_upsert", source: sourceID(source.ID), err: flushErr.Error(),
			})
			failures++
			if firstErr == nil {
				firstErr = flushErr
			}
			continue
		}
		tracker.apply(changes)
		s.metrics.SourceRound(sourceRoundOK)
		successes++
	}
	if failures > 0 {
		result = cycleResultPartial
	}
	if successes == 0 {
		result = upstreamResultError
	}
	s.finishCycle(&report, started, result, tracker.pending())
	if result == upstreamResultError {
		failure := firstErr
		if failure == nil {
			failure = errors.New("round aborted: no source completed")
		}
		s.writeLog(logEntry{level: levelError, action: "round_aborted", err: failure.Error()})
		return report, failure
	}
	s.log.Printf("ts=%s level=%s cycle=%d action=round_summary targets=%d skills=%d hits=%d pushed=%d wouldPush=%d blocked=%d failed=%d skipped=%d batches=%d discovered=%d sources=%d sourcesInvalid=%d conflict=%d durationMs=%s",
		stamp(), levelInfo, s.cycle, report.Targets, report.Skills, report.Hits, report.Pushed,
		report.WouldPush, report.Blocked, report.Failed, report.SkippedNotS3, report.Batches,
		report.Discovered, report.Sources, report.SourcesInvalid, report.BlockedConflict, durationMillis(report.Duration))
	return report, nil
}

func (s *Syncer) runSourceRound(ctx context.Context, source sourceRuntime, index cursorIndex, changes *cursorChanges, claims *claimTable, report *CycleReport) error {
	namespace := source.Settings.Namespace
	skillSet, err := discoverSkills(ctx, source.Proxy, namespace)
	if err != nil {
		listResult := upstreamResultError
		if errors.Is(err, ErrProxyAuth) {
			listResult = upstreamResultAuth
		}
		if errors.Is(err, ErrProxyConfig) {
			listResult = upstreamResultConfig
		}
		s.metrics.UpstreamTotal(listResult)
		s.writeLog(logEntry{
			level: levelError, action: "list_failed", source: sourceID(source.ID), namespace: namespace,
			gateReason: abortReason(err), err: err.Error(),
		})
		return &sourceRoundError{Result: sourceReasonListFailed, Err: err}
	}
	claims.claim(source.ID, skillSet.Skills, source.Targets)
	report.Discovered += len(skillSet.Skills)
	s.metrics.Discovered(report.Discovered)
	s.writeLog(logEntry{
		action: "skills_discovered", source: sourceID(source.ID), namespace: namespace,
		count: strconv.Itoa(len(skillSet.Skills)), pages: strconv.Itoa(skillSet.Pages),
	})
	cache := newDetailCache()
	for _, target := range source.Targets {
		if err := s.syncTarget(ctx, source, target, skillSet, index, changes, cache, claims, report); err != nil {
			s.writeLog(logEntry{
				level: levelError, action: "round_aborted", source: sourceID(source.ID),
				service: target.Service, err: err.Error(),
			})
			return &sourceRoundError{Result: sourceReasonRoundAborted, Err: err}
		}
	}
	if err := ctx.Err(); err != nil {
		return &sourceRoundError{Result: sourceReasonRoundAborted, Err: err}
	}
	return nil
}

func (s *Syncer) flushCursors(ctx context.Context, changes *cursorChanges) error {
	rows := changes.list()
	if len(rows) == 0 {
		return nil
	}
	_, err := s.control.UpsertCursors(ctx, rows)
	return err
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

func (s *Syncer) syncTarget(ctx context.Context, source sourceRuntime, target Target, set SkillSet, index cursorIndex, changes *cursorChanges, cache *detailCache, claims *claimTable, report *CycleReport) error {
	namespace := source.Settings.Namespace
	origin := sourceID(source.ID)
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
				action: string(ActionSkippedNotS3), source: origin, service: target.Service, skill: item.Name,
				namespace: namespace, gateReason: reason,
			})
		}
		return nil
	}
	pending := []pendingSkill{}
	for _, item := range set.Skills {
		name := item.Name
		key := cursorKey{Source: source.ID, Namespace: namespace, SkillName: name, Target: target.Service}
		current := index.get(key)
		report.Skills++
		if !item.Enable {
			s.recordBlocked(source, target, name, Decision{Action: ActionBlocked, Reason: gateReasonDisabled, EffectiveNS: namespace}, item, report)
			continue
		}
		if owner := claims.owner(name, target.Service); owner != 0 && owner != source.ID {
			s.recordConflict(source, target, name, owner, key, current, changes, report)
			continue
		}
		latest := strings.TrimSpace(item.Labels[latestLabelName])
		if latest != "" && current.State == stateApplied && current.ResolvedVersion == latest {
			report.Hits++
			s.metrics.SkillTotal(string(ActionHit))
			s.metrics.UpstreamTotal(upstreamResultOK)
			s.writeLog(logEntry{
				action: string(ActionHit), source: origin, service: target.Service, skill: name,
				namespace: namespace, resolvedVersion: latest, appliedVersion: current.AppliedVersion,
			})
			continue
		}
		detail, detailErr := cache.get(ctx, source.Proxy, namespace, name)
		if detailErr != nil {
			if errors.Is(detailErr, ErrProxyAuth) || errors.Is(detailErr, ErrProxyConfig) {
				s.metrics.UpstreamTotal(upstreamResultForError(detailErr))
				s.writeLog(logEntry{
					level: levelError, action: "round_aborted", source: origin, service: target.Service,
					skill: name, namespace: namespace, gateReason: abortReason(detailErr), err: detailErr.Error(),
				})
				return detailErr
			}
			report.Failed++
			s.metrics.SkillTotal(string(ActionPushFailed))
			s.metrics.UpstreamTotal(upstreamResultError)
			s.writeLog(logEntry{
				level: levelWarn, action: string(ActionPushFailed), source: origin, service: target.Service,
				skill: name, namespace: namespace, err: detailErr.Error(),
			})
			continue
		}
		decision := Decide(target, name, detail, nil, current, s.planOptions(source))
		switch decision.Action {
		case ActionBlocked:
			s.recordBlocked(source, target, name, decision, detail, report)
			continue
		case ActionHit:
			report.Hits++
			s.metrics.SkillTotal(string(ActionHit))
			s.metrics.UpstreamTotal(upstreamResultOK)
			s.writeLog(logEntry{
				action: string(ActionHit), source: origin, service: target.Service, skill: name, namespace: decision.EffectiveNS,
				resolvedVersion: decision.Resolved, appliedVersion: current.AppliedVersion,
			})
			continue
		case ActionUpstreamGone, ActionWouldEvict:
			s.handleEvict(ctx, source, target, name, key, current, decision, changes, report)
			continue
		}
		if !decision.NeedPush {
			report.WouldPush++
			s.metrics.SkillTotal(string(ActionWouldPush))
			s.metrics.UpstreamTotal(upstreamResultOK)
			row := current
			row.ResolvedVersion = decision.Resolved
			row.State = statePending
			row.LastError = ""
			changes.set(key, row)
			s.writeLog(logEntry{
				action: string(ActionWouldPush), source: origin, service: target.Service, skill: name, namespace: decision.EffectiveNS,
				resolvedVersion: decision.Resolved, gateReason: decision.Reason,
			})
			continue
		}
		s.metrics.UpstreamTotal(upstreamResultOK)
		zipResult, downloadErr := source.Proxy.Download(ctx, namespace, name, decision.Resolved)
		if downloadErr != nil {
			if errors.Is(downloadErr, ErrUpstreamNotFound) {
				s.handleEvict(ctx, source, target, name, key, current, Decide(target, name, SkillDetail{}, downloadErr, current, s.planOptions(source)), changes, report)
				continue
			}
			if errors.Is(downloadErr, ErrProxyAuth) || errors.Is(downloadErr, ErrProxyConfig) {
				s.metrics.UpstreamTotal(upstreamResultForError(downloadErr))
				s.writeLog(logEntry{
					level: levelError, action: "round_aborted", source: origin, service: target.Service, skill: name,
					namespace: namespace, gateReason: abortReason(downloadErr), err: downloadErr.Error(),
				})
				return downloadErr
			}
			report.Failed++
			s.metrics.UpstreamTotal(upstreamResultError)
			s.writeLog(logEntry{
				level: levelWarn, action: string(ActionPushFailed), source: origin, service: target.Service, skill: name,
				namespace: namespace, err: downloadErr.Error(),
			})
			continue
		}
		s.metrics.UpstreamTotal(upstreamResultOK)
		if zipResult.ResolvedVersion != decision.Resolved {
			s.writeLog(logEntry{
				level: levelWarn, action: "resolved_version_mismatch", source: origin, service: target.Service, skill: name,
				namespace: namespace, resolvedVersion: zipResult.ResolvedVersion, observedVersion: decision.Resolved,
			})
		}
		if err := checkZip(name, zipResult.Bytes, s.cfg.MaxZipBytes); err != nil {
			report.Failed++
			s.metrics.SkillTotal(string(ActionPushFailed))
			row := current
			row.ResolvedVersion = decision.Resolved
			row.State = stateFailed
			row.LastError = err.Error()
			changes.set(key, row)
			s.writeLog(logEntry{
				level: levelWarn, action: string(ActionPushFailed), source: origin, service: target.Service, skill: name,
				namespace: namespace, resolvedVersion: decision.Resolved, err: err.Error(),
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
	if err := s.handleAbsent(ctx, source, target, set, index, changes, report); err != nil {
		return err
	}
	return s.pushPending(ctx, source, target, pending, changes, report)
}

func (s *Syncer) handleAbsent(ctx context.Context, source sourceRuntime, target Target, set SkillSet, index cursorIndex, changes *cursorChanges, report *CycleReport) error {
	namespace := source.Settings.Namespace
	known := make(map[string]bool, len(set.Skills))
	for _, item := range set.Skills {
		known[item.Name] = true
	}
	names := []string{}
	for key, row := range index {
		if key.Source != source.ID || key.Target != target.Service || key.Namespace != namespace {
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
			level: levelWarn, action: "evict_refused", source: sourceID(source.ID), service: target.Service,
			namespace: namespace, gateReason: "evict_burst_limit", count: strconv.Itoa(len(names)),
		})
		return nil
	}
	for _, name := range names {
		key := cursorKey{Source: source.ID, Namespace: namespace, SkillName: name, Target: target.Service}
		current := index.get(key)
		decision := Decide(target, name, SkillDetail{}, ErrUpstreamNotFound, current, s.planOptions(source))
		s.handleEvict(ctx, source, target, name, key, current, decision, changes, report)
	}
	return nil
}

func (s *Syncer) recordBlocked(source sourceRuntime, target Target, name string, decision Decision, detail SkillDetail, report *CycleReport) {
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
		action: string(ActionBlocked), source: sourceID(source.ID), service: target.Service, skill: name,
		namespace: decision.EffectiveNS, resolvedVersion: decision.Resolved,
		observedVersion: observedVersions(detail), gateReason: decision.Reason,
	})
}

func (s *Syncer) recordConflict(source sourceRuntime, target Target, name string, owner uint64, key cursorKey, current Cursor, changes *cursorChanges, report *CycleReport) {
	lastError := gateReasonNameConflict + ": owned by source " + sourceID(owner)
	if current.State != stateBlockedConflict || current.LastError != lastError {
		row := current
		row.State = stateBlockedConflict
		row.LastError = lastError
		changes.set(key, row)
	}
	report.Blocked++
	report.BlockedConflict++
	s.metrics.SkillTotal(string(ActionBlocked))
	s.metrics.UpstreamTotal(gateResultKey(gateReasonNameConflict))
	s.metrics.ConflictTotal()
	s.writeLog(logEntry{
		action: string(ActionBlocked), source: sourceID(source.ID), service: target.Service, skill: name,
		namespace: key.Namespace, gateReason: gateReasonNameConflict, err: lastError,
	})
}

func (s *Syncer) handleEvict(ctx context.Context, source sourceRuntime, target Target, name string, key cursorKey, current Cursor, decision Decision, changes *cursorChanges, report *CycleReport) {
	origin := sourceID(source.ID)
	report.UpstreamGone++
	s.metrics.UpstreamTotal(upstreamResultMissing)
	row := current
	if !decision.NeedEvict {
		row.State = stateUpstreamMissing
		row.LastError = ""
		changes.set(key, row)
		s.metrics.SkillTotal(string(ActionUpstreamGone))
		s.writeLog(logEntry{
			action: string(ActionUpstreamGone), source: origin, service: target.Service, skill: name, namespace: key.Namespace,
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
			level: levelWarn, action: string(ActionUpstreamGone), source: origin, service: target.Service, skill: name,
			namespace: key.Namespace, appliedVersion: current.AppliedVersion, err: err.Error(),
		})
		return
	}
	row.State = stateEvicted
	row.LastError = ""
	changes.set(key, row)
	s.metrics.SkillTotal(string(ActionEvicted))
	s.writeLog(logEntry{
		action: string(ActionEvicted), source: origin, service: target.Service, skill: name, namespace: key.Namespace,
		appliedVersion: current.AppliedVersion, gateReason: reasonNotFound,
	})
}

func (s *Syncer) pushPending(ctx context.Context, source sourceRuntime, target Target, pending []pendingSkill, changes *cursorChanges, report *CycleReport) error {
	origin := sourceID(source.ID)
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
					row.State = stateSkippedNotS3
					row.LastError = err.Error()
					changes.set(item.key, row)
					report.SkippedNotS3++
					s.metrics.SkillTotal(string(ActionSkippedNotS3))
					s.writeLog(logEntry{
						action: string(ActionSkippedNotS3), source: origin, service: target.Service, skill: item.file.Name,
						namespace: item.key.Namespace, gateReason: unavailableReadOnly,
					})
				}
				return nil
			}
			for _, item := range batch {
				row := item.current
				row.ResolvedVersion = item.resolvedVersion
				row.State = stateFailed
				row.LastError = err.Error()
				changes.set(item.key, row)
				report.Failed++
				s.metrics.SkillTotal(string(ActionPushFailed))
				s.writeLog(logEntry{
					level: levelWarn, action: string(ActionPushFailed), source: origin, service: target.Service,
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
				action: string(ActionPushed), source: origin, service: target.Service, skill: item.file.Name,
				namespace: item.key.Namespace, resolvedVersion: item.resolvedVersion,
				appliedVersion: item.appliedVersion, md5: item.md5, md5Source: item.md5Source,
				batchSize: strconv.Itoa(len(batch)), revision: strconv.FormatInt(result.Revision, 10),
			})
		}
	}
	return nil
}
