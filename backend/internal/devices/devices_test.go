package devices

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"ganigeorgiev.com/pocketbase/pocketbase/apis"
	"ganigeorgiev.com/pocketbase/pocketbase/core"
	"ganigeorgiev.com/pocketbase/pocketbase/tests"
	"github.com/stretchr/testify/require"

	"vectra/pb/internal/passkeys"
	"vectra/pb/internal/schema"
	_ "vectra/pb/migrations"
)

func testApp(t *testing.T) (*tests.TestApp, http.Handler) {
	t.Helper()
	app, err := tests.NewTestApp()
	require.NoError(t, err)
	t.Cleanup(app.Cleanup)
	schema.RegisterTimestamps(app)
	schema.RegisterRowQuotas(app)
	passkeys.RegisterRevokeOnCredentialChange(app)
	RegisterStaleRemoval(app)

	router, err := apis.NewRouter(app)
	require.NoError(t, err)
	router.POST("/api/vectra/devices/{id}/sign-out", SignOutHandler).Bind(apis.RequireAuth("users"))
	mux, err := router.BuildMux()
	require.NoError(t, err)
	return app, mux
}

func newUser(t *testing.T, app core.App, email string) (*core.Record, string) {
	t.Helper()
	col, err := app.FindCollectionByNameOrId("users")
	require.NoError(t, err)
	u := core.NewRecord(col)
	u.SetEmail(email)
	u.SetPassword("password123")
	require.NoError(t, app.Save(u))
	token, err := u.NewAuthToken()
	require.NoError(t, err)
	return u, token
}

func newRow(t *testing.T, app core.App, name string, fields map[string]any) *core.Record {
	t.Helper()
	col, err := app.FindCollectionByNameOrId(name)
	require.NoError(t, err)
	rec := core.NewRecord(col)
	for k, v := range fields {
		rec.Set(k, v)
	}
	require.NoError(t, app.SaveNoValidate(rec))
	return rec
}

func call(h http.Handler, method, url, token, body string) *httptest.ResponseRecorder {
	req := httptest.NewRequest(method, url, strings.NewReader(body))
	req.Header.Set("Authorization", token)
	req.Header.Set("Content-Type", "application/json")
	res := httptest.NewRecorder()
	h.ServeHTTP(res, req)
	return res
}

func TestSignOutEndsTheOtherSessionsAndKeepsTheCallers(t *testing.T) {
	app, h := testApp(t)
	user, mine := newUser(t, app, "a@example.com")
	theirs, err := user.NewAuthToken()
	require.NoError(t, err)
	stolen := newRow(t, app, collection, map[string]any{"user": user.Id, "name": "Unknown phone"})
	passkey := newRow(t, app, "passkeys", map[string]any{"user": user.Id})
	_, stranger := newUser(t, app, "b@example.com")
	url := "/api/vectra/devices/" + stolen.Id + "/sign-out"

	require.Equal(t, http.StatusNotFound, call(h, http.MethodPost, url, stranger, "").Code)
	require.Equal(t, http.StatusUnauthorized, call(h, http.MethodPost, url, "", "").Code)

	res := call(h, http.MethodPost, url, mine, "")
	require.Equal(t, http.StatusOK, res.Code, res.Body.String())
	var out struct{ Token string }
	require.NoError(t, json.Unmarshal(res.Body.Bytes(), &out))

	refresh := "/api/collections/users/auth-refresh"
	require.Equal(t, http.StatusUnauthorized, call(h, http.MethodPost, refresh, theirs, "").Code, "the other session must be over")
	require.Equal(t, http.StatusOK, call(h, http.MethodPost, refresh, out.Token, "").Code)
	_, err = app.FindRecordById(collection, stolen.Id)
	require.Error(t, err)
	_, err = app.FindRecordById("passkeys", passkey.Id)
	require.NoError(t, err, "signing a device out is not a credential change")
}

func TestAFullListDropsOnlyALongUnseenDevice(t *testing.T) {
	app, h := testApp(t)
	user, token := newUser(t, app, "full@example.com")
	add := func(name string, ago time.Duration) *core.Record {
		return newRow(t, app, collection, map[string]any{"user": user.Id, "name": name, "last_seen": time.Now().Add(-ago)})
	}
	oldest := add("Old phone", 200*24*time.Hour)
	old := add("Old tablet", 100*24*time.Hour)
	for i := 2; i < schema.RowQuotas[collection]; i++ {
		add("In use", time.Hour)
	}
	create := func() int {
		return call(h, http.MethodPost, "/api/collections/devices/records", token, `{"user":"`+user.Id+`","name":"New"}`).Code
	}

	require.Equal(t, http.StatusOK, create())
	_, err := app.FindRecordById(collection, oldest.Id)
	require.Error(t, err)
	_, err = app.FindRecordById(collection, old.Id)
	require.NoError(t, err, "one new device takes one place")
	require.Equal(t, http.StatusOK, create())
	require.Equal(t, http.StatusBadRequest, create(), "devices in use are never dropped")
}
