// One WorkersKt class for Java callers, although the constants also compile without Android.
@file:JvmName("WorkersKt")
@file:JvmMultifileClass

package io.github.brainage04.zonekit.android

const val DELIVERY_RETRY_SECONDS = 30L
const val AUTHENTICATION_RETRY_SECONDS = 15 * 60L
const val MAX_RETRY_SECONDS = 5 * 60L

internal const val LOITERING_DELAY_MS = 3 * 60 * 1000
