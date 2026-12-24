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
import com.weifurry.spotfurry.audio.LocalDocument
import com.weifurry.spotfurry.playback.WatchSource
import com.weifurry.spotfurry.playback.watchPlayback
import com.weifurry.spotfurry.presentation.components.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.*
import androidx.wear.compose.material3.lazy.rememberTransformationSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun LocalDocumentRoute(interactive: Boolean, onBack: () -> Unit, onPlayer: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val active by watchPlayback.active.collectAsStateWithLifecycle()
    var pending by remember { mutableStateOf<Uri?>(null) }
    var selected by remember { mutableStateOf<LocalDocument?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            pending = result.data?.data
            if (pending == null) error = "没有收到可打开的音频文件"
        }
    }
    LaunchedEffect(pending) {
        val uri = pending ?: return@LaunchedEffect
        val choice = withContext(Dispatchers.IO) { context.inspectDocument(uri) }
        if (pending != uri) return@LaunchedEffect
        pending = null
        if (choice == null) error = "无法读取该音频，请重新选择本机文件" else selected = choice
    }
    if (active?.source == WatchSource.DOCUMENT || (active == null && selected != null)) {
        LocalAudioRoute(onBack = onBack, interactive = interactive, document = selected,
            onReselect = {
                selected = null
                error = null
            })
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
                item { MenuTile("返回播放器", "请先停止本地试听", onClick = onPlayer, transformationSpec = spec) }
            } else if (pending != null) {
                item { InfoBanner("正在检查文件", "只读取所选文件的信息") }
            } else {
                item {
                    MenuTile("选择音频", "一次打开一首", Icons.Filled.FolderOpen, TileTone.PRIMARY, onClick = {
                        error = null
                        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                            addCategory(Intent.CATEGORY_OPENABLE)
                            putExtra(Intent.EXTRA_LOCAL_ONLY, true)
                            type = "audio/*"
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        try {
                            picker.launch(intent)
                        } catch (_: ActivityNotFoundException) {
                            error = "系统没有文件选择器，可在开发者选项中使用内置样音。"
                        } catch (_: SecurityException) {
                            error = "设备不允许打开文件选择器。"
                        }
                    }, transformationSpec = spec)
                }
                item {
                    InfoBanner(if (error == null) "由本机播放" else "无法打开", error ?: "选择你有权播放的音频。选好后再点播放，应用不会扫描曲库或记住文件路径。",
                        if (error == null) BannerTone.NEUTRAL else BannerTone.WARNING)
                }
            }
        }
    }
}

private fun Context.inspectDocument(uri: Uri): LocalDocument? {
    if (LocalDocument.selected(uri.toString(), null) == null) return null
    return try {
        val type = contentResolver.getType(uri) ?: return null
        if (!type.startsWith("audio/", ignoreCase = true)) return null
        val name = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
        LocalDocument.selected(uri.toString(), name)
    } catch (_: Exception) {
        null
    }
}
