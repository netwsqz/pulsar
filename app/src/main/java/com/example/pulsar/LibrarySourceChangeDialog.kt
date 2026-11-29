package com.example.pulsar

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import com.example.pulsar.library.CompanionPreparation
import com.example.pulsar.library.LibraryChange
import com.example.pulsar.library.LibrarySourceSelection
import com.example.pulsar.ui.theme.Dimens
import kotlinx.coroutines.launch

@Composable
internal fun LibrarySourceChangeDialog(
    useCompanion: Boolean,
    selection: LibrarySourceSelection,
    onlinePairing: () -> String?,
    busy: () -> Boolean,
    onClose: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var attempt by remember { mutableIntStateOf(0) }
    var preparation by remember { mutableStateOf<CompanionPreparation?>(null) }
    var checking by remember { mutableStateOf(useCompanion) }
    var saving by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<LibraryChange?>(null) }
    LaunchedEffect(attempt) {
        if (useCompanion) {
            checking = true
            preparation = selection.companionPreparation(onlinePairing)
            checking = false
        }
    }
    val prepared = preparation
    val saved = result == LibraryChange.Scheduled
    AlertDialog(
        onDismissRequest = { if (!saving) onClose() },
        title = { Text(if (useCompanion) "设为默认曲库？" else "回退到 Jellyfin？") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Dimens.SpaceSmall)) {
                when {
                    saved -> Text("已保存，下次完全关闭再打开 App 时生效。当前播放和下载保持不变，不需要现在退出。")
                    checking -> Text("正在核对已保存的配对和旧下载…")
                    useCompanion && prepared == null -> Text(
                        "暂不能切换。请先确认电脑曲库能正常打开，并在「已下载」中核对旧副本。" +
                            "待核对、未确认或读不到的旧副本都需要先处理。",
                    )
                    useCompanion -> Text(
                        "本机已核对 ${prepared?.completeCount} 首完整旧下载。" +
                            "请先完成前置真机验收：试听旧专辑、旧播放列表和新增下载，确认断网也有声音，并确认日常功能正常。" +
                            "确认后仅改变下次冷启动的曲库来源，不会重下、移动或删除副本。",
                    )
                    else -> Text("下次冷启动使用原 Jellyfin 入口。旧会话、电脑曲库配对、新播放列表和新下载都会保留。")
                }
                val message = when (result) {
                    LibraryChange.NotReady -> "配对或旧下载已变化，请重新核对。"
                    LibraryChange.Busy -> "播放服务尚未就绪，或有播放、下载任务。请暂停播放并等待下载完成后重试。"
                    LibraryChange.Unavailable -> "未能保存曲库选择，请重试。"
                    else -> null
                }
                message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            when {
                saved -> TextButton(onClick = onClose) { Text("知道了") }
                !checking && useCompanion && (prepared == null || result == LibraryChange.NotReady) ->
                    TextButton(onClick = { result = null; attempt++ }) { Text("重新核对") }
                !checking -> TextButton(enabled = !saving, onClick = {
                    saving = true
                    result = null
                    scope.launch {
                        result = if (prepared != null) selection.scheduleCompanion(prepared, onlinePairing, busy)
                        else selection.scheduleJellyfin(busy)
                        saving = false
                    }
                }) { Text(if (useCompanion) "验收已通过，确认切换" else "确认回退") }
            }
        },
        dismissButton = { if (!saved) TextButton(onClick = onClose, enabled = !saving) { Text("取消") } },
    )
}
