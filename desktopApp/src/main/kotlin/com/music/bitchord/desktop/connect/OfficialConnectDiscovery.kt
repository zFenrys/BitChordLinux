/*
 * BitChord Connect (official protocol) support for BitChordLinux.
 *
 * Adapted from TeamBitChord/BitChord-PC `desktop/src/connect/discovery.ts`,
 * licensed under the GNU General Public License v3.0. This file is likewise
 * distributed under GPL-3.0; see the LICENSE file at the root of this
 * repository. Changes from upstream: Kotlin/JVM implementation, diagnostics.
 */

package com.music.bitchord.desktop.connect

import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.StandardSocketOptions
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** How a candidate phone address was found. It is only an address to dial, never proof of identity. */
enum class OfficialConnectVia { MDNS, GATEWAY, REMEMBERED }

data class OfficialConnectFound(
    val id: String?,
    val name: String?,
    val host: String,
    val port: Int,
    val via: OfficialConnectVia,
)

data class OfficialConnectInterface(
    val name: String,
    val address: Inet4Address,
    val networkInterface: NetworkInterface? = null,
)

/**
 * Finding phones running the official BitChord app.
 *
 * mDNS is asked two ways, exactly as the official desktop does:
 * - from an ephemeral port on every IPv4 interface, with the QU bit, so the
 *   phone answers by unicast;
 * - from the standard multicast port 5353, without QU, so the phone answers
 *   the group. Linux host firewalls commonly accept that multicast reply
 *   while dropping the unicast reply to an ephemeral port.
 *
 * Nothing found here is trusted: the handshake's keys settle who answered.
 */
class OfficialConnectDiscovery(
    private val interfacesProvider: () -> List<OfficialConnectInterface> = ::officialConnectIpv4Interfaces,
    private val routeTextProvider: () -> String = ::officialConnectDefaultRouteText,
    private val log: (String) -> Unit = {},
) {
    suspend fun browse(waitMs: Long = 2_500L, mdnsPort: Int = MDNS_PORT): List<OfficialConnectFound> {
        val interfaces = interfacesProvider()
        log(
            "discovery: interfaces=" + if (interfaces.isEmpty()) {
                "none"
            } else {
                interfaces.joinToString(", ") { "${it.name}/${it.address.hostAddress}" }
            },
        )
        if (interfaces.isEmpty()) return emptyList()

        val found = LinkedHashMap<String, OfficialConnectFound>()
        val collectLock = Any()
        fun collect(packet: ByteArray, source: String, path: String) {
            val entries = parseResponse(packet, source, log)
            if (entries.isEmpty()) {
                log("discovery: $path packet from $source (${packet.size} bytes), no usable _bitchord._tcp service")
                return
            }
            synchronized(collectLock) {
                for (entry in entries) {
                    val key = entry.id ?: "${entry.host}:${entry.port}"
                    val previous = found[key]
                    if (previous == null) {
                        found[key] = entry
                        log(
                            "discovery: $path found ${entry.name ?: "phone"} id=${entry.id ?: "?"} " +
                                "at ${entry.host}:${entry.port} (packet from $source)",
                        )
                    } else {
                        log("discovery: $path duplicate for id=${entry.id ?: "?"} at ${entry.host}:${entry.port}; keeping ${previous.host}:${previous.port}")
                    }
                }
            }
        }

        val unicastQuery = encodeQuery(SERVICE, unicast = true)
        val multicastQuery = encodeQuery(SERVICE, unicast = false)
        coroutineScope {
            val jobs = interfaces.map { iface ->
                async { askUnicast(iface, mdnsPort, unicastQuery, waitMs, ::collect) }
            } + async { askMulticast(interfaces, mdnsPort, multicastQuery, waitMs, ::collect) }
            jobs.forEach { it.await() }
        }
        val result = synchronized(collectLock) { found.values.toList() }
        log("discovery: mDNS finished, ${result.size} candidate(s)")
        return result
    }

    /**
     * Default gateways plus each subnet's `.1`: on a phone hotspot or USB
     * tether the phone is usually the gateway, where mDNS is least reliable.
     */
    fun gateways(): List<String> {
        val interfaces = interfacesProvider()
        val routeText = runCatching(routeTextProvider).getOrElse {
            log("discovery: could not read default route: ${it.message ?: it.javaClass.simpleName}")
            ""
        }
        val result = gatewayCandidates(routeText, interfaces.map { it.address.hostAddress })
        log("discovery: gateway candidates=${if (result.isEmpty()) "none" else result.joinToString(", ")}")
        return result
    }

    private suspend fun askUnicast(
        iface: OfficialConnectInterface,
        port: Int,
        query: ByteArray,
        waitMs: Long,
        collect: (ByteArray, String, String) -> Unit,
    ) {
        val socket = try {
            MulticastSocket(null).apply {
                reuseAddress = true
                bind(InetSocketAddress(iface.address, 0))
                timeToLive = 255
                iface.networkInterface?.let { networkInterface = it }
            }
        } catch (error: Exception) {
            log("discovery: unicast socket on ${iface.name}/${iface.address.hostAddress} failed: ${error.message ?: error.javaClass.simpleName}")
            return
        }
        log("discovery: unicast QU query from ${iface.name}/${iface.address.hostAddress}:${socket.localPort}")
        receiveUntil(socket, waitMs, "unicast ${iface.name}", collect) {
            sendQuery(socket, query, port)
        }
    }

    private suspend fun askMulticast(
        interfaces: List<OfficialConnectInterface>,
        port: Int,
        query: ByteArray,
        waitMs: Long,
        collect: (ByteArray, String, String) -> Unit,
    ) {
        val socket = try {
            MulticastSocket(null).apply {
                reuseAddress = true
                bind(InetSocketAddress(port))
                timeToLive = 255
                // We do not need our own query back.
                setOption(StandardSocketOptions.IP_MULTICAST_LOOP, false)
            }
        } catch (error: Exception) {
            log("discovery: multicast socket on $port unavailable: ${error.message ?: error.javaClass.simpleName}")
            return
        }
        val group = InetAddress.getByName(MDNS_GROUP)
        var joined = 0
        for (iface in interfaces) {
            try {
                val networkInterface = iface.networkInterface ?: NetworkInterface.getByInetAddress(iface.address)
                if (networkInterface != null) {
                    socket.joinGroup(InetSocketAddress(group, port), networkInterface)
                    joined++
                    log("discovery: joined $MDNS_GROUP on ${iface.name}/${iface.address.hostAddress}")
                }
            } catch (error: Exception) {
                log("discovery: could not join multicast on ${iface.name}: ${error.message ?: error.javaClass.simpleName}")
            }
        }
        if (joined == 0) {
            log("discovery: multicast path unavailable, no interface joined")
            socket.close()
            return
        }
        receiveUntil(socket, waitMs, "multicast", collect) {
            for (iface in interfaces) {
                try {
                    iface.networkInterface?.let { socket.networkInterface = it }
                    sendQuery(socket, query, port)
                    log("discovery: multicast query sent on ${iface.name}/${iface.address.hostAddress}")
                } catch (error: Exception) {
                    log("discovery: multicast send on ${iface.name} failed: ${error.message ?: error.javaClass.simpleName}")
                }
            }
        }
    }

    private suspend fun receiveUntil(
        socket: MulticastSocket,
        waitMs: Long,
        path: String,
        collect: (ByteArray, String, String) -> Unit,
        send: () -> Unit,
    ) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMs)
        try {
            coroutineScope {
                val repeat = launch {
                    delay(300L)
                    if (!socket.isClosed) runCatching(send)
                        .onFailure { log("discovery: $path repeat query failed: ${it.message ?: it.javaClass.simpleName}") }
                }
                try {
                    runCatching(send).onFailure {
                        log("discovery: $path query failed: ${it.message ?: it.javaClass.simpleName}")
                    }
                    val buffer = ByteArray(9_000)
                    while (System.nanoTime() < deadline) {
                        val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()).coerceAtLeast(1L)
                        socket.soTimeout = minOf(200L, remainingMs).toInt()
                        val packet = DatagramPacket(buffer, buffer.size)
                        try {
                            socket.receive(packet)
                        } catch (_: SocketTimeoutException) {
                            continue
                        } catch (error: SocketException) {
                            if (!socket.isClosed) {
                                log("discovery: $path receive failed: ${error.message ?: error.javaClass.simpleName}")
                            }
                            break
                        }
                        collect(packet.data.copyOf(packet.length), packet.address.hostAddress, path)
                    }
                } finally {
                    repeat.cancel()
                }
            }
        } catch (error: CancellationException) {
            throw error
        } finally {
            socket.close()
        }
    }

    private fun sendQuery(socket: MulticastSocket, query: ByteArray, port: Int) {
        val group = InetAddress.getByName(MDNS_GROUP)
        socket.send(DatagramPacket(query, query.size, group, port))
    }

    companion object {
        const val MDNS_GROUP = "224.0.0.251"
        const val MDNS_PORT = 5353
        const val SERVICE = "${OfficialConnectProtocol.SERVICE_TYPE}.local"

        private const val TYPE_A = 1
        private const val TYPE_PTR = 12
        private const val TYPE_TXT = 16
        private const val TYPE_SRV = 33
        private const val UNICAST_RESPONSE = 0x8000

        fun encodeQuery(name: String = SERVICE, unicast: Boolean = true): ByteArray {
            val out = ByteArrayOutputStream()
            out.write(ByteArray(4)) // id + flags
            out.write(0); out.write(1) // one question
            out.write(ByteArray(6)) // no answers/authorities/additionals
            writeName(out, name)
            writeU16(out, TYPE_PTR)
            writeU16(out, (if (unicast) UNICAST_RESPONSE else 0) or 1)
            return out.toByteArray()
        }

        fun parseResponse(
            packet: ByteArray,
            from: String,
            log: (String) -> Unit = {},
        ): List<OfficialConnectFound> {
            return try {
                if (packet.size < 12 || (readU16(packet, 2) and 0x8000) == 0) return emptyList()
                val questionCount = readU16(packet, 4)
                val recordCount = readU16(packet, 6) + readU16(packet, 8) + readU16(packet, 10)
                var at = 12
                repeat(questionCount) {
                    at = readName(packet, at).second + 4
                    require(at <= packet.size) { "truncated question" }
                }
                data class Record(val name: String, val type: Int, val dataAt: Int, val data: ByteArray)
                val records = mutableListOf<Record>()
                repeat(recordCount) {
                    if (at >= packet.size) return@repeat
                    val (name, next) = readName(packet, at)
                    require(next + 10 <= packet.size) { "truncated record header" }
                    val type = readU16(packet, next)
                    val length = readU16(packet, next + 8)
                    val dataAt = next + 10
                    require(dataAt + length <= packet.size) { "truncated record data" }
                    records += Record(name, type, dataAt, packet.copyOfRange(dataAt, dataAt + length))
                    at = dataAt + length
                }

                val service = SERVICE.lowercase()
                val instances = LinkedHashMap<String, String>()
                fun addInstance(name: String) {
                    if (name.isNotBlank()) instances.putIfAbsent(name.lowercase(), name)
                }
                for (record in records) {
                    if (record.type == TYPE_PTR && record.name.lowercase() == service) {
                        addInstance(readName(packet, record.dataAt).first)
                    }
                }
                // PTR and SRV are not guaranteed to share a datagram; an SRV
                // owner under the service names the same instance.
                for (record in records) {
                    if (record.type == TYPE_SRV && record.name.lowercase().endsWith(".$service")) {
                        addInstance(record.name)
                    }
                }

                instances.values.mapNotNull { instance ->
                    val key = instance.lowercase()
                    val srv = records.firstOrNull { it.type == TYPE_SRV && it.name.lowercase() == key }
                        ?: return@mapNotNull null
                    require(srv.data.size >= 6) { "short SRV record" }
                    val port = readU16(srv.data, 4)
                    val target = readName(packet, srv.dataAt + 6).first
                    val addresses = records
                        .filter { it.type == TYPE_A && it.name.lowercase() == target.lowercase() && it.data.size == 4 }
                        .map { it.data.joinToString(".") { byte -> (byte.toInt() and 0xff).toString() } }
                    val host = closestAddress(addresses, from) ?: from
                    val txt = records.firstOrNull { it.type == TYPE_TXT && it.name.lowercase() == key }
                    val attrs = txt?.let { parseTxt(it.data) }.orEmpty()
                    val suffix = ".$SERVICE"
                    val rawName = if (instance.lowercase().endsWith(suffix.lowercase())) {
                        instance.dropLast(suffix.length)
                    } else {
                        instance
                    }
                    OfficialConnectFound(
                        id = attrs["id"]?.takeIf { it.isNotBlank() },
                        name = unescapeDnsSd(rawName).takeIf { it.isNotBlank() },
                        host = host,
                        port = port,
                        via = OfficialConnectVia.MDNS,
                    )
                }
            } catch (error: Exception) {
                log("discovery: mDNS response from $from could not be parsed: ${error.message ?: error.javaClass.simpleName}")
                emptyList()
            }
        }

        fun closestAddress(addresses: List<String>, from: String): String? {
            val usable = addresses.map(String::trim).filter { address ->
                address.matches(Regex("""\d{1,3}(\.\d{1,3}){3}""")) &&
                    !address.startsWith("0.") && !address.startsWith("127.") &&
                    !address.startsWith("169.254.") && address != "255.255.255.255"
            }
            if (usable.isEmpty()) return null
            fun bits(address: String): Long = address.split('.').fold(0L) { value, octet ->
                (value shl 8) or (octet.toLong() and 0xff)
            }
            val source = bits(from)
            return usable.maxBy { address ->
                val diff = bits(address) xor source
                if (diff == 0L) 32 else java.lang.Long.numberOfLeadingZeros(diff) - 32
            }
        }

        fun gatewayCandidates(routeText: String, ownAddresses: List<String>): List<String> {
            val out = LinkedHashSet<String>()
            for (line in routeText.lineSequence()) {
                val columns = line.trim().split(Regex("""\s+""")).filter { it.isNotEmpty() }
                // Linux: default via 192.168.1.1 dev wlan0 ...
                if (columns.size >= 3 && columns[0] == "default" && columns[1] == "via") {
                    out += columns[2]
                }
            }
            for (address in ownAddresses) {
                val parts = address.split('.')
                if (parts.size == 4) out += "${parts[0]}.${parts[1]}.${parts[2]}.1"
            }
            out.removeAll(ownAddresses.toSet())
            return out.filter { ip ->
                ip.matches(Regex("""\d{1,3}(\.\d{1,3}){3}""")) &&
                    !ip.startsWith("0.") && !ip.startsWith("255.") && !ip.startsWith("127.")
            }
        }

        private fun parseTxt(data: ByteArray): Map<String, String> {
            val out = LinkedHashMap<String, String>()
            var at = 0
            while (at < data.size) {
                val length = data[at].toInt() and 0xff
                val end = minOf(data.size, at + 1 + length)
                val entry = data.copyOfRange(at + 1, end).decodeToString()
                val equals = entry.indexOf('=')
                if (equals > 0) out[entry.substring(0, equals).lowercase()] = entry.substring(equals + 1)
                at += 1 + length
            }
            return out
        }

        private fun readName(packet: ByteArray, offset: Int, depth: Int = 0): Pair<String, Int> {
            require(depth <= 10) { "compression pointer loop" }
            val labels = mutableListOf<String>()
            var at = offset
            var end = -1
            while (true) {
                require(at in packet.indices) { "name outside packet" }
                val length = packet[at].toInt() and 0xff
                when {
                    length == 0 -> {
                        at++
                        break
                    }
                    length and 0xc0 == 0xc0 -> {
                        require(at + 1 < packet.size) { "truncated compression pointer" }
                        val pointer = ((length and 0x3f) shl 8) or (packet[at + 1].toInt() and 0xff)
                        if (end < 0) end = at + 2
                        val rest = readName(packet, pointer, depth + 1).first
                        if (rest.isNotEmpty()) labels += rest
                        at = -1
                        break
                    }
                    length and 0xc0 != 0 -> throw IllegalArgumentException("reserved DNS label bits")
                    else -> {
                        require(at + 1 + length <= packet.size) { "truncated DNS label" }
                        labels += packet.copyOfRange(at + 1, at + 1 + length).decodeToString()
                        at += 1 + length
                    }
                }
            }
            return labels.joinToString(".") to if (end >= 0) end else at
        }

        private fun unescapeDnsSd(name: String): String {
            val out = StringBuilder()
            var i = 0
            while (i < name.length) {
                if (name[i] == '\\' && i + 1 < name.length) {
                    val digits = name.substring(i + 1, minOf(name.length, i + 4))
                    if (digits.length == 3 && digits.all(Char::isDigit)) {
                        out.append(digits.toInt().toChar())
                        i += 4
                    } else {
                        out.append(name[i + 1])
                        i += 2
                    }
                } else {
                    out.append(name[i])
                    i++
                }
            }
            return out.toString()
        }

        private fun writeName(out: ByteArrayOutputStream, name: String) {
            for (label in name.split('.').filter { it.isNotEmpty() }) {
                val bytes = label.encodeToByteArray()
                require(bytes.size <= 63) { "DNS label too long" }
                out.write(bytes.size)
                out.write(bytes)
            }
            out.write(0)
        }

        private fun writeU16(out: ByteArrayOutputStream, value: Int) {
            out.write((value ushr 8) and 0xff)
            out.write(value and 0xff)
        }

        private fun readU16(bytes: ByteArray, offset: Int): Int {
            require(offset + 1 < bytes.size) { "truncated u16" }
            return ((bytes[offset].toInt() and 0xff) shl 8) or (bytes[offset + 1].toInt() and 0xff)
        }
    }
}

internal fun officialConnectIpv4Interfaces(): List<OfficialConnectInterface> {
    val interfaces = runCatching { NetworkInterface.getNetworkInterfaces()?.toList().orEmpty() }
        .getOrDefault(emptyList())
    return interfaces
        .filter { runCatching { it.isUp && !it.isLoopback }.getOrDefault(false) }
        .flatMap { networkInterface ->
            networkInterface.inetAddresses.toList()
                .filterIsInstance<Inet4Address>()
                .filter { !it.isLoopbackAddress && !it.isLinkLocalAddress }
                .map { OfficialConnectInterface(networkInterface.name, it, networkInterface) }
        }
        .distinctBy { it.address.hostAddress }
}

internal fun officialConnectDefaultRouteText(): String {
    val os = System.getProperty("os.name").orEmpty().lowercase()
    if (!os.contains("linux")) return ""
    val process = ProcessBuilder("ip", "-4", "route", "show", "default")
        .redirectErrorStream(true)
        .start()
    val output = process.inputStream.bufferedReader().use { it.readText() }
    if (!process.waitFor(3, TimeUnit.SECONDS)) {
        process.destroyForcibly()
        return ""
    }
    return output
}
