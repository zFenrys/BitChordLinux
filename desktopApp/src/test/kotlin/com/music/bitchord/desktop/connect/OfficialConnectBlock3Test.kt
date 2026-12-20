package com.music.bitchord.desktop.connect

import java.security.interfaces.ECPublicKey
import java.util.Base64
import java.util.concurrent.LinkedBlockingQueue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString

class OfficialConnectBlock3Test {

    private val phone = Hello(
        id = "phone-1",
        name = "Manuel's S23 Ultra",
        platform = "android",
        form = "phone",
        nonce = Base64.getEncoder().encodeToString(ByteArray(16)),
        known = true,
    )

    private fun track(id: String) = OfficialConnectTrack(id = id, title = "Track $id", artist = "Artist")

    private fun state(
        active: Boolean = true,
        playing: Boolean = true,
        trackId: String = "aaaaaaaaaaa",
        positionMs: Long = 1_000L,
        volume: Float = 0.8f,
        repeat: String = OfficialConnectRepeat.OFF,
        shuffle: Boolean = false,
    ) = State(
        active = active,
        playing = playing,
        track = if (active) track(trackId) else null,
        positionMs = positionMs,
        durationMs = 200_000L,
        volume = volume,
        repeat = repeat,
        shuffle = shuffle,
    )

    @Test
    fun phonePlayingBecomesSpeakerAndSuppressesLocalPublishAndIncomingControls() {
        val logic = OfficialConnectSessionLogic()
        logic.onConnected(phone, nowMs = 0L)
        val snapshot = logic.onRemoteState(state(playing = true), receivedAtMs = 100L)

        assertEquals(OfficialConnectSpeaker.PHONE, snapshot.speaker)
        assertTrue(logic.canSendControl())
        assertFalse(logic.canApplyControl())

        // One inactive frame clears the desktop on the phone, then silence:
        // the speaker publishes, the remote must not compete or echo.
        val first = logic.publishLocal(state(trackId = "bbbbbbbbbbb"), null, nowMs = 200L)
        assertEquals(1, first.size)
        assertEquals(false, (first.single() as State).active)
        assertTrue(logic.publishLocal(state(trackId = "bbbbbbbbbbb", positionMs = 2_000L), null, nowMs = 300L).isEmpty())
        assertTrue(logic.publishLocal(state(active = false, playing = false), null, nowMs = 400L).isEmpty())
    }

    @Test
    fun desktopPlayingPublishesQueueAndStateWithPositionThrottle() {
        val logic = OfficialConnectSessionLogic(positionPublishIntervalMs = 1_000L)
        logic.onConnected(phone, nowMs = 0L)
        logic.onRemoteState(state(active = false, playing = false), receivedAtMs = 10L)
        val queue = Queue(tracks = listOf(track("aaaaaaaaaaa"), track("bbbbbbbbbbb")), index = 0)

        val first = logic.publishLocal(state(positionMs = 1_000L), queue, nowMs = 100L)
        assertEquals(listOf(queue, state(positionMs = 1_000L)), first)
        assertEquals(OfficialConnectSpeaker.DESKTOP, logic.snapshot.speaker)
        assertFalse(logic.canSendControl())
        assertTrue(logic.canApplyControl())

        // Ordinary position advance inside the window is throttled.
        assertTrue(logic.publishLocal(state(positionMs = 1_400L), queue, nowMs = 500L).isEmpty())
        // After the interval, a position frame goes out (queue unchanged).
        val due = logic.publishLocal(state(positionMs = 2_100L), queue, nowMs = 1_200L)
        assertEquals(listOf(state(positionMs = 2_100L)), due)

        // Meaningful changes publish immediately, even inside the window.
        val paused = state(playing = false, positionMs = 2_200L)
        assertEquals(listOf(paused), logic.publishLocal(paused, queue, nowMs = 1_300L))
        val louder = paused.copy(volume = 0.5f)
        assertEquals(listOf(louder), logic.publishLocal(louder, queue, nowMs = 1_350L))
        val shuffled = louder.copy(shuffle = true, repeat = OfficialConnectRepeat.ALL)
        assertEquals(listOf(shuffled), logic.publishLocal(shuffled, queue, nowMs = 1_400L))

        // A seek-sized jump publishes immediately; a queue change sends both.
        val seeked = shuffled.copy(positionMs = 90_000L)
        assertEquals(listOf(seeked), logic.publishLocal(seeked, queue, nowMs = 1_450L))
        val nextQueue = Queue(tracks = queue.tracks, index = 1)
        val nextState = state(trackId = "bbbbbbbbbbb", positionMs = 0L, volume = 0.5f, shuffle = true, repeat = OfficialConnectRepeat.ALL)
        assertEquals(
            listOf(nextQueue, nextState),
            logic.publishLocal(nextState, nextQueue, nowMs = 1_500L),
        )
    }

    @Test
    fun bothPausedKeepsPreviousSpeakerAndInactiveRemoteAllowsDesktopControl() {
        val logic = OfficialConnectSessionLogic()
        logic.onConnected(phone, nowMs = 0L)
        logic.onRemoteState(state(playing = true), receivedAtMs = 10L)
        assertEquals(OfficialConnectSpeaker.PHONE, logic.snapshot.speaker)

        // Phone pauses with a track loaded; desktop also has one paused.
        logic.publishLocal(state(playing = false, trackId = "bbbbbbbbbbb"), null, nowMs = 2_000L)
        val paused = logic.onRemoteState(state(playing = false), receivedAtMs = 2_100L)
        assertEquals(OfficialConnectSpeaker.PHONE, paused.speaker)
        assertTrue(logic.canSendControl())

        // Phone goes inactive: desktop becomes speaker and accepts controls.
        val inactive = logic.onRemoteState(state(active = false, playing = false), receivedAtMs = 2_200L)
        assertEquals(OfficialConnectSpeaker.DESKTOP, inactive.speaker)
        assertFalse(logic.canSendControl())
        assertTrue(logic.canApplyControl())
    }

    @Test
    fun pausedDesktopDoesNotClaimSpeakerBeforeFirstPhoneState() {
        val logic = OfficialConnectSessionLogic()
        logic.onConnected(phone, nowMs = 1_000L)
        assertTrue(
            logic.publishLocal(state(playing = false), null, nowMs = 1_100L, force = true).isEmpty(),
            "paused local state must wait for the phone's first state",
        )
        // Playing desktop is unambiguous and publishes at once.
        assertEquals(1, logic.publishLocal(state(playing = true), null, nowMs = 1_200L).size)

        val logic2 = OfficialConnectSessionLogic()
        logic2.onConnected(phone, nowMs = 1_000L)
        // After the grace window with no phone state, paused desktop publishes.
        assertEquals(1, logic2.publishLocal(state(playing = false), null, nowMs = 3_000L).size)
    }

    @Test
    fun remoteStateIsNormalizedAndQueueWindowIs20Behind150Ahead() {
        val logic = OfficialConnectSessionLogic()
        logic.onConnected(phone, nowMs = 0L)
        val snapshot = logic.onRemoteState(
            state(volume = 4f, repeat = "sometimes").copy(rate = -1f),
            receivedAtMs = 10L,
        )
        assertEquals(1f, snapshot.state?.volume)
        assertEquals(OfficialConnectRepeat.OFF, snapshot.state?.repeat)
        assertEquals(1f, snapshot.state?.rate)

        val items = (0 until 300).map { "track-$it" }
        val window = officialConnectQueueWindow(items, index = 100) { track(it) }
        assertNotNull(window)
        assertEquals(171, window.tracks.size)
        assertEquals(20, window.index)
        assertEquals("track-80", window.tracks.first().id)
        assertEquals("track-250", window.tracks.last().id)
        assertEquals(null, officialConnectQueueWindow(emptyList<String>(), 0) { track(it) })
    }

    @Test
    fun sealedSessionCarriesControlsStateAndQueueAgainstFakePhone() = runBlocking {
        val own = OfficialConnectOwnIdentity(id = "pc-1", name = "Fedora")
        val pairingKey = ByteArray(32) { 7 }
        val serverNonce = ByteArray(16) { (it + 48).toByte() }
        var serverChannel: OfficialConnectCrypto.Channel? = null
        val receivedByPhone = mutableListOf<OfficialConnectMessage>()
        val transport = FakeTransport(
            onText = { fake, incoming ->
                assertTrue(decode(incoming) is Hello)
                fake.enqueueText(
                    Hello(
                        id = "phone-1",
                        name = "Manuel's S23 Ultra",
                        platform = "android",
                        form = "phone",
                        nonce = Base64.getEncoder().encodeToString(serverNonce),
                        known = true,
                    ),
                )
            },
            onBinary = { fake, bytes ->
                val channel = serverChannel ?: run {
                    val (clientToServer, serverToClient) = OfficialConnectCrypto.sessionKeys(
                        pairingKey, fake.clientNonce!!, serverNonce,
                    )
                    OfficialConnectCrypto.Channel(serverToClient, clientToServer).also { serverChannel = it }
                }
                val plain = channel.open(bytes)
                assertNotNull(plain)
                val message = decode(plain.decodeToString())
                receivedByPhone += message
                if (message is Ready) {
                    fake.enqueueBinary(channel.seal(encode(Ready("Manuel's S23 Ultra")).encodeToByteArray()))
                }
            },
        )
        val candidate = OfficialConnectFound("phone-1", "Manuel's S23 Ultra", "192.168.1.42", 47231, OfficialConnectVia.MDNS)
        val greeting = OfficialConnectHandshake.greet({ _, _, _ -> transport }, candidate, own)
        val link = OfficialConnectHandshake.resume(greeting, pairingKey, own)

        val receivedByDesktop = mutableListOf<OfficialConnectMessage>()
        val runJob = async(Dispatchers.Default) { link.run { receivedByDesktop += it } }
        try {
            // Desktop -> phone: remote controls and published local state.
            link.send(Control(action = "pause"))
            link.send(Control(action = "seek", positionMs = 42_000L))
            link.send(Control(action = "volume", volume = 0.4f))
            link.send(Control(action = "repeat", repeat = OfficialConnectRepeat.ONE))
            link.send(Control(action = "shuffle", shuffle = true))
            link.send(Control(action = "jump", id = "bbbbbbbbbbb", index = 3))
            link.send(state(trackId = "ccccccccccc"))
            link.send(Queue(tracks = listOf(track("ccccccccccc")), index = 0))

            // Phone -> desktop: speaker state/queue and a control.
            val channel = serverChannel!!
            transport.enqueueBinary(channel.seal(encode(state(playing = true)).encodeToByteArray()))
            transport.enqueueBinary(
                channel.seal(
                    encode(Queue(tracks = listOf(track("aaaaaaaaaaa"), track("bbbbbbbbbbb")), index = 0))
                        .encodeToByteArray(),
                ),
            )
            transport.enqueueBinary(channel.seal(encode(Control(action = "next")).encodeToByteArray()))

            withTimeout(3_000L) {
                while (receivedByDesktop.size < 3) delay(10L)
            }
            assertTrue(receivedByDesktop[0] is State)
            assertTrue(receivedByDesktop[1] is Queue)
            assertEquals(Control(action = "next"), receivedByDesktop[2])

            val controls = receivedByPhone.filterIsInstance<Control>()
            assertEquals(
                listOf("pause", "seek", "volume", "repeat", "shuffle", "jump"),
                controls.map { it.action },
            )
            assertEquals(42_000L, controls[1].positionMs)
            assertEquals(0.4f, controls[2].volume)
            assertEquals(OfficialConnectRepeat.ONE, controls[3].repeat)
            assertEquals(true, controls[4].shuffle)
            assertEquals("bbbbbbbbbbb", controls[5].id)
            assertTrue(receivedByPhone.any { it is State })
            assertTrue(receivedByPhone.any { it is Queue })
        } finally {
            link.close()
            withTimeout(3_000L) { runJob.await() }
        }
    }

    private class FakeTransport(
        private val onText: (FakeTransport, String) -> Unit,
        private val onBinary: (FakeTransport, ByteArray) -> Unit = { _, _ -> },
    ) : OfficialConnectTransport {
        private val incoming = LinkedBlockingQueue<OfficialConnectIncoming>()
        var clientNonce: ByteArray? = null
            private set

        override suspend fun sendText(text: String) {
            val message = decode(text)
            if (message is Hello) clientNonce = Base64.getDecoder().decode(message.nonce)
            onText(this, text)
        }

        override suspend fun sendBinary(bytes: ByteArray) = onBinary(this, bytes)

        override suspend fun receive(): OfficialConnectIncoming = incoming.take()

        override fun close(reason: String) {
            incoming.offer(OfficialConnectIncoming.Closed(reason))
        }

        fun enqueueText(message: OfficialConnectMessage) {
            incoming.offer(OfficialConnectIncoming.Text(encode(message)))
        }

        fun enqueueBinary(bytes: ByteArray) {
            incoming.offer(OfficialConnectIncoming.Binary(bytes))
        }
    }

    companion object {
        private fun encode(message: OfficialConnectMessage): String =
            OfficialConnectProtocol.json.encodeToString<OfficialConnectMessage>(message)

        private fun decode(text: String): OfficialConnectMessage =
            OfficialConnectProtocol.json.decodeFromString<OfficialConnectMessage>(text)
    }
}
