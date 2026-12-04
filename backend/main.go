package main

import (
	"log"
	"os"
	"strings"

	"ganigeorgiev.com/pocketbase/pocketbase"
	"ganigeorgiev.com/pocketbase/pocketbase/core"
	"ganigeorgiev.com/pocketbase/pocketbase/plugins/migratecmd"

	"vectra/pb/internal/authguard"
	"vectra/pb/internal/catalog"
	"vectra/pb/internal/config"
	"vectra/pb/internal/e2e"
	"vectra/pb/internal/limits"
	"vectra/pb/internal/passkeys"
	"vectra/pb/internal/proxytrust"
	"vectra/pb/internal/push"
	"vectra/pb/internal/reauth"
	"vectra/pb/internal/routes"
	"vectra/pb/internal/schema"
	"vectra/pb/internal/syllabus"
	"vectra/pb/internal/versiongate"
	_ "vectra/pb/migrations"
)

func main() {
	app := pocketbase.New()

	// Trust a proxy's client-IP header only when TRUSTED_PROXY says one sits in
	// front (cloudflare or 1); otherwise per-IP rate limits key on the socket address.
	proxytrust.Register(app)

	schema.RegisterTimestamps(app)
	// Per-user row caps so a free account cannot fill the disk.
	schema.RegisterRowQuotas(app)

	// Reclaim expired passkey challenges (the public login/start writes one per
	// call and authentication challenges have no user, so cascade delete never
	// touches them).
	passkeys.RegisterChallengeCleanup(app)
	// Revoke passkeys when the password or email changes (tokenKey rotation),
	// so a passkey enrolled before a password reset cannot log in after it.
	passkeys.RegisterRevokeOnCredentialChange(app)
	// End-to-end sealed links: only "e2e1:" values in the users link fields,
	// and the device_pairings relay (expiry, cap, cleanup every minute).
	e2e.RegisterUserLinkGuard(app)
	e2e.RegisterPairings(app)
	// "New sign-in on your account" pushes to the user's other devices when a
	// devices row asks to be linked (APNs and FCM; a transport without its
	// VECTRA_APNS_* or VECTRA_FCM_SERVICE_ACCOUNT settings is off).
	pushService := push.NewFromEnv(os.Getenv)
	push.Register(app, pushService)
	// Count wrong oldPassword guesses on PATCH users/{id} against the re-auth
	// budget. The same guard goes to the routes, so one set of buckets covers
	// every password check.
	reauthGuard := reauth.NewGuard(limits.ReauthUser.New(), limits.ReauthIP.New())
	reauth.RegisterPasswordChangeGuard(app, reauthGuard)
	// Per-identity and /64-keyed limits, and the unused email flows switched off.
	authguard.Register(app, authguard.NewLimiters())

	migratecmd.MustRegister(app, app.RootCmd, migratecmd.Config{Automigrate: false})

	app.OnServe().BindFunc(func(se *core.ServeEvent) error {
		// Log missing or misspelled settings at boot instead of on the first
		// request; VECTRA_STRICT_CONFIG=1 turns a missing required one into a
		// failed start (see backend/README.md).
		strict := strings.TrimSpace(os.Getenv("VECTRA_STRICT_CONFIG")) == "1"
		if err := config.Validate(os.Getenv, os.Environ(), strict); err != nil {
			return err
		}
		// Refuses app builds older than the minimum in app_config (426), before any route runs.
		versiongate.Register(se)
		deps := routes.NewDeps(reauthGuard)
		deps.Push = pushService
		// Syllabus reading with Claude (VECTRA_ANTHROPIC_API_KEY; off without it).
		deps.Syllabus = syllabus.NewFromEnv(os.Getenv, limits.SyllabusPerUser.New(), limits.SyllabusUpstream.New())
		routes.Register(se, deps)
		// The public transit catalog (/catalog/*.json): built from Futár, refreshed daily,
		// kept under the data dir. The builder stops with the server.
		stopCatalog := catalog.Register(se, app.DataDir(), deps.Futar.WaitUpstream)
		app.OnTerminate().BindFunc(func(e *core.TerminateEvent) error {
			stopCatalog()
			return e.Next()
		})
		return se.Next()
	})

	if err := app.Start(); err != nil {
		log.Fatal(err)
	}
}
