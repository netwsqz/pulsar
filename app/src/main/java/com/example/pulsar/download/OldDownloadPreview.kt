package com.example.pulsar.download

import com.example.pulsar.DownloadCopyEvidence
import com.example.pulsar.DownloadLedger
import com.example.pulsar.LibrarySnapshotRepository
import com.example.pulsar.data.jellyfin.JellyfinUrlBuilder
import com.example.pulsar.downloadedPlaylistsFor
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable

@Serializable
internal data class OldDownloadItem(
    val trackId: String,
    val title: String?,
    val downloadNames: List<String>,
    val artist: String? = null,
    val album: String? = null,
    val durationMs: Long? = null,
    val normalizationGainDb: Float? = null,
) {
    fun displayTitle(): String = title?.takeIf { it.isNotBlank() }
        ?: trackId.takeIf { it.isNotBlank() }?.let { "曲目 ID：$it" }
        ?: "未记录曲目 ID"
}

internal sealed interface OldDownloadPreview {
    data object NoSavedAccount : OldDownloadPreview
    data object Unavailable : OldDownloadPreview
    data class Report(
        val complete: List<OldDownloadItem>,
        val unfinished: List<OldDownloadItem>,
        val pending: List<OldDownloadItem>,
        internal val account: AccountScope,
    ) : OldDownloadPreview
}

/** 对照旧账号的下载名单和原播放键。曲库快照只用来显示曲名，不是归属或完整性的证据。 */
internal class OldDownloadPreviewer(
    private val savedAccount: suspend () -> AccountScope?,
    private val readLedger: suspend () -> DownloadLedger,
    private val snapshot: LibrarySnapshotRepository,
    private val readCopies: suspend ((String) -> Boolean) -> Map<String, DownloadCopyEvidence>,
) {
    internal suspend fun currentAccount(): AccountScope? = savedAccount()

    internal suspend fun hasLegacyLedger(): Boolean = readLedger().entries.any { it.trackIds.isNotEmpty() }

    /** 旧账号以外未能解释的记录或字节，不能当成「无旧下载」。 */
    internal suspend fun hasNoUnaccountedCopies(account: AccountScope?): Boolean {
        val entries = readLedger().entries.filter { it.trackIds.isNotEmpty() }
        if (account == null) {
            return entries.isEmpty() && readCopies { companionDownloadVersion(it) == null }.isEmpty()
        }
        if (entries.any { it.serverUrl.isBlank() || it.userId.isBlank() }) return false
        val builder = JellyfinUrlBuilder(account.serverUrl)
        val otherLibraries = entries.groupBy { it.serverUrl }.filterKeys { !sameLibrary(it, builder) }
            .map { (url, records) -> JellyfinUrlBuilder(url) to records.flatMap { it.trackIds }.toSet() }
        // 其它已知账号的下载不纳入本次迁移；不借它们的名单为当前账号确认归属。
        return readCopies { companionDownloadVersion(it) == null && builder.mediaIdFromStreamKey(it) == null }.keys.all { key ->
            otherLibraries.any { (library, ids) -> library.mediaIdFromStreamKey(key) in ids }
        }
    }

    suspend fun preview(): OldDownloadPreview = try {
        val account = currentAccount()
        if (account == null) OldDownloadPreview.NoSavedAccount else previewAccount(account)
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        // 本地证据不可读时不能把失败报告成「没有下载」。不把异常或缓存键交给界面。
        OldDownloadPreview.Unavailable
    }

    /** 点播时只重查这一首的归属和原缓存键，不依赖快照、网络或运行中的会话。 */
    suspend fun completePlaybackKey(account: AccountScope, trackId: String): String? {
        if (trackId.isBlank() || currentAccount() != account) return null
        if (readLedger().entries.none {
                it.serverUrl == account.serverUrl && it.userId == account.userId && trackId in it.trackIds
            }) return null
        val key = JellyfinUrlBuilder(account.serverUrl).mediaStreamUrl(trackId)
        return key.takeIf { readCopies { it == key }[key] == DownloadCopyEvidence.COMPLETE && currentAccount() == account }
    }

    private suspend fun previewAccount(account: AccountScope): OldDownloadPreview.Report {
        val ledger = readLedger().entries
        val builder = JellyfinUrlBuilder(account.serverUrl)
        val namesById = linkedMapOf<String, MutableSet<String>>()
        val otherIds = mutableSetOf<String>()
        val unattributedIds = linkedSetOf<String>()
        for (entry in ledger) {
            val sameAddress = sameLibrary(entry.serverUrl, builder)
            when {
                entry.serverUrl == account.serverUrl && entry.userId == account.userId -> {
                    for (id in entry.trackIds) namesById.getOrPut(id) { linkedSetOf() }.add(entry.name)
                }
                // 字节按播放键共享；不把别的账号能明确认领的曲目当成无归属副本。
                sameAddress && entry.userId.isNotBlank() && entry.userId != account.userId -> otherIds += entry.trackIds
                sameAddress || (entry.serverUrl.isBlank() && (entry.userId.isBlank() || entry.userId == account.userId)) ->
                    unattributedIds += entry.trackIds
            }
        }
        val copies = readCopies { builder.mediaIdFromStreamKey(it) != null }
        // 曲库全量快照没有账号标记，仅使用有明确归属的已下载列表清单补曲名。
        val metadata = snapshot.load()?.downloadedPlaylistsFor(account.serverUrl, account.userId).orEmpty()
            .flatMap { it.tracks }.associateBy { it.id }
        val complete = mutableListOf<OldDownloadItem>()
        val unfinished = mutableListOf<OldDownloadItem>()
        val pending = mutableListOf<OldDownloadItem>()
        for ((id, names) in namesById) {
            val track = metadata[id]
            val item = OldDownloadItem(
                id, track?.title, names.toList(), track?.artist, track?.album,
                track?.durationMs, track?.normalizationGainDb,
            )
            val key = id.takeIf { it.isNotBlank() }?.let(builder::mediaStreamUrl)
            when (copies[key]) {
                DownloadCopyEvidence.COMPLETE -> complete += item
                DownloadCopyEvidence.UNFINISHED -> unfinished += item
                else -> pending += item
            }
        }
        val unclaimedIds = copies.keys.mapNotNull(builder::mediaIdFromStreamKey).sorted()
        for (id in (unattributedIds + unclaimedIds) - namesById.keys - otherIds) {
            // 归属未确认：不从未知账号的曲库快照或名单拿曲名／列表名。
            pending += OldDownloadItem(id, null, emptyList())
        }
        return OldDownloadPreview.Report(complete, unfinished, pending, account)
    }

    private fun sameLibrary(serverUrl: String, builder: JellyfinUrlBuilder): Boolean =
        serverUrl.trim().trimEnd('/') == builder.serverUrl.trim().trimEnd('/')
}
