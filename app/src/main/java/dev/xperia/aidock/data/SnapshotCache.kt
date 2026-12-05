package dev.xperia.aidock.data

import java.io.File
import java.security.MessageDigest
import org.json.JSONObject

/**
 * Persists the last-good snapshot JSON to app-private storage so the UI can
 * render offline / across process restarts. Write+rename for crash safety.
 *
 * G25.2/R7: the raw snapshot is stored inside a small envelope together with
 * the PAIRING identity it belongs to ([pairingIdentity]: the provisioned
 * cert's SHA-256 fingerprint, or a SHA-256 hash of the token when no cert
 * pin is present — never the token itself). A cache written for one pairing
 * is never shown to another (after re-provisioning to a second PC, even on
 * the same port, the old data is unreachable); old-format files (plain
 * snapshot JSON or the endpoint-keyed envelope) are treated as no cache.
 */
class SnapshotCache(private val dir: File) {

    private val file = File(dir, "last_snapshot.json")
    private val tmp = File(dir, "last_snapshot.json.tmp")

    @Synchronized
    fun write(json: String, pairing: String) {
        try {
            // Body is stored as a JSON string value: round-trips byte-exact.
            val envelope = JSONObject()
                .put("pairing", pairing)
                .put("body", json)
                .toString()
            tmp.writeText(envelope, Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                // rename can fail across some filesystems; fall back to copy
                file.writeText(envelope, Charsets.UTF_8)
                tmp.delete()
            }
        } catch (_: Exception) {
            // cache is best-effort; never crash on it
        }
    }

    /** Raw snapshot body iff cached for [pairing]; else null (treated as empty). */
    @Synchronized
    fun readFor(pairing: String): String? {
        val o = try {
            if (!file.exists()) return null
            JSONObject(file.readText(Charsets.UTF_8))
        } catch (_: Exception) {
            return null
        }
        // Old-format (plain snapshot JSON / endpoint envelope) -> no cache.
        val cachedPairing = o.opt("pairing") as? String ?: return null
        val body = o.opt("body") as? String ?: return null
        return if (cachedPairing == pairing) body else null
    }

    companion object {
        /**
         * Cache identity for a PAIRING (R7): SHA-256 fingerprint of the
         * provisioned cert (PEM `files/lan_cert.pem`) when present
         * (preferred) — else a SHA-256 HASH of [token] (NEVER the token
         * itself). Same pairing shares the cache across USB/LAN; a different
         * pairing produces a different key, so old data is unreachable.
         */
        fun pairingIdentity(certPem: ByteArray?, token: String): String {
            val cert = certPem?.let { runCatching { LanTls.parseCert(it) }.getOrNull() }
            val material = cert?.encoded ?: token.toByteArray(Charsets.UTF_8)
            return MessageDigest.getInstance("SHA-256").digest(material)
                .joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
        }
    }
}
