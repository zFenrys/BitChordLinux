/*
 * BitChord Connect (official protocol) support for BitChordLinux.
 *
 * Adapted from TeamBitChord/BitChord-PC `desktop/src/connect/link.ts`,
 * licensed under the GNU General Public License v3.0. This file is likewise
 * distributed under GPL-3.0; see the LICENSE file at the root of this
 * repository. Changes from upstream: Kotlin/JVM implementation over the
 * JDK WebSocket client, transport seam for tests.
 */

package com.music.bitchord.desktop.connect

import java.net.URI
import java.net.http.HttpClient
import java.net.http.WebSocket
import java.nio.ByteBuffer
import java.security.interfaces.ECPublicKey
import java.time.Duration
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.ExecutionException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString

enum class OfficialConnectHandshakeCode {
    UNREACHABLE, TIMEOUT, PROTOCOL, VERSION, UNPAIRED, DECLINED, BUSY, CLOSED,
}

class OfficialConnectHandshakeException(
    val code: OfficialConnectHandshakeCode,
    message: String = code.name.lowercase(),
    cause: Throwable? = null,
) : Exception(message, cause)

sealed interface OfficialConnectIncoming {
    data class Text(val text: String) : OfficialConnectIncoming
    data class Binary(val bytes: ByteArray) : OfficialConnectIncoming
    data class Closed(val reason: String) : OfficialConnectIncoming
}

/** One WebSocket to a phone. Frames arrive in order; [receive] blocks its IO thread until one does. */
interface OfficialConnectTransport {
    suspend fun sendText(text: String)
    suspend fun sendBinary(bytes: ByteArray)
    suspend fun receive(): OfficialConnectIncoming
    fun close(reason: String = "bye")
}

fun interface OfficialConnectTransportFactory {
    suspend fun connect(host: String, port: Int, timeoutMs: Long): OfficialConnectTransport
}

/** JDK WebSocket client: no extra dependency, and explicitly no proxy for LAN traffic. */
object OfficialConnectJdkTransportFactory : OfficialConnectTransportFactory {
    private val http: HttpClient by lazy {
        HttpClient.newBuilder()
            .proxy(HttpClient.Builder.NO_PROXY)
            .connectTimeout(Duration.ofSeconds(5))
            .build()
    }

    override suspend fun connect(host: String, port: Int, timeoutMs: Long): OfficialConnectTransport =
        withContext(Dispatchers.IO) {
            val listener = Listener()
            val uriHost = if (host.contains(':')) "[$host]" else host
            val uri = URI("ws://$uriHost:$port${OfficialConnectProtocol.PATH}")
            val socket = try {
                http.newWebSocketBuilder()
                    .connectTimeout(Duration.ofMillis(timeoutMs.coerceAtLeast(1L)))
                    .buildAsync(uri, listener)
                    .get(timeoutMs.coerceAtLeast(1L), TimeUnit.MILLISECONDS)
            } catch (error: Exception) {
                listener.closeFromClient("connect failed")
                throw OfficialConnectHandshakeException(
                    OfficialConnectHandshakeCode.UNREACHABLE,
                    "could not connect to $host:$port: ${rootMessage(error)}",
                    error,
                )
            }
            JdkTransport(socket, listener)
        }

    private fun rootMessage(error: Throwable): String {
        var current = error
        while (current is ExecutionException && current.cause != null) current = current.cause!!
        return current.message ?: current.javaClass.simpleName
    }

    private class Listener : WebSocket.Listener {
        // Bounded: a LAN peer must not grow memory before authentication.
        // The largest legitimate frame is a Queue/Load window (171 tracks);
        // 4 MiB is generous headroom over that.
        val incoming = LinkedBlockingQueue<OfficialConnectIncoming>(64)
        private val closed = AtomicBoolean(false)
        private val text = StringBuilder()
        private val binary = java.io.ByteArrayOutputStream()

        override fun onOpen(webSocket: WebSocket) {
            webSocket.request(1)
        }

        @Synchronized
        override fun onText(webSocket: WebSocket, data: CharSequence, last: Boolean): CompletionStage<*>? {
            if (text.length + data.length > MAX_FRAME_CHARS) {
                text.setLength(0)
                webSocket.abort()
                offerClosed("oversized frame")
                return null
            }
            text.append(data)
            if (last) {
                if (!incoming.offer(OfficialConnectIncoming.Text(text.toString()))) {
                    webSocket.abort()
                    offerClosed("too many queued frames")
                }
                text.setLength(0)
            }
            webSocket.request(1)
            return null
        }

        @Synchronized
        override fun onBinary(webSocket: WebSocket, data: ByteBuffer, last: Boolean): CompletionStage<*>? {
            if (binary.size() + data.remaining() > MAX_FRAME_BYTES) {
                binary.reset()
                webSocket.abort()
                offerClosed("oversized frame")
                return null
            }
            val chunk = ByteArray(data.remaining()).also(data::get)
            binary.write(chunk)
            if (last) {
                if (!incoming.offer(OfficialConnectIncoming.Binary(binary.toByteArray()))) {
                    webSocket.abort()
                    offerClosed("too many queued frames")
                }
                binary.reset()
            }
            webSocket.request(1)
            return null
        }

        override fun onClose(webSocket: WebSocket, statusCode: Int, reason: String): CompletionStage<*>? {
            offerClosed(reason.ifBlank { statusCode.toString() })
            return null
        }

        override fun onError(webSocket: WebSocket, error: Throwable) {
            offerClosed(error.message ?: error.javaClass.simpleName)
        }

        fun closeFromClient(reason: String) = offerClosed(reason)

        private fun offerClosed(reason: String) {
            if (closed.compareAndSet(false, true)) {
                incoming.offer(OfficialConnectIncoming.Closed(reason))
            }
        }
    }

    private class JdkTransport(
        private val socket: WebSocket,
        private val listener: Listener,
    ) : OfficialConnectTransport {
        private val closed = AtomicBoolean(false)

        override suspend fun sendText(text: String) = send {
            socket.sendText(text, true)
        }

        override suspend fun sendBinary(bytes: ByteArray) = send {
            socket.sendBinary(ByteBuffer.wrap(bytes), true)
        }

        private suspend fun send(block: () -> CompletableFuture<WebSocket>) {
            withContext(Dispatchers.IO) {
                try {
                    block().get(5, TimeUnit.SECONDS)
                } catch (error: Exception) {
                    throw OfficialConnectHandshakeException(
                        OfficialConnectHandshakeCode.CLOSED,
                        "send failed: ${rootMessage(error)}",
                        error,
                    )
                }
            }
        }

        override suspend fun receive(): OfficialConnectIncoming = withContext(Dispatchers.IO) {
            listener.incoming.take()
        }

        override fun close(reason: String) {
            if (!closed.compareAndSet(false, true)) return
            listener.closeFromClient(reason)
            runCatching {
                socket.sendClose(WebSocket.NORMAL_CLOSURE, reason.take(100))
                    .orTimeout(1, TimeUnit.SECONDS)
                    .exceptionally { socket.abort(); null }
            }.onFailure { socket.abort() }
        }
    }
}

/** A phone's answer to hello: who it is, and whether it still holds a key for us. */
data class OfficialConnectGreeting(
    val transport: OfficialConnectTransport,
    val hello: Hello,
    val clientNonce: ByteArray,
    val serverNonce: ByteArray,
    val candidate: OfficialConnectFound,
)

/** Dialling and handshaking, mirroring the official desktop's link.ts. */
object OfficialConnectHandshake {
    suspend fun greet(
        factory: OfficialConnectTransportFactory,
        candidate: OfficialConnectFound,
        own: OfficialConnectOwnIdentity,
        timeoutMs: Long = 3_000L,
        log: (String) -> Unit = {},
    ): OfficialConnectGreeting {
        val transport = factory.connect(candidate.host, candidate.port, timeoutMs)
        try {
            val clientNonce = OfficialConnectCrypto.nonce()
            val hello = Hello(
                id = own.id,
                name = own.name,
                platform = own.platform,
                form = own.form,
                app = own.app,
                nonce = Base64.getEncoder().encodeToString(clientNonce),
            )
            log("connect: dialling ${candidate.host}:${candidate.port} via ${candidate.via}, saying hello as ${own.name}")
            transport.sendText(encode(hello))
            val answer = next(transport, timeoutMs)
            val back = parse(answer)
            if (back !is Hello) failFrom(answer)
            if (back.v != OfficialConnectProtocol.VERSION) {
                throw OfficialConnectHandshakeException(
                    OfficialConnectHandshakeCode.VERSION,
                    "the phone speaks Connect v${back.v}",
                )
            }
            val serverNonce = runCatching { Base64.getDecoder().decode(back.nonce) }.getOrNull()
            if (serverNonce == null || serverNonce.size != OfficialConnectCrypto.NONCE_BYTES) {
                throw OfficialConnectHandshakeException(
                    OfficialConnectHandshakeCode.PROTOCOL,
                    "the phone sent a bad nonce",
                )
            }
            log("connect: hello from ${back.name} id=${back.id} known=${back.known}")
            return OfficialConnectGreeting(transport, back, clientNonce, serverNonce, candidate)
        } catch (error: Throwable) {
            transport.close("handshake failed")
            throw error
        }
    }

    /** A known phone: both sides prove the stored key with a sealed Ready. */
    suspend fun resume(
        greeting: OfficialConnectGreeting,
        pairingKey: ByteArray,
        own: OfficialConnectOwnIdentity,
        log: (String) -> Unit = {},
    ): OfficialConnectLink {
        val transport = greeting.transport
        try {
            if (greeting.hello.known != true) {
                throw OfficialConnectHandshakeException(
                    OfficialConnectHandshakeCode.UNPAIRED,
                    "the phone no longer holds a key for this computer",
                )
            }
            val (clientToServer, serverToClient) = OfficialConnectCrypto.sessionKeys(
                pairingKey, greeting.clientNonce, greeting.serverNonce,
            )
            val channel = OfficialConnectCrypto.Channel(clientToServer, serverToClient)
            transport.sendBinary(channel.seal(encode(Ready(own.name)).encodeToByteArray()))
            val answer = next(transport, 5_000L)
            val ready = openReady(channel, answer)
            if (!ready) {
                throw OfficialConnectHandshakeException(
                    OfficialConnectHandshakeCode.UNPAIRED,
                    "the phone did not prove the pairing key",
                )
            }
            log("connect: resumed sealed session with ${greeting.hello.name}")
            return OfficialConnectLink(transport, channel, greeting.hello)
        } catch (error: Throwable) {
            transport.close("resume failed")
            throw error
        }
    }

    /**
     * A new phone: the code comparison. [onCode] fires once both sides can
     * show it; the phone's user then has 90 seconds to accept there. The
     * pairing key is handed to [onPaired] to keep before our Ready goes out.
     */
    suspend fun pair(
        greeting: OfficialConnectGreeting,
        own: OfficialConnectOwnIdentity,
        onCode: (String) -> Unit,
        onPaired: (ByteArray) -> Unit,
        log: (String) -> Unit = {},
    ): OfficialConnectLink {
        val transport = greeting.transport
        try {
            val mine = OfficialConnectCrypto.generateKeyPair()
            val myPublic = OfficialConnectCrypto.encodePublic(mine.public as ECPublicKey)
            transport.sendText(encode(PairOffer(Base64.getEncoder().encodeToString(myPublic))))
            val offered = next(transport, 5_000L)
            val theirs = parse(offered)
            if (theirs !is PairOffer) failFrom(offered)
            val serverPublic = runCatching { Base64.getDecoder().decode(theirs.pub) }.getOrElse {
                throw OfficialConnectHandshakeException(
                    OfficialConnectHandshakeCode.PROTOCOL,
                    "the phone sent a bad public key",
                    it,
                )
            }
            val shared = try {
                OfficialConnectCrypto.agree(
                    mine,
                    OfficialConnectCrypto.decodePublic(serverPublic, mine.public as ECPublicKey),
                )
            } catch (error: Exception) {
                throw OfficialConnectHandshakeException(
                    OfficialConnectHandshakeCode.PROTOCOL,
                    "the phone sent an unusable public key",
                    error,
                )
            }
            val transcript = OfficialConnectCrypto.transcript(
                own.id, greeting.hello.id, greeting.clientNonce, greeting.serverNonce, myPublic, serverPublic,
            )
            val code = OfficialConnectCrypto.pairingCode(shared, transcript)
            log("connect: pairing code shown; waiting for acceptance on ${greeting.hello.name}")
            onCode(code)

            val decided = next(transport, 95_000L)
            if (decided !is OfficialConnectIncoming.Binary) failFrom(decided)
            val pairingKey = OfficialConnectCrypto.pairingKey(shared, transcript)
            val (clientToServer, serverToClient) = OfficialConnectCrypto.sessionKeys(
                pairingKey, greeting.clientNonce, greeting.serverNonce,
            )
            val channel = OfficialConnectCrypto.Channel(clientToServer, serverToClient)
            if (!openReady(channel, decided)) {
                throw OfficialConnectHandshakeException(
                    OfficialConnectHandshakeCode.PROTOCOL,
                    "the phone's sealed Ready did not verify",
                )
            }
            onPaired(pairingKey)
            transport.sendBinary(channel.seal(encode(Ready(own.name)).encodeToByteArray()))
            log("connect: paired with ${greeting.hello.name}; sealed session open")
            return OfficialConnectLink(transport, channel, greeting.hello)
        } catch (error: Throwable) {
            transport.close("pairing failed")
            throw error
        }
    }

    private suspend fun next(
        transport: OfficialConnectTransport,
        timeoutMs: Long,
    ): OfficialConnectIncoming {
        val incoming = try {
            withTimeoutOrNull(timeoutMs) { transport.receive() }
        } catch (error: CancellationException) {
            transport.close("cancelled")
            throw error
        }
        if (incoming == null) {
            transport.close("timeout")
            throw OfficialConnectHandshakeException(
                OfficialConnectHandshakeCode.TIMEOUT,
                "timed out after ${timeoutMs}ms",
            )
        }
        return incoming
    }

    private fun parse(incoming: OfficialConnectIncoming): OfficialConnectMessage? {
        if (incoming !is OfficialConnectIncoming.Text) return null
        return runCatching {
            OfficialConnectProtocol.json.decodeFromString<OfficialConnectMessage>(incoming.text)
        }.getOrNull()
    }

    private fun openReady(
        channel: OfficialConnectCrypto.Channel,
        incoming: OfficialConnectIncoming,
    ): Boolean {
        if (incoming !is OfficialConnectIncoming.Binary) return false
        val plain = channel.open(incoming.bytes) ?: return false
        val message = runCatching {
            OfficialConnectProtocol.json.decodeFromString<OfficialConnectMessage>(plain.decodeToString())
        }.getOrNull()
        return message is Ready
    }

    private fun failFrom(incoming: OfficialConnectIncoming): Nothing {
        when (incoming) {
            is OfficialConnectIncoming.Closed -> throw OfficialConnectHandshakeException(
                OfficialConnectHandshakeCode.CLOSED,
                "connection closed: ${incoming.reason}",
            )
            is OfficialConnectIncoming.Text -> {
                val message = parse(incoming)
                if (message is OfficialConnectError) {
                    val code = when (message.code) {
                        "version" -> OfficialConnectHandshakeCode.VERSION
                        "unpaired" -> OfficialConnectHandshakeCode.UNPAIRED
                        "declined" -> OfficialConnectHandshakeCode.DECLINED
                        "busy" -> OfficialConnectHandshakeCode.BUSY
                        else -> OfficialConnectHandshakeCode.PROTOCOL
                    }
                    throw OfficialConnectHandshakeException(code, message.message ?: message.code)
                }
                throw OfficialConnectHandshakeException(
                    OfficialConnectHandshakeCode.PROTOCOL,
                    "unexpected handshake frame",
                )
            }
            is OfficialConnectIncoming.Binary -> throw OfficialConnectHandshakeException(
                OfficialConnectHandshakeCode.PROTOCOL,
                "unexpected binary handshake frame",
            )
        }
    }

    private fun encode(message: OfficialConnectMessage): String =
        OfficialConnectProtocol.json.encodeToString<OfficialConnectMessage>(message)
}

/** A live, sealed session with one phone. Sends are serialized so sealed counters reach the wire in order. */
class OfficialConnectLink(
    private val transport: OfficialConnectTransport,
    private val channel: OfficialConnectCrypto.Channel,
    val peer: Hello,
) {
    @Volatile
    var closedReason: String? = null
        private set

    private val sendMutex = Mutex()

    suspend fun send(message: OfficialConnectMessage) {
        val plain = OfficialConnectProtocol.json
            .encodeToString<OfficialConnectMessage>(message)
            .encodeToByteArray()
        // Seal and write under one lock: if two coroutines sealed first and
        // wrote second, the phone's anti-replay counter would drop a frame.
        sendMutex.withLock {
            transport.sendBinary(channel.seal(plain))
        }
    }

    /**
     * Reads sealed session frames until the phone closes. Ping is answered;
     * everything else is reported to [onMessage] for the player bridge.
     */
    suspend fun run(onMessage: (OfficialConnectMessage) -> Unit) {
        while (true) {
            when (val incoming = transport.receive()) {
                is OfficialConnectIncoming.Closed -> {
                    closedReason = incoming.reason
                    return
                }
                is OfficialConnectIncoming.Text -> {
                    // Session frames are binary and sealed; clear text after
                    // the handshake is not part of the protocol.
                }
                is OfficialConnectIncoming.Binary -> {
                    val plain = channel.open(incoming.bytes) ?: continue
                    val message = runCatching {
                        OfficialConnectProtocol.json.decodeFromString<OfficialConnectMessage>(plain.decodeToString())
                    }.getOrNull() ?: continue
                    if (message is Ping) {
                        runCatching { send(Pong(message.at)) }
                    }
                    onMessage(message)
                }
            }
        }
    }

    fun close(reason: String = "bye") {
        closedReason = reason
        transport.close(reason)
    }
}

private const val MAX_FRAME_BYTES = 4 * 1024 * 1024
private const val MAX_FRAME_CHARS = 4 * 1024 * 1024
