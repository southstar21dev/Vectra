package dev.southstar21.vectra.features.linking

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.southstar21.vectra.AppGraph
import dev.southstar21.vectra.core.designsystem.components.ButtonSize
import dev.southstar21.vectra.core.designsystem.components.ButtonVariant
import dev.southstar21.vectra.core.designsystem.components.DialogDescription
import dev.southstar21.vectra.core.designsystem.components.DialogHeader
import dev.southstar21.vectra.core.designsystem.components.DialogTitle
import dev.southstar21.vectra.core.designsystem.components.LocalToaster
import dev.southstar21.vectra.core.designsystem.components.SettingsLink
import dev.southstar21.vectra.core.designsystem.components.SheetSize
import dev.southstar21.vectra.core.designsystem.components.ThinkingOrb
import dev.southstar21.vectra.core.designsystem.components.VBackHandler
import dev.southstar21.vectra.core.designsystem.components.VButton
import dev.southstar21.vectra.core.designsystem.components.VDialog
import dev.southstar21.vectra.core.designsystem.components.VSheet
import dev.southstar21.vectra.core.designsystem.components.VText
import dev.southstar21.vectra.core.designsystem.components.launchCatching
import dev.southstar21.vectra.core.designsystem.icons.RemixIcons
import dev.southstar21.vectra.core.designsystem.theme.TypeScale
import dev.southstar21.vectra.core.designsystem.theme.Vectra
import dev.southstar21.vectra.core.designsystem.theme.VectraEasing
import dev.southstar21.vectra.core.designsystem.theme.Weight
import dev.southstar21.vectra.core.designsystem.theme.tnum
import dev.southstar21.vectra.core.designsystem.theme.vtext
import dev.southstar21.vectra.core.platform.QrScan
import dev.southstar21.vectra.core.util.runSuspendCatching
import dev.southstar21.vectra.core.vault.LinkedDevice
import dev.southstar21.vectra.core.vault.Pairing
import dev.southstar21.vectra.core.vault.PairingException
import dev.southstar21.vectra.core.vault.PairingLifetimeMs
import dev.southstar21.vectra.core.vault.PairingProblem
import dev.southstar21.vectra.core.vault.VaultState
import dev.southstar21.vectra.features.moodle.MoodleLinkSheet
import dev.southstar21.vectra.features.moodle.MoodleStatus
import dev.southstar21.vectra.navigation.AppNavigator
import dev.southstar21.vectra.navigation.LinkSheet
import dev.southstar21.vectra.navigation.Screen
import io.github.alexzhirkevich.qrose.rememberQrCodePainter
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.time.Clock

/** The linking sheets, open over everything: Moodle, bringing links to this device, linking another. */
@Composable
internal fun LinkSheetsHost(graph: AppGraph, navigator: AppNavigator) {
    val sheet = navigator.linkSheet
    // The last Moodle sheet asked for, kept while it slides away.
    var moodle by remember { mutableStateOf(LinkSheet.Moodle()) }
    if (sheet is LinkSheet.Moodle) moodle = sheet
    MoodleLinkSheet(graph, open = sheet is LinkSheet.Moodle, coursesOnly = moodle.courses, onClose = { navigator.linkSheet = null })
    BringLinksSheet(graph, navigator, open = sheet == LinkSheet.BringLinks)
    LinkDeviceSheet(graph, navigator, sheet as? LinkSheet.NewDevice ?: (sheet as? LinkSheet.LinkDevice))
}

private fun AnimatedContentTransitionScope<*>.stepTransition(forward: Boolean): ContentTransform {
    val dir = if (forward) 1 else -1
    return (slideInHorizontally(tween(420, easing = VectraEasing.Sheet)) { it / 3 * dir } + fadeIn(tween(220)))
        .togetherWith(slideOutHorizontally(tween(420, easing = VectraEasing.Sheet)) { -it / 3 * dir } + fadeOut(tween(160)))
        .using(SizeTransform(clip = false) { _, _ -> tween(420, easing = VectraEasing.Sheet) })
}

// ---------------------------------------------------------------- this device: bringing the links over

private enum class BringStep { Intro, Code, Linked, Relink }

/**
 * On a device that signed in without the account's links (PR_01): why, the three steps on the
 * other device, the code (PR_02), what came over (PR_03) and starting over when no other device
 * is left (PR_E04).
 */
@Composable
private fun BringLinksSheet(graph: AppGraph, navigator: AppNavigator, open: Boolean) {
    val vaultState by graph.vault.state.collectAsStateWithLifecycle()
    val devices by graph.linkedDevices.devices.collectAsStateWithLifecycle()
    var step by remember(open) { mutableStateOf(if (vaultState is VaultState.Ready) BringStep.Linked else BringStep.Intro) }
    var forward by remember { mutableStateOf(true) }
    var attempt by remember { mutableIntStateOf(0) }
    var offer by remember { mutableStateOf<Pairing.Offer?>(null) }
    var expired by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    var confirmRelink by remember { mutableStateOf(false) }
    fun go(to: BringStep, fwd: Boolean = true) {
        forward = fwd
        step = to
    }

    LaunchedEffect(open) { if (open) runSuspendCatching { graph.linkedDevices.refresh() } }
    // A code exists only while it is on screen.
    LaunchedEffect(attempt, open && step == BringStep.Code) {
        if (!open || step != BringStep.Code) return@LaunchedEffect
        problem = null
        expired = false
        offer = null
        val made = runSuspendCatching { graph.pairing.offer(graph.linking.deviceName) }.getOrElse {
            problem = "Couldn't make a code. Check your connection and try again."
            return@LaunchedEffect
        }
        offer = made
        var done = false
        try {
            done = graph.pairing.await(made)
            if (done) go(BringStep.Linked) else expired = true
        } finally {
            if (!done) withContext(NonCancellable) { graph.pairing.withdraw(made) }
        }
    }

    val other = devices.orEmpty().filter { !it.isThis && !it.needsLink }.maxByOrNull { it.lastSeen ?: it.created ?: kotlin.time.Instant.DISTANT_PAST }
    val otherName = other?.name?.ifBlank { null }
    val close = { navigator.linkSheet = null }

    VSheet(open = open, onDismiss = close, size = SheetSize.Fit, floating = true, title = "Bring your data over") {
        AnimatedContent(step, transitionSpec = { stepTransition(forward) }, label = "bringStep") { s ->
            Column(Modifier.fillMaxWidth()) {
                when (s) {
                    BringStep.Intro -> {
                        FlowNav(null)
                        FlowEyebrow("New device")
                        FlowTitle(
                            "Bring your data over",
                            "You're signed in, but your Neptun and Moodle links stay on your devices. They're end-to-end encrypted, so one of your devices has to hand them over.",
                        )
                        FlowRow(
                            "Open Vectra on ${otherName ?: "a device you already use"}",
                            "It asks to link this one",
                            leading = { StepNumber(1) },
                        )
                        FlowHairline()
                        FlowRow("Tap Scan its code", "Or Settings, Linked devices, Link a device", leading = { StepNumber(2) })
                        FlowHairline()
                        FlowRow("Scan the code on this screen", null, leading = { StepNumber(3) })
                        FlowActions(secondary = { VButton("Not now", close, Modifier.weight(1f), ButtonVariant.Outline, ButtonSize.Lg) }) {
                            VButton("Show code", { go(BringStep.Code) }, Modifier.weight(1f), ButtonVariant.Primary, ButtonSize.Lg, icon = RemixIcons.QrCodeLine)
                        }
                        Row(Modifier.fillMaxWidth().padding(bottom = 8.dp), horizontalArrangement = Arrangement.Center) {
                            SettingsLink("No other device? Link them again", { confirmRelink = true })
                        }
                    }
                    BringStep.Code -> {
                        // System back does what the arrow does: back to the steps, not out of the flow.
                        VBackHandler(enabled = open) { go(BringStep.Intro, fwd = false) }
                        FlowNav({ go(BringStep.Intro, fwd = false) })
                        FlowEyebrow("New device")
                        FlowTitle("Scan this", "On ${otherName ?: "your other device"}: tap Scan its code, then point it here.")
                        CodeBlock(offer, expired, problem) { attempt++ }
                        Box(Modifier.height(20.dp))
                    }
                    BringStep.Linked -> {
                        FlowNav(null)
                        Box(Modifier.padding(horizontal = FlowGutter).padding(bottom = 18.dp)) { LinkedReward() }
                        FlowTitle("All here", "Pulling everything in over this device's own connection.")
                        LinkedRows(graph)
                        FlowActions { VButton("Open Vectra", close, Modifier.weight(1f), ButtonVariant.Primary, ButtonSize.Lg) }
                    }
                    BringStep.Relink -> {
                        FlowNav(null)
                        FlowEyebrow("New device")
                        FlowTitle(
                            "Link them again",
                            "Without one of your devices the old links can't be opened, not even by Vectra. Your classes, tasks, attendance and points are safe.",
                        )
                        FlowRow("Neptun timetable", "Paste your calendar link", leading = { FlowIcon(RemixIcons.CalendarLine) }) {
                            VButton("Link", { close(); navigator.push(Screen.NeptunImport) }, variant = ButtonVariant.Outline, size = ButtonSize.Sm)
                        }
                        FlowHairline()
                        FlowRow("Moodle", "Sign in to your Moodle", leading = { FlowIcon(RemixIcons.BookOpenLine) }) {
                            VButton("Link", { navigator.linkSheet = LinkSheet.Moodle() }, variant = ButtonVariant.Outline, size = ButtonSize.Sm)
                        }
                        Box(Modifier.padding(horizontal = FlowGutter).padding(top = 8.dp)) {
                            LockNote("This made a new key. Devices still holding the old one will ask to be linked with this one.")
                        }
                        FlowActions { VButton("Done", close, Modifier.weight(1f), ButtonVariant.Primary, ButtonSize.Lg) }
                    }
                }
            }
        }
    }

    RelinkDialog(confirmRelink, graph, onDismiss = { confirmRelink = false }) {
        confirmRelink = false
        go(BringStep.Relink)
    }
}

/** The pairing code on white, its timer, and what to do when it ran out or couldn't be made. */
@Composable
private fun CodeBlock(offer: Pairing.Offer?, expired: Boolean, problem: String?, onNewCode: () -> Unit) {
    val c = Vectra.colors
    val ink = Color(0xFF0B0C10)
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Box(Modifier.size(216.dp).background(Color.White, RoundedCornerShape(22.dp)).padding(8.dp), contentAlignment = Alignment.Center) {
            when {
                offer != null && !expired -> Image(rememberQrCodePainter(offer.code.encode()), "Pairing code", Modifier.size(200.dp))
                expired -> Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    VText("Code expired", style = vtext(TypeScale.Title17, Weight.Bold), color = ink)
                    VButton("New code", onNewCode, variant = ButtonVariant.Primary, icon = RemixIcons.RefreshLine)
                }
                problem != null -> Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    VText(problem, Modifier.padding(horizontal = 12.dp), vtext(TypeScale.Meta13), ink, align = TextAlign.Center)
                    VButton("Try again", onNewCode, variant = ButtonVariant.Primary, icon = RemixIcons.RefreshLine)
                }
                else -> ThinkingOrb(size = 32.dp, dark = false, label = "Making a code")
            }
        }
        if (offer != null && !expired) Countdown(offer.expiresAtMs)
        if (expired) VText("Codes last 2 minutes, so a photo of your screen is no use later.", Modifier.padding(horizontal = FlowGutter), vtext(TypeScale.Caption), c.textSecondary, align = TextAlign.Center)
    }
}

@Composable
private fun Countdown(expiresAtMs: Long) {
    val c = Vectra.colors
    var now by remember { mutableLongStateOf(Clock.System.now().toEpochMilliseconds()) }
    LaunchedEffect(expiresAtMs) {
        while (true) {
            now = Clock.System.now().toEpochMilliseconds()
            delay(1000)
        }
    }
    val left = ((expiresAtMs - now) / 1000).coerceAtLeast(0)
    val share by animateFloatAsState((expiresAtMs - now).coerceAtLeast(0) / PairingLifetimeMs.toFloat(), tween(1000), label = "codeLeft")
    Column(Modifier.width(216.dp), verticalArrangement = Arrangement.spacedBy(8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.fillMaxWidth().height(4.dp).background(c.borderSubtle, CircleShape)) {
            Box(Modifier.fillMaxWidth(share.coerceIn(0f, 1f)).fillMaxHeight().background(c.accentPrimary, CircleShape))
        }
        VText("New code in ${left / 60}:${(left % 60).toString().padStart(2, '0')}", style = vtext(TypeScale.Caption).tnum(), color = c.textSecondary)
    }
}

/** What came over: each link with its tick, or the orb while it is still fetching. */
@Composable
private fun LinkedRows(graph: AppGraph, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth()) {
        val profile by graph.auth.profile.collectAsStateWithLifecycle()
        val events by graph.scheduleRepository.events.collectAsStateWithLifecycle()
        val moodleStatus by graph.moodleRepository.status.collectAsStateWithLifecycle()
        val moodle by graph.moodleRepository.snapshot.collectAsStateWithLifecycle()
        val neptunCount = events.count { it.source == "neptun" }
        var first = true
        fun sep(): Boolean = (!first).also { first = false }
        if (profile?.hasNeptunLink == true) {
            if (sep()) FlowHairline()
            FlowRow("Neptun timetable", if (neptunCount > 0) "$neptunCount classes this semester" else "Fetching your classes", leading = { FlowIcon(RemixIcons.CalendarLine) }) {
                if (neptunCount > 0) FlowCheck() else ThinkingOrb(size = 20.dp)
            }
        }
        if (profile?.hasMoodleLink == true) {
            if (sep()) FlowHairline()
            val ready = moodle != null && moodleStatus != MoodleStatus.Syncing
            FlowRow(
                "Moodle",
                if (ready) "${moodle?.courses?.size ?: 0} courses, deadlines and grades" else "Fetching your courses",
                leading = { FlowIcon(RemixIcons.BookOpenLine) },
            ) { if (ready) FlowCheck() else ThinkingOrb(size = 20.dp) }
        }
        if (sep()) FlowHairline()
        FlowRow("Your own data", "Tasks, attendance and points", leading = { FlowIcon(RemixIcons.ShieldCheckLine) }) { FlowCheck() }
    }
}

/** "Starting over" asks first: it clears links other devices may still be able to send. */
@Composable
private fun RelinkDialog(open: Boolean, graph: AppGraph, onDismiss: () -> Unit, onDone: () -> Unit) {
    val toaster = LocalToaster.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    VDialog(open, onDismiss, title = "Link again from scratch?") {
        DialogHeader {
            DialogTitle("Link again from scratch?")
            DialogDescription(
                "Only if none of your other devices has Vectra any more. Your saved Neptun and Moodle links are cleared and you link them again here. Classes you added, tasks, attendance and points stay.",
            )
        }
        Row(Modifier.fillMaxWidth().padding(top = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
            VButton("Cancel", onDismiss, variant = ButtonVariant.Ghost)
            VButton("Link again", {
                busy = true
                scope.launchCatching({ graph.vault.reset(); busy = false; onDone() }) {
                    busy = false
                    toaster.error("Couldn't start over", "Check your connection and try again.")
                }
            }, variant = ButtonVariant.Destructive, loading = busy)
        }
    }
}

// ---------------------------------------------------------------- another device: handing the links over

/** Where linking another device is. The sheet is hidden while the camera is up. */
private sealed interface Handover {
    /** A device signed in and waits (the pop-up): who it is and what it gets. */
    data class Ask(val deviceId: String) : Handover
    data object Scanning : Handover
    /** A code was scanned from Settings: what the device gets, then Link. */
    data class Confirm(val request: Pairing.Request) : Handover
    data class Sending(val name: String) : Handover
}

/** A problem worth a dialog rather than a toast. */
private enum class ScanProblem { OtherAccount, CameraDenied }

/**
 * Linking another device from this one: the pop-up when a device of the account signs in
 * ("Link this phone?", PR_02a), the camera, what it gets (PR_02b) and the handover.
 */
@Composable
private fun LinkDeviceSheet(graph: AppGraph, navigator: AppNavigator, target: LinkSheet?) {
    val toaster = LocalToaster.current
    val scope = rememberCoroutineScope()
    val devices by graph.linkedDevices.devices.collectAsStateWithLifecycle()
    var state by remember { mutableStateOf<Handover?>(null) }
    var problem by remember { mutableStateOf<ScanProblem?>(null) }
    var signingOut by remember { mutableStateOf<LinkedDevice?>(null) }
    // The content shown, kept while the sheet slides away.
    var shown by remember { mutableStateOf<Handover?>(null) }

    fun finish() {
        state = null
        navigator.linkSheet = null
    }

    fun send(request: Pairing.Request) {
        state = Handover.Sending(request.deviceName.ifBlank { "The new device" })
        scope.launch {
            try {
                graph.pairing.send(request)
                toaster.success("${request.deviceName.ifBlank { "The new device" }} is linked")
                runSuspendCatching { graph.linkedDevices.refresh() }
                finish()
            } catch (e: PairingException) {
                if (e.problem == PairingProblem.NotLinked) toaster.error("This device isn't linked any more", "Your links were set up again on another device. Link this one from there.")
                else toaster.error(if (e.problem == PairingProblem.Expired) "That code has expired" else "Couldn't link it", "Scan a new code on the new device.")
                finish()
            } catch (_: Throwable) {
                toaster.error("Couldn't link it", "Check your connection and try again.")
                finish()
            }
        }
    }

    /** Opens the camera; [direct] sends as soon as a good code is read (the device was already confirmed). */
    fun scan(direct: Boolean) {
        if (state == Handover.Scanning) return
        state = Handover.Scanning
        scope.launch {
            try {
                when (val result = graph.linking.scanQr()) {
                    is QrScan.Code -> graph.pairing.inspect(result.text).let { if (direct) send(it) else state = Handover.Confirm(it) }
                    QrScan.CameraDenied -> { problem = ScanProblem.CameraDenied; finish() }
                    QrScan.Unavailable -> { toaster.error("Couldn't open the camera"); finish() }
                    QrScan.Cancelled -> finish()
                }
            } catch (e: PairingException) {
                when (e.problem) {
                    PairingProblem.OtherAccount -> problem = ScanProblem.OtherAccount
                    PairingProblem.NotACode -> toaster.error("That isn't a Vectra code", "Open Vectra on the new device and scan the code it shows.")
                    PairingProblem.Expired -> toaster.error("That code has expired", "Tap New code on the new device and scan again.")
                    PairingProblem.NotLinked -> toaster.error("This device isn't linked either")
                }
                finish()
            } catch (_: Throwable) {
                toaster.error("Couldn't read the code", "Check your connection and try again.")
                finish()
            }
        }
    }

    // A new target starts the flow: the pop-up, or the camera straight away.
    LaunchedEffect(target) {
        when (target) {
            is LinkSheet.NewDevice -> {
                dismissNewDevice(graph, target.deviceId)
                graph.notifier.clearNewSignIn(target.deviceId)
                runSuspendCatching { graph.linkedDevices.refresh() }
                when {
                    // A stale or crafted link about this very device: nothing to link or sign out here.
                    target.deviceId == graph.linkedDevices.thisDeviceId() -> finish()
                    target.scan -> scan(direct = true)
                    else -> {
                        state = Handover.Ask(target.deviceId)
                        if (target.signOut) signingOut = graph.linkedDevices.devices.value?.firstOrNull { it.id == target.deviceId }
                    }
                }
            }
            LinkSheet.LinkDevice -> scan(direct = false)
            else -> state = null
        }
    }

    val visible = state is Handover.Ask || state is Handover.Confirm || state is Handover.Sending
    if (visible) shown = state
    val profile by graph.auth.profile.collectAsStateWithLifecycle()
    val moodleSite = graph.moodleRepository.snapshot.collectAsStateWithLifecycle().value?.siteName
    val busy = state is Handover.Sending

    VSheet(
        open = visible,
        onDismiss = { if (!busy) finish() },
        size = SheetSize.Fit,
        floating = true,
        title = "Link a device",
        onExited = { shown = null },
    ) {
        val s = shown ?: return@VSheet
        val askedDevice = (s as? Handover.Ask)?.let { a -> devices.orEmpty().firstOrNull { it.id == a.deviceId } }
        val name = when (s) {
            is Handover.Ask -> askedDevice?.name?.ifBlank { null }
            is Handover.Confirm -> s.request.deviceName.ifBlank { null }
            is Handover.Sending -> s.name
            Handover.Scanning -> null
        }
        FlowNav(null)
        FlowEyebrow(if (s is Handover.Ask) "New sign-in" else "Link a device")
        FlowTitle(
            if (name != null && name.length <= 22) "Link $name?" else "Link this device?",
            if (s is Handover.Ask) "${name ?: "A device"} signed in to your account. Link it to send it:" else "Signed in to your account just now. It gets:",
        )
        var first = true
        if (profile?.hasNeptunLink == true) {
            first = false
            FlowRow("Neptun timetable link", null, leading = { FlowIcon(RemixIcons.CalendarLine) }) { if (s !is Handover.Ask) FlowCheck() }
        }
        if (profile?.hasMoodleLink == true) {
            if (!first) FlowHairline()
            first = false
            FlowRow("Moodle key", moodleSite, leading = { FlowIcon(RemixIcons.BookOpenLine) }) { if (s !is Handover.Ask) FlowCheck() }
        }
        if (first) FlowRow("The key for links you add later", null, leading = { FlowIcon(RemixIcons.Key2Line) })
        Box(Modifier.padding(horizontal = FlowGutter).padding(top = 12.dp)) {
            LockNote("Sealed with a key only ${name ?: "that device"} has. Vectra's server only passes it along.")
        }
        FlowActions(secondary = { VButton(if (s is Handover.Ask) "Not now" else "Cancel", ::finish, Modifier.weight(1f), ButtonVariant.Outline, ButtonSize.Lg, enabled = !busy) }) {
            when (s) {
                is Handover.Ask -> VButton("Scan its code", { scan(direct = true) }, Modifier.weight(1f), ButtonVariant.Primary, ButtonSize.Lg, icon = RemixIcons.QrScanLine)
                is Handover.Confirm -> VButton("Link", { send(s.request) }, Modifier.weight(1f), ButtonVariant.Primary, ButtonSize.Lg)
                else -> VButton("Sending", {}, Modifier.weight(1f), ButtonVariant.Primary, ButtonSize.Lg, loading = true)
            }
        }
        if (s is Handover.Ask) {
            Row(Modifier.fillMaxWidth().padding(bottom = 8.dp).alpha(if (busy) 0f else 1f), horizontalArrangement = Arrangement.Center) {
                SettingsLink("Wasn't you? Sign it out", { askedDevice?.let { signingOut = it } }, enabled = askedDevice != null)
            }
        }
    }

    ProblemDialog(problem, onOpenSettings = { graph.launcher.openAppSettings() }) { problem = null }
    SignOutDialog(signingOut, onDismiss = { signingOut = null }) { d ->
        scope.launch {
            runSuspendCatching { graph.linkedDevices.signOutNow(d.id) }
                .onSuccess { toaster.success("${d.name} is signed out", "If you didn't sign in there, change your password too.") }
                .onFailure { toaster.error("Couldn't sign out ${d.name}", "Check your connection and try again.") }
            signingOut = null
            finish()
        }
    }
}

/** PR_E02 and PR_E03. */
@Composable
private fun ProblemDialog(problem: ScanProblem?, onOpenSettings: () -> Unit, onDismiss: () -> Unit) {
    var shown by remember { mutableStateOf<ScanProblem?>(null) }
    if (problem != null) shown = problem
    val p = shown ?: return
    VDialog(problem != null, onDismiss, onExited = { shown = null }) {
        DialogHeader {
            when (p) {
                ScanProblem.OtherAccount -> {
                    DialogTitle("That code is for another account")
                    DialogDescription("The new device is signed in to a different Vectra account. Sign in to the same account on both.")
                }
                ScanProblem.CameraDenied -> {
                    DialogTitle("Vectra can't use the camera")
                    DialogDescription("It only needs it to read the code on your new device. Turn on Camera for Vectra in Settings, then come back.")
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(top = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
            if (p == ScanProblem.CameraDenied) {
                VButton("Not now", onDismiss, variant = ButtonVariant.Ghost)
                VButton("Open Settings", { onOpenSettings(); onDismiss() }, variant = ButtonVariant.Primary)
            } else {
                VButton("OK", onDismiss, variant = ButtonVariant.Outline)
            }
        }
    }
}

@Composable
private fun SignOutDialog(device: LinkedDevice?, onDismiss: () -> Unit, onConfirm: (LinkedDevice) -> Unit) {
    var shown by remember { mutableStateOf<LinkedDevice?>(null) }
    if (device != null) shown = device
    val d = shown ?: return
    VDialog(device != null, onDismiss, onExited = { shown = null }) {
        DialogHeader {
            DialogTitle("Sign out ${d.name}?")
            DialogDescription("This ends every session, so your other devices will ask you to sign in again too. This one stays signed in. If you didn't sign in there, change your password as well.")
        }
        Row(Modifier.fillMaxWidth().padding(top = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
            VButton("Cancel", onDismiss, variant = ButtonVariant.Ghost)
            VButton("Sign it out", { onConfirm(d) }, variant = ButtonVariant.Destructive)
        }
    }
}
