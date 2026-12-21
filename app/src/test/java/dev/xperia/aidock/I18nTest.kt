package dev.xperia.aidock

import dev.xperia.aidock.data.SessionState
import dev.xperia.aidock.ui.END_DIALOG_CONFIRM
import dev.xperia.aidock.ui.EnTexts
import dev.xperia.aidock.ui.Format
import dev.xperia.aidock.ui.I18n
import dev.xperia.aidock.ui.Lang
import dev.xperia.aidock.ui.RAIL_STAT_LABELS
import dev.xperia.aidock.ui.ScreenStates
import dev.xperia.aidock.ui.SessionPresentation
import dev.xperia.aidock.ui.StateIcon
import dev.xperia.aidock.ui.Texts
import dev.xperia.aidock.ui.ViTexts
import dev.xperia.aidock.ui.dayLetters
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset

class I18nTest {

    @After
    fun backToEnglish() {
        I18n.lang = Lang.EN
    }

    @Test
    fun resolveFollowsSettingThenPhone() {
        assertEquals(Lang.EN, I18n.resolve("en", "vi"))
        assertEquals(Lang.VI, I18n.resolve("vi", "en"))
        assertEquals(Lang.VI, I18n.resolve("auto", "vi"))
        assertEquals(Lang.EN, I18n.resolve("auto", "en"))
        assertEquals(Lang.EN, I18n.resolve(null, "de"))
        assertEquals(Lang.VI, I18n.resolve("garbage", "VI"))
    }

    @Test
    fun applyReportsChange() {
        assertTrue(I18n.apply("vi", "en"))
        assertFalse(I18n.apply("vi", "en"))
        assertTrue(I18n.apply("auto", "en"))
        assertEquals(Lang.EN, I18n.lang)
    }

    @Test
    fun englishIsTheDefault() {
        assertEquals("Needs you", SessionPresentation.stateLabel(SessionState.WAITING))
        assertEquals("Offline", ScreenStates.OFFLINE_LABEL)
    }

    @Test
    fun vietnameseReachesTheScreens() {
        I18n.lang = Lang.VI
        assertEquals("Cần bạn", SessionPresentation.stateLabel(SessionState.WAITING))
        assertEquals("Đang làm", StateIcon.WORKING.word)
        assertEquals("Mất kết nối", ScreenStates.OFFLINE_LABEL)
        assertEquals("Chưa kết nối", ScreenStates.EmptyState.NOT_CONNECTED.title)
        assertEquals("Kết thúc", END_DIALOG_CONFIRM)
        assertEquals("vừa xong", Format.ago(1_000L, 2_000L))
        assertEquals("5m trước", Format.ago(0L, 5 * 60_000L))
        assertEquals(6, RAIL_STAT_LABELS.size)
        // 2026-12-14 is a Monday; the six labels run Tue..Sun.
        val monday = java.time.LocalDate.of(2026, 12, 14).atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli()
        assertEquals(listOf("T3", "T4", "T5", "T6", "T7", "CN"), dayLetters(monday, ZoneOffset.UTC))
    }

    @Test
    fun vietnameseTableIsCompleteAndTranslated() {
        // Same-in-both values that are fine to share.
        val shared = setOf("pinHint", "ok")
        val getters = Texts::class.java.methods.filter { it.parameterCount == 0 }
        assertTrue(getters.size > 50)
        for (m in getters) {
            val en = m.invoke(EnTexts)
            val vi = m.invoke(ViTexts)
            val name = m.name.removePrefix("get").replaceFirstChar { it.lowercase() }
            when (en) {
                is String -> {
                    assertTrue("$name is blank in Vietnamese", (vi as String).isNotBlank())
                    if (name !in shared) assertTrue("$name is not translated", en != vi)
                }
                is List<*> -> assertEquals("$name size", en.size, (vi as List<*>).size)
            }
        }
    }

    @Test
    fun vietnameseFunctionsKeepTheirArguments() {
        val t = ViTexts
        assertEquals("api cần bạn duyệt", t.bannerNeedsYou("api"))
        assertEquals("3 phiên", t.sessions(3))
        assertEquals("Đang mở api · Fix trên DESK-PC", t.showing("api", "Fix", "DESK-PC"))
        assertEquals("Lỗi PC (500)", t.pcError("500"))
    }
}
