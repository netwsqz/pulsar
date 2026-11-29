package com.example.pulsar.data.qqdownload

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.first
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okio.ByteString.Companion.encodeUtf8

private val serviceUrlKey = stringPreferencesKey("qq_download_service_url")
private val qualityKey = stringPreferencesKey("qq_download_quality")
private val fileOpsKey = stringPreferencesKey("library_file_ops_key")

/**
 * QQ 下载服务地址与默认音质的存取接口（测试注入 Fake 用）。
 * 只存局域网服务地址（非敏感），凭证完全在 PC 侧，App 不接触 cookie。
 */
interface QQDownloadSettings {
    suspend fun serviceUrl(): String
    suspend fun quality(): String
    suspend fun fileOpsKey(): String
    suspend fun saveServiceUrl(url: String)
    suspend fun saveQuality(quality: String)
    suspend fun saveFileOpsKey(key: String)
    /** 试用地址独立存储；原地址与密钥不被试用覆盖。 */
    suspend fun pairedFileOpsKey(serviceUrl: String): String
    suspend fun savePairedFileOpsKey(serviceUrl: String, key: String)

    companion object {
        const val DEFAULT_QUALITY = "flac"
        val QUALITIES = listOf("hires", "flac", "320", "128")
    }
}

/** DataStore 实现。 */
class QQDownloadPreferences(private val dataStore: DataStore<Preferences>) : QQDownloadSettings {
    override suspend fun serviceUrl(): String = dataStore.data.first()[serviceUrlKey].orEmpty()
    override suspend fun quality(): String = dataStore.data.first()[qualityKey] ?: QQDownloadSettings.DEFAULT_QUALITY
    override suspend fun fileOpsKey(): String = dataStore.data.first()[fileOpsKey].orEmpty()

    override suspend fun saveServiceUrl(url: String) {
        dataStore.edit { it[serviceUrlKey] = url.trim() }
    }

    override suspend fun saveQuality(quality: String) {
        dataStore.edit { it[qualityKey] = quality }
    }

    override suspend fun saveFileOpsKey(key: String) {
        dataStore.edit { it[fileOpsKey] = key.trim() }
    }

    override suspend fun pairedFileOpsKey(serviceUrl: String): String {
        val origin = origin(serviceUrl) ?: return ""
        return dataStore.data.first()[pairedKey(origin)].orEmpty()
    }

    override suspend fun savePairedFileOpsKey(serviceUrl: String, key: String) {
        val origin = requireNotNull(origin(serviceUrl))
        dataStore.edit { it[pairedKey(origin)] = key.trim() }
    }

    private fun origin(url: String): String? = url.toHttpUrlOrNull()?.toString()?.removeSuffix("/")

    private fun pairedKey(origin: String) = stringPreferencesKey("paired_library_file_ops_${origin.encodeUtf8().sha256().hex()}")
}
