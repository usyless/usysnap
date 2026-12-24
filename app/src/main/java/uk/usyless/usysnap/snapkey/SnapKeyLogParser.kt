package uk.usyless.usysnap.snapkey

/**
 * Hardware key event parsed strictly from OPPO Find X9 Pro system_server logcat output:
 * e.g. `I/KEYLOG_PhoneWindowManagerExtImpl( 1000: 2145): ... KeyEvent { action=ACTION_DOWN, ..., keyCode=KEYCODE_ACTION_BUTTON_CLICK, scanCode=735, ..., eventTime=..., downTime=... }`
 */
enum class SnapKeyAction {
    DOWN,
    UP,
}

data class SnapKeyEvent(
    val action: SnapKeyAction,
    val downTimeMs: Long,
    val eventTimeMs: Long,
)

object SnapKeyLogParser {

    const val KEYCODE_PATTERN = "KEYCODE_ACTION_BUTTON_CLICK"
    const val SYSTEM_UID = "1000"

    /**
     * Exact logcat invocation tuned for minimal CPU & wakeups on OPPO Find X9 Pro:
     * - `--uid=1000`: filtered in logd/logcat to system_server only (ignores all apps & prevents spoofing)
     * - `-b main,system`: skips irrelevant crash/events/radio buffers
     * - `-e KEYCODE_ACTION_BUTTON_CLICK`: native regex filter in logcat so JVM stays asleep until pressed
     * - `-v brief -v uid`: compact format including UID header for defense-in-depth verification
     */
    fun logcatCommand(): List<String> = listOf(
        "logcat",
        "-v", "brief",
        "-v", "uid",
        "-T", "1",
        "-b", "main,system",
        "--uid=$SYSTEM_UID",
        "-e", KEYCODE_PATTERN,
    )

    // Matches `I/Tag( 1000: 1234):` or `D/Tag(system: 1234):` from `logcat -v brief -v uid`
    private val SYSTEM_WRITER_REGEX = Regex("""^./[^(]*\(\s*(1000|system)\s*:""")
    private val EVENT_TIME_REGEX = Regex("""eventTime=(\d+)""")
    private val DOWN_TIME_REGEX = Regex("""downTime=(\d+)""")
    private val REPEAT_COUNT_REGEX = Regex("""repeatCount=(\d+)""")

    fun parseLine(line: String, currentUptimeMs: Long): SnapKeyEvent? {
        if (!line.contains(KEYCODE_PATTERN)) return null
        if (!SYSTEM_WRITER_REGEX.containsMatchIn(line)) return null

        val action = when {
            line.contains("ACTION_DOWN") -> SnapKeyAction.DOWN
            line.contains("ACTION_UP") -> SnapKeyAction.UP
            else -> return null
        }

        // Ignore OS key-repeat ACTION_DOWN lines while holding the button
        if (action == SnapKeyAction.DOWN) {
            val repeatMatch = REPEAT_COUNT_REGEX.find(line)
            val repeatCount = repeatMatch?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
            if (repeatCount > 0) return null
        }

        val rawEventTime = EVENT_TIME_REGEX.find(line)?.groupValues?.getOrNull(1)?.toLongOrNull()
            ?: return null
        val rawDownTime = DOWN_TIME_REGEX.find(line)?.groupValues?.getOrNull(1)?.toLongOrNull()
            ?: return null

        val eventTimeMs = normalizeToMillis(rawEventTime, currentUptimeMs)
        val downTimeMs = normalizeToMillis(rawDownTime, currentUptimeMs)

        return SnapKeyEvent(
            action = action,
            downTimeMs = downTimeMs,
            eventTimeMs = eventTimeMs,
        )
    }

    /**
     * KeyEvent.toString() on modern Android outputs eventTime/downTime in nanoseconds,
     * while older or custom ColorOS log statements may print milliseconds.
     * Comparing against current system uptime disambiguates reliably at any uptime.
     */
    internal fun normalizeToMillis(raw: Long, currentUptimeMs: Long): Long {
        val threshold = maxOf(currentUptimeMs * 100L, 1_000_000_000L)
        return if (raw > threshold) raw / 1_000_000L else raw
    }
}
