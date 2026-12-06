package dev.xperia.aidock

import dev.xperia.aidock.data.DebugThreads
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * F12 debug instrumentation: [DebugThreads.assertNotMain] flags main-thread
 * use (debug builds only) and stays quiet off the main thread.
 */
class DebugThreadsTest {

    @Test
    fun flagsMainThreadUse() {
        val oldMain = DebugThreads.isMain
        val oldFlag = DebugThreads.onFlag
        try {
            val flagged = mutableListOf<String>()
            DebugThreads.onFlag = { flagged += it }

            DebugThreads.isMain = { true }
            DebugThreads.assertNotMain("json-parse")
            assertEquals(listOf("json-parse"), flagged)

            DebugThreads.isMain = { false }
            DebugThreads.assertNotMain("clawd-decode")
            assertEquals("off-main work is never flagged", listOf("json-parse"), flagged)
        } finally {
            DebugThreads.isMain = oldMain
            DebugThreads.onFlag = oldFlag
        }
    }
}
