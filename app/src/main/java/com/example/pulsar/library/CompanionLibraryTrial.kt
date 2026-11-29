package com.example.pulsar.library

import com.example.pulsar.LibrarySection
import com.example.pulsar.data.companion.CompanionArtworkRequest
import com.example.pulsar.data.companion.CompanionDiscoverSection
import com.example.pulsar.data.companion.CompanionDiscoverSection.RecentlyAdded
import com.example.pulsar.data.companion.CompanionDiscoverSection.RecentlyPlayed
import com.example.pulsar.data.companion.CompanionDiscoverSection.MostPlayed
import com.example.pulsar.data.companion.CompanionLibraryConnection
import com.example.pulsar.data.companion.CompanionLibraryError
import com.example.pulsar.data.companion.CompanionPlaylist
import com.example.pulsar.data.libraryfiles.LibraryFilesDataSource
import com.example.pulsar.data.libraryfiles.LibraryFilesError
import com.example.pulsar.domain.model.Album
import com.example.pulsar.domain.model.Playlist
import com.example.pulsar.domain.model.SearchResults
import com.example.pulsar.domain.model.Track
import com.example.pulsar.download.CompanionDownloadCopy
import com.example.pulsar.download.CompanionDownloadTarget
import com.example.pulsar.download.CompanionDownloadedAlbum
import com.example.pulsar.download.LinkedDownload
import com.example.pulsar.download.isCompanionDownloadMediaId
import com.example.pulsar.offline.offlineUnplayableReason
import com.example.pulsar.playback.PlaybackGate
import com.example.pulsar.playback.PlaybackReportIdentity
import com.example.pulsar.state.FileOpsState
import com.example.pulsar.state.LibrarySectionKey
import com.example.pulsar.state.SearchState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal data class CompanionLibraryTrialState(
    val catalog: CompanionTrackCatalog? = null,
    val isLoading: Boolean = true,
    val error: CompanionLibraryError? = null,
    val needsPairing: Boolean = false,
    val serviceUrl: String? = null,
    val pairingScope: String? = null,
    val search: SearchState = SearchState(),
    val isOffline: Boolean = false,
    val downloadedTrackIds: Set<String> = emptySet(),
    val downloads: List<CompanionDownloadedAlbum> = emptyList(),
    val discover: CompanionDiscoverState = CompanionDiscoverState(),
) {
    val tracks: List<Track>? get() = catalog?.tracks
    val albums: List<Album>? get() = catalog?.albums

    fun contains(track: Track): Boolean = catalog?.track(track.id) == track
}

internal data class CompanionDiscoverState(
    val recentlyPlayed: List<Track>? = null,
    val mostPlayed: List<Track>? = null,
    val recentlyAdded: List<Album>? = null,
    val failedSections: Set<LibrarySectionKey> = emptySet(),
    val loadingSections: Set<CompanionDiscoverSection> = emptySet(),
)

internal data class CompanionPlaylistsState(
    val entries: List<CompanionPlaylist>? = null,
    val isLoading: Boolean = false,
    val isSaving: Boolean = false,
    val error: CompanionLibraryError? = null,
) {
    val items: List<Playlist>? get() = entries?.map(CompanionPlaylist::playlist)
    fun entry(playlist: Playlist): CompanionPlaylist? = entries?.firstOrNull { it.playlist.id == playlist.id }
}

/** 电脑曲库试用：在线读电脑曲库，断网只展示完整的本机下载，不借用 Jellyfin 会话。入口在主线程调用。 */
internal class CompanionLibraryTrial(
    private val connection: CompanionLibraryConnection,
    private val scope: CoroutineScope,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val loadLinked: suspend (String) -> List<LinkedDownload> = { emptyList() },
    private val checkCatalog: suspend (String, List<Track>) -> Unit = { _, _ -> },
    private val loadDownloads: suspend (String) -> List<CompanionDownloadedAlbum> = { emptyList() },
    private val fileOpsKey: suspend (String) -> String = { "" },
) : PlaybackGate {
    private val _fileOps = MutableStateFlow(FileOpsState())
    val fileOps = _fileOps.asStateFlow()
    private var fileOpsGeneration = 0L
    private val _state = MutableStateFlow(CompanionLibraryTrialState())
    val state = _state.asStateFlow()

    private var active = false
    private var loadJob: Job? = null
    private var searchJob: Job? = null
    private var links = emptyMap<String, LinkedDownload>()
    private var copies = emptyMap<String, CompanionDownloadCopy>()
    private var localJob: Job? = null
    private var pairingScope: String? = null
    private var onlineTracks: List<Track>? = null
    private var loadError: CompanionLibraryError? = null
    private val _playlists = MutableStateFlow(CompanionPlaylistsState())
    val playlists = _playlists.asStateFlow()
    private var playlistLoadJob: Job? = null
    private var showingPlaylists = false
    private var playlistGeneration = 0L
    private var showingDiscover = false
    private val discoverJobs = mutableMapOf<CompanionDiscoverSection, Job>()
    private var historyObserver: Job? = null

    fun enter() {
        if (active) return
        active = true
        var lastReportedPlay = connection.lastReportedPlay.value
        historyObserver = scope.launch(dispatcher) {
            connection.lastReportedPlay.collect { played ->
                if (played == lastReportedPlay) return@collect
                lastReportedPlay = played
                if (played != null && showingDiscover && played.scope == onlineScope()) {
                    // 旧请求可能读到开播前的结果；只重拉两节播放历史，不刷新曲库或「最近添加」。
                    val history = listOf(RecentlyPlayed, MostPlayed)
                    history.forEach { discoverJobs.remove(it)?.cancel() }
                    loadDiscover(history)
                }
            }
        }
        retry()
    }

    fun leave() {
        active = false
        resetFileOps()
        loadJob?.cancel()
        loadJob = null
        searchJob?.cancel()
        searchJob = null
        localJob?.cancel()
        pairingScope = null
        onlineTracks = null
        loadError = null
        links = emptyMap()
        copies = emptyMap()
        showingPlaylists = false
        showingDiscover = false
        historyObserver?.cancel()
        historyObserver = null
        cancelDiscoverLoads()
        resetPlaylists()
        _state.value = CompanionLibraryTrialState()
    }

    fun retry() = reload { applyLoad(connection.refresh()) }

    fun refreshDiscover() = reload(keepCatalog = true) { applyLoad(connection.refresh()) }

    private fun reload(keepCatalog: Boolean = false, load: suspend () -> Unit) {
        if (!active || loadJob?.isActive == true) return
        cancelDiscoverLoads()
        playlistLoadJob?.cancel()
        playlistLoadJob = null
        _playlists.value = playlists.value.copy(isLoading = false)
        searchJob?.cancel()
        localJob?.cancel()
        val current = state.value
        _state.value = current.copy(
            catalog = current.catalog.takeIf { keepCatalog },
            isLoading = true,
            error = null,
            discover = if (keepCatalog) current.discover.copy(loadingSections = emptySet()) else CompanionDiscoverState(),
            search = SearchState(query = current.search.query, isSearching = current.search.query.isNotBlank()),
        )
        loadJob = scope.launch(dispatcher) { load() }
    }

    /** 只有成功才替换配对与曲目；编辑时填错不影响刚才可用的连接。 */
    suspend fun pair(address: String, key: String): Result<Unit> {
        check(active)
        val result = connection.pair(address, key)
        currentCoroutineContext().ensureActive()
        if (active && result.isSuccess) {
            loadJob?.cancel()
            localJob?.cancel()
            searchJob?.cancel()
            cancelDiscoverLoads()
            resetPlaylists()
            resetFileOps()
            pairingScope = null
            onlineTracks = null
            links = emptyMap()
            copies = emptyMap()
            _state.value = CompanionLibraryTrialState(
                pairingScope = state.value.pairingScope, search = SearchState(query = state.value.search.query),
            )
            applyLoad(result)
        }
        return result.map { Unit }
    }

    private suspend fun applyLoad(result: Result<List<Track>?>) {
        val error = result.exceptionOrNull() as? CompanionLibraryError
        val catalog = result.getOrNull()
        val pairing = connection.savedScopeOrNull()
        if (pairing != pairingScope) {
            resetPlaylists()
            resetFileOps()
            _state.value = state.value.copy(discover = CompanionDiscoverState())
        }
        if (pairing != null && catalog != null) checkCatalog(pairing, catalog)
        applyLocalCopies(pairing, catalog, error)
        if (showingDiscover) loadDiscover()
        if (showingPlaylists) refreshPlaylists()
    }

    fun onSectionEntered(section: LibrarySection) {
        showingDiscover = section == LibrarySection.Discover
        showingPlaylists = section == LibrarySection.Playlists || section is LibrarySection.PlaylistDetail
        if (showingDiscover) loadDiscover()
        if (showingPlaylists) refreshPlaylists()
    }

    private fun cancelDiscoverLoads() {
        discoverJobs.values.forEach { it.cancel() }
        discoverJobs.clear()
    }

    private fun loadDiscover(sections: List<CompanionDiscoverSection> = CompanionDiscoverSection.entries) {
        val pairing = onlineScope() ?: return
        val catalog = state.value.catalog ?: return
        for (section in sections) {
            if (discoverJobs[section]?.isActive == true) continue
            val before = state.value
            _state.value = before.copy(discover = before.discover.copy(loadingSections = before.discover.loadingSections + section))
            discoverJobs[section] = scope.launch(dispatcher) {
                val result = connection.discoverTrackIds(pairing, section)
                currentCoroutineContext().ensureActive()
                val current = state.value
                val discover = current.discover
                val key = when (section) {
                    RecentlyPlayed -> LibrarySectionKey.RecentlyPlayed
                    MostPlayed -> LibrarySectionKey.MostPlayed
                    RecentlyAdded -> LibrarySectionKey.RecentlyAdded
                }
                val ids = result.getOrNull()
                val matches = ids?.mapNotNull(catalog::track)
                // 清单可能比榜单旧；只在榜单确实不存在记录时把这一节写成空列表。
                val tracks = matches?.takeUnless { it.isEmpty() && ids.isNotEmpty() }
                val data = if (tracks == null) discover else when (section) {
                    RecentlyPlayed -> discover.copy(recentlyPlayed = tracks)
                    MostPlayed -> discover.copy(mostPlayed = tracks)
                    RecentlyAdded -> discover.copy(recentlyAdded = tracks.asSequence()
                        .mapNotNull(catalog::albumFor).distinct().take(12).toList())
                }
                val failures = if (tracks == null) data.failedSections + key else data.failedSections - key
                _state.value = current.copy(discover = data.copy(
                    failedSections = failures, loadingSections = data.loadingSections - section,
                ))
                handleConnectionFailure(result.exceptionOrNull())
            }
        }
    }

    fun refreshPlaylists() {
        val pairing = onlineScope() ?: return
        if (playlistLoadJob?.isActive == true || playlists.value.isSaving) return
        val generation = playlistGeneration
        _playlists.value = playlists.value.copy(isLoading = true, error = null)
        playlistLoadJob = scope.launch(dispatcher) {
            val result = connection.playlists(pairing)
            if (!isActive || generation != playlistGeneration) return@launch
            _playlists.value = CompanionPlaylistsState(
                entries = result.getOrNull(), error = result.exceptionOrNull() as? CompanionLibraryError,
            )
            handleConnectionFailure(result.exceptionOrNull())
        }
    }

    private fun handleConnectionFailure(error: Throwable?) {
        val connectionError = when (error) {
            CompanionLibraryError.Network -> CompanionLibraryError.Network
            CompanionLibraryError.Unauthorized -> CompanionLibraryError.Unauthorized
            else -> return
        }
        val pairing = onlineScope() ?: return
        // 曲库读取的网络错误和 401 全局处理，与静默的播放上报分开。
        reload { applyLocalCopies(pairing, null, connectionError) }
    }

    internal fun onlineScope(): String? {
        val current = state.value
        return pairingScope.takeIf { active && !current.isLoading && !current.isOffline && current.error == null }
    }

    fun clearFileOpsMessage() {
        _fileOps.value = fileOps.value.copy(message = null)
    }

    fun canEditTrack(track: Track): Boolean = onlineScope() != null &&
        track.sourceRevision != null && state.value.contains(track)

    suspend fun renameTrack(track: Track, title: String?, artist: String? = null, album: String? = null): Boolean =
        editFile(track) { id, revision -> renameTrack(id, revision, title, artist, album) }

    fun deleteBlockedByPlayback(track: Track, playingId: String?): Boolean =
        track.id == playingId || copies[playingId]?.track?.id == track.id

    suspend fun deleteTrack(track: Track, playingId: () -> String?): Boolean =
        editFile(track) { id, revision ->
            if (deleteBlockedByPlayback(track, playingId())) throw FileEditBlocked()
            // 只动电脑文件；完整副本仍由「已下载」管理。
            deleteTrack(id, revision)
        }

    private class FileEditBlocked : IllegalStateException()

    fun loadRecycle() = recycleRequest(loading = true) { api ->
        val files = api.recycle().getOrThrow().files
        { state: FileOpsState -> state.copy(recycleFiles = files) }
    }

    fun restoreRecycle(relPath: String) = recycleRequest { api ->
        val restored = api.restore(listOf(relPath)).getOrThrow().restored
        val update: (FileOpsState) -> FileOpsState = { state ->
            if (relPath in restored) {
                refreshAfterFileChange()
                state.copy(recycleFiles = state.recycleFiles.filterNot { it.relPath == relPath }, recycleMessage = "已恢复到原位置")
            } else {
                state.copy(recycleMessage = "恢复失败，原位置可能已有同名文件")
            }
        }
        update
    }

    fun purgeRecycle() = recycleRequest { api ->
        val purged = api.purge().getOrThrow().purged
        { state: FileOpsState -> state.copy(recycleFiles = emptyList(), recycleMessage = "已清空（$purged 个文件）") }
    }

    private fun recycleRequest(
        loading: Boolean = false,
        request: suspend (LibraryFilesDataSource) -> (FileOpsState) -> FileOpsState,
    ) {
        val previous = fileOps.value
        if (previous.isBusy || previous.isRecycleLoading) return
        // 回收站不依赖曲库已扫描完；配对地址和文件操作密钥独立于 QQ 凭证。
        val pairing = pairingScope?.takeIf { active } ?: return
        val generation = fileOpsGeneration
        _fileOps.value = previous.copy(isBusy = !loading, isRecycleLoading = loading, recycleMessage = null)
        scope.launch(dispatcher) {
            try {
                val api = fileOpsApi(pairing)
                currentCoroutineContext().ensureActive()
                if (generation != fileOpsGeneration) return@launch
                val complete = request(api)
                currentCoroutineContext().ensureActive()
                if (generation == fileOpsGeneration) _fileOps.value = complete(fileOps.value)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (generation == fileOpsGeneration) _fileOps.value = fileOps.value.copy(recycleMessage = fileOpsMessage(error))
            } finally {
                if (generation == fileOpsGeneration) {
                    val current = fileOps.value
                    _fileOps.value = if (loading) current.copy(isRecycleLoading = false) else current.copy(isBusy = false)
                }
            }
        }
    }

    private suspend fun editFile(
        track: Track,
        edit: suspend LibraryFilesDataSource.(String, String) -> Result<Unit>,
    ): Boolean {
        if (fileOps.value.isBusy) return false
        val pairing = onlineScope()
        val id = pairing?.let { connection.fileEditId(it, track.id) }
        val revision = track.sourceRevision
        if (pairing == null || id == null || revision == null || !canEditTrack(track)) {
            _fileOps.value = fileOps.value.copy(message = "曲目已变化或电脑曲库不可用，请刷新后再操作")
            return false
        }
        val generation = fileOpsGeneration
        _fileOps.value = fileOps.value.copy(isBusy = true, message = null)
        return try {
            val api = fileOpsApi(pairing)
            if (generation != fileOpsGeneration) return false
            if (!canEditTrack(track)) {
                _fileOps.value = fileOps.value.copy(message = "曲目已变化或电脑曲库不可用，请刷新后再操作")
                return false
            }
            api.edit(id, revision).getOrThrow()
            currentCoroutineContext().ensureActive()
            if (generation != fileOpsGeneration) return false
            refreshAfterFileChange()
            true
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            if (generation == fileOpsGeneration) {
                _fileOps.value = fileOps.value.copy(message = fileOpsMessage(error))
            }
            false
        } finally {
            if (generation == fileOpsGeneration) _fileOps.value = fileOps.value.copy(isBusy = false)
        }
    }

    private fun resetFileOps() {
        fileOpsGeneration++
        _fileOps.value = FileOpsState()
    }

    private suspend fun fileOpsApi(pairing: String): LibraryFilesDataSource {
        val url = state.value.serviceUrl ?: throw CompanionLibraryError.InvalidPairing
        val key = fileOpsKey(url)
        currentCoroutineContext().ensureActive()
        if (key.isBlank()) throw LibraryFilesError.Unauthorized("")
        return connection.fileOps(pairing, key) ?: throw CompanionLibraryError.InvalidPairing
    }

    private fun refreshAfterFileChange() {
        // 已在途的读取可能拿到操作前的清单，不能占掉这次刷新。
        loadJob?.cancel()
        loadJob = null
        refreshDiscover()
    }

    private fun fileOpsMessage(error: Throwable): String = when (error) {
        is FileEditBlocked -> "正在播放的歌曲不能删除"
        is LibraryFilesError.Unauthorized -> "请在「设置 → QQ 音乐导入」中检查这台电脑的文件操作密钥"
        is LibraryFilesError.ServiceUnreachable -> "连不上电脑，文件操作未确认，请刷新后检查"
        is LibraryFilesError.Http -> when (error.statusCode) {
            404 -> "曲目不存在，请刷新曲库"
            412 -> "电脑上的文件已变化，请刷新曲库"
            503 -> "电脑未启用文件操作，请检查密钥文件和目录权限后重启服务"
            else -> "文件操作失败（${error.statusCode}）"
        }
        else -> "文件操作未完成，请刷新后重试"
    }

    private fun resetPlaylists() {
        playlistGeneration++
        playlistLoadJob?.cancel()
        playlistLoadJob = null
        _playlists.value = CompanionPlaylistsState()
    }

    fun playlistTracks(playlist: Playlist): List<Track>? {
        if (onlineScope() == null) return null
        val catalog = state.value.catalog ?: return null
        return playlists.value.entry(playlist)?.trackIds?.mapNotNull(catalog::track)
    }

    suspend fun createPlaylist(name: String): Result<Playlist> {
        val normalized = name.trim()
        if (normalized.isEmpty() || normalized.codePointCount(0, normalized.length) > 120) {
            return Result.failure(CompanionLibraryError.PlaylistName)
        }
        return editPlaylist { pairing -> connection.createPlaylist(pairing, normalized) }
    }

    suspend fun savePlaylistOrder(
        playlist: Playlist, order: List<String>, previous: List<String>? = null,
    ): Result<Playlist> {
        val entry = playlists.value.entry(playlist) ?: return Result.failure(CompanionLibraryError.PlaylistMissing)
        val base = previous ?: entry.trackIds
        if (base != entry.trackIds) return Result.failure(CompanionLibraryError.PlaylistConflict)
        val retained = base.toSet()
        val catalog = state.value.catalog
        if (order.size > 10000 || order.distinct().size != order.size ||
            order.any { it !in retained && catalog?.track(it) == null }
        ) return Result.failure(CompanionLibraryError.PlaylistTracks)
        return editPlaylist { pairing -> connection.savePlaylistOrder(pairing, playlist, base, order) }
    }

    private suspend fun editPlaylist(request: suspend (String) -> Result<CompanionPlaylist>): Result<Playlist> {
        val pairing = onlineScope() ?: return Result.failure(CompanionLibraryError.Unavailable)
        val current = playlists.value
        if (current.isSaving || current.isLoading || current.entries == null) {
            return Result.failure(CompanionLibraryError.Unavailable)
        }
        val generation = playlistGeneration
        _playlists.value = current.copy(isSaving = true)
        val result = try {
            request(pairing).also { currentCoroutineContext().ensureActive() }
        } finally {
            if (generation == playlistGeneration) _playlists.value = playlists.value.copy(isSaving = false)
        }
        if (!active || generation != playlistGeneration) return Result.failure(CompanionLibraryError.Unavailable)
        result.onSuccess { saved ->
            val entries = current.entries
            val updated = if (entries.any { it.playlist.id == saved.playlist.id }) {
                entries.map { if (it.playlist.id == saved.playlist.id) saved else it }
            } else entries + saved
            _playlists.value = CompanionPlaylistsState(entries = updated)
        }.onFailure { error ->
            when (error) {
                CompanionLibraryError.Unauthorized, CompanionLibraryError.Network -> handleConnectionFailure(error)
                CompanionLibraryError.PlaylistConflict, CompanionLibraryError.PlaylistMissing -> refreshPlaylists()
                else -> Unit
            }
        }
        return result.map(CompanionPlaylist::playlist)
    }

    private suspend fun applyLocalCopies(pairing: String?, catalog: List<Track>?, error: CompanionLibraryError?) {
        val groups = pairing?.let { loadDownloads(it) }.orEmpty()
        val linked = if (error == null || error == CompanionLibraryError.Network) {
            pairing?.let { loadLinked(it) }.orEmpty()
        } else emptyList()
        currentCoroutineContext().ensureActive()
        if (!active) return
        pairingScope = pairing
        onlineTracks = catalog
        loadError = error
        val revisions = catalog?.associateBy(Track::id)
        links = linked.filter { revisions == null || revisions[it.track.id]?.sourceRevision == it.track.sourceRevision }
            .associateBy { it.track.id }
        val allCopies = groups.flatMap { it.copies }
        val browseCopies = allCopies.filter {
            revisions == null || revisions[it.track.id]?.sourceRevision == it.track.sourceRevision
        }.associateBy { it.track.id }
        copies = allCopies.associateBy { it.savedTrack.id } + browseCopies
        val offline = pairing != null && error == CompanionLibraryError.Network
        val tracks = if (offline) {
            (browseCopies.values.map { it.track } + links.values.map { it.track }).distinctBy(Track::id)
        } else catalog
        val current = state.value
        val query = current.search.query
        val resultsChanged = tracks != current.tracks || offline != current.isOffline
        val albumsChanged = offline && groups != current.downloads
        val browseCatalog = if (resultsChanged || albumsChanged) tracks?.let {
            val knownTotals = if (offline) groups.associate { group -> group.album.id to group.totalCount }
                else emptyMap()
            CompanionTrackCatalog(it, knownTotals)
        } else current.catalog
        _state.value = current.copy(
            catalog = browseCatalog,
            isLoading = false,
            error = error.takeUnless { offline },
            isOffline = offline,
            downloadedTrackIds = links.keys + browseCopies.keys,
            downloads = groups,
            needsPairing = error == CompanionLibraryError.Unauthorized || (error == null && catalog == null),
            serviceUrl = connection.serviceUrl,
            pairingScope = pairing,
            discover = if (browseCatalog === current.catalog && catalog != null) current.discover else CompanionDiscoverState(),
            search = if (resultsChanged) SearchState(
                query = query, isSearching = query.isNotBlank() && tracks != null, isOfflineSearch = offline,
            ) else current.search,
        )
        if (resultsChanged || (current.isLoading && query.isNotBlank())) updateSearchQuery(query)
    }

    /** 名单、完整副本或旧账号变化时，只重读本机，不重新请求电脑。 */
    fun reloadLocalDownloads() {
        if (!active || state.value.isLoading) return
        localJob?.cancel()
        localJob = scope.launch(dispatcher) {
            applyLocalCopies(connection.savedScopeOrNull(), onlineTracks, loadError)
        }
    }

    fun albumFor(track: Track): Album? = state.value.catalog?.takeIf { it.track(track.id) == track }?.albumFor(track)

    fun albumTracks(album: Album): List<Track>? = state.value.catalog?.members(album)

    fun trackArtwork(track: Track): CompanionArtworkRequest? {
        val pairing = pairingScope ?: return null
        val current = state.value
        if (current.isOffline || current.isLoading) return null
        // 播放会话恢复的曲目只有元数据；仍用当前清单的身份与版本解析封面。
        return current.catalog?.track(track.id)?.let { connection.artwork(it, pairing) }
    }

    fun albumArtwork(album: Album): CompanionArtworkRequest? =
        state.value.catalog?.artworkTrack(album)?.let(::trackArtwork)

    fun downloadTarget(album: Album, tracks: List<Track>): CompanionDownloadTarget? {
        val pairing = pairingScope ?: return null
        if (state.value.isLoading || state.value.isOffline || state.value.error != null) return null
        val sources = tracks.mapNotNull { track ->
            if (!state.value.contains(track) || track.sourceRevision == null) return@mapNotNull null
            connection.streamUrl(track.id)?.let { track to it }
        }
        return CompanionDownloadTarget(pairing, album, sources).takeIf { sources.isNotEmpty() && sources.size == tracks.size }
    }

    fun updateSearchQuery(value: String) {
        if (!active) return
        searchJob?.cancel()
        val current = state.value
        val needle = value.trim()
        val tracks = current.tracks
        _state.value = current.copy(search = SearchState(
            query = value,
            isSearching = needle.isNotEmpty() && (current.isLoading || tracks != null),
            isOfflineSearch = current.isOffline,
        ))
        if (needle.isEmpty() || tracks == null) return
        searchJob = scope.launch(dispatcher) {
            delay(LIBRARY_SEARCH_DEBOUNCE_MS)
            val matches = tracks.filter {
                it.title.contains(needle, ignoreCase = true) || it.artist.contains(needle, ignoreCase = true) ||
                    it.album.contains(needle, ignoreCase = true)
            }
            if (isActive) {
                val latest = state.value
                _state.value = latest.copy(search = latest.search.copy(
                    results = SearchResults(tracks = matches), isSearching = false,
                ))
            }
        }
    }

    override fun isPlayable(track: Track): Boolean = unplayableReason(track) == null

    override fun unplayableReason(track: Track): String? {
        val current = state.value
        if (isCompanionDownloadMediaId(track.id)) {
            return if (copies[track.id]?.savedTrack == track) null else "电脑曲库的下载暂不可播"
        }
        if (!current.contains(track)) return current.error?.message ?: "请从当前电脑曲库重新选择歌曲"
        return offlineUnplayableReason(track, current.downloadedTrackIds, current.isOffline)
    }

    fun playbackReportIdentity(track: Track): PlaybackReportIdentity? {
        val owner = pairingScope?.let(connection::playbackReportOwner) ?: return null
        val source = if (isCompanionDownloadMediaId(track.id)) {
            val saved = copies[track.id]?.track ?: return null
            // 副本不再对应电脑上的文件时仍可播，但不能给替换后的文件增加次数。
            state.value.catalog?.track(saved.id)?.takeIf { it.sourceRevision == saved.sourceRevision } ?: return null
        } else track
        return PlaybackReportIdentity(owner, source.id, source.sourceRevision)
    }

    fun streamUrl(track: Track): String? = if (!isPlayable(track)) null
        else copies[track.id]?.playbackUri ?: links[track.id]?.playbackUri ?: connection.streamUrl(track.id)
}
