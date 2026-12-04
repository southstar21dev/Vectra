package push

import (
	"errors"
	"os"
	"strings"
)

const (
	// DefaultTeamID is the Apple developer team the iOS app ships under.
	DefaultTeamID = "3HNYQ2F575"
	// DefaultTopics allows every bundle id of the app (release, debug, the
	// Mac build).
	DefaultTopics = "dev.southstar21.vectra*"
)

// Config is the push settings, read by LoadConfig. Empty key material means
// that transport is off.
type Config struct {
	APNsKey    []byte // the .p8 key, PEM
	APNsKeyID  string
	APNsTeamID string
	// Topics is the allowlist of APNs topics a device may register.
	Topics []string

	FCMServiceAccount []byte // the service account JSON
}

// LoadConfig reads the push settings:
//
//   - VECTRA_APNS_KEY: the .p8 key from App Store Connect, either its PEM
//     contents (a literal "\n" in a one-line value is read as a newline) or
//     the path of the file;
//   - VECTRA_APNS_KEY_ID: the key's id;
//   - VECTRA_APNS_TEAM_ID: default DefaultTeamID;
//   - VECTRA_APNS_TOPICS: comma-separated bundle ids a device may register,
//     an entry ending in "*" is a prefix; default DefaultTopics;
//   - VECTRA_FCM_SERVICE_ACCOUNT: the Firebase service account JSON, its
//     contents or the path of the file.
//
// It returns why a transport is off, for the startup log. The notes never
// contain key material.
func LoadConfig(getenv func(string) string) (Config, []string) {
	var cfg Config
	var notes []string

	cfg.APNsKeyID = strings.TrimSpace(getenv("VECTRA_APNS_KEY_ID"))
	cfg.APNsTeamID = strings.TrimSpace(getenv("VECTRA_APNS_TEAM_ID"))
	if cfg.APNsTeamID == "" {
		cfg.APNsTeamID = DefaultTeamID
	}
	topics := strings.TrimSpace(getenv("VECTRA_APNS_TOPICS"))
	if topics == "" {
		topics = DefaultTopics
	}
	for _, t := range strings.Split(topics, ",") {
		if t = strings.TrimSpace(t); t != "" {
			cfg.Topics = append(cfg.Topics, t)
		}
	}

	key, err := contentsOrFile(getenv("VECTRA_APNS_KEY"), "-----BEGIN", true)
	switch {
	case err != nil:
		notes = append(notes, "VECTRA_APNS_KEY: "+err.Error())
	case len(key) == 0:
		notes = append(notes, "VECTRA_APNS_KEY is not set")
	case cfg.APNsKeyID == "":
		notes = append(notes, "VECTRA_APNS_KEY_ID is not set")
	default:
		cfg.APNsKey = key
	}

	account, err := contentsOrFile(getenv("VECTRA_FCM_SERVICE_ACCOUNT"), "{", false)
	switch {
	case err != nil:
		notes = append(notes, "VECTRA_FCM_SERVICE_ACCOUNT: "+err.Error())
	case len(account) == 0:
		notes = append(notes, "VECTRA_FCM_SERVICE_ACCOUNT is not set")
	default:
		cfg.FCMServiceAccount = account
	}
	return cfg, notes
}

// contentsOrFile returns v itself when it starts with marker (inline
// contents) and otherwise reads v as a file path. With pemNewlines, a one-line
// value has its literal "\n" turned into newlines (not for JSON, where "\n" is
// an escape inside a string). The error never repeats the value: a mangled
// secret would otherwise end up in the log.
func contentsOrFile(v, marker string, pemNewlines bool) ([]byte, error) {
	v = strings.TrimSpace(v)
	if v == "" {
		return nil, nil
	}
	if strings.HasPrefix(v, marker) {
		if pemNewlines && !strings.Contains(v, "\n") {
			v = strings.ReplaceAll(v, `\n`, "\n")
		}
		return []byte(v), nil
	}
	b, err := os.ReadFile(v)
	if err != nil {
		return nil, errors.New("neither the contents (" + marker + "...) nor a readable file path")
	}
	return b, nil
}
