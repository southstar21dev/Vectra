package dev.southstar21.vectra.platform

import android.Manifest
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import dev.southstar21.vectra.core.network.VectraJson
import dev.southstar21.vectra.core.platform.Notifier
import dev.southstar21.vectra.core.platform.ReminderChannel
import dev.southstar21.vectra.core.platform.ScheduledNotification

/**
 * Posts system notifications; taps open the app at `url`. Reminders are exact alarms that wake
 * [ReminderReceiver], which fills in live departures before posting them.
 */
class AndroidNotifier(private val context: Context, private val smallIcon: Int, private val launchActivity: Class<*>) : Notifier {
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val alarms = context.getSystemService(AlarmManager::class.java)
    private val store = context.getSharedPreferences("vectra.reminders", Context.MODE_PRIVATE)

    init {
        manager.createNotificationChannels(
            listOf(
                NotificationChannel(CHANNEL, "Vectra", NotificationManager.IMPORTANCE_DEFAULT).apply {
                    vibrationPattern = longArrayOf(0, 100, 50, 100)
                },
                NotificationChannel(CHANNEL_CLASSES, "Class reminders", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "Your next class and its room"
                    vibrationPattern = longArrayOf(0, 100, 50, 100)
                },
                NotificationChannel(CHANNEL_COMMUTE, "Commute", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "Departures of your line to uni and back home"
                    vibrationPattern = longArrayOf(0, 100, 50, 100)
                },
                NotificationChannel(CHANNEL_DEADLINES, "Moodle deadlines", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "A day and two hours before something is due"
                    vibrationPattern = longArrayOf(0, 100, 50, 100)
                },
                NotificationChannel(CHANNEL_SIGN_INS, "New sign-ins", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "A new device signed in to your account"
                    vibrationPattern = longArrayOf(0, 100, 50, 100)
                },
            ),
        )
        ReminderRuntime.notifier = this
    }

    override fun permissionGranted(): Boolean =
        (Build.VERSION.SDK_INT < 33 || ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) &&
            NotificationManagerCompat.from(context).areNotificationsEnabled()

    override fun show(title: String, body: String, url: String?, tag: String?): Boolean {
        if (!permissionGranted()) return false
        val n = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(smallIcon)
            .setContentTitle(title)
            .setContentText(body)
            .setAutoCancel(true)
            .setContentIntent(openApp(url, (tag ?: title).hashCode()))
            .build()
        @Suppress("MissingPermission")
        NotificationManagerCompat.from(context).notify(tag ?: title, 0, n)
        return true
    }

    /**
     * A device of the account signed in and waits for its links (a push from the server). Tapping
     * opens "Link this phone?", the actions go straight to the camera or to signing it out.
     */
    fun postNewSignIn(deviceId: String, title: String, body: String, url: String) {
        if (!permissionGranted()) return
        val code = deviceId.hashCode()
        val sep = if ('?' in url) '&' else '?'
        val n = NotificationCompat.Builder(context, CHANNEL_SIGN_INS)
            .setSmallIcon(smallIcon)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setCategory(NotificationCompat.CATEGORY_RECOMMENDATION)
            .setAutoCancel(true)
            .setContentIntent(openApp(url, code))
            .addAction(0, "Scan its code", openApp("$url${sep}scan=1", code + 1))
            .addAction(0, "Wasn't me", openApp("$url${sep}signout=1", code + 2))
            .build()
        @Suppress("MissingPermission")
        NotificationManagerCompat.from(context).notify(newSignInTag(deviceId), 0, n)
    }

    // Its action buttons, unlike a tap on the notification itself, leave it in the shade.
    override fun clearNewSignIn(deviceId: String) = NotificationManagerCompat.from(context).cancel(newSignInTag(deviceId), 0)

    // ---- reminders --------------------------------------------------------------

    override val resolvesAtFireTime: Boolean get() = true

    override fun replaceScheduled(notifications: List<ScheduledNotification>) {
        val previous = store.getStringSet(KEY_IDS, emptySet()).orEmpty()
        previous.forEach(::cancelAlarm)
        // A refresh of a shown reminder survives a replan; only signing out (an empty plan) drops them.
        if (notifications.isEmpty()) previous.forEach { cancelAlarm(it, refresh = true) }
        notifications.forEach(::setAlarm)
        store.edit().putStringSet(KEY_IDS, notifications.map { it.id }.toSet()).apply()
    }

    override fun scheduleReplan(atMs: Long?) {
        val intent = Intent(context, ReminderReceiver::class.java)
            .setAction(ReminderReceiver.ACTION_REPLAN)
            .setData(Uri.parse("vectra-reminder://replan"))
        if (atMs == null) {
            PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_NO_CREATE)?.let {
                alarms.cancel(it)
                it.cancel()
            }
            return
        }
        val pending = PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        // Inexact is plenty: it only has to start the process some time today.
        alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMs, pending)
    }

    /** [refresh] > 0 re-posts an already shown commute reminder with fresh departures, quietly. */
    internal fun setAlarm(n: ScheduledNotification, refresh: Int = 0, atMs: Long = n.atMs) {
        val intent = alarmIntent(context, n.id, refresh > 0)
            .putExtra(EXTRA_PAYLOAD, VectraJson.encodeToString(ScheduledNotification.serializer(), n))
            .putExtra(ReminderReceiver.EXTRA_REFRESH, refresh)
        val pending = PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        // Exact where allowed (USE_EXACT_ALARM from Android 13); otherwise the system may run it a few minutes late.
        if (Build.VERSION.SDK_INT >= 31 && !alarms.canScheduleExactAlarms()) {
            alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMs, pending)
        } else {
            alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMs, pending)
        }
    }

    internal fun cancelAlarm(id: String, refresh: Boolean = false) {
        PendingIntent.getBroadcast(context, 0, alarmIntent(context, id, refresh), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_NO_CREATE)?.let {
            alarms.cancel(it)
            it.cancel()
        }
    }

    /**
     * Posts a fired reminder. Each channel keeps one notification that the next replaces, so the
     * shade never fills up with old rooms; it disappears once its class has started.
     */
    internal fun post(n: ScheduledNotification, body: String, silent: Boolean) {
        if (!permissionGranted()) return
        val channel = channelOf(n)
        val builder = NotificationCompat.Builder(context, channel)
            .setSmallIcon(smallIcon)
            .setContentTitle(n.title)
            .setContentText(body.lineSequence().firstOrNull { it.isNotBlank() } ?: body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setOnlyAlertOnce(silent)
            .setContentIntent(openApp(n.url, n.id.hashCode()))
            .setDeleteIntent(
                PendingIntent.getBroadcast(
                    context, 0,
                    Intent(context, ReminderReceiver::class.java).setAction(ReminderReceiver.ACTION_DISMISS)
                        .setData(Uri.parse("vectra-reminder://dismiss/${Uri.encode(n.id)}")),
                    PendingIntent.FLAG_IMMUTABLE,
                ),
            )
        if (silent) builder.setSilent(true)
        n.expiresAtMs?.let { builder.setTimeoutAfter((it - System.currentTimeMillis()).coerceAtLeast(60_000)) }
        @Suppress("MissingPermission")
        NotificationManagerCompat.from(context).notify(channel, 0, builder.build())
    }

    /** Whether [n]'s reminder is still in the shade (tapping it auto-cancels it, swiping dismisses it). */
    internal fun isShowing(n: ScheduledNotification): Boolean {
        val channel = channelOf(n)
        return manager.activeNotifications.any { it.tag == channel && it.id == 0 }
    }

    private fun openApp(url: String?, requestCode: Int): PendingIntent {
        val intent = Intent(context, launchActivity).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            if (url != null) putExtra(EXTRA_URL, url)
        }
        return PendingIntent.getActivity(context, requestCode, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    companion object {
        const val CHANNEL = "vectra"
        const val CHANNEL_CLASSES = "class_reminders"
        const val CHANNEL_COMMUTE = "commute"
        const val CHANNEL_DEADLINES = "moodle_deadlines"
        const val CHANNEL_SIGN_INS = "new_sign_ins"

        private fun channelOf(n: ScheduledNotification) = when (n.channel) {
            ReminderChannel.Commute -> CHANNEL_COMMUTE
            ReminderChannel.Deadlines -> CHANNEL_DEADLINES
            ReminderChannel.Classes -> CHANNEL_CLASSES
        }
        const val EXTRA_URL = "vectra.url"
        internal const val EXTRA_PAYLOAD = "vectra.reminder"
        private const val KEY_IDS = "scheduled_ids"
    }
}

private fun newSignInTag(deviceId: String) = "new_device_$deviceId"

/**
 * One intent per id: the data URI makes them distinct PendingIntents. The per-minute [refresh] of a
 * shown reminder has its own identity, so a replan that cancels the reminder's alarm keeps it.
 */
private fun alarmIntent(context: Context, id: String, refresh: Boolean = false) = Intent(context, ReminderReceiver::class.java)
    .setAction(ReminderReceiver.ACTION_FIRE)
    .setData(Uri.parse("vectra-reminder://${if (refresh) "refresh" else "fire"}/${Uri.encode(id)}"))
