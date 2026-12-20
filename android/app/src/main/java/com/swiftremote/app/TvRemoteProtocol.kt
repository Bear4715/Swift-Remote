package com.swiftremote.app

import android.content.Context
import android.os.Build
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.math.BigInteger
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.security.interfaces.RSAPublicKey
import java.security.cert.X509Certificate
import javax.net.ssl.SSLSocket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Android TV Remote v2 pairing and live-session transport. All blocking work is dispatched to IO. */
internal object TvRemoteProtocol {
    private const val PAIR_PORT = 6467
    private const val REMOTE_PORT = 6466
    private const val PROTOCOL_VERSION = 2L
    private const val STATUS_OK = 200L
    private const val FEATURES = 623L // ping, keys, IME, voice, power, volume, app links

    suspend fun beginPairing(context: Context, host: String): PairingSession = withContext(Dispatchers.IO) {
        TvIdentity.clientCertificate()
        val socket = (TvIdentity.pairingContext().socketFactory.createSocket() as SSLSocket)
        try {
            socket.connect(InetSocketAddress(host, PAIR_PORT), 8_000)
            socket.soTimeout = 120_000
            socket.startHandshake()
            val input = socket.inputStream
            val output = socket.outputStream

            // 1. PairingRequest -> PairingRequestAck
            val request = ProtoWire.concat(
                ProtoWire.string(1, "atvremote"),
                ProtoWire.string(2, "SwiftRemote")
            )
            sendPairing(output, ProtoWire.message(10, request))
            expectPairing(input, 11)

            // 2. Options: hexadecimal six-character code, input role.
            val encoding = ProtoWire.concat(ProtoWire.uint(1, 3), ProtoWire.uint(2, 6))
            val options = ProtoWire.concat(
                ProtoWire.message(1, encoding),
                ProtoWire.uint(3, 1)
            )
            sendPairing(output, ProtoWire.message(20, options))

            // TV replies with its output encoding preference. Then client confirms the configuration.
            expectPairing(input, 20)
            val configuration = ProtoWire.concat(ProtoWire.message(1, encoding), ProtoWire.uint(2, 1))
            sendPairing(output, ProtoWire.message(30, configuration))
            expectPairing(input, 31)

            val serverCertificate = socket.session.peerCertificates.firstOrNull() as? X509Certificate
                ?: throw IllegalStateException("TV did not provide an X.509 certificate")
            PairingSession(context.applicationContext, socket, serverCertificate)
        } catch (t: Throwable) {
            runCatching { socket.close() }
            throw t
        }
    }

    suspend fun connect(context: Context, host: String, onDisconnected: (String) -> Unit): RemoteSession = withContext(Dispatchers.IO) {
        val socket = (TvIdentity.remoteContext(context).socketFactory.createSocket() as SSLSocket)
        try {
            socket.connect(InetSocketAddress(host, REMOTE_PORT), 8_000)
            socket.soTimeout = 12_000
            socket.startHandshake()
            val input = socket.inputStream
            val output = socket.outputStream

            // The TV drives this handshake by advertising the features it offers.
            val first = ProtoWire.parse(ProtoWire.readFrame(input))
            val configure = first.firstOrNull { it.number == 1 && it.wire == 2 }
                ?: throw IllegalStateException("TV did not send RemoteConfigure")
            val offered = ProtoWire.parse(configure.bytes).firstOrNull { it.number == 1 }?.varint ?: 0L
            val accepted = offered and FEATURES
            if ((accepted and 2L) == 0L) throw IllegalStateException("TV does not offer key injection")

            val deviceInfo = ProtoWire.concat(
                ProtoWire.string(1, Build.MODEL ?: "Android phone"),
                ProtoWire.string(2, Build.MANUFACTURER ?: "Android"),
                ProtoWire.uint(3, 1),
                ProtoWire.string(4, Build.VERSION.RELEASE ?: ""),
                ProtoWire.string(5, "SwiftRemote"),
                ProtoWire.string(6, "0.4.0")
            )
            val configureReply = ProtoWire.concat(ProtoWire.uint(1, accepted), ProtoWire.message(2, deviceInfo))
            writeRemote(output, ProtoWire.message(1, configureReply))

            // Wait for TV RemoteSetActive, then acknowledge with the selected feature mask.
            var active = false
            while (!active) {
                val frame = ProtoWire.parse(ProtoWire.readFrame(input))
                val setActive = frame.firstOrNull { it.number == 2 && it.wire == 2 }
                if (setActive != null) {
                    writeRemote(output, ProtoWire.message(2, ProtoWire.uint(1, accepted)))
                    active = true
                } else {
                    val ping = frame.firstOrNull { it.number == 8 && it.wire == 2 }
                    if (ping != null) {
                        val value = ProtoWire.parse(ping.bytes).firstOrNull { it.number == 1 }?.varint ?: 0L
                        writeRemote(output, ProtoWire.message(9, ProtoWire.uint(1, value)))
                    }
                    val error = frame.firstOrNull { it.number == 3 && it.wire == 2 }
                    if (error != null) throw IllegalStateException("TV rejected remote configuration")
                }
            }
            socket.soTimeout = 0
            RemoteSession(socket, input, output, accepted, onDisconnected)
        } catch (t: Throwable) {
            runCatching { socket.close() }
            throw t
        }
    }

    private fun sendPairing(output: OutputStream, payload: ByteArray) {
        val outer = ProtoWire.concat(
            ProtoWire.uint(1, PROTOCOL_VERSION),
            ProtoWire.uint(2, STATUS_OK),
            payload
        )
        ProtoWire.writeFrame(output, outer)
    }

    private fun expectPairing(input: InputStream, expectedField: Int): ByteArray {
        val fields = ProtoWire.parse(ProtoWire.readFrame(input))
        val status = fields.firstOrNull { it.number == 2 }?.varint ?: STATUS_OK
        if (status != STATUS_OK) throw IllegalStateException("TV pairing error: status $status")
        return fields.firstOrNull { it.number == expectedField && it.wire == 2 }?.bytes
            ?: throw IllegalStateException("Unexpected TV pairing response (expected field $expectedField)")
    }

    private fun writeRemote(output: OutputStream, payload: ByteArray) = ProtoWire.writeFrame(output, payload)

    internal fun pairingSecret(client: X509Certificate, server: X509Certificate, code: String): ByteArray {
        val normalized = code.trim().replace(" ", "").replace("-", "").uppercase()
        require(normalized.matches(Regex("[0-9A-F]{6}"))) { "Enter the six-character hexadecimal code shown on the TV" }
        val clientKey = client.publicKey as? RSAPublicKey ?: error("Client certificate is not RSA")
        val serverKey = server.publicKey as? RSAPublicKey ?: error("TV certificate is not RSA")
        val nonce = normalized.substring(2).chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val digest = MessageDigest.getInstance("SHA-256").digest(
            ProtoWire.concat(
                unsigned(clientKey.modulus), unsigned(clientKey.publicExponent),
                unsigned(serverKey.modulus), unsigned(serverKey.publicExponent), nonce
            )
        )
        val check = normalized.substring(0, 2).toInt(16)
        require((digest[0].toInt() and 0xff) == check) { "That code does not match. Check the six characters on your TV." }
        return digest
    }

    private fun unsigned(value: BigInteger): ByteArray {
        val bytes = value.toByteArray()
        return if (bytes.size > 1 && bytes[0] == 0.toByte()) bytes.copyOfRange(1, bytes.size) else bytes
    }

    internal fun sendKeyPacket(output: OutputStream, keyCode: Int, nativePacket: ByteArray?) {
        synchronized(output) {
            if (nativePacket != null) {
                output.write(nativePacket)
                output.flush()
            } else {
                val key = ProtoWire.concat(ProtoWire.uint(1, keyCode.toLong()), ProtoWire.uint(2, 3))
                writeRemote(output, ProtoWire.message(10, key))
            }
        }
    }

    internal fun sendTextPacket(output: OutputStream, text: String) {
        require(text.isNotEmpty()) { "Enter some text first" }
        require(text.length <= 2000) { "Text is too long for one send" }
        // Field id 0 is the protocol's blind-edit mode: insert text at the current TV cursor.
        val replace = ProtoWire.concat(ProtoWire.uint(1, 0), ProtoWire.uint(2, 0), ProtoWire.string(3, text))
        val edit = ProtoWire.message(2, replace)
        val batch = ProtoWire.concat(ProtoWire.uint(1, 0), ProtoWire.uint(2, 0), ProtoWire.message(3, edit))
        synchronized(output) { writeRemote(output, ProtoWire.message(21, batch)) }
    }

    internal fun sendAppLinkPacket(output: OutputStream, url: String) {
        require(url.startsWith("https://") || url.startsWith("http://") || url.contains("://")) { "App link must be a URI" }
        val launch = ProtoWire.string(1, url)
        synchronized(output) { writeRemote(output, ProtoWire.message(90, launch)) }
    }
}

internal class PairingSession(
    private val context: Context,
    private val socket: SSLSocket,
    private val serverCertificate: X509Certificate
) : Closeable {
    private var finished = false

    suspend fun finish(code: String) = withContext(Dispatchers.IO) {
        check(!finished) { "Pairing session has already finished" }
        val clientCertificate = TvIdentity.clientCertificate()
        val secret = TvRemoteProtocol.pairingSecret(clientCertificate, serverCertificate, code)
        val secretMessage = ProtoWire.message(40, ProtoWire.bytes(1, secret))
        val outer = ProtoWire.concat(ProtoWire.uint(1, 2), ProtoWire.uint(2, 200), secretMessage)
        ProtoWire.writeFrame(socket.outputStream, outer)
        val response = ProtoWire.parse(ProtoWire.readFrame(socket.inputStream))
        val status = response.firstOrNull { it.number == 2 }?.varint ?: 200L
        if (status != 200L) throw IllegalStateException("TV rejected pairing (status $status). Check the code and try again.")
        val ack = response.firstOrNull { it.number == 41 && it.wire == 2 }
            ?: throw IllegalStateException("TV did not acknowledge the pairing secret")
        val echoedSecret = ProtoWire.parse(ack.bytes).firstOrNull { it.number == 1 && it.wire == 2 }?.bytes
        require(echoedSecret != null && MessageDigest.isEqual(secret, echoedSecret)) { "TV pairing confirmation did not match" }
        TvIdentity.saveTvCertificate(context, serverCertificate)
        finished = true
        socket.close()
    }

    override fun close() {
        finished = true
        runCatching { socket.close() }
    }
}

internal class RemoteSession(
    private val socket: SSLSocket,
    private val input: InputStream,
    private val output: OutputStream,
    private val supportedFeatures: Long,
    private val onDisconnected: (String) -> Unit
) : Closeable {
    val supportsText: Boolean get() = (supportedFeatures and 4L) != 0L
    val supportsVoice: Boolean get() = (supportedFeatures and 8L) != 0L
    val supportsAppLinks: Boolean get() = (supportedFeatures and 512L) != 0L
    @Volatile private var closed = false
    @Volatile private var waitingVoiceLatch: java.util.concurrent.CountDownLatch? = null
    @Volatile private var voiceSessionId: Int? = null
    private val voiceLock = Any()
    private val reader = Thread({
        try {
            while (!closed) {
                val fields = ProtoWire.parse(ProtoWire.readFrame(input))
                fields.firstOrNull { it.number == 8 && it.wire == 2 }?.let { ping ->
                    val value = ProtoWire.parse(ping.bytes).firstOrNull { it.number == 1 }?.varint ?: 0L
                    synchronized(output) {
                        ProtoWire.writeFrame(output, ProtoWire.message(9, ProtoWire.uint(1, value)))
                    }
                }
                fields.firstOrNull { it.number == 30 && it.wire == 2 }?.let { voiceBegin ->
                    val sessionId = ProtoWire.parse(voiceBegin.bytes).firstOrNull { f -> f.number == 1 }?.varint?.toInt()
                        ?: throw IllegalStateException("TV sent an invalid voice-session request")
                    voiceSessionId = sessionId
                    // Protocol requires the phone to acknowledge the TV's voice-session ID.
                    synchronized(output) { ProtoWire.writeFrame(output, ProtoWire.message(30, ProtoWire.uint(1, sessionId.toLong()))) }
                    waitingVoiceLatch?.countDown()
                }
                fields.firstOrNull { it.number == 3 && it.wire == 2 }?.let {
                    val code = ProtoWire.parse(it.bytes).firstOrNull { f -> f.number == 1 }?.varint ?: -1
                    throw IllegalStateException("TV remote session error $code")
                }
            }
        } catch (t: Throwable) {
            if (!closed) {
                closed = true
                runCatching { socket.close() }
                onDisconnected(t.message ?: "Connection lost")
            }
        }
    }, "SwiftRemote-TV-reader").apply { isDaemon = true; start() }

    fun sendKey(keyCode: Int) {
        check(!closed && socket.isConnected) { "TV is not connected" }
        val packet = if (NativeCore.available) runCatching { NativeCore.nativeEncodeKeyInject(keyCode, 3) }.getOrNull() else null
        TvRemoteProtocol.sendKeyPacket(output, keyCode, packet)
    }

    fun startVoice(): Int {
        check(supportsVoice) { "This TV did not advertise voice input support" }
        check(!closed) { "TV is not connected" }
        synchronized(voiceLock) {
            check(voiceSessionId == null) { "A voice session is already active" }
            val latch = java.util.concurrent.CountDownLatch(1)
            waitingVoiceLatch = latch
            try {
                sendKey(84) // KEYCODE_SEARCH asks the TV to begin its voice session.
                if (!latch.await(2500, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                    throw IllegalStateException("The TV did not start a voice session. Check Assistant availability on the TV.")
                }
                return voiceSessionId ?: throw IllegalStateException("The TV did not provide a voice-session ID")
            } finally {
                waitingVoiceLatch = null
            }
        }
    }

    fun sendVoiceChunk(sessionId: Int, pcm16Mono8k: ByteArray) {
        check(!closed && socket.isConnected) { "TV is not connected" }
        require(pcm16Mono8k.size in 8192..20480) { "Voice chunks must be between 8 KB and 20 KB" }
        check(voiceSessionId == sessionId) { "Voice session is no longer active" }
        val payload = ProtoWire.concat(ProtoWire.uint(1, sessionId.toLong()), ProtoWire.bytes(2, pcm16Mono8k))
        synchronized(output) { ProtoWire.writeFrame(output, ProtoWire.message(31, payload)) }
    }

    fun endVoice(sessionId: Int) {
        if (closed) return
        synchronized(output) {
            ProtoWire.writeFrame(output, ProtoWire.message(32, ProtoWire.uint(1, sessionId.toLong())))
        }
        voiceSessionId = null
    }

    fun sendText(text: String) {
        check(!closed && socket.isConnected) { "TV is not connected" }
        check(supportsText) { "This TV session did not offer keyboard text input" }
        TvRemoteProtocol.sendTextPacket(output, text)
    }

    fun launchApp(uri: String) {
        check(!closed && socket.isConnected) { "TV is not connected" }
        check(supportsAppLinks) { "This TV session did not offer app launching" }
        TvRemoteProtocol.sendAppLinkPacket(output, uri)
    }

    override fun close() {
        closed = true
        waitingVoiceLatch?.countDown()
        voiceSessionId = null
        runCatching { socket.close() }
    }
}
