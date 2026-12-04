package push

import (
	"context"
	"crypto"
	"crypto/rand"
	"crypto/rsa"
	"crypto/sha256"
	"crypto/x509"
	"encoding/json"
	"encoding/pem"
	"errors"
	"net/http"
	"net/url"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/stretchr/testify/require"
)

var (
	rsaOnce sync.Once
	rsaKey  *rsa.PrivateKey
)

// testRSAKey is generated once per test binary: 2048-bit keys are slow.
func testRSAKey(t *testing.T) *rsa.PrivateKey {
	t.Helper()
	rsaOnce.Do(func() {
		var err error
		rsaKey, err = rsa.GenerateKey(rand.Reader, 2048)
		if err != nil {
			panic(err)
		}
	})
	return rsaKey
}

func testRSAKeyPEM(t *testing.T) []byte {
	t.Helper()
	der, err := x509.MarshalPKCS8PrivateKey(testRSAKey(t))
	require.NoError(t, err)
	return pem.EncodeToMemory(&pem.Block{Type: "PRIVATE KEY", Bytes: der})
}

func testServiceAccount(t *testing.T) []byte {
	t.Helper()
	b, err := json.Marshal(map[string]string{
		"type":           "service_account",
		"project_id":     "vectra-test",
		"private_key_id": "kid-1",
		"private_key":    string(testRSAKeyPEM(t)),
		"client_email":   "push@vectra-test.iam.gserviceaccount.com",
		"token_uri":      "https://oauth2.googleapis.com/token",
	})
	require.NoError(t, err)
	return b
}

// tokenServer is a fake Google OAuth endpoint: it checks the assertion and
// hands out access-1, access-2, ...
func tokenServer(t *testing.T, key *rsa.PublicKey, exchanges *int) *recorder {
	t.Helper()
	var srv *recorder
	srv = newRecorder(t, func(w http.ResponseWriter, r *http.Request) {
		reqs := srv.all()
		form, err := url.ParseQuery(string(reqs[len(reqs)-1].Body))
		if err != nil || form.Get("grant_type") != "urn:ietf:params:oauth:grant-type:jwt-bearer" {
			w.WriteHeader(http.StatusBadRequest)
			return
		}
		parts := strings.Split(form.Get("assertion"), ".")
		sig, _ := b64.DecodeString(parts[2])
		sum := sha256.Sum256([]byte(parts[0] + "." + parts[1]))
		if rsa.VerifyPKCS1v15(key, crypto.SHA256, sum[:], sig) != nil {
			w.WriteHeader(http.StatusUnauthorized)
			_, _ = w.Write([]byte(`{"error":"invalid_grant"}`))
			return
		}
		*exchanges++
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"access_token":"access-` + string(rune('0'+*exchanges)) + `","expires_in":3599,"token_type":"Bearer"}`))
	})
	return srv
}

func testFCMClient(t *testing.T, tokenURL, sendURL string) *FCMClient {
	t.Helper()
	c, err := NewFCMClient(testServiceAccount(t))
	require.NoError(t, err)
	c.TokenURL, c.SendURL = tokenURL, sendURL
	return c
}

// TestFCMRequest: the RS256 assertion and its claims, the cached access
// token, and a data-only high-priority message.
func TestFCMRequest(t *testing.T) {
	exchanges := 0
	tokens := tokenServer(t, &testRSAKey(t).PublicKey, &exchanges)
	send := newRecorder(t, func(w http.ResponseWriter, _ *http.Request) {
		_, _ = w.Write([]byte(`{"name":"projects/vectra-test/messages/1"}`))
	})
	c := testFCMClient(t, tokens.URL, send.URL)
	now := time.Unix(1_800_000_000, 0)
	c.Now = func() time.Time { return now }

	target := Target{Token: "fcm-token-1", Kind: KindFCM}
	require.NoError(t, c.Send(context.Background(), target, NewDeviceMessage("dev123", "Galaxy A55")))

	// The assertion.
	form, err := url.ParseQuery(string(tokens.all()[0].Body))
	require.NoError(t, err)
	parts := strings.Split(form.Get("assertion"), ".")
	require.Len(t, parts, 3)
	var header, claims map[string]any
	for i, out := range []*map[string]any{&header, &claims} {
		raw, err := b64.DecodeString(parts[i])
		require.NoError(t, err)
		require.NoError(t, json.Unmarshal(raw, out))
	}
	require.Equal(t, map[string]any{"alg": "RS256", "typ": "JWT", "kid": "kid-1"}, header)
	require.Equal(t, map[string]any{
		"iss":   "push@vectra-test.iam.gserviceaccount.com",
		"scope": "https://www.googleapis.com/auth/firebase.messaging",
		"aud":   tokens.URL,
		"iat":   float64(now.Unix()),
		"exp":   float64(now.Add(time.Hour).Unix()),
	}, claims)

	// The message.
	req := send.all()[0]
	require.Equal(t, "/v1/projects/vectra-test/messages:send", req.Path)
	require.Equal(t, "Bearer access-1", req.Header.Get("Authorization"))
	require.Equal(t, "application/json", req.Header.Get("Content-Type"))
	var body map[string]any
	require.NoError(t, json.Unmarshal(req.Body, &body))
	require.Equal(t, map[string]any{
		"message": map[string]any{
			"token": "fcm-token-1",
			"data": map[string]any{
				"title":     "New sign-in on your account",
				"body":      "A Galaxy A55 signed in. Link it to bring over your timetable and Moodle.",
				"type":      "new_device",
				"device_id": "dev123",
				"url":       "/link-device?d=dev123",
			},
			"android": map[string]any{"priority": "high"},
		},
	}, body, "data only: no notification block")

	// The access token is reused until shortly before it expires.
	now = now.Add(50 * time.Minute)
	require.NoError(t, c.Send(context.Background(), target, NewDeviceMessage("d", "Phone")))
	require.Equal(t, 1, exchanges)
	require.Equal(t, "Bearer access-1", send.all()[1].Header.Get("Authorization"))
	now = now.Add(6 * time.Minute)
	require.NoError(t, c.Send(context.Background(), target, NewDeviceMessage("d", "Phone")))
	require.Equal(t, 2, exchanges)
	require.Equal(t, "Bearer access-2", send.all()[2].Header.Get("Authorization"))

	// Only fcm rows.
	require.Error(t, c.Send(context.Background(), Target{Token: "x", Kind: KindAPNs}, NewDeviceMessage("d", "Phone")))
}

// TestFCMErrors: UNREGISTERED and token INVALID_ARGUMENTs mean a dead token;
// a 401 drops the cached access token.
func TestFCMErrors(t *testing.T) {
	cases := []struct {
		name   string
		status int
		body   string
		dead   bool
	}{
		{"unregistered", 404, `{"error":{"code":404,"message":"Requested entity was not found.","status":"NOT_FOUND","details":[{"@type":"type.googleapis.com/google.firebase.fcm.v1.FcmError","errorCode":"UNREGISTERED"}]}}`, true},
		{"invalid token", 400, `{"error":{"code":400,"message":"The registration token is not a valid FCM registration token","status":"INVALID_ARGUMENT","details":[{"@type":"type.googleapis.com/google.firebase.fcm.v1.FcmError","errorCode":"INVALID_ARGUMENT"}]}}`, true},
		{"token field violation", 400, `{"error":{"code":400,"message":"Invalid value","status":"INVALID_ARGUMENT","details":[{"@type":"type.googleapis.com/google.rpc.BadRequest","fieldViolations":[{"field":"message.token","description":"Invalid registration token"}]}]}}`, true},
		{"other project", 403, `{"error":{"code":403,"status":"PERMISSION_DENIED","details":[{"errorCode":"SENDER_ID_MISMATCH"}]}}`, true},
		{"payload problem", 400, `{"error":{"code":400,"message":"Invalid JSON payload received.","status":"INVALID_ARGUMENT","details":[{"@type":"type.googleapis.com/google.rpc.BadRequest","fieldViolations":[{"field":"message.data"}]}]}}`, false},
		{"quota", 429, `{"error":{"code":429,"status":"RESOURCE_EXHAUSTED","details":[{"errorCode":"QUOTA_EXCEEDED"}]}}`, false},
		{"unavailable", 503, `{"error":{"code":503,"status":"UNAVAILABLE"}}`, false},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			exchanges := 0
			tokens := tokenServer(t, &testRSAKey(t).PublicKey, &exchanges)
			send := newRecorder(t, func(w http.ResponseWriter, _ *http.Request) {
				w.WriteHeader(tc.status)
				_, _ = w.Write([]byte(tc.body))
			})
			c := testFCMClient(t, tokens.URL, send.URL)
			err := c.Send(context.Background(), Target{Token: "fcm-token-secret", Kind: KindFCM}, NewDeviceMessage("d", "Phone"))
			require.Error(t, err)
			require.Equal(t, tc.dead, errors.Is(err, ErrBadToken), err)
			require.NotContains(t, err.Error(), "fcm-token-secret")
		})
	}

	t.Run("401 renews the access token", func(t *testing.T) {
		exchanges := 0
		tokens := tokenServer(t, &testRSAKey(t).PublicKey, &exchanges)
		status := http.StatusUnauthorized
		send := newRecorder(t, func(w http.ResponseWriter, _ *http.Request) { w.WriteHeader(status) })
		c := testFCMClient(t, tokens.URL, send.URL)
		target := Target{Token: "t", Kind: KindFCM}
		require.Error(t, c.Send(context.Background(), target, NewDeviceMessage("d", "Phone")))
		status = http.StatusOK
		require.NoError(t, c.Send(context.Background(), target, NewDeviceMessage("d", "Phone")))
		require.Equal(t, 2, exchanges)
	})

	t.Run("a refused exchange is an error", func(t *testing.T) {
		tokens := newRecorder(t, func(w http.ResponseWriter, _ *http.Request) {
			w.WriteHeader(http.StatusBadRequest)
			_, _ = w.Write([]byte(`{"error":"invalid_grant"}`))
		})
		send := newRecorder(t, ok)
		c := testFCMClient(t, tokens.URL, send.URL)
		err := c.Send(context.Background(), Target{Token: "t", Kind: KindFCM}, NewDeviceMessage("d", "Phone"))
		require.ErrorContains(t, err, "invalid_grant")
		require.Empty(t, send.all())
	})
}

func TestNewFCMClientRejectsBadAccounts(t *testing.T) {
	_, err := NewFCMClient([]byte("{"))
	require.Error(t, err)
	_, err = NewFCMClient([]byte(`{"project_id":"p","client_email":"e"}`))
	require.Error(t, err)
	_, keyPEM := testP256Key(t)
	b, _ := json.Marshal(map[string]string{"project_id": "p", "client_email": "e", "private_key": string(keyPEM)})
	_, err = NewFCMClient(b)
	require.ErrorContains(t, err, "not RSA")
}
