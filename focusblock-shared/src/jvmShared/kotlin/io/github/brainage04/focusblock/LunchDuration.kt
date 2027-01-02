package io.github.brainage04.focusblock

/** The lunch lengths the app offers. The server accepts 30 to 180 minutes and defaults to 90. */
object LunchDuration {
    const val MIN_MINUTES = 30
    const val DEFAULT_MINUTES = 90
    const val STEP_MINUTES = 15
    private const val MINUTES_PER_HOUR = 60

    fun stepped(current: Int, steps: Int): Int =
        (current.toLong() + steps.toLong() * STEP_MINUTES)
            .coerceIn(MIN_MINUTES.toLong(), DEFAULT_MINUTES.toLong()).toInt()

    fun label(minutes: Int): String {
        val total = minutes.toLong()
        val sign = if (total < 0) "-" else ""
        val magnitude = kotlin.math.abs(total)
        val hours = magnitude / MINUTES_PER_HOUR
        val rest = magnitude % MINUTES_PER_HOUR
        return sign + when {
            hours == 0L -> "${rest}m"
            rest == 0L -> "${hours}h"
            else -> "${hours}h ${rest}m"
        }
    }
}
