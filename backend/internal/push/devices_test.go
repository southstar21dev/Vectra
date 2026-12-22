package push

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"strconv"
	"strings"
	"sync"
	"testing"
	"time"

	"ganigeorgiev.com/pocketbase/pocketbase/apis"
	"ganigeorgiev.com/pocketbase/pocketbase/core"
	"ganigeorgiev.com/pocketbase/pocketbase/tests"
	"github.com/stretchr/testify/require"

	"vectra/pb/internal/schema"
	_ "vectra/pb/migrations"
)

// fakeSender records what it was asked to send and fails for the tokens in
// fail.
type fakeSender struct {
	mu   sync.Mutex
	sent []sentMessage
	fail map[string]error
}

type sentMessage struct {
	Target
	Message
}

func (f *fakeSender) Send(_ context.Context, t Target, m Message) error {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.sent = append(f.sent, sentMessage{t, m})
	return f.fail[t.Token]
}

// take returns and forgets what was sent so far.
func (f *fakeSender) take() []sentMessage {
	f.mu.Lock()
	defer f.mu.Unlock()
	out := f.sent
	f.sent = nil
	return out
}

func tokensOf(msgs []sentMessage) []string {
	var out []string
	for _, m := range msgs {
		out = append(out, m.Token)
	}
	return out
}

// pushApp is a test app with the hooks main registers for devices.
func pushApp(t *testing.T, s *Service) *tests.TestApp {
	t.Helper()
	app, err := tests.NewTestApp()
	require.NoError(t, err)
	t.Cleanup(app.Cleanup)
	schema.RegisterTimestamps(app)
	schema.RegisterRowQuotas(app)
	Register(app, s)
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

// newDevice saves a devices row server-side, where the Hidden push fields
// can be set directly.
func newDevice(t *testing.T, app core.App, user *core.Record, name string, fields map[string]any) *core.Record {
	t.Helper()
	col, err := app.FindCollectionByNameOrId(DevicesCollection)
	require.NoError(t, err)
	rec := core.NewRecord(col)
	rec.Set("user", user.Id)
	rec.Set("name", name)
	rec.Set("platform", "android")
	for k, v := range fields {
		rec.Set(k, v)
	}
	require.NoError(t, app.Save(rec))
	return rec
}

func reload(t *testing.T, app core.App, rec *core.Record) *core.Record {
	t.Helper()
	fresh, err := app.FindRecordById(DevicesCollection, rec.Id)
	require.NoError(t, err)
	return fresh
}

func setNeedsLink(t *testing.T, app core.App, s *Service, rec *core.Record, v bool) {
	t.Helper()
	fresh := reload(t, app, rec)
	fresh.Set("needs_link", v)
	require.NoError(t, app.Save(fresh))
	s.Wait()
}

func withToken(token, kind, topic string) map[string]any {
	return map[string]any{"push_token": token, "push_kind": kind, "push_topic": topic}
}

const apnsTokenB = "fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210"

// TestNewDeviceTrigger: who gets the push and when.
func TestNewDeviceTrigger(t *testing.T) {
	apns, fcm := &fakeSender{}, &fakeSender{}
	s := New(apns, fcm, []string{DefaultTopics})
	now := time.Now()
	s.now = func() time.Time { return now }
	app := pushApp(t, s)

	userA, _ := newUser(t, app, "trigger-a@example.com")
	userB, _ := newUser(t, app, "trigger-b@example.com")
	newDevice(t, app, userA, "Pixel 9", withToken("fcm-pixel", KindFCM, ""))
	newDevice(t, app, userA, "iPhone", withToken(testAPNsToken, KindAPNs, "dev.southstar21.vectra"))
	newDevice(t, app, userA, "MacBook", nil) // no token: skipped
	newDevice(t, app, userB, "B's phone", withToken("fcm-b", KindFCM, ""))
	s.Wait()
	require.Empty(t, apns.take(), "rows without needs_link send nothing")
	require.Empty(t, fcm.take())

	// A new row with needs_link: A's other devices hear about it, not the new
	// row itself (it has a token too) and not B.
	galaxy := newDevice(t, app, userA, "Galaxy A55", map[string]any{"needs_link": true, "push_token": "fcm-galaxy", "push_kind": KindFCM})
	s.Wait()
	gotFCM, gotAPNs := fcm.take(), apns.take()
	require.Equal(t, []string{"fcm-pixel"}, tokensOf(gotFCM))
	require.Equal(t, []string{testAPNsToken}, tokensOf(gotAPNs))
	require.Equal(t, KindAPNs, gotAPNs[0].Kind)
	require.Equal(t, "dev.southstar21.vectra", gotAPNs[0].Topic)
	require.Equal(t, NewDeviceMessage(galaxy.Id, "Galaxy A55"), gotFCM[0].Message)
	require.Equal(t, "A Galaxy A55 signed in. Link it to bring over your timetable and Moodle.", gotFCM[0].Body)
	require.Equal(t, map[string]string{"type": "new_device", "device_id": galaxy.Id, "url": "/link-device?d=" + galaxy.Id}, gotFCM[0].Data)

	// An update that keeps needs_link on sends nothing; neither does turning
	// it off and on again within 10 minutes.
	renamed := reload(t, app, galaxy)
	renamed.Set("name", "Galaxy")
	require.NoError(t, app.Save(renamed))
	s.Wait()
	setNeedsLink(t, app, s, galaxy, false)
	setNeedsLink(t, app, s, galaxy, true)
	require.Empty(t, fcm.take())
	require.Empty(t, apns.take())

	// After the window, false -> true sends again.
	now = now.Add(11 * time.Minute)
	setNeedsLink(t, app, s, galaxy, false)
	require.Empty(t, fcm.take(), "turning needs_link off sends nothing")
	setNeedsLink(t, app, s, galaxy, true)
	require.Equal(t, []string{"fcm-pixel"}, tokensOf(fcm.take()))
	require.Equal(t, []string{testAPNsToken}, tokensOf(apns.take()))

	// An existing row going false -> true is a trigger of its own (its own
	// budget), and the device that asked is skipped.
	mac, err := app.FindFirstRecordByData(DevicesCollection, "name", "MacBook")
	require.NoError(t, err)
	setNeedsLink(t, app, s, mac, true)
	require.ElementsMatch(t, []string{"fcm-pixel", "fcm-galaxy"}, tokensOf(fcm.take()))
	require.Equal(t, []string{testAPNsToken}, tokensOf(apns.take()))

	// B is never told about A's devices.
	newDevice(t, app, userB, "B's tablet", map[string]any{"needs_link": true})
	s.Wait()
	require.Equal(t, []string{"fcm-b"}, tokensOf(fcm.take()))
	require.Empty(t, apns.take())
}

// TestTriggerSkipsTransportsThatAreOff: an fcm row is not sent to when FCM
// is off, and with no other target the budget is not spent.
func TestTriggerSkipsTransportsThatAreOff(t *testing.T) {
	apns := &fakeSender{}
	s := New(apns, nil, []string{DefaultTopics})
	app := pushApp(t, s)
	user, _ := newUser(t, app, "off@example.com")
	newDevice(t, app, user, "Pixel", withToken("fcm-pixel", KindFCM, ""))
	newer := newDevice(t, app, user, "New phone", map[string]any{"needs_link": true})
	s.Wait()
	require.Empty(t, apns.take())

	// The iPhone registers later; the next trigger still has its budget.
	newDevice(t, app, user, "iPhone", withToken(testAPNsToken, KindAPNsSandbox, "dev.southstar21.vectra.debug"))
	setNeedsLink(t, app, s, newer, false)
	setNeedsLink(t, app, s, newer, true)
	got := apns.take()
	require.Equal(t, []string{testAPNsToken}, tokensOf(got))
	require.Equal(t, KindAPNsSandbox, got[0].Kind)
}

// TestDeadTokensCleared runs the real clients against fake APNs and FCM
// servers: a 410 and an UNREGISTERED clear exactly those rows.
func TestDeadTokensCleared(t *testing.T) {
	apnsSrv := newRecorder(t, func(w http.ResponseWriter, r *http.Request) {
		if strings.HasSuffix(r.URL.Path, testAPNsToken) {
			w.WriteHeader(http.StatusGone)
			_, _ = w.Write([]byte(`{"reason":"Unregistered"}`))
			return
		}
		w.WriteHeader(http.StatusOK)
	})
	exchanges := 0
	tokens := tokenServer(t, &testRSAKey(t).PublicKey, &exchanges)
	fcmSrv := newRecorder(t, func(w http.ResponseWriter, r *http.Request) {
		var body struct {
			Message struct {
				Token string `json:"token"`
			} `json:"message"`
		}
		_ = json.NewDecoder(r.Body).Decode(&body)
		if body.Message.Token == "fcm-dead" {
			w.WriteHeader(http.StatusNotFound)
			_, _ = w.Write([]byte(`{"error":{"code":404,"status":"NOT_FOUND","details":[{"errorCode":"UNREGISTERED"}]}}`))
			return
		}
		_, _ = w.Write([]byte(`{}`))
	})
	apnsClient, _ := testAPNsClient(t, apnsSrv.URL, apnsSrv.URL)
	fcmClient := testFCMClient(t, tokens.URL, fcmSrv.URL)
	s := New(apnsClient, fcmClient, []string{DefaultTopics})
	app := pushApp(t, s)

	user, _ := newUser(t, app, "dead@example.com")
	deadIOS := newDevice(t, app, user, "Old iPhone", withToken(testAPNsToken, KindAPNs, "dev.southstar21.vectra"))
	liveIOS := newDevice(t, app, user, "iPad", withToken(apnsTokenB, KindAPNs, "dev.southstar21.vectra"))
	deadAndroid := newDevice(t, app, user, "Old Pixel", withToken("fcm-dead", KindFCM, ""))
	liveAndroid := newDevice(t, app, user, "Pixel", withToken("fcm-live", KindFCM, ""))

	newDevice(t, app, user, "Galaxy A55", map[string]any{"needs_link": true})
	s.Wait()
	require.Len(t, apnsSrv.all(), 2)
	require.Len(t, fcmSrv.all(), 2)

	for _, rec := range []*core.Record{deadIOS, deadAndroid} {
		fresh := reload(t, app, rec)
		require.Empty(t, fresh.GetString("push_token"), rec.GetString("name"))
		require.Empty(t, fresh.GetString("push_kind"))
		require.Empty(t, fresh.GetString("push_topic"))
	}
	require.Equal(t, apnsTokenB, reload(t, app, liveIOS).GetString("push_token"))
	require.Equal(t, "fcm-live", reload(t, app, liveAndroid).GetString("push_token"))
}

// TestDeadTokenReplacedMeanwhileIsKept: a token the app replaced while the
// send was in flight is not cleared.
func TestDeadTokenReplacedMeanwhileIsKept(t *testing.T) {
	var app *tests.TestApp
	var target *core.Record
	sender := &replacingSender{replace: func() {
		fresh := reload(t, app, target)
		fresh.Set("push_token", "fcm-new")
		require.NoError(t, app.Save(fresh))
	}}
	s := New(nil, sender, []string{DefaultTopics})
	app = pushApp(t, s)
	user, _ := newUser(t, app, "replaced@example.com")
	target = newDevice(t, app, user, "Pixel", withToken("fcm-old", KindFCM, ""))
	newDevice(t, app, user, "New", map[string]any{"needs_link": true})
	s.Wait()
	require.Equal(t, "fcm-new", reload(t, app, target).GetString("push_token"))
}

type replacingSender struct{ replace func() }

func (r *replacingSender) Send(context.Context, Target, Message) error {
	r.replace()
	return errors.Join(errors.New("fcm: 404 UNREGISTERED"), ErrBadToken)
}

// TestTokenMovesToTheNewRow: storing a token that another row (of any user)
// holds clears it there, on server-side saves too.
func TestTokenMovesToTheNewRow(t *testing.T) {
	s := New(nil, nil, []string{DefaultTopics})
	app := pushApp(t, s)
	userA, _ := newUser(t, app, "move-a@example.com")
	userB, _ := newUser(t, app, "move-b@example.com")
	old := newDevice(t, app, userA, "Phone (old account)", withToken("fcm-shared", KindFCM, ""))
	other := newDevice(t, app, userA, "Tablet", withToken("fcm-other", KindFCM, ""))

	moved := newDevice(t, app, userB, "Phone", withToken("fcm-shared", KindFCM, ""))
	require.Empty(t, reload(t, app, old).GetString("push_token"))
	require.Empty(t, reload(t, app, old).GetString("push_kind"))
	require.Equal(t, "fcm-shared", reload(t, app, moved).GetString("push_token"))
	require.Equal(t, "fcm-other", reload(t, app, other).GetString("push_token"))

	// An update moves it as well.
	back := reload(t, app, old)
	back.Set("push_token", "fcm-shared")
	back.Set("push_kind", KindFCM)
	require.NoError(t, app.Save(back))
	require.Empty(t, reload(t, app, moved).GetString("push_token"))
	require.Equal(t, "fcm-shared", reload(t, app, old).GetString("push_token"))

	// Saving a row that keeps its token does not touch the others.
	same := reload(t, app, old)
	same.Set("name", "Phone")
	require.NoError(t, app.Save(same))
	require.Equal(t, "fcm-shared", reload(t, app, old).GetString("push_token"))
}

func run(t *testing.T, app *tests.TestApp, s *Service, scenarios []tests.ApiScenario) {
	t.Helper()
	factory := func(testing.TB) *tests.TestApp { return app }
	for i := range scenarios {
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
		scenarios[i].BeforeTestFunc = func(_ testing.TB, _ *tests.TestApp, e *core.ServeEvent) {
			e.Router.POST("/api/vectra/devices/{id}/push", TokenHandler(s)).Bind(apis.RequireAuth("users"))
		}
		scenarios[i].Test(t)
	}
}

func body(s string) *strings.Reader { return strings.NewReader(s) }

// TestPushFieldsThroughTheAPI: the records API neither shows nor accepts the
// push fields; the route stores them for the owner only, validated.
func TestPushFieldsThroughTheAPI(t *testing.T) {
	apns, fcm := &fakeSender{}, &fakeSender{}
	s := New(apns, fcm, []string{DefaultTopics})
	app := pushApp(t, s)
	userA, authA := newUser(t, app, "api-a@example.com")
	userB, authB := newUser(t, app, "api-b@example.com")
	device := newDevice(t, app, userA, "Pixel", nil)
	deviceB := newDevice(t, app, userB, "B's Pixel", withToken("fcm-b-held", KindFCM, ""))

	const list = "/api/collections/devices/records"
	viewURL := list + "/" + device.Id
	pushURL := "/api/vectra/devices/" + device.Id + "/push"

	run(t, app, s, []tests.ApiScenario{
		{
			Name: "a create body cannot carry push fields", Method: http.MethodPost, URL: list, Headers: authA,
			Body:               body(`{"user":"` + userA.Id + `","name":"Galaxy","platform":"android","push_token":"fcm-sneaky","push_kind":"fcm"}`),
			ExpectedStatus:     http.StatusOK,
			ExpectedContent:    []string{`"name":"Galaxy"`, `"needs_link":false`},
			NotExpectedContent: []string{"push_token", "push_kind", "fcm-sneaky"},
		},
		{
			Name: "an update body cannot carry push fields", Method: http.MethodPatch, URL: viewURL, Headers: authA,
			Body:               body(`{"push_token":"fcm-sneaky","push_kind":"fcm","push_topic":"x"}`),
			ExpectedStatus:     http.StatusOK,
			NotExpectedContent: []string{"push_token", "fcm-sneaky"},
		},
		{Name: "signed out cannot set a token", Method: http.MethodPost, URL: pushURL, Body: body(`{"token":"t","kind":"fcm"}`), ExpectedStatus: http.StatusUnauthorized},
		{
			Name: "another user cannot set a token", Method: http.MethodPost, URL: pushURL, Headers: authB,
			Body: body(`{"token":"fcm-evil","kind":"fcm"}`), ExpectedStatus: http.StatusNotFound,
		},
		{
			Name: "a missing row is a 404", Method: http.MethodPost, URL: "/api/vectra/devices/nope/push", Headers: authA,
			Body: body(`{"token":"t","kind":"fcm"}`), ExpectedStatus: http.StatusNotFound,
		},
		{
			Name: "an unknown kind is refused", Method: http.MethodPost, URL: pushURL, Headers: authA,
			Body: body(`{"token":"t","kind":"webpush"}`), ExpectedStatus: http.StatusBadRequest,
		},
		{
			Name: "an FCM token with odd characters is refused", Method: http.MethodPost, URL: pushURL, Headers: authA,
			Body: body(`{"token":"a b/c","kind":"fcm"}`), ExpectedStatus: http.StatusBadRequest,
		},
		{
			Name: "an FCM token over 4096 characters is refused", Method: http.MethodPost, URL: pushURL, Headers: authA,
			Body: body(`{"token":"` + strings.Repeat("a", 4097) + `","kind":"fcm"}`), ExpectedStatus: http.StatusBadRequest,
		},
		{
			Name: "a non-hex APNs token is refused", Method: http.MethodPost, URL: pushURL, Headers: authA,
			Body: body(`{"token":"../../evil","kind":"apns","topic":"dev.southstar21.vectra"}`), ExpectedStatus: http.StatusBadRequest,
		},
		{
			Name: "an APNs token needs a topic", Method: http.MethodPost, URL: pushURL, Headers: authA,
			Body: body(`{"token":"` + testAPNsToken + `","kind":"apns"}`), ExpectedStatus: http.StatusBadRequest,
		},
		{
			Name: "a topic off the allowlist is refused", Method: http.MethodPost, URL: pushURL, Headers: authA,
			Body: body(`{"token":"` + testAPNsToken + `","kind":"apns","topic":"com.example.other"}`), ExpectedStatus: http.StatusBadRequest,
		},
		{
			Name: "the owner stores an APNs token", Method: http.MethodPost, URL: pushURL, Headers: authA,
			Body: body(`{"token":"` + testAPNsToken + `","kind":"apns_sandbox","topic":"dev.southstar21.vectra.debug"}`), ExpectedStatus: http.StatusNoContent,
		},
		{
			Name: "the view does not show it", Method: http.MethodGet, URL: viewURL, Headers: authA,
			ExpectedStatus: http.StatusOK, NotExpectedContent: []string{"push_", testAPNsToken, "apns_sandbox"},
		},
		{
			Name: "the list does not show it", Method: http.MethodGet, URL: list, Headers: authA,
			ExpectedStatus: http.StatusOK, ExpectedContent: []string{device.Id}, NotExpectedContent: []string{"push_", testAPNsToken},
		},
		{
			Name: "nor can the owner filter on it", Method: http.MethodGet, URL: list + "?filter=" + "push_token%3D%27" + testAPNsToken + "%27", Headers: authA,
			ExpectedStatus: http.StatusBadRequest,
		},
		{
			Name: "a token another user's row holds moves here", Method: http.MethodPost, URL: pushURL, Headers: authA,
			Body: body(`{"token":"fcm-b-held","kind":"fcm","topic":"ignored"}`), ExpectedStatus: http.StatusNoContent,
		},
	})

	stored := reload(t, app, device)
	require.Equal(t, "fcm-b-held", stored.GetString("push_token"))
	require.Equal(t, KindFCM, stored.GetString("push_kind"))
	require.Empty(t, stored.GetString("push_topic"), "fcm rows keep no topic")
	require.Empty(t, reload(t, app, deviceB).GetString("push_token"))
	galaxy, err := app.FindFirstRecordByData(DevicesCollection, "name", "Galaxy")
	require.NoError(t, err)
	require.Empty(t, galaxy.GetString("push_token"), "the create body's token was dropped")

	run(t, app, s, []tests.ApiScenario{
		{
			Name: "an empty token clears push", Method: http.MethodPost, URL: pushURL, Headers: authA,
			Body: body(`{"token":""}`), ExpectedStatus: http.StatusNoContent,
		},
	})
	stored = reload(t, app, device)
	require.Empty(t, stored.GetString("push_token"))
	require.Empty(t, stored.GetString("push_kind"))

	// needs_link is the owner's to set through the records API, and turning
	// it on from there sends the push.
	tokenRow := newDevice(t, app, userA, "iPhone", withToken(apnsTokenB, KindAPNs, "dev.southstar21.vectra"))
	s.Wait()
	apns.take()
	run(t, app, s, []tests.ApiScenario{
		{
			Name: "another user cannot set needs_link", Method: http.MethodPatch, URL: viewURL, Headers: authB,
			Body: body(`{"needs_link":true}`), ExpectedStatus: http.StatusNotFound,
		},
		{
			Name: "the owner sets needs_link", Method: http.MethodPatch, URL: viewURL, Headers: authA,
			Body: body(`{"needs_link":true}`), ExpectedStatus: http.StatusOK, ExpectedContent: []string{`"needs_link":true`},
		},
	})
	s.Wait()
	got := apns.take()
	require.Equal(t, []string{apnsTokenB}, tokensOf(got))
	require.Equal(t, device.Id, got[0].Data["device_id"])
	require.Equal(t, "A Pixel signed in. Link it to bring over your timetable and Moodle.", got[0].Body)
	require.Equal(t, apnsTokenB, reload(t, app, tokenRow).GetString("push_token"))
}

// Once every session has ended, no device hears about the account until it is
// signed in again and sends its token.
func TestEndingSessionsForgetsPushTokens(t *testing.T) {
	app := pushApp(t, New(&fakeSender{}, &fakeSender{}, nil))
	user, _ := newUser(t, app, "sessions@example.com")
	other, _ := newUser(t, app, "other@example.com")
	mine := newDevice(t, app, user, "Phone", map[string]any{"push_token": "t1", "push_kind": KindFCM})
	theirs := newDevice(t, app, other, "Phone", map[string]any{"push_token": "t2", "push_kind": KindFCM})

	user, err := app.FindRecordById("users", user.Id)
	require.NoError(t, err)
	user.Set("full_name", "New name")
	require.NoError(t, app.Save(user))
	require.Equal(t, "t1", reload(t, app, mine).GetString("push_token"))

	user.SetPassword("another-password")
	require.NoError(t, app.Save(user))
	require.Empty(t, reload(t, app, mine).GetString("push_token"))
	require.Equal(t, "t2", reload(t, app, theirs).GetString("push_token"))
}
