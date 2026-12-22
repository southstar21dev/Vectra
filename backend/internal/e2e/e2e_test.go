package e2e

import (
	"net/http"
	"strconv"
	"strings"
	"testing"
	"time"

	"ganigeorgiev.com/pocketbase/pocketbase/core"
	"ganigeorgiev.com/pocketbase/pocketbase/tests"
	"github.com/stretchr/testify/require"

	"vectra/pb/internal/schema"
	_ "vectra/pb/migrations"
)

// e2eApp is a test app with the same hooks main registers for these
// collections.
func e2eApp(t *testing.T) *tests.TestApp {
	t.Helper()
	app, err := tests.NewTestApp()
	require.NoError(t, err)
	t.Cleanup(app.Cleanup)
	schema.RegisterTimestamps(app)
	schema.RegisterRowQuotas(app)
	RegisterUserLinkGuard(app)
	RegisterVaultKeyGuard(app)
	RegisterPairings(app)
	return app
}

func newUser(t *testing.T, app core.App, email string) (*core.Record, map[string]string) {
	t.Helper()
	users, err := app.FindCollectionByNameOrId("users")
	require.NoError(t, err)
	u := core.NewRecord(users)
	u.SetEmail(email)
	u.SetPassword("password123")
	require.NoError(t, app.Save(u))
	token, err := u.NewAuthToken()
	require.NoError(t, err)
	return u, map[string]string{"Authorization": token}
}

func newPairing(t *testing.T, app core.App, user *core.Record, expires time.Time) *core.Record {
	t.Helper()
	col, err := app.FindCollectionByNameOrId(PairingsCollection)
	require.NoError(t, err)
	rec := core.NewRecord(col)
	rec.Set("user", user.Id)
	rec.Set("new_pub", "new-pub-"+user.Id)
	if !expires.IsZero() {
		rec.Set("expires_at", expires)
	}
	require.NoError(t, app.Save(rec))
	return rec
}

func newDevice(t *testing.T, app core.App, user *core.Record, name string) *core.Record {
	t.Helper()
	col, err := app.FindCollectionByNameOrId("devices")
	require.NoError(t, err)
	rec := core.NewRecord(col)
	rec.Set("user", user.Id)
	rec.Set("name", name)
	rec.Set("platform", "ios")
	require.NoError(t, app.Save(rec))
	return rec
}

func run(t *testing.T, app *tests.TestApp, scenarios []tests.ApiScenario) {
	t.Helper()
	factory := func(testing.TB) *tests.TestApp { return app }
	for i := range scenarios {
		// ApiScenario expects an empty body when no content is listed; every
		// response but a 204 has one.
		if len(scenarios[i].ExpectedContent) == 0 {
			switch status := scenarios[i].ExpectedStatus; {
			case status >= 400:
				scenarios[i].ExpectedContent = []string{`"status":` + strconv.Itoa(status)}
			case status == http.StatusOK:
				scenarios[i].ExpectedContent = []string{`"id":`}
			}
		}
		scenarios[i].TestAppFactory = factory
		scenarios[i].DisableTestAppCleanup = true
		scenarios[i].Test(t)
	}
}

func body(s string) *strings.Reader { return strings.NewReader(s) }

// TestUserLinkFields: the owner can store and clear sealed links through the
// normal users update API, plaintext and malformed key ids are refused, and
// another user cannot touch them.
func TestUserLinkFields(t *testing.T) {
	app := e2eApp(t)
	userA, authA := newUser(t, app, "links-a@example.com")
	_, authB := newUser(t, app, "links-b@example.com")
	userURL := "/api/collections/users/records/" + userA.Id

	run(t, app, []tests.ApiScenario{
		{
			Name: "plaintext Neptun URL is refused", Method: http.MethodPatch, URL: userURL, Headers: authA,
			Body:           body(`{"neptun_link_e2e":"https://neptun.example.com/calendar.ics"}`),
			ExpectedStatus: http.StatusBadRequest, ExpectedContent: []string{`"neptun_link_e2e"`, `validation_e2e_prefix`},
		},
		{
			Name: "plaintext Moodle token is refused", Method: http.MethodPatch, URL: userURL, Headers: authA,
			Body:           body(`{"moodle_link_e2e":"0123456789abcdef"}`),
			ExpectedStatus: http.StatusBadRequest, ExpectedContent: []string{`"moodle_link_e2e"`, `validation_e2e_prefix`},
		},
		{
			Name: "uppercase vault_key_id is refused", Method: http.MethodPatch, URL: userURL, Headers: authA,
			Body:           body(`{"vault_key_id":"ABCDEF"}`),
			ExpectedStatus: http.StatusBadRequest, ExpectedContent: []string{`"vault_key_id"`},
		},
		{
			Name: "non-hex vault_key_id is refused", Method: http.MethodPatch, URL: userURL, Headers: authA,
			Body:           body(`{"vault_key_id":"not-hex"}`),
			ExpectedStatus: http.StatusBadRequest, ExpectedContent: []string{`"vault_key_id"`},
		},
		{
			Name: "a vault_key_id over 64 characters is refused", Method: http.MethodPatch, URL: userURL, Headers: authA,
			Body:           body(`{"vault_key_id":"` + strings.Repeat("a", 65) + `"}`),
			ExpectedStatus: http.StatusBadRequest, ExpectedContent: []string{`"vault_key_id"`},
		},
		{
			Name: "a Neptun link over 4096 characters is refused", Method: http.MethodPatch, URL: userURL, Headers: authA,
			Body:           body(`{"neptun_link_e2e":"e2e1:` + strings.Repeat("a", 4092) + `"}`),
			ExpectedStatus: http.StatusBadRequest, ExpectedContent: []string{`"neptun_link_e2e"`},
		},
		{
			Name: "owner stores sealed links", Method: http.MethodPatch, URL: userURL, Headers: authA,
			Body:            body(`{"neptun_link_e2e":"e2e1:bmVwdHVu","moodle_link_e2e":"e2e1:` + strings.Repeat("m", 8187) + `","vault_key_id":"0a1b2c"}`),
			ExpectedStatus:  http.StatusOK,
			ExpectedContent: []string{`"neptun_link_e2e":"e2e1:bmVwdHVu"`, `"vault_key_id":"0a1b2c"`},
		},
		{
			Name: "owner reads them back", Method: http.MethodGet, URL: userURL, Headers: authA,
			ExpectedStatus: http.StatusOK, ExpectedContent: []string{`"neptun_link_e2e":"e2e1:bmVwdHVu"`},
		},
		{
			Name: "another user cannot write them", Method: http.MethodPatch, URL: userURL, Headers: authB,
			Body:           body(`{"neptun_link_e2e":"e2e1:forged"}`),
			ExpectedStatus: http.StatusNotFound,
		},
		{
			Name: "an empty string clears a link", Method: http.MethodPatch, URL: userURL, Headers: authA,
			Body:           body(`{"neptun_link_e2e":"","vault_key_id":""}`),
			ExpectedStatus: http.StatusOK, ExpectedContent: []string{`"neptun_link_e2e":""`, `"vault_key_id":""`},
		},
	})

	stored, err := app.FindRecordById("users", userA.Id)
	require.NoError(t, err)
	require.Empty(t, stored.GetString("neptun_link_e2e"))
	require.True(t, strings.HasPrefix(stored.GetString("moodle_link_e2e"), LinkPrefix))

	// Server-side saves go through the same guard.
	stored.Set("neptun_link_e2e", "https://plain.example.com")
	require.Error(t, app.Save(stored))
}

// TestUserLinkGuardIgnoresUnchangedValues: a stored value that predates the
// guard does not block unrelated saves of the user.
func TestUserLinkGuardIgnoresUnchangedValues(t *testing.T) {
	app := e2eApp(t)
	user, _ := newUser(t, app, "legacy-link@example.com")
	_, err := app.DB().NewQuery("UPDATE users SET vault_key_id = 'LEGACY' WHERE id = {:id}").
		Bind(map[string]any{"id": user.Id}).Execute()
	require.NoError(t, err)

	reloaded, err := app.FindRecordById("users", user.Id)
	require.NoError(t, err)
	reloaded.Set("full_name", "Changed")
	require.NoError(t, app.Save(reloaded))
}

// TestPairingAccess drives the records API: owner-only access, the create and
// update constraints, expiry as a 404, and the per-user cap.
func TestPairingAccess(t *testing.T) {
	app := e2eApp(t)
	userA, authA := newUser(t, app, "pair-a@example.com")
	userB, authB := newUser(t, app, "pair-b@example.com")

	live := newPairing(t, app, userA, time.Time{})
	expired := newPairing(t, app, userA, time.Now().Add(-time.Minute))
	require.WithinDuration(t, time.Now().Add(PairingTTL), live.GetDateTime("expires_at").Time(), 5*time.Second)

	const list = "/api/collections/device_pairings/records"
	liveURL := list + "/" + live.Id
	expiredURL := list + "/" + expired.Id

	run(t, app, []tests.ApiScenario{
		{
			Name: "B lists none of A's pairings", Method: http.MethodGet, URL: list, Headers: authB,
			ExpectedStatus: http.StatusOK, ExpectedContent: []string{`"totalItems":0`}, NotExpectedContent: []string{live.Id},
		},
		{Name: "B cannot view A's pairing", Method: http.MethodGet, URL: liveURL, Headers: authB, ExpectedStatus: http.StatusNotFound},
		{
			Name: "B cannot fill in A's pairing", Method: http.MethodPatch, URL: liveURL, Headers: authB,
			Body: body(`{"sender_pub":"evil","sealed":"evil"}`), ExpectedStatus: http.StatusNotFound,
		},
		{Name: "B cannot delete A's pairing", Method: http.MethodDelete, URL: liveURL, Headers: authB, ExpectedStatus: http.StatusNotFound},
		{
			Name: "B cannot create a pairing for A", Method: http.MethodPost, URL: list, Headers: authB,
			Body: body(`{"user":"` + userA.Id + `","new_pub":"p"}`), ExpectedStatus: http.StatusBadRequest,
		},
		{
			Name: "signed out cannot create", Method: http.MethodPost, URL: list,
			Body: body(`{"user":"` + userA.Id + `","new_pub":"p"}`), ExpectedStatus: http.StatusBadRequest,
		},
		{
			Name: "a new pairing cannot carry a sealed key", Method: http.MethodPost, URL: list, Headers: authA,
			Body: body(`{"user":"` + userA.Id + `","new_pub":"p","sealed":"s"}`), ExpectedStatus: http.StatusBadRequest,
		},
		{
			Name: "a new pairing cannot carry a sender key", Method: http.MethodPost, URL: list, Headers: authA,
			Body: body(`{"user":"` + userA.Id + `","new_pub":"p","sender_pub":"s"}`), ExpectedStatus: http.StatusBadRequest,
		},
		{
			Name: "new_pub is required", Method: http.MethodPost, URL: list, Headers: authA,
			Body: body(`{"user":"` + userA.Id + `","device_name":"iPad"}`), ExpectedStatus: http.StatusBadRequest,
		},
		{
			Name: "A creates a pairing; a client expiry is ignored", Method: http.MethodPost, URL: list, Headers: authA,
			Body:               body(`{"user":"` + userA.Id + `","new_pub":"cHVi","device_name":"iPad","expires_at":"2099-01-01 00:00:00.000Z"}`),
			ExpectedStatus:     http.StatusOK,
			ExpectedContent:    []string{`"new_pub":"cHVi"`, `"device_name":"iPad"`, `"sealed":""`},
			NotExpectedContent: []string{"2099"},
		},
		{Name: "A views own live pairing", Method: http.MethodGet, URL: liveURL, Headers: authA, ExpectedStatus: http.StatusOK},
		{
			Name: "A lists only live pairings", Method: http.MethodGet, URL: list, Headers: authA,
			ExpectedStatus: http.StatusOK, ExpectedContent: []string{`"totalItems":2`, live.Id}, NotExpectedContent: []string{expired.Id},
		},
		{Name: "an expired pairing reads as missing", Method: http.MethodGet, URL: expiredURL, Headers: authA, ExpectedStatus: http.StatusNotFound},
		{
			Name: "an expired pairing cannot be filled in", Method: http.MethodPatch, URL: expiredURL, Headers: authA,
			Body: body(`{"sender_pub":"s","sealed":"s"}`), ExpectedStatus: http.StatusNotFound,
		},
		{
			Name: "new_pub cannot change", Method: http.MethodPatch, URL: liveURL, Headers: authA,
			Body: body(`{"new_pub":"swapped"}`), ExpectedStatus: http.StatusBadRequest,
		},
		{
			Name: "user cannot change", Method: http.MethodPatch, URL: liveURL, Headers: authA,
			Body: body(`{"user":"` + userB.Id + `"}`), ExpectedStatus: http.StatusNotFound,
		},
		{
			Name: "the old device fills in the sealed key", Method: http.MethodPatch, URL: liveURL, Headers: authA,
			Body:           body(`{"sender_pub":"c2VuZGVy","sealed":"c2VhbGVk","expires_at":"2099-01-01 00:00:00.000Z"}`),
			ExpectedStatus: http.StatusOK, ExpectedContent: []string{`"sealed":"c2VhbGVk"`, `"sender_pub":"c2VuZGVy"`},
			NotExpectedContent: []string{"2099"},
		},
		{
			Name: "a third live pairing is allowed", Method: http.MethodPost, URL: list, Headers: authA,
			Body: body(`{"user":"` + userA.Id + `","new_pub":"third"}`), ExpectedStatus: http.StatusOK,
		},
		{
			Name: "a fourth live pairing is refused", Method: http.MethodPost, URL: list, Headers: authA,
			Body: body(`{"user":"` + userA.Id + `","new_pub":"fourth"}`), ExpectedStatus: http.StatusTooManyRequests,
		},
		{
			Name: "the cap is per user", Method: http.MethodPost, URL: list, Headers: authB,
			Body: body(`{"user":"` + userB.Id + `","new_pub":"b"}`), ExpectedStatus: http.StatusOK,
		},
		{Name: "A may delete an expired pairing", Method: http.MethodDelete, URL: expiredURL, Headers: authA, ExpectedStatus: http.StatusNoContent},
	})

	stored, err := app.FindRecordById(PairingsCollection, live.Id)
	require.NoError(t, err)
	require.Equal(t, "new-pub-"+userA.Id, stored.GetString("new_pub"))
	require.Equal(t, userA.Id, stored.GetString("user"))
	require.Equal(t, live.GetString("expires_at"), stored.GetString("expires_at"))
}

// TestPairingRealtimeAccess: realtime delivers a record event to a
// subscriber only when app.CanAccessRecord passes the view rule, so the owner
// sees `sealed` arrive while the record is live, and nobody sees it after.
func TestPairingRealtimeAccess(t *testing.T) {
	app := e2eApp(t)
	userA, _ := newUser(t, app, "rt-a@example.com")
	userB, _ := newUser(t, app, "rt-b@example.com")
	live := newPairing(t, app, userA, time.Time{})
	expired := newPairing(t, app, userA, time.Now().Add(-time.Second))

	col, err := app.FindCollectionByNameOrId(PairingsCollection)
	require.NoError(t, err)
	can := func(auth, rec *core.Record, rule *string) bool {
		ok, err := app.CanAccessRecord(rec, &core.RequestInfo{Auth: auth}, rule)
		require.NoError(t, err)
		return ok
	}
	for _, rule := range []*string{col.ViewRule, col.ListRule} {
		require.True(t, can(userA, live, rule), "owner of a live pairing")
		require.False(t, can(userB, live, rule), "another user")
		require.False(t, can(nil, live, rule), "signed out")
		require.False(t, can(userA, expired, rule), "owner of an expired pairing")
	}
}

func TestCleanupExpiredPairings(t *testing.T) {
	app := e2eApp(t)
	user, _ := newUser(t, app, "cleanup@example.com")
	live := newPairing(t, app, user, time.Time{})
	old1 := newPairing(t, app, user, time.Now().Add(-time.Second))
	old2 := newPairing(t, app, user, time.Now().Add(-time.Hour))

	n, err := cleanupExpiredPairings(app)
	require.NoError(t, err)
	require.Equal(t, 2, n)
	for _, id := range []string{old1.Id, old2.Id} {
		_, err := app.FindRecordById(PairingsCollection, id)
		require.Error(t, err, "expired pairing %s must be deleted", id)
	}
	_, err = app.FindRecordById(PairingsCollection, live.Id)
	require.NoError(t, err, "a live pairing survives")
}

func TestRegisterPairingsSchedulesCleanup(t *testing.T) {
	app, err := tests.NewTestApp()
	require.NoError(t, err)
	defer app.Cleanup()

	before := app.Cron().Total()
	RegisterPairings(app)
	require.Equal(t, before+1, app.Cron().Total())
	var ids []string
	for _, j := range app.Cron().Jobs() {
		ids = append(ids, j.Id())
	}
	require.Contains(t, ids, pairingCleanupJobID)
}

// TestDeviceAccess: owner-only devices, removal by delete, and the cap of 20.
func TestDeviceAccess(t *testing.T) {
	app := e2eApp(t)
	userA, authA := newUser(t, app, "dev-a@example.com")
	userB, authB := newUser(t, app, "dev-b@example.com")
	phone := newDevice(t, app, userA, "Phone")

	const list = "/api/collections/devices/records"
	phoneURL := list + "/" + phone.Id

	run(t, app, []tests.ApiScenario{
		{
			Name: "A adds a device", Method: http.MethodPost, URL: list, Headers: authA,
			Body:           body(`{"user":"` + userA.Id + `","name":"Pixel","platform":"android","last_seen":"2026-12-03 10:00:00.000Z"}`),
			ExpectedStatus: http.StatusOK, ExpectedContent: []string{`"name":"Pixel"`, `"platform":"android"`},
		},
		{
			Name: "an unknown platform is refused", Method: http.MethodPost, URL: list, Headers: authA,
			Body: body(`{"user":"` + userA.Id + `","name":"PC","platform":"windows"}`), ExpectedStatus: http.StatusBadRequest,
		},
		{
			Name: "a name is required", Method: http.MethodPost, URL: list, Headers: authA,
			Body: body(`{"user":"` + userA.Id + `","platform":"mac"}`), ExpectedStatus: http.StatusBadRequest,
		},
		{
			Name: "a name over 80 characters is refused", Method: http.MethodPost, URL: list, Headers: authA,
			Body: body(`{"user":"` + userA.Id + `","name":"` + strings.Repeat("n", 81) + `"}`), ExpectedStatus: http.StatusBadRequest,
		},
		{
			Name: "B cannot add a device for A", Method: http.MethodPost, URL: list, Headers: authB,
			Body: body(`{"user":"` + userA.Id + `","name":"Evil"}`), ExpectedStatus: http.StatusBadRequest,
		},
		{
			Name: "B lists none of A's devices", Method: http.MethodGet, URL: list, Headers: authB,
			ExpectedStatus: http.StatusOK, ExpectedContent: []string{`"totalItems":0`}, NotExpectedContent: []string{phone.Id},
		},
		{Name: "B cannot view A's device", Method: http.MethodGet, URL: phoneURL, Headers: authB, ExpectedStatus: http.StatusNotFound},
		{
			Name: "B cannot rename A's device", Method: http.MethodPatch, URL: phoneURL, Headers: authB,
			Body: body(`{"name":"x"}`), ExpectedStatus: http.StatusNotFound,
		},
		{Name: "B cannot remove A's device", Method: http.MethodDelete, URL: phoneURL, Headers: authB, ExpectedStatus: http.StatusNotFound},
		{
			Name: "A cannot hand a device to B", Method: http.MethodPatch, URL: phoneURL, Headers: authA,
			Body: body(`{"user":"` + userB.Id + `"}`), ExpectedStatus: http.StatusNotFound,
		},
		{
			Name: "A updates last_seen", Method: http.MethodPatch, URL: phoneURL, Headers: authA,
			Body:           body(`{"last_seen":"2026-12-03 12:00:00.000Z"}`),
			ExpectedStatus: http.StatusOK, ExpectedContent: []string{`"last_seen":"2026-12-03 12:00:00.000Z"`},
		},
		{
			Name: "A lists own devices", Method: http.MethodGet, URL: list, Headers: authA,
			ExpectedStatus: http.StatusOK, ExpectedContent: []string{`"totalItems":2`, phone.Id},
		},
		{Name: "A removes a device", Method: http.MethodDelete, URL: phoneURL, Headers: authA, ExpectedStatus: http.StatusNoContent},
	})

	// Fill A up to the cap; the next create is refused, B is unaffected.
	var have int
	require.NoError(t, app.DB().NewQuery("SELECT count(*) FROM devices WHERE user = {:u}").
		Bind(map[string]any{"u": userA.Id}).Row(&have))
	for i := have; i < schema.RowQuotas["devices"]; i++ {
		newDevice(t, app, userA, "Device")
	}
	run(t, app, []tests.ApiScenario{
		{
			Name: "the 21st device is refused", Method: http.MethodPost, URL: list, Headers: authA,
			Body:           body(`{"user":"` + userA.Id + `","name":"One too many"}`),
			ExpectedStatus: http.StatusBadRequest, ExpectedContent: []string{"Storage limit reached"},
		},
		{
			Name: "the cap is per user", Method: http.MethodPost, URL: list, Headers: authB,
			Body: body(`{"user":"` + userB.Id + `","name":"B's phone","platform":"ios"}`), ExpectedStatus: http.StatusOK,
		},
	})
	require.Equal(t, 20, schema.RowQuotas["devices"])
}

// TestAccountDeletionRemovesDevicesAndPairings: both collections cascade on
// user delete, which is what account deletion relies on.
func TestAccountDeletionRemovesDevicesAndPairings(t *testing.T) {
	app := e2eApp(t)
	user, _ := newUser(t, app, "gone@example.com")
	other, _ := newUser(t, app, "stays@example.com")
	device := newDevice(t, app, user, "Phone")
	pairing := newPairing(t, app, user, time.Time{})
	keep := newDevice(t, app, other, "Phone")

	require.NoError(t, app.Delete(user))
	_, err := app.FindRecordById("devices", device.Id)
	require.Error(t, err)
	_, err = app.FindRecordById(PairingsCollection, pairing.Id)
	require.Error(t, err)
	_, err = app.FindRecordById("devices", keep.Id)
	require.NoError(t, err)
}

// TestOneVaultKeyPerAccount: the second device to make a key is refused, and
// only starting over (both links cleared with it) replaces one.
func TestOneVaultKeyPerAccount(t *testing.T) {
	app := e2eApp(t)
	user, auth := newUser(t, app, "keys@example.com")
	url := "/api/collections/users/records/" + user.Id
	run(t, app, []tests.ApiScenario{
		{
			Name: "the first key is taken", Method: http.MethodPatch, URL: url, Headers: auth,
			Body: body(`{"vault_key_id":"aa"}`), ExpectedStatus: http.StatusOK, ExpectedContent: []string{`"vault_key_id":"aa"`},
		},
		{
			Name: "a second one is not", Method: http.MethodPatch, URL: url, Headers: auth,
			Body: body(`{"vault_key_id":"bb"}`), ExpectedStatus: http.StatusBadRequest, ExpectedContent: []string{"already has a vault key"},
		},
		{
			Name: "sending the same one again is fine", Method: http.MethodPatch, URL: url, Headers: auth,
			Body: body(`{"vault_key_id":"aa"}`), ExpectedStatus: http.StatusOK,
		},
		{
			Name: "starting over replaces it", Method: http.MethodPatch, URL: url, Headers: auth,
			Body:           body(`{"vault_key_id":"cc","neptun_link_e2e":"","moodle_link_e2e":""}`),
			ExpectedStatus: http.StatusOK, ExpectedContent: []string{`"vault_key_id":"cc"`},
		},
	})
}
