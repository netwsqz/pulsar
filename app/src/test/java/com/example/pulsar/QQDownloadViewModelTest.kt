package com.example.pulsar

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.example.pulsar.data.qqdownload.QQDownloadPreferences
import com.example.pulsar.data.qqdownload.QQAlbumDto
import com.example.pulsar.data.qqdownload.QQAlbumSongDto
import com.example.pulsar.data.qqdownload.QQDownloadAlbumResponse
import com.example.pulsar.data.qqdownload.QQDownloadApi
import com.example.pulsar.data.qqdownload.QQDownloadError
import com.example.pulsar.data.qqdownload.QQDownloadResponse
import com.example.pulsar.data.qqdownload.QQDownloadSettings
import com.example.pulsar.data.qqdownload.QQHealthResponse
import com.example.pulsar.data.qqdownload.QQJobDto
import com.example.pulsar.data.qqdownload.QQLibraryHealth
import com.example.pulsar.data.qqdownload.QQSongDto
import kotlinx.coroutines.delay
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class QQDownloadViewModelTest {
    private val song = QQSongDto(
        title = "晴天", singer = "周杰伦", album = "叶惠美",
        songMid = "0039MnYb0qxYhV", availableQualities = listOf("flac", "320")
    )
    private val album = QQAlbumDto(
        albumMid = "000MkMni19ClKG", albumName = "叶惠美",
        singer = "周杰伦", songCount = 11
    )
    private val albumTracks = listOf(
        QQAlbumSongDto("000trackA1", "以父之名"),
        QQAlbumSongDto("000trackB2", "懦夫"),
        QQAlbumSongDto("000trackC3", "晴天")
    )

    @Test
    fun `restores saved service url and checks health`() = runTest {
        val preferences = FakePreferences(initialUrl = "http://192.168.1.10:8900")
        val api = FakeQQApi(health = QQHealthResponse(ok = true, ffmpegReady = true))

        val viewModel = createViewModel(preferences, api)
        advanceUntilIdle()

        assertEquals("http://192.168.1.10:8900", viewModel.state.value.service.serviceUrl)
        assertTrue(viewModel.state.value.service.serviceReachable)
        assertEquals(1, api.healthCalls)
    }

    @Test
    fun `电脑曲库试用沿用配对地址搜索 不覆盖旧 QQ 地址和文件操作密钥`() = runTest {
        val oldUrl = "http://192.168.1.10:8900"
        val pairedUrl = "http://192.168.1.20:8900"
        val preferences = FakePreferences(initialUrl = oldUrl, initialKey = "test-file-op-key")
        val api = FakeQQApi(songs = listOf(song))
        val requestedOrigins = mutableListOf<String>()
        val viewModel = QQDownloadViewModel(
            preferences,
            object : QQDownloadApiFactory {
                override fun create(baseUrl: String): QQDownloadApi {
                    requestedOrigins += baseUrl
                    return api
                }
            },
            StandardTestDispatcher(testScheduler),
            trialServiceUrl = pairedUrl,
        )

        // 配对恢复后，即使用户在读偏好期间就开始搜索，也会按当前词完成这次搜索。
        viewModel.updateSearchQuery("晴天")
        viewModel.autoFillServiceUrl("http://192.168.1.30:8096")
        advanceUntilIdle()

        assertEquals(listOf(pairedUrl), requestedOrigins)
        assertEquals(listOf("晴天"), api.searchQueries)
        assertEquals(listOf(song), viewModel.state.value.search.songs)
        assertEquals(oldUrl, preferences.savedUrl)
        assertEquals("test-file-op-key", preferences.savedKey)
        assertEquals("", viewModel.state.value.settings.fileOpsKey)
    }

    @get:Rule val temp = TemporaryFolder()

    @Test
    fun `试用文件操作密钥按电脑地址保存 不覆盖原有设置`() = runTest {
        val oldUrl = "http://192.168.1.10:8900"
        val pairedUrl = "http://192.168.1.20:8900"
        val preferences = QQDownloadPreferences(PreferenceDataStoreFactory.create(scope = backgroundScope) {
            temp.root.resolve("pulsar.preferences_pb")
        })
        preferences.saveServiceUrl(oldUrl)
        preferences.saveFileOpsKey("original-file-key")
        val api = FakeQQApi()
        fun viewModel(url: String) = QQDownloadViewModel(
            preferences,
            object : QQDownloadApiFactory { override fun create(baseUrl: String): QQDownloadApi = api },
            StandardTestDispatcher(testScheduler),
            trialServiceUrl = url,
        )
        val trial = viewModel(pairedUrl)
        advanceUntilIdle()
        assertEquals("", trial.state.value.settings.fileOpsKey)
        trial.updateFileOpsKeyInput(" paired-file-key ")
        trial.saveFileOpsKey()
        advanceUntilIdle()
        assertEquals("original-file-key", preferences.fileOpsKey())
        assertEquals(oldUrl, preferences.serviceUrl())

        val reopened = viewModel(pairedUrl)
        val oldComputer = viewModel(oldUrl)
        advanceUntilIdle()
        assertEquals("paired-file-key", reopened.state.value.settings.fileOpsKey)
        // 原设置的服务地址曾会自动跟随 Jellyfin 变化，不能靠地址推断旧密钥归属。
        assertEquals("", oldComputer.state.value.settings.fileOpsKey)
    }

    @Test
    fun `blank search query clears results without request`() = runTest {
        val preferences = FakePreferences(initialUrl = "http://192.168.1.10:8900")
        val api = FakeQQApi(songs = listOf(song))
        val viewModel = createViewModel(preferences, api)
        advanceUntilIdle()

        viewModel.updateSearchQuery("晴天")
        advanceTimeBy(300)
        advanceUntilIdle()
        viewModel.updateSearchQuery("")
        advanceUntilIdle()

        assertTrue(api.searchQueries.isEmpty() || api.searchQueries == listOf("晴天"))
        assertTrue(viewModel.state.value.search.songs.isEmpty())
        assertFalse(viewModel.state.value.search.isSearching)
    }

    @Test
    fun `search debounces and cancels stale request`() = runTest {
        val preferences = FakePreferences(initialUrl = "http://192.168.1.10:8900")
        val api = FakeQQApi(songs = listOf(song))
        val viewModel = createViewModel(preferences, api)
        advanceUntilIdle()

        viewModel.updateSearchQuery("old")
        advanceTimeBy(100)
        viewModel.updateSearchQuery("latest")
        advanceTimeBy(299)
        assertTrue(api.searchQueries.isEmpty())
        advanceTimeBy(1)
        advanceUntilIdle()

        assertEquals(listOf("latest"), api.searchQueries)
        assertEquals(listOf(song), viewModel.state.value.search.songs)
    }

    @Test
    fun `search without service url prompts setup`() = runTest {
        val api = FakeQQApi(songs = listOf(song))
        val viewModel = createViewModel(FakePreferences(), api)
        advanceUntilIdle()

        viewModel.updateSearchQuery("晴天")
        advanceTimeBy(300)
        advanceUntilIdle()

        assertTrue(api.searchQueries.isEmpty())
        assertNotNull(viewModel.state.value.search.error)
        // 搜索期失败只进分区内小字，不能同时弹一条动作反馈。
        assertNull(viewModel.state.value.download.actionMessage)
    }

    @Test
    fun `download song enqueues with preferred quality and starts polling`() = runTest {
        val preferences = FakePreferences(initialUrl = "http://192.168.1.10:8900")
        val api = FakeQQApi(
            jobs = listOf(QQJobDto("j1", "0039MnYb0qxYhV", "flac", "晴天", "done"))
        )
        val viewModel = createViewModel(preferences, api)
        advanceUntilIdle()

        viewModel.downloadSong(song)
        advanceUntilIdle()

        assertEquals("0039MnYb0qxYhV", api.downloadSongMids.single())
        assertEquals("flac", api.downloadQualities.single())
        assertEquals(1, viewModel.state.value.download.jobs.size)
    }

    @Test
    fun `download song falls back to available quality`() = runTest {
        val preferences = FakePreferences(initialUrl = "http://192.168.1.10:8900")
        val api = FakeQQApi()
        val viewModel = createViewModel(preferences, api)
        advanceUntilIdle()

        // 用户偏好 hires，但音源只有 320/128 → 降级到 320
        viewModel.downloadSong(song.copy(availableQualities = listOf("320", "128")))
        advanceUntilIdle()

        assertEquals("320", api.downloadQualities.single())
    }

    @Test
    fun `download album enqueues and polls until done`() = runTest {
        val preferences = FakePreferences(initialUrl = "http://192.168.1.10:8900")
        val api = FakeQQApi(albumCount = 11)
        val viewModel = createViewModel(preferences, api)
        advanceUntilIdle()

        viewModel.downloadAlbum(album)
        advanceUntilIdle()

        assertEquals("000MkMni19ClKG", api.downloadAlbumMids.single())
        assertFalse(viewModel.state.value.download.isEnqueuingAlbum)
        assertTrue(api.jobsCalls >= 1)
    }

    @Test
    fun `credential expired shows banner and retry recovers`() = runTest {
        val preferences = FakePreferences(initialUrl = "http://192.168.1.10:8900")
        val api = FakeQQApi(songs = listOf(song))
        val viewModel = createViewModel(preferences, api)
        advanceUntilIdle()

        api.searchError = QQDownloadError.CredentialExpired("过期")
        viewModel.updateSearchQuery("晴天")
        advanceTimeBy(300)
        advanceUntilIdle()

        assertTrue(viewModel.state.value.service.credentialExpired)
        assertTrue(viewModel.state.value.search.error!!.contains("凭证"))

        viewModel.retryCredential()
        advanceUntilIdle()

        assertFalse(viewModel.state.value.service.credentialExpired)
        assertTrue(api.retryCredentialCalls >= 1)
    }

    @Test
    fun `manual credential refresh succeeds and shows feedback`() = runTest {
        val preferences = FakePreferences(initialUrl = "http://192.168.1.10:8900")
        val api = FakeQQApi(health = QQHealthResponse(ok = true, ffmpegReady = true))
        val viewModel = createViewModel(preferences, api)
        advanceUntilIdle()

        viewModel.refreshCredential()
        advanceUntilIdle()

        assertEquals(1, api.retryCredentialCalls)
        assertFalse(viewModel.state.value.service.credentialExpired)
        assertTrue(viewModel.state.value.service.credentialMessage!!.contains("已刷新"))
    }

    @Test
    fun `manual credential refresh failure does not flag expired`() = runTest {
        // 提取不到新凭证 ≠ 当前凭证过期（常见：电脑上没开 QQ 音乐客户端），
        // 手动刷新失败不该点亮过期横幅，只提示原因。
        val preferences = FakePreferences(initialUrl = "http://192.168.1.10:8900")
        val api = FakeQQApi(
            health = QQHealthResponse(ok = true, ffmpegReady = true),
            retryCredentialError = QQDownloadError.CredentialExpired("提取失败: QQ 音乐客户端未运行")
        )
        val viewModel = createViewModel(preferences, api)
        advanceUntilIdle()

        viewModel.refreshCredential()
        advanceUntilIdle()

        assertFalse(viewModel.state.value.service.credentialExpired)
        assertTrue(viewModel.state.value.download.actionMessage!!.contains("QQ 音乐客户端"))
    }

    @Test
    fun `unreachable service shows connect hint`() = runTest {
        val preferences = FakePreferences(initialUrl = "http://192.168.1.10:8900")
        val api = FakeQQApi(healthError = QQDownloadError.ServiceUnreachable(IllegalStateException()))
        val viewModel = createViewModel(preferences, api)
        advanceUntilIdle()

        assertFalse(viewModel.state.value.service.serviceReachable)
        assertTrue(viewModel.state.value.search.error!!.contains("连不上"))
    }

    @Test
    fun `polling stops when no active jobs remain`() = runTest {
        val preferences = FakePreferences(initialUrl = "http://192.168.1.10:8900")
        val api = FakeQQApi(
            jobs = listOf(QQJobDto("j1", "0039MnYb0qxYhV", "flac", null, "done"))
        )
        val viewModel = createViewModel(preferences, api)
        advanceUntilIdle()
        val callsBefore = api.jobsCalls

        viewModel.downloadSong(song)
        advanceUntilIdle()

        // 首轮 jobs 就没有活跃任务 → 轮询立即退出，不会周期性再拉
        assertEquals(callsBefore + 1, api.jobsCalls)
        advanceTimeBy(10_000)
        advanceUntilIdle()
        assertEquals(callsBefore + 1, api.jobsCalls)
    }

    @Test
    fun `polling continues while jobs active then stops`() = runTest {
        val preferences = FakePreferences(initialUrl = "http://192.168.1.10:8900")
        val api = FakeQQApi(
            jobs = listOf(QQJobDto("j1", "0039MnYb0qxYhV", "flac", null, "running"))
        )
        val viewModel = createViewModel(preferences, api)
        advanceUntilIdle()

        viewModel.downloadSong(song)
        // 注意：任务一直 running 时轮询无限继续，advanceUntilIdle 会永远打转，
        // 所以这里用有界的 advanceTimeBy 推进固定轮次。
        advanceTimeBy(1)
        val callsAfterFirst = api.jobsCalls
        assertTrue(callsAfterFirst >= 1)

        advanceTimeBy(2_000)
        assertTrue(api.jobsCalls > callsAfterFirst)

        // 任务完成后轮询退出
        api.jobs = listOf(QQJobDto("j1", "0039MnYb0qxYhV", "flac", null, "done"))
        advanceTimeBy(2_000)
        val callsAfterDone = api.jobsCalls
        advanceTimeBy(10_000)
        assertEquals(callsAfterDone, api.jobsCalls)
    }

    @Test
    fun `open album picker loads tracks with nothing selected`() = runTest {
        val preferences = FakePreferences(initialUrl = "http://192.168.1.10:8900")
        val api = FakeQQApi(albumTracks = albumTracks)
        val viewModel = createViewModel(preferences, api)
        advanceUntilIdle()

        viewModel.openAlbumPicker(album)
        advanceUntilIdle()

        val picker = viewModel.state.value.download.albumPicker!!
        assertEquals("000MkMni19ClKG", picker.albumMid)
        assertEquals("叶惠美", picker.albumName)
        assertFalse(picker.isLoading)
        assertEquals(albumTracks, picker.tracks)
        // 默认全不选：整张下载有专门入口，这个弹窗就是用来选部分的
        assertTrue(picker.selectedMids.isEmpty())
    }

    @Test
    fun `toggle selects and deselects a track`() = runTest {
        val preferences = FakePreferences(initialUrl = "http://192.168.1.10:8900")
        val api = FakeQQApi(albumTracks = albumTracks)
        val viewModel = createViewModel(preferences, api)
        advanceUntilIdle()
        viewModel.openAlbumPicker(album)
        advanceUntilIdle()

        viewModel.toggleAlbumTrack("000trackB2")
        viewModel.toggleAlbumTrack("000trackC3")
        assertEquals(setOf("000trackB2", "000trackC3"), viewModel.state.value.download.albumPicker!!.selectedMids)

        viewModel.toggleAlbumTrack("000trackB2")
        assertEquals(setOf("000trackC3"), viewModel.state.value.download.albumPicker!!.selectedMids)
    }

    @Test
    fun `select all and clear selection`() = runTest {
        val preferences = FakePreferences(initialUrl = "http://192.168.1.10:8900")
        val api = FakeQQApi(albumTracks = albumTracks)
        val viewModel = createViewModel(preferences, api)
        advanceUntilIdle()
        viewModel.openAlbumPicker(album)
        advanceUntilIdle()

        viewModel.selectAllAlbumTracks()
        assertEquals(setOf("000trackA1", "000trackB2", "000trackC3"), viewModel.state.value.download.albumPicker!!.selectedMids)

        viewModel.clearAlbumSelection()
        assertTrue(viewModel.state.value.download.albumPicker!!.selectedMids.isEmpty())
    }

    @Test
    fun `confirm downloads only selected tracks and closes picker`() = runTest {
        val preferences = FakePreferences(initialUrl = "http://192.168.1.10:8900")
        val api = FakeQQApi(albumTracks = albumTracks, albumCount = 2)
        val viewModel = createViewModel(preferences, api)
        advanceUntilIdle()
        viewModel.openAlbumPicker(album)
        advanceUntilIdle()

        viewModel.toggleAlbumTrack("000trackA1")
        viewModel.toggleAlbumTrack("000trackC3")
        viewModel.confirmAlbumDownload()
        advanceUntilIdle()

        assertEquals(listOf("000MkMni19ClKG"), api.downloadAlbumMids)
        assertEquals(listOf(listOf("000trackA1", "000trackC3")), api.downloadAlbumSelections)
        assertNull(viewModel.state.value.download.albumPicker)
        assertFalse(viewModel.state.value.download.isEnqueuingAlbum)
        assertTrue(api.jobsCalls >= 1)
    }

    @Test
    fun `confirm failure keeps picker open with selection`() = runTest {
        // 选了半天不能白选：入队失败要保留弹窗与勾选，修好问题（如刷新凭证）可直接再点。
        val preferences = FakePreferences(initialUrl = "http://192.168.1.10:8900")
        val api = FakeQQApi(
            albumTracks = albumTracks,
            enqueueAlbumError = QQDownloadError.CredentialExpired("过期")
        )
        val viewModel = createViewModel(preferences, api)
        advanceUntilIdle()
        viewModel.openAlbumPicker(album)
        advanceUntilIdle()

        viewModel.toggleAlbumTrack("000trackB2")
        viewModel.confirmAlbumDownload()
        advanceUntilIdle()

        val picker = viewModel.state.value.download.albumPicker!!
        assertEquals(setOf("000trackB2"), picker.selectedMids)
        assertFalse(viewModel.state.value.download.isEnqueuingAlbum)
        assertTrue(picker.errorMessage!!.contains("凭证"))
    }

    @Test
    fun `dismissing picker drops in-flight track list`() = runTest {
        val preferences = FakePreferences(initialUrl = "http://192.168.1.10:8900")
        val api = FakeQQApi(albumTracks = albumTracks)
        val viewModel = createViewModel(preferences, api)
        advanceUntilIdle()

        viewModel.openAlbumPicker(album)
        viewModel.dismissAlbumPicker()
        advanceUntilIdle()

        // 关掉弹窗后到达的曲目列表必须被丢弃，否则会凭空弹回来
        assertNull(viewModel.state.value.download.albumPicker)
    }

    @Test
    fun `track load failure keeps picker open for retry`() = runTest {
        val preferences = FakePreferences(initialUrl = "http://192.168.1.10:8900")
        val api = FakeQQApi(
            albumTracks = albumTracks,
            albumSongsError = QQDownloadError.ServiceUnreachable(IllegalStateException())
        )
        val viewModel = createViewModel(preferences, api)
        advanceUntilIdle()

        viewModel.openAlbumPicker(album)
        advanceUntilIdle()

        assertFalse(viewModel.state.value.download.albumPicker!!.isLoading)
        assertTrue(viewModel.state.value.download.albumPicker!!.tracks.isEmpty())
        assertTrue(viewModel.state.value.download.albumPicker!!.errorMessage!!.contains("连不上"))

        api.albumSongsError = null
        viewModel.retryAlbumTracks()
        advanceUntilIdle()

        assertEquals(albumTracks, viewModel.state.value.download.albumPicker!!.tracks)
        assertNull(viewModel.state.value.download.albumPicker!!.errorMessage)
    }

    @Test
    fun `whole album download sends no selection`() = runTest {
        val preferences = FakePreferences(initialUrl = "http://192.168.1.10:8900")
        val api = FakeQQApi(albumCount = 11)
        val viewModel = createViewModel(preferences, api)
        advanceUntilIdle()

        viewModel.downloadAlbum(album)
        advanceUntilIdle()

        assertEquals(listOf(null), api.downloadAlbumSelections)
    }

    @Test
    fun `partial album enqueue warns about tracks no longer in the album`() = runTest {
        // 服务端只入队「确实还在这张专辑里」的曲目。勾了 2 首只下 1 首还一声不吭，
        // 用户会在任务列表里对着少掉的那首发懵。
        val preferences = FakePreferences(initialUrl = "http://192.168.1.10:8900")
        val api = FakeQQApi(albumTracks = albumTracks, albumCount = 1)
        val viewModel = createViewModel(preferences, api)
        advanceUntilIdle()
        viewModel.openAlbumPicker(album)
        advanceUntilIdle()

        viewModel.toggleAlbumTrack("000trackA1")
        viewModel.toggleAlbumTrack("000trackB2")
        viewModel.confirmAlbumDownload()
        advanceUntilIdle()

        assertNull(viewModel.state.value.download.albumPicker)
        assertTrue(viewModel.state.value.download.actionMessage!!.contains("1 首"))
    }

    @Test
    fun `full album enqueue reports no missing tracks`() = runTest {
        val preferences = FakePreferences(initialUrl = "http://192.168.1.10:8900")
        val api = FakeQQApi(albumTracks = albumTracks, albumCount = 2)
        val viewModel = createViewModel(preferences, api)
        advanceUntilIdle()
        viewModel.openAlbumPicker(album)
        advanceUntilIdle()

        viewModel.toggleAlbumTrack("000trackA1")
        viewModel.toggleAlbumTrack("000trackB2")
        viewModel.confirmAlbumDownload()
        advanceUntilIdle()

        assertNull(viewModel.state.value.download.actionMessage)
    }

    @Test
    fun `confirm with empty selection sends no request`() = runTest {
        val preferences = FakePreferences(initialUrl = "http://192.168.1.10:8900")
        val api = FakeQQApi(albumTracks = albumTracks)
        val viewModel = createViewModel(preferences, api)
        advanceUntilIdle()
        viewModel.openAlbumPicker(album)
        advanceUntilIdle()

        viewModel.confirmAlbumDownload()
        advanceUntilIdle()

        assertTrue(api.downloadAlbumMids.isEmpty())
        assertNotNull(viewModel.state.value.download.albumPicker)
    }

    @Test
    fun `switching album while loading drops the previous list`() = runTest {
        // 专辑 A 的列表还在路上就打开了专辑 B：A 的迟到结果不能写进 B 的列表。
        val preferences = FakePreferences(initialUrl = "http://192.168.1.10:8900")
        val api = FakeQQApi(albumTracks = albumTracks)
        val viewModel = createViewModel(preferences, api)
        advanceUntilIdle()

        viewModel.openAlbumPicker(album)
        viewModel.openAlbumPicker(album.copy(albumMid = "000OtherAlbum", albumName = "七里香"))
        advanceUntilIdle()

        val picker = viewModel.state.value.download.albumPicker!!
        assertEquals("000OtherAlbum", picker.albumMid)
        assertFalse(picker.isLoading)
        assertEquals(albumTracks, picker.tracks)
    }

    @Test
    fun `credential retry reloads an open picker that had no tracks`() = runTest {
        // 弹窗里的「重试提取凭证」成功后要自动把曲目拉回来，否则用户对着空列表
        // 还得自己猜要不要点「重新获取曲目」。
        val preferences = FakePreferences(initialUrl = "http://192.168.1.10:8900")
        val api = FakeQQApi(
            albumTracks = albumTracks,
            albumSongsError = QQDownloadError.CredentialExpired("过期")
        )
        val viewModel = createViewModel(preferences, api)
        advanceUntilIdle()
        viewModel.openAlbumPicker(album)
        advanceUntilIdle()
        assertTrue(viewModel.state.value.service.credentialExpired)

        api.albumSongsError = null
        viewModel.retryCredential()
        advanceUntilIdle()

        assertFalse(viewModel.state.value.service.credentialExpired)
        assertEquals(albumTracks, viewModel.state.value.download.albumPicker!!.tracks)
    }

    // ── 工单 03：搜索行看得见 + 能强制下载 ──────────────────────────

    @Test
    fun `search results merge in-library and downloading marks into global sets`() = runTest {
        // 标记不能挂在单曲对象上（搜索结果整批替换就丢），必须并入以 song_mid 为键的全局集合。
        val preferences = FakePreferences(initialUrl = "http://192.168.1.10:8900")
        val api = FakeQQApi(
            songs = listOf(
                song.copy(inLibrary = true),
                song.copy(songMid = "000DownMid", title = "七里香", downloading = true)
            )
        )
        val viewModel = createViewModel(preferences, api)
        advanceUntilIdle()

        viewModel.updateSearchQuery("晴天")
        advanceTimeBy(300)
        advanceUntilIdle()

        assertTrue(viewModel.state.value.download.inLibraryMids.contains("0039MnYb0qxYhV"))
        assertTrue(viewModel.state.value.download.activeDownloadingMids.contains("000DownMid"))
    }

    @Test
    fun `unreachable service keeps every song tappable`() = runTest {
        // 判定不出来一律按「没有」：服务不可达时集合必须为空，所有歌照常可点。
        val preferences = FakePreferences(initialUrl = "http://192.168.1.10:8900")
        val api = FakeQQApi(
            songs = listOf(song),
            searchError = QQDownloadError.ServiceUnreachable(IllegalStateException())
        )
        val viewModel = createViewModel(preferences, api)
        advanceUntilIdle()

        viewModel.updateSearchQuery("晴天")
        advanceTimeBy(300)
        advanceUntilIdle()

        assertTrue(viewModel.state.value.download.inLibraryMids.isEmpty())
        assertTrue(viewModel.state.value.download.activeDownloadingMids.isEmpty())
    }

    @Test
    fun `download song passes singer as artist for server-side dedup`() = runTest {
        // 服务端判定「已在库」必须同时有歌名和歌手：App 不传 artist，服务端那层挡重复等于没接上。
        val preferences = FakePreferences(initialUrl = "http://192.168.1.10:8900")
        val api = FakeQQApi()
        val viewModel = createViewModel(preferences, api)
        advanceUntilIdle()

        viewModel.downloadSong(song)
        advanceUntilIdle()

        assertEquals(listOf("周杰伦"), api.downloadArtists)
        assertEquals(listOf("晴天"), api.downloadTitles)
        assertFalse(api.downloadForces.single())
    }

    @Test
    fun `skipped response marks song in library without error`() = runTest {
        // 服务端回「已跳过」= 已在库，不是错误：静默并入已在库集合让行变灰。
        val preferences = FakePreferences(initialUrl = "http://192.168.1.10:8900")
        val api = FakeQQApi(
            health = QQHealthResponse(ok = true, ffmpegReady = true),
            enqueueDownloadResult = QQDownloadResponse(jobId = "", skipped = true)
        )
        val viewModel = createViewModel(preferences, api)
        advanceUntilIdle()

        viewModel.downloadSong(song)
        advanceUntilIdle()

        assertTrue(viewModel.state.value.download.inLibraryMids.contains(song.songMid))
        assertNull(viewModel.state.value.download.actionMessage)
        assertEquals(0, api.jobsCalls)
    }

    @Test
    fun `redownload prompt confirms with force and dismisses without request`() = runTest {
        val preferences = FakePreferences(initialUrl = "http://192.168.1.10:8900")
        val api = FakeQQApi()
        val viewModel = createViewModel(preferences, api)
        advanceUntilIdle()

        viewModel.requestRedownload(song)
        assertEquals(song, viewModel.state.value.download.redownloadPrompt)

        viewModel.dismissRedownload()
        assertNull(viewModel.state.value.download.redownloadPrompt)
        assertTrue(api.downloadSongMids.isEmpty())

        viewModel.requestRedownload(song)
        viewModel.confirmRedownload()
        advanceUntilIdle()

        assertTrue(api.downloadForces.single())
        assertNull(viewModel.state.value.download.redownloadPrompt)
    }

    @Test
    fun `job completion marks mid in library and drops downloading tag`() = runTest {
        // 轮询看到 mid 变 done：立刻并入已在库（零额外请求），下载中标记同时消失。
        val preferences = FakePreferences(initialUrl = "http://192.168.1.10:8900")
        val api = FakeQQApi(jobs = listOf(QQJobDto("j1", song.songMid, "flac", "晴天", "running")))
        val viewModel = createViewModel(preferences, api)
        advanceUntilIdle()

        viewModel.downloadSong(song)
        advanceTimeBy(1)
        assertTrue(viewModel.state.value.download.activeDownloadingMids.contains(song.songMid))

        api.jobs = listOf(QQJobDto("j1", song.songMid, "flac", "晴天", "done"))
        advanceTimeBy(2_000)

        assertTrue(viewModel.state.value.download.inLibraryMids.contains(song.songMid))
        assertFalse(viewModel.state.value.download.activeDownloadingMids.contains(song.songMid))
    }

    @Test
    fun `health scanning then ready updates library state`() = runTest {
        // 服务刚启动还在扫曲库：显示扫描中；扫完（3 秒重查）后显示目录与歌曲数。
        val preferences = FakePreferences(initialUrl = "http://192.168.1.10:8900")
        val scanning = QQHealthResponse(
            ok = true, ffmpegReady = true,
            library = QQLibraryHealth(root = "E:\\file\\Te_Music", ready = false, count = 0)
        )
        val ready = scanning.copy(library = QQLibraryHealth(root = "E:\\file\\Te_Music", ready = true, count = 596))
        val api = FakeQQApi(healthSequence = listOf(scanning, ready))
        val viewModel = createViewModel(preferences, api)

        advanceTimeBy(100)
        assertFalse(viewModel.state.value.service.libraryReady)
        assertEquals("E:\\file\\Te_Music", viewModel.state.value.service.libraryRoot)

        advanceTimeBy(5_000)
        assertTrue(viewModel.state.value.service.libraryReady)
        assertEquals(596, viewModel.state.value.service.libraryCount)
    }

    // ── 工单 04：选曲弹窗与整张下载 ──────────────────────────────

    @Test
    fun `album picker merges marks so select all only picks undownloaded`() = runTest {
        // 「全选未下载」：已在库/下载中的不勾；手动勾过的保留。
        val preferences = FakePreferences(initialUrl = "http://192.168.1.10:8900")
        val api = FakeQQApi(
            albumTracks = listOf(
                QQAlbumSongDto("000trackA1", "以父之名"),
                QQAlbumSongDto("000trackB2", "懦夫", inLibrary = true),
                QQAlbumSongDto("000trackC3", "晴天", downloading = true)
            )
        )
        val viewModel = createViewModel(preferences, api)
        advanceUntilIdle()
        viewModel.openAlbumPicker(album)
        advanceUntilIdle()

        assertTrue(viewModel.state.value.download.inLibraryMids.contains("000trackB2"))
        viewModel.selectAllAlbumTracks()

        assertEquals(setOf("000trackA1"), viewModel.state.value.download.albumPicker!!.selectedMids)
    }

    @Test
    fun `picker toggle ignores downloading tracks`() = runTest {
        // 正在下载还勾它没意义：点了也不勾上。
        val preferences = FakePreferences(initialUrl = "http://192.168.1.10:8900")
        val api = FakeQQApi(albumTracks = listOf(QQAlbumSongDto("000trackC3", "晴天", downloading = true)))
        val viewModel = createViewModel(preferences, api)
        advanceUntilIdle()
        viewModel.openAlbumPicker(album)
        advanceUntilIdle()

        viewModel.toggleAlbumTrack("000trackC3")

        assertTrue(viewModel.state.value.download.albumPicker!!.selectedMids.isEmpty())
    }

    @Test
    fun `picker manually checked in-library track is sent explicitly`() = runTest {
        // 勾选本身就是强制：已在库的曲目手动勾上照下，显式 song_mids 服务端不跳过。
        val preferences = FakePreferences(initialUrl = "http://192.168.1.10:8900")
        val api = FakeQQApi(
            albumTracks = listOf(
                QQAlbumSongDto("000trackA1", "以父之名"),
                QQAlbumSongDto("000trackB2", "懦夫", inLibrary = true)
            ),
            albumCount = 2
        )
        val viewModel = createViewModel(preferences, api)
        advanceUntilIdle()
        viewModel.openAlbumPicker(album)
        advanceUntilIdle()

        viewModel.toggleAlbumTrack("000trackB2")
        viewModel.confirmAlbumDownload()
        advanceUntilIdle()

        assertEquals(listOf(listOf("000trackB2")), api.downloadAlbumSelections)
        assertNull(viewModel.state.value.download.albumPicker)
    }

    @Test
    fun `picker summary counts in-library tracks`() {
        val tracks = listOf(
            QQAlbumSongDto("a", "甲"),
            QQAlbumSongDto("b", "乙", inLibrary = true),
            QQAlbumSongDto("c", "丙", inLibrary = true)
        )

        assertEquals("共 3 首 · 已有 2 首", albumPickerSummary(tracks, setOf("b", "c")))
    }

    @Test
    fun `whole album download reports skipped count`() = runTest {
        // 整张下载跳过已在库的曲目：必须说出来，不然像按钮坏了。
        val preferences = FakePreferences(initialUrl = "http://192.168.1.10:8900")
        val api = FakeQQApi(albumCount = 3, albumSkippedCount = 8)
        val viewModel = createViewModel(preferences, api)
        advanceUntilIdle()

        viewModel.downloadAlbum(album)
        advanceUntilIdle()

        assertTrue(viewModel.state.value.download.actionMessage!!.contains("已跳过 8 首"))
        assertTrue(api.jobsCalls >= 1)
    }

    @Test
    fun `whole album already in library reports nothing new downloaded`() = runTest {
        val preferences = FakePreferences(initialUrl = "http://192.168.1.10:8900")
        val api = FakeQQApi(albumCount = 0, albumSkippedCount = 11)
        val viewModel = createViewModel(preferences, api)
        advanceUntilIdle()

        viewModel.downloadAlbum(album)
        advanceUntilIdle()

        assertTrue(viewModel.state.value.download.actionMessage!!.contains("11"))
        assertFalse(viewModel.state.value.download.isEnqueuingAlbum)
    }

    @Test
    fun `文件操作密钥启动时载入，保存时写进偏好`() = runTest {
        val preferences = FakePreferences(initialUrl = "http://192.168.1.10:8900", initialKey = "old-key")
        val viewModel = createViewModel(preferences, FakeQQApi())
        advanceUntilIdle()

        assertEquals("old-key", viewModel.state.value.settings.fileOpsKey)

        viewModel.updateFileOpsKeyInput("new-key")
        viewModel.saveFileOpsKey()
        advanceUntilIdle()

        assertEquals("new-key", preferences.savedKey)
        assertEquals("new-key", viewModel.state.value.settings.fileOpsKey)
    }

    // ===== 服务地址自动填充（来自 Jellyfin 服务器地址，端口固定 8900）=====

    @Test
    fun `自动填充取 Jellyfin 主机加 8900 端口`() = runTest {
        val preferences = FakePreferences()
        val viewModel = createViewModel(preferences, FakeQQApi())

        viewModel.autoFillServiceUrl("http://192.168.1.5:8096")
        advanceUntilIdle()

        assertEquals("http://192.168.1.5:8900", preferences.savedUrl)
        assertEquals("http://192.168.1.5:8900", viewModel.state.value.service.serviceUrl)
    }

    @Test
    fun `自动填充同时连接服务并探活`() = runTest {
        val preferences = FakePreferences()
        val api = FakeQQApi(health = QQHealthResponse(ok = true, ffmpegReady = true))
        val viewModel = createViewModel(preferences, api)

        viewModel.autoFillServiceUrl("http://192.168.1.5:8096")
        advanceUntilIdle()

        assertTrue(viewModel.state.value.service.serviceReachable)
        assertEquals(1, api.healthCalls)
    }

    @Test
    fun `自动填充空白地址不动现有配置`() = runTest {
        val preferences = FakePreferences(initialUrl = "http://192.168.1.10:8900")
        val viewModel = createViewModel(preferences, FakeQQApi())
        advanceUntilIdle()

        viewModel.autoFillServiceUrl("   ")
        advanceUntilIdle()

        assertEquals("http://192.168.1.10:8900", preferences.savedUrl)
        assertEquals("http://192.168.1.10:8900", viewModel.state.value.service.serviceUrl)
    }

    // ── 工单 01：搜索期失败与动作反馈分开 ──────────────────────────

    @Test
    fun `search failure writes search field only and leaves action feedback empty`() = runTest {
        // 搜索页把曲库结果和 QQ 分区画在一起：QQ 搜挂了只能降级成分区内小字，
        // 绝不能写进动作反馈（那是 Snackbar 的路子），更不能盖住曲库结果。
        val preferences = FakePreferences(initialUrl = "http://192.168.1.10:8900")
        val api = FakeQQApi(
            songs = listOf(song),
            searchError = QQDownloadError.ServiceUnreachable(IllegalStateException())
        )
        val viewModel = createViewModel(preferences, api)
        advanceUntilIdle()

        viewModel.updateSearchQuery("晴天")
        advanceTimeBy(300)
        advanceUntilIdle()

        assertTrue(viewModel.state.value.search.error!!.contains("连不上"))
        assertNull(viewModel.state.value.download.actionMessage)
        assertFalse(viewModel.state.value.service.serviceReachable)
        assertFalse(viewModel.state.value.search.isSearching)
    }

    @Test
    fun `download action failure writes action feedback not search field`() = runTest {
        // 下载动作的失败（这里：音质不可用）走 Snackbar，不能赖在搜索结果里。
        val preferences = FakePreferences(initialUrl = "http://192.168.1.10:8900")
        val api = FakeQQApi(health = QQHealthResponse(ok = true, ffmpegReady = true))
        val viewModel = createViewModel(preferences, api)
        advanceUntilIdle()

        viewModel.downloadSong(song.copy(availableQualities = emptyList()))
        advanceUntilIdle()

        assertTrue(viewModel.state.value.download.actionMessage!!.contains("音质"))
        assertNull(viewModel.state.value.search.error)
    }

    @Test
    fun `new search clears the previous search failure`() = runTest {
        val preferences = FakePreferences(initialUrl = "http://192.168.1.10:8900")
        val api = FakeQQApi(
            songs = listOf(song),
            searchError = QQDownloadError.ServiceUnreachable(IllegalStateException())
        )
        val viewModel = createViewModel(preferences, api)
        advanceUntilIdle()
        viewModel.updateSearchQuery("晴天")
        advanceTimeBy(300)
        advanceUntilIdle()
        assertNotNull(viewModel.state.value.search.error)

        api.searchError = null
        viewModel.updateSearchQuery("七里香")
        advanceTimeBy(300)
        advanceUntilIdle()

        assertNull(viewModel.state.value.search.error)
    }

    @Test
    fun `retry search re-runs the query and clears the error`() = runTest {
        // 分区里那行「连不上 + 重试」：重试要真的重搜，不能只是把错误文案清掉。
        val preferences = FakePreferences(initialUrl = "http://192.168.1.10:8900")
        val api = FakeQQApi(
            health = QQHealthResponse(ok = true, ffmpegReady = true),
            songs = listOf(song),
            searchError = QQDownloadError.ServiceUnreachable(IllegalStateException())
        )
        val viewModel = createViewModel(preferences, api)
        advanceUntilIdle()

        viewModel.updateSearchQuery("晴天")
        advanceTimeBy(300)
        advanceUntilIdle()
        assertEquals(listOf("晴天"), api.searchQueries)
        assertNotNull(viewModel.state.value.search.error)

        api.searchError = null
        viewModel.retrySearch()
        advanceTimeBy(300)
        advanceUntilIdle()

        assertEquals(listOf("晴天", "晴天"), api.searchQueries)
        assertNull(viewModel.state.value.search.error)
        assertEquals(listOf(song), viewModel.state.value.search.songs)
    }

    @Test
    fun `credential retry clears the search error and re-runs the search`() = runTest {
        val preferences = FakePreferences(initialUrl = "http://192.168.1.10:8900")
        val api = FakeQQApi(
            health = QQHealthResponse(ok = true, ffmpegReady = true),
            songs = listOf(song),
            searchError = QQDownloadError.CredentialExpired("过期")
        )
        val viewModel = createViewModel(preferences, api)
        advanceUntilIdle()
        viewModel.updateSearchQuery("晴天")
        advanceTimeBy(300)
        advanceUntilIdle()
        assertTrue(viewModel.state.value.service.credentialExpired)
        val queriesBefore = api.searchQueries.toList()

        viewModel.retryCredential()
        advanceTimeBy(300)
        advanceUntilIdle()

        assertFalse(viewModel.state.value.service.credentialExpired)
        assertNull(viewModel.state.value.search.error)
        assertEquals(queriesBefore + "晴天", api.searchQueries)
    }

    @Test
    fun `dismissing action feedback clears it`() = runTest {
        val preferences = FakePreferences(initialUrl = "http://192.168.1.10:8900")
        val viewModel = createViewModel(preferences, FakeQQApi())
        advanceUntilIdle()

        viewModel.downloadSong(song.copy(availableQualities = emptyList()))
        advanceUntilIdle()
        assertNotNull(viewModel.state.value.download.actionMessage)

        viewModel.dismissActionMessage()
        assertNull(viewModel.state.value.download.actionMessage)
    }

    // ── 换服务地址（#31）：上一条服务看到的东西全部作废 ──────────────

    @Test
    fun `switching to another service address drops the previous service data`() = runTest {
        val preferences = FakePreferences(initialUrl = "http://192.168.1.10:8900", initialQuality = "320")
        val api = FakeQQApi(
            health = QQHealthResponse(ok = true, ffmpegReady = true),
            songs = listOf(song.copy(inLibrary = true, downloading = true)),
            albums = listOf(album),
            jobs = listOf(QQJobDto("j1", song.songMid, "flac", "晴天", "done"))
        )
        val viewModel = createViewModel(preferences, api)
        advanceUntilIdle()

        viewModel.updateSearchQuery("晴天")
        advanceTimeBy(300)
        advanceUntilIdle()
        viewModel.openAlbumPicker(album)
        advanceUntilIdle()
        viewModel.refreshJobs()
        advanceUntilIdle()
        assertTrue(viewModel.state.value.download.inLibraryMids.isNotEmpty())
        assertNotNull(viewModel.state.value.download.albumPicker)
        assertEquals(1, viewModel.state.value.download.jobs.size)

        // 换了一台电脑上的导入服务：搜索结果、任务、已入库标记、弹窗都属于上一条服务。
        viewModel.autoFillServiceUrl("http://192.168.1.99")
        advanceUntilIdle()

        assertEquals("http://192.168.1.99:8900", viewModel.state.value.service.serviceUrl)
        assertTrue(viewModel.state.value.search.songs.isEmpty())
        assertTrue(viewModel.state.value.search.albums.isEmpty())
        assertTrue(viewModel.state.value.download.inLibraryMids.isEmpty())
        assertTrue(viewModel.state.value.download.activeDownloadingMids.isEmpty())
        assertTrue(viewModel.state.value.download.jobs.isEmpty())
        assertNull(viewModel.state.value.download.albumPicker)
        // 用户偏好不随换服务丢；新服务的探活结果照常落盘。
        assertEquals("320", viewModel.state.value.settings.quality)
        assertTrue(viewModel.state.value.service.serviceReachable)
    }

    @Test
    fun `the same service address keeps the search results`() = runTest {
        val preferences = FakePreferences(initialUrl = "http://192.168.1.10:8900")
        val api = FakeQQApi(
            health = QQHealthResponse(ok = true, ffmpegReady = true),
            songs = listOf(song)
        )
        val viewModel = createViewModel(preferences, api)
        advanceUntilIdle()
        viewModel.updateSearchQuery("晴天")
        advanceTimeBy(300)
        advanceUntilIdle()

        // 端口不同但主机相同 → 算出的地址一样，不是换服务：列表不该清空闪一下。
        viewModel.autoFillServiceUrl("http://192.168.1.10:1234")
        advanceUntilIdle()

        assertEquals("http://192.168.1.10:8900", viewModel.state.value.service.serviceUrl)
        assertEquals(listOf(song), viewModel.state.value.search.songs)
    }

    @Test
    fun `in-flight work from the previous service never writes back after switching`() = runTest {
        // 清状态只清「已经落地的值」；还在路上的搜索 / 轮询握着旧 api，代次不拦住就会
        // 把上一条服务的结果写回来（#31 审查发现的缺口）。这里让两个请求都挂在半路。
        val preferences = FakePreferences(initialUrl = "http://192.168.1.10:8900")
        val api = FakeQQApi(
            health = QQHealthResponse(ok = true, ffmpegReady = true),
            songs = listOf(song),
            // done：轮询收到这一轮就收工。用 running 会让轮询一直转，
            // 断言失败时还会把测试卡在 advanceUntilIdle 里（虚拟时间活锁）。
            jobs = listOf(QQJobDto("j1", song.songMid, "flac", "晴天", "done")),
            searchDelayMs = 5_000,
            jobsDelayMs = 5_000
        )
        val viewModel = createViewModel(preferences, api)
        advanceUntilIdle()

        viewModel.updateSearchQuery("晴天")
        viewModel.downloadSong(song)
        advanceTimeBy(300)

        viewModel.autoFillServiceUrl("http://192.168.1.99")
        // 有界推进（不 advanceUntilIdle）：够旧请求回来即可。
        advanceTimeBy(6_000)

        assertTrue(viewModel.state.value.search.songs.isEmpty())
        assertTrue(viewModel.state.value.download.jobs.isEmpty())
        assertTrue(viewModel.state.value.download.inLibraryMids.isEmpty())
        assertEquals("http://192.168.1.99:8900", viewModel.state.value.service.serviceUrl)
    }

    private fun TestScope.createViewModel(
        preferences: QQDownloadSettings,
        api: FakeQQApi
    ): QQDownloadViewModel = QQDownloadViewModel(
        preferences,
        FakeQQApiFactory(api),
        StandardTestDispatcher(testScheduler)
    )

    private class FakeQQApiFactory(private val api: QQDownloadApi) : QQDownloadApiFactory {
        override fun create(baseUrl: String): QQDownloadApi = api
    }

    private class FakeQQApi(
        var health: QQHealthResponse = QQHealthResponse(),
        var healthError: Throwable? = null,
        /** 依次返回的 health 序列（用尽后回退 [health]）；测「索引扫描中 → 就绪」。 */
        var healthSequence: List<QQHealthResponse>? = null,
        var songs: List<QQSongDto> = emptyList(),
        var albums: List<QQAlbumDto> = emptyList(),
        var albumCount: Int = 0,
        var albumSkippedCount: Int = 0,
        var albumTracks: List<QQAlbumSongDto> = emptyList(),
        var albumSongsError: Throwable? = null,
        var enqueueAlbumError: Throwable? = null,
        var enqueueDownloadResult: QQDownloadResponse? = null,
        var enqueueDownloadError: Throwable? = null,
        var jobs: List<QQJobDto> = emptyList(),
        var searchError: Throwable? = null,
        var retryCredentialError: Throwable? = null,
        /** 让请求「挂在半路」，用来测换服务时在途响应会不会写回（默认 0 = 立即返回）。 */
        var searchDelayMs: Long = 0,
        var jobsDelayMs: Long = 0
    ) : QQDownloadApi {
        var healthCalls = 0
        var searchQueries = mutableListOf<String>()
        var downloadSongMids = mutableListOf<String>()
        var downloadQualities = mutableListOf<String>()
        var downloadTitles = mutableListOf<String?>()
        var downloadArtists = mutableListOf<String?>()
        var downloadForces = mutableListOf<Boolean>()
        var downloadAlbumMids = mutableListOf<String>()

        /** 每次整专入队带的选曲；null = 整张。 */
        var downloadAlbumSelections = mutableListOf<List<String>?>()
        var downloadAlbumForces = mutableListOf<Boolean>()
        var jobsCalls = 0
        var retryCredentialCalls = 0

        override suspend fun health(): Result<QQHealthResponse> {
            healthCalls++
            healthError?.let { return Result.failure(it) }
            val sequence = healthSequence
            val response = if (sequence != null && healthCalls <= sequence.size) sequence[healthCalls - 1] else health
            return Result.success(response)
        }

        override suspend fun search(keyword: String, limit: Int): Result<List<QQSongDto>> {
            searchQueries += keyword
            if (searchDelayMs > 0) delay(searchDelayMs)
            return searchError?.let { Result.failure(it) } ?: Result.success(songs)
        }

        override suspend fun searchAlbums(keyword: String, limit: Int): Result<List<QQAlbumDto>> =
            searchError?.let { Result.failure(it) } ?: Result.success(albums)

        override suspend fun albumSongs(albumMid: String): Result<List<QQAlbumSongDto>> =
            albumSongsError?.let { Result.failure(it) } ?: Result.success(albumTracks)

        override suspend fun enqueueDownload(
            songMid: String,
            quality: String,
            title: String?,
            artist: String?,
            force: Boolean
        ): Result<QQDownloadResponse> {
            downloadSongMids += songMid
            downloadQualities += quality
            downloadTitles += title
            downloadArtists += artist
            downloadForces += force
            enqueueDownloadError?.let { return Result.failure(it) }
            return Result.success(enqueueDownloadResult ?: QQDownloadResponse(jobId = "job-${downloadSongMids.size}"))
        }

        override suspend fun enqueueAlbum(
            albumMid: String,
            quality: String,
            songMids: List<String>?,
            force: Boolean
        ): Result<QQDownloadAlbumResponse> {
            downloadAlbumMids += albumMid
            downloadAlbumSelections += songMids
            downloadAlbumForces += force
            return enqueueAlbumError?.let { Result.failure(it) }
                ?: Result.success(
                    QQDownloadAlbumResponse(
                        jobIds = List(albumCount) { "job-$it" },
                        count = albumCount,
                        skippedCount = albumSkippedCount
                    )
                )
        }

        override suspend fun jobs(): Result<List<QQJobDto>> {
            jobsCalls++
            if (jobsDelayMs > 0) delay(jobsDelayMs)
            return Result.success(jobs)
        }

        override suspend fun retryCredential(): Result<Unit> {
            retryCredentialCalls++
            searchError = null
            retryCredentialError?.let { return Result.failure(it) }
            return Result.success(Unit)
        }
    }

    /** 纯内存 Fake：QQDownloadSettings 是接口，无需碰 DataStore。 */
    private class FakePreferences(
        initialUrl: String = "",
        initialQuality: String = QQDownloadSettings.DEFAULT_QUALITY,
        initialKey: String = ""
    ) : QQDownloadSettings {
        var savedUrl: String? = initialUrl
        var savedKey: String? = initialKey
        private var url: String = initialUrl
        private var qualityValue: String = initialQuality
        private var keyValue: String = initialKey

        override suspend fun serviceUrl(): String = url
        override suspend fun quality(): String = qualityValue
        override suspend fun fileOpsKey(): String = keyValue
        override suspend fun saveServiceUrl(newUrl: String) {
            savedUrl = newUrl
            url = newUrl
        }
        override suspend fun saveQuality(newQuality: String) {
            qualityValue = newQuality
        }

        private val pairedKeys = mutableMapOf<String, String>()

        override suspend fun pairedFileOpsKey(serviceUrl: String): String = pairedKeys[serviceUrl].orEmpty()

        override suspend fun savePairedFileOpsKey(serviceUrl: String, key: String) {
            pairedKeys[serviceUrl] = key
        }

        override suspend fun saveFileOpsKey(key: String) {
            savedKey = key
            keyValue = key
        }
    }
}
