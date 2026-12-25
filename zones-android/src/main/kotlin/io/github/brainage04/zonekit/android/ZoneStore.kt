package io.github.brainage04.zonekit.android

import android.content.Context
import java.io.File

object ZoneStore {
    fun get(context: Context): ZoneFileStore = get(File(context.applicationContext.filesDir, "zonekit.json"))
    fun get(file: File): ZoneFileStore = ZoneFileStores.get(file)
}
