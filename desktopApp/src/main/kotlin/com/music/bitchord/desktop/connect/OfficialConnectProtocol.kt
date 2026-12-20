/*
 * BitChord Connect (official protocol) support for BitChordLinux.
 *
 * Adapted from the official BitChord Android app
 * (https://github.com/kushagrasinghx/BitChord), which is licensed under
 * the GNU General Public License v3.0. This file is likewise distributed
 * under GPL-3.0; see the LICENSE file at the root of this repository.
 * Changes from upstream: desktop package, no Android/Media3 dependencies.
 */

package com.music.bitchord.desktop.connect

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * BitChord Connect: the phone and the desktop app on the same network, one
 * playing and the other its remote. The TypeScript half is
 * `shared/src/connect/protocol.ts` in TeamBitChord/BitChord-PC; the two are kept field for field.
 *
 * The phone listens (a WebSocket at [PATH] on [DEFAULT_PORT], or the port it
 * advertises as [SERVICE_TYPE]) and the desktop dials, because the phone has
 * no inbound firewall and a PC on a hotspot or USB tether usually has.
 *
 * ## Handshake (text frames, in the clear)
 * 1. dialler → [Hello]; listener → [Hello] with [Hello.known].
 * 2. Both hold a key for the other: each sends [Ready], sealed (below).
 * 3. Otherwise the dialler sends [PairOffer] with its public key, the listener
 *    answers [PairOffer] with its own, and both show [OfficialConnectCrypto.pairingCode].
 *    The listener's user accepts, and the listener's sealed [Ready] is what
 *    tells the dialler to keep the key. Declining is an [OfficialConnectError] then a close.
 *
 * ## Session (binary frames, sealed by [OfficialConnectCrypto.Channel])
 * Whichever device is *playing* publishes [State] and [Queue] as they change.
 * The other mirrors them and sends [Control]s. [Load] hands playback over:
 * the receiver plays the queue it is given and becomes the one publishing.
 */
object OfficialConnectProtocol {
    const val VERSION = 1
    const val SERVICE_TYPE = "_bitchord._tcp"
    const val DEFAULT_PORT = 47231
    const val PATH = "/connect"

    /** Tracks either side sends ahead of the playing one; a queue past it is cut. */
    const val QUEUE_AHEAD = 150
    /** And behind it, so "previous" has somewhere to go. */
    const val QUEUE_BEHIND = 20

    val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
        classDiscriminator = "t"
    }
}

@Serializable
sealed interface OfficialConnectMessage

@Serializable
@kotlinx.serialization.SerialName("hello")
data class Hello(
    val v: Int = OfficialConnectProtocol.VERSION,
    val id: String,
    val name: String,
    /** android, windows, macos, linux. */
    val platform: String,
    /** phone, tablet, laptop, desktop. */
    val form: String,
    val app: String = "",
    /** Base64, [OfficialConnectCrypto.NONCE_BYTES] of it. */
    val nonce: String,
    /** Listener only: whether it holds a pairing key for the dialler. */
    val known: Boolean? = null,
) : OfficialConnectMessage

@Serializable
@kotlinx.serialization.SerialName("pair")
data class PairOffer(
    /** Base64 X9.62 uncompressed P-256 point. */
    val pub: String,
) : OfficialConnectMessage

@Serializable
@kotlinx.serialization.SerialName("ready")
data class Ready(val name: String? = null) : OfficialConnectMessage

@Serializable
@kotlinx.serialization.SerialName("error")
data class OfficialConnectError(
    /** declined, busy, version, unplayable, unpaired. */
    val code: String,
    val message: String? = null,
) : OfficialConnectMessage

@Serializable
@kotlinx.serialization.SerialName("ping")
data class Ping(val at: Long) : OfficialConnectMessage

@Serializable
@kotlinx.serialization.SerialName("pong")
data class Pong(val at: Long) : OfficialConnectMessage

/** A track either side can play: [id] is a YouTube video id when the desktop is to play it. */
@Serializable
data class OfficialConnectTrack(
    val id: String,
    val title: String,
    val artist: String = "",
    val artistId: String? = null,
    val album: String? = null,
    val albumId: String? = null,
    val durationMs: Long? = null,
    val thumbnail: String? = null,
    val explicit: Boolean = false,
    val video: Boolean = false,
)

@Serializable
@kotlinx.serialization.SerialName("state")
data class State(
    /** Something is loaded and this device is the one playing it. */
    val active: Boolean,
    val playing: Boolean,
    val buffering: Boolean = false,
    /** It played the last track and stopped. */
    val ended: Boolean = false,
    val track: OfficialConnectTrack? = null,
    /** As of the moment the frame was sent. */
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    /** 0..1. */
    val volume: Float = 1f,
    /** off, all, one. */
    val repeat: String = "off",
    val shuffle: Boolean = false,
    /**
     * How fast the track's own clock runs: 1, except while automix
     * tempo-matches two tracks. The other device runs its playhead at this
     * rate between frames, so its bar keeps step through a mix.
     */
    val rate: Float = 1f,
) : OfficialConnectMessage

@Serializable
@kotlinx.serialization.SerialName("queue")
data class Queue(
    /** A window of the queue: [index] is the playing track's place in it. */
    val tracks: List<OfficialConnectTrack>,
    val index: Int,
) : OfficialConnectMessage

/** "Play this here": the sender stops being the speaker and becomes the remote. */
@Serializable
@kotlinx.serialization.SerialName("load")
data class Load(
    val tracks: List<OfficialConnectTrack>,
    val index: Int,
    val positionMs: Long,
    val playing: Boolean,
    val repeat: String = "off",
    val shuffle: Boolean = false,
) : OfficialConnectMessage

@Serializable
@kotlinx.serialization.SerialName("control")
data class Control(
    /** play, pause, seek, next, previous, jump, volume, repeat, shuffle, stop. */
    val action: String,
    val positionMs: Long? = null,
    /** jump: the track to move to, by id, as the last [Queue] listed it. */
    val id: String? = null,
    /** jump: its place in that [Queue], to tell repeats of one track apart. */
    val index: Int? = null,
    /** volume: 0..1. */
    val volume: Float? = null,
    /** repeat: off, all, one. */
    val repeat: String? = null,
    /** shuffle: on or off. */
    val shuffle: Boolean? = null,
    /** autoplay: AutoPlay on or off; a setting both devices share, sent whenever either changes it. */
    val autoplay: Boolean? = null,
) : OfficialConnectMessage

/** The sender has taken the music back; the receiver stops being the speaker. */
@Serializable
@kotlinx.serialization.SerialName("release")
data class Release(val stop: Boolean = true) : OfficialConnectMessage

@Serializable
@kotlinx.serialization.SerialName("device")
data class DeviceInfo(val name: String) : OfficialConnectMessage

/** Ask for the other side's addons; answered with [Addons]. */
@Serializable
@kotlinx.serialization.SerialName("addonsRequest")
data object AddonsRequest : OfficialConnectMessage

@Serializable
data class OfficialConnectAddon(
    /** The addon's base URL, which can carry its user's token: only ever sent sealed. */
    val url: String,
    val name: String,
    /** addon, module: a module only the phone can run. */
    val kind: String = "addon",
)

@Serializable
@kotlinx.serialization.SerialName("addons")
data class Addons(val addons: List<OfficialConnectAddon>) : OfficialConnectMessage

/** A song liked or unliked on one device, so the other's star follows at once. */
@Serializable
@kotlinx.serialization.SerialName("favorite")
data class Favorite(val id: String, val liked: Boolean) : OfficialConnectMessage

/**
 * The computer asking for a track's lyrics, so it needn't look them up as
 * well: the phone answers from its own lookup, finished or in flight.
 */
@Serializable
@kotlinx.serialization.SerialName("lyricsRequest")
data class LyricsRequest(
    val id: String,
    val title: String,
    val artist: String,
    val durationMs: Long,
    val album: String? = null,
) : OfficialConnectMessage

/** The answer: [found] false is "none anywhere", lines empty. */
@Serializable
@kotlinx.serialization.SerialName("lyrics")
data class LyricsAnswer(
    val id: String,
    val found: Boolean,
    /** The desktop's id for the source, where it has one. */
    val source: String? = null,
    val label: String? = null,
    val lines: List<WireLyricLine> = emptyList(),
) : OfficialConnectMessage

@Serializable
data class WireSyllable(val startMs: Long, val endMs: Long, val startChar: Int, val endChar: Int)

@Serializable
data class WireLyricWord(
    val startMs: Long,
    val endMs: Long,
    val text: String,
    val syllables: List<WireSyllable> = emptyList(),
)

/** The desktop's LyricLine, field for field. */
@Serializable
data class WireLyricLine(
    val timeMs: Long,
    val text: String,
    val words: List<WireLyricWord> = emptyList(),
    val sungUntilMs: Long? = null,
    val background: WireLyricLine? = null,
    /** start or end. */
    val alignment: String = "start",
)

/** Wire values for [State.repeat], [Load.repeat] and [Control.repeat]. */
object OfficialConnectRepeat {
    const val OFF = "off"
    const val ALL = "all"
    const val ONE = "one"

    /** Anything unrecognised (including a newer peer's mode) reads as off. */
    fun normalize(mode: String?): String = when (mode) {
        ALL -> ALL
        ONE -> ONE
        else -> OFF
    }
}
