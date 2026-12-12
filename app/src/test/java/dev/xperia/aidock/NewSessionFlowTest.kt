package dev.xperia.aidock

import dev.xperia.aidock.data.NewResult
import dev.xperia.aidock.data.newErrorResult
import dev.xperia.aidock.data.parseNewResult
import dev.xperia.aidock.ui.NEW_DIALOG_CONFIRM
import dev.xperia.aidock.ui.NEW_DIALOG_TITLE
import dev.xperia.aidock.ui.NewSessionDialog
import dev.xperia.aidock.ui.OPEN_NOT_RUNNING_REASONS
import dev.xperia.aidock.ui.newDialogSub
import dev.xperia.aidock.ui.newResultText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The open-fail trigger for "Show on PC", the "Start a new session" wire
 * parsing, dialog state and toast texts. Pure JVM.
 */
class NewSessionFlowTest {

    // ---- open-fail trigger: only "process gone" reasons offer a new session

    @Test
    fun onlyProcessGoneReasonsOfferANewSession() {
        assertEquals(setOf("no_process", "window_gone"), OPEN_NOT_RUNNING_REASONS)
        for (reason in listOf("ambiguous_window", "foreground_denied", "timeout", "session_gone")) {
            assertFalse(reason, reason in OPEN_NOT_RUNNING_REASONS)
        }
    }

    // ---- wire parsing

    @Test
    fun startedBodyParses() {
        assertEquals(
            NewResult.Started("alpha"),
            parseNewResult("""{"started":true,"project":"alpha"}"""),
        )
    }

    @Test
    fun conflictBodyIsNotStartedWithReason() {
        assertEquals(
            NewResult.NotStarted("no_folder"),
            newErrorResult(409, """{"started":false,"reason":"no_folder"}"""),
        )
        assertEquals(
            NewResult.NotStarted("too_soon"),
            newErrorResult(409, """{"started":false,"reason":"too_soon"}"""),
        )
    }

    @Test
    fun unknownErrorBodyIsAFailureWithoutRawBody() {
        val r = newErrorResult(500, "<html>oops</html>")
        assertEquals(NewResult.Failed("PC error (500)"), r)
    }

    // ---- toast texts

    @Test
    fun resultTextsNameTheProjectOrTheReason() {
        assertEquals("Started a new session in alpha",
            newResultText("alpha", NewResult.Started("alpha")))
        assertEquals("That folder is gone on the PC",
            newResultText("alpha", NewResult.NotStarted("no_folder")))
        assertEquals("Claude isn't installed on the PC",
            newResultText("alpha", NewResult.NotStarted("no_claude")))
        assertEquals("Just started one, wait a moment",
            newResultText("alpha", NewResult.NotStarted("too_soon")))
        assertEquals("Couldn't start a new session on the PC",
            newResultText("alpha", NewResult.NotStarted(null)))
    }

    // ---- dialog

    @Test
    fun dialogTextsMatchTheBrief() {
        assertEquals("Start a new session?", NEW_DIALOG_TITLE)
        assertEquals("Start", NEW_DIALOG_CONFIRM)
        assertEquals("alpha on DESK-PC: opens Claude Code there and says hi.",
            newDialogSub("alpha", null))
    }

    @Test
    fun dialogOpensOnTapCancelsWithoutTargetAndStartsOnce() {
        val d = NewSessionDialog()
        assertFalse(d.isOpen())
        d.onTap("s-1")
        assertTrue(d.isOpen())
        d.onCancel()
        assertFalse(d.isOpen())
        assertNull(d.onConfirm())

        d.onTap("s-1")
        assertEquals("s-1", d.onConfirm())
        assertNull("confirm closes the dialog", d.target())
    }

    @Test
    fun dialogSurvivesOnlyWhileItsSessionIsBound() {
        val d = NewSessionDialog()
        d.onTap("s-1")
        d.onBind("s-1")
        assertTrue(d.isOpen())
        d.onBind("s-3")
        assertFalse(d.isOpen())
    }
}
