package io.github.brainage04.zonekit.android

import java.io.File

/** One store per file, so that every caller in the process shares its lock and state. */
object ZoneFileStores {
    private val stores = mutableMapOf<File, ZoneFileStore>()

    @Synchronized
    fun get(file: File): ZoneFileStore {
        val canonical = file.canonicalFile
        return stores.getOrPut(canonical) { ZoneFileStore(canonical) }
    }
}
