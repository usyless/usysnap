package uk.usyless.usysnap.snapkey

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import uk.usyless.usysnap.UsySnapApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Android 13–17 requires logcat (`READ_LOGS`) to be started while the app is visible in the
 * foreground. After a reboot or app update, show a one-tap notification to resume listening.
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
                if (app.container.settingsRepository.current().listenerDesired) {
                    SnapKeyListenerService.showResumeNotification(context)
                }
            } finally {
                pendingResult.finish()
            }
        }
    }
}
