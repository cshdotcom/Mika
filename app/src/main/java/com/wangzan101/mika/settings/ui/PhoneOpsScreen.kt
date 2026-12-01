package com.wangzan101.mika.settings.ui

import com.wangzan101.mika.R
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.testTag
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.wangzan101.mika.core.device.shell.ShellTransport
import com.wangzan101.mika.ui.components.SelectChip
import com.wangzan101.mika.ui.components.MikaDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.wangzan101.mika.core.device.shell.BuiltinShellStatus
import com.wangzan101.mika.settings.Prerequisites
import com.wangzan101.mika.settings.Problem
import com.wangzan101.mika.settings.PhoneChannelMode
import com.wangzan101.mika.settings.SystemStatus
import com.wangzan101.mika.ui.components.FooterNote
import com.wangzan101.mika.ui.components.DetailNote
import com.wangzan101.mika.ui.components.GroupCard
import com.wangzan101.mika.ui.components.GroupLabel
import com.wangzan101.mika.ui.components.ListRow
import com.wangzan101.mika.ui.components.SegmentedControl
import com.wangzan101.mika.ui.components.PageScaffold
import com.wangzan101.mika.ui.components.RowChevron
import com.wangzan101.mika.ui.components.RowValue
import com.wangzan101.mika.ui.components.TileTone
import com.wangzan101.mika.ui.components.ValueTone
import com.wangzan101.mika.ui.components.focusHighlightTarget
import com.wangzan101.mika.ui.theme.MikaIcons
import com.wangzan101.mika.ui.theme.MikaTheme
import com.wangzan101.mika.memory.ui.Link

/** 设置 › 手机操作:权限与配对的状态,重新配对、解除配对。Root 能力集中在高级与其他的独立页面。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PhoneOpsScreen(
    status: SystemStatus,
    androidRelease: String,
    onProblem: (Problem) -> Unit,
    onRepair: () -> Unit,
    onUnpair: () -> Unit,
    onBack: () -> Unit,
    /** 手机操控走哪条通道(自动/助手/主屏);12 以下自动会退主屏,助手经 Shizuku/USB 命令起。 */
    channel: PhoneChannelMode = PhoneChannelMode.Auto,
    onSelectChannel: (PhoneChannelMode) -> Unit = {},
    onSelectTransport: (ShellTransport) -> Unit = {},
    onGrantShizuku: () -> Unit = {},
    onOpenShizukuGuide: () -> Unit = {},
    onRefreshShizuku: () -> Unit = {},
) {
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { onRefreshShizuku() }
    val check = Prerequisites.check(status, hasMainModel = true)
    var confirmUnpair by remember { mutableStateOf(false) }
    PageScaffold(stringResource(R.string.settings_phone_ops), onBack) {
        GroupLabel(stringResource(R.string.settings_status))
        GroupCard {
            val (a11yText, a11yTone) = StatusCopy.accessibilityValue(status.accessibility)
            ListRow(
                MikaIcons.Hand, stringResource(R.string.settings_a11y), first = true,
                onClick = check.problems.firstOrNull { it is Problem.Accessibility }?.let { { onProblem(it) } },
                modifier = Modifier.focusHighlightTarget(SettingsFocusKey.ACCESSIBILITY),
            ) { RowValue(a11yText, a11yTone) }
            // 助手与 Shizuku 行全版本列出:12+ 无线调试起,12 以下 Shizuku/电脑 USB 命令起的是同一条助手管线
            run {
                val helper = status.builtinShell
                val (hText, hTone) = PhoneSetupCopy.statusValue(helper)
                val reconnect = PhoneSetupCopy.canReconnect(helper)
                ListRow(
                    MikaIcons.Link, PhoneSetupCopy.ROW_TITLE,
                    // 右边的值已说明状态;只有连不上时才在下面说原因
                    if (reconnect && helper is BuiltinShellStatus.Failed) PhoneSetupCopy.failure(helper.reason).title else null,
                    onClick = { onProblem(Problem.PhoneHelper(helper)) },
                ) { if (reconnect) RowValue(PhoneSetupCopy.RECONNECT, ValueTone.Link) else RowValue(hText, hTone) }
                val shizuku = status.shizuku
                val shizukuValue = stringResource(
                    when {
                        !shizuku.installed -> R.string.phone_shizuku_not_installed
                        !shizuku.running -> R.string.phone_shizuku_not_running
                        !shizuku.permissionGranted -> R.string.phone_shizuku_perm_needed
                        else -> R.string.phone_shizuku_ready
                    }
                )
                val shizukuTone = when {
                    shizuku.ready -> ValueTone.Ok
                    !shizuku.permissionGranted && shizuku.running -> ValueTone.Bad
                    status.shellTransport == ShellTransport.Shizuku -> ValueTone.Bad
                    else -> ValueTone.Plain
                }
                val shizukuTileTone = when (shizukuTone) {
                    ValueTone.Ok -> TileTone.Ok
                    ValueTone.Bad -> TileTone.Bad
                    ValueTone.Warn -> TileTone.Warn
                    else -> TileTone.Neutral
                }
                ListRow(
                    MikaIcons.Shield,
                    stringResource(R.string.phone_shizuku_group),
                    subtitle = shizukuValue,
                    tone = shizukuTileTone,
                    onClick = if (shizuku.installed || shizuku.running) onGrantShizuku else onOpenShizukuGuide,
                    modifier = Modifier.testTag("phone-shizuku-status").focusHighlightTarget(SettingsFocusKey.SHIZUKU),
                ) { RowChevron() }
            }
            // 12 以下助手在跑(Shizuku/USB 命令起的)或主屏通道已授权时手机操作照样能用,不再亮「不支持」
            val tooOld = status.sdkInt < Prerequisites.MIN_SDK &&
                status.builtinShell != BuiltinShellStatus.Running && !status.screenRecording
            val focusWarning = Problem.FocusMayLeak in check.problems
            ListRow(
                MikaIcons.Phone, stringResource(R.string.settings_system_version),
                when {
                    tooOld -> stringResource(R.string.settings_android, androidRelease)
                    focusWarning -> stringResource(R.string.settings_android_focus, androidRelease)
                    else -> null
                },
                onClick = when {
                    tooOld -> ({ onProblem(Problem.SystemTooOld) })
                    focusWarning -> ({ onProblem(Problem.FocusMayLeak) })
                    else -> null
                },
            ) {
                when {
                    tooOld -> RowValue(stringResource(R.string.pill_unsupported), ValueTone.Bad)
                    focusWarning -> RowValue(stringResource(R.string.pill_available), ValueTone.Plain)
                    else -> RowValue(stringResource(R.string.settings_android, androidRelease))
                }
            }
        }
        // 12 以下没有无线调试可选;Shizuku、传输选择、手机数据和修复照样可用
        run {
            GroupLabel(stringResource(R.string.phone_channel_mode_title))
            GroupCard {
                Box(Modifier.fillMaxWidth()) {
                    // 通道三选一(自动/只用助手/只用主屏):其余页面一样用分段控件
                    val channelOptions = listOf(
                        PhoneChannelMode.Auto to stringResource(R.string.phone_channel_auto),
                        PhoneChannelMode.Helper to stringResource(R.string.phone_channel_helper),
                        PhoneChannelMode.MainScreen to stringResource(R.string.phone_channel_mainscreen),
                    )
                    SegmentedControl(
                        channelOptions.map { it.second },
                        channelOptions.indexOfFirst { it.first == channel },
                        { onSelectChannel(channelOptions[it].first) },
                        Modifier.padding(12.dp),
                        tags = channelOptions.map { "phone-channel-${it.first.name}" },
                    )
                }
            }
            FooterNote(stringResource(R.string.phone_channel_mode_sub))

            GroupLabel(stringResource(R.string.phone_transport_title))
            GroupCard {
                Box(Modifier.fillMaxWidth().focusHighlightTarget(SettingsFocusKey.SHELL_TRANSPORT)) {
                    // 12 以下没有无线调试这一档,自动(Shizuku 优先)/Shizuku 两选一
                    val options = buildList {
                        add(ShellTransport.Auto to stringResource(R.string.phone_transport_auto))
                        if (status.sdkInt >= Prerequisites.MIN_SDK) {
                            add(ShellTransport.WirelessDebugging to stringResource(R.string.phone_transport_wireless))
                        }
                        add(ShellTransport.Shizuku to stringResource(R.string.phone_transport_shizuku))
                    }
                    val selected = options.indexOfFirst { it.first == status.shellTransport }.takeIf { it >= 0 } ?: 0
                    SegmentedControl(
                        options.map { it.second },
                        selected,
                        { onSelectTransport(options[it].first) },
                        Modifier.padding(12.dp),
                        tags = options.map { "phone-transport-${it.first.name}" },
                    )
                }
            }
            FooterNote(stringResource(R.string.phone_transport_sub))

            val shizuku = status.shizuku
            val permNeeded = shizuku.running && !shizuku.permissionGranted
            GroupLabel(stringResource(R.string.phone_shizuku_group))
            GroupCard {
                val actionTitle = stringResource(
                    if (permNeeded) R.string.phone_shizuku_grant
                    else R.string.phone_shizuku_open_app
                )
                ListRow(
                    MikaIcons.Shield,
                    actionTitle,
                    // Surface the status text as subtitle when permission is needed so
                    // the user immediately understands why the row is highlighted red.
                    subtitle = if (permNeeded) stringResource(R.string.phone_shizuku_perm_needed) else null,
                    first = true,
                    tone = if (permNeeded) TileTone.Bad else TileTone.Neutral,
                    onClick = if (shizuku.installed || shizuku.running) onGrantShizuku else onOpenShizukuGuide,
                    modifier = Modifier.testTag("phone-shizuku-action"),
                ) { RowChevron() }
                if (!shizuku.installed || !shizuku.running) {
                    ListRow(
                        MikaIcons.Book,
                        stringResource(R.string.phone_shizuku_guide),
                        onClick = onOpenShizukuGuide,
                        modifier = Modifier.testTag("phone-shizuku-guide"),
                    ) { RowChevron() }
                }
            }
            FooterNote(stringResource(R.string.phone_shizuku_footer))

            PhoneDataSection()

            GroupLabel(stringResource(R.string.phone_channel))
            GroupCard {
                ListRow(MikaIcons.Link, PhoneSetupCopy.REPAIR, first = true, onClick = onRepair) {
                    RowChevron()
                }
                // 解除配对只对 12+ 的无线配对有意义
                if (status.sdkInt >= Prerequisites.MIN_SDK) {
                    val paired = status.wirelessPaired ?: (status.builtinShell != BuiltinShellStatus.NotPaired)
                    ListRow(
                        MikaIcons.Close, PhoneSetupCopy.UNPAIR,
                        titleColor = if (paired) MikaTheme.colors.bad else MikaTheme.colors.ink3,
                        tone = if (paired) TileTone.Bad else TileTone.Neutral,
                        onClick = if (paired) ({ confirmUnpair = true }) else null,
                    )
                }
            }
            DetailNote(
                PhoneSetupCopy.usageSummary(status.helperRestart),
                PhoneSetupCopy.usageNote(status.helperRestart),
                Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
            )
        }
    }
    if (confirmUnpair) {
        MikaDialog(
            onDismissRequest = { confirmUnpair = false },
            title = { Text(PhoneSetupCopy.UNPAIR_TITLE) },
            text = { Text(PhoneSetupCopy.UNPAIR_BODY) },
            confirmButton = {
                TextButton({ confirmUnpair = false; onUnpair() }) { Text(PhoneSetupCopy.UNPAIR_CONFIRM, color = MikaTheme.colors.bad) }
            },
            dismissButton = { TextButton({ confirmUnpair = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

// ---------- 通知 ----------
