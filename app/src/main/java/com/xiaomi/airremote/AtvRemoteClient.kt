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

    /**
     * Unique per-install client name. The TV keeps one pairing per
     * certificate subject, so a shared CN would let installs knock each
     * other off; the reference client uses the client name as the CN.
     */
    fun clientName(): String {
        prefs.getString(KEY_CLIENT_NAME, null)?.let { return it }
        val suffix = (1..4).joinToString("") {
            "%02x".format((0..255).random())
        }
        val name = "Mi Remote-$suffix"
        prefs.edit().putString(KEY_CLIENT_NAME, name).apply()
        return name
    }

    private fun ensureIdentity(): X509Certificate {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keyStore.getCertificate(ALIAS) as? X509Certificate)?.let { return it }
        val notBefore = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -1) }
        val notAfter = Calendar.getInstance().apply { add(Calendar.YEAR, 10) }
        // TLS 1.3 client authentication signs with RSA-PSS; a key
        // restricted to PKCS#1 padding cannot sign, so the TV aborts
        // the handshake and the first read fails ("Read error ssl=...")
        // before any pairing code appears. Allow both paddings and the
        // digests TLS may negotiate. (New alias: key restrictions of an
        // existing key cannot be widened.)
        val spec = KeyGenParameterSpec.Builder(
            ALIAS, KeyProperties.PURPOSE_SIGN
        )
            .setKeySize(2048)
            .setCertificateSubject(X500Principal("CN=${clientName()}"))
            .setCertificateSerialNumber(
                BigInteger.valueOf(System.currentTimeMillis())
            )
            .setCertificateNotBefore(notBefore.time)
            .setCertificateNotAfter(notAfter.time)
            .setDigests(
                // DIGEST_NONE is essential: the TLS stack hashes the
                // handshake itself and asks the key to sign the raw
                // digest; without it CertificateVerify signing fails
                // and the TV closes the handshake (no pairing code).
                KeyProperties.DIGEST_NONE,
                KeyProperties.DIGEST_SHA256,
                KeyProperties.DIGEST_SHA384,
                KeyProperties.DIGEST_SHA512
            )
            .setSignaturePaddings(
                KeyProperties.SIGNATURE_PADDING_RSA_PKCS1,
                KeyProperties.SIGNATURE_PADDING_RSA_PSS
            )
            // Conscrypt/BoringSSL prepares RSA-PSS padding itself and
            // then needs a raw RSA operation from the Keystore.
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .apply {
                if (android.os.Build.VERSION.SDK_INT >= 35) {
                    setMgf1Digests(
                        KeyProperties.DIGEST_SHA256,
                        KeyProperties.DIGEST_SHA384,
                        KeyProperties.DIGEST_SHA512
                    )
                }
            }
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
        // The TV's CertificateRequest issuers never match our
        // self-signed issuer, so the default key manager may send no
        // client certificate at all. Force our alias, like other
        // working Android clients of this protocol.
        val delegate = keyManagerFactory.keyManagers
            .filterIsInstance<javax.net.ssl.X509KeyManager>().firstOrNull()
        val forcingKeyManager = object :
            javax.net.ssl.X509ExtendedKeyManager() {
            override fun getClientAliases(
                keyType: String?, issuers: Array<out java.security.Principal>?
            ): Array<String> = arrayOf(ALIAS)
            override fun chooseClientAlias(
                keyType: Array<out String>?,
                issuers: Array<out java.security.Principal>?,
                socket: java.net.Socket?
            ): String = ALIAS
            override fun chooseEngineClientAlias(
                keyType: Array<out String>?,
                issuers: Array<out java.security.Principal>?,
                engine: javax.net.ssl.SSLEngine?
            ): String = ALIAS
            override fun getServerAliases(
                keyType: String?, issuers: Array<out java.security.Principal>?
            ): Array<String>? = null
            override fun chooseServerAlias(
                keyType: String?,
                issuers: Array<out java.security.Principal>?,
                socket: java.net.Socket?
            ): String? = null
            override fun getCertificateChain(
                alias: String?
            ): Array<X509Certificate>? =
                delegate?.getCertificateChain(alias)
                    ?: (keyStore.getCertificate(ALIAS) as? X509Certificate)
                        ?.let { arrayOf(it) }
            override fun getPrivateKey(
                alias: String?
            ): java.security.PrivateKey? =
                delegate?.getPrivateKey(alias)
                    ?: keyStore.getKey(ALIAS, null)
                        as? java.security.PrivateKey
        }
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
            init(
                arrayOf<javax.net.ssl.KeyManager>(forcingKeyManager),
                arrayOf<TrustManager>(trustManager), null
            )
        }
    }

    private fun fingerprint(cert: X509Certificate): String =
        MessageDigest.getInstance("SHA-256").digest(cert.encoded)
            .joinToString("") { "%02x".format(it) }

    private fun connect(host: String, port: Int, pinned: String?): SSLSocket {
        val sslSocket = sslContext(pinned).socketFactory.createSocket() as SSLSocket
        // Working clients negotiate TLS 1.2 or 1.3 without cipher
        // restrictions; the v3 key authorizations cover both.
        sslSocket.enabledProtocols = arrayOf("TLSv1.2", "TLSv1.3")
        try {
            sslSocket.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
        } catch (error: Exception) {
            runCatching { sslSocket.close() }
            throw IllegalStateException(
                AtvRemoteProtocol.friendlyPairingError("الاتصال بالشاشة", error.message)
            )
        }
        sslSocket.soTimeout = READ_TIMEOUT_MS
        try {
            sslSocket.startHandshake()
        } catch (error: Exception) {
            runCatching { sslSocket.close() }
            throw IllegalStateException(
                AtvRemoteProtocol.friendlyPairingError(
                    "مصافحة TLS مع الشاشة", error.message
                )
            )
        }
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

            pairingStage("طلب الإقران") {
                send(pairing, AtvRemoteProtocol.pairingRequest(clientName()))
                expectPairing(input, field = 11) // pairing_request_ack
            }
            pairingStage("خيارات الإقران") {
                send(pairing, AtvRemoteProtocol.pairingOptions())
                expectPairing(input, field = 20) // options
            }
            pairingStage("إظهار رمز الإقران على الشاشة") {
                send(pairing, AtvRemoteProtocol.pairingConfiguration())
                expectPairing(input, field = 31) // configuration_ack: code on TV
            }

            val code = requestCode()?.trim()
                ?: throw IllegalStateException("أُلغي الإقران")
            val secret = AtvRemoteProtocol.pairingSecretDigest(
                clientKey.modulus, clientKey.publicExponent,
                serverKey.modulus, serverKey.publicExponent,
                code
            ) ?: throw IllegalStateException(
                "رمز الإقران غير صحيح — تأكد من الرمز الظاهر على الشاشة"
            )
            pairingStage("تأكيد رمز الإقران") {
                send(pairing, AtvRemoteProtocol.pairingSecret(secret))
                expectPairing(input, field = 41) // secret_ack
            }

            prefs.edit()
                .putBoolean(KEY_PAIRED, true)
                .putString(KEY_HOST, host)
                .putString(KEY_FINGERPRINT, fingerprint(serverCert))
                .apply()
        }
    }

    /** Runs one pairing step, tagging failures with the stage name. */
    private fun pairingStage(stage: String, block: () -> Unit) {
        try {
            block()
        } catch (error: IllegalStateException) {
            if (error.message?.startsWith("فشل في مرحلة") == true) throw error
            throw IllegalStateException(
                AtvRemoteProtocol.friendlyPairingError(stage, error.message)
            )
        } catch (error: Exception) {
            throw IllegalStateException(
                AtvRemoteProtocol.friendlyPairingError(stage, error.message)
            )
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
    fun ensureConnected(requireVoice: Boolean = false) {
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
        if (requireVoice &&
            activeFeatures and AtvRemoteProtocol.FEATURE_VOICE == 0) {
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
    /**
     * Sends one remote key over Wi-Fi (Android TV Remote protocol):
     * the basic remote works with no companion and no ADB at all.
     * Blocking; call from IO.
     */
    fun sendKey(keyCode: Int, longPress: Boolean = false) {
        ensureConnected()
        val session = socket
            ?: throw IllegalStateException("انقطع الاتصال بالشاشة")
        if (longPress) {
            send(session, AtvRemoteProtocol.remoteKeyInject(keyCode, 1))
            Thread.sleep(650)
            send(session, AtvRemoteProtocol.remoteKeyInject(keyCode, 2))
        } else {
            send(session, AtvRemoteProtocol.remoteKeyInject(keyCode))
        }
    }

    /**
     * Opens an app on the TV by direct launch link over the
     * paired Wi-Fi remote session; no companion required.
     * Blocking; call from IO.
     */
    fun launchAppLink(appLink: String) {
        ensureConnected()
        val session = socket
            ?: throw IllegalStateException("انقطع الاتصال بالشاشة")
        send(session, AtvRemoteProtocol.remoteAppLinkLaunch(appLink))
    }

    fun startVoice(): Int {
        ensureConnected(requireVoice = true)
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
        // v3: v2 keys lacked DIGEST_NONE / ENCRYPTION_PADDING_NONE,
        // which Conscrypt needs to sign CertificateVerify with a
        // Keystore RSA key; the TV aborted the handshake before any
        // pairing code appeared. Key authorizations cannot be widened
        // after creation, so a fresh alias is required.
        const val ALIAS = "mi_remote_atv_v3"
        const val KEY_CLIENT_NAME = "atv_client_name"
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
