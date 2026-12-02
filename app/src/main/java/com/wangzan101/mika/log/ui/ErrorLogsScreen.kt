package com.wangzan101.mika.log.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.wangzan101.mika.R
import com.wangzan101.mika.i18n.tr
import com.wangzan101.mika.log.ErrorLog
import com.wangzan101.mika.log.ErrorLogEntry
import com.wangzan101.mika.log.ErrorLogLevel
import com.wangzan101.mika.log.ErrorLogQuery
import com.wangzan101.mika.log.formatTime
import com.wangzan101.mika.ui.components.ButtonKind
import com.wangzan101.mika.ui.components.GroupCard
import com.wangzan101.mika.ui.components.MikaButton
import com.wangzan101.mika.ui.components.MikaDialog
import com.wangzan101.mika.ui.components.PageBackground
import com.wangzan101.mika.ui.components.TopBar
import com.wangzan101.mika.ui.theme.MikaIcons
import com.wangzan101.mika.ui.theme.MikaRadius
import com.wangzan101.mika.ui.theme.MikaTheme
import com.wangzan101.mika.ui.theme.MikaType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 设置 › 高级 › Debug 模式 › 错误日志:捕获的业务报错、异常堆栈与未捕获崩溃都在这页看。
 *
 * - 默认筛选**只展示错误类**(Error、崩溃;Warn 是否算错误类由设置里的级别选择决定);「全部日志」一键切换,列表即时刷新;
 * - 顶部搜索匹配报错文字、异常类名、Tag;另有「仅崩溃」一档,只看闪退类未捕获异常;
 * - 实时:开着页面时新错误自动追加到底部、视图跟着滚;用户手动上滑即暂停跟随,出现计数提示,点「回到最新」恢复;
 * - 单条长按:复制内容 / 复制完整堆栈;批量:导出(走系统分享)、清空(二次确认);
 * - 堆栈可折叠/展开;每条固定展示时间、级别标记(红色标 Error)、Tag、报错内容。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ErrorLogsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val store = remember { ErrorLog.store(context) }
    val changes by store.changes.collectAsState()
    val scope = rememberCoroutineScope()

    var all by remember { mutableStateOf(false) }
    var crashOnly by remember { mutableStateOf(false) }
    var search by rememberSaveable { mutableStateOf("") }
    var debugOn by remember { mutableStateOf(ErrorLog.debug(context)) }

    // 数据:每次存储变化(写入/清空/修剪)后重读;查询在 IO 线程做,2000 条上限内够快
    var entries by remember { mutableStateOf(emptyList<ErrorLogEntry>()) }
    LaunchedEffect(changes) {
        entries = withContext(Dispatchers.IO) { store.entries() }
        debugOn = ErrorLog.debug(context)
    }
    val filtered by remember(entries, all, crashOnly, search) {
        derivedStateOf { ErrorLogQuery(all = all, crashOnly = crashOnly, search = search).apply(entries) }
    }

    // 实时滚动:贴底时新错误自动滚到底;用户上滑暂停跟随并计数,「回到最新」恢复
    val listState = rememberLazyListState()
    var follow by remember { mutableStateOf(true) }
    var missed by remember { mutableStateOf(0) }
    var previousSize by remember { mutableStateOf(0) }
    val itemCount = filtered.size
    LaunchedEffect(itemCount) {
        if (previousSize > 0 && itemCount > previousSize && !follow) missed += itemCount - previousSize
        if (follow && itemCount > 0) listState.animateScrollToItem(itemCount - 1)
        previousSize = itemCount
    }
    // 手动往上滑(滚到离底两行以外)就暂停跟随
    LaunchedEffect(listState, itemCount) {
        snapshotFlow { listState.isScrollInProgress to (listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1) }
            .collect { (scrolling, last) -> if (scrolling && itemCount - last > 2) follow = false }
    }
    val atBottom by remember { derivedStateOf { itemCount == 0 || (listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1) >= itemCount - 2 } }
    LaunchedEffect(atBottom) { if (atBottom) { follow = true; missed = 0 } }

    // 单条长按菜单与堆栈折叠
    var menuFor by remember { mutableStateOf<ErrorLogEntry?>(null) }
    val expanded = remember { mutableStateListOf<ErrorLogEntry>() }
    // 导出失败原因与清空确认
    var exportFailure by remember { mutableStateOf<String?>(null) }
    var confirmClear by remember { mutableStateOf(false) }

    fun copyText(text: String) {
        val cm = context.getSystemService(ClipboardManager::class.java)
        cm?.setPrimaryClip(ClipData.newPlainText("mika-log", text))
        Toast.makeText(context, R.string.chat_copied, Toast.LENGTH_SHORT).show()
    }

    fun exportNow() {
        val lines = filtered.asReversed().joinToString("\n\n") { it.asText() }
        if (lines.isEmpty()) return
        runCatching {
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, lines)
                putExtra(Intent.EXTRA_TITLE, context.getString(R.string.logs_title))
            }
            context.startActivity(Intent.createChooser(intent, context.getString(R.string.logs_export)))
        }.onFailure { exportFailure = it.javaClass.simpleName + (it.message?.let { m -> ": $m" } ?: "") }
    }

    fun clearNow() {
        Thread {
            runCatching { store.clear() }
        }.start()
        expanded.clear()
        previousSize = 0
    }

    fun backToLatest() {
        follow = true
        missed = 0
        if (itemCount > 0) scope.launch { listState.animateScrollToItem(itemCount - 1) }
    }

    PageBackground {
        Column(Modifier.fillMaxSize()) {
            TopBar(stringResource(R.string.logs_title), left = MikaIcons.Back, leftLabel = stringResource(R.string.back), onLeft = onBack)
            Column(Modifier.fillMaxWidth().weight(1f).padding(horizontal = 16.dp)) {
                GroupCard(Modifier.padding(top = 12.dp)) {
                    SearchField(search, { search = it })
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        // 一键切换「仅错误」/「全部日志」:切换后列表即时刷新
                        MikaButton(
                            stringResource(if (all) R.string.logs_filter_all else R.string.logs_filter_errors),
                            { all = !all; if (all) crashOnly = false },
                            Modifier.weight(1f), kind = ButtonKind.Tonal,
                        )
                        MikaButton(
                            stringResource(R.string.logs_crash_filter),
                            { crashOnly = !crashOnly },
                            Modifier.weight(1f), kind = if (crashOnly) ButtonKind.Primary else ButtonKind.Tonal,
                        )
                    }
                    Row(
                        Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        MikaButton(stringResource(R.string.logs_export), { exportNow() }, Modifier.weight(1f), kind = ButtonKind.Tonal)
                        MikaButton(stringResource(R.string.logs_clear), { confirmClear = true }, Modifier.weight(1f), kind = ButtonKind.Tonal)
                    }
                }
                // 暂停跟随时「回到最新」,带上暂停期间新来的错误条数
                if (!follow || missed > 0) {
                    Row(
                        Modifier.fillMaxWidth().padding(vertical = 6.dp),
                        horizontalArrangement = Arrangement.Center,
                    ) {
                        MikaButton(
                            if (missed > 0) tr(R.string.logs_new_missed, missed) else stringResource(R.string.logs_back_to_latest),
                            ::backToLatest,
                            kind = ButtonKind.Secondary,
                        )
                    }
                }
                if (itemCount == 0) {
                    Box(Modifier.fillMaxWidth().padding(top = 32.dp, bottom = 8.dp), contentAlignment = Alignment.Center) {
                        Text(
                            stringResource(if (debugOn) R.string.logs_empty else R.string.logs_empty_debug_off),
                            style = MikaType.Body, color = MikaTheme.colors.ink3,
                        )
                    }
                }
                LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
                    items(filtered, key = { it.id }) { entry ->
                        ErrorLogRow(entry, expanded.contains(entry), {
                            if (expanded.contains(entry)) expanded.remove(entry) else expanded.add(entry)
                        }, onLongPress = { menuFor = entry })
                    }
                    item {
                        // 兜底说明:不经应用收集入口的底层/系统异常捕不到,需要系统 Logcat
                        Text(
                            stringResource(R.string.logs_limit_note),
                            Modifier.fillMaxWidth().padding(top = 10.dp, bottom = 20.dp),
                            style = MikaType.Hint, color = MikaTheme.colors.ink3,
                        )
                    }
                }
            }
        }
    }

    // 长按菜单:复制内容 / 复制完整堆栈
    menuFor?.let { entry ->
        MikaDialog(onDismissRequest = { menuFor = null }, title = { Text(tr(R.string.logs_actions_title)) }, text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                MikaButton(stringResource(R.string.logs_copy_content), {
                    copyText(entry.message)
                    menuFor = null
                }, Modifier.fillMaxWidth(), kind = ButtonKind.Tonal)
                MikaButton(
                    stringResource(R.string.logs_copy_stack),
                    {
                        copyText(entry.stack ?: entry.message)
                        menuFor = null
                    },
                    Modifier.fillMaxWidth(), kind = ButtonKind.Tonal, enabled = !entry.stack.isNullOrEmpty(),
                )
            }
        }, confirmButton = {
            MikaButton(stringResource(R.string.logs_cancel), { menuFor = null }, kind = ButtonKind.Text)
        })
    }

    // 清空:二次确认,确认后清本地保存的错误记录
    if (confirmClear) {
        MikaDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text(stringResource(R.string.logs_clear_confirm_title)) },
            text = { Text(stringResource(R.string.logs_clear_confirm_body)) },
            confirmButton = {
                MikaButton(stringResource(R.string.logs_clear_confirm), {
                    clearNow()
                    confirmClear = false
                })
            },
            dismissButton = {
                MikaButton(stringResource(R.string.logs_cancel), { confirmClear = false }, kind = ButtonKind.Text)
            },
        )
    }

    // 导出失败弹窗:给出真实原因
    exportFailure?.let { reason ->
        MikaDialog(
            onDismissRequest = { exportFailure = null },
            title = { Text(stringResource(R.string.logs_export_failed_title)) },
            text = { Text(tr(R.string.logs_export_failed_body, reason)) },
            confirmButton = { MikaButton(stringResource(R.string.logs_cancel), { exportFailure = null }) },
        )
    }
}

/** 一条错误日志:时间 + 级别标记 + Tag + 报错内容(长按弹操作菜单),堆栈折叠/展开。 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ErrorLogRow(
    entry: ErrorLogEntry,
    stackOpen: Boolean,
    onToggleStack: () -> Unit,
    onLongPress: () -> Unit,
) {
    val c = MikaTheme.colors
    Column(
        Modifier.fillMaxWidth().padding(top = 8.dp)
            .background(c.surface, RoundedCornerShape(MikaRadius.Chip))
            .combinedClickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onToggleStack,
                onLongClick = onLongPress,
            )
            .padding(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(formatTime(entry.atMs), style = MikaType.Caption, color = c.ink3)
            LevelBadge(entry.level)
            Text(entry.tag, style = MikaType.Caption, color = c.ink2, maxLines = 1)
        }
        Text(entry.message, Modifier.padding(top = 4.dp), style = MikaType.Body, color = c.ink)
        if (entry.stack != null) {
            Row(
                Modifier.padding(top = 6.dp).clickable(onClick = onToggleStack),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    stringResource(if (stackOpen) R.string.logs_stack_hide else R.string.logs_stack_show),
                    style = MikaType.Caption, color = c.accent,
                )
            }
            if (stackOpen) {
                Text(
                    entry.stack,
                    Modifier.padding(top = 6.dp).fillMaxWidth().background(c.fill, RoundedCornerShape(MikaRadius.Micro)).padding(8.dp),
                    style = MikaType.Caption.copy(fontFamily = FontFamily.Monospace),
                    color = c.ink2,
                )
            }
        }
    }
}

/** 级别标记:Error 红色、崩溃品红、警告橙;方块小徽标。 */
@Composable
private fun LevelBadge(level: ErrorLogLevel) {
    val c = MikaTheme.colors
    val (text, fg, bg) = when (level) {
        ErrorLogLevel.Error -> Triple("E", c.bad, c.bad.copy(alpha = 0.12f))
        ErrorLogLevel.Crash -> Triple("C", Color(0xFF8E24AA), Color(0xFF8E24AA).copy(alpha = 0.15f))
        ErrorLogLevel.Warn -> Triple("W", c.warn, c.warn.copy(alpha = 0.12f))
    }
    Box(
        Modifier.size(18.dp).background(bg, RoundedCornerShape(MikaRadius.Micro)),
        contentAlignment = Alignment.Center,
    ) { Text(text, style = MikaType.Hint, color = fg) }
}

/** 搜索框:匹配报错文字、异常类名、Tag。 */
@Composable
private fun SearchField(value: String, onChange: (String) -> Unit) {
    val c = MikaTheme.colors
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 12.dp)
            .background(c.fill, RoundedCornerShape(MikaRadius.Micro))
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(MikaIcons.Search, null, Modifier.size(16.dp), tint = c.ink3)
        Spacer(Modifier.width(8.dp))
        Box(Modifier.weight(1f)) {
            if (value.isEmpty()) {
                Text(stringResource(R.string.logs_search_hint), style = MikaType.Body, color = c.ink3)
            }
            BasicTextField(
                value, onChange, Modifier.fillMaxWidth(), singleLine = true,
                textStyle = MikaType.Body.copy(color = c.ink),
            )
        }
        if (value.isNotEmpty()) {
            Spacer(Modifier.width(8.dp))
            Icon(MikaIcons.Close, null, Modifier.size(16.dp).clickable { onChange("") }, tint = c.ink3)
        }
    }
}
