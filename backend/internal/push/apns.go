package push

import (
	"bytes"
	"context"
	"crypto/ecdsa"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"sync"
	"time"
)

const (
	// APNsProductionURL serves App Store, TestFlight and the Mac build;
	// APNsSandboxURL serves development builds.
	APNsProductionURL = "https://api.push.apple.com"
	APNsSandboxURL    = "https://api.sandbox.push.apple.com"

	// apnsTokenRefresh is how long one provider token is reused. Apple
	// accepts a token for an hour and refuses new ones more often than every
	// 20 minutes.
	apnsTokenRefresh = 50 * time.Minute
)

// APNsClient sends alerts over the APNs HTTP/2 API with token-based auth.
// net/http speaks HTTP/2 to Apple on its own (TLS with ALPN). The URLs and
// the clock can be replaced in tests.
type APNsClient struct {
	KeyID         string
	TeamID        string
	ProductionURL string
	SandboxURL    string
	HTTP          *http.Client
	Now           func() time.Time

	key *ecdsa.PrivateKey

	mu       sync.Mutex
	token    string
	issuedAt time.Time
}

// NewAPNsClient takes the .p8 key (PEM), its key id and the team id.
func NewAPNsClient(keyPEM []byte, keyID, teamID string) (*APNsClient, error) {
	if keyID == "" || teamID == "" {
		return nil, errors.New("the key id and team id are required")
	}
	key, err := parseP256Key(keyPEM)
	if err != nil {
		return nil, err
	}
	return &APNsClient{
		KeyID:         keyID,
		TeamID:        teamID,
		ProductionURL: APNsProductionURL,
		SandboxURL:    APNsSandboxURL,
		HTTP:          &http.Client{Timeout: sendTimeout},
		Now:           time.Now,
		key:           key,
	}, nil
}

// providerToken returns the cached ES256 JWT, signing a new one when the
// cached one is older than apnsTokenRefresh.
func (c *APNsClient) providerToken() (string, error) {
	c.mu.Lock()
	defer c.mu.Unlock()
	now := c.Now()
	if c.token != "" && now.Sub(c.issuedAt) < apnsTokenRefresh {
		return c.token, nil
	}
	header := struct {
		Alg string `json:"alg"`
		Kid string `json:"kid"`
	}{"ES256", c.KeyID}
	claims := struct {
		Iss string `json:"iss"`
		Iat int64  `json:"iat"`
	}{c.TeamID, now.Unix()}
	token, err := signES256(c.key, header, claims)
	if err != nil {
		return "", err
	}
	c.token, c.issuedAt = token, now
	return token, nil
}

func (c *APNsClient) dropProviderToken() {
	c.mu.Lock()
	c.token = ""
	c.mu.Unlock()
}

// apnsPayload is the alert with the data keys at the top level, next to aps.
func apnsPayload(m Message) ([]byte, error) {
	aps := map[string]any{
		"alert": map[string]string{"title": m.Title, "body": m.Body},
		"sound": "default",
	}
	if m.Category != "" {
		aps["category"] = m.Category
	}
	if m.ThreadID != "" {
		aps["thread-id"] = m.ThreadID
	}
	payload := map[string]any{}
	for k, v := range m.Data {
		payload[k] = v
	}
	payload["aps"] = aps
	return json.Marshal(payload)
}

// Send posts one alert. The host follows t.Kind: apns is production,
// apns_sandbox the sandbox.
func (c *APNsClient) Send(ctx context.Context, t Target, m Message) error {
	var base string
	switch t.Kind {
	case KindAPNs:
		base = c.ProductionURL
	case KindAPNsSandbox:
		base = c.SandboxURL
	default:
		return fmt.Errorf("apns: unsupported kind %q", t.Kind)
	}
	if t.Topic == "" {
		return errors.New("apns: the row has no topic")
	}
	body, err := apnsPayload(m)
	if err != nil {
		return err
	}
	jwt, err := c.providerToken()
	if err != nil {
		return fmt.Errorf("apns: signing the provider token: %w", err)
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, base+"/3/device/"+url.PathEscape(t.Token), bytes.NewReader(body))
	if err != nil {
		return errors.New("apns: could not build the request")
	}
	req.Header.Set("authorization", "bearer "+jwt)
	req.Header.Set("apns-topic", t.Topic)
	req.Header.Set("apns-push-type", "alert")
	req.Header.Set("apns-priority", "10")
	if m.CollapseID != "" {
		req.Header.Set("apns-collapse-id", m.CollapseID)
	}
	req.Header.Set("content-type", "application/json")

	resp, err := c.HTTP.Do(req)
	if err != nil {
		return fmt.Errorf("apns: %w", withoutURL(err))
	}
	defer resp.Body.Close()
	if resp.StatusCode == http.StatusOK {
		_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 4096))
		return nil
	}
	var r struct {
		Reason string `json:"reason"`
	}
	_ = json.NewDecoder(io.LimitReader(resp.Body, 4096)).Decode(&r)
	switch {
	case resp.StatusCode == http.StatusGone, r.Reason == "BadDeviceToken", r.Reason == "Unregistered":
		// BadDeviceToken is also what a sandbox token gets on the production
		// host (or the reverse); the app registers again with the right kind.
		return fmt.Errorf("apns: %d %s: %w", resp.StatusCode, r.Reason, ErrBadToken)
	case r.Reason == "ExpiredProviderToken", r.Reason == "InvalidProviderToken":
		c.dropProviderToken()
	}
	return fmt.Errorf("apns: %d %s", resp.StatusCode, r.Reason)
}
