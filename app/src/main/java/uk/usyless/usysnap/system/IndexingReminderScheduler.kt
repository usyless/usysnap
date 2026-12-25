package uk.usyless.usysnap.system

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import uk.usyless.usysnap.R
import uk.usyless.usysnap.data.AppSettings
import uk.usyless.usysnap.ui.MainActivity
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * Zero-idle-drain periodic reminder scheduler for unindexed Timeline items.
 *
 * Uses non-waking inexact [AlarmManager.RTC] windows (never `RTC_WAKEUP`, zero wake locks,
 * zero background polling). When 0 unindexed entries exist or reminders are disabled, the alarm
 * is cancelled completely so Android performs zero background work.
 */
object IndexingReminderScheduler {

    const val CHANNEL_INDEX_REMINDER = "usysnap_index_reminder"
    const val NOTIFICATION_ID_INDEX_REMINDER = 1004
    private const val REQUEST_CODE_ALARM = 4001
    private const val REQUEST_CODE_OPEN_TIMELINE = 4002
    private const val ALARM_WINDOW_MS = 15L * 60_000L

    fun ensureChannel(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_INDEX_REMINDER,
                "Indexing Reminders",
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = "Periodic reminder when unindexed captures are waiting (respects your active hours)."
            },
        )
    }

    /**
     * Returns true when [hour] (0..23) falls inside the configured `[startHour, endHour)` gate.
     * - `startHour == endHour`: always allowed (24 hours).
     * - `startHour < endHour`: daytime window (e.g. 9..21 allows 09:00–20:59).
     * - `startHour > endHour`: wraps past midnight (e.g. default 12..0 allows 12:00–23:59; 22..6 allows 22:00–05:59).
     */
    fun isWithinAllowedHours(hour: Int, startHour: Int, endHour: Int): Boolean {
        val h = hour.coerceIn(0, 23)
        val s = startHour.coerceIn(0, 23)
        val e = endHour.coerceIn(0, 23)
        return when {
            s == e -> true
            s < e -> h in s until e
            else -> h >= s || h < e
        }
    }

    /**
     * Computes the next epoch timestamp `>= now + intervalHours` that falls inside `[startHour, endHour)`.
     * Never schedules useless triggers during quiet hours.
     */
    fun computeNextTriggerEpochMs(
        nowEpochMs: Long,
        intervalHours: Int,
        startHour: Int,
        endHour: Int,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): Long {
        val safeInterval = intervalHours.coerceIn(1, 24)
        val s = startHour.coerceIn(0, 23)
        val e = endHour.coerceIn(0, 23)
        val candidateMs = nowEpochMs + safeInterval * 3_600_000L
        val candidateDt = Instant.ofEpochMilli(candidateMs).atZone(zoneId).toLocalDateTime()

        if (isWithinAllowedHours(candidateDt.hour, s, e)) {
            return candidateMs
        }

        // Advance to the next occurrence of startHour:00:00 strictly after candidateDt
        val candidateDate: LocalDate = candidateDt.toLocalDate()
        val sameDayStart = LocalDateTime.of(candidateDate, java.time.LocalTime.of(s, 0))
        val nextWindowStart = if (candidateDt.isBefore(sameDayStart)) {
            sameDayStart
        } else {
            sameDayStart.plusDays(1)
        }
        return nextWindowStart.atZone(zoneId).toInstant().toEpochMilli()
    }

    fun syncSchedule(
        context: Context,
        settings: AppSettings,
        unindexedCount: Int,
        forceReschedule: Boolean = false,
    ) {
        val am = context.getSystemService(AlarmManager::class.java) ?: return
        val nm = context.getSystemService(NotificationManager::class.java)

        if (unindexedCount <= 0) {
            nm?.cancel(NOTIFICATION_ID_INDEX_REMINDER)
            cancelAlarm(context, am)
            return
        }

        if (!settings.indexingReminderEnabled) {
            cancelAlarm(context, am)
            return
        }

        // If an alarm is already pending and settings weren't changed, keep the existing timer
        if (!forceReschedule && hasPendingAlarm(context)) {
            return
        }

        val nextTriggerMs = computeNextTriggerEpochMs(
            nowEpochMs = System.currentTimeMillis(),
            intervalHours = settings.indexingReminderIntervalHours,
            startHour = settings.indexingReminderStartHour,
            endHour = settings.indexingReminderEndHour,
        )
        val pi = buildAlarmPendingIntent(context, PendingIntent.FLAG_UPDATE_CURRENT) ?: return
        try {
            am.setWindow(
                AlarmManager.RTC,
                nextTriggerMs,
                ALARM_WINDOW_MS,
                pi,
            )
        } catch (_: SecurityException) {
            am.set(AlarmManager.RTC, nextTriggerMs, pi)
        }
    }

    fun isReminderNotificationActive(context: Context): Boolean {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return false
        return runCatching {
            nm.activeNotifications.any { it.id == NOTIFICATION_ID_INDEX_REMINDER }
        }.getOrDefault(false)
    }

    fun showReminderNotificationIfAbsent(
        context: Context,
        unindexedCount: Int,
    ): Boolean {
        if (unindexedCount <= 0) return false
        if (isReminderNotificationActive(context)) {
            // User hasn't swiped away or tapped the existing reminder — do not re-send!
            return false
        }
        ensureChannel(context)
        val nm = context.getSystemService(NotificationManager::class.java) ?: return false

        val openIntent = Intent(context, MainActivity::class.java).apply {
            putExtra(MainActivity.EXTRA_OPEN_TIMELINE, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        val pi = PendingIntent.getActivity(
            context,
            REQUEST_CODE_OPEN_TIMELINE,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val title = if (unindexedCount == 1) {
            "1 capture waiting to be indexed"
        } else {
            "$unindexedCount captures waiting to be indexed"
        }

        val notif = Notification.Builder(context, CHANNEL_INDEX_REMINDER)
            .setSmallIcon(R.drawable.ic_stat_snap)
            .setContentTitle(title)
            .setContentText("Open UsySnap Mind Timeline to index with Gemma 4 & EmbeddingGemma 2.")
            .setContentIntent(pi)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .build()

        return runCatching {
            nm.notify(NOTIFICATION_ID_INDEX_REMINDER, notif)
            true
        }.getOrDefault(false)
    }

    fun cancelReminderNotification(context: Context) {
        context.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID_INDEX_REMINDER)
    }

    private fun cancelAlarm(context: Context, am: AlarmManager) {
        val existing = buildAlarmPendingIntent(context, PendingIntent.FLAG_NO_CREATE) ?: return
        am.cancel(existing)
        existing.cancel()
    }

    private fun hasPendingAlarm(context: Context): Boolean =
        buildAlarmPendingIntent(context, PendingIntent.FLAG_NO_CREATE) != null

    private fun buildAlarmPendingIntent(context: Context, flags: Int): PendingIntent? {
        val intent = Intent(context, IndexingReminderReceiver::class.java).apply {
            action = IndexingReminderReceiver.ACTION_CHECK_UNINDEXED
        }
        return PendingIntent.getBroadcast(
            context,
            REQUEST_CODE_ALARM,
            intent,
            PendingIntent.FLAG_IMMUTABLE or flags,
        )
    }

    fun formatHourLabel(hour: Int): String {
        val h = hour.coerceIn(0, 23)
        return "%02d:00".format(h)
    }
}
