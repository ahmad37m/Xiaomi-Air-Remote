package com.xiaomi.airremote

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.InputStream
import java.math.BigInteger
import java.net.InetSocketAddress
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPublicKey
import java.util.Calendar
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import javax.security.auth.x500.X500Principal

/**
 * Client for the Android TV Remote protocol v2, used only for Google
 * Assistant voice (push-to-talk from the phone microphone). HID and
 * Wireless ADB paths are untouched.
 *
 * Identity: a self-signed RSA-2048 client certificate generated in the
 * Android Keystore (private key never leaves the device / app storage).
 * The TV certificate is self-signed too; its SHA-256 fingerprint is pinned
 * at pairing time and enforced on every later session. During first
 * pairing the Polo secret cryptographically binds both certificates to
 * the code shown on the TV screen.
 *
 * All methods block; call them from a background thread.
 */
class AtvRemoteClient(context: Context) {

    private val prefs =
        context.getSharedPreferences("xiaomi_air_remote", Context.MODE_PRIVATE)

    @Volatile
    private var socket: SSLSocket? = null

    @Volatile
    private var readerThread: Thread? = null

    @Volatile
    private var activeFeatures = AtvRemoteProtocol.REQUESTED_FEATURES

    @Volatile
    private var configured = false

    private var readyLatch = CountDownLatch(1)

    @Volatile
    private var voiceSessionId: Int? = null

    private var voiceBeginLatch = CountDownLatch(1)

    @Volatile
    private var pendingVoiceSessionId: Int? = null

    val isPaired: Boolean
        get() = prefs.getBoolean(KEY_PAIRED, false) &&
            !prefs.getString(KEY_HOST, null).isNullOrBlank()

    val pairedHost: String?
        get() = prefs.getString(KEY_HOST, null)

    // ---- identity ----

    private fun ensureIdentity(): X509Certificate {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keyStore.getCertificate(ALIAS) as? X509Certificate)?.let { return it }
        val notBefore = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -1) }
        val notAfter = Calendar.getInstance().apply { add(Calendar.YEAR, 10) }
        val spec = KeyGenParameterSpec.Builder(
            ALIAS, KeyProperties.PURPOSE_SIGN
        )
            .setKeySize(2048)
            .setCertificateSubject(X500Principal("CN=Mi Remote"))
            .setCertificateSerialNumber(BigInteger.ONE)
            .setCertificateNotBefore(notBefore.time)
            .setCertificateNotAfter(notAfter.time)
            .setDigests(KeyProperties.DIGEST_SHA256)
            .setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1)
            .build()
        KeyPairGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_RSA, "AndroidKeyStore"
        ).apply {
            initialize(spec)
            generateKeyPair()
        }
        return keyStore.getCertificate(ALIAS) as X509Certificate
    }

    private fun sslContext(pinnedFingerprint: String?): SSLContext {
        ensureIdentity()
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val keyManagerFactory = KeyManagerFactory.getInstance(
            KeyManagerFactory.getDefaultAlgorithm()
        ).apply { init(keyStore, null) }
        val trustManager = object : X509TrustManager {
            override fun checkClientTrusted(
                chain: Array<out X509Certificate>?, authType: String?
            ) = Unit

            override fun checkServerTrusted(
                chain: Array<out X509Certificate>?, authType: String?
            ) {
                // TV certificates are self-signed, so chain validation is
                // impossible; after pairing we pin the exact certificate.
                if (pinnedFingerprint != null) {
                    val actual = chain?.firstOrNull()?.let { fingerprint(it) }
                    if (actual != pinnedFingerprint) {
                        throw java.security.cert.CertificateException(
                            "شهادة الشاشة تغيّرت عن الشهادة المقترنة"
                        )
                    }
                }
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        return SSLContext.getInstance("TLS").apply {
            init(keyManagerFactory.keyManagers, arrayOf<TrustManager>(trustManager), null)
        }
    }

    private fun fingerprint(cert: X509Certificate): String =
        MessageDigest.getInstance("SHA-256").digest(cert.encoded)
            .joinToString("") { "%02x".format(it) }

    private fun connect(host: String, port: Int, pinned: String?): SSLSocket {
        val sslSocket = sslContext(pinned).socketFactory.createSocket() as SSLSocket
        sslSocket.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
        sslSocket.soTimeout = READ_TIMEOUT_MS
        sslSocket.startHandshake()
        return sslSocket
    }

    private fun peerCertificate(socket: SSLSocket): X509Certificate =
        socket.session.peerCertificates.first() as X509Certificate

    // ---- framing ----

    private fun readFrame(input: InputStream): ByteArray {
        var length = 0L
        var shift = 0
        while (true) {
            val byte = input.read()
            if (byte < 0) throw IllegalStateException("أغلقت الشاشة الاتصال")
            length = length or ((byte and 0x7F).toLong() shl shift)
            if (byte and 0x80 == 0) break
            shift += 7
            if (shift > 28) throw IllegalStateException("إطار غير صالح من الشاشة")
        }
        if (length <= 0 || length > MAX_FRAME_BYTES) {
            throw IllegalStateException("حجم رسالة غير صالح من الشاشة")
        }
        val message = ByteArray(length.toInt())
        var read = 0
        while (read < message.size) {
            val count = input.read(message, read, message.size - read)
            if (count < 0) throw IllegalStateException("أغلقت الشاشة الاتصال")
            read += count
        }
        return message
    }

    private fun send(socket: SSLSocket, message: ByteArray) {
        synchronized(socket) {
            socket.outputStream.write(AtvRemoteProtocol.frame(message))
            socket.outputStream.flush()
        }
    }

    // ---- pairing (port 6467) ----

    /**
     * Runs the Polo pairing handshake. [requestCode] is called once the TV
     * shows the 6-character code; it must block until the user enters it
     * (return null/blank to cancel). On success the host and the TV
     * certificate fingerprint are saved.
     */
    fun pair(host: String, requestCode: () -> String?) {
        disconnect()
        val clientCert = ensureIdentity()
        val clientKey = clientCert.publicKey as RSAPublicKey
        connect(host, AtvRemoteProtocol.PAIRING_PORT, pinned = null).use { pairing ->
            val serverCert = peerCertificate(pairing)
            val serverKey = serverCert.publicKey as RSAPublicKey
            val input = pairing.inputStream

            send(pairing, AtvRemoteProtocol.pairingRequest("Mi Remote"))
            expectPairing(input, field = 11) // pairing_request_ack
            send(pairing, AtvRemoteProtocol.pairingOptions())
            expectPairing(input, field = 20) // options
            send(pairing, AtvRemoteProtocol.pairingConfiguration())
            expectPairing(input, field = 31) // configuration_ack: code on TV

            val code = requestCode()?.trim()
                ?: throw IllegalStateException("أُلغي الإقران")
            val secret = AtvRemoteProtocol.pairingSecretDigest(
                clientKey.modulus, clientKey.publicExponent,
                serverKey.modulus, serverKey.publicExponent,
                code
            ) ?: throw IllegalStateException(
                "رمز الإقران غير صحيح — تأكد من الرمز الظاهر على الشاشة"
            )
            send(pairing, AtvRemoteProtocol.pairingSecret(secret))
            expectPairing(input, field = 41) // secret_ack

            prefs.edit()
                .putBoolean(KEY_PAIRED, true)
                .putString(KEY_HOST, host)
                .putString(KEY_FINGERPRINT, fingerprint(serverCert))
                .apply()
        }
    }

    private fun expectPairing(input: InputStream, field: Int) {
        val message = readFrame(input)
        val status = AtvRemoteProtocol.pairingStatus(message)
        if (status != 200L || !AtvRemoteProtocol.pairingHasField(message, field)) {
            throw IllegalStateException(
                "رفضت الشاشة خطوة الإقران (الحالة ${status ?: "غير معروفة"})"
            )
        }
    }

    fun unpair() {
        disconnect()
        prefs.edit()
            .remove(KEY_PAIRED)
            .remove(KEY_HOST)
            .remove(KEY_FINGERPRINT)
            .apply()
        try {
            KeyStore.getInstance("AndroidKeyStore").apply {
                load(null)
                if (containsAlias(ALIAS)) deleteEntry(ALIAS)
            }
        } catch (_: Exception) {
        }
    }

    // ---- remote session (port 6466) ----

    /** Connects (or reuses) the remote session and waits until it is ready. */
    fun ensureConnected() {
        if (socket?.isConnected == true && socket?.isClosed == false && configured) {
            return
        }
        disconnect()
        val host = pairedHost
            ?: throw IllegalStateException("لم تُقترن الشاشة بعد لمساعد Google الصوتي")
        val pinned = prefs.getString(KEY_FINGERPRINT, null)
        val session = connect(host, AtvRemoteProtocol.REMOTE_PORT, pinned)
        socket = session
        configured = false
        activeFeatures = AtvRemoteProtocol.REQUESTED_FEATURES
        readyLatch = CountDownLatch(1)
        readerThread = Thread({ readLoop(session) }, "atv-remote-reader").apply {
            isDaemon = true
            start()
        }
        // The TV speaks first (remote_configure); remote_start means ready.
        // Proceed once configured even if start is slow, but never before
        // the configure exchange.
        val deadline = System.currentTimeMillis() + READY_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            if (readyLatch.await(200, TimeUnit.MILLISECONDS)) break
            if (socket !== session) {
                throw IllegalStateException("انقطع الاتصال بالشاشة")
            }
            if (configured &&
                System.currentTimeMillis() > deadline - READY_TIMEOUT_MS + CONFIGURE_GRACE_MS
            ) {
                break
            }
        }
        if (!configured) {
            disconnect()
            throw IllegalStateException(
                "لم تستجب خدمة الريموت على الشاشة — تأكد أن الشاشة تعمل " +
                    "وأن الهاتف على نفس شبكة Wi-Fi"
            )
        }
        if (activeFeatures and AtvRemoteProtocol.FEATURE_VOICE == 0) {
            throw IllegalStateException(
                "هذه الشاشة لا تعلن دعم الصوت عبر بروتوكول الريموت"
            )
        }
    }

    private fun readLoop(session: SSLSocket) {
        try {
            val input = session.inputStream
            while (socket === session && !session.isClosed) {
                val message = readFrame(input)
                when {
                    AtvRemoteProtocol.hasRemoteField(message, 1) -> {
                        val supported =
                            AtvRemoteProtocol.parseConfigureFeatures(message) ?: 0
                        activeFeatures =
                            AtvRemoteProtocol.REQUESTED_FEATURES and supported
                        send(
                            session,
                            AtvRemoteProtocol.remoteConfigure(
                                activeFeatures, "com.xiaomi.airremote", "1.1.0"
                            )
                        )
                        configured = true
                    }
                    AtvRemoteProtocol.hasRemoteField(message, 2) -> send(
                        session,
                        AtvRemoteProtocol.remoteSetActive(activeFeatures)
                    )
                    AtvRemoteProtocol.hasRemoteField(message, 8) -> {
                        val value = AtvRemoteProtocol.parsePingValue(message)
                        if (value != null) {
                            send(session, AtvRemoteProtocol.remotePong(value))
                        }
                    }
                    AtvRemoteProtocol.hasRemoteField(message, 30) -> {
                        pendingVoiceSessionId =
                            AtvRemoteProtocol.parseVoiceSessionId(message)
                        voiceBeginLatch.countDown()
                    }
                    AtvRemoteProtocol.hasRemoteField(message, 40) ->
                        readyLatch.countDown()
                }
            }
        } catch (_: Exception) {
            // Connection lost; the next ensureConnected() reconnects.
        } finally {
            if (socket === session) {
                socket = null
                configured = false
                voiceSessionId = null
                readyLatch.countDown()
                voiceBeginLatch.countDown()
            }
        }
    }

    fun disconnect() {
        val session = socket
        socket = null
        configured = false
        voiceSessionId = null
        try {
            session?.close()
        } catch (_: Exception) {
        }
        readerThread = null
    }

    // ---- voice ----

    /**
     * Opens a voice session: sends KEYCODE_SEARCH, waits for the TV's
     * remote_voice_begin, echoes it back, and returns the session id.
     * Stream PCM 16-bit mono 8 kHz via [sendVoiceChunk], then [endVoice].
     */
    fun startVoice(): Int {
        ensureConnected()
        val session = socket
            ?: throw IllegalStateException("انقطع الاتصال بالشاشة")
        if (voiceSessionId != null) {
            throw IllegalStateException("جلسة صوت جارية بالفعل")
        }
        pendingVoiceSessionId = null
        voiceBeginLatch = CountDownLatch(1)
        send(
            session,
            AtvRemoteProtocol.remoteKeyInject(AtvRemoteProtocol.KEYCODE_SEARCH)
        )
        if (!voiceBeginLatch.await(VOICE_BEGIN_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
            throw IllegalStateException(
                "لم تبدأ الشاشة جلسة الصوت — جرّب مرة أخرى وتأكد أن " +
                    "مساعد Google مفعّل على الشاشة"
            )
        }
        val sessionId = pendingVoiceSessionId
            ?: throw IllegalStateException("لم تبدأ الشاشة جلسة الصوت")
        send(session, AtvRemoteProtocol.remoteVoiceBegin(sessionId))
        voiceSessionId = sessionId
        return sessionId
    }

    fun sendVoiceChunk(samples: ByteArray) {
        val session = socket ?: throw IllegalStateException("انقطع الاتصال بالشاشة")
        val sessionId = voiceSessionId
            ?: throw IllegalStateException("لا جلسة صوت جارية")
        var offset = 0
        while (offset < samples.size) {
            val end = minOf(offset + AtvRemoteProtocol.VOICE_CHUNK_MAX, samples.size)
            send(
                session,
                AtvRemoteProtocol.remoteVoicePayload(
                    sessionId, samples.copyOfRange(offset, end)
                )
            )
            offset = end
        }
    }

    fun endVoice() {
        val sessionId = voiceSessionId ?: return
        voiceSessionId = null
        val session = socket ?: return
        try {
            send(session, AtvRemoteProtocol.remoteVoiceEnd(sessionId))
        } catch (_: Exception) {
        }
    }

    private companion object {
        const val ALIAS = "mi_remote_atv"
        const val KEY_PAIRED = "atv_voice_paired"
        const val KEY_HOST = "atv_voice_host"
        const val KEY_FINGERPRINT = "atv_voice_cert_sha256"
        const val CONNECT_TIMEOUT_MS = 5_000
        const val READ_TIMEOUT_MS = 15_000
        const val READY_TIMEOUT_MS = 6_000L
        const val CONFIGURE_GRACE_MS = 2_500L
        const val VOICE_BEGIN_TIMEOUT_MS = 3_000L
        const val MAX_FRAME_BYTES = 4 * 1024 * 1024
    }
}
