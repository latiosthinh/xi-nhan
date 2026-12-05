package dev.xperia.aidock.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import dev.xperia.aidock.data.ClawdManifest
import java.util.LinkedHashMap
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Process-wide cache of decoded clawd atlases: stem -> bitmap + manifest.
 *
 * - decode runs on a small daemon pool, off the UI thread
 * - one in-flight decode per stem (concurrent callers share the future)
 * - bitmaps decoded unscaled (density scaling disabled) so cells map 1:1 pixels
 * - LRU eviction by [Bitmap.getAllocationByteCount] beyond [MAX_BYTES]
 * - [get] returns the entry synchronously when cached, else invokes [onReady]
 *   on the main thread once the (coalesced) decode finishes
 */
object ClawdFrameCache {

    class Entry(val bitmap: Bitmap, val manifest: ClawdManifest)

    /**
     * Sized for the G3 integer-scale atlases: the 10 tiles on screen decode
     * to ~25 MB total (worst single atlas: clawd-working-beacon, ~9.7 MB),
     * so 32 MB holds them all without eviction and stays far under the
     * 120 MB PSS budget.
     */
    private const val MAX_BYTES = 32L * 1024 * 1024

    private val executor: ExecutorService = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "clawd-decode").apply { isDaemon = true }
    }
    private val mainHandler = Handler(Looper.getMainLooper())

    private val lock = Any()
    private val entries = LinkedHashMap<String, Entry>(16, 0.75f, true) // access-order LRU
    private var totalBytes = 0L
    private val inflight = HashMap<String, CompletableFuture<Entry?>>()

    /**
     * Ready-synchronously-if-cached: returns the entry directly when cached,
     * otherwise kicks off a coalesced background decode and delivers [onReady]
     * on the main thread. [onReady] receives null when the stem fails to load.
     */
    fun get(context: Context, stem: String, onReady: (Entry?) -> Unit): Entry? {
        val cached = synchronized(lock) { entries[stem] }
        if (cached != null) return cached

        val future = synchronized(lock) {
            inflight.getOrPut(stem) {
                val f = CompletableFuture<Entry?>()
                executor.execute {
                    val loaded = load(context.applicationContext, stem)
                    if (loaded != null) {
                        synchronized(lock) {
                            entries[stem] = loaded
                            totalBytes += loaded.bitmap.allocationByteCount
                            evictLocked()
                        }
                    }
                    f.complete(loaded)
                    synchronized(lock) { inflight.remove(stem) }
                }
                f
            }
        }
        future.whenComplete { entry, _ -> mainHandler.post { onReady(entry) } }
        return null
    }

    private fun evictLocked() {
        val it = entries.entries.iterator()
        while (totalBytes > MAX_BYTES && it.hasNext()) {
            val eldest = it.next()
            totalBytes -= eldest.value.bitmap.allocationByteCount
            it.remove()
        }
    }

    /** Decode manifest + atlas for [stem]; null on any failure. */
    private fun load(context: Context, stem: String): Entry? {
        return try {
            val manifestJson = context.assets.open("clawd/$stem/manifest.json")
                .bufferedReader(Charsets.UTF_8).use { it.readText() }
            val manifest = ClawdManifest.parse(manifestJson)
            val opts = BitmapFactory.Options().apply {
                inScaled = false
                inDensity = 0
                inTargetDensity = 0
            }
            val bmp = context.assets.open("clawd/$stem/${manifest.atlas}")
                .use { BitmapFactory.decodeStream(it, null, opts) }
                ?: return null
            Entry(bmp, manifest)
        } catch (_: Exception) {
            null
        }
    }
}
