/*
 * BitChord Connect (official protocol) support for BitChordLinux.
 * Distributed under GPL-3.0; see the LICENSE file at the root of this repository.
 */

package com.music.bitchord.desktop.connect

import com.music.bitchord.desktop.DesktopOfficialConnectKeyVault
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
)

data class OfficialConnectPairedPhoneUi(
    val id: String,
    val name: String,
    val host: String? = null,
    val port: Int? = null,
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
    val enabled: Boolean = true,
    /** Take playback to this computer once per session; see store doc. */
    val playHereByDefault: Boolean = true,
    val ownName: String = OfficialConnectStore.defaultDeviceName(),
    val ownForm: String = "desktop",
    val scanning: Boolean = false,
    val devices: List<OfficialConnectDeviceUi> = emptyList(),
    val pairedPhones: List<OfficialConnectPairedPhoneUi> = emptyList(),
    val pairing: OfficialConnectPairingUi? = null,
    val status: String = "Looking for phones on this network…",
    val diagnostics: List<String> = emptyList(),
    val connectedPeerId: String? = null,
    val connectedPeerName: String? = null,
    /** Where pairing keys live, for diagnostics. Never contains a key. */
    val keyCustody: String = "",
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

    /** Phone handed playback over: play this queue here, phone is remote. */
    fun onOfficialLoad(load: Load)

    /** Phone explicitly took playback back: stop being the speaker. */
    fun onOfficialRelease(release: Release)
}

/**
 * Official Connect controller: controlled discovery, pairing, resume, and
 * the sealed bidirectional remote session.
 *
 * Idle behaviour is [OfficialConnectIdlePolicy]: toggle off or no paired
 * phone means zero network activity; with a paired phone and the page
 * closed, one scan at start/menu-open then a backoff retry (15s up to
 * 5m) until found, with no sockets or polling in between. The open page
 * refreshes every 15s and owns discovery while visible.
 */
object OfficialConnectController {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val store by lazy {
        OfficialConnectStore(
            desktopAppDataDir().resolve("official-connect.json"),
            vault = DesktopOfficialConnectKeyVault,
        )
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
    private var backgroundRetryJob: Job? = null
    private var reconnectAttempt: Int = 0
    private var lastAutomaticScanAtMs: Long = Long.MIN_VALUE / 2
    private var lastLoggedRemoteState: State? = null
    private var lastLoggedRemoteSpeaker: OfficialConnectSpeaker? = null
    private var lastLoggedRemoteAtMs: Long = 0L
    private var lastNotifiedRemoteState: State? = null
    private var lastNotifiedRemoteSpeaker: OfficialConnectSpeaker? = null
    private var lastNotifiedRemoteAtMs: Long = 0L
    private var lastLoggedQueueSignature: Int? = null
    private var candidatesById: Map<String, OfficialConnectFound> = emptyMap()
    @Volatile private var pageVisible = false
    @Volatile private var manualDisconnectSuppressed = false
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

    /**
     * The clean Connect page owns discovery. Opening it scans once; the UI
     * asks for a controlled refresh while it stays open. Closing it cancels
     * an unfinished scan and stops all polling.
     */
    fun setPageVisible(visible: Boolean) {
        val wasVisible = pageVisible
        pageVisible = visible
        if (visible && !wasVisible) {
            manualDisconnectSuppressed = false
            reconnectAttempt = 0
            cancelBackgroundRetry()
            if (_state.value.enabled && !_state.value.connected) scan()
        } else if (!visible) {
            synchronized(lock) {
                scanJob?.cancel()
                scanJob = null
            }
            _state.update { it.copy(scanning = false) }
            // Page closed: back to the quiet backoff retry, if a paired
            // phone is still missing. No-op when connected/off/manual.
            scheduleBackgroundRetry()
        }
    }

    /** Periodic refresh requested by the visible page; never runs elsewhere. */
    fun refreshWhilePageOpen() {
        if (!pageVisible || !_state.value.enabled || _state.value.connected) return
        scan(autoConnect = !manualDisconnectSuppressed, explicit = false)
    }

    fun setEnabled(enabled: Boolean) {
        if (_state.value.enabled == enabled) {
            scope.launch { runCatching { store.updatePreferences(enabled = enabled) } }
            return
        }
        _state.update {
            it.copy(
                enabled = enabled,
                scanning = if (enabled) it.scanning else false,
                devices = if (enabled) it.devices else emptyList(),
                pairing = if (enabled) it.pairing else null,
                status = if (enabled) {
                    "Looking for phones on this network…"
                } else {
                    "Connect is off. Phones cannot find or control this computer."
                },
            )
        }
        scope.launch {
            runCatching { store.updatePreferences(enabled = enabled) }
                .onFailure { log("connect: could not save toggle: ${it.message ?: it.javaClass.simpleName}") }
        }
        if (!enabled) {
            manualDisconnectSuppressed = false
            cancelBackgroundRetry()
            reconnectAttempt = 0
            val transport = synchronized(lock) {
                scanJob?.cancel()
                scanJob = null
                pairJob?.cancel()
                pairJob = null
                activePairTransport.also { activePairTransport = null }
            }
            transport?.close("disabled")
            disconnectInternal("Connect is off. Phones cannot find or control this computer.")
            log("connect: disabled by user; discovery and session stopped")
        } else {
            log("connect: enabled by user")
            if (pageVisible && !_state.value.connected) scan() else ensureConnected()
        }
    }

    fun setPlayHereByDefault(playHereByDefault: Boolean) {
        if (_state.value.playHereByDefault == playHereByDefault) return
        _state.update { it.copy(playHereByDefault = playHereByDefault) }
        scope.launch {
            runCatching { store.updatePreferences(playHereByDefault = playHereByDefault) }
                .onFailure { log("connect: could not save play-here default: ${it.message ?: it.javaClass.simpleName}") }
        }
        log("connect: play on this computer by default ${if (playHereByDefault) "on" else "off"}")
    }

    fun setOwnName(name: String) {
        val clean = name.trim().take(64)
        if (clean.isBlank() || clean == _state.value.ownName) return
        _state.update { it.copy(ownName = clean) }
        scope.launch {
            runCatching { store.updatePreferences(deviceName = clean) }
                .onFailure { log("connect: could not save computer name: ${it.message ?: it.javaClass.simpleName}") }
        }
        synchronized(lock) { link }?.let { current ->
            scope.launch { runCatching { current.send(DeviceInfo(clean)) } }
        }
    }

    fun setOwnForm(form: String) {
        val clean = OfficialConnectStore.normalizeForm(form)
        if (clean == _state.value.ownForm) return
        _state.update { it.copy(ownForm = clean) }
        scope.launch {
            runCatching { store.updatePreferences(deviceForm = clean) }
                .onFailure { log("connect: could not save computer form: ${it.message ?: it.javaClass.simpleName}") }
        }
    }

    fun dismissPairingMessage() {
        _state.update { snapshot ->
            if (snapshot.pairing?.status in setOf("declined", "failed", "cancelled")) {
                snapshot.copy(pairing = null)
            } else {
                snapshot
            }
        }
    }

    /** Desktop UI -> phone. Suppressed unless the phone is the speaker. */
    fun sendControl(control: Control) {
        if (!_state.value.enabled) return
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
        if (!_state.value.enabled) return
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

    /**
     * Make sure a paired phone session exists, so this computer shows up
     * as a selectable output on the phone without first opening the
     * Connect page. Called at app start and when the output menu opens.
     * Automatic scans are coalesced (see [OfficialConnectIdlePolicy]);
     * if the phone is not found, the backoff background retry takes over
     * instead of the official desktop's 12s rescan.
     */
    fun ensureConnected() {
        val now = System.currentTimeMillis()
        val allowed = OfficialConnectIdlePolicy.shouldStartAutomaticScan(
            enabled = _state.value.enabled,
            pairedPhoneCount = _state.value.pairedPhones.size,
            connected = _state.value.connected,
            manualDisconnectSuppressed = manualDisconnectSuppressed,
            nowMs = now,
            lastAutomaticScanAtMs = lastAutomaticScanAtMs,
        )
        if (!allowed) return
        scan(autoConnect = true, explicit = false)
    }

    /**
     * Hand playback to the phone (desktop output menu: play on phone).
     * The phone becomes speaker; this computer mirrors and controls it.
     */
    fun sendLoad(load: Load): Boolean {
        if (!_state.value.enabled) return false
        val current = synchronized(lock) { link } ?: return false
        val clean = sanitizeOfficialLoad(load) ?: run {
            log("connect: load to ${current.peer.name} refused; current track is not portable")
            return false
        }
        val snapshot = synchronized(sessionLogic) { sessionLogic.onLoadSent() }
        _state.update { it.copy(remote = snapshot) }
        playerListener?.onOfficialRemote(snapshot)
        scope.launch {
            runCatching { current.send(clean) }
                .onSuccess {
                    log("connect: load/handoff sent to ${current.peer.name}; phone is the speaker")
                }
                .onFailure {
                    log("connect: could not send load: ${it.message ?: it.javaClass.simpleName}")
                }
        }
        return true
    }

    /**
     * Take playback back from the phone (desktop output menu: play here).
     * Mirrors PcSpeaker.stop on the phone: Release first, then the
     * receiver resumes at the handed-over place.
     */
    fun sendRelease(): Boolean {
        if (!_state.value.enabled) return false
        val current = synchronized(lock) { link } ?: return false
        val snapshot = synchronized(sessionLogic) { sessionLogic.onReleaseSent() }
        _state.update { it.copy(remote = snapshot) }
        playerListener?.onOfficialRemote(snapshot)
        scope.launch {
            runCatching { current.send(Release(stop = true)) }
                .onSuccess {
                    log("connect: release sent to ${current.peer.name}; this computer is the speaker")
                }
                .onFailure {
                    log("connect: could not send release: ${it.message ?: it.javaClass.simpleName}")
                }
        }
        return true
    }

    fun scan() {
        manualDisconnectSuppressed = false
        scan(autoConnect = true, explicit = true)
    }

    private fun scan(autoConnect: Boolean, explicit: Boolean) {
        if (!_state.value.enabled) return
        synchronized(lock) {
            if (scanJob?.isActive == true || pairJob?.isActive == true) return
            if (!explicit) lastAutomaticScanAtMs = System.currentTimeMillis()
            scanJob = scope.launch {
                try {
                    scanNow(autoConnect)
                } finally {
                    // Missed the paired phone with the page closed: the
                    // backoff retry is the only thing that runs next.
                    // No-op when connected, page open, off, or manual.
                    scheduleBackgroundRetry()
                }
            }
        }
        if (explicit) log("connect: scan requested")
    }

    fun pair(deviceId: String) {
        if (!_state.value.enabled) return
        manualDisconnectSuppressed = false
        synchronized(lock) {
            if (pairJob?.isActive == true) return
            val candidate = candidatesById[deviceId] ?: _state.value.devices
                .firstOrNull { it.id == deviceId }
                ?.let { OfficialConnectFound(it.id, it.name, it.host, it.port, it.via) }
                ?: _state.value.pairedPhones
                    .firstOrNull { it.id == deviceId && it.host != null }
                    ?.let {
                        OfficialConnectFound(
                            it.id,
                            it.name,
                            it.host!!,
                            it.port ?: OfficialConnectProtocol.DEFAULT_PORT,
                            OfficialConnectVia.REMEMBERED,
                        )
                    }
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
        manualDisconnectSuppressed = true
        cancelBackgroundRetry()
        reconnectAttempt = 0
        disconnectInternal("Disconnected. Reconnect when you want.")
        log("connect: disconnected by user")
    }

    private fun disconnectInternal(status: String) {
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
                status = status,
                connectedPeerId = null,
                connectedPeerName = null,
                remote = OfficialConnectRemoteSnapshot(),
            )
        }
    }

    fun forget(deviceId: String) {
        scope.launch {
            val connectedId = synchronized(lock) { link?.peer?.id }
            if (connectedId == deviceId) {
                disconnect()
                // Forgetting the connected phone is not a manual
                // disconnect from every other paired phone.
                manualDisconnectSuppressed = false
            }
            runCatching { store.forget(deviceId) }
                .onFailure { log("connect: could not forget $deviceId: ${it.message ?: it.javaClass.simpleName}") }
            _state.update { snapshot ->
                snapshot.copy(
                    devices = snapshot.devices.map {
                        if (it.id == deviceId) it.copy(paired = false, connected = false) else it
                    },
                    pairedPhones = snapshot.pairedPhones.filter { it.id != deviceId },
                    keyCustody = store.custodyDescription(),
                    status = "Forgot this phone on this computer. Pair again to reconnect.",
                )
            }
            if (_state.value.pairedPhones.isEmpty()) {
                cancelBackgroundRetry()
            } else if (!_state.value.connected) {
                scheduleBackgroundRetry()
            }
            log("connect: forgot paired phone id=$deviceId (local key removed)")
        }
    }

    private suspend fun scanNow(autoConnect: Boolean) {
        if (!_state.value.enabled) return
        _state.update { it.copy(scanning = true, status = "Looking for phones on this network…") }
        try {
            val (stored, own) = store.ensureIdentity()
            if (!stored.enabled) {
                _state.update {
                    it.copy(
                        enabled = false,
                        scanning = false,
                        status = "Connect is off. Phones cannot find or control this computer.",
                    )
                }
                return
            }
            _state.update {
                it.copy(
                    ownName = own.name,
                    ownForm = own.form,
                    playHereByDefault = stored.playHereByDefault,
                    pairedPhones = pairedPhoneUis(stored),
                    keyCustody = store.custodyDescription(stored),
                )
            }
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
            val seenIds = coroutineScope {
                candidates.values.map { candidate ->
                    async { consider(candidate, own, autoConnect) }
                }.awaitAll().filterNotNull().toSet()
            }
            _state.update { snapshot ->
                val devices = snapshot.devices.filter { device ->
                    device.connected || device.id in seenIds
                }
                snapshot.copy(
                    scanning = false,
                    devices = devices,
                    status = when {
                        devices.any { device -> device.connected } ->
                            "Connected to ${devices.first { device -> device.connected }.name}."
                        devices.isNotEmpty() ->
                            "Found ${devices.size} phone(s) on this network."
                        else ->
                            "No phones found. Open BitChord on your phone on this network."
                    },
                )
            }
        } catch (error: CancellationException) {
            _state.update {
                it.copy(
                    scanning = false,
                    status = when {
                        !it.enabled -> "Connect is off. Phones cannot find or control this computer."
                        pageVisible -> "Scan cancelled."
                        else -> it.status
                    },
                )
            }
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

    private suspend fun consider(
        candidate: OfficialConnectFound,
        own: OfficialConnectOwnIdentity,
        autoConnect: Boolean,
    ): String? {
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
                return greeting.hello.id
            }
            if (pairedPhone == null) {
                greeting.transport.close("later")
                log("connect: ${greeting.hello.name} is unpaired; listed for pairing")
                return greeting.hello.id
            }
            if (greeting.hello.known != true) {
                // Hello is unauthenticated and the phone id is public in
                // mDNS: never delete a pairing on its word alone, or any
                // LAN device could spoof the id and wipe the local key.
                // Keep the pairing; the user can re-pair (Connect button)
                // or Forget explicitly.
                greeting.transport.close("unpaired")
                _state.update {
                    it.copy(
                        status = "${greeting.hello.name} does not recognise this computer. " +
                            "Use Connect to pair again, or Forget to remove it.",
                    )
                }
                log("connect: ${greeting.hello.name} says it does not know this computer; pairing kept")
                return greeting.hello.id
            }
            if (!autoConnect) {
                greeting.transport.close("manual-disconnect")
                log("connect: ${greeting.hello.name} is available; auto-reconnect suppressed after manual disconnect")
                return greeting.hello.id
            }
            if (pairedPhone.key.isBlank()) {
                // Key is in the secret store but it did not provide it
                // (locked wallet). Keep the pairing; do not forget or
                // re-pair over it. Unlocking and reopening Connect/menu
                // retries.
                greeting.transport.close("key-unavailable")
                log(
                    "connect: ${greeting.hello.name} is paired but its key is unavailable " +
                        "in KWallet/Secret Service; unlock it and try again",
                )
                _state.update {
                    it.copy(
                        status = "Paired phone found, but its key is locked in " +
                            "KWallet/Secret Service. Unlock it, then reopen Connect.",
                    )
                }
                return greeting.hello.id
            }
            val resumed = OfficialConnectHandshake.resume(
                greeting, pairedPhone.keyBytes(), own, ::log,
            )
            attach(resumed, found)
            return greeting.hello.id
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            val message = error.message ?: error.javaClass.simpleName
            if (candidate.via == OfficialConnectVia.GATEWAY) {
                log("connect: gateway guess ${candidate.host}:${candidate.port} did not answer ($message)")
            } else {
                log("connect: could not reach ${candidate.host}:${candidate.port} via ${candidate.via}: $message")
            }
            return null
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
            if (existing != null && existing.key.isBlank() && greeting.hello.known == true) {
                throw IllegalStateException(
                    "Paired phone found, but its key is locked in KWallet/Secret Service. " +
                        "Unlock it, then try again.",
                )
            }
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
                        log("connect: pairing key saved for ${greeting.hello.name}; ${store.custodyDescription()}")
                    },
                    log = ::log,
                )
            }
            attach(session, found)
            _state.update { snapshot ->
                snapshot.copy(
                    pairing = null,
                    status = "Connected to ${greeting.hello.name}.",
                )
            }
        } catch (error: CancellationException) {
            _state.update { snapshot ->
                if (!snapshot.enabled) {
                    snapshot.copy(
                        pairing = null,
                        status = "Connect is off. Phones cannot find or control this computer.",
                    )
                } else {
                    snapshot.copy(
                        pairing = snapshot.pairing?.copy(
                            status = "cancelled",
                            message = "Pairing cancelled.",
                        ),
                        status = "Pairing cancelled.",
                    )
                }
            }
        } catch (error: Exception) {
            if (!_state.value.enabled) {
                _state.update {
                    it.copy(
                        pairing = null,
                        status = "Connect is off. Phones cannot find or control this computer.",
                    )
                }
                return
            }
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
        cancelBackgroundRetry()
        reconnectAttempt = 0
        lastLoggedRemoteState = null
        lastLoggedRemoteSpeaker = null
        lastNotifiedRemoteState = null
        lastNotifiedRemoteSpeaker = null
        lastLoggedQueueSignature = null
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
                pairedPhones = pairedPhoneUis(store.peek()),
                keyCustody = store.custodyDescription(),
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
                    val wasDesktopSpeaker =
                        sessionLogic.snapshot.speaker == OfficialConnectSpeaker.DESKTOP
                    synchronized(sessionLogic) { sessionLogic.onDisconnected() }
                    if (wasDesktopSpeaker) {
                        log(
                            "connect: session ended while this computer is speaker; " +
                                "local playback keeps playing",
                        )
                    }
                    playerListener?.onOfficialSessionDisconnected(session.peer)
                    _state.update { snapshot ->
                        snapshot.copy(
                            devices = snapshot.devices.map {
                                if (it.id == session.peer.id) it.copy(connected = false) else it
                            },
                            status = "Disconnected from ${session.peer.name}. It will reconnect when found.",
                            connectedPeerId = null,
                            connectedPeerName = null,
                            remote = OfficialConnectRemoteSnapshot(),
                        )
                    }
                    log("connect: session with ${session.peer.name} closed (${session.closedReason ?: "closed"})")
                    reconnectAttempt = 0
                    scheduleBackgroundRetry()
                }
            }
        }
        synchronized(lock) {
            if (link === session) linkJob = job else job.cancel()
        }
    }

    private fun cancelBackgroundRetry() {
        backgroundRetryJob?.cancel()
        backgroundRetryJob = null
    }

    /**
     * The only background activity Connect ever does: after a missed
     * scan or a dropped session, retry finding the paired phone with
     * backoff (15s, 30s, 1m, 2m, 4m, then every 5m). Between retries
     * there are no sockets and no polling. Never scheduled when the
     * toggle is off, no phone is paired, the page is open (it refreshes
     * itself), a session exists, or the user disconnected manually.
     */
    private fun scheduleBackgroundRetry() {
        val allowed = OfficialConnectIdlePolicy.shouldScheduleBackgroundRetry(
            enabled = _state.value.enabled,
            pairedPhoneCount = _state.value.pairedPhones.size,
            connected = _state.value.connected,
            manualDisconnectSuppressed = manualDisconnectSuppressed,
            pageVisible = pageVisible,
        )
        if (!allowed) return
        if (backgroundRetryJob?.isActive == true) return
        val delayMs = OfficialConnectIdlePolicy.reconnectDelayMs(reconnectAttempt)
        reconnectAttempt++
        log("connect: paired phone not found; next quiet retry in ${delayMs / 1_000}s")
        backgroundRetryJob = scope.launch {
            kotlinx.coroutines.delay(delayMs)
            backgroundRetryJob = null
            if (_state.value.enabled && !_state.value.connected &&
                !manualDisconnectSuppressed && !pageVisible &&
                _state.value.pairedPhones.isNotEmpty()
            ) {
                log("connect: quiet retry looking for paired phone")
                scan(autoConnect = true, explicit = false)
            }
        }
    }

    private fun onSessionMessage(peer: Hello, message: OfficialConnectMessage) {
        when (message) {
            is State -> {
                // The phone publishes state ~4x/s even as remote. Session
                // logic always sees it, but log lines, snapshot updates
                // and bridge notifications follow the idle policy:
                // meaningful changes at once, position-only at 1/s for
                // the bridge and one summary line a minute in the log.
                val now = System.currentTimeMillis()
                val snapshot = synchronized(sessionLogic) {
                    sessionLogic.onRemoteState(message, now)
                }
                val normalized = snapshot.state ?: message
                if (OfficialConnectIdlePolicy.shouldLogRemoteState(
                        lastLoggedRemoteState,
                        lastLoggedRemoteSpeaker,
                        normalized,
                        snapshot.speaker,
                        now,
                        lastLoggedRemoteAtMs,
                    )
                ) {
                    lastLoggedRemoteState = normalized
                    lastLoggedRemoteSpeaker = snapshot.speaker
                    lastLoggedRemoteAtMs = now
                    log(
                        "connect: ${peer.name}: state active=${normalized.active} " +
                            "playing=${normalized.playing} " +
                            "track=${normalized.track?.title ?: "-"} " +
                            "position=${normalized.positionMs}ms speaker=${snapshot.speaker}",
                    )
                }
                if (OfficialConnectIdlePolicy.shouldNotifyRemoteState(
                        lastNotifiedRemoteState,
                        lastNotifiedRemoteSpeaker,
                        normalized,
                        snapshot.speaker,
                        now,
                        lastNotifiedRemoteAtMs,
                    )
                ) {
                    lastNotifiedRemoteState = normalized
                    lastNotifiedRemoteSpeaker = snapshot.speaker
                    lastNotifiedRemoteAtMs = now
                    _state.update { it.copy(remote = snapshot) }
                    playerListener?.onOfficialRemote(snapshot)
                }
            }
            is Queue -> {
                val snapshot = synchronized(sessionLogic) { sessionLogic.onRemoteQueue(message) }
                val signature = message.tracks.fold(message.index) { acc, track ->
                    acc * 31 + track.id.hashCode()
                }
                if (signature != lastLoggedQueueSignature) {
                    lastLoggedQueueSignature = signature
                    _state.update { it.copy(remote = snapshot) }
                    playerListener?.onOfficialRemote(snapshot)
                    log("connect: ${peer.name}: queue ${message.tracks.size} track(s), index=${message.index}")
                }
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
            is Load -> {
                val clean = sanitizeOfficialLoad(message)
                if (clean == null) {
                    // Official semantics: answer unplayable, keep the
                    // session; the phone stops being remote and resumes.
                    log("connect: ${peer.name}: load refused, current track not portable; answering unplayable")
                    val current = synchronized(lock) { link }
                    if (current != null) {
                        scope.launch {
                            runCatching {
                                current.send(
                                    OfficialConnectError(
                                        code = "unplayable",
                                        message = "This track cannot play on this computer.",
                                    ),
                                )
                            }
                        }
                    }
                } else {
                    val snapshot = synchronized(sessionLogic) { sessionLogic.onLoad(clean) }
                    _state.update { it.copy(remote = snapshot) }
                    log(
                        "connect: ${peer.name}: load/handoff ${message.tracks.size} track(s), " +
                            "index=${message.index}, position=${message.positionMs}ms, " +
                            "playing=${message.playing}; this computer is the speaker, phone is remote",
                    )
                    playerListener?.onOfficialLoad(clean)
                    playerListener?.onOfficialRemote(snapshot)
                }
            }
            is Release -> {
                val snapshot = synchronized(sessionLogic) { sessionLogic.onRelease() }
                _state.update { it.copy(remote = snapshot) }
                log(
                    "connect: ${peer.name}: release (stop=${message.stop}); " +
                        "phone took playback back, this computer stops being speaker",
                )
                playerListener?.onOfficialRelease(message)
                playerListener?.onOfficialRemote(snapshot)
            }
            is DeviceInfo -> {
                val snapshot = synchronized(sessionLogic) { sessionLogic.onPeerRenamed(message.name) }
                _state.update {
                    it.copy(
                        connectedPeerName = message.name,
                        remote = snapshot,
                        devices = it.devices.map { device ->
                            if (device.id == peer.id) device.copy(name = message.name) else device
                        },
                        pairedPhones = it.pairedPhones.map { phone ->
                            if (phone.id == peer.id) phone.copy(name = message.name) else phone
                        },
                    )
                }
                log("connect: ${peer.name}: device renamed to ${message.name}")
            }
            is OfficialConnectError ->
                log("connect: ${peer.name}: error ${message.code} ${message.message ?: ""}".trim())
            // Keepalive frames are not news; logging them is pure spam.
            is Ping, is Pong -> Unit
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

    private fun pairedPhoneUis(stored: OfficialConnectStored?): List<OfficialConnectPairedPhoneUi> =
        stored?.phones.orEmpty()
            .map { phone ->
                OfficialConnectPairedPhoneUi(
                    id = phone.id,
                    name = phone.name,
                    host = phone.host,
                    port = phone.port,
                )
            }
            .sortedBy { it.name.lowercase() }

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
        val enabled = stored?.enabled ?: true
        return OfficialConnectSnapshot(
            enabled = enabled,
            playHereByDefault = stored?.playHereByDefault ?: true,
            ownName = stored?.deviceName?.trim()?.takeIf { it.isNotBlank() }
                ?: OfficialConnectStore.defaultDeviceName(),
            ownForm = OfficialConnectStore.normalizeForm(stored?.deviceForm),
            devices = if (enabled) devices else emptyList(),
            pairedPhones = pairedPhoneUis(stored),
            keyCustody = OfficialConnectStore(
                desktopAppDataDir().resolve("official-connect.json"),
            ).custodyDescription(stored),
            status = if (enabled) {
                "Looking for phones on this network…"
            } else {
                "Connect is off. Phones cannot find or control this computer."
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
