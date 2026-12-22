package migrations

import (
	"ganigeorgiev.com/pocketbase/pocketbase/core"
	m "ganigeorgiev.com/pocketbase/pocketbase/migrations"
	"ganigeorgiev.com/pocketbase/pocketbase/tools/types"

	"vectra/pb/internal/schema"
)

// End-to-end encrypted links (internal/e2e):
//
//   - users gets the sealed Neptun calendar URL and Moodle token
//     (neptun_link_e2e, moodle_link_e2e) and vault_key_id, the fingerprint of
//     the per-account vault key that sealed them. The server never sees the
//     vault key; internal/e2e refuses any non-empty link value without the
//     "e2e1:" prefix and any vault_key_id that is not lowercase hex. The old
//     neptun_ics_url (vc3) stays only until the first device that can seal
//     reads it: that device moves it into neptun_link_e2e and clears it, so
//     older builds on the account's other devices lose their Neptun link.
//   - device_pairings relays the vault key from a signed-in device to a new
//     one: the new device creates a record with its public key, the old one
//     fills in sender_pub and sealed, and the new device sees them arrive over
//     realtime. A record lives for 2 minutes (expires_at, set by the server);
//     the rules hide it after that, so a late view or update is a 404, and a
//     cron job deletes it.
//   - devices is the "Linked devices" list. Removing a device is deleting its
//     record.
//
// Both collections cascade on user delete, so account deletion removes them
// (schema.OwnerCollections).
func init() {
	m.Register(func(app core.App) error {
		users, err := app.FindCollectionByNameOrId("users")
		if err != nil {
			return err
		}
		for _, f := range []*core.TextField{
			{Name: "neptun_link_e2e", Max: 4096},
			{Name: "moodle_link_e2e", Max: 8192},
			{Name: "vault_key_id", Max: 64},
		} {
			if users.Fields.GetByName(f.Name) == nil {
				users.Fields.Add(f)
			}
		}
		if err := app.Save(users); err != nil {
			return err
		}

		userRel := func() *core.RelationField {
			return &core.RelationField{Name: "user", Required: true, MaxSelect: 1, CollectionId: users.Id, CascadeDelete: true}
		}

		pairings := core.NewBaseCollection("device_pairings")
		pairings.Fields.Add(
			userRel(),
			&core.TextField{Name: "device_name", Max: 80},
			&core.TextField{Name: "new_pub", Required: true, Max: 200}, // base64url public key of the new device
			&core.TextField{Name: "sender_pub", Max: 200},
			&core.TextField{Name: "sealed", Max: 1000},
			&core.DateField{Name: "expires_at"}, // server-set: created + 2 minutes
			&core.DateField{Name: "created_at"},
			&core.DateField{Name: "updated_at"},
		)
		pairings.AddIndex("idx_device_pairings_user_expires", false, "user, expires_at", "")
		// Expired records fail the list, view and update rules, so they drop
		// out of lists, read as 404 and stop reaching realtime subscribers.
		// The owner may still delete one. The update rule also pins `user`
		// like schema.OwnerRules; internal/e2e refuses the change as well.
		live := "user = @request.auth.id && expires_at > @now"
		pairings.ListRule = types.Pointer(live)
		pairings.ViewRule = types.Pointer(live)
		pairings.CreateRule = types.Pointer("@request.auth.id != '' && @request.body.user = @request.auth.id")
		pairings.UpdateRule = types.Pointer(live + " && (@request.body.user:isset = false || @request.body.user = @request.auth.id)")
		pairings.DeleteRule = types.Pointer("user = @request.auth.id")
		if err := app.Save(pairings); err != nil {
			return err
		}

		devices := core.NewBaseCollection("devices")
		devices.Fields.Add(
			userRel(),
			&core.TextField{Name: "name", Required: true, Max: 80},
			&core.SelectField{Name: "platform", MaxSelect: 1, Values: []string{"android", "ios", "mac"}},
			&core.DateField{Name: "last_seen"},
			&core.DateField{Name: "created_at"},
			&core.DateField{Name: "updated_at"},
		)
		schema.OwnerRules(devices)
		return app.Save(devices)
	}, func(app core.App) error {
		for _, name := range []string{"device_pairings", "devices"} {
			if c, err := app.FindCollectionByNameOrId(name); err == nil {
				if err := app.Delete(c); err != nil {
					return err
				}
			}
		}
		users, err := app.FindCollectionByNameOrId("users")
		if err != nil {
			return err
		}
		for _, name := range []string{"neptun_link_e2e", "moodle_link_e2e", "vault_key_id"} {
			users.Fields.RemoveByName(name)
		}
		return app.Save(users)
	})
}
