package com.example.pulsar.library

import com.example.pulsar.domain.model.Album
import com.example.pulsar.domain.model.Track
import com.example.pulsar.offline.albumIdentityOf
import com.example.pulsar.offline.normalizedNameKey

/** 专辑、艺术家详情与手动下载共享同一份曲目身份，不另存一份曲库。 */
internal class CompanionTrackCatalog(val tracks: List<Track>, knownTotals: Map<String, Int>) {
    private val byId = tracks.associateBy(Track::id)
    private val byAlbum = tracks.groupBy(::albumId)
    private val albumsById = byAlbum.mapValues { (id, members) ->
        val first = members.first()
        Album(
            id, albumIdentityOf(first).displayName.ifEmpty { "未标注专辑" },
            albumCredit(first), maxOf(members.size, knownTotals[id] ?: 0),
            members.firstNotNullOfOrNull(Track::imageTag),
        )
    }
    val albums = albumsById.values.sortedWith(compareBy({ it.name.lowercase() }, { it.id }))

    fun track(id: String): Track? = byId[id]
    fun albumFor(track: Track): Album? = albumsById[albumId(track)]
    fun members(album: Album): List<Track> = byAlbum[album.id].orEmpty()
    fun artworkTrack(album: Album): Track? = members(album).firstOrNull { it.imageTag != null }

    // 无专辑歌手时保留旧分组；普通专辑的歌手一致时 ID 不变。
    private fun albumId(track: Track): String {
        val artist = normalizedNameKey(albumCredit(track)).orEmpty()
        return "${artist.length}:$artist:${albumIdentityOf(track).key}"
    }

    private fun albumCredit(track: Track): String =
        track.albumArtist?.takeIf { it.isNotBlank() && track.album.isNotBlank() } ?: track.artist
}
