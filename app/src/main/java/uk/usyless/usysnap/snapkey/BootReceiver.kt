package uk.usyless.usysnap.snapkey

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import uk.usyless.usysnap.UsySnapApp
import uk.usyless.usysnap.data.countUnindexedItems
import uk.usyless.usysnap.system.IndexingReminderScheduler

/**
 * Android 13–17 requires logcat (`READ_LOGS`) to be started while the app is visible in the
 * foreground. After a reboot or app update, show a one-tap notification to resume listening
 * and restore any pending unindexed reminder schedule.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) {
            return
        }
        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val app = context.applicationContext as? UsySnapApp ?: return@launch
                val settings = app.container.settingsRepository.current()
                if (settings.listenerDesired) {
                    SnapKeyListenerService.showResumeNotification(context)
                }
                val items = app.container.timelineDatabase.getAllItems()
                val unindexed = countUnindexedItems(items, settings)
                IndexingReminderScheduler.syncSchedule(
                    context = context,
                    settings = settings,
                    unindexedCount = unindexed,
                    forceReschedule = true,
                )
            } catch (t: Throwable) {
                Log.e("BootReceiver", "Failed handling $action", t)
            } finally {
                pendingResult.finish()
            }
        }
    }
}
