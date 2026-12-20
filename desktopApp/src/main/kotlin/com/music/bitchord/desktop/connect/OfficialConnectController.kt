/*
 * BitChord Connect (official protocol) support for BitChordLinux.
 * Distributed under GPL-3.0; see the LICENSE file at the root of this repository.
 */

package com.music.bitchord.desktop.connect

import com.music.bitchord.desktop.DesktopTrackLog
import com.music.bitchord.desktop.desktopAppDataDir
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class OfficialConnectDeviceUi(
    val id: String,
    val name: String,
    val host: String,
    val port: Int,
    val via: OfficialConnectVia,
    val paired: Boolean,
    val connected: Boolean,
    val knownByPhone: Boolean? = null,
)

data class OfficialConnectPairingUi(
    val deviceId: String,
    val name: String,
    val code: String? = null,
    /** connecting, waiting, paired, declined, failed, cancelled */
    val status: String,
    val message: String? = null,
)

data class OfficialConnectSnapshot(
    val ownName: String = OfficialConnectStore.defaultDeviceName(),
    val scanning: Boolean = false,
    val devices: List<OfficialConnectDeviceUi> = emptyList(),
    val pairing: OfficialConnectPairingUi? = null,
    val status: String = "Not scanned yet. Scan only runs when you ask.",
    val diagnostics: List<String> = emptyList(),
    val connectedPeerId: String? = null,
    val connectedPeerName: String? = null,
    val remote: OfficialConnectRemoteSnapshot = OfficialConnectRemoteSnapshot(),
) {
    val connected: Boolean get() = connectedPeerId != null
    val speaker: OfficialConnectSpeaker get() = remote.speaker
}

/** Player bridge callbacks; implemented outside this package by the desktop UI layer. */
interface OfficialConnectPlayerListener {
    fun onOfficialSessionConnected(peer: Hello)
    fun onOfficialSessionDisconnected(peer: Hello?)
    fun onOfficialRemote(snapshot: OfficialConnectRemoteSnapshot)
    fun onOfficialControl(control: Control)
}

/**
 * Official Connect controller: scan on request, pair, resume, then run the
 * sealed session as a bidirectional remote (Block 3). No periodic scan yet;
 * that and the final toggle are Block 5, so a closed panel costs nothing.
 */
object OfficialConnectController {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val store by lazy {
        OfficialConnectStore(desktopAppDataDir().resolve("official-connect.json"))
    }
    private val discovery by lazy { OfficialConnectDiscovery(log = ::log) }

    private val _state = MutableStateFlow(initialSnapshot())
    val state: StateFlow<OfficialConnectSnapshot> = _state.asStateFlow()

    private val lock = Any()
    private var scanJob: Job? = null
    private var pairJob: Job? = null
    private var activePairTransport: OfficialConnectTransport? = null
    private var link: OfficialConnectLink? = null
    private var linkJob: Job? = null
    private var candidatesById: Map<String, OfficialConnectFound> = emptyMap()
    private val sessionLogic = OfficialConnectSessionLogic()
    @Volatile private var playerListener: OfficialConnectPlayerListener? = null

    fun setPlayerListener(listener: OfficialConnectPlayerListener?) {
        playerListener = listener
        val current = synchronized(lock) { link }
        if (listener != null && current != null) {
            listener.onOfficialSessionConnected(current.peer)
            listener.onOfficialRemote(sessionLogic.snapshot)
        }
    }

    /** Desktop UI -> phone. Suppressed unless the phone is the speaker. */
    fun sendControl(control: Control) {
        val current = synchronized(lock) { link } ?: return
        if (!sessionLogic.canSendControl()) {
            log("connect: control ${control.action} suppressed (phone is not speaker)")
            return
        }
        scope.launch {
            runCatching { current.send(control) }
                .onSuccess { log("connect: sent control ${control.action} to ${current.peer.name}") }
                .onFailure { log("connect: could not send control ${control.action}: ${it.message ?: it.javaClass.simpleName}") }
        }
    }

    /** Desktop playback -> phone, throttled and speaker-gated by [sessionLogic]. */
    fun publishLocal(state: State, queue: Queue?, force: Boolean = false) {
        val current = synchronized(lock) { link } ?: return
        val previousSpeaker = sessionLogic.snapshot.speaker
        val messages = synchronized(sessionLogic) {
            sessionLogic.publishLocal(state, queue, System.currentTimeMillis(), force)
        }
        val snapshot = sessionLogic.snapshot
        if (messages.isNotEmpty() || snapshot.speaker != previousSpeaker) {
            _state.update { it.copy(remote = snapshot) }
        }
        if (snapshot.speaker != previousSpeaker) {
            playerListener?.onOfficialRemote(snapshot)
        }
        if (messages.isEmpty()) return
        scope.launch {
            for (message in messages) {
                val sent = runCatching { current.send(message) }
                if (sent.isFailure) {
                    log("connect: could not publish ${message.javaClass.simpleName}: " +
                        (sent.exceptionOrNull()?.message ?: "send failed"))
                    break
                }
            }
        }
    }

    fun scan() {
        synchronized(lock) {
            if (scanJob?.isActive == true || pairJob?.isActive == true) return
            scanJob = scope.launch { scanNow() }
        }
    }

    fun pair(deviceId: String) {
        synchronized(lock) {
            if (pairJob?.isActive == true) return
            val candidate = candidatesById[deviceId] ?: _state.value.devices
                .firstOrNull { it.id == deviceId }
                ?.let { OfficialConnectFound(it.id, it.name, it.host, it.port, it.via) }
                ?: return
            pairJob = scope.launch { pairNow(candidate) }
        }
    }

    fun cancelPairing() {
        val transport = synchronized(lock) { activePairTransport }
        transport?.close("cancelled")
        pairJob?.cancel()
        _state.update {
            it.copy(
                pairing = it.pairing?.copy(status = "cancelled", message = "Pairing cancelled on this computer."),
                status = "Pairing cancelled.",
            )
        }
        log("connect: pairing cancelled from desktop")
    }

    fun disconnect() {
        val current = synchronized(lock) {
            val old = link
            link = null
            linkJob?.cancel()
            linkJob = null
            old
        }
        if (current != null) {
            // Best effort: tell the phone the desktop is no longer speaker
            // before the socket goes away. The close itself also clears it.
            scope.launch {
                runCatching { current.send(State(active = false, playing = false)) }
                current.close("disconnected")
            }
            synchronized(sessionLogic) { sessionLogic.onDisconnected() }
            playerListener?.onOfficialSessionDisconnected(current.peer)
        }
        _state.update { snapshot ->
            snapshot.copy(
                devices = snapshot.devices.map { it.copy(connected = false) },
                status = "Disconnected. Scan again to reconnect a paired phone.",
                connectedPeerId = null,
                connectedPeerName = null,
                remote = OfficialConnectRemoteSnapshot(),
            )
        }
        log("connect: disconnected by user")
    }

    fun forget(deviceId: String) {
        scope.launch {
            val connectedId = synchronized(lock) { link?.peer?.id }
            if (connectedId == deviceId) disconnect()
            runCatching { store.forget(deviceId) }
                .onFailure { log("connect: could not forget $deviceId: ${it.message ?: it.javaClass.simpleName}") }
            _state.update { snapshot ->
                snapshot.copy(
                    devices = snapshot.devices.map {
                        if (it.id == deviceId) it.copy(paired = false, connected = false) else it
                    },
                    status = "Forgot this phone on this computer. Pair again to reconnect.",
                )
            }
            log("connect: forgot paired phone id=$deviceId (local key removed)")
        }
    }

    private suspend fun scanNow() {
        _state.update { it.copy(scanning = true, status = "Scanning local network…") }
        log("connect: scan requested")
        try {
            val (stored, own) = store.ensureIdentity()
            _state.update { it.copy(ownName = own.name) }
            val mdns = discovery.browse()
            val candidates = LinkedHashMap<String, OfficialConnectFound>()
            fun add(candidate: OfficialConnectFound) {
                val key = candidate.id ?: "${candidate.host}:${candidate.port}"
                if (candidates.values.none { it.host == candidate.host && it.port == candidate.port }) {
                    candidates[key] = candidate
                }
            }
            mdns.forEach(::add)
            for (phone in stored.phones) {
                val host = phone.host ?: continue
                if (candidates.values.none { it.id == phone.id }) {
                    add(
                        OfficialConnectFound(
                            id = phone.id,
                            name = phone.name,
                            host = host,
                            port = phone.port ?: OfficialConnectProtocol.DEFAULT_PORT,
                            via = OfficialConnectVia.REMEMBERED,
                        ),
                    )
                }
            }
            for (host in discovery.gateways()) {
                add(
                    OfficialConnectFound(
                        id = null,
                        name = null,
                        host = host,
                        port = OfficialConnectProtocol.DEFAULT_PORT,
                        via = OfficialConnectVia.GATEWAY,
                    ),
                )
            }
            log("connect: probing ${candidates.size} candidate(s): " +
                candidates.values.joinToString(", ") { "${it.host}:${it.port}/${it.via}" })
            coroutineScope {
                candidates.values.map { candidate ->
                    async { consider(candidate, own) }
                }.awaitAll()
            }
            val devices = _state.value.devices
            _state.update {
                it.copy(
                    scanning = false,
                    status = when {
                        devices.any { device -> device.connected } ->
                            "Connected to ${devices.first { device -> device.connected }.name}."
                        devices.isNotEmpty() ->
                            "Found ${devices.size} phone(s). Pair with the one you want."
                        else ->
                            "No phone found. Check same Wi-Fi, Connect on in the official app, and the diagnostics below."
                    },
                )
            }
        } catch (error: CancellationException) {
            _state.update { it.copy(scanning = false, status = "Scan cancelled.") }
            throw error
        } catch (error: Exception) {
            log("connect: scan failed: ${error.message ?: error.javaClass.simpleName}")
            _state.update {
                it.copy(
                    scanning = false,
                    status = "Scan failed: ${error.message ?: error.javaClass.simpleName}",
                )
            }
        }
    }

    private suspend fun consider(candidate: OfficialConnectFound, own: OfficialConnectOwnIdentity) {
        val timeoutMs = if (candidate.via == OfficialConnectVia.MDNS) 3_000L else 1_500L
        try {
            val greeting = OfficialConnectHandshake.greet(
                OfficialConnectJdkTransportFactory, candidate, own, timeoutMs, ::log,
            )
            val found = candidate.copy(id = greeting.hello.id, name = greeting.hello.name)
            synchronized(lock) {
                candidatesById = candidatesById + (greeting.hello.id to found)
            }
            val pairedPhone = store.phone(greeting.hello.id)
            upsertDevice(found, greeting.hello, paired = pairedPhone != null, connected = false)

            if (synchronized(lock) { link?.peer?.id } == greeting.hello.id) {
                greeting.transport.close("duplicate")
                log("connect: ${greeting.hello.name} already connected; duplicate greeting closed")
                return
            }
            if (pairedPhone == null) {
                greeting.transport.close("later")
                log("connect: ${greeting.hello.name} is unpaired; listed for pairing")
                return
            }
            if (greeting.hello.known != true) {
                greeting.transport.close("unpaired")
                store.forget(greeting.hello.id)
                upsertDevice(found, greeting.hello, paired = false, connected = false)
                log("connect: ${greeting.hello.name} forgot this computer; local key removed, pair again")
                return
            }
            val resumed = OfficialConnectHandshake.resume(
                greeting, pairedPhone.keyBytes(), own, ::log,
            )
            attach(resumed, found)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            val message = error.message ?: error.javaClass.simpleName
            if (candidate.via == OfficialConnectVia.GATEWAY) {
                log("connect: gateway guess ${candidate.host}:${candidate.port} did not answer ($message)")
            } else {
                log("connect: could not reach ${candidate.host}:${candidate.port} via ${candidate.via}: $message")
            }
        }
    }

    private suspend fun pairNow(candidate: OfficialConnectFound) {
        val displayName = candidate.name ?: "Phone"
        _state.update {
            it.copy(
                pairing = OfficialConnectPairingUi(
                    deviceId = candidate.id ?: "${candidate.host}:${candidate.port}",
                    name = displayName,
                    status = "connecting",
                ),
                status = "Connecting to $displayName…",
            )
        }
        try {
            val (_, own) = store.ensureIdentity()
            val greeting = OfficialConnectHandshake.greet(
                OfficialConnectJdkTransportFactory, candidate, own, 3_000L, ::log,
            )
            synchronized(lock) { activePairTransport = greeting.transport }
            val found = candidate.copy(id = greeting.hello.id, name = greeting.hello.name)
            synchronized(lock) { candidatesById = candidatesById + (greeting.hello.id to found) }
            upsertDevice(found, greeting.hello, paired = store.phone(greeting.hello.id) != null, connected = false)
            _state.update {
                it.copy(
                    pairing = OfficialConnectPairingUi(
                        deviceId = greeting.hello.id,
                        name = greeting.hello.name,
                        status = "connecting",
                    ),
                )
            }

            val existing = store.phone(greeting.hello.id)
            val session = if (existing != null && greeting.hello.known == true) {
                OfficialConnectHandshake.resume(greeting, existing.keyBytes(), own, ::log)
            } else {
                OfficialConnectHandshake.pair(
                    greeting = greeting,
                    own = own,
                    onCode = { code ->
                        _state.update { snapshot ->
                            snapshot.copy(
                                pairing = OfficialConnectPairingUi(
                                    deviceId = greeting.hello.id,
                                    name = greeting.hello.name,
                                    code = code,
                                    status = "waiting",
                                    message = "Accept the same code on the phone within 90 seconds.",
                                ),
                                status = "Waiting for acceptance on ${greeting.hello.name}…",
                            )
                        }
                    },
                    onPaired = { key ->
                        store.savePaired(
                            OfficialConnectPairedPhone(
                                id = greeting.hello.id,
                                name = greeting.hello.name,
                                platform = greeting.hello.platform,
                                form = greeting.hello.form,
                                key = Base64.getEncoder().encodeToString(key),
                                pairedAt = System.currentTimeMillis(),
                                host = found.host,
                                port = found.port,
                            ),
                        )
                        log("connect: pairing key saved for ${greeting.hello.name} (file permissions 600)")
                    },
                    log = ::log,
                )
            }
            attach(session, found)
            _state.update { snapshot ->
                snapshot.copy(
                    pairing = snapshot.pairing?.copy(
                        status = "paired",
                        message = "Paired and connected.",
                    ),
                    status = "Connected to ${greeting.hello.name}.",
                )
            }
        } catch (error: CancellationException) {
            _state.update { snapshot ->
                snapshot.copy(
                    pairing = snapshot.pairing?.copy(status = "cancelled", message = "Pairing cancelled."),
                    status = "Pairing cancelled.",
                )
            }
        } catch (error: Exception) {
            val declined = error is OfficialConnectHandshakeException &&
                error.code == OfficialConnectHandshakeCode.DECLINED
            val message = error.message ?: error.javaClass.simpleName
            log("connect: pairing failed: $message")
            _state.update { snapshot ->
                snapshot.copy(
                    pairing = snapshot.pairing?.copy(
                        status = if (declined) "declined" else "failed",
                        message = message,
                    ),
                    status = if (declined) {
                        "Pairing declined on the phone."
                    } else {
                        "Pairing failed: $message"
                    },
                )
            }
        } finally {
            synchronized(lock) { activePairTransport = null }
        }
    }

    private fun attach(session: OfficialConnectLink, found: OfficialConnectFound) {
        val previous = synchronized(lock) {
            val old = link
            link = session
            linkJob?.cancel()
            old
        }
        previous?.close("replaced")
        runCatching { store.updateAddress(session.peer.id, session.peer.name, found.host, found.port) }
        val remote = synchronized(sessionLogic) { sessionLogic.onConnected(session.peer) }
        upsertDevice(found, session.peer, paired = true, connected = true)
        _state.update {
            it.copy(
                connectedPeerId = session.peer.id,
                connectedPeerName = session.peer.name,
                remote = remote,
            )
        }
        playerListener?.onOfficialSessionConnected(session.peer)
        val job = scope.launch {
            try {
                session.run { message -> onSessionMessage(session.peer, message) }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                log("connect: session with ${session.peer.name} ended: ${error.message ?: error.javaClass.simpleName}")
            } finally {
                val stillCurrent = synchronized(lock) {
                    if (link === session) {
                        link = null
                        linkJob = null
                        true
                    } else {
                        false
                    }
                }
                if (stillCurrent) {
                    synchronized(sessionLogic) { sessionLogic.onDisconnected() }
                    playerListener?.onOfficialSessionDisconnected(session.peer)
                    _state.update { snapshot ->
                        snapshot.copy(
                            devices = snapshot.devices.map {
                                if (it.id == session.peer.id) it.copy(connected = false) else it
                            },
                            status = "Disconnected from ${session.peer.name}. Scan to reconnect.",
                            connectedPeerId = null,
                            connectedPeerName = null,
                            remote = OfficialConnectRemoteSnapshot(),
                        )
                    }
                    log("connect: session with ${session.peer.name} closed (${session.closedReason ?: "closed"})")
                }
            }
        }
        synchronized(lock) {
            if (link === session) linkJob = job else job.cancel()
        }
    }

    private fun onSessionMessage(peer: Hello, message: OfficialConnectMessage) {
        when (message) {
            is State -> {
                val snapshot = synchronized(sessionLogic) {
                    sessionLogic.onRemoteState(message, System.currentTimeMillis())
                }
                _state.update { it.copy(remote = snapshot) }
                playerListener?.onOfficialRemote(snapshot)
                log(
                    "connect: ${peer.name}: state active=${message.active} playing=${message.playing} " +
                        "track=${message.track?.title ?: "-"} position=${message.positionMs}ms " +
                        "speaker=${snapshot.speaker}",
                )
            }
            is Queue -> {
                val snapshot = synchronized(sessionLogic) { sessionLogic.onRemoteQueue(message) }
                _state.update { it.copy(remote = snapshot) }
                playerListener?.onOfficialRemote(snapshot)
                log("connect: ${peer.name}: queue ${message.tracks.size} track(s), index=${message.index}")
            }
            is Control -> {
                val accepted = synchronized(sessionLogic) { sessionLogic.canApplyControl() }
                if (accepted) {
                    log("connect: ${peer.name}: control ${message.action}")
                    playerListener?.onOfficialControl(message)
                } else {
                    log("connect: ${peer.name}: control ${message.action} ignored (phone is speaker)")
                }
            }
            is Load -> log("connect: ${peer.name}: load/handoff ignored until Block 4")
            is Release -> log("connect: ${peer.name}: release ignored until Block 4")
            is DeviceInfo -> {
                val snapshot = synchronized(sessionLogic) { sessionLogic.onPeerRenamed(message.name) }
                _state.update {
                    it.copy(
                        connectedPeerName = message.name,
                        remote = snapshot,
                        devices = it.devices.map { device ->
                            if (device.id == peer.id) device.copy(name = message.name) else device
                        },
                    )
                }
                log("connect: ${peer.name}: device renamed to ${message.name}")
            }
            is OfficialConnectError ->
                log("connect: ${peer.name}: error ${message.code} ${message.message ?: ""}".trim())
            is Ping -> log("connect: ${peer.name}: ping")
            is Pong -> log("connect: ${peer.name}: pong")
            is Ready -> log("connect: ${peer.name}: ready")
            is Favorite -> log("connect: ${peer.name}: favorite ignored for now")
            is AddonsRequest, is Addons -> log("connect: ${peer.name}: addons ignored for now")
            is LyricsRequest, is LyricsAnswer -> log("connect: ${peer.name}: lyrics ignored for now")
            else -> log("connect: ${peer.name}: ${message.javaClass.simpleName}")
        }
    }

    private fun upsertDevice(
        found: OfficialConnectFound,
        hello: Hello,
        paired: Boolean,
        connected: Boolean,
    ) {
        val device = OfficialConnectDeviceUi(
            id = hello.id,
            name = hello.name,
            host = found.host,
            port = found.port,
            via = found.via,
            paired = paired,
            connected = connected,
            knownByPhone = hello.known,
        )
        _state.update { snapshot ->
            val others = snapshot.devices.filter { it.id != hello.id }
            snapshot.copy(devices = (others + device).sortedWith(
                compareByDescending<OfficialConnectDeviceUi> { it.connected }
                    .thenByDescending { it.paired }
                    .thenBy { it.name.lowercase() },
            ))
        }
    }

    private fun initialSnapshot(): OfficialConnectSnapshot {
        val stored = runCatching {
            OfficialConnectStore(desktopAppDataDir().resolve("official-connect.json")).peek()
        }.getOrNull()
        val devices = stored?.phones.orEmpty().mapNotNull { phone ->
            val host = phone.host ?: return@mapNotNull null
            OfficialConnectDeviceUi(
                id = phone.id,
                name = phone.name,
                host = host,
                port = phone.port ?: OfficialConnectProtocol.DEFAULT_PORT,
                via = OfficialConnectVia.REMEMBERED,
                paired = true,
                connected = false,
            )
        }
        return OfficialConnectSnapshot(
            ownName = stored?.deviceName?.takeIf { it.isNotBlank() }
                ?: OfficialConnectStore.defaultDeviceName(),
            devices = devices,
            status = if (devices.isEmpty()) {
                "Not scanned yet. Scan only runs when you ask."
            } else {
                "Paired phone remembered. Scan to reconnect."
            },
        )
    }

    private val clock = DateTimeFormatter.ofPattern("HH:mm:ss")

    private fun log(message: String) {
        val line = "${LocalTime.now().format(clock)}  $message"
        DesktopTrackLog.log(message)
        _state.update { snapshot ->
            snapshot.copy(diagnostics = (snapshot.diagnostics + line).takeLast(80))
        }
    }
}
