package dev.xperia.aidock.data

import android.os.Looper
import android.os.StrictMode
import android.util.Log
import dev.xperia.aidock.BuildConfig

/**
 * F12 debug instrumentation (permanent, debug-gated): thread assertions for
 * CPU-bound work that must never land on the UI thread, plus the StrictMode
 * thread policy that makes the debug build prove it. Release builds are
 * silent no-ops — no logging, no StrictMode traffic.
 */
object DebugThreads {

    private const val TAG = "DebugThreads"

    /** Test seams; production defaults probe the real main looper. */
    internal var isMain: () -> Boolean = { Looper.myLooper() == Looper.getMainLooper() }
    internal var onFlag: (String) -> Unit = { where ->
        Log.e(TAG, "main-thread: $where")
        StrictMode.noteSlowCall(where)
    }

    /**
     * Flag [where] when it runs on the main thread (debug builds only).
     * Use at CPU-bound entries: JSON parse, atlas decode.
     */
    fun assertNotMain(where: String) {
        if (!BuildConfig.DEBUG) return
        val main = try {
            isMain()
        } catch (_: Throwable) {
            return // plain JVM unit tests have no android.os.Looper
        }
        if (main) {
            try {
                onFlag(where)
            } catch (_: Throwable) {
                // never break the caller over instrumentation
            }
        }
    }

    /**
     * StrictMode thread policy for the debug build (disk reads/writes, network,
     * custom slow calls -> log). Debug builds only.
     */
    fun installStrictMode() {
        if (!BuildConfig.DEBUG) return
        StrictMode.setThreadPolicy(
            StrictMode.ThreadPolicy.Builder()
                .detectDiskReads()
                .detectDiskWrites()
                .detectNetwork()
                .detectCustomSlowCalls()
                .penaltyLog()
                .build(),
        )
    }
}
