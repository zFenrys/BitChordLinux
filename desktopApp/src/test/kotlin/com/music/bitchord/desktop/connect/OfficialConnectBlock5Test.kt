/*
 * BitChord Connect (official protocol) support for BitChordLinux.
 * Distributed under GPL-3.0; see the LICENSE file at the root of this repository.
 */

package com.music.bitchord.desktop.connect

import java.nio.file.Files
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OfficialConnectBlock5Test {

    private fun track(id: String, title: String = "Track $id") =
        OfficialConnectTrack(id = id, title = title, artist = "Artist")

    private fun state(
        active: Boolean = false,
        playing: Boolean = false,
        positionMs: Long = 10_000L,
        volume: Float = 0.8f,
        trackId: String = "aaaaaaaaaaa",
        title: String = "Track $trackId",
    ) = State(
        active = active,
        playing = playing,
        track = track(trackId, title),
        positionMs = positionMs,
        durationMs = 200_000L,
        volume = volume,
    )

    @Test
    fun reconnectBackoffCapsAtFiveMinutes() {
        val delays = (0..8).map { OfficialConnectIdlePolicy.reconnectDelayMs(it) }
        assertEquals(
            listOf(15_000L, 30_000L, 60_000L, 120_000L, 240_000L, 300_000L, 300_000L, 300_000L, 300_000L),
            delays,
        )
        assertEquals(15_000L, OfficialConnectIdlePolicy.reconnectDelayMs(-3))
    }

    @Test
    fun backgroundRetryOnlyWhenPairedEnabledAndPageClosed() {
        fun allowed(
            enabled: Boolean = true,
            paired: Int = 1,
            connected: Boolean = false,
            manual: Boolean = false,
            page: Boolean = false,
        ) = OfficialConnectIdlePolicy.shouldScheduleBackgroundRetry(
            enabled, paired, connected, manual, page,
        )

        assertTrue(allowed())
        assertFalse(allowed(enabled = false), "toggle off means zero network activity")
        assertFalse(allowed(paired = 0), "no paired phone means no background scan")
        assertFalse(allowed(connected = true))
        assertFalse(allowed(manual = true), "manual disconnect stays disconnected")
        assertFalse(allowed(page = true), "open page owns discovery")
    }

    @Test
    fun automaticScansAreCoalescedAndNeedAPairedPhone() {
        fun allowed(now: Long, last: Long, paired: Int = 1, enabled: Boolean = true) =
            OfficialConnectIdlePolicy.shouldStartAutomaticScan(
                enabled = enabled,
                pairedPhoneCount = paired,
                connected = false,
                manualDisconnectSuppressed = false,
                nowMs = now,
                lastAutomaticScanAtMs = last,
            )

        assertTrue(allowed(now = 100_000L, last = 0L))
        assertFalse(allowed(now = 105_000L, last = 100_000L), "menu reopen spam coalesces")
        assertTrue(allowed(now = 110_000L, last = 100_000L))
        assertFalse(allowed(now = 200_000L, last = 0L, paired = 0))
        assertFalse(allowed(now = 200_000L, last = 0L, enabled = false))
    }

    @Test
    fun remoteStateLogIsMeaningfulChangesPlusRareSummary() {
        // The field case: PC speaker, phone remote publishing inactive
        // state ~4x/s with advancing position. None of those ticks log.
        val first = state(positionMs = 10_000L)
        var lastLogged = first
        var lastAt = 0L
        var lines = 1 // first frame
        for (tick in 1..40) {
            val now = tick * 250L
            val next = state(positionMs = 10_000L + now)
            if (OfficialConnectIdlePolicy.shouldLogRemoteState(
                    lastLogged, OfficialConnectSpeaker.DESKTOP,
                    next, OfficialConnectSpeaker.DESKTOP, now, lastAt,
                )
            ) {
                lines++
                lastLogged = next
                lastAt = now
            }
        }
        assertEquals(1, lines, "10 seconds of 4/s position ticks must not log")

        // Meaningful changes log at once.
        assertTrue(
            OfficialConnectIdlePolicy.shouldLogRemoteState(
                lastLogged, OfficialConnectSpeaker.DESKTOP,
                state(playing = true, positionMs = 20_250L),
                OfficialConnectSpeaker.DESKTOP, 10_250L, lastAt,
            ),
        )
        assertTrue(
            OfficialConnectIdlePolicy.shouldLogRemoteState(
                lastLogged, OfficialConnectSpeaker.DESKTOP,
                state(positionMs = 20_250L),
                OfficialConnectSpeaker.PHONE, 10_250L, lastAt,
            ),
            "speaker change logs",
        )
        // Position-only summary after a minute.
        assertTrue(
            OfficialConnectIdlePolicy.shouldLogRemoteState(
                state(positionMs = 10_000L), OfficialConnectSpeaker.DESKTOP,
                state(positionMs = 70_000L), OfficialConnectSpeaker.DESKTOP,
                60_000L, 0L,
            ),
        )
    }

    @Test
    fun remoteNotifyThrottlesPositionOnlyToOnePerSecond() {
        val first = state(active = true, playing = true, positionMs = 0L)
        var notified = 0
        var last = first
        var lastAt = 0L
        for (tick in 1..12) {
            val now = tick * 250L
            val next = state(active = true, playing = true, positionMs = now)
            if (OfficialConnectIdlePolicy.shouldNotifyRemoteState(
                    last, OfficialConnectSpeaker.PHONE,
                    next, OfficialConnectSpeaker.PHONE, now, lastAt,
                )
            ) {
                notified++
                last = next
                lastAt = now
            }
        }
        assertEquals(3, notified, "3 seconds at 4 ticks/s notify at 1/s")
        // Pause notifies immediately even inside the window.
        assertTrue(
            OfficialConnectIdlePolicy.shouldNotifyRemoteState(
                last, OfficialConnectSpeaker.PHONE,
                state(active = true, playing = false, positionMs = 3_100L),
                OfficialConnectSpeaker.PHONE, 3_100L, lastAt,
            ),
        )
    }

    @Test
    fun publishThrottleIgnoresJitterAndMetadataRefresh() {
        val logic = OfficialConnectSessionLogic()
        val phone = Hello(
            id = "phone-1",
            name = "S23 Ultra",
            platform = "android",
            form = "phone",
            nonce = Base64.getEncoder().encodeToString(ByteArray(16)),
            known = true,
        )
        logic.onConnected(phone, nowMs = 0L)
        logic.onRemoteState(state(), receivedAtMs = 10L)
        logic.onLoad(
            Load(
                tracks = listOf(track("aaaaaaaaaaa")),
                index = 0,
                positionMs = 0L,
                playing = true,
            ),
        )

        val base = state(active = true, playing = true, positionMs = 1_000L)
        assertEquals(1, logic.publishLocal(base, null, nowMs = 100L).size)

        // 250ms ticks with volume jitter and a metadata refresh: no frames.
        for (tick in 1..3) {
            val jittered = base.copy(
                positionMs = 1_000L + tick * 250L,
                volume = 0.8f + tick * 0.001f,
                track = track("aaaaaaaaaaa", title = "Track aaaaaaaaaaa (remaster)"),
            )
            assertTrue(
                logic.publishLocal(jittered, null, nowMs = 100L + tick * 250L).isEmpty(),
                "tick $tick must be throttled",
            )
        }
        // One position frame after a second.
        val due = base.copy(positionMs = 2_100L)
        assertEquals(listOf(due), logic.publishLocal(due, null, nowMs = 1_200L))
        // Real volume change and seek publish immediately.
        val louder = due.copy(volume = 0.5f)
        assertEquals(listOf(louder), logic.publishLocal(louder, null, nowMs = 1_300L))
        val seeked = louder.copy(positionMs = 90_000L)
        assertEquals(listOf(seeked), logic.publishLocal(seeked, null, nowMs = 1_400L))
    }

    private class FakeVault(
        var available: Boolean = true,
    ) : OfficialConnectKeyVault {
        val entries = mutableMapOf<String, String>()
        var removeCalls = 0

        override fun get(phoneId: String): String? =
            if (available) entries[phoneId] else null

        override fun put(phoneId: String, keyBase64: String): Boolean {
            if (!available) return false
            entries[phoneId] = keyBase64
            return true
        }

        override fun remove(phoneId: String): Boolean {
            removeCalls++
            if (!available) return false
            entries.remove(phoneId)
            return true
        }
    }

    private val keyBase64: String =
        Base64.getEncoder().encodeToString(ByteArray(32) { it.toByte() })

    private fun pairedPhone() = OfficialConnectPairedPhone(
        id = "phone-1",
        name = "S23 Ultra",
        key = keyBase64,
        pairedAt = 123L,
        host = "192.168.1.42",
        port = 47231,
    )

    @Test
    fun existingFileKeyMigratesToVaultAndLeavesTheFile() {
        val dir = Files.createTempDirectory("official-connect-vault-migrate")
        val file = dir.resolve("official-connect.json")
        // Pre-Block-5 store: key in the file, no vault.
        OfficialConnectStore(file).savePaired(pairedPhone())
        assertTrue(Files.readString(file).contains(keyBase64))

        val vault = FakeVault()
        val store = OfficialConnectStore(file, vault)
        val (stored, _) = store.ensureIdentity()

        assertEquals(keyBase64, vault.entries["phone-1"])
        assertFalse(
            Files.readString(file).contains(keyBase64),
            "migrated key must leave the JSON file",
        )
        assertTrue(stored.phones.single().keyInVault)
        assertEquals("", stored.phones.single().key)
        // Resolution still returns the key for the handshake.
        val resolved = store.phone("phone-1")
        assertNotNull(resolved)
        assertEquals(keyBase64, resolved.key)
        assertTrue(store.custodyDescription(stored).contains("KWallet"))

        // Second load is a no-op migration.
        val again = OfficialConnectStore(file, vault).ensureIdentity().first
        assertTrue(again.phones.single().keyInVault)
    }

    @Test
    fun unavailableVaultKeepsFileFallbackWithoutLosingPairing() {
        val dir = Files.createTempDirectory("official-connect-vault-fallback")
        val file = dir.resolve("official-connect.json")
        OfficialConnectStore(file).savePaired(pairedPhone())

        val vault = FakeVault(available = false)
        val store = OfficialConnectStore(file, vault)
        val (stored, _) = store.ensureIdentity()

        assertFalse(stored.phones.single().keyInVault)
        assertEquals(keyBase64, store.phone("phone-1")?.key)
        assertTrue(Files.readString(file).contains(keyBase64))
        assertTrue(store.custodyDescription(stored).contains("600"))
    }

    @Test
    fun newPairingGoesStraightToVaultAndForgetRemovesIt() {
        val dir = Files.createTempDirectory("official-connect-vault-new")
        val file = dir.resolve("official-connect.json")
        val vault = FakeVault()
        val store = OfficialConnectStore(file, vault)
        store.ensureIdentity()
        store.savePaired(pairedPhone())

        assertEquals(keyBase64, vault.entries["phone-1"])
        assertFalse(Files.readString(file).contains(keyBase64))
        assertEquals(keyBase64, store.phone("phone-1")?.key)

        store.forget("phone-1")
        assertNull(store.phone("phone-1"))
        assertFalse(vault.entries.containsKey("phone-1"))
        assertEquals(1, vault.removeCalls)
    }

    @Test
    fun lockedVaultKeepsPairingWithBlankKeyInsteadOfForgetting() {
        val dir = Files.createTempDirectory("official-connect-vault-locked")
        val file = dir.resolve("official-connect.json")
        val vault = FakeVault()
        val store = OfficialConnectStore(file, vault)
        store.ensureIdentity()
        store.savePaired(pairedPhone())

        vault.available = false
        val phone = store.phone("phone-1")
        assertNotNull(phone, "pairing survives a locked wallet")
        assertEquals("", phone.key)
        assertTrue(phone.keyInVault)
    }

    @Test
    fun preferenceSaveDoesNotTouchTheVault() {
        val dir = Files.createTempDirectory("official-connect-vault-prefs")
        val file = dir.resolve("official-connect.json")
        OfficialConnectStore(file).savePaired(pairedPhone())

        val vault = FakeVault()
        val store = OfficialConnectStore(file, vault)
        // Turning Connect off must not prompt for / migrate to the wallet.
        store.updatePreferences(enabled = false)
        assertTrue(vault.entries.isEmpty())
        assertTrue(Files.readString(file).contains(keyBase64))
    }
}
