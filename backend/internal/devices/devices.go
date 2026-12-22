// Package devices is the server side of the "Linked devices" list (migration
// 1700000017) beyond plain records: signing another device out for real, and
// making room when the list is full.
package devices

import (
	"time"

	"ganigeorgiev.com/pocketbase/dbx"
	"ganigeorgiev.com/pocketbase/pocketbase/apis"
	"ganigeorgiev.com/pocketbase/pocketbase/core"
	"ganigeorgiev.com/pocketbase/pocketbase/tools/hook"
	"ganigeorgiev.com/pocketbase/pocketbase/tools/types"

	"vectra/pb/internal/passkeys"
	"vectra/pb/internal/schema"
)

const (
	collection = "devices"

	// staleAfter is how long a device must not have been seen before a new one
	// may take its place on a full list. A device in use checks in hourly.
	staleAfter = 90 * 24 * time.Hour
)

// SignOutHandler is POST /api/vectra/devices/{id}/sign-out: it takes one of the
// caller's devices off the list and ends its session now, not the next time it
// opens. Session tokens are not tied to a device, so every session of the
// account ends and the answer is a new one for the caller (the same shape as
// auth-refresh). Another user's row or a missing one is a 404.
func SignOutHandler(e *core.RequestEvent) error {
	if e.Auth == nil {
		return e.UnauthorizedError("Authentication required", nil)
	}
	row, err := e.App.FindRecordById(collection, e.Request.PathValue("id"))
	if err != nil || row.GetString("user") != e.Auth.Id {
		return e.NotFoundError("Device not found", nil)
	}
	var user *core.Record
	err = e.App.RunInTransaction(func(tx core.App) error {
		if err := tx.Delete(row); err != nil {
			return err
		}
		fresh, err := tx.FindRecordById("users", e.Auth.Id)
		if err != nil {
			return err
		}
		user = fresh
		return passkeys.EndSessions(tx, fresh)
	})
	if err != nil {
		return e.InternalServerError("Could not sign the device out", err)
	}
	return apis.RecordAuthResponse(e, user, "", nil)
}

// RegisterStaleRemoval lets a new device onto a full list by dropping the one
// seen longest ago, when that was over staleAfter ago. Without it an account
// that went through many reinstalls could never add a device again. When every
// device is in use the row quota (schema.RowQuotas) refuses the new one.
func RegisterStaleRemoval(app core.App) {
	app.OnRecordCreateRequest(collection).Bind(&hook.Handler[*core.RecordRequestEvent]{
		Id:       "devices_stale_removal",
		Priority: -10, // before the row quota is counted
		Func: func(e *core.RecordRequestEvent) error {
			if err := makeRoom(e.App, e.Record.GetString("user"), time.Now()); err != nil {
				return e.InternalServerError("Could not check the device list", err)
			}
			return e.Next()
		},
	})
}

func makeRoom(app core.App, user string, now time.Time) error {
	if user == "" {
		return nil
	}
	rows, err := app.FindRecordsByFilter(collection, "user = {:user}", "", 0, 0, dbx.Params{"user": user})
	if err != nil || len(rows) < schema.RowQuotas[collection] {
		return err
	}
	oldest := rows[0]
	for _, r := range rows[1:] {
		if seen(r).Before(seen(oldest)) {
			oldest = r
		}
	}
	if now.Sub(seen(oldest).Time()) < staleAfter {
		return nil
	}
	return app.Delete(oldest)
}

func seen(r *core.Record) types.DateTime {
	if at := r.GetDateTime("last_seen"); !at.IsZero() {
		return at
	}
	return r.GetDateTime("created_at")
}
