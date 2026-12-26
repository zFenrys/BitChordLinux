package com.music.bitchord.desktop

import com.music.bitchord.data.YtMusicRepository
import com.music.bitchord.data.model.Song
import java.util.concurrent.ConcurrentHashMap

/*
 * The one rule of the Song/Video switch: the track never changes, so neither
 * does the audio. Only its picture is shown or hidden. The picture is the video
 * YouTube pairs with the track, or the upload itself when the track is one.
 * Failing both, a music video from a deliberately narrow search.
 */
internal object DesktopPictureLinks {
    private val links = ConcurrentHashMap<String, String>()

    /** The upload to take the picture from. */
    fun pictureId(id: String): String = links[id] ?: id

    /** Where [song]'s picture comes from, or null when it has none. */
    suspend fun find(song: Song): String? = links[song.videoId]
        ?: (YtMusicRepository.videoCounterpartId(song)
            ?: song.videoId.takeIf { song.isVideo || song.isVideoOrigin }
            ?: YtMusicRepository.officialVideoSearchId(song))
            ?.also { links[song.videoId] = it }

    /** [song] with its picture switched, or null when there is nothing to show. */
    suspend fun toggled(song: Song): Song? {
        // Hiding needs no lookup; finding it first keeps the way back.
        val picture = find(song)
        if (song.isVideo) return song.copy(isVideo = false)
        return if (picture == null) null else song.copy(isVideo = true, isAudioOnlyVideo = false)
    }
}
