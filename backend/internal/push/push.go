// Package push sends the "New sign-in on your account" notification. A new
// device marks its own devices row with needs_link (migration 1700000018)
// while it has no vault key; every other device of the same user that has a
// push token then hears about it, so one of them can hand the end-to-end
// sealed links over by QR (internal/e2e).
//
// Two transports: APNs for iOS, TestFlight and the Mac build (apns.go), and
// FCM HTTP v1 for Android (fcm.go). A transport without its settings is off
// and rows of its kind are skipped. Sends run in the background after the
// record is saved, so they never hold up the request; failures are logged and
// a token the push service calls dead is cleared from its row.
//
// The push fields of a devices row are Hidden, so the records API neither
// returns nor accepts them from the app: it stores them through
// POST /api/vectra/devices/{id}/push (TokenHandler).
package push

import (
	"context"
	"errors"
	"fmt"
	"log"
	"strings"
	"sync"
	"time"

	"ganigeorgiev.com/pocketbase/dbx"
	"ganigeorgiev.com/pocketbase/pocketbase/core"

	"vectra/pb/internal/limits"
	"vectra/pb/internal/ratelimit"
)

const (
	// DevicesCollection is the "Linked devices" list (migration 1700000017).
	DevicesCollection = "devices"

	// KindFCM, KindAPNs and KindAPNsSandbox are the values of devices.push_kind.
	// apns_sandbox is a development build talking to Apple's sandbox host;
	// TestFlight and App Store builds use apns.
	KindFCM         = "fcm"
	KindAPNs        = "apns"
	KindAPNsSandbox = "apns_sandbox"

	// sendTimeout bounds one delivery, token exchange included.
	sendTimeout = 20 * time.Second
)

// ErrBadToken marks a send the push service refused because the token will
// never work again (app uninstalled, token from another environment). The
// caller clears the token from its row.
var ErrBadToken = errors.New("push token is no longer valid")

// Message is one notification.
type Message struct {
	Title string
	Body  string
	// Data travels with the notification: top-level keys of the APNs
	// payload, the data map of an FCM message.
	Data map[string]string
	// Category, ThreadID and CollapseID are APNs only.
	Category   string
	ThreadID   string
	CollapseID string
}

// Target is where a message goes: the push fields of one devices row.
type Target struct {
	Token string
	Kind  string
	Topic string
}

// Sender delivers a message to one target. It returns an error wrapping
// ErrBadToken when the token should be dropped. Errors never contain the
// token.
type Sender interface {
	Send(ctx context.Context, t Target, m Message) error
}

// Service holds the transports, the topic allowlist and the per-device
// budget. Build one with NewFromEnv (or New in tests) and pass it to Register
// and to the route.
type Service struct {
	// APNs and FCM are nil when their transport is off.
	APNs Sender
	FCM  Sender

	topics  []string
	limiter *ratelimit.Limiter
	now     func() time.Time
	status  string
	wg      sync.WaitGroup
}

// New returns a service with the given transports (nil for off) and APNs
// topic allowlist (see TopicAllowed).
func New(apns, fcm Sender, topics []string) *Service {
	s := &Service{
		APNs:    apns,
		FCM:     fcm,
		topics:  topics,
		limiter: limits.NewDevicePush.New(),
		now:     time.Now,
	}
	s.status = fmt.Sprintf("push: APNs %s, FCM %s", onOff(apns != nil), onOff(fcm != nil))
	return s
}

func onOff(on bool) string {
	if on {
		return "on"
	}
	return "off"
}

// NewFromEnv builds the service from the VECTRA_APNS_* and
// VECTRA_FCM_SERVICE_ACCOUNT variables (see LoadConfig). A transport whose
// settings are missing or unusable is off; Register logs which ones are on
// when the server starts.
func NewFromEnv(getenv func(string) string) *Service {
	cfg, notes := LoadConfig(getenv)
	var apns, fcm Sender
	if len(cfg.APNsKey) > 0 {
		c, err := NewAPNsClient(cfg.APNsKey, cfg.APNsKeyID, cfg.APNsTeamID)
		if err != nil {
			notes = append(notes, "APNs: "+err.Error())
		} else {
			apns = c
		}
	}
	if len(cfg.FCMServiceAccount) > 0 {
		c, err := NewFCMClient(cfg.FCMServiceAccount)
		if err != nil {
			notes = append(notes, "FCM: "+err.Error())
		} else {
			fcm = c
		}
	}
	s := New(apns, fcm, cfg.Topics)
	if len(notes) > 0 {
		s.status += " (" + strings.Join(notes, "; ") + ")"
	}
	return s
}

// Status is the one-line summary Register logs at startup.
func (s *Service) Status() string { return s.status }

// Wait blocks until every background send started so far has finished.
func (s *Service) Wait() { s.wg.Wait() }

// TopicAllowed reports whether an APNs topic (bundle id) is on the allowlist.
// An entry ending in "*" matches by prefix, any other entry exactly.
func (s *Service) TopicAllowed(topic string) bool {
	for _, t := range s.topics {
		if p, ok := strings.CutSuffix(t, "*"); ok {
			if strings.HasPrefix(topic, p) {
				return true
			}
		} else if topic == t {
			return true
		}
	}
	return false
}

func (s *Service) sender(kind string) Sender {
	switch kind {
	case KindAPNs, KindAPNsSandbox:
		return s.APNs
	case KindFCM:
		return s.FCM
	}
	return nil
}

// Register binds the devices hooks: the new-device trigger on create and
// update, the one-row-per-token rule, and dropping the tokens when the
// account's sessions end. Call it once during boot.
func Register(app core.App, s *Service) {
	app.OnServe().BindFunc(func(e *core.ServeEvent) error {
		log.Print(s.Status())
		return e.Next()
	})

	// A token belongs to one row: setting it here clears it on any other row,
	// whoever owns it (a reinstall or an account switch reuses the token).
	// The partial unique index of migration 1700000018 refuses a duplicate
	// that skipped this.
	releaseToken := func(e *core.RecordEvent) error {
		token := e.Record.GetString("push_token")
		if token != "" && token != e.Record.Original().GetString("push_token") {
			if err := clearTokenElsewhere(e.App, token, e.Record.Id); err != nil {
				return err
			}
		}
		return e.Next()
	}
	app.OnRecordCreate(DevicesCollection).BindFunc(releaseToken)
	app.OnRecordUpdate(DevicesCollection).BindFunc(releaseToken)

	// Every session just ended (a password or email change, a device signed
	// out): none of the devices hears about the account until it signs in
	// again. One that still is sends its token on its next check-in.
	app.OnRecordAfterUpdateSuccess("users").BindFunc(func(e *core.RecordEvent) error {
		if original := e.Record.Original(); !original.IsNew() && e.Record.TokenKey() != original.TokenKey() {
			if err := clearUserTokens(e.App, e.Record.Id); err != nil {
				e.App.Logger().Error("push: could not clear tokens after the sessions ended", "user", e.Record.Id, "error", err)
			}
		}
		return e.Next()
	})

	// After the save is committed: a new row that needs its links, or an
	// existing one whose needs_link just turned on.
	app.OnRecordAfterCreateSuccess(DevicesCollection).BindFunc(func(e *core.RecordEvent) error {
		if e.Record.GetBool("needs_link") {
			s.NotifyNewDevice(e.App, e.Record)
		}
		return e.Next()
	})
	app.OnRecordAfterUpdateSuccess(DevicesCollection).BindFunc(func(e *core.RecordEvent) error {
		if e.Record.GetBool("needs_link") && !e.Record.Original().GetBool("needs_link") {
			s.NotifyNewDevice(e.App, e.Record)
		}
		return e.Next()
	})
}

// clearUserTokens forgets where all of user's devices get their pushes.
func clearUserTokens(app core.App, user string) error {
	rows, err := app.FindRecordsByFilter(DevicesCollection, "user = {:user} && push_token != ''", "", 0, 0, dbx.Params{"user": user})
	if err != nil {
		return err
	}
	for _, rec := range rows {
		clearPush(rec)
		if err := app.Save(rec); err != nil {
			return err
		}
	}
	return nil
}

func clearTokenElsewhere(app core.App, token, id string) error {
	others, err := app.FindRecordsByFilter(DevicesCollection, "push_token = {:token} && id != {:id}", "", 0, 0,
		dbx.Params{"token": token, "id": id})
	if err != nil {
		return err
	}
	for _, rec := range others {
		clearPush(rec)
		if err := app.Save(rec); err != nil {
			return err
		}
	}
	return nil
}

func clearPush(rec *core.Record) {
	rec.Set("push_token", "")
	rec.Set("push_kind", "")
	rec.Set("push_topic", "")
}

// NewDeviceMessage is the notification about device (its record id and name).
func NewDeviceMessage(id, name string) Message {
	return Message{
		Title: "New sign-in on your account",
		Body:  "A " + name + " signed in. Link it to bring over your timetable and Moodle.",
		Data: map[string]string{
			"type":      "new_device",
			"device_id": id,
			"url":       "/link-device?d=" + id,
		},
		Category:   "NEW_DEVICE",
		ThreadID:   "new-device",
		CollapseID: "new-device-" + id,
	}
}

// NotifyNewDevice tells the owner's other devices that device needs its
// links, in the background. At most one push goes out per device row per
// limits.NewDevicePush window, so toggling needs_link cannot spam.
func (s *Service) NotifyNewDevice(app core.App, device *core.Record) {
	if s.APNs == nil && s.FCM == nil {
		return
	}
	id, user, name := device.Id, device.GetString("user"), device.GetString("name")
	s.wg.Add(1)
	go func() {
		defer s.wg.Done()
		s.notifyNewDevice(app, id, user, name)
	}()
}

func (s *Service) notifyNewDevice(app core.App, id, user, name string) {
	rows, err := app.FindRecordsByFilter(DevicesCollection, "user = {:user} && id != {:id} && push_token != ''", "", 0, 0,
		dbx.Params{"user": user, "id": id})
	if err != nil {
		app.Logger().Error("push: could not list the user's devices", "device", id, "error", err)
		return
	}
	var targets []*core.Record
	for _, r := range rows {
		if s.sender(r.GetString("push_kind")) != nil {
			targets = append(targets, r)
		}
	}
	// The budget is spent only when something can be sent, so a new device
	// that signs in before the others registered still gets its push later.
	if len(targets) == 0 || !s.limiter.Allow(id, s.now()) {
		return
	}
	msg := NewDeviceMessage(id, name)
	for _, r := range targets {
		s.deliver(app, r, msg)
	}
}

func (s *Service) deliver(app core.App, row *core.Record, msg Message) {
	t := Target{Token: row.GetString("push_token"), Kind: row.GetString("push_kind"), Topic: row.GetString("push_topic")}
	ctx, cancel := context.WithTimeout(context.Background(), sendTimeout)
	defer cancel()
	err := s.sender(t.Kind).Send(ctx, t, msg)
	if err == nil {
		return
	}
	app.Logger().Warn("push: send failed", "to", row.Id, "kind", t.Kind, "error", err)
	if !errors.Is(err, ErrBadToken) {
		return
	}
	// Reload so a token the app replaced in the meantime is kept.
	fresh, err := app.FindRecordById(DevicesCollection, row.Id)
	if err != nil || fresh.GetString("push_token") != t.Token {
		return
	}
	clearPush(fresh)
	if err := app.Save(fresh); err != nil {
		app.Logger().Error("push: could not clear a dead token", "device", row.Id, "error", err)
	}
}
