package uk.usyless.usysnap.ui

import uk.usyless.usysnap.data.AppSettings
import uk.usyless.usysnap.data.TimelineItem
import uk.usyless.usysnap.data.TimelineItemType
import uk.usyless.usysnap.data.isItemUnindexed
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

enum class TimelineFilter(val label: String) {
    ALL("All"),
    VOICE("Voice"),
    SCREENSHOTS("Screenshots"),
    PHOTOS("Photos"),
    NOTES("Notes"),
    UNINDEXED("Unindexed"),
}

sealed class TimelineDisplayRow {
    abstract val key: String
    abstract val scrollDateLabel: String
    abstract val contentType: String

    data class DayHeader(
        val label: String,
        override val scrollDateLabel: String,
    ) : TimelineDisplayRow() {
        override val key: String = "day_$label"
        override val contentType: String = "day_header"
    }

    data class SingleEntry(
        val item: TimelineItem,
        override val scrollDateLabel: String,
    ) : TimelineDisplayRow() {
        override val key: String = item.id
        override val contentType: String = when (item.type) {
            TimelineItemType.VOICE_NOTE -> "voice_card"
            TimelineItemType.TEXT_NOTE -> "note_card"
            TimelineItemType.SCREENSHOT, TimelineItemType.PHOTO -> "visual_card"
        }
    }

    data class GridPair(
        val items: List<TimelineItem>,
        override val scrollDateLabel: String,
    ) : TimelineDisplayRow() {
        override val key: String = "grid_${items.first().id}"
        override val contentType: String = "grid_pair"
    }
}

data class TimelineDisplayState(
    val filteredItems: List<TimelineItem> = emptyList(),
    val displayRows: List<TimelineDisplayRow> = emptyList(),
    val rowDateLabels: List<String> = emptyList(),
)

private val SECTION_DATE_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("EEEE, MMM d")
private val SECTION_DATE_YEAR_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("EEEE, MMM d, yyyy")
private val SCROLL_DATE_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("MMM d")
private val SCROLL_DATE_YEAR_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("MMM d, yyyy")

fun buildTimelineDisplayState(
    items: List<TimelineItem>,
    filter: TimelineFilter,
    galleryGridMode: Boolean,
    isTextFilterActive: Boolean,
    textFilterMatchIds: Set<String>?,
    settings: AppSettings?,
    zone: ZoneId = ZoneId.systemDefault(),
    today: LocalDate = LocalDate.now(zone),
): TimelineDisplayState {
    val base = if (isTextFilterActive) {
        if (textFilterMatchIds != null) items.filter { it.id in textFilterMatchIds } else items
    } else {
        items
    }

    val filtered = when (filter) {
        TimelineFilter.ALL -> base
        TimelineFilter.VOICE -> base.filter { it.isVoiceNote }
        TimelineFilter.SCREENSHOTS -> base.filter { it.isScreenshot }
        TimelineFilter.PHOTOS -> base.filter { it.isPhoto }
        TimelineFilter.NOTES -> base.filter { it.isTextNote }
        TimelineFilter.UNINDEXED -> {
            val activeSettings = settings ?: AppSettings()
            val hasGemma = activeSettings.gemmaModelPath?.let { File(it).exists() } == true
            val hasEmbed = activeSettings.embeddingModelPath?.let { File(it).exists() } == true
            val hasParakeet = activeSettings.parakeetModelPath?.let { File(it).exists() } == true
            base.filter { isItemUnindexed(it, activeSettings, hasGemma, hasEmbed, hasParakeet) }
        }
    }

    if (filtered.isEmpty()) {
        return TimelineDisplayState(
            filteredItems = emptyList(),
            displayRows = emptyList(),
            rowDateLabels = emptyList(),
        )
    }

    val currentYear = today.year
    val grouped = LinkedHashMap<LocalDate, MutableList<TimelineItem>>()
    for (item in filtered) {
        val date = Instant.ofEpochMilli(item.createdAtEpochMs).atZone(zone).toLocalDate()
        grouped.getOrPut(date) { ArrayList() }.add(item)
    }

    val rows = ArrayList<TimelineDisplayRow>(filtered.size + grouped.size)
    val labels = ArrayList<String>(filtered.size + grouped.size)
    grouped.entries
        .sortedByDescending { it.key }
        .forEach { (date, dayItems) ->
            val headerLabel = when {
                date == today -> "Today"
                date == today.minusDays(1) -> "Yesterday"
                date.year == currentYear -> SECTION_DATE_FORMAT.format(date)
                else -> SECTION_DATE_YEAR_FORMAT.format(date)
            }
            val scrollLabel = when {
                date == today -> "Today"
                date == today.minusDays(1) -> "Yesterday"
                date.year == currentYear -> SCROLL_DATE_FORMAT.format(date)
                else -> SCROLL_DATE_YEAR_FORMAT.format(date)
            }
            rows.add(TimelineDisplayRow.DayHeader(headerLabel, scrollLabel))
            labels.add(scrollLabel)
            if (galleryGridMode) {
                dayItems.chunked(2).forEach { pair ->
                    rows.add(TimelineDisplayRow.GridPair(pair, scrollLabel))
                    labels.add(scrollLabel)
                }
            } else {
                dayItems.forEach { entry ->
                    rows.add(TimelineDisplayRow.SingleEntry(entry, scrollLabel))
                    labels.add(scrollLabel)
                }
            }
        }

    return TimelineDisplayState(
        filteredItems = filtered,
        displayRows = rows,
        rowDateLabels = labels,
    )
}
