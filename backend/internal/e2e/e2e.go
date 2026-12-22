// Package e2e is the server side of the end-to-end encrypted links. The apps
// seal the Neptun calendar URL and the Moodle token with a per-account vault
// key the server never sees, and hand that key to a new device through a
// short-lived device_pairings record (migration 1700000017). The server only
// stores opaque values, so all it does here is:
//
//   - refuse a non-empty users.neptun_link_e2e / moodle_link_e2e without the
//     "e2e1:" prefix (plaintext must never be stored) and a vault_key_id that
//     is not lowercase hex;
//   - refuse a second vault_key_id while the account has one, unless the
//     request starts over by clearing both links;
//   - keep the pairing relay honest: a new record carries no sealed key yet,
//     user and new_pub never change, expires_at is server-set, at most
//     MaxLivePairings unexpired records per user, and a cron job deletes
//     expired records.
package e2e

import (
	"regexp"
	"strings"
	"sync"
	"time"

	"ganigeorgiev.com/pocketbase/dbx"
	validation "ganigeorgiev.com/pocketbase/ozzo-validation/v4"
	"ganigeorgiev.com/pocketbase/pocketbase/core"
	"ganigeorgiev.com/pocketbase/pocketbase/tools/types"
)

const (
	// LinkPrefix starts every sealed link value.
	LinkPrefix = "e2e1:"

	// PairingsCollection is the relay collection of the QR pairing handshake.
	PairingsCollection = "device_pairings"
	// PairingTTL is how long a pairing record stays visible after creation.
	PairingTTL = 2 * time.Minute
	// MaxLivePairings is how many unexpired pairing records one user may hold.
	MaxLivePairings = 3

	pairingCleanupJobID    = "device_pairings_cleanup"
	pairingCleanupSchedule = "* * * * *" // every minute
)

// linkFields are the users fields that hold sealed links.
var linkFields = []string{"neptun_link_e2e", "moodle_link_e2e"}

var lowerHex = regexp.MustCompile(`^[0-9a-f]+$`)

// RegisterUserLinkGuard validates the sealed users fields on every save, the
// records API and server-side writes alike. Only changed values are checked,
// so an unrelated save (a password reset, the email change route) can never
// fail on them. An empty string clears a field.
func RegisterUserLinkGuard(app core.App) {
	app.OnRecordValidate("users").BindFunc(func(e *core.RecordEvent) error {
		if errs := validateUserLinks(e.Record); len(errs) > 0 {
			return errs
		}
		return e.Next()
	})
}

// RegisterVaultKeyGuard lets only one device make the account's vault key. Two
// devices that both found none would each write their own, and links sealed
// with the first could never be opened again. Replacing a key is starting over,
// which clears both sealed links in the same request.
func RegisterVaultKeyGuard(app core.App) {
	var mu sync.Mutex
	app.OnRecordUpdateRequest("users").BindFunc(func(e *core.RecordRequestEvent) error {
		next := e.Record.GetString("vault_key_id")
		if next == "" || next == e.Record.Original().GetString("vault_key_id") {
			return e.Next()
		}
		// One at a time, against the row as it is now rather than when the request began.
		mu.Lock()
		defer mu.Unlock()
		stored, err := e.App.FindRecordById("users", e.Record.Id)
		if err != nil {
			return e.NotFoundError("", err)
		}
		current := stored.GetString("vault_key_id")
		startsOver := e.Record.GetString("neptun_link_e2e") == "" && e.Record.GetString("moodle_link_e2e") == ""
		if startsOver {
			info, err := e.RequestInfo()
			if err != nil {
				return e.BadRequestError("Invalid request body", err)
			}
			_, neptun := info.Body["neptun_link_e2e"]
			_, moodle := info.Body["moodle_link_e2e"]
			startsOver = neptun && moodle
		}
		if current != "" && current != next && !startsOver {
			return e.BadRequestError("The account already has a vault key.", nil)
		}
		return e.Next()
	})
}

func validateUserLinks(rec *core.Record) validation.Errors {
	original := rec.Original()
	changed := func(field string) (string, bool) {
		v := rec.GetString(field)
		return v, v != "" && v != original.GetString(field)
	}
	errs := validation.Errors{}
	for _, field := range linkFields {
		if v, ok := changed(field); ok && !strings.HasPrefix(v, LinkPrefix) {
			errs[field] = validation.NewError("validation_e2e_prefix", "Must be an end-to-end sealed value.")
		}
	}
	if v, ok := changed("vault_key_id"); ok && !lowerHex.MatchString(v) {
		errs["vault_key_id"] = validation.NewError("validation_lower_hex", "Must be lowercase hex.")
	}
	return errs
}

// RegisterPairings binds the device_pairings hooks and schedules the cleanup
// of expired records. Call it once during boot.
func RegisterPairings(app core.App) {
	// Any create, server-side ones included, gets an expiry.
	app.OnRecordCreate(PairingsCollection).BindFunc(func(e *core.RecordEvent) error {
		if e.Record.GetDateTime("expires_at").IsZero() {
			e.Record.Set("expires_at", time.Now().UTC().Add(PairingTTL))
		}
		return e.Next()
	})

	// The create rule has already pinned `user` to the caller.
	app.OnRecordCreateRequest(PairingsCollection).BindFunc(func(e *core.RecordRequestEvent) error {
		if e.Record.GetString("sender_pub") != "" || e.Record.GetString("sealed") != "" {
			return e.BadRequestError("A new pairing cannot carry a sealed key.", nil)
		}
		now := time.Now().UTC()
		// Server-owned: a client-sent value is replaced.
		e.Record.Set("expires_at", now.Add(PairingTTL))

		live, err := countLivePairings(e.App, e.Record.GetString("user"), now)
		if err != nil {
			return e.InternalServerError("Could not check the pairing limit", err)
		}
		if live >= MaxLivePairings {
			return e.TooManyRequestsError("Too many pairing codes. Please wait a moment and try again.", nil)
		}
		return e.Next()
	})

	// The update rule has already hidden expired records (404).
	app.OnRecordUpdateRequest(PairingsCollection).BindFunc(func(e *core.RecordRequestEvent) error {
		original := e.Record.Original()
		for _, field := range []string{"user", "new_pub"} {
			if e.Record.GetString(field) != original.GetString(field) {
				return e.BadRequestError("The "+field+" of a pairing cannot change.", nil)
			}
		}
		e.Record.Set("expires_at", original.Get("expires_at"))
		return e.Next()
	})

	app.Cron().MustAdd(pairingCleanupJobID, pairingCleanupSchedule, func() {
		n, err := cleanupExpiredPairings(app)
		if err != nil {
			app.Logger().Error("Failed to clean up expired device pairings", "error", err)
			return
		}
		if n > 0 {
			app.Logger().Debug("Cleaned up expired device pairings", "count", n)
		}
	})
}

// dbTime formats t like PocketBase stores DateFields, so text comparisons in
// SQL order correctly (see passkeys.cleanupExpiredChallenges).
func dbTime(t time.Time) string { return t.UTC().Format(types.DefaultDateLayout) }

func countLivePairings(app core.App, user string, now time.Time) (int, error) {
	var n int
	err := app.DB().
		Select("count(*)").
		From(PairingsCollection).
		Where(dbx.HashExp{"user": user}).
		AndWhere(dbx.NewExp("expires_at > {:now}", dbx.Params{"now": dbTime(now)})).
		Row(&n)
	return n, err
}

// cleanupExpiredPairings deletes every pairing whose expires_at has passed
// (2 minutes after it was created) and returns how many it removed.
func cleanupExpiredPairings(app core.App) (int, error) {
	const batch = 500
	now := dbTime(time.Now())
	deleted := 0
	for {
		recs, err := app.FindRecordsByFilter(PairingsCollection, "expires_at <= {:now}", "", batch, 0, dbx.Params{"now": now})
		if err != nil {
			return deleted, err
		}
		for _, rec := range recs {
			if err := app.Delete(rec); err != nil {
				return deleted, err
			}
			deleted++
		}
		if len(recs) < batch {
			return deleted, nil
		}
	}
}
