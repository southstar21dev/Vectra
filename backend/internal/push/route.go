package push

import (
	"net/http"
	"regexp"
	"strings"

	"ganigeorgiev.com/pocketbase/pocketbase/core"
)

// maxTokenLength is the Max of devices.push_token.
const maxTokenLength = 4096

var (
	// An APNs device token is hex (32 bytes today; Apple allows it to grow).
	apnsToken = regexp.MustCompile(`^[0-9a-fA-F]{32,200}$`)
	// FCM registration tokens are URL-safe text (length: maxTokenLength).
	fcmToken  = regexp.MustCompile(`^[A-Za-z0-9_:.\-]+$`)
	topicName = regexp.MustCompile(`^[A-Za-z0-9.\-]{1,200}$`)
)

// TokenHandler is POST /api/vectra/devices/{id}/push. The owner of the
// devices row stores where that device gets its pushes:
//
//	{"token": "...", "kind": "fcm" | "apns" | "apns_sandbox", "topic": "..."}
//
// topic is the iOS bundle id, required for the APNs kinds and checked
// against the allowlist; it is ignored for fcm. An empty token clears push
// for the row. The token is cleared from any other row first (Register's
// hook). Answers 204; another user's row or a missing one is a 404.
//
// The push fields are Hidden, so the records API never shows them and drops
// them from the app's create and update bodies: this route is the only way
// in. s may be nil (default allowlist).
func TokenHandler(s *Service) func(*core.RequestEvent) error {
	if s == nil {
		s = New(nil, nil, []string{DefaultTopics})
	}
	return func(e *core.RequestEvent) error {
		if e.Auth == nil {
			return e.UnauthorizedError("Authentication required", nil)
		}
		var body struct {
			Token string `json:"token"`
			Kind  string `json:"kind"`
			Topic string `json:"topic"`
		}
		if err := e.BindBody(&body); err != nil {
			return e.BadRequestError("Invalid request body", err)
		}
		rec, err := e.App.FindRecordById(DevicesCollection, e.Request.PathValue("id"))
		if err != nil || rec.GetString("user") != e.Auth.Id {
			return e.NotFoundError("Device not found", nil)
		}

		token, kind, topic := strings.TrimSpace(body.Token), body.Kind, strings.TrimSpace(body.Topic)
		switch {
		case token == "":
			kind, topic = "", ""
		case kind == KindFCM:
			if len(token) > maxTokenLength || !fcmToken.MatchString(token) {
				return e.BadRequestError("Invalid FCM token", nil)
			}
			topic = ""
		case kind == KindAPNs, kind == KindAPNsSandbox:
			if !apnsToken.MatchString(token) {
				return e.BadRequestError("Invalid APNs token", nil)
			}
			if !topicName.MatchString(topic) || !s.TopicAllowed(topic) {
				return e.BadRequestError("This APNs topic is not allowed", nil)
			}
		default:
			return e.BadRequestError("kind must be fcm, apns or apns_sandbox", nil)
		}

		rec.Set("push_token", token)
		rec.Set("push_kind", kind)
		rec.Set("push_topic", topic)
		if err := e.App.RunInTransaction(func(tx core.App) error { return tx.Save(rec) }); err != nil {
			return e.InternalServerError("Could not store the push token", err)
		}
		return e.NoContent(http.StatusNoContent)
	}
}
