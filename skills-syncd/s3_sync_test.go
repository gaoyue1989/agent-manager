package main

import (
	"archive/tar"
	"bytes"
	"compress/gzip"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"log"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
)

type mockS3Object struct {
	data []byte
	etag string
}

type mockS3Server struct {
	mu      sync.Mutex
	objects map[string]mockS3Object
	gets    map[string]int
}

func newMockS3Server() *mockS3Server {
	return &mockS3Server{
		objects: make(map[string]mockS3Object),
		gets:    make(map[string]int),
	}
}

func (m *mockS3Server) put(key string, data []byte) {
	m.mu.Lock()
	defer m.mu.Unlock()
	sum := sha256.Sum256(data)
	m.objects[key] = mockS3Object{data: data, etag: `"` + hex.EncodeToString(sum[:8]) + `"`}
}

func (m *mockS3Server) handler() http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		m.mu.Lock()
		defer m.mu.Unlock()
		trimmed := strings.TrimPrefix(r.URL.Path, "/")
		parts := strings.SplitN(trimmed, "/", 2)
		if r.URL.Query().Get("list-type") == "2" {
			prefix := r.URL.Query().Get("prefix")
			var b strings.Builder
			b.WriteString(`<?xml version="1.0" encoding="UTF-8"?><ListBucketResult><IsTruncated>false</IsTruncated>`)
			for k := range m.objects {
				if strings.HasPrefix(k, prefix) {
					fmt.Fprintf(&b, "<Contents><Key>%s</Key></Contents>", k)
				}
			}
			b.WriteString(`</ListBucketResult>`)
			w.Header().Set("Content-Type", "application/xml")
			_, _ = w.Write([]byte(b.String()))
			return
		}
		if len(parts) != 2 {
			w.WriteHeader(http.StatusNotFound)
			return
		}
		key := parts[1]
		obj, ok := m.objects[key]
		if !ok {
			w.WriteHeader(http.StatusNotFound)
			return
		}
		if r.Header.Get("If-None-Match") == obj.etag {
			w.WriteHeader(http.StatusNotModified)
			return
		}
		m.gets[key]++
		w.Header().Set("ETag", obj.etag)
		_, _ = w.Write(obj.data)
	})
}

func makeSkillBundle(t *testing.T, files map[string]string) ([]byte, string) {
	t.Helper()
	var buf bytes.Buffer
	gz := gzip.NewWriter(&buf)
	tw := tar.NewWriter(gz)
	for name, content := range files {
		hdr := &tar.Header{Name: name, Mode: 0o644, Size: int64(len(content))}
		if err := tw.WriteHeader(hdr); err != nil {
			t.Fatal(err)
		}
		if _, err := tw.Write([]byte(content)); err != nil {
			t.Fatal(err)
		}
	}
	if err := tw.Close(); err != nil {
		t.Fatal(err)
	}
	if err := gz.Close(); err != nil {
		t.Fatal(err)
	}
	raw := buf.Bytes()
	sum := sha256.Sum256(raw)
	return raw, hex.EncodeToString(sum[:])
}

func TestS3DaemonIncrementalSyncETagRelativeSymlinkAndGC(t *testing.T) {
	mock := newMockS3Server()
	srv := httptest.NewServer(mock.handler())
	defer srv.Close()

	bundleA, shaA := makeSkillBundle(t, map[string]string{"SKILL.md": "skill A v1"})
	bundleB, shaB := makeSkillBundle(t, map[string]string{"SKILL.md": "skill B v1"})
	bundleC, shaC := makeSkillBundle(t, map[string]string{"SKILL.md": "skill C v1"})

	mock.put("oaf-skills/svc-a/_bundles/"+shaA+".tar.gz", bundleA)
	m1, _ := json.Marshal(skillManifest{
		SchemaVersion: 1,
		ServiceName:   "svc-a",
		Version:       1,
		Skills:        []manifestSkill{{Name: "alpha", Dir: "alpha", Sha256: shaA, Size: int64(len(bundleA))}},
	})
	mock.put("oaf-skills/svc-a/_manifest.json", m1)

	hostRoot := t.TempDir()
	cfg := s3Config{
		endpoint:       srv.URL,
		bucket:         "agent-files",
		region:         "us-east-1",
		accessKey:      "ak",
		secretKey:      "sk",
		prefix:         "oaf-skills/",
		hostRoot:       hostRoot,
		timeout:        defaultTimeout,
		maxBundleBytes: defaultMaxBundleBytes,
		gcKeepVersions: 2,
	}
	d := newS3Daemon(cfg, log.New(io.Discard, "", 0))

	if err := d.syncOnce(context.Background()); err != nil {
		t.Fatalf("syncOnce v1 failed: %v", err)
	}
	linkTarget, err := os.Readlink(filepath.Join(hostRoot, "svc-a", "CURRENT"))
	if err != nil || linkTarget != "v-1" {
		t.Fatalf("expected CURRENT -> v-1, got %q err=%v", linkTarget, err)
	}
	skillLink, err := os.Readlink(filepath.Join(hostRoot, "svc-a", "v-1", "alpha"))
	if err != nil || skillLink != filepath.Join("..", ".objects", shaA) {
		t.Fatalf("expected relative symlink ../.objects/%s, got %q err=%v", shaA, skillLink, err)
	}
	gotContent, err := os.ReadFile(filepath.Join(hostRoot, "svc-a", "CURRENT", "alpha", "SKILL.md"))
	if err != nil || string(gotContent) != "skill A v1" {
		t.Fatalf("unexpected content %q err=%v", string(gotContent), err)
	}

	if err := d.syncOnce(context.Background()); err != nil {
		t.Fatalf("syncOnce 304 failed: %v", err)
	}
	if mock.gets["oaf-skills/svc-a/_manifest.json"] != 1 {
		t.Fatalf("expected ETag 304 to skip manifest download, gets=%d", mock.gets["oaf-skills/svc-a/_manifest.json"])
	}

	mock.put("oaf-skills/svc-a/_bundles/"+shaB+".tar.gz", bundleB)
	m2, _ := json.Marshal(skillManifest{
		SchemaVersion: 1,
		ServiceName:   "svc-a",
		Version:       2,
		Skills: []manifestSkill{
			{Name: "alpha", Dir: "alpha", Sha256: shaA, Size: int64(len(bundleA))},
			{Name: "beta", Dir: "beta", Sha256: shaB, Size: int64(len(bundleB))},
		},
	})
	mock.put("oaf-skills/svc-a/_manifest.json", m2)

	if err := d.syncOnce(context.Background()); err != nil {
		t.Fatalf("syncOnce v2 failed: %v", err)
	}
	if mock.gets["oaf-skills/svc-a/_bundles/"+shaA+".tar.gz"] != 1 {
		t.Fatalf("expected alpha bundle to hit local object cache, gets=%d", mock.gets["oaf-skills/svc-a/_bundles/"+shaA+".tar.gz"])
	}
	if mock.gets["oaf-skills/svc-a/_bundles/"+shaB+".tar.gz"] != 1 {
		t.Fatalf("expected beta bundle downloaded once, gets=%d", mock.gets["oaf-skills/svc-a/_bundles/"+shaB+".tar.gz"])
	}

	mock.put("oaf-skills/svc-a/_bundles/"+shaC+".tar.gz", bundleC)
	m3, _ := json.Marshal(skillManifest{
		SchemaVersion: 1,
		ServiceName:   "svc-a",
		Version:       3,
		Skills:        []manifestSkill{{Name: "gamma", Dir: "gamma", Sha256: shaC, Size: int64(len(bundleC))}},
	})
	mock.put("oaf-skills/svc-a/_manifest.json", m3)

	if err := d.syncOnce(context.Background()); err != nil {
		t.Fatalf("syncOnce v3 failed: %v", err)
	}
	if _, err := os.Stat(filepath.Join(hostRoot, "svc-a", "v-1")); !os.IsNotExist(err) {
		t.Fatalf("expected v-1 to be garbage collected when gcKeepVersions=2")
	}
	if _, err := os.Stat(filepath.Join(hostRoot, "svc-a", ".objects", shaC)); err != nil {
		t.Fatalf("expected active object %s to remain", shaC)
	}
}

func TestS3DaemonRejectsCorruptedSHA256WithoutSwitchingCurrent(t *testing.T) {
	mock := newMockS3Server()
	srv := httptest.NewServer(mock.handler())
	defer srv.Close()

	badBundle, _ := makeSkillBundle(t, map[string]string{"SKILL.md": "tampered"})
	fakeSHA := strings.Repeat("a", 64)
	mock.put("oaf-skills/svc-b/_bundles/"+fakeSHA+".tar.gz", badBundle)
	m1, _ := json.Marshal(skillManifest{
		SchemaVersion: 1,
		ServiceName:   "svc-b",
		Version:       1,
		Skills:        []manifestSkill{{Name: "bad", Dir: "bad", Sha256: fakeSHA, Size: int64(len(badBundle))}},
	})
	mock.put("oaf-skills/svc-b/_manifest.json", m1)

	hostRoot := t.TempDir()
	cfg := s3Config{
		endpoint:       srv.URL,
		bucket:         "agent-files",
		region:         "us-east-1",
		prefix:         "oaf-skills/",
		hostRoot:       hostRoot,
		timeout:        defaultTimeout,
		maxBundleBytes: defaultMaxBundleBytes,
		gcKeepVersions: 2,
	}
	d := newS3Daemon(cfg, log.New(io.Discard, "", 0))

	if err := d.syncOnce(context.Background()); err == nil {
		t.Fatal("expected sha256 mismatch error")
	}
	if _, err := os.Lstat(filepath.Join(hostRoot, "svc-b", "CURRENT")); !os.IsNotExist(err) {
		t.Fatal("CURRENT must not be created when bundle sha256 fails verification")
	}
}

func (m *mockS3Server) delete(key string) {
	m.mu.Lock()
	defer m.mu.Unlock()
	delete(m.objects, key)
}

func TestS3DaemonVersionMonotonicityAndRecoverMissingCurrent(t *testing.T) {
	mock := newMockS3Server()
	srv := httptest.NewServer(mock.handler())
	defer srv.Close()

	bundleA, shaA := makeSkillBundle(t, map[string]string{"SKILL.md": "v1"})
	bundleB, shaB := makeSkillBundle(t, map[string]string{"SKILL.md": "v2"})
	mock.put("oaf-skills/svc-m/_bundles/"+shaA+".tar.gz", bundleA)
	mock.put("oaf-skills/svc-m/_bundles/"+shaB+".tar.gz", bundleB)

	m1, _ := json.Marshal(skillManifest{
		SchemaVersion: 1,
		ServiceName:   "svc-m",
		Version:       1,
		Skills:        []manifestSkill{{Name: "a", Dir: "a", Sha256: shaA, Size: int64(len(bundleA))}},
	})
	m2, _ := json.Marshal(skillManifest{
		SchemaVersion: 1,
		ServiceName:   "svc-m",
		Version:       2,
		Skills:        []manifestSkill{{Name: "b", Dir: "b", Sha256: shaB, Size: int64(len(bundleB))}},
	})
	mock.put("oaf-skills/svc-m/_manifest.json", m1)

	hostRoot := t.TempDir()
	cfg := s3Config{
		endpoint:       srv.URL,
		bucket:         "agent-files",
		region:         "us-east-1",
		prefix:         "oaf-skills/",
		hostRoot:       hostRoot,
		timeout:        defaultTimeout,
		maxBundleBytes: defaultMaxBundleBytes,
		gcKeepVersions: 2,
	}
	d := newS3Daemon(cfg, log.New(io.Discard, "", 0))

	if err := d.syncOnce(context.Background()); err != nil {
		t.Fatalf("syncOnce v1 failed: %v", err)
	}
	v1Info, err := os.Stat(filepath.Join(hostRoot, "svc-m", "v-1"))
	if err != nil {
		t.Fatalf("stat v-1: %v", err)
	}

	mock.put("oaf-skills/svc-m/_manifest.json", m2)
	if err := d.syncOnce(context.Background()); err != nil {
		t.Fatalf("syncOnce v2 failed: %v", err)
	}

	mock.put("oaf-skills/svc-m/_manifest.json", m1)
	if err := d.syncOnce(context.Background()); err != nil {
		t.Fatalf("syncOnce regressed v1 failed: %v", err)
	}
	target, err := os.Readlink(filepath.Join(hostRoot, "svc-m", "CURRENT"))
	if err != nil || !strings.HasPrefix(target, "v-2") {
		t.Fatalf("expected CURRENT to stay on v-2 after regressed manifest, got %q err=%v", target, err)
	}
	v1InfoAfter, err := os.Stat(filepath.Join(hostRoot, "svc-m", "v-1"))
	if err != nil || !os.SameFile(v1Info, v1InfoAfter) {
		t.Fatalf("expected retained v-1 directory to remain untouched in-place")
	}

	mock.put("oaf-skills/svc-m/_manifest.json", m2)
	if err := os.RemoveAll(filepath.Join(hostRoot, "svc-m")); err != nil {
		t.Fatal(err)
	}
	if err := d.syncOnce(context.Background()); err != nil {
		t.Fatalf("syncOnce recovery failed: %v", err)
	}
	got, err := os.ReadFile(filepath.Join(hostRoot, "svc-m", "CURRENT", "b", "SKILL.md"))
	if err != nil || string(got) != "v2" {
		t.Fatalf("expected CURRENT to recover after deletion, got %q err=%v", string(got), err)
	}
}

func TestS3DaemonRemovedServiceCleanupMultiSegmentAndDecompressLimit(t *testing.T) {
	mock := newMockS3Server()
	srv := httptest.NewServer(mock.handler())
	defer srv.Close()

	bundleA, shaA := makeSkillBundle(t, map[string]string{"SKILL.md": "nested skill"})
	mock.put("oaf-skills/ws1/demo/_bundles/"+shaA+".tar.gz", bundleA)
	m1, _ := json.Marshal(skillManifest{
		SchemaVersion: 1,
		ServiceName:   "ws1/demo",
		Version:       1,
		Skills:        []manifestSkill{{Name: "a", Dir: "a", Sha256: shaA, Size: int64(len(bundleA))}},
	})
	mock.put("oaf-skills/ws1/demo/_manifest.json", m1)

	hostRoot := t.TempDir()
	cfg := s3Config{
		endpoint:       srv.URL,
		bucket:         "agent-files",
		region:         "us-east-1",
		prefix:         "oaf-skills/",
		hostRoot:       hostRoot,
		timeout:        defaultTimeout,
		maxBundleBytes: 1024,
		gcKeepVersions: 2,
	}
	d := newS3Daemon(cfg, log.New(io.Discard, "", 0))

	if err := d.syncOnce(context.Background()); err != nil {
		t.Fatalf("syncOnce multi-segment failed: %v", err)
	}
	got, err := os.ReadFile(filepath.Join(hostRoot, "ws1", "demo", "CURRENT", "a", "SKILL.md"))
	if err != nil || string(got) != "nested skill" {
		t.Fatalf("expected multi-segment service synced, got %q err=%v", string(got), err)
	}

	mock.delete("oaf-skills/ws1/demo/_manifest.json")
	if err := d.syncOnce(context.Background()); err != nil {
		t.Fatalf("syncOnce after delete failed: %v", err)
	}
	if _, ok := d.etags["ws1/demo"]; ok {
		t.Fatalf("expected etag evicted for removed service")
	}
	if _, err := os.Stat(filepath.Join(hostRoot, "ws1", "demo")); !os.IsNotExist(err) {
		t.Fatalf("expected removed service dir cleaned up")
	}

	bomb, bombSha := makeSkillBundle(t, map[string]string{"SKILL.md": strings.Repeat("A", 200*1024)})
	mock.put("oaf-skills/bomb-svc/_bundles/"+bombSha+".tar.gz", bomb)
	mBomb, _ := json.Marshal(skillManifest{
		SchemaVersion: 1,
		ServiceName:   "bomb-svc",
		Version:       1,
		Skills:        []manifestSkill{{Name: "b", Dir: "b", Sha256: bombSha, Size: int64(len(bomb))}},
	})
	mock.put("oaf-skills/bomb-svc/_manifest.json", mBomb)

	if err := d.syncOnce(context.Background()); err == nil {
		t.Fatal("expected decompression limit error")
	}
}

func TestS3DaemonFingerprintVersionContractAndIdempotentResync(t *testing.T) {
	mock := newMockS3Server()
	srv := httptest.NewServer(mock.handler())
	defer srv.Close()

	bundleA, shaA := makeSkillBundle(t, map[string]string{"SKILL.md": "skill A v1"})
	bundleB, shaB := makeSkillBundle(t, map[string]string{"SKILL.md": "skill B v2"})
	mock.put("oaf-skills/svc-fp/_bundles/"+shaA+".tar.gz", bundleA)
	mock.put("oaf-skills/svc-fp/_bundles/"+shaB+".tar.gz", bundleB)

	m1, _ := json.Marshal(skillManifest{
		SchemaVersion: 1,
		ServiceName:   "svc-fp",
		Version:       1,
		Fingerprint:   "da0b7e5b1b56d8e1",
		UpdatedAt:     "2026-12-10T08:00:00Z",
		Skills:        []manifestSkill{{Name: "canonical-alpha", Dir: "raw-dir-alpha", Sha256: shaA, Size: int64(len(bundleA))}},
	})
	mock.put("oaf-skills/svc-fp/_manifest.json", m1)

	hostRoot := t.TempDir()
	cfg := s3Config{
		endpoint:       srv.URL,
		bucket:         "agent-files",
		region:         "us-east-1",
		accessKey:      "ak",
		secretKey:      "sk",
		prefix:         "oaf-skills/",
		hostRoot:       hostRoot,
		timeout:        defaultTimeout,
		maxBundleBytes: defaultMaxBundleBytes,
		gcKeepVersions: 2,
	}
	d := newS3Daemon(cfg, log.New(io.Discard, "", 0))

	if err := d.syncOnce(context.Background()); err != nil {
		t.Fatalf("sync 1 failed: %v", err)
	}
	curTarget, err := os.Readlink(filepath.Join(hostRoot, "svc-fp", "CURRENT"))
	if err != nil || curTarget != "v-da0b7e5b1b56d8e1" {
		t.Fatalf("expected CURRENT -> v-da0b7e5b1b56d8e1, got %q err=%v", curTarget, err)
	}
	data, err := os.ReadFile(filepath.Join(hostRoot, "svc-fp", "CURRENT", "canonical-alpha", "SKILL.md"))
	if err != nil || string(data) != "skill A v1" {
		t.Fatalf("expected canonical-alpha/SKILL.md readable, got %q err=%v", string(data), err)
	}

	m1Republish, _ := json.Marshal(skillManifest{
		SchemaVersion: 1,
		ServiceName:   "svc-fp",
		Version:       2,
		Fingerprint:   "da0b7e5b1b56d8e1",
		UpdatedAt:     "2026-12-10T08:05:00Z",
		Skills:        []manifestSkill{{Name: "canonical-alpha", Dir: "raw-dir-alpha", Sha256: shaA, Size: int64(len(bundleA))}},
	})
	mock.put("oaf-skills/svc-fp/_manifest.json", m1Republish)
	if err := d.syncOnce(context.Background()); err != nil {
		t.Fatalf("resync with same fingerprint failed: %v", err)
	}
	curTarget, err = os.Readlink(filepath.Join(hostRoot, "svc-fp", "CURRENT"))
	if err != nil || curTarget != "v-da0b7e5b1b56d8e1" {
		t.Fatalf("expected exact v-da0b7e5b1b56d8e1 without timestamp suffix, got %q err=%v", curTarget, err)
	}

	m2, _ := json.Marshal(skillManifest{
		SchemaVersion: 1,
		ServiceName:   "svc-fp",
		Version:       3,
		Fingerprint:   "9f8e7d6c5b4a3210",
		UpdatedAt:     "2026-12-10T08:10:00Z",
		Skills:        []manifestSkill{{Name: "beta", Dir: "beta", Sha256: shaB, Size: int64(len(bundleB))}},
	})
	mock.put("oaf-skills/svc-fp/_manifest.json", m2)
	if err := d.syncOnce(context.Background()); err != nil {
		t.Fatalf("sync 2 failed: %v", err)
	}
	curTarget, err = os.Readlink(filepath.Join(hostRoot, "svc-fp", "CURRENT"))
	if err != nil || curTarget != "v-9f8e7d6c5b4a3210" {
		t.Fatalf("expected CURRENT -> v-9f8e7d6c5b4a3210, got %q err=%v", curTarget, err)
	}
}

func TestS3DaemonSharedHostRootDoesNotPruneOtherInstanceServices(t *testing.T) {
	mock := newMockS3Server()
	srv := httptest.NewServer(mock.handler())
	defer srv.Close()

	bundleA, shaA := makeSkillBundle(t, map[string]string{"SKILL.md": "from platform A"})
	bundleB, shaB := makeSkillBundle(t, map[string]string{"SKILL.md": "from platform B"})
	mock.put("plat-a/svc-a/_bundles/"+shaA+".tar.gz", bundleA)
	mock.put("plat-b/svc-b/_bundles/"+shaB+".tar.gz", bundleB)
	mA, _ := json.Marshal(skillManifest{
		SchemaVersion: 1,
		ServiceName:   "svc-a",
		Version:       1,
		Fingerprint:   "aaaa1111aaaa1111",
		Skills:        []manifestSkill{{Name: "a", Dir: "a", Sha256: shaA, Size: int64(len(bundleA))}},
	})
	mB, _ := json.Marshal(skillManifest{
		SchemaVersion: 1,
		ServiceName:   "svc-b",
		Version:       1,
		Fingerprint:   "bbbb2222bbbb2222",
		Skills:        []manifestSkill{{Name: "b", Dir: "b", Sha256: shaB, Size: int64(len(bundleB))}},
	})
	mock.put("plat-a/svc-a/_manifest.json", mA)
	mock.put("plat-b/svc-b/_manifest.json", mB)

	hostRoot := t.TempDir()
	baseCfg := s3Config{
		endpoint:       srv.URL,
		bucket:         "agent-files",
		region:         "us-east-1",
		hostRoot:       hostRoot,
		timeout:        defaultTimeout,
		maxBundleBytes: defaultMaxBundleBytes,
		gcKeepVersions: 2,
	}
	cfgA := baseCfg
	cfgA.prefix = "plat-a/"
	cfgB := baseCfg
	cfgB.prefix = "plat-b/"

	dA := newS3Daemon(cfgA, log.New(io.Discard, "", 0))
	dB := newS3Daemon(cfgB, log.New(io.Discard, "", 0))

	if err := dA.syncOnce(context.Background()); err != nil {
		t.Fatalf("dA syncOnce failed: %v", err)
	}
	if err := dB.syncOnce(context.Background()); err != nil {
		t.Fatalf("dB syncOnce failed: %v", err)
	}
	if _, err := os.Stat(filepath.Join(hostRoot, "svc-a", "CURRENT", "a", "SKILL.md")); err != nil {
		t.Fatalf("dB must not prune dA service svc-a: %v", err)
	}
	if _, err := os.Stat(filepath.Join(hostRoot, "svc-b", "CURRENT", "b", "SKILL.md")); err != nil {
		t.Fatalf("svc-b must exist: %v", err)
	}

	mock.delete("plat-a/svc-a/_manifest.json")
	if err := dA.syncOnce(context.Background()); err != nil {
		t.Fatalf("dA cleanup syncOnce failed: %v", err)
	}
	if _, err := os.Stat(filepath.Join(hostRoot, "svc-a")); !os.IsNotExist(err) {
		t.Fatalf("dA must still prune its own removed service svc-a")
	}
	if _, err := os.Stat(filepath.Join(hostRoot, "svc-b", "CURRENT", "b", "SKILL.md")); err != nil {
		t.Fatalf("dA must not prune dB service svc-b: %v", err)
	}
}

func TestS3DaemonFingerprintAcceptsVersionResetAfterRebuild(t *testing.T) {
	mock := newMockS3Server()
	srv := httptest.NewServer(mock.handler())
	defer srv.Close()

	bundleOld, shaOld := makeSkillBundle(t, map[string]string{"SKILL.md": "old content"})
	bundleNew, shaNew := makeSkillBundle(t, map[string]string{"SKILL.md": "new content"})
	mock.put("oaf-skills/svc-reset/_bundles/"+shaOld+".tar.gz", bundleOld)
	mock.put("oaf-skills/svc-reset/_bundles/"+shaNew+".tar.gz", bundleNew)

	m37, _ := json.Marshal(skillManifest{
		SchemaVersion: 1,
		ServiceName:   "svc-reset",
		Version:       37,
		Fingerprint:   "aaaa0000aaaa0037",
		UpdatedAt:     "2026-12-10T08:00:00Z",
		Skills:        []manifestSkill{{Name: "s", Dir: "s", Sha256: shaOld, Size: int64(len(bundleOld))}},
	})
	mock.put("oaf-skills/svc-reset/_manifest.json", m37)

	hostRoot := t.TempDir()
	cfg := s3Config{
		endpoint:       srv.URL,
		bucket:         "agent-files",
		region:         "us-east-1",
		prefix:         "oaf-skills/",
		hostRoot:       hostRoot,
		timeout:        defaultTimeout,
		maxBundleBytes: defaultMaxBundleBytes,
		gcKeepVersions: 2,
	}
	d := newS3Daemon(cfg, log.New(io.Discard, "", 0))

	if err := d.syncOnce(context.Background()); err != nil {
		t.Fatalf("initial sync failed: %v", err)
	}
	cur, err := os.Readlink(filepath.Join(hostRoot, "svc-reset", "CURRENT"))
	if err != nil || cur != "v-aaaa0000aaaa0037" {
		t.Fatalf("expected v-aaaa0000aaaa0037, got %q err=%v", cur, err)
	}

	m1Reset, _ := json.Marshal(skillManifest{
		SchemaVersion: 1,
		ServiceName:   "svc-reset",
		Version:       1,
		Fingerprint:   "bbbb0000bbbb0001",
		UpdatedAt:     "2026-12-10T09:00:00Z",
		Skills:        []manifestSkill{{Name: "s", Dir: "s", Sha256: shaNew, Size: int64(len(bundleNew))}},
	})
	mock.put("oaf-skills/svc-reset/_manifest.json", m1Reset)
	if err := d.syncOnce(context.Background()); err != nil {
		t.Fatalf("reset sync failed: %v", err)
	}
	cur, err = os.Readlink(filepath.Join(hostRoot, "svc-reset", "CURRENT"))
	if err != nil || cur != "v-bbbb0000bbbb0001" {
		t.Fatalf("expected CURRENT -> v-bbbb0000bbbb0001 after version reset, got %q err=%v", cur, err)
	}
	got, err := os.ReadFile(filepath.Join(hostRoot, "svc-reset", "CURRENT", "s", "SKILL.md"))
	if err != nil || string(got) != "new content" {
		t.Fatalf("expected new content, got %q err=%v", string(got), err)
	}

	mStale, _ := json.Marshal(skillManifest{
		SchemaVersion: 1,
		ServiceName:   "svc-reset",
		Version:       0,
		Fingerprint:   "aaaa0000aaaa0037",
		UpdatedAt:     "2026-12-10T07:00:00Z",
		Skills:        []manifestSkill{{Name: "s", Dir: "s", Sha256: shaOld, Size: int64(len(bundleOld))}},
	})
	mock.put("oaf-skills/svc-reset/_manifest.json", mStale)
	if err := d.syncOnce(context.Background()); err != nil {
		t.Fatalf("stale sync failed: %v", err)
	}
	cur, err = os.Readlink(filepath.Join(hostRoot, "svc-reset", "CURRENT"))
	if err != nil || cur != "v-bbbb0000bbbb0001" {
		t.Fatalf("stale manifest with older updatedAt must be ignored, got %q err=%v", cur, err)
	}
}
