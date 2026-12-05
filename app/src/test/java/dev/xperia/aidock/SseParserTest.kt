package dev.xperia.aidock

import dev.xperia.aidock.data.SseParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SseParserTest {

    @Test
    fun parsesSingleDataEventWithId() {
        val p = SseParser()
        assertNull(p.feed("id: 42"))
        assertNull(p.feed("event: snapshot"))
        assertNull(p.feed("data: {\"revision\":42}"))
        val ev = p.feed("") // blank line dispatches
        assertEquals("snapshot", ev!!.event)
        assertEquals("""{"revision":42}""", ev.data)
        assertEquals("42", p.lastEventId)
    }

    @Test
    fun heartbeatEvent() {
        val p = SseParser()
        p.feed("id: 7")
        p.feed("event: heartbeat")
        p.feed("""data: {"revision":7,"at":"2026-12-02T10:15:00Z"}""")
        val ev = p.feed("")
        assertEquals("heartbeat", ev!!.event)
        assertEquals("7", p.lastEventId)
    }

    @Test
    fun reconnectCursorTracksLastId() {
        val p = SseParser()
        p.feed("id: 1"); p.feed("event: snapshot"); p.feed("data: a"); p.feed("")
        assertEquals("1", p.lastEventId)
        p.feed("id: 2"); p.feed("event: notification"); p.feed("data: b"); p.feed("")
        assertEquals("2", p.lastEventId)
        // heartbeat without new id keeps cursor
        p.feed("event: heartbeat"); p.feed("data: c"); p.feed("")
        assertEquals("2", p.lastEventId)
    }

    @Test
    fun multiLineDataJoinedWithNewline() {
        val p = SseParser()
        p.feed("event: snapshot")
        p.feed("data: line1")
        p.feed("data: line2")
        val ev = p.feed("")
        assertEquals("line1\nline2", ev!!.data)
    }

    @Test
    fun commentLinesIgnored() {
        val p = SseParser()
        p.feed(": this is a comment")
        p.feed("id: 5")
        p.feed("event: snapshot")
        p.feed("data: x")
        val ev = p.feed("")
        assertEquals("5", p.lastEventId)
        assertEquals("x", ev!!.data)
    }

    @Test
    fun noDispatchWithoutBlankLine() {
        val p = SseParser()
        p.feed("event: snapshot")
        assertNull(p.feed("data: partial"))
        // next event's fields keep accumulating until a blank line
        p.feed("")
        // dispatch happened with partial data (blank arrived)
        // verify fresh event starts clean:
        p.feed("event: notification")
        p.feed("data: n1")
        val ev = p.feed("")
        assertEquals("notification", ev!!.event)
        assertEquals("n1", ev.data)
    }

    @Test
    fun emptyDataDoesNotDispatch() {
        val p = SseParser()
        p.feed("event: snapshot")
        assertNull(p.feed("")) // no data accumulated → no event
        p.feed("data: ok")
        val ev = p.feed("")
        assertEquals("ok", ev!!.data)
    }

    @Test
    fun dataWithoutSpaceAfterColon() {
        val p = SseParser()
        p.feed("data:raw")
        val ev = p.feed("")
        assertEquals("raw", ev!!.data)
    }

    @Test
    fun idWithoutSpaceAndEmptyIdClears() {
        val p = SseParser()
        p.feed("id:9")
        assertEquals("9", p.lastEventId)
        p.feed("id:")
        assertNull(p.lastEventId)
    }

    @Test
    fun carriageReturnStripped() {
        val p = SseParser()
        p.feed("event: snapshot\r")
        p.feed("data: x\r")
        val ev = p.feed("")
        assertEquals("snapshot", ev!!.event)
        assertEquals("x", ev.data)
    }

    @Test
    fun sequentialEventsOnSameConnection() {
        val p = SseParser()
        val out = ArrayList<String>()
        val lines = listOf(
            "id: 1", "event: snapshot", "data: A", "",
            "id: 2", "event: notification", "data: B", "",
            "event: heartbeat", "data: C", "",
        )
        for (l in lines) p.feed(l)?.let { out.add(it.event + "=" + it.data) }
        assertEquals(listOf("snapshot=A", "notification=B", "heartbeat=C"), out)
        assertEquals("2", p.lastEventId)
    }
}
