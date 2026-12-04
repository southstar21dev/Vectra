package dev.southstar21.vectra.platform

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Looper
import android.provider.Settings
import androidx.core.content.ContextCompat
import dev.southstar21.vectra.core.platform.Connectivity
import dev.southstar21.vectra.core.platform.GeoFix
import dev.southstar21.vectra.core.platform.GeoPermission
import dev.southstar21.vectra.core.platform.Launcher
import dev.southstar21.vectra.core.platform.LocationProvider
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

class AndroidConnectivity(context: Context) : Connectivity {
    private val cm = context.getSystemService(ConnectivityManager::class.java)
    private val state = MutableStateFlow(isConnected())
    override val online: StateFlow<Boolean> = state

    init {
        // The default network's callback: onLost means no network is left. activeNetwork can't
        // tell inside onLost, it still names the network being lost.
        cm.registerDefaultNetworkCallback(
            object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) { state.value = true }
                override fun onLost(network: Network) { state.value = false }
            },
        )
    }

    private fun isConnected(): Boolean =
        cm.getNetworkCapabilities(cm.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
}

class AndroidLocationProvider(private val context: Context) : LocationProvider {
    private val lm = context.getSystemService(LocationManager::class.java)

    private fun granted(p: String) = ContextCompat.checkSelfPermission(context, p) == PackageManager.PERMISSION_GRANTED

    override fun permission(): GeoPermission = when {
        granted(Manifest.permission.ACCESS_FINE_LOCATION) || granted(Manifest.permission.ACCESS_COARSE_LOCATION) -> GeoPermission.Granted
        else -> GeoPermission.Prompt
    }

    private fun watchProvider(): String = when {
        lm.isProviderEnabled(LocationManager.FUSED_PROVIDER) -> LocationManager.FUSED_PROVIDER
        lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER) -> LocationManager.NETWORK_PROVIDER
        else -> LocationManager.GPS_PROVIDER
    }

    private fun Location.toFix() = GeoFix(
        lat = latitude,
        lon = longitude,
        accuracy = accuracy.toDouble(),
        heading = if (hasBearing()) bearing.toDouble() else null,
        speed = if (hasSpeed()) speed.toDouble() else null,
        timeMs = time,
    )

    private fun enabledProviders(): List<String> =
        listOf(LocationManager.FUSED_PROVIDER, LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
            .filter { runCatching { lm.isProviderEnabled(it) }.getOrDefault(false) }

    @SuppressLint("MissingPermission")
    private fun freshestKnown(maxAgeMs: Long): Location? = enabledProviders()
        .mapNotNull { runCatching { lm.getLastKnownLocation(it) }.getOrNull() }
        .filter { System.currentTimeMillis() - it.time <= maxAgeMs }
        .maxByOrNull { it.time }

    /**
     * getCurrentPosition({ maximumAge: 30s, timeout: 10s }): a recent cached fix wins;
     * otherwise every enabled provider is asked at once and the first answer is used.
     * On timeout a fix up to 30 minutes old (the stored-location window) still beats
     * no location at all.
     */
    @SuppressLint("MissingPermission")
    override suspend fun current(): GeoFix {
        if (permission() != GeoPermission.Granted) throw SecurityException("User denied Geolocation")
        freshestKnown(30_000)?.let { return it.toFix() }
        val providers = enabledProviders().ifEmpty { throw IllegalStateException("Position unavailable") }
        val fix = withTimeoutOrNull(10_000) {
            suspendCancellableCoroutine { cont ->
                val signal = CancellationSignal()
                // Pre-Android-11 single updates have no signal: keep the listeners so none outlives the call.
                val legacy = mutableListOf<LocationListener>()
                fun release() = legacy.forEach { runCatching { lm.removeUpdates(it) } }
                cont.invokeOnCancellation { signal.cancel(); release() }
                providers.forEach { p ->
                    if (Build.VERSION.SDK_INT >= 30) {
                        lm.getCurrentLocation(p, signal, context.mainExecutor) { loc ->
                            if (loc != null && cont.isActive) { signal.cancel(); cont.resume(loc.toFix()) }
                        }
                    } else {
                        val listener = FixListener { loc ->
                            if (cont.isActive) { cont.resume(loc.toFix()); release() }
                        }
                        legacy += listener
                        @Suppress("DEPRECATION")
                        lm.requestSingleUpdate(p, listener, Looper.getMainLooper())
                    }
                }
            }
        }
        return fix ?: freshestKnown(30 * 60_000)?.toFix() ?: throw IllegalStateException("Location timed out")
    }

    @SuppressLint("MissingPermission")
    override fun watch(): Flow<GeoFix> = callbackFlow {
        if (permission() != GeoPermission.Granted) {
            close(SecurityException("User denied Geolocation"))
            return@callbackFlow
        }
        val listener = FixListener { trySend(it.toFix()) }
        // No distance filter: a stationary phone must keep reporting, or the watchdog sees a lost fix.
        lm.requestLocationUpdates(watchProvider(), 5_000L, 0f, listener, Looper.getMainLooper())
        awaitClose { lm.removeUpdates(listener) }
    }
}

/**
 * A [LocationListener] with every callback implemented. Before Android 11 the status and provider
 * callbacks are abstract in the framework, so a lambda listener crashes with AbstractMethodError
 * as soon as the user switches a provider off while a request is running.
 */
private class FixListener(private val onFix: (Location) -> Unit) : LocationListener {
    override fun onLocationChanged(location: Location) = onFix(location)

    @Deprecated("Deprecated in Java")
    @Suppress("DEPRECATION")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit

    override fun onProviderEnabled(provider: String) = Unit

    override fun onProviderDisabled(provider: String) = Unit
}

class AndroidLauncher(private val context: Context) : Launcher {
    override fun openUrl(url: String) {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    override fun openAppSettings() {
        context.startActivity(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }

    /** Under the cache folder the app's FileProvider shares (res/xml/shared_files.xml). */
    override fun fileCacheDir(): String = java.io.File(context.cacheDir, "opened-files").absolutePath

    /**
     * The file goes to the app the phone uses for its type, or Android asks which one ("Open
     * with"), through a content link that only the chosen app can read, for as long as it has it.
     */
    override fun openFile(path: String, mimeType: String): Boolean {
        val file = java.io.File(path)
        val uri = runCatching { androidx.core.content.FileProvider.getUriForFile(context, "${context.packageName}.files", file) }.getOrNull() ?: return false
        val type = mimeType.ifBlank { null }
            ?: android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension.lowercase())
            ?: "application/octet-stream"
        val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, type)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            context.startActivity(intent)
            true
        } catch (_: android.content.ActivityNotFoundException) {
            false
        }
    }
}
