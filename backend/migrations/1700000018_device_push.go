package migrations

import (
	"ganigeorgiev.com/pocketbase/pocketbase/core"
	m "ganigeorgiev.com/pocketbase/pocketbase/migrations"
)

// New-sign-in pushes (internal/push):
//
//   - needs_link is set by a new device on its own row while it has no vault
//     key yet; turning it on sends "New sign-in on your account" to the user's
//     other devices so one of them can hand the links over by QR.
//   - push_token, push_kind (fcm, apns, apns_sandbox) and push_topic (the iOS
//     bundle id APNs needs) are where that push goes. They are Hidden: the
//     records API never returns them and drops them from non-superuser
//     request bodies, so the app sets them through POST
//     /api/vectra/devices/{id}/push instead.
//
// A token lives on one row at most (internal/push clears it elsewhere first;
// the partial unique index backs that up), because a reinstall or an account
// switch on the same phone reuses it.
func init() {
	m.Register(func(app core.App) error {
		devices, err := app.FindCollectionByNameOrId("devices")
		if err != nil {
			return err
		}
		for _, f := range []core.Field{
			&core.BoolField{Name: "needs_link"},
			&core.TextField{Name: "push_token", Max: 4096, Hidden: true},
			&core.SelectField{Name: "push_kind", MaxSelect: 1, Values: []string{"fcm", "apns", "apns_sandbox"}, Hidden: true},
			&core.TextField{Name: "push_topic", Max: 200, Hidden: true},
		} {
			if devices.Fields.GetByName(f.GetName()) == nil {
				devices.Fields.Add(f)
			}
		}
		devices.AddIndex("idx_devices_push_token", true, "push_token", "push_token != ''")
		return app.Save(devices)
	}, func(app core.App) error {
		devices, err := app.FindCollectionByNameOrId("devices")
		if err != nil {
			return err
		}
		devices.RemoveIndex("idx_devices_push_token")
		for _, name := range []string{"needs_link", "push_token", "push_kind", "push_topic"} {
			devices.Fields.RemoveByName(name)
		}
		return app.Save(devices)
	})
}
