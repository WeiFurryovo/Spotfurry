package com.weifurry.spotfurry.presentation.routes

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.*
import androidx.wear.compose.material3.lazy.rememberTransformationSpec
import com.weifurry.spotfurry.audio.LocalDocument
import com.weifurry.spotfurry.playback.WatchSource
import com.weifurry.spotfurry.playback.watchPlayback
import com.weifurry.spotfurry.presentation.components.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

@Composable
internal fun LocalDocumentRoute(interactive: Boolean, onBack: () -> Unit, onPlayer: () -> Unit) {
    val active by watchPlayback.active.collectAsStateWithLifecycle()
    var selected by remember { mutableStateOf<LocalDocument?>(null) }
    val picker = rememberAudioPicker { selected = it }
    if (active?.source == WatchSource.DOCUMENT || (active == null && selected != null)) {
        LocalAudioRoute(onBack = onBack, interactive = interactive, document = selected,
            onReselect = { selected = null })
        return
    }
    val list = rememberTransformingLazyColumnState()
    val spec = rememberTransformationSpec()
    ScreenScaffold(scrollState = list, edgeButton = {
        EdgeButton(onClick = onBack, buttonSize = EdgeButtonSize.ExtraSmall) { Text("返回音乐库") }
    }) { padding ->
        TransformingLazyColumn(state = list, contentPadding = padding) {
            item { ListHeader { Text("本地文件") } }
            if (active != null) {
                item { MenuTile("返回播放器", "请先停止当前本机播放", onClick = onPlayer, transformationSpec = spec) }
            } else if (picker.busy) {
                item { InfoBanner("正在检查文件", "只读取所选文件的信息") }
            } else {
                item {
                    MenuTile("选择音频", "一次打开一首", Icons.Filled.FolderOpen, TileTone.PRIMARY,
                        onClick = picker.open, transformationSpec = spec)
                }
                item {
                    InfoBanner(if (picker.error == null) "由本机播放" else "无法打开",
                        picker.error ?: "选择你有权播放的音频。选好后再点播放，应用不会扫描曲库或记住文件路径。",
                        if (picker.error == null) BannerTone.NEUTRAL else BannerTone.WARNING)
                }
            }
        }
    }
}

internal class AudioPicker(val busy: Boolean, val error: String?, val open: () -> Unit)

// Some providers label an audio-only .mp4 as video/mp4. Media3 checks the actual protected track on Play.
private val mp4Types = arrayOf("audio/mp4", "audio/x-m4a", "audio/m4a", "video/mp4", "application/mp4")

@Composable
internal fun rememberAudioPicker(mp4Only: Boolean = false, onSelected: (LocalDocument) -> Unit): AudioPicker {
    val context = LocalContext.current.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val select by rememberUpdatedState(onSelected)
    var launched by remember { mutableStateOf(false) }
    var pending by remember { mutableStateOf<Uri?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        launched = false
        if (result.resultCode == Activity.RESULT_OK) {
            pending = result.data?.data
            if (pending == null) error = "没有收到可打开的音频文件"
        }
    }
    LaunchedEffect(pending, lifecycle) {
        val uri = pending ?: return@LaunchedEffect
        lifecycle.currentStateFlow.first { it.isAtLeast(Lifecycle.State.RESUMED) }
        val choice = withContext(Dispatchers.IO) { context.inspectDocument(uri, mp4Only) }
        lifecycle.currentStateFlow.first { it.isAtLeast(Lifecycle.State.RESUMED) }
        if (pending != uri) return@LaunchedEffect
        pending = null
        when {
            watchPlayback.active.value != null -> error = "请先停止当前本机播放，再重新选择文件。"
            choice != null -> select(choice)
            mp4Only -> error = "无法读取该文件，请选择本机的加密 fMP4 音频。"
            else -> error = "无法读取该音频，请重新选择本机文件"
        }
    }
    return AudioPicker(launched || pending != null, error) {
        if (!launched && pending == null && watchPlayback.active.value == null &&
            lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        ) {
            error = null
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                putExtra(Intent.EXTRA_LOCAL_ONLY, true)
                type = if (mp4Only) "*/*" else "audio/*"
                if (mp4Only) putExtra(Intent.EXTRA_MIME_TYPES, mp4Types)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            try {
                launched = true
                picker.launch(intent)
            } catch (_: ActivityNotFoundException) {
                launched = false
                error = if (mp4Only) "系统没有文件选择器，无法测试本机文件。仍可使用离线会话测试。"
                    else "系统没有文件选择器，可在开发者选项中使用内置样音。"
            } catch (_: SecurityException) {
                launched = false
                error = "设备不允许打开文件选择器。"
            }
        }
    }
}

private fun Context.inspectDocument(uri: Uri, mp4Only: Boolean): LocalDocument? {
    if (LocalDocument.selected(uri.toString(), null) == null) return null
    return try {
        val type = contentResolver.getType(uri)?.lowercase() ?: return null
        if (mp4Only) {
            if (type !in mp4Types) return null
        } else if (!type.startsWith("audio/")) return null
        val name = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
        LocalDocument.selected(uri.toString(), name)
    } catch (_: Exception) {
        null
    }
}
