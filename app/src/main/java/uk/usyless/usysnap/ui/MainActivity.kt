package uk.usyless.usysnap.ui

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import uk.usyless.usysnap.ai.ModelSlot
import uk.usyless.usysnap.ui.theme.UsySnapTheme

class MainActivity : ComponentActivity() {

    private val viewModel: MainViewModel by viewModels()

    private var pendingModelSlot: ModelSlot? = null

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { results ->
        viewModel.refreshSystemState()
        if (results[Manifest.permission.RECORD_AUDIO] == true && viewModel.listenerStatus.value.isRunning) {
            viewModel.restartListener()
        }
    }

    private val modelPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        val slot = pendingModelSlot
        pendingModelSlot = null
        if (uri != null && slot != null) {
            viewModel.importModelFromUri(uri, slot)
        }
    }

    private val trashScreenshotLauncher = registerForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult(),
    ) { result ->
        viewModel.onTrashRequestResult(result.resultCode == Activity.RESULT_OK)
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
                    onRequestPhotosPermission = {
                        permissionLauncher.launch(arrayOf(Manifest.permission.READ_MEDIA_IMAGES))
                    },
                    onRequestNotificationPermission = {
                        permissionLauncher.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
                    },
                    onPickModelFile = { slot ->
                        pendingModelSlot = slot
                        modelPickerLauncher.launch(arrayOf("*/*"))
                    },
                    onRequestTrashScreenshots = { items ->
                        val request = viewModel.prepareTrashScreenshotsRequest(items)
                        if (request != null) {
                            trashScreenshotLauncher.launch(request)
                        }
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

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations) {
            ThumbnailLoader.clearAll()
            viewModel.onAppBackgrounded()
        }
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
