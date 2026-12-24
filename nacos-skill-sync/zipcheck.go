package main

import (
	"archive/zip"
	"bytes"
	"errors"
	"os"
	"path"
	"regexp"
	"strings"
	"unicode/utf8"
)

const (
	skillNameMaxLength = 64
	skillManifestName  = "SKILL.md"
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
	var total int64
	hasManifest := false
	for _, entry := range reader.File {
		if !safeZipEntryName(entry.Name) {
			return errZipUnsafePath
		}
		if entry.Mode()&os.ModeSymlink != 0 {
			return errZipSymlink
		}
		total += int64(entry.UncompressedSize64)
		if maxZipBytes > 0 && total > maxZipBytes {
			return errZipTooLarge
		}
		if !entry.FileInfo().IsDir() && path.Base(strings.TrimSuffix(entry.Name, "/")) == skillManifestName {
			hasManifest = true
		}
	}
	if !hasManifest {
		return errZipNoSkillMD
	}
	return nil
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
