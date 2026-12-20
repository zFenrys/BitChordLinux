/*
 * Adapted from the official BitChord Android app's OfficialConnectCryptoTest
 * (https://github.com/kushagrasinghx/BitChord), GPL-3.0; see LICENSE.
 * The shared vector must stay identical on phone and desktop: a difference
 * here is a phone and a PC that can never pair.
 */
package com.music.bitchord.desktop.connect

import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPair
import java.security.interfaces.ECPublicKey
import java.security.spec.ECPrivateKeySpec
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString

class OfficialConnectCryptoTest {

    private fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private val clientPriv = hex("11".repeat(32))
    private val clientPub = hex(
        "040217e617f0b6443928278f96999e69a23a4f2c152bdf6d6cdf66e5b80282d4ed" +
            "194a7debcb97712d2dda3ca85aa8765a56f45fc758599652f2897c65306e5794",
    )
    private val serverPub = hex(
        "04d65a93977caa3d1b081852ff57a79e465f1660577304baead505dd3a48589cf3" +
            "50185e895372df6221ea3a137557e473fddb6755f05bd507c3c533fce9c91285",
    )
    private val clientNonce = hex("000102030405060708090a0b0c0d0e0f")
    private val serverNonce = hex("101112131415161718191a1b1c1d1e1f")

    @Test
    fun matchesTheOfficialVector() {
        val template = OfficialConnectCrypto.generateKeyPair().public as ECPublicKey
        val clientPublic = OfficialConnectCrypto.decodePublic(clientPub, template)
        assertContentEquals(clientPub, OfficialConnectCrypto.encodePublic(clientPublic))
        val clientPrivate = KeyFactory.getInstance("EC")
            .generatePrivate(ECPrivateKeySpec(BigInteger(1, clientPriv), template.params))
        val shared = OfficialConnectCrypto.agree(
            KeyPair(clientPublic, clientPrivate),
            OfficialConnectCrypto.decodePublic(serverPub, template),
        )
        assertContentEquals(hex("ccfc261f58193c98ca4ad4a53bbac6f0ee29bc4d48438090446908622ca79af6"), shared)

        val transcript = OfficialConnectCrypto.transcript("pc-1", "phone-1", clientNonce, serverNonce, clientPub, serverPub)
        assertContentEquals(hex("917f3df64a233368e3e6fd15c9a0299a88097a7e5f5c85373af37c212eb2cecd"), transcript)
        assertEquals("015679", OfficialConnectCrypto.pairingCode(shared, transcript))

        val key = OfficialConnectCrypto.pairingKey(shared, transcript)
        assertContentEquals(hex("4395c41fe2edb50476682d294cc441beb83c3721cb756b86afe3a516db84d6bb"), key)

        val (c2s, s2c) = OfficialConnectCrypto.sessionKeys(key, clientNonce, serverNonce)
        assertContentEquals(hex("5a1cc364da8fec0cff7e5e1e14bab99412c950ea5b07f52ebad3144feed8c4cd"), c2s)
        assertContentEquals(hex("5e0773202f352971f0ee9669dadf26d312e69dcb487e563f048af3bf45471565"), s2c)

        // The desktop's first sealed frame, opened by the phone's side of the channel.
        val frame = hex("0000000000000001127adc3851297a36a8a24bdb9988b8f379cba30a0503bff86b86cd81b0")
        val phone = OfficialConnectCrypto.Channel(sendKey = s2c, receiveKey = c2s)
        assertEquals("{\"t\":\"ready\"}", phone.open(frame)?.decodeToString())
        // And never twice (anti-replay).
        assertNull(phone.open(frame))

        val desktop = OfficialConnectCrypto.Channel(sendKey = c2s, receiveKey = s2c)
        assertContentEquals(frame, desktop.seal("{\"t\":\"ready\"}".toByteArray()))
    }

    @Test
    fun forgedFramesAreRefused() {
        val key = ByteArray(32) { 7 }
        val (c2s, s2c) = OfficialConnectCrypto.sessionKeys(key, clientNonce, serverNonce)
        val sealed = OfficialConnectCrypto.Channel(c2s, s2c).seal("hello".toByteArray())
        sealed[sealed.size - 1] = (sealed.last() + 1).toByte()
        assertNull(OfficialConnectCrypto.Channel(s2c, c2s).open(sealed))
        // Truncated and empty frames are refused, not crashed on.
        assertNull(OfficialConnectCrypto.Channel(s2c, c2s).open(ByteArray(0)))
        assertNull(OfficialConnectCrypto.Channel(s2c, c2s).open(sealed.copyOf(10)))
    }

    @Test
    fun sealOpenRoundTripBothDirections() {
        val key = ByteArray(32) { it.toByte() }
        val (c2s, s2c) = OfficialConnectCrypto.sessionKeys(key, clientNonce, serverNonce)
        val desktop = OfficialConnectCrypto.Channel(sendKey = c2s, receiveKey = s2c)
        val phone = OfficialConnectCrypto.Channel(sendKey = s2c, receiveKey = c2s)
        repeat(5) { i ->
            val msg = "{\"t\":\"ping\",\"at\":$i}"
            assertEquals(msg, phone.open(desktop.seal(msg.toByteArray()))?.decodeToString())
            assertEquals(msg, desktop.open(phone.seal(msg.toByteArray()))?.decodeToString())
        }
        // Out-of-order (older counter after newer) is a replay and is refused.
        val first = desktop.seal("one".toByteArray())
        val second = desktop.seal("two".toByteArray())
        assertEquals("two", phone.open(second)?.decodeToString())
        assertNull(phone.open(first))
    }

    /**
     * The whole pairing in memory, as the wire will do it: hellos with nonces,
     * ephemeral P-256 offers, same six digits on both screens, same pairing
     * key kept by both, then a sealed session in both directions.
     */
    @Test
    fun simulatedPairingBetweenTwoInstances() {
        val desktopId = OfficialConnectCrypto.randomId()
        val phoneId = OfficialConnectCrypto.randomId()
        val desktopNonce = OfficialConnectCrypto.nonce()
        val phoneNonce = OfficialConnectCrypto.nonce()
        assertEquals(OfficialConnectCrypto.NONCE_BYTES, desktopNonce.size)

        val desktopPair = OfficialConnectCrypto.generateKeyPair()
        val phonePair = OfficialConnectCrypto.generateKeyPair()
        val desktopPub = OfficialConnectCrypto.encodePublic(desktopPair.public as ECPublicKey)
        val phonePub = OfficialConnectCrypto.encodePublic(phonePair.public as ECPublicKey)

        // Each side decodes the other's offer against its own key as template.
        val desktopShared = OfficialConnectCrypto.agree(
            desktopPair,
            OfficialConnectCrypto.decodePublic(phonePub, desktopPair.public as ECPublicKey),
        )
        val phoneShared = OfficialConnectCrypto.agree(
            phonePair,
            OfficialConnectCrypto.decodePublic(desktopPub, phonePair.public as ECPublicKey),
        )
        assertContentEquals(desktopShared, phoneShared)

        // Transcript order is the dialler's (desktop first) on both sides.
        val transcript = OfficialConnectCrypto.transcript(
            desktopId, phoneId, desktopNonce, phoneNonce, desktopPub, phonePub,
        )
        val desktopCode = OfficialConnectCrypto.pairingCode(desktopShared, transcript)
        val phoneCode = OfficialConnectCrypto.pairingCode(phoneShared, transcript)
        assertEquals(desktopCode, phoneCode)
        assertTrue(desktopCode.matches(Regex("\\d{6}")))

        val desktopKey = OfficialConnectCrypto.pairingKey(desktopShared, transcript)
        val phoneKey = OfficialConnectCrypto.pairingKey(phoneShared, transcript)
        assertContentEquals(desktopKey, phoneKey)

        // A later connection: session keys from the kept pairing key + fresh nonces.
        val (c2s, s2c) = OfficialConnectCrypto.sessionKeys(desktopKey, desktopNonce, phoneNonce)
        val desktop = OfficialConnectCrypto.Channel(sendKey = c2s, receiveKey = s2c)
        val phone = OfficialConnectCrypto.Channel(sendKey = s2c, receiveKey = c2s)
        val ready = OfficialConnectProtocol.json.encodeToString<OfficialConnectMessage>(Ready())
        assertEquals(ready, phone.open(desktop.seal(ready.toByteArray()))?.decodeToString())
        assertEquals(ready, desktop.open(phone.seal(ready.toByteArray()))?.decodeToString())
    }

    @Test
    fun protocolJsonRoundTrips() {
        val json = OfficialConnectProtocol.json
        val hello = Hello(
            id = "pc-1",
            name = "Manuel's PC",
            platform = "linux",
            form = "desktop",
            nonce = Base64.getEncoder().encodeToString(clientNonce),
        )
        val helloWire = json.encodeToString<OfficialConnectMessage>(hello)
        assertTrue(helloWire.contains("\"t\":\"hello\""), helloWire)
        assertEquals(hello, json.decodeFromString<OfficialConnectMessage>(helloWire))

        val state = State(
            active = true,
            playing = true,
            track = OfficialConnectTrack(id = "dQw4w9WgXcQ", title = "Song", artist = "Artist", durationMs = 225_000),
            positionMs = 1_000,
            durationMs = 225_000,
            volume = 0.5f,
            repeat = OfficialConnectRepeat.ALL,
            shuffle = true,
        )
        assertEquals(state, json.decodeFromString<OfficialConnectMessage>(json.encodeToString<OfficialConnectMessage>(state)))

        val control = Control(action = "seek", positionMs = 42_000)
        assertEquals(control, json.decodeFromString<OfficialConnectMessage>(json.encodeToString<OfficialConnectMessage>(control)))

        // Unknown keys from a newer peer are ignored, not fatal.
        val future = """{"t":"hello","v":1,"id":"phone-1","name":"S23","platform":"android",""" +
            """"form":"phone","nonce":"AA==","known":true,"somethingNew":{"x":1}}"""
        val decoded = json.decodeFromString<OfficialConnectMessage>(future) as Hello
        assertEquals(true, decoded.known)

        assertEquals(OfficialConnectRepeat.OFF, OfficialConnectRepeat.normalize("bogus"))
        assertEquals(OfficialConnectRepeat.ONE, OfficialConnectRepeat.normalize("one"))
    }
}
