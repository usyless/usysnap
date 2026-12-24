package uk.usyless.usysnap.ui

import android.Manifest
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import uk.usyless.usysnap.ui.theme.UsySnapTheme

class MainActivity : ComponentActivity() {

    private val viewModel: MainViewModel by viewModels()

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { results ->
        viewModel.refreshSystemState()
        // If microphone permission was just granted while listener is running, restart it from
        // foreground so it acquires FOREGROUND_SERVICE_TYPE_MICROPHONE WIU capability.
        if (results[Manifest.permission.RECORD_AUDIO] == true && viewModel.listenerStatus.value.isRunning) {
            viewModel.restartListener()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        handleLaunchIntent(intent)

        setContent {
            UsySnapTheme {
                UsySnapRoot(
                    viewModel = viewModel,
                    onRequestAudioPermission = {
                        permissionLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
                    },
                    onRequestNotificationPermission = {
                        permissionLauncher.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
                    },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleLaunchIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        viewModel.refreshSystemState()
    }

    private fun handleLaunchIntent(intent: Intent?) {
        if (intent?.getBooleanExtra(EXTRA_START_LISTENER, false) == true) {
            intent.removeExtra(EXTRA_START_LISTENER)
            viewModel.startListener()
        }
    }

    companion object {
        const val EXTRA_START_LISTENER = "uk.usyless.usysnap.extra.START_LISTENER"
    }
}
