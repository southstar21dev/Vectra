package dev.southstar21.vectra.features.moodle

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import dev.southstar21.vectra.core.platform.PermissionKind
import dev.southstar21.vectra.core.platform.rememberPermissionRequester
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.southstar21.vectra.AppGraph
import dev.southstar21.vectra.core.designsystem.components.ButtonSize
import dev.southstar21.vectra.core.designsystem.components.ButtonVariant
import dev.southstar21.vectra.core.designsystem.components.SettingsLink
import dev.southstar21.vectra.core.designsystem.components.SheetSize
import dev.southstar21.vectra.core.designsystem.components.ThinkingOrb
import dev.southstar21.vectra.core.designsystem.components.VButton
import dev.southstar21.vectra.core.designsystem.components.VIcon
import dev.southstar21.vectra.core.designsystem.components.VInput
import dev.southstar21.vectra.core.designsystem.components.VSheet
import dev.southstar21.vectra.core.designsystem.components.VText
import dev.southstar21.vectra.core.designsystem.components.rememberEdgeFades
import dev.southstar21.vectra.core.designsystem.icons.RemixIcons
import dev.southstar21.vectra.core.designsystem.theme.TypeScale
import dev.southstar21.vectra.core.designsystem.theme.Vectra
import dev.southstar21.vectra.core.designsystem.theme.VectraEasing
import dev.southstar21.vectra.core.designsystem.theme.Weight
import dev.southstar21.vectra.core.designsystem.theme.vtext
import dev.southstar21.vectra.core.vault.LinkNotStoredException
import dev.southstar21.vectra.core.vault.MoodleLink
import dev.southstar21.vectra.core.vault.VaultLockedException
import dev.southstar21.vectra.features.linking.FlowActions
import dev.southstar21.vectra.features.linking.FlowCheck
import dev.southstar21.vectra.features.linking.FlowEyebrow
import dev.southstar21.vectra.features.linking.FlowGutter
import dev.southstar21.vectra.features.linking.FlowHairline
import dev.southstar21.vectra.features.linking.FlowIcon
import dev.southstar21.vectra.features.linking.FlowNav
import dev.southstar21.vectra.features.linking.FlowRow
import dev.southstar21.vectra.features.linking.FlowThinking
import dev.southstar21.vectra.features.linking.FlowTitle
import dev.southstar21.vectra.features.linking.LinkedReward
import dev.southstar21.vectra.features.linking.LockNote
import dev.southstar21.vectra.features.linking.StepNumber
import dev.southstar21.vectra.features.schedule.rememberMinuteClock
import dev.whyoleg.cryptography.random.CryptographyRandom
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject

/** Where the Moodle sheet is. Site, sign-in and key are step 1 and 2; courses is step 3. */
private enum class MoodleStep(val number: Int) { Site(1), SignIn(2), Password(2), Key(2), Courses(3), Done(0) }

/**
 * Linking Moodle as one floating sheet: the site (found while it is typed), its sign-in, which
 * timetable course each Moodle course is, and the reward. With [coursesOnly] it opens straight at
 * the course list (Settings, Moodle, Courses) and Done closes it.
 */
@Composable
internal fun MoodleLinkSheet(graph: AppGraph, open: Boolean, coursesOnly: Boolean, onClose: () -> Unit) {
    val api = graph.moodleApi
    val repo = graph.moodleRepository
    val scope = rememberCoroutineScope()
    var step by remember(open) { mutableStateOf(if (coursesOnly) MoodleStep.Courses else MoodleStep.Site) }
    var forward by remember { mutableStateOf(true) }
    var address by remember(open) { mutableStateOf("") }
    var site by remember(open) { mutableStateOf<MoodleSite?>(null) }
    var looking by remember { mutableStateOf(false) }
    var username by remember(open) { mutableStateOf("") }
    var password by remember(open) { mutableStateOf("") }
    var showPassword by remember { mutableStateOf(false) }
    var key by remember(open) { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var problem by remember(open) { mutableStateOf<String?>(null) }

    fun go(to: MoodleStep, fwd: Boolean = true) {
        forward = fwd
        problem = null
        step = to
    }

    // The site is looked up while the address is typed, so Continue knows how it signs in.
    LaunchedEffect(address) {
        site = null
        // An error was about the address before this one.
        problem = null
        val typed = address.trim()
        if (!typed.contains('.') || typed.length < 4) return@LaunchedEffect
        delay(600)
        looking = true
        site = try {
            api.site(typed)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        } finally {
            looking = false
        }
    }

    /** Runs [block] with the buttons busy and its failure shown under the content. */
    fun working(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        problem = null
        scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (_: VaultLockedException) {
                problem = "This device isn't linked yet. Link it from a device you already use first, in Settings, Linked devices."
            } catch (e: LinkNotStoredException) {
                problem = e.message
            } catch (e: MoodleException) {
                problem = e.message
            } catch (e: NotAMoodleSiteException) {
                problem = e.message
            } catch (_: Throwable) {
                problem = "Couldn't reach Moodle. Check your connection and try again."
            } finally {
                busy = false
            }
        }
    }

    /** Saves a key Moodle issued and goes on to the courses. */
    suspend fun finish(s: MoodleSite, token: String, privateToken: String?) {
        val info = api.call(s.url, token, "core_webservice_get_site_info") as JsonObject
        repo.link(
            MoodleLink(
                site = s.url,
                token = token,
                privateToken = privateToken,
                siteName = info.str("sitename")?.let(::stripTags) ?: s.name,
                userId = info.long("userid") ?: 0,
                fullName = info.str("fullname").orEmpty(),
            ),
        )
        go(MoodleStep.Courses)
    }

    fun continueFromSite() = working {
        val found = site ?: api.site(address).also { site = it }
        go(if (found.loginType == MoodleLoginType.Password) MoodleStep.Password else MoodleStep.SignIn)
    }

    fun browserSignIn() = working {
        val s = site ?: return@working
        val passport = CryptographyRandom.nextBytes(12).joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }
        val callback = graph.linking.browserSignIn(api.browserLoginUrl(s, passport), MoodleApi.CALLBACK_SCHEME) ?: return@working
        val (token, privateToken) = api.keyFromCallback(s, passport, callback)
        finish(s, token, privateToken)
    }

    fun passwordSignIn() = working {
        val s = site ?: return@working
        val (t, p) = api.passwordLogin(s, username.trim(), password)
        password = ""
        finish(s, t, p)
    }

    fun keySignIn() = working {
        val s = site ?: api.site(address).also { site = it }
        try {
            finish(s, key.trim(), null)
        } catch (e: MoodleException) {
            // Moodle's own text here is "Invalid token - token not found".
            if (!e.keyExpired) throw e
            throw MoodleException(e.code, "That key doesn't work. Copy the Moodle mobile web service key again from Security keys.", e)
        }
    }

    fun back() {
        when (step) {
            MoodleStep.SignIn, MoodleStep.Password -> go(MoodleStep.Site, fwd = false)
            MoodleStep.Key -> go(if (site?.loginType == MoodleLoginType.Password) MoodleStep.Password else if (site != null) MoodleStep.SignIn else MoodleStep.Site, fwd = false)
            else -> onClose()
        }
    }

    // A sign-in under way can't be dragged away: the key it brings back would be lost.
    VSheet(
        open = open,
        onDismiss = { if (!busy) onClose() },
        size = SheetSize.Fit,
        floating = true,
        title = "Link Moodle",
    ) {
        AnimatedContent(
            step,
            transitionSpec = {
                val dir = if (forward) 1 else -1
                (slideInHorizontally(tween(420, easing = VectraEasing.Sheet)) { it / 3 * dir } + fadeIn(tween(220)))
                    .togetherWith(slideOutHorizontally(tween(420, easing = VectraEasing.Sheet)) { -it / 3 * dir } + fadeOut(tween(160)))
                    .using(SizeTransform(clip = false) { _, _ -> tween(420, easing = VectraEasing.Sheet) })
            },
            label = "moodleStep",
        ) { s ->
            Column(Modifier.fillMaxWidth()) {
                val canGoBack = s == MoodleStep.SignIn || s == MoodleStep.Password || s == MoodleStep.Key
                if (s != MoodleStep.Done && !coursesOnly) FlowNav(if (canGoBack) ::back else null, s.number, 3) else FlowNav(null)
                // The form scrolls under the buttons, so the error line and the keyboard never push them out of reach.
                // Its cut edges fade, so a note cut short by the error line reads as more to scroll, not clipped.
                val body = Modifier.weight(1f, fill = false)
                val scroll = rememberScrollState()
                val fades = rememberEdgeFades({ scroll.value > 0 }, { scroll.value < scroll.maxValue }, scroll, onScrolledChange = null)
                Column(if (s == MoodleStep.Courses) body else body.then(fades).verticalScroll(scroll)) {
                    when (s) {
                        MoodleStep.Site -> SiteStep(address, site, looking, busy, onAddress = { address = it }, onGo = ::continueFromSite, onKey = { go(MoodleStep.Key) })
                        MoodleStep.SignIn -> SignInStep(site, busy, onKey = { go(MoodleStep.Key) })
                        MoodleStep.Password -> PasswordStep(
                            username, password, showPassword,
                            onUsername = { username = it }, onPassword = { password = it },
                            onToggle = { showPassword = !showPassword }, onKey = { go(MoodleStep.Key) }, onSubmit = ::passwordSignIn,
                        )
                        MoodleStep.Key -> KeyStep(key, onKey = { key = it })
                        MoodleStep.Courses -> CoursesStep(graph, coursesOnly, Modifier.weight(1f, fill = false))
                        MoodleStep.Done -> DoneStep(graph)
                    }
                }
                problem?.let { ProblemLine(it) }
                FlowActions(
                    secondary = when (s) {
                        MoodleStep.Site -> ({ VButton("Cancel", onClose, Modifier.weight(1f), ButtonVariant.Outline, ButtonSize.Lg, enabled = !busy) })
                        MoodleStep.Key, MoodleStep.Password -> ({ VButton("Back", ::back, Modifier.weight(1f), ButtonVariant.Outline, ButtonSize.Lg, enabled = !busy) })
                        else -> null
                    },
                ) {
                    val wide = Modifier.weight(1f)
                    when (s) {
                        MoodleStep.Site -> VButton("Continue", ::continueFromSite, wide, ButtonVariant.Primary, ButtonSize.Lg, enabled = address.isNotBlank(), loading = busy)
                        MoodleStep.SignIn -> VButton(
                            if (busy) "Signing in" else "Open sign-in", ::browserSignIn, wide, ButtonVariant.Primary, ButtonSize.Lg,
                            loading = busy, icon = RemixIcons.ExternalLinkLine,
                        )
                        MoodleStep.Password -> VButton("Sign in", ::passwordSignIn, wide, ButtonVariant.Primary, ButtonSize.Lg, enabled = username.isNotBlank() && password.isNotEmpty(), loading = busy)
                        MoodleStep.Key -> VButton("Link", ::keySignIn, wide, ButtonVariant.Primary, ButtonSize.Lg, enabled = key.isNotBlank() && address.isNotBlank(), loading = busy)
                        MoodleStep.Courses -> VButton("Done", { if (coursesOnly) onClose() else go(MoodleStep.Done) }, wide, ButtonVariant.Primary, ButtonSize.Lg)
                        MoodleStep.Done -> VButton("Done", onClose, wide, ButtonVariant.Primary, ButtonSize.Lg)
                    }
                }
            }
        }
    }
}

@Composable
private fun ProblemLine(text: String) {
    val c = Vectra.colors
    FlowRow("Couldn't link Moodle", text, subtitleColor = c.tints.red.text, leading = { VIcon(RemixIcons.ErrorWarningLine, size = 18.dp, tint = c.tints.red.text) })
}

@Composable
private fun SiteStep(address: String, site: MoodleSite?, looking: Boolean, busy: Boolean, onAddress: (String) -> Unit, onGo: () -> Unit, onKey: () -> Unit, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth()) {
        val c = Vectra.colors
        FlowEyebrow("Step 1 of 3")
        FlowTitle("Link Moodle", "Which Moodle do you use? Copy the address from your browser.")
        Column(Modifier.padding(horizontal = FlowGutter), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            VText("Moodle address", style = vtext(TypeScale.Meta13, Weight.Semibold), color = c.textSecondary)
            VInput(
                address, onAddress,
                placeholder = "moodle.your-university.hu",
                icon = RemixIcons.GlobalLine,
                enabled = !busy,
                height = 48.dp,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go, autoCorrectEnabled = false),
                keyboardActions = KeyboardActions(onGo = { if (address.isNotBlank()) onGo() }),
            )
        }
        when {
            looking -> FlowRow("Looking for your Moodle…", null, leading = { ThinkingOrb(size = 20.dp) })
            site != null -> FlowRow(
                site.name,
                if (site.loginType == MoodleLoginType.Password) "Found. Signs in with your Moodle username" else "Found. Signs in with your university account",
                leading = { FlowCheck() },
            )
            else -> FlowRow(
                "Where to find it",
                "Open Moodle in your browser and copy the address up to the first slash. It often starts with moodle., elearning. or lms.",
                leading = { FlowIcon(RemixIcons.InformationLine) },
            )
        }
        Row(Modifier.padding(horizontal = FlowGutter - 4.dp)) { SettingsLink("Use a security key instead", onKey) }
    }
}

@Composable
private fun SignInStep(site: MoodleSite?, busy: Boolean, onKey: () -> Unit, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth()) {
        FlowEyebrow("Step 2 of 3")
        FlowTitle("Sign in", "${site?.name ?: "Your university"} signs in on its own page. Vectra opens it, then Moodle hands back a key.")
        if (busy) {
            FlowThinking("Waiting for your sign-in in the browser")
        }
        Column(Modifier.padding(horizontal = FlowGutter).padding(top = 4.dp)) {
            LockNote("Vectra never sees your password. The key is end-to-end encrypted, so only your devices can read it.")
        }
        Row(Modifier.padding(horizontal = FlowGutter - 4.dp, vertical = 4.dp)) { SettingsLink("Use a security key instead", onKey) }
    }
}

@Composable
private fun PasswordStep(
    username: String,
    password: String,
    showPassword: Boolean,
    onUsername: (String) -> Unit,
    onPassword: (String) -> Unit,
    onToggle: () -> Unit,
    onKey: () -> Unit,
    onSubmit: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier.fillMaxWidth()) {
        val c = Vectra.colors
        FlowEyebrow("Step 2 of 3")
        FlowTitle("Sign in", "With your Moodle username and password.")
        Column(Modifier.padding(horizontal = FlowGutter), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            VText("Username", style = vtext(TypeScale.Meta13, Weight.Semibold), color = c.textSecondary)
            VInput(
                username, onUsername,
                icon = RemixIcons.UserLine,
                height = 48.dp,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next, autoCorrectEnabled = false),
            )
            VText("Password", Modifier.padding(top = 4.dp), vtext(TypeScale.Meta13, Weight.Semibold), c.textSecondary)
            VInput(
                password, onPassword,
                icon = RemixIcons.Key2Line,
                height = 48.dp,
                visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done, autoCorrectEnabled = false),
                keyboardActions = KeyboardActions(onDone = { if (username.isNotBlank() && password.isNotEmpty()) onSubmit() }),
                trailing = {
                    VButton(onToggle, variant = ButtonVariant.Ghost, size = ButtonSize.Icon, contentDescription = if (showPassword) "Hide password" else "Show password") {
                        VIcon(if (showPassword) RemixIcons.EyeOffLine else RemixIcons.EyeLine, size = 18.dp, tint = c.textMuted)
                    }
                },
            )
            LockNote("Your password goes to Moodle only and is never stored. Vectra keeps the key Moodle sends back, end-to-end encrypted.", Modifier.padding(top = 8.dp))
        }
        Row(Modifier.padding(horizontal = FlowGutter - 4.dp, vertical = 4.dp)) { SettingsLink("Use a security key instead", onKey) }
    }
}

@Composable
private fun KeyStep(key: String, onKey: (String) -> Unit, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth()) {
        val c = Vectra.colors
        FlowEyebrow("Step 2 of 3")
        FlowTitle("Use a security key", "If signing in here doesn't work, Moodle can give you a key to paste instead.")
        FlowRow("Open Moodle", "Sign in in your browser like you always do.", leading = { StepNumber(1) })
        FlowHairline()
        FlowRow("Security keys", "Your profile picture, then Preferences, then Security keys.", leading = { StepNumber(2) })
        FlowHairline()
        FlowRow(
            "Copy the mobile key",
            "The row named Moodle mobile web service. No such row means your site doesn't allow apps.",
            leading = { StepNumber(3) },
        )
        Column(Modifier.padding(horizontal = FlowGutter).padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            VText("Security key", style = vtext(TypeScale.Meta13, Weight.Semibold), color = c.textSecondary)
            VInput(key, onKey, icon = RemixIcons.Key2Line, height = 48.dp, keyboardOptions = KeyboardOptions(autoCorrectEnabled = false))
        }
    }
}

@Composable
private fun CoursesStep(graph: AppGraph, coursesOnly: Boolean, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth()) {
        val snapshot by graph.moodleRepository.snapshot.collectAsStateWithLifecycle()
        val status by graph.moodleRepository.status.collectAsStateWithLifecycle()
        if (!coursesOnly) FlowEyebrow("Step 3 of 3")
        FlowTitle("Your courses", "Lectures and seminars land on the same course in your timetable. Tap one to change it.")
        if (snapshot == null && status == MoodleStatus.Syncing) {
            FlowThinking("Fetching your courses")
            return@Column
        }
        Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
            MoodleCourseList(graph)
        }
    }
}

@Composable
private fun DoneStep(graph: AppGraph, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth()) {
        val snapshot by graph.moodleRepository.snapshot.collectAsStateWithLifecycle()
        val events by graph.scheduleRepository.events.collectAsStateWithLifecycle()
        val nowS = rememberMinuteClock() / 1000
        // Moodle notifications are on by default: ask once for the permission they need.
        val requester = rememberPermissionRequester(PermissionKind.Notifications)
        LaunchedEffect(Unit) { if (!graph.notifier.permissionGranted()) requester.request { } }
        Column(Modifier.padding(horizontal = FlowGutter).padding(bottom = 18.dp)) { LinkedReward() }
        FlowTitle("Moodle is linked", "Deadlines are on your dashboard and in your reminders, files in each Course Hub.")
        val snap = snapshot ?: return@Column
        val hidden = snap.overrides.count { it.value == "" }
        val matched = snap.courses.count { snap.overrides[it.id] != "" && matchCourse(it, events, snap.overrides) != null }
        val courses = snap.courses.size
        FlowRow(
            if (courses == 1) "1 course" else "$courses courses",
            listOfNotNull("$matched matched", if (hidden > 0) "$hidden hidden" else null).joinToString(", "),
            leading = { FlowIcon(RemixIcons.BookOpenLine) },
        )
        val open = snap.deadlineViews(events).filter { it.deadline.open && it.deadline.dueAt > nowS }.sortedBy { it.deadline.dueAt }
        if (open.isNotEmpty()) {
            FlowHairline()
            FlowRow(
                if (open.size == 1) "1 deadline" else "${open.size} deadlines",
                "Next: ${open.first().deadline.name}, ${dueLabel(open.first().due, nowS)}",
                leading = { FlowIcon(RemixIcons.TaskLine) },
            )
        }
    }
}
