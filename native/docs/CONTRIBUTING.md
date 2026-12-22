# Working on the Vectra app

Vectra is a Kotlin Multiplatform + Compose Multiplatform app for Android and iOS from one
codebase: UI and logic live in `commonMain`, and `androidApp`/`iosApp` only host it. A new
platform seam needs both an `androidMain` and an `iosMain` actual (or implementation passed
into `AppGraph.Factory` from each shell), so neither app falls behind. It has its own design system: glass surfaces,
Inter, an accent colour the user picks, and native behaviour throughout. Don't use
Material components; build on the primitives below.

## Layout
- `shared/src/commonMain/kotlin/dev/southstar21/vectra/`
  - `core/designsystem/theme/`: tokens. `Vectra.colors`, `Vectra.haptics`, `Vectra.reduceMotion`,
    `VectraSprings` / `VectraEasing` (motion), `vtext(...)` / `VType` (type), `Radius` (corner shapes),
    `Palette` (fixed hues), surfaces (`glass`, `pillDepth`, `panelGlass`) and modifiers (`tappable`,
    `consumeTouches`, `pressScale`).
  - `core/designsystem/components/`: primitives (see "Surfaces" below).
  - `core/network/`: `PocketBaseClient`, `CryptoClient` (field encryption), the stored session.
  - `core/auth/`: `AuthRepository`, `SessionListener`, `SessionWatchdog`, `Profile`.
  - `core/data/`: `KeyValueStore` (large values go to `BlobStore`, one file each), `OfflineCache`, `LiveQuery`.
  - `core/maps/`: the basemap (`TransitMap`), camera, GeoJSON and route geometry, radar tile recolouring.
  - `core/preferences/`: `AppearancePrefs` and the keys it holds (accent, background, time format).
  - `core/time/`: Budapest wall-clock helpers. Always use `nowInBudapest()`, never device-local time.
  - `core/platform/`: expect/actual seams (permissions, system UI, location, launcher).
  - `core/util/`: small helpers with no better home (`runSuspendCatching`, number formatting).
  - `core/config/`: `VectraConfig`, the values the shell passes in at build time.
  - `navigation/`: `Route` (tabs), `Screen` (pushed screens), `AppNavigator`, `Destinations.kt`.
  - `features/<feature>/`: one package per feature. `core` never imports a feature, and features
    don't form cycles: `coursetracker` builds on `schedule`, never the reverse.
- `androidApp/`: the Android shell (Activity, application graph, manifest, resources).
- `baselineprofile/`: the baseline profile generator and `StartupBenchmark` (Macrobenchmark, run on a device).
- `tools/`: icon and logo generators (`cd tools && npm install && npm run icons`).

## Surfaces: screen, sheet or dialog?
- **Pushed screen**: anything with its own task (editors, details, maps, multi-step flows).
  Add a `@Serializable` entry to `Screen` carrying only ids, render it in `PushedScreen`, and
  open it with `LocalNavigator.current.push(Screen.X(id))`. The screen loads its own data from
  repositories and pops itself when done. Build it from `ScreenColumn { TopBar(…, BarLeading.Back, onBack); ScrollBody { … }; BottomBar { … } }`.
  Steps inside a flow get real back with `VBackHandler(enabled = step != first) { previous() }`.
- **Sheet** (`VSheet`): short, focused input that keeps the page behind it in context
  (pickers, option lists, small forms). `SheetSize.Fit` for short content, `Expandable` for
  long lists, `Full` for tall forms. Sheets drag, fling, follow predictive back and stay
  above the keyboard.
- **Dialog** (`ConfirmDialog`, centred `VDialog`): only for confirmations and alerts.

## Interaction
- **Taps**: use `Modifier.tappable(shape, …)` for a press highlight clipped to the shape,
  optional press scale and an optional haptic. Rows that answer with `pressScale` pass `highlight = false`.
  Scrims and panels that only swallow touches use `Modifier.consumeTouches()`. Bare `clickable` fails detekt.
- **Haptics**: `Vectra.haptics.tick()` for selection changes, `confirm()` after a save,
  `reject()` when arming something destructive, `longPress()` for lifts and context menus,
  `threshold()` when a gesture passes its commit point.
- **Motion**: springs (`VectraSprings`) for anything the finger can touch, tweens
  (`VectraEasing`) for fades. Branch on `Vectra.reduceMotion` (it follows the OS setting):
  replace movement with a short fade.
- **Lists**: long or unbounded lists are `LazyColumn` with stable `key`s; on a pushed screen use `LazyScrollBody`.
- **Tab pages** use `VectraPage(onRefresh = …)` for pull-to-refresh and wrap top-level
  cards in `Reveal(index)` (plays once per session).
- **Text** sizes are `sp` and grow with the system font scale. Give tappable controls
  minimum heights (`heightIn(min = …)`), not fixed ones.

## Conventions
- **Wiring**: repositories are app-lifetime singletons on `AppGraph`: a `val xRepository` plus a
  `@SingleIn(AppScope::class) @Provides` function. They are built on first read, e.g. `graph.scheduleRepository`.
  `graph` stays at the composition root (`navigation/Destinations.kt`, and the Dashboard and Settings tabs,
  which gather several features); pass everything below it the repositories it uses.
- **Sign-out**: anything holding per-user state in memory implements `SessionListener` and joins
  `AppGraph.provideSessionListeners`. Listeners don't register themselves, so one no screen has opened still runs.
- **Per-user async work**: work that belongs to the signed-in account runs in `auth.sessionScope`
  (`launchFor(uid)`, `asyncFor(uid)`, `withSession(uid)`), which is cancelled the moment the signed-in user is anyone else.
  Don't re-check `userId == uid` after every await: a sign-out already ended the work at its next suspension point.
  Keep a check only where a non-suspending write must be atomic with it (and say why in a comment), or where
  the signed-out case (uid null) has no session to cancel. `withSession` throws `SessionEndedException` (a
  `CancellationException`) in the caller; a collector that must survive it uses `withSessionOrNull`.
- **Reaching up a dependency**: when a lower feature needs a higher one, it declares an interface, the higher
  feature implements it and `AppGraph` binds them (`ScheduleCourseTrackerHooks`, `NeptunSyncListener`).
- **Startup**: once-per-process work goes in `AppStartup.run`, not in a composable.
- **State**: plain classes exposing `StateFlow`s; collect with `collectAsStateWithLifecycle()`.
- **Retries and cancellation**: retry with `retrying(BackoffPolicy.exponential(...) / .linear(...)) { }` from
  `core/util`, never a hand-rolled loop. One attempt timeout, if any, is part of the policy and counts as a
  failure. A `CancellationException` is only the end of the caller when the caller itself is cancelled; one that
  comes from a cancelled shared `Deferred`, a write-gate waiter or a timeout is an ordinary failure. So wrap suspending
  work in `runSuspendCatching`, or in a `catch (e: Throwable)` that starts with `rethrowIfOwnCancellation(e)`.
  A plain `catch (e: CancellationException) { throw e }` is fine where nothing shared or timed is awaited inside.
- **Shared request helpers** (`core/data/QueryHelpers.kt`): `StaleGate` (when data counts as stale), `SingleFlight`
  (one request per key, everyone asking meanwhile joins it) and the `QueryState` transitions. `LiveQuery`,
  `WeatherRepository` and `ScheduleEventsRepository` use them; new repositories should too.
- **Two encryption models**: a collection with a few sensitive text columns declares them once as
  `EncryptedColumns` (`core/network`) and uses that declaration to write and to read (`schedule_events`,
  `neptun_schedule_events`). A collection that stores a whole document keeps one encrypted
  `data`/`payload` blob per row, with the plain columns beside it (`CourseTrackerCloud` for the course tracker,
  `ScheduleItemsSync` for personal items): the blob is encrypted and decrypted as one value, so there is
  no per-column list to declare.
- **Neptun and Moodle** are fetched by the device itself, over its own connection (`NeptunSyncService`,
  `MoodleFetch.kt`): universities block datacenter addresses. Never route either through the backend or a proxy.
  Their links are end-to-end encrypted (`core/vault`), and what is fetched stays on the device.
- **Colours**: themed colours come from `Vectra.colors`, fixed hues from `Palette`, map data colours from `MapColors`.
  Don't redeclare a hue or a corner shape locally; repeated `.dp` spacing stays literal.
- **Icons**: `RemixIcons.<Name>`. To add one, append its `Ri…` name to `tools/icons.txt` and run the generator.
- Comments explain *why*, sparsely.

## Build and test
```
./gradlew :shared:testAndroidHostTest      # shared unit tests
./gradlew :androidApp:assembleDebug        # debug APK
./gradlew detekt                           # static analysis
./gradlew :androidApp:lint                 # Android lint
```
Kotlin warnings are errors, in the Android and iOS compiles alike. Suppress one only when it can't be removed,
narrowly and with a comment. detekt checks new code against `config/detekt/baseline.xml`;
`./gradlew detektBaseline` regenerates it (do that to record a deliberate exception, not to clear a finding).
`androidApp/lint-baseline.xml` works the same way for Android lint (`:androidApp:updateLintBaseline`).
detekt also runs UnusedImport through the type-resolved module tasks (`config/detekt/type-resolved.yml`).
CI runs tests, detekt, the debug build, lint and the iOS compile on every change under `native/`.
The baseline profile is generated and checked in; the README has the commands.
Check UI changes on a device or emulator as well; unit tests don't cover interaction.

## Widgets
Home and Lock Screen widgets exist on both platforms and are not shared UI: each platform draws its own, from
one JSON snapshot.
- **Shared (Kotlin)**: `shared/.../features/widgets/`. `WidgetSnapshot` is the JSON the app writes (sessions from
  Monday of this week through the next two weeks); `WidgetModel`, `WidgetSpine`, `WidgetAgenda`, `WidgetWeek`
  and `WidgetLabels` hold the rules and wording both platforms follow. `WidgetPublisher` writes the snapshot.
- **Android (Glance)**: `androidApp/.../android/widget/`. Colours and sizes are in `WidgetStyle.kt`.
- **iOS (SwiftUI)**: `iosApp/VectraWidgets/`, a pure-Swift extension that never links the Kotlin framework.
  `Model.swift` decodes the same snapshot JSON and mirrors the shared rules and labels; `Theme.swift` mirrors the
  colour tokens from `core/designsystem/theme/Color.kt` and loads the same Inter and JetBrains Mono files. The
  snapshot's file name and App Group are in `iosApp/Shared/AppGroup.swift`.
- **Keep in step**: a change to the snapshot fields, a rule in `WidgetModel`, `WidgetSpine`, `WidgetAgenda` or
  `WidgetWeek`, or a label in `WidgetLabels` needs the matching edit in `Model.swift` (and `Spine.swift`);
  a colour token change needs `Theme.swift`. Bump `SnapshotVersion` when the JSON shape changes.

## Android developer verification
`androidApp/src/main/assets/adi-registration.properties` is the Android developer verification token for the
app's package. Do not delete it when cleaning assets; no code references it.

## Upgrading dependencies
Dependabot raises weekly PRs for the Gradle catalog (`.github/dependabot.yml`); the notes below are what makes
some of them more than a version bump.
- **Kotlin, Metro and Compose Multiplatform move together.** Metro is a Kotlin compiler plugin and the Compose
  compiler ships with Kotlin, so a Kotlin bump waits for a matching Metro and a compatible Compose Multiplatform.
  Gradle 10 will need KGP 2.5 or later (Gradle's own deprecation message), so plan Kotlin, Metro, Compose
  Multiplatform and probably detekt as one step ahead of the Gradle 10 wrapper bump.
- **Pre-1.0 or pre-release pins with breaking minors**: kotlinx-datetime, kotlinx-io, maplibre-compose, detekt
  (2.0 alpha), compose-rules, and the two single-maintainer libraries under the Liquid Glass navbar (Kyant
  backdrop and shapes). Bump these one at a time.
- **`work` is a forced pin.** Glance pulls WorkManager 2.7.1, whose Room database R8 strips in release builds, so
  the catalog pins a current WorkManager. When Glance is bumped, check whether the pin is still needed and smoke
  test a widget in a minified release build (add a widget, trigger `WidgetRefreshReceiver`); the release launch
  check only starts the app and would not notice a widget-only R8 regression.
