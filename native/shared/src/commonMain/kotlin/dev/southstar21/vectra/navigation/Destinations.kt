package dev.southstar21.vectra.navigation

import androidx.compose.runtime.Composable
import dev.southstar21.vectra.AppGraph
import dev.southstar21.vectra.features.dashboard.DashboardScreen
import dev.southstar21.vectra.features.schedule.NeptunSettings
import dev.southstar21.vectra.features.schedule.neptunDangerRows
import dev.southstar21.vectra.features.schedule.ScheduleScreen
import dev.southstar21.vectra.features.settings.SettingsScreen
import dev.southstar21.vectra.features.transit.TransitScreen
import dev.southstar21.vectra.features.transit.nearby.NearbyExplorerScreen
import dev.southstar21.vectra.features.transit.trackers.AddTrackerScreen
import dev.southstar21.vectra.features.transit.trackers.EditTrackerScreen
import dev.southstar21.vectra.features.transit.trackers.ManageTrackersScreen
import dev.southstar21.vectra.features.weather.LocationSettingRow
import dev.southstar21.vectra.features.weather.WeatherRadarScreen
// Schedule & course hub
import dev.southstar21.vectra.features.coursetracker.CourseHubPane
import dev.southstar21.vectra.features.schedule.ClassEditorScreen
import dev.southstar21.vectra.features.schedule.ItemEditorScreen
import dev.southstar21.vectra.features.schedule.NeptunImportScreen
// Linking and Moodle
import dev.southstar21.vectra.features.linking.LinkedDevicesSection
import dev.southstar21.vectra.features.moodle.MoodleSettings
import dev.southstar21.vectra.features.moodle.moodleDangerRows

/** The page shown for each tab. */
@Composable
internal fun TabPage(graph: AppGraph, route: Route) {
    when (route) {
        Route.Dashboard -> DashboardScreen(graph)
        Route.Schedule -> ScheduleScreen(graph.scheduleRepository, graph.courseTrackerHooks) { courseKey, onClose ->
            CourseHubPane(graph.courseTrackerRepository, graph.scheduleRepository, graph.connectivity, courseKey, onClose)
        }
        Route.Transit -> TransitScreen(graph.transitRepository, graph.deviceLocation, graph.kv)
        Route.Settings -> SettingsScreen(
            graph,
            neptunSection = { NeptunSettings(graph.scheduleRepository, graph.auth) },
            moodleSection = { MoodleSettings(graph) },
            devicesSection = { LinkedDevicesSection(graph) },
            locationRow = { LocationSettingRow(graph.weatherRepository) },
            neptunDangerRows = neptunDangerRows(graph.scheduleRepository, graph.auth) + moodleDangerRows(graph),
            setupItems = { scrollTo -> rememberSetupItems(graph, scrollTo) },
        )
    }
}

/** The content of each pushed screen. */
@Composable
internal fun PushedScreen(graph: AppGraph, navigator: AppNavigator, screen: Screen) {
    val back = { navigator.pop(); Unit }
    when (screen) {
        Screen.Tabs -> Unit
        Screen.WeatherRadar -> WeatherRadarScreen(graph.weatherRepository, onBack = back)

        // Transit. A screen whose tracker was deleted pops itself; only while it is still
        // on top, so a screen animating out can never pop the one under it.
        Screen.AddTracker -> AddTrackerScreen(graph.transitRepository, onBack = back)
        Screen.ManageTrackers -> ManageTrackersScreen(graph.transitRepository, onBack = back)
        is Screen.EditTracker -> EditTrackerScreen(graph.transitRepository, screen.trackerId, onBack = { popIfTop(navigator, screen) })
        Screen.NearbyExplorer -> NearbyExplorerScreen(graph.transitRepository, graph.deviceLocation, graph.auth, onBack = back)
        // Schedule
        is Screen.ClassEditor -> ClassEditorScreen(graph.scheduleRepository, graph.courseTrackerHooks, screen.eventId, onBack = back)
        is Screen.ItemEditor -> ItemEditorScreen(graph.scheduleRepository, screen.itemId, screen.kind, screen.reopen, onBack = back)
        Screen.NeptunImport -> NeptunImportScreen(graph.scheduleRepository, graph.auth, onBack = back)
        // Linking and Moodle
    }
}

private fun popIfTop(navigator: AppNavigator, screen: Screen) {
    if (navigator.screens.lastOrNull() == screen) navigator.pop()
}
