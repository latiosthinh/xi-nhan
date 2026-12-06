package dev.xperia.aidock

import dev.xperia.aidock.data.LanTls
import dev.xperia.aidock.data.Transport
import dev.xperia.aidock.data.UsbFallback
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyFactory
import java.security.KeyStore
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * LAN TLS pinning policy (finding 3): trust only a single-cert chain whose
 * leaf is exactly the provisioned agent certificate (leaf-exact pin — a
 * longer chain containing the pinned cert is rejected), hostname verifier
 * scoped to the provisioned host and the USB loopback base.
 *
 * R4: both endpoints are HTTPS behind the pinned cert; the G24 switch-back
 * watchdog only decides on an AUTHENTICATED pinned-TLS 200 probe — a bare
 * TCP connect must never trigger it.
 *
 * Fixtures are synthetic self-signed certs (not secrets) generated once
 * with openssl and committed under src/test/resources. Mini servers are raw
 * sockets (javax.net.ssl) so the tests need no jdk.httpserver module.
 */
class LanTlsTest {

    /**
     * Robolectric's init (any earlier class in this worker) prepends
     * android-all's Conscrypt/BC providers to the JVM-global Security list
     * (see ApiClientPairingRaceTest); Conscrypt's handshake blocks forever on
     * a bare TCP server instead of honouring the probe's SO_TIMEOUT. Restore
     * the JDK TLS stack before touching sockets.
     */
    @Before
    fun restoreJdkTlsProviders() {
        java.security.Security.removeProvider("Conscrypt")
        java.security.Security.removeProvider("BC")
    }

    private fun resource(name: String): ByteArray =
        checkNotNull(javaClass.getResourceAsStream(name)) { "missing fixture $name" }
            .readBytes()

    private fun cert(resource: String): X509Certificate =
        CertificateFactory.getInstance("X.509")
            .generateCertificate(resource(resource).inputStream()) as X509Certificate

    private val pinnedPem: ByteArray
        get() = resource("/lan_cert.crt")

    /** Test HTTPS server cert; doubles as the "provisioned" pin in probe tests. */
    private val loopPem: ByteArray
        get() = resource("/loop_cert.pem")

    private fun verifier(host: String = "192.168.1.50"): HostnameVerifier =
        LanTls.hostnameVerifier(host)

    // ------------------------------------------------------------------ trust

    @Test
    fun trustManagerAcceptsExactPinnedLeaf() {
        val pinned = cert("/lan_cert.crt")
        LanTls.trustManager(pinned).checkServerTrusted(arrayOf(pinned), "RSA")
    }

    @Test
    fun trustManagerRejectsPinnedCertAppendedToAttackerChain() {
        val pinned = cert("/lan_cert.crt")
        val other = cert("/lan_cert_other.crt")
        val tm = LanTls.trustManager(pinned)
        // Attacker leaf first, public pinned cert appended — must reject.
        assertThrows(CertificateException::class.java) {
            tm.checkServerTrusted(arrayOf(other, pinned), "RSA")
        }
        // Pinned cert first, other appended — must reject too.
        assertThrows(CertificateException::class.java) {
            tm.checkServerTrusted(arrayOf(pinned, other), "RSA")
        }
    }

    @Test
    fun trustManagerRejectsOtherSelfSignedCert() {
        val pinned = cert("/lan_cert.crt")
        val other = cert("/lan_cert_other.crt")
        assertThrows(CertificateException::class.java) {
            LanTls.trustManager(pinned).checkServerTrusted(arrayOf(other), "RSA")
        }
    }

    @Test
    fun trustManagerRejectsEmptyAndNullChains() {
        val pinned = cert("/lan_cert.crt")
        val tm = LanTls.trustManager(pinned)
        assertThrows(CertificateException::class.java) {
            tm.checkServerTrusted(arrayOf(), "RSA")
        }
        assertThrows(CertificateException::class.java) {
            tm.checkServerTrusted(null, "RSA")
        }
    }

    @Test
    fun socketFactoryBuildsFromPinnedPemAndRejectsGarbage() {
        assertNotNull(LanTls.socketFactory(pinnedPem))
        assertThrows(Exception::class.java) {
            LanTls.socketFactory("not a certificate".toByteArray())
        }
    }

    // -------------------------------------------------------------- hostname

    @Test
    fun hostnameVerifierAcceptsProvisionedHostAndLoopbackBase() {
        val v = verifier("192.168.1.50")
        assertTrue(v.verify("192.168.1.50", null))
        // R4: the USB base is https://127.0.0.1 — the cert is the trust anchor
        assertTrue(v.verify("127.0.0.1", null))
        assertFalse(v.verify("127.0.0.2", null))
        assertFalse(v.verify("192.168.1.51", null))
        assertFalse(v.verify("localhost", null))
        assertFalse(v.verify("", null))
        assertFalse(v.verify("xperia-ai-dock", null)) // cert CN is not the pin
    }

    @Test
    fun hostnameVerifierIsCaseInsensitiveAndBlankMatchesOnlyLoopback() {
        val v = verifier("Living-Room.Local")
        assertTrue(v.verify("living-room.local", null))
        assertTrue(v.verify("LIVING-ROOM.LOCAL", null))
        assertFalse(v.verify("living-room.local.evil", null))
        val blank = verifier("")
        assertTrue(blank.verify("127.0.0.1", null)) // USB base always (R4)
        assertFalse(blank.verify("", null))
        assertFalse(blank.verify("192.168.1.50", null))
    }

    // ------------------------------------------------- R4 authenticated probe

    private fun serverContext(): SSLContext {
        val cert = cert("/loop_cert.pem")
        val keyText = String(resource("/loop_key.pem"), Charsets.UTF_8)
            .replace("-----BEGIN PRIVATE KEY-----", "")
            .replace("-----END PRIVATE KEY-----", "")
            .replace("\\s".toRegex(), "")
        val key = KeyFactory.getInstance("RSA")
            .generatePrivate(PKCS8EncodedKeySpec(Base64.getDecoder().decode(keyText)))
        val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setKeyEntry("loop", key, null, arrayOf(cert))
        }
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(ks, null)
        return SSLContext.getInstance("TLS").apply { init(kmf.keyManagers, null, null) }
    }

    /** Accept loop answering every request with `HTTP/1.1 <status> X`. */
    private fun serve(socket: ServerSocket, status: Int) {
        Thread {
            try {
                while (true) {
                    val client = socket.accept()
                    Thread {
                        try {
                            client.use { c ->
                                c.soTimeout = 5_000
                                val buf = ByteArray(8192)
                                c.getInputStream().read(buf) // consume request
                                val body = "{}"
                                val resp = "HTTP/1.1 $status X\r\n" +
                                    "Content-Length: ${body.length}\r\n" +
                                    "Connection: close\r\n\r\n$body"
                                c.getOutputStream().write(resp.toByteArray())
                                c.getOutputStream().flush()
                            }
                        } catch (_: Exception) {
                        }
                    }.apply { isDaemon = true }.start()
                }
            } catch (_: Exception) {
                // socket closed at test end
            }
        }.apply { isDaemon = true }.start()
    }

    /** HTTPS mini-server serving with the [loopPem] cert; caller closes it. */
    private fun startHttps(status: Int): ServerSocket {
        val socket = serverContext().serverSocketFactory
            .createServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        serve(socket, status)
        return socket
    }

    /** Plain-HTTP mini-server: accepts bare TCP but speaks no TLS. */
    private fun startPlain(status: Int): ServerSocket {
        val socket = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        serve(socket, status)
        return socket
    }

    @Test
    fun usbProbeSwitchesBackOnlyOnPinnedTls200() {
        startHttps(200).use { server ->
            val port = server.localPort
            assertTrue(UsbFallback.reachable(port, "s3cret-token-0123456789", loopPem))
            assertTrue(UsbFallback.shouldSwitchToUsb(Transport.LAN, true))
        }
    }

    @Test
    fun usbProbeRequiresPinAndFailsClosedWithoutOne() {
        startHttps(200).use { server ->
            val port = server.localPort
            // wrong pin (another cert): handshake must fail -> no switch-back
            assertFalse(UsbFallback.reachable(port, "s3cret-token-0123456789", pinnedPem))
            // no pin at all: fail closed
            assertFalse(UsbFallback.reachable(port, "s3cret-token-0123456789", null))
            assertFalse(UsbFallback.shouldSwitchToUsb(Transport.LAN, false))
        }
    }

    @Test
    fun usbProbeRejectsNon200() {
        for (status in intArrayOf(401, 500)) {
            startHttps(status).use { server ->
                assertFalse(
                    UsbFallback.reachable(server.localPort, "s3cret-token-0123456789", loopPem),
                )
                assertFalse(UsbFallback.shouldSwitchToUsb(Transport.LAN, false))
            }
        }
    }

    @Test
    fun bareTcpConnectDoesNotTriggerSwitchBack() {
        // A plain-HTTP server accepts TCP connects fine (the old bare probe
        // says "reachable"); the watchdog's authenticated probe must NOT.
        startPlain(200).use { server ->
            val port = server.localPort
            Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 500) }
            assertFalse(UsbFallback.reachable(port, "s3cret-token-0123456789", loopPem))
            assertFalse(UsbFallback.reachable(port, "s3cret-token-0123456789", null))
            assertFalse(UsbFallback.shouldSwitchToUsb(Transport.LAN, false))
        }
    }
}
