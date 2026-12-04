package push

import (
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/stretchr/testify/require"
)

func envOf(m map[string]string) func(string) string { return func(k string) string { return m[k] } }

func TestLoadConfigDefaultsAndNotes(t *testing.T) {
	cfg, notes := LoadConfig(envOf(nil))
	require.Equal(t, DefaultTeamID, cfg.APNsTeamID)
	require.Equal(t, []string{DefaultTopics}, cfg.Topics)
	require.Empty(t, cfg.APNsKey)
	require.Empty(t, cfg.FCMServiceAccount)
	require.Equal(t, []string{"VECTRA_APNS_KEY is not set", "VECTRA_FCM_SERVICE_ACCOUNT is not set"}, notes)

	s := NewFromEnv(envOf(nil))
	require.Nil(t, s.APNs)
	require.Nil(t, s.FCM)
	require.True(t, strings.HasPrefix(s.Status(), "push: APNs off, FCM off ("), s.Status())
}

// TestLoadConfigContentsOrPath: keys come inline (a one-line PEM with literal
// \n included) or from a file; the status never repeats key material.
func TestLoadConfigContentsOrPath(t *testing.T) {
	_, keyPEM := testP256Key(t)
	account := testServiceAccount(t)
	dir := t.TempDir()
	keyPath := filepath.Join(dir, "AuthKey.p8")
	accountPath := filepath.Join(dir, "sa.json")
	require.NoError(t, os.WriteFile(keyPath, keyPEM, 0o600))
	require.NoError(t, os.WriteFile(accountPath, account, 0o600))

	oneLine := strings.ReplaceAll(strings.TrimSpace(string(keyPEM)), "\n", `\n`)
	for name, env := range map[string]map[string]string{
		"inline":   {"VECTRA_APNS_KEY": string(keyPEM), "VECTRA_FCM_SERVICE_ACCOUNT": string(account)},
		"one line": {"VECTRA_APNS_KEY": oneLine, "VECTRA_FCM_SERVICE_ACCOUNT": string(account)},
		"files":    {"VECTRA_APNS_KEY": keyPath, "VECTRA_FCM_SERVICE_ACCOUNT": accountPath},
	} {
		env["VECTRA_APNS_KEY_ID"] = "KEY1234567"
		s := NewFromEnv(envOf(env))
		require.NotNil(t, s.APNs, name)
		require.NotNil(t, s.FCM, name)
		require.Equal(t, "push: APNs on, FCM on", s.Status(), name)
		require.Equal(t, DefaultTeamID, s.APNs.(*APNsClient).TeamID)
		require.Equal(t, "vectra-test", s.FCM.(*FCMClient).ProjectID)
	}

	// A key without its id, a mangled key, a missing file.
	s := NewFromEnv(envOf(map[string]string{
		"VECTRA_APNS_KEY":            string(keyPEM),
		"VECTRA_FCM_SERVICE_ACCOUNT": "MIIEsecretlookingvalue",
	}))
	require.Nil(t, s.APNs)
	require.Nil(t, s.FCM)
	require.Contains(t, s.Status(), "VECTRA_APNS_KEY_ID is not set")
	require.Contains(t, s.Status(), "VECTRA_FCM_SERVICE_ACCOUNT: neither")
	require.NotContains(t, s.Status(), "MIIEsecretlookingvalue")

	s = NewFromEnv(envOf(map[string]string{
		"VECTRA_APNS_KEY":    "-----BEGIN PRIVATE KEY-----\nnot base64\n-----END PRIVATE KEY-----",
		"VECTRA_APNS_KEY_ID": "KEY",
	}))
	require.Nil(t, s.APNs)
	require.Contains(t, s.Status(), "APNs: the key is not PEM")
}

func TestTopicAllowlist(t *testing.T) {
	cfg, _ := LoadConfig(envOf(map[string]string{"VECTRA_APNS_TOPICS": " com.example.app , dev.example.*, "}))
	require.Equal(t, []string{"com.example.app", "dev.example.*"}, cfg.Topics)
	s := New(nil, nil, cfg.Topics)
	for topic, want := range map[string]bool{
		"com.example.app":       true,
		"com.example.app.debug": false,
		"dev.example.":          true,
		"dev.example.vectra":    true,
		"dev.examplex":          false,
		"":                      false,
	} {
		require.Equal(t, want, s.TopicAllowed(topic), topic)
	}

	def := New(nil, nil, []string{DefaultTopics})
	require.True(t, def.TopicAllowed("dev.southstar21.vectra"))
	require.True(t, def.TopicAllowed("dev.southstar21.vectra.debug"))
	require.False(t, def.TopicAllowed("com.other.app"))
}
