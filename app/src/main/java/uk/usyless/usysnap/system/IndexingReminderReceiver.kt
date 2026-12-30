package uk.usyless.usysnap.system

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import uk.usyless.usysnap.UsySnapApp
import uk.usyless.usysnap.data.countUnindexedItems
import java.time.Instant
import java.time.ZoneId

/**
 * Triggered periodically (~every 4 hours by default) by [IndexingReminderScheduler] to check if
 * unindexed captures exist within the user's allowed hours, without loading `:ai` or duplicating
 * an already-visible reminder notification.
 */
class IndexingReminderReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_CHECK_UNINDEXED) return
        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val app = context.applicationContext as? UsySnapApp ?: return@launch
                val container = app.container
                val settings = container.settingsRepository.current()
                val items = container.timelineDatabase.getAllItems()
                val unindexedCount = countUnindexedItems(items, settings)

                if (!settings.indexingReminderEnabled ||
                    unindexedCount <= 0 ||
                    !IndexingReminderScheduler.hasConfiguredModel(settings)
                ) {
                    IndexingReminderScheduler.syncSchedule(
                        context = context,
                        settings = settings,
                        unindexedCount = unindexedCount,
                        forceReschedule = true,
                    )
                    return@launch
                }

                val isIndexingNow = container.aiWorkerClient.indexingState.value.isRunning
                val currentHour = Instant.now().atZone(ZoneId.systemDefault()).hour
                val allowedNow = IndexingReminderScheduler.isWithinAllowedHours(
                    hour = currentHour,
                    startHour = settings.indexingReminderStartHour,
                    endHour = settings.indexingReminderEndHour,
                )

                if (!isIndexingNow && allowedNow) {
                    IndexingReminderScheduler.showReminderNotificationIfAbsent(
                        context = context,
                        unindexedCount = unindexedCount,
                    )
                }

                // Arm the next ~4-hour check inside the allowed hour gate
                IndexingReminderScheduler.syncSchedule(
                    context = context,
                    settings = settings,
                    unindexedCount = unindexedCount,
                    forceReschedule = true,
                )
            } catch (t: Throwable) {
                Log.e(TAG, "Failed checking unindexed reminder", t)
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        private const val TAG = "IndexingReminderRcvr"
        const val ACTION_CHECK_UNINDEXED = "uk.usyless.usysnap.action.CHECK_UNINDEXED_REMINDER"
    }
}
