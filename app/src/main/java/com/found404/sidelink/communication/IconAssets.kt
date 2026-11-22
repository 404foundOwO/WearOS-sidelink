package com.found404.sidelink.communication

import android.graphics.Bitmap
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import kotlin.math.roundToInt

/** Prepares notification icons for the watch's asset cache: shrink, hash, and compress on demand. */
object IconAssets {
    const val ICON_MAX_PX = 96
    const val ICON_MAX_BYTES = 6 * 1024

    /** Software ARGB_8888 copy, scaled down so the longest side is at most [ICON_MAX_PX]. */
    fun prepareIcon(src: Bitmap): Bitmap {
        val soft = if (src.config != Bitmap.Config.ARGB_8888) src.copy(Bitmap.Config.ARGB_8888, false) else src
        val longest = maxOf(soft.width, soft.height)
        if (longest <= ICON_MAX_PX) return soft
        val scale = ICON_MAX_PX.toFloat() / longest
        return Bitmap.createScaledBitmap(
            soft,
            (soft.width * scale).roundToInt().coerceAtLeast(1),
            (soft.height * scale).roundToInt().coerceAtLeast(1),
            true
        )
    }

    /** Content hash (16 hex chars): the same picture always gets the same hash. */
    fun hash(bmp: Bitmap): String {
        val w = bmp.width
        val h = bmp.height
        val pixels = IntArray(w * h)
        bmp.getPixels(pixels, 0, w, 0, 0, w, h)
        val buf = ByteBuffer.allocate(8 + pixels.size * 4)
        buf.putInt(w).putInt(h)
        buf.asIntBuffer().put(pixels)
        val digest = MessageDigest.getInstance("SHA-256").digest(buf.array())
        return digest.take(8).joinToString("") { "%02x".format(it) }
    }

    /** Lossy WebP, lowering quality until it fits [maxBytes] (or the lowest quality is reached). */
    fun encodeWebp(bmp: Bitmap, maxBytes: Int = ICON_MAX_BYTES): ByteArray {
        var out = ByteArray(0)
        for (quality in intArrayOf(70, 50, 30, 15)) {
            val os = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.WEBP_LOSSY, quality, os)
            out = os.toByteArray()
            if (out.size <= maxBytes) break
        }
        return out
    }
}

/**
 * Small in-memory LRU of recently sent icons, so the phone can answer an `asset_request` after the
 * original notification is gone. It does not track what the watch holds: the watch asks when it
 * needs something.
 */
class IconStore(private val maxEntries: Int = 64) {
    private val map = object : LinkedHashMap<String, Bitmap>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Bitmap>?) = size > maxEntries
    }

    /** Shrinks and hashes [src], remembers it, and returns its hash. */
    @Synchronized
    fun register(src: Bitmap): String {
        val prepared = IconAssets.prepareIcon(src)
        val hash = IconAssets.hash(prepared)
        map[hash] = prepared
        return hash
    }

    @Synchronized
    fun get(hash: String): Bitmap? = map[hash]
}
