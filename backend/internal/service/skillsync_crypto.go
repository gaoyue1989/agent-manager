package service

import (
	"crypto/aes"
	"crypto/cipher"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"errors"
	"io"
	"strings"
)

const (
	skillSyncSecretPrefix   = "v1"
	skillSyncSecretKeySize  = 32
	skillSyncSecretNonceLen = 12
	skillSyncSecretSep      = ":"
)

var (
	ErrSkillSyncConfigUnreadable = errors.New("skill-sync config is unreadable")
	ErrSkillSyncKeyUnavailable   = errors.New("skill-sync config key is unavailable")
)

func skillSyncKeyMaterial(key string) ([]byte, error) {
	if key == "" {
		return nil, ErrSkillSyncKeyUnavailable
	}
	sum := sha256.Sum256([]byte(key))
	material := make([]byte, skillSyncSecretKeySize)
	copy(material, sum[:])
	return material, nil
}

func encryptSkillSyncSecret(key []byte, plaintext string) (string, error) {
	gcm, err := skillSyncGCM(key)
	if err != nil {
		return "", err
	}
	nonce := make([]byte, gcm.NonceSize())
	if _, err := io.ReadFull(rand.Reader, nonce); err != nil {
		return "", err
	}
	sealed := gcm.Seal(nonce, nonce, []byte(plaintext), nil)
	return skillSyncSecretPrefix + skillSyncSecretSep + base64.StdEncoding.EncodeToString(sealed), nil
}

func decryptSkillSyncSecret(key []byte, ciphertext string) (string, error) {
	prefix := skillSyncSecretPrefix + skillSyncSecretSep
	if !strings.HasPrefix(ciphertext, prefix) {
		return "", ErrSkillSyncConfigUnreadable
	}
	raw, err := base64.StdEncoding.DecodeString(strings.TrimPrefix(ciphertext, prefix))
	if err != nil {
		return "", ErrSkillSyncConfigUnreadable
	}
	gcm, err := skillSyncGCM(key)
	if err != nil {
		return "", err
	}
	if len(raw) < gcm.NonceSize()+gcm.Overhead() {
		return "", ErrSkillSyncConfigUnreadable
	}
	plaintext, err := gcm.Open(nil, raw[:gcm.NonceSize()], raw[gcm.NonceSize():], nil)
	if err != nil {
		return "", ErrSkillSyncConfigUnreadable
	}
	return string(plaintext), nil
}

func skillSyncGCM(key []byte) (cipher.AEAD, error) {
	if len(key) == 0 {
		return nil, ErrSkillSyncKeyUnavailable
	}
	block, err := aes.NewCipher(key)
	if err != nil {
		return nil, err
	}
	return cipher.NewGCM(block)
}
