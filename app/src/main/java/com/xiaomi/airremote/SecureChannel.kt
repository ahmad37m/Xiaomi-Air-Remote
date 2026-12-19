package com.xiaomi.airremote

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.math.BigInteger
import java.net.InetSocketAddress
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Date
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import javax.security.auth.x500.X500Principal

/**
 * Request authentication without sending the pairing token.
 *
 * The token itself is only ever received once, from /pair inside TLS
 * during the pairing window. Every later request carries a random
 * nonce plus HMAC-SHA256 over (nonce, path, material) where material
 * is the hex SHA-256 of the body, or the file name for upload /
 * download. BLE commands carry HMAC over the complete canonical body.
 *
 * MUST stay byte-identical to the companion copy in
 * companion/.../Protocol.kt; both test suites pin the same vectors.
 */
object HmacAuth {
    private fun hex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it) }

    fun sha256Hex(bytes: ByteArray): String =
        hex(MessageDigest.getInstance("SHA-256").digest(bytes))

    fun hmacSha256Hex(key: ByteArray, message: ByteArray): String {
        val mac = javax.crypto.Mac.getInstance("HmacSHA256")
        mac.init(javax.crypto.spec.SecretKeySpec(key, "HmacSHA256"))
        return hex(mac.doFinal(message))
    }

    /** Domain-separated key derived from the pairing token. */
    fun deriveKey(token: String): ByteArray =
        MessageDigest.getInstance("SHA-256")
            .digest("mi-remote-hmac-v1:$token".toByteArray(Charsets.UTF_8))

    fun bodyHash(body: ByteArray): String = sha256Hex(body)

    /** Material for body-less requests (/status, /mic). */
    val EMPTY_BODY_HASH: String = sha256Hex(ByteArray(0))

    fun requestSignature(
        token: String, nonce: String, path: String, material: String
    ): String = hmacSha256Hex(
        deriveKey(token),
        "$nonce\n$path\n$material".toByteArray(Charsets.UTF_8)
    )

    /**
     * BLE construction, byte-identical to BleCommandSigner and the
     * companion: key = SHA-256(token), message = "ble-v2\n" + the
     * complete canonical JSON body minus the sig field.
     */
    fun bleSignature(token: String, canonicalBody: String): String =
        hmacSha256Hex(
            MessageDigest.getInstance("SHA-256")
                .digest(token.toByteArray(Charsets.UTF_8)),
            ("ble-v2\n" + canonicalBody).toByteArray(Charsets.UTF_8)
        )

    /** Mic packet tag key, bound to one authenticated session. */
    fun micTag(
        token: String, sessionId: String, packet: ByteArray
    ): ByteArray {
        val key = MessageDigest.getInstance("SHA-256")
            .digest(
                "mi-remote-mic-v1:$token:$sessionId"
                    .toByteArray(Charsets.UTF_8)
            )
        val mac = javax.crypto.Mac.getInstance("HmacSHA256")
        mac.init(javax.crypto.spec.SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(packet).copyOf(8)
    }

    /** Constant-time comparison of a presented hex signature. */
    fun verify(expectedHex: String, presented: String?): Boolean {
        if (presented.isNullOrBlank()) return false
        return MessageDigest.isEqual(
            expectedHex.toByteArray(Charsets.UTF_8),
            presented.trim().lowercase().toByteArray(Charsets.UTF_8)
        )
    }

    /** 128-bit random nonce, hex. Fresh for every request attempt. */
    fun newNonce(): String =
        hex(ByteArray(16).also { SecureRandom().nextBytes(it) })

    /** Command timestamp must be within +/-5 minutes of our clock. */
    fun isTimestampFresh(
        ts: Long?, nowMs: Long, windowMs: Long = 300_000L
    ): Boolean = ts != null && kotlin.math.abs(nowMs - ts) <= windowMs
}

/**
 * TLS identity and certificate pinning for the Wi-Fi channel.
 *
 * The phone holds a self-signed RSA client certificate in
 * AndroidKeyStore and connects with mutual TLS 1.2 to the companion
 * on port 8765. There is no CA: trust is the pinned SHA-256
 * fingerprint of the companion certificate, recorded TOFU-style only
 * during pairing (or once, as a migration, on the first connection
 * after upgrading from the pre-TLS version while already holding a
 * token). Any different fingerprint aborts the connection before a
 * single request byte is sent. The companion mirrors this for our
 * client certificate.
 */
object SecureChannel {
    private const val ALIAS = "mi_remote_phone_tls"
    private const val PREFS = "secure_channel"
    private const val KEY_PINNED_SERVER = "pinned_server_fp"
    private const val KEY_PIN_REQUIRED = "pin_required"

    @Volatile private var appContext: Context? = null
    @Volatile private var sslContext: SSLContext? = null
    @Volatile private var pendingPairingFingerprint: String? = null

    /** Persist the fingerprint seen during a successful /pair. */
    fun confirmPairingPin() {
        val presented = pendingPairingFingerprint ?: return
        pendingPairingFingerprint = null
        prefs().edit()
            .putString(KEY_PINNED_SERVER, presented)
            .putBoolean(KEY_PIN_REQUIRED, true)
            .apply()
    }

    /** Must be called once (e.g. from MainActivity.onCreate). */
    fun init(context: Context) {
        appContext = context.applicationContext
    }

    private fun context(): Context = appContext
        ?: throw IllegalStateException(
            "CompanionClient.init(context) لم تُستدعَ بعد"
        )

    private fun prefs() =
        context().getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun pinnedFingerprint(): String? =
        prefs().getString(KEY_PINNED_SERVER, null)

    /** Unpair locally: forget the TV certificate, require re-pairing. */
    fun clearPairing() {
        prefs().edit()
            .remove(KEY_PINNED_SERVER)
            .putBoolean(KEY_PIN_REQUIRED, true)
            .apply()
    }

    /** Our own client-certificate fingerprint, for display. */
    fun ownFingerprint(): String =
        fingerprint(identityCertificate().encoded)

    fun fingerprint(certEncoded: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(certEncoded)
            .joinToString("") { "%02x".format(it) }

    /**
     * Open a mutual-TLS connection and verify the companion's pinned
     * fingerprint before returning. [pairing] is true only for /pair,
     * the one moment a new fingerprint may be pinned. Throws
     * SecurityException on a fingerprint mismatch.
     */
    fun connect(
        host: String, port: Int, timeoutMs: Int, pairing: Boolean
    ): SSLSocket {
        val socket = tlsContext().socketFactory.createSocket() as SSLSocket
        try {
            socket.connect(InetSocketAddress(host, port), timeoutMs)
            socket.soTimeout = 5000
            val tls12 = socket.supportedProtocols
                .filter { it == "TLSv1.2" }.toTypedArray()
            if (tls12.isNotEmpty()) socket.enabledProtocols = tls12
            val strong = socket.supportedCipherSuites.filter {
                it == "TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256" ||
                    it == "TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384"
            }.toTypedArray()
            if (strong.isNotEmpty()) socket.enabledCipherSuites = strong
            socket.startHandshake()
            val peer = socket.session.peerCertificates
                .firstOrNull() as? X509Certificate
                ?: throw SecurityException("لا شهادة من الشاشة")
            val presented = fingerprint(peer.encoded)
            val pinned = pinnedFingerprint()
            when {
                pinned == presented -> Unit
                pinned != null -> throw SecurityException(
                    "بصمة شهادة الشاشة تغيّرت؛ ألغِ الإقران ثم أعد " +
                        "الإقران من تطبيق المرافق على الشاشة"
                )
                pairing ->
                    // Pin only once /pair actually returns the token
                    // (confirmPairingPin), so a closed-window attempt
                    // against a spoofed host cannot poison the pin.
                    pendingPairingFingerprint = presented
                !prefs().getBoolean(KEY_PIN_REQUIRED, false) ->
                    prefs().edit()
                        .putString(KEY_PINNED_SERVER, presented)
                        .putBoolean(KEY_PIN_REQUIRED, true)
                        .apply()
                else -> throw SecurityException(
                    "غير مقترن بالشاشة؛ افتح تطبيق المرافق على الشاشة " +
                        "للإقران"
                )
            }
            return socket
        } catch (error: Exception) {
            runCatching { socket.close() }
            throw error
        }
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
            .setCertificateSubject(X500Principal("CN=Mi Remote Phone"))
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
}
