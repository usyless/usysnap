package uk.usyless.usysnap.system

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import uk.usyless.usysnap.data.AppSettings
import uk.usyless.usysnap.snapkey.SnapScreenshotService
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

data class SetupStatus(
    val hasReadLogs: Boolean,
    val hasAccessibility: Boolean,
    val hasRecordAudio: Boolean,
    val hasReadMediaImages: Boolean,
    val hasNotifications: Boolean,
    val isBatteryUnrestricted: Boolean,
    val colorOsNativeKeyActive: Boolean,
    val nativeKeyOffConfirmed: Boolean,
    val deviceSummary: String,
    val adbGrantCommand: String,
) {
    val isCoreReady: Boolean
        get() = hasReadLogs && hasAccessibility && hasRecordAudio

    val allRecommendedDone: Boolean
        get() = isCoreReady && isBatteryUnrestricted &&
            (!colorOsNativeKeyActive || nativeKeyOffConfirmed)

    val completedStepsCount: Int
        get() = listOf(
            hasReadLogs,
            hasAccessibility,
            hasRecordAudio,
            isBatteryUnrestricted,
        ).count { it }

    val totalStepsCount: Int
        get() = 4
}

object SetupChecker {

    @Volatile
    private var cachedDeviceSummary: String? = null
    private val deviceSummaryLock = Any()

    fun adbGrantCommand(context: Context): String =
        "adb shell pm grant ${context.packageName} android.permission.READ_LOGS"

    fun hasReadLogs(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.READ_LOGS) ==
            PackageManager.PERMISSION_GRANTED

    /**
     * Fast non-forking snapshot suitable for synchronous initial UI state (never invokes `getprop`).
     */
    fun checkFastInitial(context: Context, settings: AppSettings = AppSettings()): SetupStatus =
        buildStatus(context, settings, deviceSummary = cachedOrFallbackDeviceSummary())

    fun check(context: Context, settings: AppSettings): SetupStatus =
        buildStatus(context, settings, deviceSummary = deviceSummary())

    private fun buildStatus(
        context: Context,
        settings: AppSettings,
        deviceSummary: String,
    ): SetupStatus {
        val hasReadLogs = hasReadLogs(context)
        val hasRecordAudio = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        val hasReadMediaImages = context.checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES) ==
            PackageManager.PERMISSION_GRANTED
        val hasNotifications = context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        val hasAccessibility = isAccessibilityServiceEnabled(context)
        val pm = context.getSystemService(PowerManager::class.java)
        val isBatteryUnrestricted = settings.batteryStepSkipped ||
            (pm?.isIgnoringBatteryOptimizations(context.packageName) == true)
        val nativeActive = isColorOsNativeSnapKeyActive(context)

        return SetupStatus(
            hasReadLogs = hasReadLogs,
            hasAccessibility = hasAccessibility,
            hasRecordAudio = hasRecordAudio,
            hasReadMediaImages = hasReadMediaImages,
            hasNotifications = hasNotifications,
            isBatteryUnrestricted = isBatteryUnrestricted,
            colorOsNativeKeyActive = nativeActive,
            nativeKeyOffConfirmed = settings.nativeKeyOffConfirmed,
            deviceSummary = deviceSummary,
            adbGrantCommand = adbGrantCommand(context),
        )
    }

    fun isAccessibilityServiceEnabled(context: Context): Boolean {
        if (SnapScreenshotService.isConnected) return true
        val am = context.getSystemService(AccessibilityManager::class.java) ?: return false
        val expected = ComponentName(context, SnapScreenshotService::class.java)
        val enabledServices = am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
        if (enabledServices.any {
                it.resolveInfo?.serviceInfo?.let { si ->
                    si.packageName == expected.packageName && si.name == expected.className
                } == true
            }
        ) {
            return true
        }
        val flat = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        ) ?: return false
        return flat.split(':').any { ComponentName.unflattenFromString(it) == expected }
    }

    /**
     * Reads OPPO/ColorOS's native Snap Key setting. Returns true if ColorOS still has an
     * action assigned to the hardware Snap Key (which would fire alongside UsySnap).
     */
    fun isColorOsNativeSnapKeyActive(context: Context): Boolean {
        return runCatching {
            val value = Settings.System.getString(
                context.contentResolver,
                "oplus_action_button_switch_state",
            )
            !value.isNullOrBlank() && !value.equals("nothing", ignoreCase = true)
        }.getOrDefault(false)
    }

    fun deviceSummary(): String {
        cachedDeviceSummary?.let { return it }
        return synchronized(deviceSummaryLock) {
            cachedDeviceSummary ?: computeDeviceSummary().also { cachedDeviceSummary = it }
        }
    }

    private fun cachedOrFallbackDeviceSummary(): String =
        cachedDeviceSummary
            ?: "${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"

    private fun computeDeviceSummary(): String {
        val market = getProp("ro.vendor.oplus.market.name")
            .ifEmpty { getProp("ro.product.marketname") }
            .ifEmpty { "${Build.MANUFACTURER} ${Build.MODEL}" }
        val colorOs = getProp("ro.build.version.oplusrom.display")
            .ifEmpty { getProp("ro.build.version.oplusrom") }
        val osSuffix = if (colorOs.isNotEmpty()) " · ColorOS $colorOs" else ""
        return "$market (${Build.MODEL}) · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})$osSuffix"
    }

    private fun getProp(name: String): String {
        var process: Process? = null
        return try {
            process = ProcessBuilder("getprop", name).start()
            val value = BufferedReader(InputStreamReader(process.inputStream)).use {
                it.readLine()?.trim().orEmpty()
            }
            process.waitFor(2, TimeUnit.SECONDS)
            value
        } catch (_: Exception) {
            ""
        } finally {
            process?.destroy()
        }
    }

    fun accessibilitySettingsIntent(): Intent =
        Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    fun appDetailsIntent(context: Context): Intent =
        Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.parse("package:${context.packageName}"),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    fun batteryOptimizationIntent(context: Context): Intent =
        Intent(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            Uri.parse("package:${context.packageName}"),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    fun phoneSettingsIntent(): Intent =
        Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    fun notificationSettingsIntent(context: Context): Intent =
        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
            putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
}
