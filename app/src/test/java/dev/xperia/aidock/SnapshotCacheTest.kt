package dev.xperia.aidock

import dev.xperia.aidock.data.SnapshotCache
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * G25.2 + R7: the cache never shows another pairing's data. The key is the
 * PAIRING identity (cert fingerprint preferred, token-hash fallback) — not
 * host:port — so a re-provisioned PC on the same port can't see old data.
 */
class SnapshotCacheTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun cache() = SnapshotCache(tmp.root)

    private fun certFixture(name: String): ByteArray =
        checkNotNull(javaClass.getResourceAsStream(name)) { "missing fixture $name" }
            .readBytes()

    private val identityA = "pairing-identity-A"
    private val identityB = "pairing-identity-B"

    @Test
    fun roundTripIsByteExactAndOnlyForItsPairing() {
        val body = """{"schemaVersion":1,"note":"quote \" backslash \\ tab \t unicode é","demo":true}"""
        cache().write(body, identityA)
        assertEquals(body, cache().readFor(identityA))
        // pairing B must never see pairing A's data
        assertNull(cache().readFor(identityB))
        assertNull(cache().readFor(""))
    }

    @Test
    fun switchingPcsWithTheSamePortShowsNoOldData() {
        // Both pairings' PCs serve on the SAME port (127.0.0.1:8765); the
        // cache is keyed by pairing identity, so PC A's data is unreachable
        // for PC B even though host:port matches.
        val idA = SnapshotCache.pairingIdentity(certFixture("/lan_cert.crt"), "t")
        val idB = SnapshotCache.pairingIdentity(certFixture("/lan_cert_other.crt"), "t")
        cache().write("A", idA)
        assertEquals("A", cache().readFor(idA)) // same pairing -> hit
        assertNull(cache().readFor(idB))        // different pairing -> empty
    }

    @Test
    fun tokenHashFallbackKeyNeverContainsTheRawToken() {
        val token = "raw-secret-token-0123456789abcdef"
        val key = SnapshotCache.pairingIdentity(null, token)
        assertFalse(key.contains(token)) // never the token itself
        // deterministic; the cert fingerprint wins when a pin is present
        assertEquals(key, SnapshotCache.pairingIdentity(null, token))
        val cert = certFixture("/lan_cert.crt")
        assertNotEquals(key, SnapshotCache.pairingIdentity(cert, token))
        assertEquals(
            SnapshotCache.pairingIdentity(cert, token),
            SnapshotCache.pairingIdentity(cert, "other-token"),
        )
    }

    @Test
    fun oldFormatFilesAreTreatedAsNoCache() {
        // pre-G25 cache: plain snapshot JSON, no envelope
        tmp.root.resolve("last_snapshot.json")
            .writeText("""{"schemaVersion":1,"providers":[]}""")
        assertNull(cache().readFor(identityA))
        // pre-R7 envelope: endpoint-keyed, not pairing-keyed
        tmp.root.resolve("last_snapshot.json")
            .writeText("""{"endpoint":"127.0.0.1:8765","body":"{}"}""")
        assertNull(cache().readFor(identityA))
    }

    @Test
    fun writeReplacesPreviousPairing() {
        cache().write("A", identityA)
        cache().write("B", identityB)
        assertNull(cache().readFor(identityA))
        assertEquals("B", cache().readFor(identityB))
    }

    @Test
    fun garbageFileIsNoCache() {
        tmp.root.resolve("last_snapshot.json").writeText("not json at all")
        assertNull(cache().readFor(identityA))
        // missing file too
        tmp.root.resolve("last_snapshot.json").delete()
        assertNull(cache().readFor(identityA))
    }
}
