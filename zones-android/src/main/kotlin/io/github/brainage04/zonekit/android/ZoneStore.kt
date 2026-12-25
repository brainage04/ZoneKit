package io.github.brainage04.zonekit.android

import android.content.Context
import java.io.File

object ZoneStore {
    private val stores = mutableMapOf<File, ZoneFileStore>()
    fun get(context: Context): ZoneFileStore = get(File(context.applicationContext.filesDir, "zonekit.json"))
    @Synchronized
    fun get(file: File): ZoneFileStore {
        val canonical = file.canonicalFile
        return stores.getOrPut(canonical) { ZoneFileStore(canonical) }
    }
}
