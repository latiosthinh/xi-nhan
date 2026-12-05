package dev.xperia.aidock

import android.os.Looper
import dev.xperia.aidock.data.ApiClient
import dev.xperia.aidock.data.Settings
import dev.xperia.aidock.data.SnapshotCache
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * V8: an in-flight snapshot is cached under the identity of the connection
 * that AUTHENTICATED it. TLS authenticates the connection with the pin read
 * when it opens ([ApiClient.applyLanTls] captures that pairing identity);
 * the cache write ([ApiClient.acceptSnapshot]) must reuse the captured
 * identity. If reprovisioning swaps PC A's cert for PC B's while A's request
 * or stream is still active, A's snapshot must land under A's fingerprint —
 * never B's — so B's offline restart shows no cache (the
 * `switchingPcsWithTheSamePortShowsNoOldData` semantics).
 *
 * The race is reproduced on the real ApiClient seam: identity captured at
 * connection establishment (applyLanTls — it only reads the pin and arms the
 * socket factory, so the connection object is enough), pin file swapped to
 * PC B, then the response is delivered to acceptSnapshot. A late pin reread
 * at the cache write would attribute the snapshot to B and fail both asserts.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ApiClientPairingRaceTest {

    private fun resource(name: String): ByteArray =
        checkNotNull(javaClass.getResourceAsStream(name)) { "missing fixture $name" }.readBytes()

    private val token = "race-token-0123456789abcdef"

    /**
     * Robolectric's init prepends android-all's Conscrypt/BC providers to the
     * JVM-global [java.security.Security] list, which breaks the JDK TLS
     * stack for every later test in the same worker (SSLHandshakeException on
     * InetAddress.holder reflection). Restore the JDK providers.
     */
    @After
    fun restoreJdkTlsProviders() {
        java.security.Security.removeProvider("Conscrypt")
        java.security.Security.removeProvider("BC")
    }

    /** A valid non-demo snapshot (demo snapshots are never cached). */
    private val snapshotBody = """{"schemaVersion":1,"streamId":"s1","revision":1}"""

    @Test
    fun pairingSwapBetweenConnectAndResponseCachesUnderTheAuthenticatedIdentity() {
        val app = RuntimeEnvironment.getApplication()
        val certA = resource("/lan_cert.crt")
        val certB = resource("/lan_cert_other.crt")
        val pinFile = File(app.filesDir, "lan_cert.pem")

        // PC A is provisioned: its cert is the pin the handshake authenticates.
        pinFile.writeBytes(certA)
        val settings = Settings(app)
        settings.token = token
        val client = ApiClient.get(app, settings)

        // Connection establishment: applyLanTls captures the pairing identity
        // from the pin the handshake trusts — A's.
        val conn = URL("https://127.0.0.1:8765/v1/snapshot").openConnection() as HttpURLConnection
        val authed = client.applyLanTls(conn, "https://127.0.0.1:8765")
        val idA = SnapshotCache.pairingIdentity(certA, token)
        val idB = SnapshotCache.pairingIdentity(certB, token)
        assertEquals(idA, authed)
        assertNotEquals(idA, idB)

        // Reprovisioning replaces PC A's cert with PC B's WHILE A's request/
        // stream is still in flight — the current pin now reads as B.
        pinFile.writeBytes(certB)
        assertEquals(idB, SnapshotCache.pairingIdentity(pinFile.readBytes(), token))

        // Response delivered on the still-A connection: it must cache under
        // the identity of the connection that authenticated (A), not B.
        client.acceptSnapshot(snapshotBody, fromSse = false, authed)
        shadowOf(Looper.getMainLooper()).idle()

        val cache = SnapshotCache(app.filesDir)
        assertEquals(snapshotBody, cache.readFor(idA))
        // B's offline restart reads under B: no cache.
        assertNull(cache.readFor(idB))
    }
}
