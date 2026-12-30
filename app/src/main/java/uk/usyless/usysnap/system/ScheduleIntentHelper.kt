package uk.usyless.usysnap.system

import android.content.Context
import android.content.Intent
import android.provider.CalendarContract

/**
 * Zero-permission intent helpers for creating Calendar events and Google Tasks directly from
 * timed Mind Space suggestions and expanded Timeline entries.
 *
 * - **Calendar events**: Uses Android's unified [CalendarContract.Events.CONTENT_URI]
 *   (`Intent.ACTION_INSERT`), preferring Google Calendar (`com.google.android.calendar`) when
 *   installed and falling back cleanly to any system calendar app.
 * - **Google Tasks**: Android has no unified task provider API, so we use Google Tasks'
 *   exported `Intent.ACTION_CREATE_REMINDER` (with `ACTION_SEND` fallback) targeted to
 *   `com.google.android.apps.tasks`, falling back to an implicit reminder/share intent if absent.
 */
object ScheduleIntentHelper {

    private const val GOOGLE_CALENDAR_PACKAGE = "com.google.android.calendar"
    private const val GOOGLE_TASKS_PACKAGE = "com.google.android.apps.tasks"
    private const val CALENDAR_EVENT_MIME_TYPE = "vnd.android.cursor.dir/event"

    fun launchCalendarEvent(
        context: Context,
        title: String,
        description: String? = null,
        location: String? = null,
        timeHint: String? = null,
        referenceEpochMs: Long = System.currentTimeMillis(),
    ): Boolean {
        val parsed = DateTimeHintParser.parse(timeHint, referenceEpochMs)
        val displayHint = DateTimeHintParser.formatDisplayHint(timeHint, referenceEpochMs)
        val fullDescription = buildString {
            if (!description.isNullOrBlank()) append(description.trim())
            if (!displayHint.isNullOrBlank()) {
                if (isNotEmpty()) append("\n\n")
                append("Time hint: ").append(displayHint)
            }
        }

        val intent = Intent(Intent.ACTION_INSERT).apply {
            setDataAndType(CalendarContract.Events.CONTENT_URI, CALENDAR_EVENT_MIME_TYPE)
            putExtra(CalendarContract.Events.TITLE, title.trim().ifEmpty { "UsySnap Event" })
            if (fullDescription.isNotBlank()) {
                putExtra(CalendarContract.Events.DESCRIPTION, fullDescription)
            }
            if (!location.isNullOrBlank()) {
                putExtra(CalendarContract.Events.EVENT_LOCATION, location.trim())
            }
            if (parsed != null) {
                putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, parsed.beginTimeMs)
                putExtra(CalendarContract.EXTRA_EVENT_END_TIME, parsed.endTimeMs)
                if (parsed.isAllDay) {
                    putExtra(CalendarContract.EXTRA_EVENT_ALL_DAY, true)
                }
            }
        }

        val googleTargeted = Intent(intent).setPackage(GOOGLE_CALENDAR_PACKAGE)
        val chosen = if (googleTargeted.resolveActivity(context.packageManager) != null) {
            googleTargeted
        } else {
            intent
        }

        return runCatching {
            context.startActivity(chosen)
            true
        }.getOrDefault(false)
    }

    fun launchGoogleTask(
        context: Context,
        title: String,
        details: String? = null,
        timeHint: String? = null,
        location: String? = null,
        referenceEpochMs: Long = System.currentTimeMillis(),
    ): Boolean {
        val cleanTitle = title.trim().ifEmpty { "UsySnap Task" }
        val parsed = DateTimeHintParser.parse(timeHint, referenceEpochMs)
        val displayHint = DateTimeHintParser.formatDisplayHint(timeHint, referenceEpochMs)
        val notes = buildString {
            if (!displayHint.isNullOrBlank()) {
                append("When: ").append(displayHint)
            }
            if (!location.isNullOrBlank()) {
                if (isNotEmpty()) append('\n')
                append("Where: ").append(location.trim())
            }
            if (!details.isNullOrBlank()) {
                if (isNotEmpty()) append("\n\n")
                append(details.trim())
            }
        }

        val combinedText = if (notes.isNotBlank()) "$cleanTitle\n$notes" else cleanTitle

        // 1. Google Tasks direct CREATE_REMINDER intent (standard EXTRA_TIME included when parsed;
        //    note Google Tasks currently opens its date picker on today regardless of EXTRA_TIME,
        //    so the human-readable date/time is also placed at the top of EXTRA_TEXT).
        val googleReminder = Intent(Intent.ACTION_CREATE_REMINDER).apply {
            setPackage(GOOGLE_TASKS_PACKAGE)
            putExtra(Intent.EXTRA_TITLE, cleanTitle)
            if (notes.isNotBlank()) {
                putExtra(Intent.EXTRA_TEXT, notes)
            }
            if (parsed != null) {
                putExtra(Intent.EXTRA_TIME, parsed.beginTimeMs)
            }
        }
        if (googleReminder.resolveActivity(context.packageManager) != null) {
            if (runCatching { context.startActivity(googleReminder); true }.getOrDefault(false)) {
                return true
            }
        }

        // 2. Google Tasks direct SEND text/plain intent
        val googleShare = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            setPackage(GOOGLE_TASKS_PACKAGE)
            putExtra(Intent.EXTRA_SUBJECT, cleanTitle)
            putExtra(Intent.EXTRA_TEXT, combinedText)
        }
        if (googleShare.resolveActivity(context.packageManager) != null) {
            if (runCatching { context.startActivity(googleShare); true }.getOrDefault(false)) {
                return true
            }
        }

        // 3. Universal fallback: any app handling ACTION_CREATE_REMINDER, else text share chooser
        val implicitReminder = Intent(Intent.ACTION_CREATE_REMINDER).apply {
            putExtra(Intent.EXTRA_TITLE, cleanTitle)
            if (notes.isNotBlank()) {
                putExtra(Intent.EXTRA_TEXT, notes)
            }
            if (parsed != null) {
                putExtra(Intent.EXTRA_TIME, parsed.beginTimeMs)
            }
        }
        if (implicitReminder.resolveActivity(context.packageManager) != null) {
            return runCatching { context.startActivity(implicitReminder); true }.getOrDefault(false)
        }

        val fallbackShare = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, cleanTitle)
            putExtra(Intent.EXTRA_TEXT, combinedText)
        }
        return runCatching {
            context.startActivity(Intent.createChooser(fallbackShare, "Add Task"))
            true
        }.getOrDefault(false)
    }
}
