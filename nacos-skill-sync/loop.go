package main

import (
	"context"
	"log"
	"math/rand"
	"sync/atomic"
	"time"
)

const (
	maxBackoffShift = 4
	maxBackoffFloor = 5 * time.Minute
)

type CycleReport struct {
	Targets, Skills, Hits, Pushed, Failed, SkippedNotS3, UpstreamGone, WouldPush int
	Blocked, BlockedDisabled, BlockedNotOnline, Conflicts                        int
	Batches                                                                      int
	Duration                                                                     time.Duration
}

type Syncer struct {
	cfg      Config
	metrics  *Metrics
	log      *log.Logger
	running  atomic.Bool
	failures int
	cycle    int
	round    func(context.Context) (CycleReport, error)
	wait     func(context.Context, time.Duration)
}

func buildSyncer(cfg Config, metrics *Metrics, logger *log.Logger) *Syncer {
	return &Syncer{cfg: cfg, metrics: metrics, log: logger, wait: sleepCtx}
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

func (s *Syncer) RunOnce(ctx context.Context) (CycleReport, error) {
	return CycleReport{}, nil
}
