package service

import (
	"errors"
	"strings"
	"testing"
)

func TestEncryptDecryptRoundTrip(t *testing.T) {
	key, err := skillSyncKeyMaterial("unit-test-secret")
	if err != nil {
		t.Fatalf("key material: %v", err)
	}
	if len(key) != skillSyncSecretKeySize {
		t.Fatalf("key size = %d, want %d", len(key), skillSyncSecretKeySize)
	}
	first, err := encryptSkillSyncSecret(key, "p@ssw0rd-with-symbols")
	if err != nil {
		t.Fatalf("encrypt: %v", err)
	}
	if !strings.HasPrefix(first, skillSyncSecretPrefix+skillSyncSecretSep) {
		t.Fatalf("ciphertext = %q, want %s: prefix", first, skillSyncSecretPrefix)
	}
	if strings.Contains(first, "p@ssw0rd-with-symbols") {
		t.Fatalf("ciphertext leaks plaintext: %q", first)
	}
	plaintext, err := decryptSkillSyncSecret(key, first)
	if err != nil {
		t.Fatalf("decrypt: %v", err)
	}
	if plaintext != "p@ssw0rd-with-symbols" {
		t.Fatalf("plaintext = %q, want round trip", plaintext)
	}
	second, err := encryptSkillSyncSecret(key, "p@ssw0rd-with-symbols")
	if err != nil {
		t.Fatalf("encrypt twice: %v", err)
	}
	if first == second {
		t.Fatalf("two encryptions of the same plaintext must differ (random nonce)")
	}
}

func TestDecryptRejectsWrongKey(t *testing.T) {
	key, err := skillSyncKeyMaterial("unit-test-secret")
	if err != nil {
		t.Fatalf("key material: %v", err)
	}
	other, err := skillSyncKeyMaterial("another-secret")
	if err != nil {
		t.Fatalf("key material: %v", err)
	}
	ciphertext, err := encryptSkillSyncSecret(key, "secret-value")
	if err != nil {
		t.Fatalf("encrypt: %v", err)
	}
	if _, err := decryptSkillSyncSecret(other, ciphertext); !errors.Is(err, ErrSkillSyncConfigUnreadable) {
		t.Fatalf("decrypt with wrong key err = %v, want ErrSkillSyncConfigUnreadable", err)
	}
}

func TestDecryptRejectsTamperedCiphertext(t *testing.T) {
	key, err := skillSyncKeyMaterial("unit-test-secret")
	if err != nil {
		t.Fatalf("key material: %v", err)
	}
	ciphertext, err := encryptSkillSyncSecret(key, "secret-value")
	if err != nil {
		t.Fatalf("encrypt: %v", err)
	}
	cases := map[string]string{
		"missing_prefix":  strings.TrimPrefix(ciphertext, skillSyncSecretPrefix+skillSyncSecretSep),
		"wrong_prefix":    "v2" + skillSyncSecretSep + strings.TrimPrefix(ciphertext, skillSyncSecretPrefix+skillSyncSecretSep),
		"bad_base64":      skillSyncSecretPrefix + skillSyncSecretSep + "!!!not-base64!!!",
		"truncated_bytes": skillSyncSecretPrefix + skillSyncSecretSep + "YWJj",
		"flipped_payload": ciphertext[:len(ciphertext)-2] + "AA",
	}
	for name, tampered := range cases {
		t.Run(name, func(t *testing.T) {
			if _, err := decryptSkillSyncSecret(key, tampered); !errors.Is(err, ErrSkillSyncConfigUnreadable) {
				t.Fatalf("decrypt err = %v, want ErrSkillSyncConfigUnreadable", err)
			}
		})
	}
}

func TestEncryptRejectsEmptyKeyMaterial(t *testing.T) {
	if _, err := skillSyncKeyMaterial(""); !errors.Is(err, ErrSkillSyncKeyUnavailable) {
		t.Fatalf("key material err = %v, want ErrSkillSyncKeyUnavailable", err)
	}
	if _, err := encryptSkillSyncSecret(nil, "secret-value"); !errors.Is(err, ErrSkillSyncKeyUnavailable) {
		t.Fatalf("encrypt err = %v, want ErrSkillSyncKeyUnavailable", err)
	}
	if _, err := decryptSkillSyncSecret(nil, "v1:AAAA"); !errors.Is(err, ErrSkillSyncKeyUnavailable) {
		t.Fatalf("decrypt err = %v, want ErrSkillSyncKeyUnavailable", err)
	}
}
