package push

import (
	"bytes"
	"context"
	"crypto/rsa"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strings"
	"sync"
	"time"
)

const (
	// FCMSendURL is the FCM HTTP v1 host; GoogleTokenURL the OAuth endpoint
	// that turns the service account's signed JWT into an access token.
	FCMSendURL     = "https://fcm.googleapis.com"
	GoogleTokenURL = "https://oauth2.googleapis.com/token"

	fcmScope = "https://www.googleapis.com/auth/firebase.messaging"
	// accessTokenMargin renews the access token this long before it expires.
	accessTokenMargin = 5 * time.Minute
)

// FCMClient sends data messages over the FCM HTTP v1 API, authenticated as a
// service account. The URLs and the clock can be replaced in tests.
type FCMClient struct {
	ProjectID   string
	ClientEmail string
	KeyID       string
	TokenURL    string
	SendURL     string
	HTTP        *http.Client
	Now         func() time.Time

	key *rsa.PrivateKey

	mu      sync.Mutex
	access  string
	expires time.Time
}

// NewFCMClient takes the service account JSON from the Firebase console.
func NewFCMClient(serviceAccount []byte) (*FCMClient, error) {
	var sa struct {
		ProjectID    string `json:"project_id"`
		ClientEmail  string `json:"client_email"`
		PrivateKeyID string `json:"private_key_id"`
		PrivateKey   string `json:"private_key"`
	}
	if err := json.Unmarshal(serviceAccount, &sa); err != nil {
		return nil, errors.New("the service account is not valid JSON")
	}
	if sa.ProjectID == "" || sa.ClientEmail == "" || sa.PrivateKey == "" {
		return nil, errors.New("the service account lacks project_id, client_email or private_key")
	}
	k, err := parsePrivateKey([]byte(sa.PrivateKey))
	if err != nil {
		return nil, err
	}
	key, ok := k.(*rsa.PrivateKey)
	if !ok {
		return nil, errors.New("the service account key is not RSA")
	}
	return &FCMClient{
		ProjectID:   sa.ProjectID,
		ClientEmail: sa.ClientEmail,
		KeyID:       sa.PrivateKeyID,
		TokenURL:    GoogleTokenURL,
		SendURL:     FCMSendURL,
		HTTP:        &http.Client{Timeout: sendTimeout},
		Now:         time.Now,
		key:         key,
	}, nil
}

// accessToken returns the cached OAuth access token, exchanging a new
// RS256 assertion for one when it is missing or about to expire. The lock is
// held across the exchange so concurrent sends share one.
func (c *FCMClient) accessToken(ctx context.Context) (string, error) {
	c.mu.Lock()
	defer c.mu.Unlock()
	now := c.Now()
	if c.access != "" && now.Before(c.expires) {
		return c.access, nil
	}
	header := struct {
		Alg string `json:"alg"`
		Typ string `json:"typ"`
		Kid string `json:"kid,omitempty"`
	}{"RS256", "JWT", c.KeyID}
	claims := struct {
		Iss   string `json:"iss"`
		Scope string `json:"scope"`
		Aud   string `json:"aud"`
		Iat   int64  `json:"iat"`
		Exp   int64  `json:"exp"`
	}{c.ClientEmail, fcmScope, c.TokenURL, now.Unix(), now.Add(time.Hour).Unix()}
	assertion, err := signRS256(c.key, header, claims)
	if err != nil {
		return "", err
	}
	form := url.Values{
		"grant_type": {"urn:ietf:params:oauth:grant-type:jwt-bearer"},
		"assertion":  {assertion},
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, c.TokenURL, strings.NewReader(form.Encode()))
	if err != nil {
		return "", err
	}
	req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	resp, err := c.HTTP.Do(req)
	if err != nil {
		return "", err
	}
	defer resp.Body.Close()
	var tok struct {
		AccessToken string `json:"access_token"`
		ExpiresIn   int64  `json:"expires_in"`
		Error       string `json:"error"`
	}
	_ = json.NewDecoder(io.LimitReader(resp.Body, 64<<10)).Decode(&tok)
	if resp.StatusCode != http.StatusOK || tok.AccessToken == "" {
		return "", fmt.Errorf("token exchange: %d %s", resp.StatusCode, tok.Error)
	}
	if tok.ExpiresIn <= 0 {
		tok.ExpiresIn = 3600
	}
	c.access = tok.AccessToken
	c.expires = now.Add(time.Duration(tok.ExpiresIn)*time.Second - accessTokenMargin)
	return c.access, nil
}

func (c *FCMClient) dropAccessToken() {
	c.mu.Lock()
	c.access = ""
	c.mu.Unlock()
}

// fcmPayload is a data-only message: the Android app builds the notification
// itself (so it can add action buttons), title and body included.
func fcmPayload(token string, m Message) ([]byte, error) {
	data := map[string]string{"title": m.Title, "body": m.Body}
	for k, v := range m.Data {
		data[k] = v
	}
	return json.Marshal(map[string]any{
		"message": map[string]any{
			"token":   token,
			"data":    data,
			"android": map[string]string{"priority": "high"},
		},
	})
}

// fcmError is the error body of messages:send.
type fcmError struct {
	Error struct {
		Code    int    `json:"code"`
		Message string `json:"message"`
		Status  string `json:"status"`
		Details []struct {
			ErrorCode       string `json:"errorCode"`
			FieldViolations []struct {
				Field string `json:"field"`
			} `json:"fieldViolations"`
		} `json:"details"`
	} `json:"error"`
}

// badToken reports whether FCM refused the token itself: UNREGISTERED, a
// SENDER_ID_MISMATCH (a token of another Firebase project), or an
// INVALID_ARGUMENT about message.token or the registration token. Other
// INVALID_ARGUMENTs would be about the payload and keep the token.
func (e fcmError) badToken() bool {
	for _, d := range e.Error.Details {
		switch d.ErrorCode {
		case "UNREGISTERED", "SENDER_ID_MISMATCH":
			return true
		}
		for _, v := range d.FieldViolations {
			if v.Field == "message.token" {
				return true
			}
		}
	}
	return e.Error.Status == "INVALID_ARGUMENT" &&
		strings.Contains(strings.ToLower(e.Error.Message), "registration token")
}

func (e fcmError) code() string {
	for _, d := range e.Error.Details {
		if d.ErrorCode != "" {
			return d.ErrorCode
		}
	}
	return e.Error.Status
}

// Send posts one data message.
func (c *FCMClient) Send(ctx context.Context, t Target, m Message) error {
	if t.Kind != KindFCM {
		return fmt.Errorf("fcm: unsupported kind %q", t.Kind)
	}
	body, err := fcmPayload(t.Token, m)
	if err != nil {
		return err
	}
	access, err := c.accessToken(ctx)
	if err != nil {
		return fmt.Errorf("fcm: %w", withoutURL(err))
	}
	endpoint := c.SendURL + "/v1/projects/" + url.PathEscape(c.ProjectID) + "/messages:send"
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, endpoint, bytes.NewReader(body))
	if err != nil {
		return errors.New("fcm: could not build the request")
	}
	req.Header.Set("Authorization", "Bearer "+access)
	req.Header.Set("Content-Type", "application/json")
	resp, err := c.HTTP.Do(req)
	if err != nil {
		return fmt.Errorf("fcm: %w", withoutURL(err))
	}
	defer resp.Body.Close()
	if resp.StatusCode == http.StatusOK {
		_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 4096))
		return nil
	}
	var e fcmError
	_ = json.NewDecoder(io.LimitReader(resp.Body, 64<<10)).Decode(&e)
	if resp.StatusCode == http.StatusUnauthorized {
		c.dropAccessToken()
	}
	if e.badToken() {
		return fmt.Errorf("fcm: %d %s: %w", resp.StatusCode, e.code(), ErrBadToken)
	}
	return fmt.Errorf("fcm: %d %s", resp.StatusCode, e.code())
}
