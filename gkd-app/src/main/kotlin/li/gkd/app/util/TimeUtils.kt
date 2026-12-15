package li.gkd.app.util

import li.gkd.app.text.UiStrings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import android.os.SystemClock
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

data class ThrottleTimer(
    private val interval: Long = 500L,
    private val elapsedRealtime: () -> Long = { SystemClock.elapsedRealtime() },
) {
    private var lastAccessTime: Long? = null
    fun expired(): Boolean {
        val now = elapsedRealtime()
        val previous = lastAccessTime
        if (previous == null || now - previous > interval) {
            lastAccessTime = now
            return true
        }
        return false
    }
}

object TimeUtils {
    fun formatTimeAgo(timestamp: Long): String {
        val currentTime = System.currentTimeMillis()
        val timeDifference = currentTime - timestamp

        val minutes = TimeUnit.MILLISECONDS.toMinutes(timeDifference)
        val hours = TimeUnit.MILLISECONDS.toHours(timeDifference)
        val days = TimeUnit.MILLISECONDS.toDays(timeDifference)
        val weeks = days / 7
        val months = (days / 30)
        val years = (days / 365)
        return when {
            years > 0 -> UiStrings.time_years_ago(years)
            months > 0 -> UiStrings.time_months_ago(months)
            weeks > 0 -> UiStrings.time_weeks_ago(weeks)
            days > 0 -> UiStrings.time_days_ago(days)
            hours > 0 -> UiStrings.time_hours_ago(hours)
            minutes > 0 -> UiStrings.time_minutes_ago(minutes)
            else -> UiStrings.time_just_now
        }
    }

    private data class DateFormatterKey(
        val pattern: String,
        val locale: Locale,
        val zone: ZoneId,
    )

    private val formatDateMap = ConcurrentHashMap<DateFormatterKey, DateTimeFormatter>()

    fun formatDate(timestamp: Long, formatStr: String): String {
        val key = DateFormatterKey(formatStr, Locale.getDefault(), ZoneId.systemDefault())
        val formatter = formatDateMap.computeIfAbsent(key) {
            DateTimeFormatter.ofPattern(it.pattern, it.locale).withZone(it.zone)
        }
        return formatter.format(Instant.ofEpochMilli(timestamp))
    }

    @Composable
    fun throttle(
        fn: (() -> Unit),
    ): (() -> Unit) {
        val timer = remember { ThrottleTimer() }
        return remember(fn) {
            {
                if (timer.expired()) {
                    fn.invoke()
                }
            }
        }
    }

    @Composable
    fun <T> throttle(
        fn: ((T) -> Unit),
    ): ((T) -> Unit) {
        val timer = remember { ThrottleTimer() }
        return remember(fn) {
            {
                if (timer.expired()) {
                    fn.invoke(it)
                }
            }
        }
    }
}
