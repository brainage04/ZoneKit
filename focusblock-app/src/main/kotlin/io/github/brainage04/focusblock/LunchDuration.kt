package io.github.brainage04.focusblock

/** The lunch lengths the app offers. The server accepts 30 to 180 minutes and defaults to 90. */
object LunchDuration {
    const val MIN_MINUTES = 30
    const val DEFAULT_MINUTES = 90
    const val STEP_MINUTES = 15
    private const val MINUTES_PER_HOUR = 60

    fun stepped(current: Int, steps: Int): Int =
        (current + steps * STEP_MINUTES).coerceIn(MIN_MINUTES, DEFAULT_MINUTES)

    fun label(minutes: Int): String {
        val hours = minutes / MINUTES_PER_HOUR
        val rest = minutes % MINUTES_PER_HOUR
        return when {
            hours == 0 -> "${rest}m"
            rest == 0 -> "${hours}h"
            else -> "${hours}h ${rest}m"
        }
    }
}
