package main

import (
	"archive/tar"
	"bytes"
	"compress/gzip"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"os"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"time"
)

const (
	envMode            = "SKILLSYNC_MODE"
	envS3Endpoint      = "SKILLSYNC_S3_ENDPOINT"
	envS3Bucket        = "SKILLSYNC_S3_BUCKET"
	envS3Region        = "SKILLSYNC_S3_REGION"
	envS3AccessKey     = "SKILLSYNC_S3_ACCESS_KEY"
	envS3SecretKey     = "SKILLSYNC_S3_SECRET_KEY"
	envS3Prefix        = "SKILLSYNC_S3_PREFIX"
	envHostRoot        = "SKILLSYNC_HOST_ROOT"
	envGCKeepVersions  = "SKILLSYNC_GC_KEEP_VERSIONS"
	modeS3DaemonSet    = "s3-daemonset"
	objectsDirName     = ".objects"
	manifestObjectName = "_manifest.json"
	bundlesObjectDir   = "_bundles"
	maxManifestBytes   = int64(4) << 20
	defaultS3Prefix    = "oaf-skills/"
	defaultHostRoot    = "/var/lib/agent-skills"
	defaultS3Interval  = 15 * time.Second
	defaultGCKeep      = 2
)

type s3Config struct {
	endpoint       string
	bucket         string
	region         string
	accessKey      string
	secretKey      string
	prefix         string
	hostRoot       string
	interval       time.Duration
	timeout        time.Duration
	maxBundleBytes int64
	gcKeepVersions int
	logPath        string
}

type skillManifest struct {
	SchemaVersion int             `json:"schemaVersion"`
	ServiceName   string          `json:"serviceName"`
	Version       int64           `json:"version"`
	UpdatedAt     string          `json:"updatedAt"`
	Skills        []manifestSkill `json:"skills"`
}

type manifestSkill struct {
	Name   string `json:"name"`
	Dir    string `json:"dir"`
	Sha256 string `json:"sha256"`
	Size   int64  `json:"size"`
}

func loadS3Config(getenv func(string) string) (s3Config, error) {
	cfg := s3Config{
		endpoint:       strings.TrimSpace(getenv(envS3Endpoint)),
		bucket:         strings.TrimSpace(getenv(envS3Bucket)),
		region:         strings.TrimSpace(getenv(envS3Region)),
		accessKey:      strings.TrimSpace(getenv(envS3AccessKey)),
		secretKey:      strings.TrimSpace(getenv(envS3SecretKey)),
		prefix:         strings.TrimSpace(getenv(envS3Prefix)),
		hostRoot:       strings.TrimSpace(getenv(envHostRoot)),
		interval:       defaultS3Interval,
		timeout:        defaultTimeout,
		maxBundleBytes: defaultMaxBundleBytes,
		gcKeepVersions: defaultGCKeep,
		logPath:        getenv(envLog),
	}
	if cfg.endpoint == "" {
		return cfg, fmt.Errorf("missing required %s", envS3Endpoint)
	}
	if cfg.bucket == "" {
		return cfg, fmt.Errorf("missing required %s", envS3Bucket)
	}
	if cfg.region == "" {
		cfg.region = "us-east-1"
	}
	if cfg.prefix == "" {
		cfg.prefix = defaultS3Prefix
	}
	if !strings.HasSuffix(cfg.prefix, "/") {
		cfg.prefix += "/"
	}
	if cfg.hostRoot == "" {
		cfg.hostRoot = defaultHostRoot
	}
	if v := getenv(envInterval); v != "" {
		d, err := time.ParseDuration(v)
		if err != nil || d <= 0 {
			return cfg, fmt.Errorf("invalid %s %q", envInterval, v)
		}
		cfg.interval = d
	}
	if v := getenv(envTimeout); v != "" {
		d, err := time.ParseDuration(v)
		if err != nil || d <= 0 {
			return cfg, fmt.Errorf("invalid %s %q", envTimeout, v)
		}
		cfg.timeout = d
	}
	if v := getenv(envMaxBundleBytes); v != "" {
		n, err := strconv.ParseInt(v, 10, 64)
		if err != nil || n <= 0 {
			return cfg, fmt.Errorf("invalid %s %q", envMaxBundleBytes, v)
		}
		cfg.maxBundleBytes = n
	}
	if v := getenv(envGCKeepVersions); v != "" {
		n, err := strconv.Atoi(v)
		if err != nil || n < 1 {
			return cfg, fmt.Errorf("invalid %s %q", envGCKeepVersions, v)
		}
		cfg.gcKeepVersions = n
	}
	return cfg, nil
}

type s3Daemon struct {
	cfg    s3Config
	client *s3Client
	log    *log.Logger
	etags  map[string]string
}

func newS3Daemon(cfg s3Config, logger *log.Logger) *s3Daemon {
	return &s3Daemon{
		cfg:    cfg,
		client: newS3Client(cfg.endpoint, cfg.bucket, cfg.region, cfg.accessKey, cfg.secretKey, cfg.timeout),
		log:    logger,
		etags:  make(map[string]string),
	}
}

func (d *s3Daemon) loop(ctx context.Context) {
	for {
		if err := d.syncOnce(ctx); err != nil {
			d.log.Printf("s3 sync cycle error: %v", err)
		}
		select {
		case <-ctx.Done():
			return
		case <-time.After(d.cfg.interval):
		}
	}
}

func (d *s3Daemon) syncOnce(ctx context.Context) error {
	if err := os.MkdirAll(d.cfg.hostRoot, 0o755); err != nil {
		return err
	}
	keys, err := d.client.listObjects(ctx, d.cfg.prefix)
	if err != nil {
		return err
	}
	manifests := discoverManifests(d.cfg.prefix, keys)
	var firstErr error
	for _, svc := range manifests {
		if err := d.syncService(ctx, svc.serviceName, svc.manifestKey); err != nil {
			d.log.Printf("sync service %s failed: %v", svc.serviceName, err)
			if firstErr == nil {
				firstErr = err
			}
		}
	}
	return firstErr
}

type discoveredService struct {
	serviceName string
	manifestKey string
}

func discoverManifests(prefix string, keys []string) []discoveredService {
	var out []discoveredService
	suffix := "/" + manifestObjectName
	for _, key := range keys {
		if !strings.HasPrefix(key, prefix) || !strings.HasSuffix(key, suffix) {
			continue
		}
		rel := strings.TrimPrefix(key, prefix)
		svc := strings.TrimSuffix(rel, suffix)
		if !isSafeSingleSegment(svc) {
			continue
		}
		out = append(out, discoveredService{serviceName: svc, manifestKey: key})
	}
	sort.Slice(out, func(i, j int) bool {
		return out[i].serviceName < out[j].serviceName
	})
	return out
}

func (d *s3Daemon) syncService(ctx context.Context, serviceName, manifestKey string) error {
	prevETag := d.etags[serviceName]
	data, etag, notModified, err := d.client.getObject(ctx, manifestKey, prevETag, maxManifestBytes)
	if err != nil {
		return err
	}
	if notModified {
		return nil
	}
	var manifest skillManifest
	if err := json.Unmarshal(data, &manifest); err != nil {
		return fmt.Errorf("parse manifest %s: %w", manifestKey, err)
	}
	if manifest.SchemaVersion != 1 {
		return fmt.Errorf("unsupported manifest schemaVersion=%d", manifest.SchemaVersion)
	}
	serviceRoot := filepath.Join(d.cfg.hostRoot, serviceName)
	objectsRoot := filepath.Join(serviceRoot, objectsDirName)
	if err := os.MkdirAll(objectsRoot, 0o755); err != nil {
		return err
	}
	for _, skill := range manifest.Skills {
		if !isSafeSingleSegment(skill.Dir) {
			return fmt.Errorf("unsafe skill dir %q", skill.Dir)
		}
		if !isValidSHA256(skill.Sha256) {
			return fmt.Errorf("invalid sha256 %q for skill %q", skill.Sha256, skill.Dir)
		}
		objDir := filepath.Join(objectsRoot, skill.Sha256)
		if st, statErr := os.Stat(objDir); statErr == nil && st.IsDir() {
			continue
		}
		bundleKey := fmt.Sprintf("%s%s/%s/%s.tar.gz", d.cfg.prefix, serviceName, bundlesObjectDir, skill.Sha256)
		bundleBytes, _, _, err := d.client.getObject(ctx, bundleKey, "", d.cfg.maxBundleBytes)
		if err != nil {
			return fmt.Errorf("fetch bundle %s: %w", bundleKey, err)
		}
		sum := sha256.Sum256(bundleBytes)
		gotSHA := hex.EncodeToString(sum[:])
		if gotSHA != skill.Sha256 {
			return fmt.Errorf("sha256 mismatch for %s: expected %s got %s", bundleKey, skill.Sha256, gotSHA)
		}
		stagingObj := filepath.Join(objectsRoot, fmt.Sprintf(".staging-%s-%d", skill.Sha256[:12], time.Now().UnixNano()))
		if err := extractTarGz(bundleBytes, stagingObj); err != nil {
			_ = os.RemoveAll(stagingObj)
			return fmt.Errorf("extract bundle %s: %w", bundleKey, err)
		}
		if err := os.Rename(stagingObj, objDir); err != nil {
			_ = os.RemoveAll(stagingObj)
			if st, statErr := os.Stat(objDir); statErr != nil || !st.IsDir() {
				return fmt.Errorf("commit object %s: %w", objDir, err)
			}
		}
	}

	verName := fmt.Sprintf("%s%d", versionPrefix, manifest.Version)
	verPath := filepath.Join(serviceRoot, verName)
	currentPath := filepath.Join(serviceRoot, currentLink)
	if existingTarget, err := os.Readlink(currentPath); err == nil && existingTarget == verName {
		verName = fmt.Sprintf("%s%d-%d", versionPrefix, manifest.Version, time.Now().UnixNano())
		verPath = filepath.Join(serviceRoot, verName)
	}
	stagingVer := filepath.Join(serviceRoot, fmt.Sprintf("%s%d-%d", stagingPrefix, manifest.Version, time.Now().UnixNano()))
	if err := os.MkdirAll(stagingVer, 0o755); err != nil {
		return err
	}
	for _, skill := range manifest.Skills {
		relTarget := filepath.Join("..", objectsDirName, skill.Sha256)
		linkPath := filepath.Join(stagingVer, skill.Dir)
		if err := os.Symlink(relTarget, linkPath); err != nil {
			_ = os.RemoveAll(stagingVer)
			return fmt.Errorf("symlink %s -> %s: %w", linkPath, relTarget, err)
		}
	}
	if _, err := os.Stat(verPath); err == nil {
		_ = os.RemoveAll(verPath)
	}
	if err := os.Rename(stagingVer, verPath); err != nil {
		_ = os.RemoveAll(stagingVer)
		return err
	}
	tmpLink := filepath.Join(serviceRoot, currentTmpLink)
	_ = os.Remove(tmpLink)
	if err := os.Symlink(verName, tmpLink); err != nil {
		return err
	}
	if err := os.Rename(tmpLink, currentPath); err != nil {
		_ = os.Remove(tmpLink)
		return err
	}
	d.etags[serviceName] = etag
	d.log.Printf("synced service=%s version=%d skills=%d target=%s", serviceName, manifest.Version, len(manifest.Skills), verName)
	d.gcService(serviceRoot, verName)
	return nil
}

func (d *s3Daemon) gcService(serviceRoot, activeVerName string) {
	entries, err := os.ReadDir(serviceRoot)
	if err != nil {
		return
	}
	type verEntry struct {
		name    string
		modTime time.Time
	}
	var otherVers []verEntry
	for _, e := range entries {
		name := e.Name()
		if strings.HasPrefix(name, stagingPrefix) {
			_ = os.RemoveAll(filepath.Join(serviceRoot, name))
			continue
		}
		if !strings.HasPrefix(name, versionPrefix) || name == activeVerName {
			continue
		}
		info, err := e.Info()
		if err != nil {
			continue
		}
		otherVers = append(otherVers, verEntry{name: name, modTime: info.ModTime()})
	}
	sort.Slice(otherVers, func(i, j int) bool {
		if !otherVers[i].modTime.Equal(otherVers[j].modTime) {
			return otherVers[i].modTime.After(otherVers[j].modTime)
		}
		return parseVersionNum(otherVers[i].name) > parseVersionNum(otherVers[j].name)
	})
	keepSet := map[string]bool{activeVerName: true}
	keepOthers := d.cfg.gcKeepVersions - 1
	if keepOthers < 0 {
		keepOthers = 0
	}
	for i, v := range otherVers {
		if i < keepOthers {
			keepSet[v.name] = true
		} else {
			_ = os.RemoveAll(filepath.Join(serviceRoot, v.name))
		}
	}

	referenced := make(map[string]bool)
	for ver := range keepSet {
		vDir := filepath.Join(serviceRoot, ver)
		links, err := os.ReadDir(vDir)
		if err != nil {
			continue
		}
		for _, l := range links {
			target, err := os.Readlink(filepath.Join(vDir, l.Name()))
			if err != nil {
				continue
			}
			base := filepath.Base(target)
			if isValidSHA256(base) {
				referenced[base] = true
			}
		}
	}
	objectsRoot := filepath.Join(serviceRoot, objectsDirName)
	objs, err := os.ReadDir(objectsRoot)
	if err != nil {
		return
	}
	for _, o := range objs {
		name := o.Name()
		if strings.HasPrefix(name, ".staging-") || !referenced[name] {
			_ = os.RemoveAll(filepath.Join(objectsRoot, name))
		}
	}
}

func extractTarGz(raw []byte, destDir string) error {
	if err := os.MkdirAll(destDir, 0o755); err != nil {
		return err
	}
	gz, err := gzip.NewReader(bytes.NewReader(raw))
	if err != nil {
		return err
	}
	defer gz.Close()
	tr := tar.NewReader(gz)
	cleanRoot := filepath.Clean(destDir)
	for {
		hdr, err := tr.Next()
		if errors.Is(err, io.EOF) {
			break
		}
		if err != nil {
			return err
		}
		name := filepath.Clean(hdr.Name)
		if name == "." || name == "" {
			continue
		}
		if filepath.IsAbs(name) || strings.HasPrefix(name, "..") || strings.Contains(name, "/../") {
			return fmt.Errorf("unsafe tar path %q", hdr.Name)
		}
		target := filepath.Join(cleanRoot, name)
		if !strings.HasPrefix(target, cleanRoot+string(os.PathSeparator)) {
			return fmt.Errorf("tar path escapes root %q", hdr.Name)
		}
		switch hdr.Typeflag {
		case tar.TypeDir:
			if err := os.MkdirAll(target, 0o755); err != nil {
				return err
			}
		case tar.TypeReg, tar.TypeRegA:
			if err := os.MkdirAll(filepath.Dir(target), 0o755); err != nil {
				return err
			}
			mode := os.FileMode(0o644)
			if hdr.Mode&0o111 != 0 {
				mode = 0o755
			}
			f, err := os.OpenFile(target, os.O_CREATE|os.O_WRONLY|os.O_TRUNC, mode)
			if err != nil {
				return err
			}
			if _, err := io.Copy(f, tr); err != nil {
				f.Close()
				return err
			}
			if err := f.Close(); err != nil {
				return err
			}
		default:
			return fmt.Errorf("unsupported tar entry type %d for %q", hdr.Typeflag, hdr.Name)
		}
	}
	return nil
}

func isSafeSingleSegment(s string) bool {
	if s == "" || s == "." || s == ".." || strings.HasPrefix(s, ".") {
		return false
	}
	return !strings.ContainsAny(s, "/\\")
}

func isValidSHA256(s string) bool {
	if len(s) != 64 {
		return false
	}
	for i := 0; i < len(s); i++ {
		c := s[i]
		if !((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f')) {
			return false
		}
	}
	return true
}

func parseVersionNum(name string) int64 {
	s := strings.TrimPrefix(name, versionPrefix)
	if idx := strings.IndexByte(s, '-'); idx >= 0 {
		s = s[:idx]
	}
	n, err := strconv.ParseInt(s, 10, 64)
	if err != nil {
		return -1
	}
	return n
}
