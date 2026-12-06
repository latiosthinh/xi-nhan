package dev.xperia.aidock.ui

import android.content.Context
import android.media.AudioAttributes
import android.media.SoundPool
import android.util.Log
import java.util.concurrent.Executors

/**
 * Short notification sound. Tone is a bundled WAV under assets/ui/ (loaded
 * once, kept for the process). If the asset is absent, falls back to a
 * ToneGenerator blip so the feature never hard-fails.
 *
 * [play] is safe from the main thread (SoundPool playback is async); the
 * asset open + pool setup runs on a daemon worker (F12 — never the UI
 * thread) and [play] keeps the fallback blip while the sound is still
 * loading.
 */
object SoundPlayer {

    private const val TAG = "aidock-sound"

    private var pool: SoundPool? = null
    private var soundId = 0
    private var loaded = false
    private var preloadStarted = false

    /** F12: bumped by [release] so an in-flight load cannot resurrect a pool. */
    private var generation = 0

    private val io = Executors.newSingleThreadExecutor { r ->
        Thread(r, "aidock-sound").apply { isDaemon = true }
    }

    @Synchronized
    fun preload(context: Context) {
        if (preloadStarted) return
        preloadStarted = true
        val app = context.applicationContext
        val gen = generation
        io.execute { loadOnWorker(app, gen) }
    }

    /** Disk I/O + pool build: worker thread only. */
    private fun loadOnWorker(app: Context, gen: Int) {
        val loadedPair = try {
            val p = SoundPool.Builder()
                .setMaxStreams(1)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build(),
                )
                .build()
            val afd = app.assets.openFd("ui/beep.wav")
            val id = p.load(afd, 1)
            afd.close()
            p.setOnLoadCompleteListener { _, _, status ->
                synchronized(this) {
                    if (pool === p) loaded = status == 0
                }
                if (status != 0) Log.w(TAG, "beep.wav failed to load")
            }
            p to id
        } catch (e: Exception) {
            Log.w(TAG, "SoundPool unavailable, will use ToneGenerator", e)
            null
        }
        synchronized(this) {
            if (gen != generation) {
                // released while the load ran — drop it, release() already ran
                loadedPair?.first?.release()
                return
            }
            if (loadedPair != null) {
                pool = loadedPair.first
                soundId = loadedPair.second
            } else {
                pool = null
                loaded = false
            }
        }
    }

    @Synchronized
    fun play(context: Context) {
        preload(context)
        val p = pool
        if (p != null && loaded) {
            p.play(soundId, 0.7f, 0.7f, 1, 0, 1.0f)
            return
        }
        // Fallback blip (sync, short — acceptable on the main thread once).
        try {
            android.media.ToneGenerator(
                android.media.AudioManager.STREAM_NOTIFICATION,
                60,
            ).startTone(android.media.ToneGenerator.TONE_PROP_BEEP, 120)
        } catch (_: Exception) {
            // silence is fine
        }
    }

    @Synchronized
    fun release() {
        pool?.release()
        pool = null
        loaded = false
        preloadStarted = false
        generation++
    }
}
