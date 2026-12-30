package main

import (
	"archive/zip"
	"bytes"
	"errors"
	"io"
	"os"
	"path"
	"regexp"
	"strings"
	"unicode/utf8"
)

const (
	skillNameMaxLength = 64
	skillManifestName  = "SKILL.md"
	maxZipEntries      = 2000
	zipReadBufferSize  = 32 * 1024
)

var (
	errZipTooLarge   = errors.New("zipcheck: package exceeds max zip bytes")
	errZipNoSkillMD  = errors.New("zipcheck: SKILL.md is required")
	errZipUnsafePath = errors.New("zipcheck: unsafe entry path")
	errZipBadName    = errors.New("zipcheck: invalid skill name")
	errZipSymlink    = errors.New("zipcheck: symlink entry is not allowed")
	errZipUnreadable = errors.New("zipcheck: package is not a readable zip archive")
	skillNamePattern = regexp.MustCompile(`^[a-z0-9]([a-z0-9-]*[a-z0-9])?$`)
)

func checkZip(skillName string, payload []byte, maxZipBytes int64) error {
	if !validSkillName(skillName) {
		return errZipBadName
	}
	if maxZipBytes > 0 && int64(len(payload)) > maxZipBytes {
		return errZipTooLarge
	}
	reader, err := zip.NewReader(bytes.NewReader(payload), int64(len(payload)))
	if err != nil {
		return errZipUnreadable
	}
	if len(reader.File) > maxZipEntries {
		return errZipTooLarge
	}
	limit := uint64(0)
	if maxZipBytes > 0 {
		limit = uint64(maxZipBytes)
	}
	var declared uint64
	var actual uint64
	hasManifest := false
	scratch := make([]byte, zipReadBufferSize)
	for _, entry := range reader.File {
		if !safeZipEntryName(entry.Name) {
			return errZipUnsafePath
		}
		if entry.Mode()&os.ModeSymlink != 0 {
			return errZipSymlink
		}
		if limit > 0 {
			if entry.UncompressedSize64 > limit-declared {
				return errZipTooLarge
			}
			declared += entry.UncompressedSize64
		}
		if entry.FileInfo().IsDir() {
			continue
		}
		if path.Base(strings.TrimSuffix(entry.Name, "/")) == skillManifestName {
			hasManifest = true
		}
		if limit == 0 {
			continue
		}
		if err := countZipEntryBytes(entry, &actual, limit, scratch); err != nil {
			return err
		}
	}
	if !hasManifest {
		return errZipNoSkillMD
	}
	return nil
}

func countZipEntryBytes(entry *zip.File, actual *uint64, limit uint64, scratch []byte) error {
	src, err := entry.Open()
	if err != nil {
		return errZipUnreadable
	}
	defer src.Close()
	for {
		n, readErr := src.Read(scratch)
		if n > 0 {
			if uint64(n) > limit-*actual {
				return errZipTooLarge
			}
			*actual += uint64(n)
		}
		if errors.Is(readErr, io.EOF) {
			return nil
		}
		if readErr != nil {
			return errZipUnreadable
		}
	}
}

func validSkillName(name string) bool {
	if name == "" || utf8.RuneCountInString(name) > skillNameMaxLength {
		return false
	}
	if strings.Contains(name, "--") {
		return false
	}
	return skillNamePattern.MatchString(name)
}

func safeZipEntryName(name string) bool {
	if name == "" || strings.HasPrefix(name, "/") || strings.Contains(name, `\`) {
		return false
	}
	trimmed := strings.TrimSuffix(name, "/")
	if trimmed == "" {
		return false
	}
	for _, segment := range strings.Split(trimmed, "/") {
		if segment == ".." {
			return false
		}
	}
	return true
}
