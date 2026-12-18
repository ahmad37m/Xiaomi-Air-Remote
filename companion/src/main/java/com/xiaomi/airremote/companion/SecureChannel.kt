package com.xiaomi.airremote.companion

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.math.BigInteger
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Date
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import javax.security.auth.x500.X500Principal

/**
 * TLS identity and certificate pinning for the Wi-Fi channel.
 *
 * The companion holds a self-signed RSA certificate in AndroidKeyStore
 * (private key never leaves the keystore) and serves TLS 1.2 with
 * mandatory client certificates on the same port 8765. There is no CA:
 * trust is the pinned SHA-256 fingerprint of the phone certificate,
 * recorded TOFU-style only while the pairing window is open (or once,
 * as a migration, on the first HMAC-valid request after upgrading
 * from the pre-TLS version). Any different fingerprint is rejected
 * before a request is executed. The phone mirrors this for our cert.
 */
object SecureChannel {
    private const val ALIAS = "mi_remote_companion_tls"
    private const val PREFS = "secure_channel"
    private const val KEY_PINNED_CLIENT = "pinned_client_fp"
    private const val KEY_PIN_REQUIRED = "pin_required"
    private const val AUDIT_FILE = "audit.log"
    private const val AUDIT_MAX_BYTES = 128 * 1024

    @Volatile private var sslContext: SSLContext? = null

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun fingerprint(certEncoded: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(certEncoded)
            .joinToString("") { "%02x".format(it) }

    /** Our own certificate fingerprint, for display on the TV screen. */
    fun ownFingerprint(context: Context): String =
        fingerprint(identityCertificate().encoded)

    fun pinnedClientFingerprint(context: Context): String? =
        prefs(context).getString(KEY_PINNED_CLIENT, null)

    /**
     * True once pairing (or the one-time migration pin) has happened
     * or after unpair: from then on a missing pin means "pair first",
     * never silent TOFU.
     */
    fun pinRequired(context: Context): Boolean =
        prefs(context).getBoolean(KEY_PIN_REQUIRED, false)

    fun pinClient(context: Context, fingerprint: String) {
        prefs(context).edit()
            .putString(KEY_PINNED_CLIENT, fingerprint)
            .putBoolean(KEY_PIN_REQUIRED, true)
            .apply()
    }

    /** Unpair: forget the phone certificate and require re-pairing. */
    fun clearPairingPins(context: Context) {
        prefs(context).edit()
            .remove(KEY_PINNED_CLIENT)
            .putBoolean(KEY_PIN_REQUIRED, true)
            .apply()
    }

    /** Fingerprint of the certificate the peer presented, if any. */
    fun peerFingerprint(socket: SSLSocket): String? = runCatching {
        val cert = socket.session.peerCertificates
            .firstOrNull() as? X509Certificate ?: return null
        fingerprint(cert.encoded)
    }.getOrNull()

    /**
     * TLS server socket on [port] requiring a client certificate.
     * The trust manager accepts any certificate at handshake time;
     * authorization is the fingerprint pin + HMAC check the caller
     * performs after the handshake, before executing anything.
     */
    fun serverSocket(context: Context, port: Int): SSLServerSocket {
        val socket = tlsContext().serverSocketFactory
            .createServerSocket(port) as SSLServerSocket
        socket.needClientAuth = true
        val tls12 = socket.supportedProtocols
            .filter { it == "TLSv1.2" }.toTypedArray()
        if (tls12.isNotEmpty()) socket.enabledProtocols = tls12
        val strong = socket.supportedCipherSuites.filter {
            it == "TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256" ||
                it == "TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384"
        }.toTypedArray()
        if (strong.isNotEmpty()) socket.enabledCipherSuites = strong
        return socket
    }

    @Synchronized
    @android.annotation.SuppressLint(
        "CustomX509TrustManager", "TrustAllX509TrustManager"
    )
    private fun tlsContext(): SSLContext {
        sslContext?.let { return it }
        ensureIdentity()
        val keyStore = KeyStore.getInstance("AndroidKeyStore")
            .apply { load(null) }
        val keyManagers = KeyManagerFactory.getInstance(
            KeyManagerFactory.getDefaultAlgorithm()
        ).apply { init(keyStore, null) }
        val context = SSLContext.getInstance("TLS")
        context.init(
            keyManagers.keyManagers,
            arrayOf<TrustManager>(acceptAnyTrustManager()),
            SecureRandom()
        )
        sslContext = context
        return context
    }

    // Trust is not CA-based: the peer certificate fingerprint is
    // pinned and verified right after the handshake, before any
    // request is sent or executed.
    @android.annotation.SuppressLint(
        "CustomX509TrustManager", "TrustAllX509TrustManager"
    )
    private fun acceptAnyTrustManager(): X509TrustManager =
        object : X509TrustManager {
            override fun checkClientTrusted(
                chain: Array<out X509Certificate>?, authType: String?
            ) = Unit

            override fun checkServerTrusted(
                chain: Array<out X509Certificate>?, authType: String?
            ) = Unit

            override fun getAcceptedIssuers(): Array<X509Certificate> =
                emptyArray()
        }

    private fun identityCertificate(): X509Certificate {
        ensureIdentity()
        val keyStore = KeyStore.getInstance("AndroidKeyStore")
            .apply { load(null) }
        return keyStore.getCertificate(ALIAS) as X509Certificate
    }

    @Synchronized
    private fun ensureIdentity() {
        val keyStore = KeyStore.getInstance("AndroidKeyStore")
            .apply { load(null) }
        if (keyStore.containsAlias(ALIAS) &&
            keyStore.getCertificate(ALIAS) != null
        ) return
        val now = System.currentTimeMillis()
        val spec = KeyGenParameterSpec.Builder(
            ALIAS, KeyProperties.PURPOSE_SIGN
        )
            .setKeySize(2048)
            .setDigests(
                KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA512
            )
            .setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1)
            .setCertificateSubject(X500Principal("CN=Mi Remote Companion"))
            .setCertificateSerialNumber(
                BigInteger(63, SecureRandom()).add(BigInteger.ONE)
            )
            .setCertificateNotBefore(Date(now - 86_400_000L))
            .setCertificateNotAfter(
                Date(now + 10L * 365 * 86_400_000L)
            )
            .build()
        java.security.KeyPairGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_RSA, "AndroidKeyStore"
        ).apply { initialize(spec) }.generateKeyPair()
    }

    /**
     * Append one sensitive-action line to the internal audit log,
     * trimmed to a bounded size. Never log typed text or tokens;
     * callers pass lengths / package / file names only.
     */
    @Synchronized
    fun audit(context: Context, source: String, action: String, detail: String) {
        runCatching {
            val file = java.io.File(context.filesDir, AUDIT_FILE)
            val line = "${System.currentTimeMillis()} $source $action " +
                detail.replace('\n', ' ').take(200) + "\n"
            file.appendText(line, Charsets.UTF_8)
            if (file.length() > AUDIT_MAX_BYTES) {
                val kept = file.readLines(Charsets.UTF_8).takeLast(500)
                file.writeText(
                    kept.joinToString("\n", postfix = "\n"),
                    Charsets.UTF_8
                )
            }
        }
    }

    /** Most recent audit lines, for a future on-TV viewer. */
    fun auditLog(context: Context): List<String> = runCatching {
        java.io.File(context.filesDir, AUDIT_FILE)
            .readLines(Charsets.UTF_8).takeLast(200)
    }.getOrDefault(emptyList())
}
