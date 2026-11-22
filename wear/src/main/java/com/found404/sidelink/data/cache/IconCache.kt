package com.found404.sidelink.data.cache

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import com.found404.sidelink.shared.Protocol
import java.io.File

/**
 * Disk cache of notification icons, keyed by content hash. Entries expire by age, total size and
 * count (least recently used goes first). Lives in cacheDir, so the OS may also clear it; that
 * only costs a re-request.
 *
 * An icon that is already on screen is held by the posted notification itself, so evicting its
 * cache file never changes what the user sees.
 */
class IconCache(context: Context) {
    private val root = File(context.cacheDir, "assets")
    private val dir = File(root, FORMAT)

    /** hash -> time (ms) until which we should not ask the phone for it again. */
    private val missing = HashMap<String, Long>()

    init {
        // A different FORMAT means an older cache layout: drop it.
        root.listFiles()?.filter { it.name != FORMAT }?.forEach { it.deleteRecursively() }
        dir.mkdirs()
    }

    /** Cached icon, or null on a miss. Marks the entry as recently used. */
    fun get(hash: String): Bitmap? {
        if (!Protocol.isValidAssetHash(hash)) return null
        val file = File(dir, "$hash.webp")
        if (!file.exists()) return null
        val bmp = try { BitmapFactory.decodeFile(file.path) } catch (_: Exception) { null }
        if (bmp == null) {
            file.delete() // corrupt entry: treat as a miss
            return null
        }
        file.setLastModified(System.currentTimeMillis())
        return bmp
    }

    /** Stores [bytes] (an encoded image) if it decodes and is small enough. */
    fun put(hash: String, bytes: ByteArray): Boolean {
        if (!Protocol.isValidAssetHash(hash) || bytes.isEmpty() || bytes.size > MAX_ENTRY_BYTES) return false
        if (BitmapFactory.decodeByteArray(bytes, 0, bytes.size) == null) return false
        return try {
            dir.mkdirs()
            val tmp = File(dir, "$hash.tmp")
            tmp.writeBytes(bytes)
            val target = File(dir, "$hash.webp")
            if (!tmp.renameTo(target)) { tmp.delete(); return false }
            synchronized(missing) { missing.remove(hash) }
            trim()
            true
        } catch (e: Exception) {
            Log.w(TAG, "put failed: ${e.message}")
            false
        }
    }

    /** The phone no longer has this icon: do not ask again for a while. */
    fun markMissing(hash: String) {
        synchronized(missing) { missing[hash] = System.currentTimeMillis() + MISS_MEMORY_MS }
    }

    fun isMissing(hash: String): Boolean = synchronized(missing) {
        val until = missing[hash] ?: return false
        if (System.currentTimeMillis() < until) true else { missing.remove(hash); false }
    }

    /** Apply the expiry rules. Cheap; called after each store and when the service starts. */
    @Synchronized
    fun trim() {
        val now = System.currentTimeMillis()
        val files = dir.listFiles()?.toMutableList() ?: return
        // Leftover temp files from an interrupted write
        files.filter { it.name.endsWith(".tmp") && now - it.lastModified() > TMP_MAX_AGE_MS }
            .forEach { it.delete() }
        val entries = files.filter { it.name.endsWith(".webp") }.toMutableList()
        // Rule 1: not used for MAX_AGE_MS
        entries.filter { now - it.lastModified() > MAX_AGE_MS }.forEach { it.delete(); entries.remove(it) }
        // Rules 2 and 3: count and total size, oldest first
        entries.sortBy { it.lastModified() }
        var total = entries.sumOf { it.length() }
        while (entries.isNotEmpty() && (entries.size > MAX_ENTRIES || total > MAX_TOTAL_BYTES)) {
            val oldest = entries.removeAt(0)
            total -= oldest.length()
            oldest.delete()
        }
    }

    /** Delete everything. */
    @Synchronized
    fun clear() {
        dir.listFiles()?.forEach { it.delete() }
        synchronized(missing) { missing.clear() }
    }

    companion object {
        private const val TAG = "SidelinkIconCache"
        /** Bump to discard caches written by an older layout. */
        const val FORMAT = "v1"
        const val MAX_AGE_MS = 30L * 24 * 60 * 60 * 1000
        const val MAX_TOTAL_BYTES = 2L * 1024 * 1024
        const val MAX_ENTRIES = 200
        const val MAX_ENTRY_BYTES = 64 * 1024
        private const val MISS_MEMORY_MS = 10L * 60 * 1000
        private const val TMP_MAX_AGE_MS = 60L * 60 * 1000
    }
}
