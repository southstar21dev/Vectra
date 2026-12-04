package dev.southstar21.vectra.platform

import dev.southstar21.vectra.core.platform.PushRegistrar
import dev.southstar21.vectra.core.platform.PushToken
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import platform.Foundation.NSBundle
import kotlin.concurrent.Volatile

/**
 * APNs registration. The Swift app delegate registers at launch and hands the device token in
 * through [setToken]; until it does (or when registration fails, as in sideloaded builds without
 * the push entitlement) there is no token and the server sends nothing here.
 */
object IosPush : PushRegistrar {
    override val isConfigured = true

    @Volatile private var current: PushToken? = null

    private val ticks = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    override val changes: SharedFlow<Unit> get() = ticks

    /**
     * [hex] is the device token; [sandbox] is true for builds run from Xcode (development APNs),
     * false for TestFlight and the App Store.
     */
    fun setToken(hex: String, sandbox: Boolean) {
        val topic = NSBundle.mainBundle.bundleIdentifier ?: return
        val token = PushToken(hex, kind = if (sandbox) "apns_sandbox" else "apns", topic = topic)
        if (token == current) return
        current = token
        ticks.tryEmit(Unit)
    }

    override suspend fun token(): PushToken? = current
}
