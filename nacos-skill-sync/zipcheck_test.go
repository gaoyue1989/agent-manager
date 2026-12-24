package main

import (
	"archive/zip"
	"bytes"
	"errors"
	"os"
	"strconv"
	"strings"
	"testing"
)

func buildZipBytes(files map[string]string) ([]byte, error) {
	buffer := new(bytes.Buffer)
	writer := zip.NewWriter(buffer)
	for name, content := range files {
		entry, err := writer.Create(name)
		if err != nil {
			return nil, err
		}
		if _, err := entry.Write([]byte(content)); err != nil {
			return nil, err
		}
	}
	if err := writer.Close(); err != nil {
		return nil, err
	}
	return buffer.Bytes(), nil
}

func zipWithNames(entries []string) ([]byte, error) {
	buffer := new(bytes.Buffer)
	writer := zip.NewWriter(buffer)
	for _, name := range entries {
		header := &zip.FileHeader{Name: name, Method: zip.Deflate}
		entry, err := writer.CreateHeader(header)
		if err != nil {
			return nil, err
		}
		if _, err := entry.Write([]byte("body")); err != nil {
			return nil, err
		}
	}
	if err := writer.Close(); err != nil {
		return nil, err
	}
	return buffer.Bytes(), nil
}

func TestCheckZipAcceptsValidPackage(t *testing.T) {
	payload, err := buildZipBytes(map[string]string{
		"SKILL.md":       "---\nname: alpha\n---\nbody",
		"skills/a/a.txt": "content",
	})
	if err != nil {
		t.Fatal(err)
	}
	if err := checkZip("alpha", payload, defaultMaxZipBytes); err != nil {
		t.Fatalf("valid package rejected: %v", err)
	}
}

func TestCheckZipRejectsMissingSkillMD(t *testing.T) {
	payload, err := buildZipBytes(map[string]string{"readme.txt": "no manifest"})
	if err != nil {
		t.Fatal(err)
	}
	if err := checkZip("alpha", payload, defaultMaxZipBytes); !errors.Is(err, errZipNoSkillMD) {
		t.Fatalf("want errZipNoSkillMD, got %v", err)
	}
}

func TestCheckZipRejectsOversizedPackage(t *testing.T) {
	payload, err := buildZipBytes(map[string]string{
		"SKILL.md": strings.Repeat("x", 4096),
	})
	if err != nil {
		t.Fatal(err)
	}
	if err := checkZip("alpha", payload, 1024); !errors.Is(err, errZipTooLarge) {
		t.Fatalf("want errZipTooLarge, got %v", err)
	}
}

func TestCheckZipRejectsTraversalEntry(t *testing.T) {
	payload, err := zipWithNames([]string{"SKILL.md", "../x"})
	if err != nil {
		t.Fatal(err)
	}
	if err := checkZip("alpha", payload, defaultMaxZipBytes); !errors.Is(err, errZipUnsafePath) {
		t.Fatalf("want errZipUnsafePath, got %v", err)
	}
}

func TestCheckZipRejectsInvalidSkillName(t *testing.T) {
	payload, err := buildZipBytes(map[string]string{"SKILL.md": "body"})
	if err != nil {
		t.Fatal(err)
	}
	if err := checkZip("Bad_Name", payload, defaultMaxZipBytes); !errors.Is(err, errZipBadName) {
		t.Fatalf("want errZipBadName, got %v", err)
	}
}

func TestCheckZipRejectsConsecutiveHyphenName(t *testing.T) {
	payload, err := buildZipBytes(map[string]string{"SKILL.md": "body"})
	if err != nil {
		t.Fatal(err)
	}
	if err := checkZip("bad--name", payload, defaultMaxZipBytes); !errors.Is(err, errZipBadName) {
		t.Fatalf("want errZipBadName, got %v", err)
	}
}

func TestCheckZipRejectsSymlinkEntry(t *testing.T) {
	buffer := new(bytes.Buffer)
	writer := zip.NewWriter(buffer)
	header := &zip.FileHeader{Name: "SKILL.md"}
	header.SetMode(os.ModeSymlink | 0o777)
	entry, err := writer.CreateHeader(header)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := entry.Write([]byte("body")); err != nil {
		t.Fatal(err)
	}
	if err := writer.Close(); err != nil {
		t.Fatal(err)
	}
	if err := checkZip("alpha", buffer.Bytes(), defaultMaxZipBytes); !errors.Is(err, errZipSymlink) {
		t.Fatalf("want errZipSymlink, got %v", err)
	}
}

func TestCheckZipRejectsUnreadablePayload(t *testing.T) {
	if err := checkZip("alpha", []byte("not a zip"), defaultMaxZipBytes); !errors.Is(err, errZipUnreadable) {
		t.Fatalf("want errZipUnreadable, got %v", err)
	}
}

func patchZipEntryUncompressedSize(t *testing.T, payload []byte, entryName string, size uint32) []byte {
	t.Helper()
	patched := append([]byte(nil), payload...)
	needle := []byte("PK\x01\x02")
	offset := 0
	for {
		found := bytes.Index(patched[offset:], needle)
		if found < 0 {
			t.Fatalf("central directory entry %q not found", entryName)
		}
		record := offset + found
		nameLen := int(patched[record+28]) | int(patched[record+29])<<8
		name := string(patched[record+46 : record+46+nameLen])
		if name == entryName {
			patched[record+24] = byte(size)
			patched[record+25] = byte(size >> 8)
			patched[record+26] = byte(size >> 16)
			patched[record+27] = byte(size >> 24)
			return patched
		}
		offset = record + 4
	}
}

func TestCheckZipRejectsForgedUncompressedSize(t *testing.T) {
	payload, err := buildZipBytes(map[string]string{
		"SKILL.md": "---\nname: alpha\n---\nbody",
		"big.txt":  strings.Repeat("a", 200000),
	})
	if err != nil {
		t.Fatal(err)
	}
	if int64(len(payload)) >= 50000 {
		t.Fatalf("deflated payload = %d bytes, want a small archive", len(payload))
	}
	forged := patchZipEntryUncompressedSize(t, payload, "big.txt", 0)
	err = checkZip("alpha", forged, 50000)
	if !errors.Is(err, errZipTooLarge) && !errors.Is(err, errZipUnreadable) {
		t.Fatalf("forged zero header must be rejected, got %v", err)
	}
}

func TestCheckZipRejectsTooManyEntries(t *testing.T) {
	buffer := new(bytes.Buffer)
	writer := zip.NewWriter(buffer)
	entries := append([]string{"SKILL.md"}, make([]string, maxZipEntries)...)
	for i := range entries {
		name := entries[i]
		if name == "" {
			name = "skills/alpha/file-" + strconv.Itoa(i) + ".txt"
		}
		entry, err := writer.Create(name)
		if err != nil {
			t.Fatal(err)
		}
		if _, err := entry.Write([]byte("body")); err != nil {
			t.Fatal(err)
		}
	}
	if err := writer.Close(); err != nil {
		t.Fatal(err)
	}
	if err := checkZip("alpha", buffer.Bytes(), defaultMaxZipBytes); !errors.Is(err, errZipTooLarge) {
		t.Fatalf("want errZipTooLarge for too many entries, got %v", err)
	}
}
