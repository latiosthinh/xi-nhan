package dev.xperia.aidock

import dev.xperia.aidock.data.ProjectPins
import dev.xperia.aidock.data.Session
import dev.xperia.aidock.data.SessionState
import dev.xperia.aidock.data.SnapshotParser
import dev.xperia.aidock.ui.SessionPresentation
import dev.xperia.aidock.ui.SessionPresentation.GridLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Multi-PC hub view: host parsing, (host, project) keying, header label, pin migration. */
class MultiPcTest {

    private val nowMs = 1_800_000_000_000L

    /** Seconds after the helper sessions' last activity (2026-12-07T10:00:00Z): awake. */
    private val activeNowMs = java.time.Instant.parse("2026-12-07T10:00:30Z").toEpochMilli()

    private fun session(id: String, project: String, host: String? = null, state: SessionState = SessionState.WORKING) =
        Session(
            opaqueId = id,
            project = project,
            state = state,
            lastActivity = "2026-12-07T10:00:00Z",
            model = null,
            tokens = null,
            lastActivityAt = "2026-12-07T10:00:00Z",
            host = host,
        )

    private val hubJson = """
        {
          "schemaVersion": 1, "streamId": "s", "revision": 4,
          "observedAt": "2026-12-07T10:00:00Z", "timeZone": "Asia/Bangkok",
          "hostName": "STUDIO", "petState": "idle",
          "hosts": [
            {"name": "STUDIO", "online": true, "lastSeen": "2026-12-07T10:00:00Z"},
            {"name": "LAPTOP", "online": false, "lastSeen": null}
          ],
          "providers": [{
            "id": "claude", "displayName": "Claude", "logoKey": "claude", "petKey": "claude",
            "state": "ok", "sessions": [
              {"opaqueId": "s-aaaaaaaa", "project": "/w/nebula", "state": "working",
               "lastActivity": "2026-12-07T10:00:00Z", "host": "STUDIO", "tokens": null},
              {"opaqueId": "p~laptop~s-bbbbbbbb", "project": "/w/nebula", "state": "idle",
               "lastActivity": "2026-12-07T10:00:00Z", "host": "LAPTOP", "tokens": null}
            ]
          }],
          "notifications": [
            {"id": "n-1", "providerId": "claude", "sessionId": "s-aaaaaaaa", "project": "nebula",
             "kind": "finished", "occurredAt": "2026-12-07T10:00:00Z", "host": "STUDIO"}
          ]
        }
    """.trimIndent()

    @Test
    fun parsesHostsHostAndNotificationHost() {
        val s = SnapshotParser.parseSnapshot(hubJson)
        assertEquals(listOf("STUDIO", "LAPTOP"), s.hosts?.map { it.name })
        assertEquals(listOf(true, false), s.hosts?.map { it.online })
        assertTrue(s.isMultiHost)
        val sessions = s.providers.single().sessions
        assertEquals(listOf("STUDIO", "LAPTOP"), sessions.map { it.host })
        assertEquals("STUDIO", s.notifications.single().host)
    }

    @Test
    fun singlePcSnapshotHasNoHostsAndStaysSingle() {
        val single = """
            {
              "schemaVersion": 1, "streamId": "s", "revision": 4,
              "observedAt": "2026-12-07T10:00:00Z", "hostName": "STUDIO", "petState": "idle",
              "providers": [{
                "id": "claude", "state": "ok", "sessions": [
                  {"opaqueId": "s-aaaaaaaa", "project": "/w/nebula", "state": "working",
                   "lastActivity": "2026-12-07T10:00:00Z", "tokens": null}
                ]
              }],
              "notifications": []
            }
        """.trimIndent()
        val s = SnapshotParser.parseSnapshot(single)
        assertNull(s.hosts)
        assertFalse(s.isMultiHost)
        assertTrue(s.providers.single().sessions.all { it.host == null })
    }

    @Test
    fun singleHostListIsNotMultiHost() {
        val one = """
            {"schemaVersion": 1, "streamId": "s", "revision": 1, "observedAt": "2026-12-07T10:00:00Z",
             "hostName": "STUDIO", "petState": "idle", "providers": [], "notifications": [],
             "hosts": [{"name": "STUDIO", "online": true, "lastSeen": null}]}
        """.trimIndent()
        val s = SnapshotParser.parseSnapshot(one)
        assertEquals(1, s.hosts?.size)
        assertFalse(s.isMultiHost)
    }

    @Test
    fun sameRepoOnTwoPcsIsTwoGroups() {
        val sessions = listOf(
            session("a", "/w/nebula", host = "STUDIO"),
            session("b", "C:\\x\\nebula", host = "LAPTOP"),
        )
        val groups = SessionPresentation.groupProjects(sessions)
        assertEquals(listOf("STUDIO/nebula", "LAPTOP/nebula"), groups.map { it.name })
        assertEquals(listOf("nebula", "nebula"), groups.map { it.label })
        assertEquals(listOf("STUDIO", "LAPTOP"), groups.map { it.host })
    }

    @Test
    fun singlePcKeysStayThePlainFolder() {
        val sessions = listOf(session("a", "/w/nebula"), session("b", "/w/nebula"), session("c", "/w/docs"))
        val groups = SessionPresentation.groupProjects(sessions)
        assertEquals(listOf("nebula", "docs"), groups.map { it.name })
        assertEquals(listOf("nebula", "docs"), groups.map { it.label })
        assertNull(groups.first().host)
    }

    @Test
    fun projectLevelShowsOnlyThatPcsSessionsWithHostLabel() {
        val sessions = listOf(
            session("a", "/w/nebula", host = "STUDIO"),
            session("b", "/w/nebula", host = "LAPTOP"),
        )
        val model = SessionPresentation.gridModel(
            sessions = sessions,
            level = GridLevel.Project("LAPTOP/nebula"),
            page = 0,
            nowMs = activeNowMs, // sessions are fresh here, not sleeping
        )
        assertEquals(1, model.itemCount)
        assertEquals("nebula", model.projectLabel)
        assertEquals("LAPTOP", model.projectHost)
        assertEquals("LAPTOP", model.tiles.single().host)
    }

    @Test
    fun singlePcTileHasNoHostCaptionAndPlainTitle() {
        val model = SessionPresentation.gridModel(
            sessions = listOf(session("a", "/w/nebula")),
            level = GridLevel.Projects,
            page = 0,
            nowMs = activeNowMs, // the session is fresh here, not sleeping
        )
        val tile = model.tiles.single()
        assertEquals("", tile.host)
        assertEquals("nebula", tile.title)
        assertEquals("nebula", tile.key)
    }

    @Test
    fun projectKeyUsesHostOnlyWhenPresent() {
        assertEquals("nebula", SessionPresentation.projectKey(session("a", "/w/nebula")))
        assertEquals("STUDIO/nebula", SessionPresentation.projectKey(session("a", "/w/nebula", host = "STUDIO")))
        assertEquals("nebula", SessionPresentation.projectKey(session("a", "/w/nebula", host = "")))
    }

    @Test
    fun pinsSavedBeforeMultiPcMigrateToTheHubPc() {
        var saved: Set<String> = emptySet()
        val pins = ProjectPins(setOf("nebula", "docs"), save = { saved = it })
        pins.migrateToHost("STUDIO")
        assertEquals(setOf("STUDIO/nebula", "STUDIO/docs"), pins.snapshot())
        assertEquals(setOf("STUDIO/nebula", "STUDIO/docs"), saved)
        pins.migrateToHost("LAPTOP")
        assertEquals(setOf("STUDIO/nebula", "STUDIO/docs"), pins.snapshot())
    }

    @Test
    fun pinnedGroupMatchesMultiPcKey() {
        val pins = ProjectPins(setOf("LAPTOP/nebula"))
        val groups = SessionPresentation.groupProjects(
            listOf(session("a", "/w/nebula", host = "STUDIO"), session("b", "/w/nebula", host = "LAPTOP")),
        )
        assertEquals(listOf(false, true), groups.map { pins.isPinned(it.name) })
        assertFalse(pins.isPinned("nebula"))
    }
}
