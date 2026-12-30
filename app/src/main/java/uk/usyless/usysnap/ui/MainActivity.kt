package uk.usyless.usysnap.ui

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.launch
import uk.usyless.usysnap.ai.ModelSlot
import uk.usyless.usysnap.ui.theme.UsySnapTheme
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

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

    private val photoPickerLauncher = registerForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(),
    ) { uris ->
        if (uris.isNotEmpty()) {
            viewModel.importGalleryPhotos(uris)
        }
    }

    private val exportBackupLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip"),
    ) { uri ->
        if (uri != null) {
            viewModel.exportAllData(uri)
        }
    }

    private val importBackupLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            viewModel.importAllData(uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        pendingModelSlot = savedInstanceState
            ?.getString(KEY_PENDING_MODEL_SLOT)
            ?.let { name -> runCatching { ModelSlot.valueOf(name) }.getOrNull() }

        handleLaunchIntent(intent)

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.pendingOpenChatSessionId.collect { sessionId ->
                    if (sessionId != null) {
                        viewModel.consumePendingOpenChat(sessionId)
                        startActivity(
                            Intent(this@MainActivity, MindChatActivity::class.java).apply {
                                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
                            },
                        )
                    }
                }
            }
        }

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
                    onPickGalleryPhotos = {
                        photoPickerLauncher.launch(
                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                        )
                    },
                    onExportBackup = {
                        val stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmm"))
                        exportBackupLauncher.launch("UsySnap-Backup-$stamp.zip")
                    },
                    onImportBackup = {
                        importBackupLauncher.launch(arrayOf("application/zip", "application/octet-stream", "*/*"))
                    },
                    onRequestTrashScreenshots = { items ->
                        val request = viewModel.prepareTrashScreenshotsRequest(items)
                        if (request != null) {
                            trashScreenshotLauncher.launch(request)
                        }
                    },
                    onOpenSavedChats = {
                        startActivity(Intent(this@MainActivity, SavedChatsActivity::class.java))
                    },
                    onOpenInsights = {
                        startActivity(Intent(this@MainActivity, InsightsActivity::class.java))
                    },
                )
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        pendingModelSlot?.let { outState.putString(KEY_PENDING_MODEL_SLOT, it.name) }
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
        if (intent?.getBooleanExtra(EXTRA_OPEN_TIMELINE, false) == true) {
            intent.removeExtra(EXTRA_OPEN_TIMELINE)
            viewModel.requestOpenTimelineTab()
        }
    }

    companion object {
        private const val KEY_PENDING_MODEL_SLOT = "pending_model_slot"
        const val EXTRA_START_LISTENER = "uk.usyless.usysnap.extra.START_LISTENER"
        const val EXTRA_OPEN_TIMELINE = "uk.usyless.usysnap.extra.OPEN_TIMELINE"
    }
}
