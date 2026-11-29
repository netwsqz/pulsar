package com.example.pulsar.library

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.example.pulsar.download.LegacyDownloadsReady
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal enum class LibrarySource { Jellyfin, Companion }

internal data class LibraryStartup(val source: LibrarySource, val preparationChanged: Boolean = false)

internal enum class LibraryChange { Scheduled, NotReady, Busy, Unavailable }

internal data class CompanionPreparation(internal val pairing: String, internal val downloads: LegacyDownloadsReady) {
    val completeCount: Int get() = downloads.completeCount
}

private val sourceKey = stringPreferencesKey("default_library_source_v1")
private val pendingPairingKey = stringPreferencesKey("pending_library_pairing_v1")
private val pendingDownloadsKey = stringPreferencesKey("pending_library_downloads_v1")

/** 进程内只决定一次启动来源。设置里的确认只排定下次启动，不切当前会话或播放器。 */
internal class LibrarySourceSelection(
    private val preferences: DataStore<Preferences>,
    private val savedPairing: suspend () -> String?,
    private val legacyDownloads: suspend () -> LegacyDownloadsReady?,
    private val hasJellyfinHistory: suspend () -> Boolean,
) {
    private val mutex = Mutex()
    private var running: LibraryStartup? = null

    suspend fun startup(): LibraryStartup? = checked(null) {
        mutex.withLock { running ?: restore().also { running = it } }
    }

    private suspend fun restore(): LibraryStartup {
        val prefs = preferences.data.first()
        val pairing = prefs[pendingPairingKey]
        if (pairing != null) {
            // 首次生效只重查本机。电脑关机或飞行模式不影响准备状态。
            val proof = legacyDownloads()?.proof
            val ready = proof != null && prefs[pendingDownloadsKey] == proof && savedPairing() == pairing
            // 只在就绪且本机核对相同时才提交；失败保留之前的默认来源。
            if (ready) saveDefault(LibrarySource.Companion) else clearPending()
            val source = if (ready || prefs[sourceKey] == "companion") LibrarySource.Companion else LibrarySource.Jellyfin
            return LibraryStartup(source, preparationChanged = !ready)
        }
        val stored = prefs[sourceKey]
        val source = when (stored) {
            "companion" -> LibrarySource.Companion
            null -> if (hasJellyfinHistory()) LibrarySource.Jellyfin else LibrarySource.Companion
            else -> LibrarySource.Jellyfin
        }
        if (stored == null) saveDefault(source)
        return LibraryStartup(source)
    }

    suspend fun companionPreparation(onlinePairing: () -> String?): CompanionPreparation? = checked(null) {
        val pairing = onlinePairing()?.takeIf { it == savedPairing() } ?: return@checked null
        val downloads = legacyDownloads() ?: return@checked null
        if (savedPairing() != pairing || onlinePairing() != pairing) return@checked null
        CompanionPreparation(pairing, downloads)
    }

    suspend fun scheduleCompanion(
        confirmed: CompanionPreparation,
        onlinePairing: () -> String?,
        busy: () -> Boolean,
    ): LibraryChange = checked(LibraryChange.Unavailable) {
        mutex.withLock {
            if (busy()) return@withLock LibraryChange.Busy
            if (companionPreparation(onlinePairing) != confirmed) return@withLock LibraryChange.NotReady
            if (busy()) return@withLock LibraryChange.Busy
            preferences.edit {
                it[pendingPairingKey] = confirmed.pairing
                it[pendingDownloadsKey] = confirmed.downloads.proof
            }
            LibraryChange.Scheduled
        }
    }

    suspend fun scheduleJellyfin(busy: () -> Boolean): LibraryChange = checked(LibraryChange.Unavailable) {
        mutex.withLock {
            if (busy()) return@withLock LibraryChange.Busy
            saveDefault(LibrarySource.Jellyfin)
            LibraryChange.Scheduled
        }
    }

    private suspend fun saveDefault(source: LibrarySource) {
        preferences.edit {
            it[sourceKey] = if (source == LibrarySource.Companion) "companion" else "jellyfin"
            it.removePending()
        }
    }

    private suspend fun clearPending() { preferences.edit { it.removePending() } }

    private fun MutablePreferences.removePending() {
        remove(pendingPairingKey)
        remove(pendingDownloadsKey)
    }

    private suspend fun <T> checked(fallback: T, block: suspend () -> T): T = try {
        block()
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        fallback
    }
}
