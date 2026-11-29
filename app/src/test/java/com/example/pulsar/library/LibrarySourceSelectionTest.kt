package com.example.pulsar.library

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.example.pulsar.data.companion.CompanionLibraryConnection
import com.example.pulsar.data.companion.CompanionLibraryError
import com.example.pulsar.data.companion.CompanionPairingStore
import com.example.pulsar.download.LegacyDownloadsReady
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import java.io.IOException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LibrarySourceSelectionTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun `旧安装沿用试用配对但不自动切换 确认后本次仍用原来源 下次冷启动才进电脑曲库`() = runTest {
        val preferences = PreferenceDataStoreFactory.create(scope = backgroundScope) {
            temporary.root.resolve("upgrade.preferences_pb")
        }
        val ready = LegacyDownloadsReady("已确认的旧专辑和播放列表", 2)
        fun reopen() = LibrarySourceSelection(
            preferences, savedPairing = { "原配对" },
            legacyDownloads = { ready },
            hasJellyfinHistory = { true },
        )
        val first = reopen()

        assertEquals(LibrarySource.Jellyfin, first.startup()?.source)
        assertEquals(LibrarySource.Jellyfin, reopen().startup()?.source)
        val prepared = checkNotNull(first.companionPreparation { "原配对" })
        assertEquals(LibraryChange.Scheduled, first.scheduleCompanion(prepared, { "原配对" }, busy = { false }))
        assertEquals(LibrarySource.Jellyfin, first.startup()?.source)
        assertEquals(LibrarySource.Companion, reopen().startup()?.source)
    }

    @Test
    fun `确认时核对数量 若副本随后改变则冷启动不标记切换成功`() = runTest {
        val preferences = PreferenceDataStoreFactory.create(scope = backgroundScope) {
            temporary.root.resolve("changed.preferences_pb")
        }
        val ready = LegacyDownloadsReady("已核对两份", 2)
        var current = ready
        fun reopen() = LibrarySourceSelection(
            preferences, savedPairing = { "原配对" }, legacyDownloads = { current }, hasJellyfinHistory = { true },
        )
        val selection = reopen()
        val prepared = checkNotNull(selection.companionPreparation { "原配对" })
        assertEquals(2, prepared.completeCount)
        current = LegacyDownloadsReady("只剩一份", 1)
        assertEquals(LibraryChange.NotReady, selection.scheduleCompanion(prepared, { "原配对" }, { false }))
        assertEquals(LibrarySource.Jellyfin, reopen().startup()?.source)

        current = ready
        assertEquals(LibraryChange.Busy, selection.scheduleCompanion(prepared, { "原配对" }, { true }))
        assertEquals(LibrarySource.Jellyfin, reopen().startup()?.source)
        assertEquals(LibraryChange.Scheduled, selection.scheduleCompanion(prepared, { "原配对" }, { false }))
        current = LegacyDownloadsReady("只剩一份", 1)
        assertEquals(LibraryStartup(LibrarySource.Jellyfin, preparationChanged = true), reopen().startup())
    }

    @Test
    fun `已切换后电脑不可用也不重做迁移或退回 Jellyfin`() = runTest {
        val preferences = PreferenceDataStoreFactory.create(scope = backgroundScope) {
            temporary.root.resolve("offline.preferences_pb")
        }
        val ready = LegacyDownloadsReady("两首旧下载", 2)
        val original = LibrarySourceSelection(preferences, { "已有配对" }, { ready }, { true })
        assertEquals(LibrarySource.Jellyfin, original.startup()?.source)
        val prepared = checkNotNull(original.companionPreparation { "已有配对" })
        assertEquals(LibraryChange.Scheduled, original.scheduleCompanion(prepared, { "已有配对" }, { false }))
        assertEquals(LibrarySource.Companion,
            LibrarySourceSelection(preferences, { "已有配对" }, { ready }, { true }).startup()?.source)

        val offline = LibrarySourceSelection(preferences,
            savedPairing = { error("生效后网络或配对错误不能决定默认来源") },
            legacyDownloads = { error("不应自动重做迁移") },
            hasJellyfinHistory = { true },
        )
        assertEquals(LibrarySource.Companion, offline.startup()?.source)
        assertEquals(LibraryChange.Busy, offline.scheduleJellyfin(busy = { true }))
        assertEquals(LibrarySource.Companion,
            LibrarySourceSelection(preferences, { null }, { null }, { true }).startup()?.source)
    }

    @Test
    fun `已确认后首次断网启动仍用原配对 访问密钥失效或扫描途中也不自动回退`() = runTest {
        val preferences = PreferenceDataStoreFactory.create(scope = backgroundScope) {
            temporary.root.resolve("boot.preferences_pb")
        }
        val pairings = CompanionPairingStore(preferences)
        var response = HttpStatusCode.OK
        var requests = 0
        HttpClient(MockEngine {
            requests++
            when (response) {
                HttpStatusCode.OK -> respond("""{"tracks":[]}""")
                HttpStatusCode.RequestTimeout -> throw IOException("飞行模式")
                else -> respond("", response)
            }
        }).use { client ->
            val connection = CompanionLibraryConnection(client, pairings)
            connection.pair("192.168.1.8", "test-only-key").getOrThrow()
            fun reopen() = LibrarySourceSelection(
                preferences, connection::savedScope, { LegacyDownloadsReady("两首旧下载", 2) }, { true },
            )
            val old = reopen()
            assertEquals(LibrarySource.Jellyfin, old.startup()?.source)
            val pairing = checkNotNull(connection.savedScope())
            val prepared = checkNotNull(old.companionPreparation { pairing })
            assertEquals(LibraryChange.Scheduled, old.scheduleCompanion(prepared, { pairing }, { false }))

            response = HttpStatusCode.RequestTimeout
            val new = reopen()
            assertEquals(LibrarySource.Companion, new.startup()?.source)
            assertEquals(1, requests) // 首次切换的本机复核没有额外的网络请求。
            val trial = CompanionLibraryTrial(
                CompanionLibraryConnection(client, pairings), backgroundScope, StandardTestDispatcher(testScheduler),
            )
            trial.enter()
            val offline = trial.state.first { !it.isLoading }
            assertTrue(offline.isOffline)
            assertEquals(pairing, offline.pairingScope)
            response = HttpStatusCode.ServiceUnavailable
            trial.retry()
            assertEquals(CompanionLibraryError.LibraryNotReady, trial.state.first { !it.isLoading }.error)
            assertEquals(LibrarySource.Companion, reopen().startup()?.source)
            response = HttpStatusCode.Unauthorized
            trial.retry()
            assertTrue(trial.state.first { !it.isLoading }.needsPairing)
            assertEquals(LibrarySource.Companion, reopen().startup()?.source)
            assertEquals(pairing, connection.savedScope())
        }
    }

    @Test
    fun `第一次安装不需要 Jellyfin 登录 主动回退也不改变当前来源或已保存的配对`() = runTest {
        val preferences = PreferenceDataStoreFactory.create(scope = backgroundScope) {
            temporary.root.resolve("new-install.preferences_pb")
        }
        var pairing: String? = null
        fun reopen() = LibrarySourceSelection(
            preferences, savedPairing = { pairing },
            legacyDownloads = { error("新安装和主动回退不需要读取旧副本") },
            hasJellyfinHistory = { false },
        )
        val first = reopen()

        assertEquals(LibrarySource.Companion, first.startup()?.source)
        pairing = "配对完成"
        val second = reopen()
        assertEquals(LibrarySource.Companion, second.startup()?.source)
        assertEquals(LibraryChange.Scheduled, second.scheduleJellyfin(busy = { false }))
        assertEquals(LibrarySource.Companion, second.startup()?.source)
        assertEquals(LibrarySource.Jellyfin, reopen().startup()?.source)
        assertEquals("配对完成", pairing)
    }
}
