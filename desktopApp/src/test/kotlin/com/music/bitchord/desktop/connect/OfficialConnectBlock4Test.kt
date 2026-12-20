package com.music.bitchord.desktop.connect

import java.util.Base64
import java.util.concurrent.LinkedBlockingQueue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString

/**
 * Block 4: PC as engine, phone as remote.
 *
 * A [Load] makes the desktop the speaker even though the phone's last
 * state said it was playing; a [Release] is the phone explicitly taking
 * playback back and is respected; losing the session never turns into a
 * stop command for local playback.
 */
class OfficialConnectBlock4Test {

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
    ) = State(
        active = active,
        playing = playing,
        track = if (active) track(trackId) else null,
        positionMs = positionMs,
        durationMs = 200_000L,
    )

    private fun load(
        playing: Boolean = true,
        index: Int = 1,
        positionMs: Long = 42_000L,
    ) = Load(
        tracks = listOf(track("aaaaaaaaaaa"), track("bbbbbbbbbbb"), track("ccccccccccc")),
        index = index,
        positionMs = positionMs,
        playing = playing,
        repeat = OfficialConnectRepeat.ALL,
        shuffle = true,
    )

    @Test
    fun loadMakesDesktopSpeakerAndPhoneRemoteDespiteStalePhoneState() {
        val logic = OfficialConnectSessionLogic()
        logic.onConnected(phone, nowMs = 0L)
        // Phone was playing locally, then the user selected this computer
        // as output there: it hands the queue over with Load.
        logic.onRemoteState(state(playing = true), receivedAtMs = 100L)
        assertEquals(OfficialConnectSpeaker.PHONE, logic.snapshot.speaker)
        assertFalse(logic.canApplyControl())

        val snapshot = logic.onLoad(load())
        assertEquals(OfficialConnectSpeaker.DESKTOP, snapshot.speaker)
        assertTrue(snapshot.desktopIsSpeaker)
        // Phone is now the remote: its controls apply here, and the
        // desktop no longer sends controls to the phone.
        assertTrue(logic.canApplyControl())
        assertFalse(logic.canSendControl())

        // Desktop publishes its queue/state at once so the phone shows
        // this computer as the playing output.
        val queue = Queue(tracks = load().tracks, index = 1)
        val published = logic.publishLocal(
            state(trackId = "bbbbbbbbbbb", positionMs = 42_000L),
            queue,
            nowMs = 200L,
            force = true,
        )
        assertEquals(2, published.size)
        assertEquals(queue, published[0])
        assertEquals(true, (published[1] as State).playing)
    }

    @Test
    fun pausedLoadStillClaimsDesktopSpeakerImmediately() {
        val logic = OfficialConnectSessionLogic()
        logic.onConnected(phone, nowMs = 1_000L)
        logic.onLoad(load(playing = false))
        // Inside the first-state grace window a paused local track would
        // normally wait; an explicit handoff must not.
        val published = logic.publishLocal(
            state(playing = false, trackId = "bbbbbbbbbbb", positionMs = 42_000L),
            null,
            nowMs = 1_100L,
            force = true,
        )
        assertEquals(1, published.size)
        assertEquals(OfficialConnectSpeaker.DESKTOP, logic.snapshot.speaker)
        assertTrue(logic.canApplyControl())
    }

    @Test
    fun phoneRemoteStateAfterLoadDoesNotStealSpeakerBack() {
        val logic = OfficialConnectSessionLogic()
        logic.onConnected(phone, nowMs = 0L)
        logic.onLoad(load())
        // As remote, the phone may still publish its own inactive/paused
        // local state; that must not take the speaker role back.
        val inactive = logic.onRemoteState(state(active = false, playing = false), receivedAtMs = 100L)
        assertEquals(OfficialConnectSpeaker.DESKTOP, inactive.speaker)
        val paused = logic.onRemoteState(state(playing = false), receivedAtMs = 200L)
        assertEquals(OfficialConnectSpeaker.DESKTOP, paused.speaker)
        assertTrue(logic.canApplyControl())
    }

    @Test
    fun newPlayingPhoneStateAfterLoadMeansPhoneTookPlaybackBack() {
        val logic = OfficialConnectSessionLogic()
        logic.onConnected(phone, nowMs = 0L)
        logic.onLoad(load())
        // A fresh playing state after the handoff is the phone playing
        // again: never two speakers.
        val snapshot = logic.onRemoteState(state(playing = true), receivedAtMs = 100L)
        assertEquals(OfficialConnectSpeaker.PHONE, snapshot.speaker)
        assertFalse(logic.canApplyControl())
        assertTrue(logic.canSendControl())
    }

    @Test
    fun releaseIsRespectedUntilLocalPlaybackOrNewLoad() {
        val logic = OfficialConnectSessionLogic()
        logic.onConnected(phone, nowMs = 0L)
        logic.onLoad(load())
        logic.publishLocal(state(trackId = "bbbbbbbbbbb"), null, nowMs = 100L, force = true)
        assertEquals(OfficialConnectSpeaker.DESKTOP, logic.snapshot.speaker)

        // User explicitly selected the phone as output again.
        val released = logic.onRelease()
        assertEquals(OfficialConnectSpeaker.PHONE, released.speaker)
        assertFalse(logic.canApplyControl())
        assertTrue(logic.canSendControl())

        // One inactive frame clears the desktop on the phone, then the
        // paused handed-back queue stays quiet instead of forcing the
        // desktop back in as speaker.
        val first = logic.publishLocal(
            state(playing = false, trackId = "bbbbbbbbbbb"),
            null,
            nowMs = 200L,
        )
        assertEquals(1, first.size)
        assertEquals(false, (first.single() as State).active)
        assertTrue(
            logic.publishLocal(state(playing = false, trackId = "bbbbbbbbbbb"), null, nowMs = 300L)
                .isEmpty(),
        )
        assertEquals(OfficialConnectSpeaker.PHONE, logic.snapshot.speaker)

        // A new Load hands playback back to this computer.
        assertEquals(OfficialConnectSpeaker.DESKTOP, logic.onLoad(load()).speaker)
        assertTrue(logic.canApplyControl())
    }

    @Test
    fun localPlaybackStartedOnDesktopAfterReleaseBecomesSpeaker() {
        val logic = OfficialConnectSessionLogic()
        logic.onConnected(phone, nowMs = 0L)
        logic.onLoad(load())
        logic.onRelease()
        assertEquals(OfficialConnectSpeaker.PHONE, logic.snapshot.speaker)

        // The user pressed play on the desktop itself: a new local choice.
        val published = logic.publishLocal(
            state(playing = true, trackId = "bbbbbbbbbbb"),
            null,
            nowMs = 5_000L,
            force = true,
        )
        assertEquals(OfficialConnectSpeaker.DESKTOP, logic.snapshot.speaker)
        assertEquals(1, published.size)
        assertEquals(true, (published.single() as State).active)
    }

    @Test
    fun disconnectWhileDesktopSpeakerOnlyForgetsSession() {
        val logic = OfficialConnectSessionLogic()
        logic.onConnected(phone, nowMs = 0L)
        logic.onLoad(load())
        logic.publishLocal(state(trackId = "bbbbbbbbbbb"), null, nowMs = 100L, force = true)
        assertEquals(OfficialConnectSpeaker.DESKTOP, logic.snapshot.speaker)

        // Phone app closed / session dropped: ownership is forgotten, but
        // nothing in the logic asks local playback to stop, and a later
        // reconnect starts from a clean, unowned state.
        val gone = logic.onDisconnected()
        assertEquals(OfficialConnectSpeaker.NONE, gone.speaker)
        assertEquals(null, gone.peerId)
        assertFalse(logic.canApplyControl())
        assertFalse(logic.canSendControl())

        logic.onConnected(phone, nowMs = 10_000L)
        // Local playback never stopped, so the desktop is speaker again
        // as soon as the phone reconnects.
        assertEquals(OfficialConnectSpeaker.DESKTOP, logic.snapshot.speaker)
        // The still-playing desktop queue publishes again on reconnect,
        // so the phone sees this computer as the playing output.
        val published = logic.publishLocal(
            state(trackId = "bbbbbbbbbbb", positionMs = 60_000L),
            null,
            nowMs = 10_100L,
            force = true,
        )
        assertEquals(1, published.size)
        assertEquals(OfficialConnectSpeaker.DESKTOP, logic.snapshot.speaker)
    }

    @Test
    fun loadQueueWindowAndIndexAreClamped() {
        val logic = OfficialConnectSessionLogic()
        logic.onConnected(phone, nowMs = 0L)
        val snapshot = logic.onLoad(load(index = 99))
        assertEquals(2, snapshot.queue?.index)
        assertEquals(3, snapshot.queue?.tracks?.size)
    }

    @Test
    fun sanitizeLoadDropsNonPortableAndFollowsPlayingTrack() {
        val mixed = Load(
            tracks = listOf(
                track("local-file-1"),
                track("aaaaaaaaaaa"),
                track("addon:xyz"),
                track("bbbbbbbbbbb"),
            ),
            index = 3,
            positionMs = -5L,
            playing = true,
            repeat = "sometimes",
            shuffle = true,
        )
        val clean = sanitizeOfficialLoad(mixed)
        assertNotNull(clean)
        assertEquals(listOf("aaaaaaaaaaa", "bbbbbbbbbbb"), clean.tracks.map { it.id })
        assertEquals(1, clean.index)
        assertEquals(0L, clean.positionMs)
        assertEquals(OfficialConnectRepeat.OFF, clean.repeat)
        assertTrue(clean.shuffle)
    }

    @Test
    fun sanitizeLoadWindowsHugeQueueAroundPlayingTrack() {
        val huge = Load(
            tracks = (0 until 1000).map { track("t%010d".format(it)) },
            index = 999,
            positionMs = 0L,
            playing = true,
        )
        val clean = sanitizeOfficialLoad(huge)
        assertNotNull(clean)
        assertEquals(21, clean.tracks.size)
        assertEquals(20, clean.index)
        assertEquals("t0000000999", clean.tracks[clean.index].id)
        // Remote queue snapshot index must stay inside the truncated list.
        val logic = OfficialConnectSessionLogic()
        logic.onConnected(phone, nowMs = 0L)
        val snapshot = logic.onRemoteQueue(Queue(tracks = huge.tracks, index = 999))
        assertEquals(171, snapshot.queue?.tracks?.size)
        assertTrue((snapshot.queue?.index ?: -1) in 0..170)
    }

    @Test
    fun sanitizeLoadRefusesUnplayableCurrentTrack() {
        // Current track is a local/addon-only id: caller answers
        // `unplayable`, session and speaker stay untouched.
        assertNull(sanitizeOfficialLoad(load().copy(
            tracks = listOf(track("local-file-1"), track("bbbbbbbbbbb")),
            index = 0,
        )))
        assertNull(sanitizeOfficialLoad(load().copy(tracks = emptyList(), index = 0)))
        assertNull(sanitizeOfficialLoad(load().copy(index = 99)))
        assertTrue(isPortableOfficialTrackId("aB3-_xY9zQ0"))
        assertFalse(isPortableOfficialTrackId("short"))
        assertFalse(isPortableOfficialTrackId("has space!!"))
    }

    @Test
    fun loadFromStateAndQueueKeepsContinuity() {
        val queue = Queue(
            tracks = listOf(track("aaaaaaaaaaa"), track("bbbbbbbbbbb"), track("ccccccccccc")),
            index = 1,
        )
        val handed = officialLoadFrom(
            state(trackId = "bbbbbbbbbbb", positionMs = 42_000L)
                .copy(repeat = OfficialConnectRepeat.ONE, shuffle = true),
            queue,
        )
        assertNotNull(handed)
        assertEquals(1, handed.index)
        assertEquals(42_000L, handed.positionMs)
        assertTrue(handed.playing)
        assertEquals(OfficialConnectRepeat.ONE, handed.repeat)
        assertTrue(handed.shuffle)
        assertEquals(queue.tracks, handed.tracks)

        // No queue published yet: single-track handoff still travels.
        val single = officialLoadFrom(state(trackId = "bbbbbbbbbbb"), null)
        assertNotNull(single)
        assertEquals(listOf("bbbbbbbbbbb"), single.tracks.map { it.id })
        assertEquals(0, single.index)

        // Nothing loaded / non-portable current: no handoff invented.
        assertNull(officialLoadFrom(state(active = false, playing = false), queue))
        assertNull(officialLoadFrom(state(trackId = "local-file-1"), null))
    }

    @Test
    fun sendingLoadAndReleaseFlipSpeakerExplicitly() {
        val logic = OfficialConnectSessionLogic()
        logic.onConnected(phone, nowMs = 0L)
        logic.publishLocal(state(trackId = "bbbbbbbbbbb"), null, nowMs = 100L, force = true)
        assertEquals(OfficialConnectSpeaker.DESKTOP, logic.snapshot.speaker)

        // Desktop passes playback to the phone from the output menu.
        val sent = logic.onLoadSent()
        assertEquals(OfficialConnectSpeaker.PHONE, sent.speaker)
        assertTrue(logic.canSendControl())
        assertFalse(logic.canApplyControl())
        // Paused local queue publishes one inactive frame, then silence.
        val first = logic.publishLocal(state(playing = false, trackId = "bbbbbbbbbbb"), null, nowMs = 200L)
        assertEquals(1, first.size)
        assertEquals(false, (first.single() as State).active)
        assertTrue(logic.publishLocal(state(playing = false, trackId = "bbbbbbbbbbb"), null, nowMs = 300L).isEmpty())

        // Desktop takes it back: speaker again, controls apply here.
        val back = logic.onReleaseSent()
        assertEquals(OfficialConnectSpeaker.DESKTOP, back.speaker)
        assertTrue(logic.canApplyControl())
        assertFalse(logic.canSendControl())
        val published = logic.publishLocal(
            state(trackId = "bbbbbbbbbbb", positionMs = 42_000L),
            Queue(tracks = load().tracks, index = 1),
            nowMs = 400L,
            force = true,
        )
        assertEquals(2, published.size)
    }

    @Test
    fun sealedSessionCarriesLoadReleaseAndUnplayableAgainstFakePhone() = runBlocking {
        val own = OfficialConnectOwnIdentity(id = "pc-1", name = "fedorahyprluna")
        val pairingKey = ByteArray(32) { 9 }
        val serverNonce = ByteArray(16) { (it + 80).toByte() }
        var serverChannel: OfficialConnectCrypto.Channel? = null
        val receivedByPhone = mutableListOf<OfficialConnectMessage>()
        val transport = FakeTransport(
            onText = { fake, incoming ->
                assertTrue(decode(incoming) is Hello)
                fake.enqueueText(phone.copy(nonce = Base64.getEncoder().encodeToString(serverNonce)))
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
                    fake.enqueueBinary(channel.seal(encode(Ready(phone.name)).encodeToByteArray()))
                }
            },
        )
        val candidate = OfficialConnectFound("phone-1", phone.name, "192.168.1.127", 47231, OfficialConnectVia.MDNS)
        val greeting = OfficialConnectHandshake.greet({ _, _, _ -> transport }, candidate, own)
        val link = OfficialConnectHandshake.resume(greeting, pairingKey, own)
        val receivedByDesktop = mutableListOf<OfficialConnectMessage>()
        val runJob = async(Dispatchers.Default) { link.run { receivedByDesktop += it } }
        try {
            // Desktop -> phone: handoff, take-back, unplayable answer.
            link.send(load())
            link.send(Release(stop = true))
            link.send(OfficialConnectError(code = "unplayable", message = "nope"))

            // Phone -> desktop: selects this computer as output (Load),
            // then takes playback back (Release).
            val channel = serverChannel!!
            transport.enqueueBinary(channel.seal(encode(load()).encodeToByteArray()))
            transport.enqueueBinary(channel.seal(encode(Release(stop = true)).encodeToByteArray()))

            withTimeout(3_000L) {
                while (receivedByDesktop.size < 2) delay(10L)
            }
            val receivedLoad = receivedByDesktop[0] as Load
            assertEquals(1, receivedLoad.index)
            assertEquals(42_000L, receivedLoad.positionMs)
            assertEquals(OfficialConnectRepeat.ALL, receivedLoad.repeat)
            assertTrue(receivedLoad.shuffle)
            assertEquals(Release(stop = true), receivedByDesktop[1])

            val sentLoad = receivedByPhone.filterIsInstance<Load>().single()
            assertEquals(load().tracks, sentLoad.tracks)
            assertEquals(Release(stop = true), receivedByPhone.filterIsInstance<Release>().single())
            assertEquals(
                "unplayable",
                receivedByPhone.filterIsInstance<OfficialConnectError>().single().code,
            )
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
