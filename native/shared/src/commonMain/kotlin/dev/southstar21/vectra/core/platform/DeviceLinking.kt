package dev.southstar21.vectra.core.platform

/** What a QR scan came back with. */
sealed interface QrScan {
    data class Code(val text: String) : QrScan
    data object Cancelled : QrScan
    /** The camera is off for Vectra (iOS asks; the Android scanner needs no permission). */
    data object CameraDenied : QrScan
    data object Unavailable : QrScan
}

/**
 * The platform side of linking: this device's name for the linked-devices list, the QR scanner
 * that reads another device's pairing code, and the in-app browser a Moodle university sign-in
 * runs in (it must hand back the `moodlemobile://` redirect to Vectra, not to the Moodle app).
 */
interface DeviceLinking {
    /** A name the owner recognises, e.g. "Galaxy S26 Ultra" or "iPad". */
    val deviceName: String

    /** `android`, `ios` or `mac`. */
    val devicePlatform: String

    suspend fun scanQr(): QrScan

    /**
     * Opens [url] in a browser this app controls and returns the first URL with [callbackScheme]
     * it is sent to, or null when the user closed it.
     */
    suspend fun browserSignIn(url: String, callbackScheme: String): String?

    /** Forgets the sign-ins [browserSignIn] left in the app's own browser, so the next one starts signed out. */
    suspend fun forgetBrowserSignIns() {}
}

/** For tests and previews. */
internal object NoDeviceLinking : DeviceLinking {
    override val deviceName = "This device"
    override val devicePlatform = "android"
    override suspend fun scanQr(): QrScan = QrScan.Unavailable
    override suspend fun browserSignIn(url: String, callbackScheme: String): String? = null
}
