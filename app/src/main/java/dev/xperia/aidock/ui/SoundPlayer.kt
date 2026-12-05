package dev.xperia.aidock.ui

import android.content.Context
import android.media.AudioAttributes
import android.media.SoundPool
import android.util.Log

/**
 * Short notification sound. Tone is a bundled WAV under assets/ui/ (loaded
 * once, kept for the process). If the asset is absent, falls back to a
 * ToneGenerator blip so the feature never hard-fails.
 *
 * [play] is safe from the main thread (SoundPool playback is async); loading
 * happens eagerly on first [preload].
 */
object SoundPlayer {

    private const val TAG = "aidock-sound"

    private var pool: SoundPool? = null
    private var soundId = 0
    private var loaded = false
    private var preloadStarted = false

    @Synchronized
    fun preload(context: Context) {
        if (preloadStarted) return
        preloadStarted = true
        val app = context.applicationContext
        try {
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
            soundId = p.load(afd, 1)
            afd.close()
            p.setOnLoadCompleteListener { _, _, status ->
                loaded = status == 0
                if (!loaded) Log.w(TAG, "beep.wav failed to load")
            }
            pool = p
        } catch (e: Exception) {
            Log.w(TAG, "SoundPool unavailable, will use ToneGenerator", e)
            pool = null
            loaded = false
            preloadStarted = true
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
    }
}
