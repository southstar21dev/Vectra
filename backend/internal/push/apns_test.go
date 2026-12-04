package push

import (
	"bytes"
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha256"
	"crypto/x509"
	"encoding/json"
	"encoding/pem"
	"errors"
	"io"
	"math/big"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/stretchr/testify/require"
)

const testAPNsToken = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"

func testP256Key(t *testing.T) (*ecdsa.PrivateKey, []byte) {
	t.Helper()
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	require.NoError(t, err)
	der, err := x509.MarshalPKCS8PrivateKey(key)
	require.NoError(t, err)
	return key, pem.EncodeToMemory(&pem.Block{Type: "PRIVATE KEY", Bytes: der})
}

// verifyES256 checks a compact JWT against pub and returns its header and
// claims.
func verifyES256(t *testing.T, pub *ecdsa.PublicKey, jwt string) (header, claims map[string]any) {
	t.Helper()
	parts := strings.Split(jwt, ".")
	require.Len(t, parts, 3)
	sig, err := b64.DecodeString(parts[2])
	require.NoError(t, err)
	require.Len(t, sig, 64, "JWS ES256 signatures are r||s, not ASN.1")
	sum := sha256.Sum256([]byte(parts[0] + "." + parts[1]))
	r, s := new(big.Int).SetBytes(sig[:32]), new(big.Int).SetBytes(sig[32:])
	require.True(t, ecdsa.Verify(pub, sum[:], r, s), "the signature must verify with the key's public half")
	for i, out := range []*map[string]any{&header, &claims} {
		raw, err := b64.DecodeString(parts[i])
		require.NoError(t, err)
		require.NoError(t, json.Unmarshal(raw, out))
	}
	return header, claims
}

type capturedRequest struct {
	Host   string
	Path   string
	Header http.Header
	Body   []byte
}

// recorder is an httptest server that stores every request and answers with
// respond.
type recorder struct {
	*httptest.Server
	mu       sync.Mutex
	requests []capturedRequest
}

func newRecorder(t *testing.T, respond func(w http.ResponseWriter, r *http.Request)) *recorder {
	t.Helper()
	rec := &recorder{}
	rec.Server = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		body, _ := io.ReadAll(r.Body)
		rec.mu.Lock()
		rec.requests = append(rec.requests, capturedRequest{Host: r.Host, Path: r.URL.EscapedPath(), Header: r.Header.Clone(), Body: body})
		rec.mu.Unlock()
		r.Body = io.NopCloser(bytes.NewReader(body))
		respond(w, r)
	}))
	t.Cleanup(rec.Close)
	return rec
}

func (r *recorder) all() []capturedRequest {
	r.mu.Lock()
	defer r.mu.Unlock()
	return append([]capturedRequest(nil), r.requests...)
}

func ok(w http.ResponseWriter, _ *http.Request) { w.WriteHeader(http.StatusOK) }

func testAPNsClient(t *testing.T, prod, sandbox string) (*APNsClient, *ecdsa.PrivateKey) {
	t.Helper()
	key, keyPEM := testP256Key(t)
	c, err := NewAPNsClient(keyPEM, "KEY1234567", "TEAM123456")
	require.NoError(t, err)
	c.ProductionURL, c.SandboxURL = prod, sandbox
	return c, key
}

// TestAPNsRequest: path, headers, a provider token that verifies with the
// key, the payload, and the host per kind.
func TestAPNsRequest(t *testing.T) {
	prod := newRecorder(t, ok)
	sandbox := newRecorder(t, ok)
	c, key := testAPNsClient(t, prod.URL, sandbox.URL)
	now := time.Unix(1_800_000_000, 0)
	c.Now = func() time.Time { return now }

	msg := NewDeviceMessage("dev123", "Galaxy A55")
	require.NoError(t, c.Send(context.Background(), Target{Token: testAPNsToken, Kind: KindAPNs, Topic: "dev.southstar21.vectra"}, msg))
	require.Len(t, prod.all(), 1)
	require.Empty(t, sandbox.all())

	req := prod.all()[0]
	require.Equal(t, "/3/device/"+testAPNsToken, req.Path)
	require.Equal(t, "dev.southstar21.vectra", req.Header.Get("apns-topic"))
	require.Equal(t, "alert", req.Header.Get("apns-push-type"))
	require.Equal(t, "10", req.Header.Get("apns-priority"))
	require.Equal(t, "new-device-dev123", req.Header.Get("apns-collapse-id"))
	require.Equal(t, "application/json", req.Header.Get("content-type"))

	auth := req.Header.Get("authorization")
	require.True(t, strings.HasPrefix(auth, "bearer "), auth)
	header, claims := verifyES256(t, &key.PublicKey, strings.TrimPrefix(auth, "bearer "))
	require.Equal(t, map[string]any{"alg": "ES256", "kid": "KEY1234567"}, header)
	require.Equal(t, map[string]any{"iss": "TEAM123456", "iat": float64(now.Unix())}, claims)

	var payload map[string]any
	require.NoError(t, json.Unmarshal(req.Body, &payload))
	require.Equal(t, map[string]any{
		"aps": map[string]any{
			"alert":     map[string]any{"title": "New sign-in on your account", "body": "A Galaxy A55 signed in. Link it to bring over your timetable and Moodle."},
			"sound":     "default",
			"category":  "NEW_DEVICE",
			"thread-id": "new-device",
		},
		"type":      "new_device",
		"device_id": "dev123",
		"url":       "/link-device?d=dev123",
	}, payload)

	// apns_sandbox goes to the sandbox host only.
	require.NoError(t, c.Send(context.Background(), Target{Token: testAPNsToken, Kind: KindAPNsSandbox, Topic: "dev.southstar21.vectra.debug"}, msg))
	require.Len(t, prod.all(), 1)
	require.Len(t, sandbox.all(), 1)
	require.Equal(t, "dev.southstar21.vectra.debug", sandbox.all()[0].Header.Get("apns-topic"))

	// Other kinds and a missing topic are refused without a request.
	require.Error(t, c.Send(context.Background(), Target{Token: testAPNsToken, Kind: KindFCM, Topic: "x"}, msg))
	require.Error(t, c.Send(context.Background(), Target{Token: testAPNsToken, Kind: KindAPNs}, msg))
	require.Len(t, prod.all(), 1)
}

// TestAPNsProviderTokenCache: one token is reused for 50 minutes, then a new
// one is signed; Apple's ExpiredProviderToken also forces a new one.
func TestAPNsProviderTokenCache(t *testing.T) {
	expire := false
	prod := newRecorder(t, func(w http.ResponseWriter, _ *http.Request) {
		if expire {
			w.WriteHeader(http.StatusForbidden)
			_, _ = w.Write([]byte(`{"reason":"ExpiredProviderToken"}`))
			return
		}
		w.WriteHeader(http.StatusOK)
	})
	c, _ := testAPNsClient(t, prod.URL, prod.URL)
	now := time.Unix(1_800_000_000, 0)
	c.Now = func() time.Time { return now }
	target := Target{Token: testAPNsToken, Kind: KindAPNs, Topic: "dev.southstar21.vectra"}
	send := func() string {
		_ = c.Send(context.Background(), target, NewDeviceMessage("d", "Phone"))
		reqs := prod.all()
		return reqs[len(reqs)-1].Header.Get("authorization")
	}

	first := send()
	now = now.Add(49 * time.Minute)
	require.Equal(t, first, send(), "reused within 50 minutes")
	now = now.Add(2 * time.Minute)
	second := send()
	require.NotEqual(t, first, second, "re-signed after 50 minutes")

	now = now.Add(time.Second) // a new iat, so a new token differs
	expire = true
	require.Equal(t, second, send(), "the refused request still used the cached token")
	expire = false
	require.NotEqual(t, second, send(), "ExpiredProviderToken drops the cached token")
}

// TestAPNsErrors: 410, BadDeviceToken and Unregistered mean a dead token;
// other refusals do not. No error text carries the device token.
func TestAPNsErrors(t *testing.T) {
	cases := []struct {
		status int
		body   string
		dead   bool
	}{
		{http.StatusGone, `{"reason":"Unregistered","timestamp":1}`, true},
		{http.StatusGone, ``, true},
		{http.StatusBadRequest, `{"reason":"BadDeviceToken"}`, true},
		{http.StatusBadRequest, `{"reason":"DeviceTokenNotForTopic"}`, false},
		{http.StatusTooManyRequests, `{"reason":"TooManyRequests"}`, false},
		{http.StatusInternalServerError, `{"reason":"InternalServerError"}`, false},
	}
	for _, tc := range cases {
		srv := newRecorder(t, func(w http.ResponseWriter, _ *http.Request) {
			w.WriteHeader(tc.status)
			_, _ = w.Write([]byte(tc.body))
		})
		c, _ := testAPNsClient(t, srv.URL, srv.URL)
		err := c.Send(context.Background(), Target{Token: testAPNsToken, Kind: KindAPNs, Topic: "dev.southstar21.vectra"}, NewDeviceMessage("d", "Phone"))
		require.Error(t, err)
		require.Equal(t, tc.dead, errors.Is(err, ErrBadToken), "%d %s: %v", tc.status, tc.body, err)
		require.NotContains(t, err.Error(), testAPNsToken)
	}

	// A transport error names no URL, so no token either.
	srv := newRecorder(t, ok)
	srv.Close()
	c, _ := testAPNsClient(t, srv.URL, srv.URL)
	err := c.Send(context.Background(), Target{Token: testAPNsToken, Kind: KindAPNs, Topic: "dev.southstar21.vectra"}, NewDeviceMessage("d", "Phone"))
	require.Error(t, err)
	require.False(t, errors.Is(err, ErrBadToken))
	require.NotContains(t, err.Error(), testAPNsToken)
}

func TestNewAPNsClientRejectsBadKeys(t *testing.T) {
	_, keyPEM := testP256Key(t)
	_, err := NewAPNsClient(keyPEM, "", "TEAM")
	require.Error(t, err)
	_, err = NewAPNsClient([]byte("not a key"), "KEY", "TEAM")
	require.Error(t, err)
	_, err = NewAPNsClient(testRSAKeyPEM(t), "KEY", "TEAM")
	require.ErrorContains(t, err, "P-256")
}
