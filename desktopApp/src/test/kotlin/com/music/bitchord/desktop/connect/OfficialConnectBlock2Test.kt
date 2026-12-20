package com.music.bitchord.desktop.connect

import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import java.security.interfaces.ECPublicKey
import java.util.Base64
import java.util.concurrent.LinkedBlockingQueue
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString

class OfficialConnectBlock2Test {

    @Test
    fun mdnsQueryCarriesQuBitOnlyWhenAsked() {
        val unicast = OfficialConnectDiscovery.encodeQuery(unicast = true)
        val multicast = OfficialConnectDiscovery.encodeQuery(unicast = false)
        fun qclass(packet: ByteArray): Int {
            val at = packet.size - 2
            return ((packet[at].toInt() and 0xff) shl 8) or (packet[at + 1].toInt() and 0xff)
        }
        assertEquals(0x8001, qclass(unicast))
        assertEquals(0x0001, qclass(multicast))
        assertTrue(unicast.decodeToString().contains("_bitchord"))
    }

    @Test
    fun mdnsResponseParsesPtrSrvTxtAndClosestAddress() {
        val packet = mdnsResponse(
            instance = "Manuel's S23 Ultra._bitchord._tcp.local",
            target = "s23.local",
            port = 47231,
            txt = listOf("id=phone-123", "v=1", "platform=android"),
            addresses = listOf("10.8.0.2", "192.168.1.42"),
        )
        val found = OfficialConnectDiscovery.parseResponse(packet, from = "192.168.1.42")
        assertEquals(1, found.size)
        assertEquals("phone-123", found.single().id)
        assertEquals("Manuel's S23 Ultra", found.single().name)
        assertEquals("192.168.1.42", found.single().host)
        assertEquals(47231, found.single().port)
        assertEquals(OfficialConnectVia.MDNS, found.single().via)

        // A query (response bit clear) and garbage are ignored, not fatal.
        assertTrue(
            OfficialConnectDiscovery.parseResponse(
                OfficialConnectDiscovery.encodeQuery(),
                from = "192.168.1.42",
            ).isEmpty(),
        )
        assertTrue(OfficialConnectDiscovery.parseResponse(byteArrayOf(1, 2, 3), from = "192.168.1.42").isEmpty())
    }

    @Test
    fun gatewayCandidatesPreferDefaultRouteAndSubnetDotOne() {
        val route = """
            default via 192.168.43.1 dev wlan0 proto dhcp metric 600
            default via 10.8.0.1 dev wg0 proto static metric 50
        """.trimIndent()
        val gateways = OfficialConnectDiscovery.gatewayCandidates(
            route,
            ownAddresses = listOf("192.168.43.17", "10.8.0.2"),
        )
        assertEquals(listOf("192.168.43.1", "10.8.0.1"), gateways)
    }

    @Test
    fun storeKeepsIdentityAndPairingKeyAt600() {
        val dir = Files.createTempDirectory("official-connect-store")
        val file = dir.resolve("official-connect.json")
        val store = OfficialConnectStore(file)
        assertEquals(null, store.peek())
        assertTrue(!Files.exists(file), "peek must not create the store")

        val (_, own) = store.ensureIdentity()
        val (_, ownAgain) = OfficialConnectStore(file).ensureIdentity()
        assertEquals(own.id, ownAgain.id)

        val key = ByteArray(32) { it.toByte() }
        store.savePaired(
            OfficialConnectPairedPhone(
                id = "phone-123",
                name = "Manuel's S23 Ultra",
                key = Base64.getEncoder().encodeToString(key),
                pairedAt = 123L,
                host = "192.168.1.42",
                port = 47231,
            ),
        )
        val loaded = OfficialConnectStore(file).phone("phone-123")
        assertNotNull(loaded)
        assertContentEquals(key, loaded.keyBytes())

        store.updateAddress("phone-123", "S23 Ultra", "192.168.1.99", 47231)
        assertEquals("192.168.1.99", store.phone("phone-123")?.host)
        assertEquals("S23 Ultra", store.phone("phone-123")?.name)

        runCatching { Files.getPosixFilePermissions(file) }.getOrNull()?.let { permissions ->
            assertEquals(
                setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
                permissions,
            )
        }

        store.forget("phone-123")
        assertEquals(null, store.phone("phone-123"))
    }

    @Test
    fun pairingHandshakeAgainstFakePhone() = runBlocking {
        val own = OfficialConnectOwnIdentity(id = "pc-1", name = "Fedora")
        val serverNonce = ByteArray(16) { (it + 16).toByte() }
        var serverCode: String? = null
        var serverKey: ByteArray? = null
        val transport = FakeTransport(onText = { fake, incoming ->
            when (val message = decode(incoming)) {
                is Hello -> fake.enqueueText(
                    Hello(
                        id = "phone-1",
                        name = "Manuel's S23 Ultra",
                        platform = "android",
                        form = "phone",
                        nonce = Base64.getEncoder().encodeToString(serverNonce),
                        known = false,
                    ),
                )
                is PairOffer -> {
                    val clientNonce = fake.clientNonce!!
                    val clientPublic = Base64.getDecoder().decode(message.pub)
                    val serverPair = OfficialConnectCrypto.generateKeyPair()
                    val serverPublic = OfficialConnectCrypto.encodePublic(serverPair.public as ECPublicKey)
                    fake.enqueueText(PairOffer(Base64.getEncoder().encodeToString(serverPublic)))
                    val shared = OfficialConnectCrypto.agree(
                        serverPair,
                        OfficialConnectCrypto.decodePublic(clientPublic, serverPair.public as ECPublicKey),
                    )
                    val transcript = OfficialConnectCrypto.transcript(
                        own.id, "phone-1", clientNonce, serverNonce, clientPublic, serverPublic,
                    )
                    serverCode = OfficialConnectCrypto.pairingCode(shared, transcript)
                    val key = OfficialConnectCrypto.pairingKey(shared, transcript)
                    serverKey = key
                    val (clientToServer, serverToClient) =
                        OfficialConnectCrypto.sessionKeys(key, clientNonce, serverNonce)
                    val channel = OfficialConnectCrypto.Channel(serverToClient, clientToServer)
                    fake.enqueueBinary(channel.seal(encode(Ready("Manuel's S23 Ultra")).encodeToByteArray()))
                }
                else -> error("unexpected $message")
            }
        })
        val candidate = OfficialConnectFound("phone-1", "Manuel's S23 Ultra", "192.168.1.42", 47231, OfficialConnectVia.MDNS)
        val greeting = OfficialConnectHandshake.greet({ _, _, _ -> transport }, candidate, own)
        var shownCode: String? = null
        var keptKey: ByteArray? = null
        val link = OfficialConnectHandshake.pair(
            greeting = greeting,
            own = own,
            onCode = { shownCode = it },
            onPaired = { keptKey = it },
        )
        assertEquals(serverCode, shownCode)
        assertTrue(shownCode!!.matches(Regex("""\d{6}""")))
        assertContentEquals(serverKey!!, keptKey!!)
        assertEquals("phone-1", link.peer.id)
        link.close()
    }

    @Test
    fun resumeHandshakeAgainstFakePhone() = runBlocking {
        val own = OfficialConnectOwnIdentity(id = "pc-1", name = "Fedora")
        val pairingKey = ByteArray(32) { 9 }
        val serverNonce = ByteArray(16) { (it + 32).toByte() }
        val transport = FakeTransport(
            onText = { fake, incoming ->
                val message = decode(incoming)
                assertTrue(message is Hello)
                fake.enqueueText(
                    Hello(
                        id = "phone-1",
                        name = "S23 Ultra",
                        platform = "android",
                        form = "phone",
                        nonce = Base64.getEncoder().encodeToString(serverNonce),
                        known = true,
                    ),
                )
            },
            onBinary = { fake, bytes ->
                val (clientToServer, serverToClient) = OfficialConnectCrypto.sessionKeys(
                    pairingKey, fake.clientNonce!!, serverNonce,
                )
                val channel = OfficialConnectCrypto.Channel(serverToClient, clientToServer)
                val ready = channel.open(bytes)
                assertNotNull(ready)
                assertTrue(decode(ready.decodeToString()) is Ready)
                fake.enqueueBinary(channel.seal(encode(Ready("S23 Ultra")).encodeToByteArray()))
            },
        )
        val candidate = OfficialConnectFound("phone-1", "S23 Ultra", "192.168.1.42", 47231, OfficialConnectVia.REMEMBERED)
        val greeting = OfficialConnectHandshake.greet({ _, _, _ -> transport }, candidate, own)
        val link = OfficialConnectHandshake.resume(greeting, pairingKey, own)
        assertEquals("phone-1", link.peer.id)
        link.close()
    }

    @Test
    fun declinedPairingIsReportedAsDeclined() = runBlocking {
        val own = OfficialConnectOwnIdentity(id = "pc-1", name = "Fedora")
        val serverNonce = ByteArray(16) { 3 }
        val transport = FakeTransport(onText = { fake, incoming ->
            when (decode(incoming)) {
                is Hello -> fake.enqueueText(
                    Hello(
                        id = "phone-1",
                        name = "S23 Ultra",
                        platform = "android",
                        form = "phone",
                        nonce = Base64.getEncoder().encodeToString(serverNonce),
                        known = false,
                    ),
                )
                is PairOffer -> {
                    val serverPair = OfficialConnectCrypto.generateKeyPair()
                    val serverPublic = OfficialConnectCrypto.encodePublic(serverPair.public as ECPublicKey)
                    fake.enqueueText(PairOffer(Base64.getEncoder().encodeToString(serverPublic)))
                    fake.enqueueText(OfficialConnectError(code = "declined", message = "declined"))
                }
                else -> error("unexpected frame")
            }
        })
        val candidate = OfficialConnectFound("phone-1", "S23 Ultra", "192.168.1.42", 47231, OfficialConnectVia.MDNS)
        val greeting = OfficialConnectHandshake.greet({ _, _, _ -> transport }, candidate, own)
        val error = assertFailsWith<OfficialConnectHandshakeException> {
            OfficialConnectHandshake.pair(greeting, own, onCode = {}, onPaired = {})
        }
        assertEquals(OfficialConnectHandshakeCode.DECLINED, error.code)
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
            if (message is Hello) {
                clientNonce = Base64.getDecoder().decode(message.nonce)
            }
            onText(this, text)
        }

        override suspend fun sendBinary(bytes: ByteArray) {
            onBinary(this, bytes)
        }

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

        private fun mdnsResponse(
            instance: String,
            target: String,
            port: Int,
            txt: List<String>,
            addresses: List<String>,
        ): ByteArray {
            val out = ByteArrayOutputStream()
            fun u16(value: Int) {
                out.write((value ushr 8) and 0xff)
                out.write(value and 0xff)
            }
            fun name(value: String) {
                for (label in value.split('.')) {
                    val bytes = label.encodeToByteArray()
                    out.write(bytes.size)
                    out.write(bytes)
                }
                out.write(0)
            }
            fun record(owner: String, type: Int, data: ByteArray) {
                name(owner)
                u16(type)
                u16(0x8001) // cache-flush + IN
                out.write(byteArrayOf(0, 0, 0, 120)) // TTL
                u16(data.size)
                out.write(data)
            }
            fun nameData(value: String): ByteArray {
                val data = ByteArrayOutputStream()
                for (label in value.split('.')) {
                    val bytes = label.encodeToByteArray()
                    data.write(bytes.size)
                    data.write(bytes)
                }
                data.write(0)
                return data.toByteArray()
            }

            u16(0) // id
            u16(0x8400) // response + authoritative
            u16(0) // questions
            u16(3) // answers: PTR, SRV, TXT
            u16(0) // authorities
            u16(addresses.size) // additionals: A records
            record("_bitchord._tcp.local", 12, nameData(instance))
            val srv = ByteArrayOutputStream().apply {
                write(byteArrayOf(0, 0, 0, 0)) // priority + weight
                write((port ushr 8) and 0xff)
                write(port and 0xff)
                write(nameData(target))
            }.toByteArray()
            record(instance, 33, srv)
            val txtData = ByteArrayOutputStream().apply {
                for (entry in txt) {
                    val bytes = entry.encodeToByteArray()
                    write(bytes.size)
                    write(bytes)
                }
            }.toByteArray()
            record(instance, 16, txtData)
            for (address in addresses) {
                record(
                    target,
                    1,
                    address.split('.').map { it.toInt().toByte() }.toByteArray(),
                )
            }
            return out.toByteArray()
        }
    }
}
