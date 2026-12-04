package dev.southstar21.vectra.navigation

import dev.southstar21.vectra.core.designsystem.components.CardLaunch
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.navigation3.runtime.NavKey
import dev.southstar21.vectra.core.designsystem.icons.RemixIcons
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/** The four tabs of the signed-in app. */
@Serializable
internal sealed interface Route : NavKey {
    @Serializable data object Dashboard : Route
    @Serializable data object Schedule : Route
    @Serializable data object Transit : Route
    @Serializable data object Settings : Route
}

/**
 * Screens pushed over the tabs. [Tabs] is the root of the stack and stands for the
 * tab shell underneath; everything above it slides in from the side.
 */
@Serializable
internal sealed interface Screen : NavKey {
    @Serializable data object Tabs : Screen
    @Serializable data object WeatherRadar : Screen

    // Transit
    @Serializable data object AddTracker : Screen
    @Serializable data object ManageTrackers : Screen
    @Serializable data class EditTracker(val trackerId: String) : Screen
    @Serializable data object NearbyExplorer : Screen
    // Schedule
    /** Add a manual class ([eventId] null) or edit one. */
    @Serializable data class ClassEditor(val eventId: String? = null) : Screen
    /**
     * Add ([itemId] null) or edit a work shift or task; [kind] is a `ScheduleItem.TYPE_*`.
     * [reopen] edits a completed task as not done (un-ticking it hit a clash to acknowledge).
     */
    @Serializable data class ItemEditor(val itemId: String? = null, val kind: String, val reopen: Boolean = false) : Screen
    @Serializable data object NeptunImport : Screen
}

/** A linking sheet (floating, over whatever is showing). */
internal sealed interface LinkSheet {
    /** Link (or re-link) Moodle; [courses] opens straight at the course list. */
    data class Moodle(val courses: Boolean = false) : LinkSheet

    /** On a device that is not linked yet: how to bring the links over, the code, or starting over. */
    data object BringLinks : LinkSheet

    /** Link a new device from this one: the camera first, then what it gets. */
    data object LinkDevice : LinkSheet

    /**
     * Another device ([deviceId]) signed in to the account and waits for its links. [scan] goes
     * straight to the camera (the notification's "Scan its code").
     */
    data class NewDevice(val deviceId: String, val scan: Boolean = false, val signOut: Boolean = false) : LinkSheet
}

/** On a wide window this screen opens as a centred card over the tabs; maps keep the whole window. */
internal val Screen.opensAsCard: Boolean
    get() = when (this) {
        Screen.Tabs, Screen.WeatherRadar, Screen.NearbyExplorer -> false
        else -> true
    }

/**
 * One primary tab. [sfSymbol] is the SF Symbol the iOS system tab bar draws; [holdable] tabs open something when
 * held (the iOS bar then swallows the selection the lift of the finger would deliver).
 */
internal data class NavItem(
    val route: Route,
    val label: String,
    val icon: ImageVector,
    val activeIcon: ImageVector,
    val sfSymbol: String,
    val holdable: Boolean = false,
)

internal val PrimaryNavItems: List<NavItem> = listOf(
    NavItem(Route.Dashboard, "Dashboard", RemixIcons.DashboardLine, RemixIcons.DashboardFill, "square.grid.2x2"),
    NavItem(Route.Schedule, "Schedule", RemixIcons.Calendar2Line, RemixIcons.Calendar2Fill, "calendar"),
    NavItem(Route.Transit, "Transit", RemixIcons.TrainLine, RemixIcons.TrainFill, "tram", holdable = true),
    NavItem(Route.Settings, "Settings", RemixIcons.Settings3Line, RemixIcons.Settings3Fill, "gearshape"),
)

internal val PrimaryRoutes: List<Route> = PrimaryNavItems.map { it.route }

/** The live tracker sheet's subject; [stopId] picks which of a multi-stop tracker's stops shows. */
@Serializable
internal data class LiveTrackerSheet(val trackerId: String, val stopId: String? = null)

/** Tabs whose navbar shows a + actions button. */
internal val ActionRoutes: Set<Route> = setOf(Route.Transit, Route.Schedule)

/**
 * Two levels of navigation:
 * - Tabs: the tab stack holds at most Home plus one tab. Switching between non-home tabs
 *   replaces the top; going Home pops; back from a tab goes Home, then leaves the app.
 * - Screens: a stack pushed over the tabs ([screens], rooted at [Screen.Tabs]).
 */
@Stable
internal class AppNavigator(start: Route = Route.Dashboard, screens: List<Screen> = listOf(Screen.Tabs)) {
    val backStack = mutableStateListOf<Route>().apply {
        add(Route.Dashboard)
        if (start != Route.Dashboard) add(start)
    }

    val screens = mutableStateListOf<Screen>().apply { addAll(screens.ifEmpty { listOf(Screen.Tabs) }) }

    val current: Route get() = backStack.last()

    /**
     * The tracker whose live sheet is open over the tabs. It shows only while no screen is pushed
     * (the full-screen map covers it, and it comes back when that closes).
     */
    var liveTracker by mutableStateOf<LiveTrackerSheet?>(null)
        private set

    fun openLiveTracker(trackerId: String, stopId: String? = null) {
        popToTabs()
        courseHub = null
        liveTracker = LiveTrackerSheet(trackerId, stopId)
    }

    /** The sheet switched to another of the tracker's stops: reopening it keeps that stop. */
    fun showLiveTrackerStop(stopId: String) {
        liveTracker = liveTracker?.copy(stopId = stopId)
    }

    fun closeLiveTracker() {
        liveTracker = null
    }

    /** The weather radar, open over everything (grown out of the dashboard's weather card); null when closed. */
    var radar by mutableStateOf<CardLaunch?>(null)

    /** The nearby map, open over everything (grown out of the Transit tab's map card); null when closed. */
    var nearbyMap by mutableStateOf<CardLaunch?>(null)

    /**
     * The course (by course key) whose Course Hub sheet is open. It floats over whatever is
     * showing, a pushed screen (the class editor) included, and closing it returns there.
     */
    var courseHub by mutableStateOf<String?>(null)
        private set

    fun openCourseHub(courseKey: String) {
        liveTracker = null
        courseHub = courseKey
    }

    fun closeCourseHub() {
        courseHub = null
    }

    private var shownLinkSheet by mutableStateOf<LinkSheet?>(null)

    /** The linking sheet open over everything; null when closed. Opening one closes the live tracker. */
    var linkSheet: LinkSheet?
        get() = shownLinkSheet
        set(value) {
            if (value != null) liveTracker = null
            shownLinkSheet = value
        }

    /** Bumped when the current tab is selected again: its page scrolls back to the top. */
    var reselections by mutableIntStateOf(0)
        private set

    fun navigate(to: Route) {
        popToTabs()
        liveTracker = null
        courseHub = null
        radar = null
        nearbyMap = null
        if (to == current) {
            reselections++
            return
        }
        when {
            to == Route.Dashboard -> while (backStack.size > 1) backStack.removeAt(backStack.lastIndex)
            backStack.size == 1 -> backStack.add(to)
            else -> backStack[backStack.lastIndex] = to
        }
    }

    fun push(screen: Screen) {
        if (screens.last() != screen) screens.add(screen)
    }

    /** Pops the top screen; false when only the tabs are left. */
    fun pop(): Boolean {
        if (screens.size <= 1) return false
        screens.removeAt(screens.lastIndex)
        return true
    }

    /** Replaces the top screen (a flow moving on to its next step). */
    fun replace(screen: Screen) {
        if (screens.size <= 1) push(screen) else screens[screens.lastIndex] = screen
    }

    fun popToTabs() {
        while (screens.size > 1) screens.removeAt(screens.lastIndex)
    }

    /** True when handled in-app; false means the system should leave the app. */
    fun back(): Boolean {
        if (pop()) return true
        if (backStack.size <= 1) return false
        backStack.removeAt(backStack.lastIndex)
        return true
    }

    companion object {
        private val json = Json { ignoreUnknownKeys = true }
        private val screensSerializer = ListSerializer(Screen.serializer())

        /** Survives process death: the tab, the pushed screens and an open Course Hub come back as they were. */
        val Saver: Saver<AppNavigator, List<String>> = Saver(
            save = {
                listOfNotNull(
                    json.encodeToString(Route.serializer(), it.current),
                    json.encodeToString(screensSerializer, it.screens.toList()),
                    it.courseHub,
                )
            },
            restore = { saved ->
                runCatching {
                    AppNavigator(json.decodeFromString(Route.serializer(), saved[0]), json.decodeFromString(screensSerializer, saved[1]))
                        .apply { saved.getOrNull(2)?.let(::openCourseHub) }
                }.getOrElse { AppNavigator() }
            },
        )
    }
}

internal val LocalNavigator = staticCompositionLocalOf<AppNavigator> { error("AppNavigator missing") }
