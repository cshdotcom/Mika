package com.wangzan101.mika.settings.ui

import android.content.Intent
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.wangzan101.mika.R
import com.wangzan101.mika.cap.phone.PhoneServices
import com.wangzan101.mika.core.device.shell.BuiltinShellStatus
import com.wangzan101.mika.core.device.shell.ShellTransport
import com.wangzan101.mika.cap.phone.a11y.ScreenAccessibility
import com.wangzan101.mika.i18n.tr
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import com.wangzan101.mika.ui.components.*
import com.wangzan101.mika.ui.theme.MikaIcons
import com.wangzan101.mika.ui.theme.MikaTheme
import com.wangzan101.mika.ui.theme.MikaType
import com.wangzan101.mika.vnc.VncConfig
import com.wangzan101.mika.vnc.VncController
import com.wangzan101.mika.vnc.VncProjection
import com.wangzan101.mika.vnc.VncService
import com.wangzan101.mika.vnc.VncSettings
import com.wangzan101.mika.vnc.VncSource
import com.wangzan101.mika.vnc.VncTileService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 设置 › 高级 › VNC 远程查看:同意录屏、打开 VNC、改端口/密码/清晰度、开机自启,都在这一页。
 * 录屏授权一同意,VNC(若已开)立刻拉起——和手机操作共用同一份授权,不再弹第二次。
 */
@Composable
fun VncScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val store = remember { VncSettings.get(context) }
    var config by remember { mutableStateOf(store.config()) }
    var projectionOn by remember { mutableStateOf(VncProjection.active()) }
    var a11yOn by remember { mutableStateOf(false) }
    var summary by remember { mutableStateOf<String?>(null) }
    var scaleLabel by remember { mutableStateOf(scaleText(config.scaleShort)) }
    var tileAvailable by remember { mutableStateOf(VncTileService.isAvailable(context)) }

    // 「免录屏授权的助手」:VNC 的助手画面走的就是它,启动通道(无线调试/Shizuku)与状态从这里露出来
    val shellManager = remember { runCatching { PhoneServices.of(context).shellManager }.getOrNull() }
    var helperStatus by remember { mutableStateOf<BuiltinShellStatus?>(shellManager?.engine?.status?.value) }
    var shizukuState by remember { mutableStateOf(shellManager?.shizuku?.state?.value) }
    var transport by remember { mutableStateOf(shellManager?.engine?.transport ?: ShellTransport.Auto) }

    fun refresh() {
        config = store.config()
        projectionOn = VncProjection.active()
        a11yOn = ScreenAccessibility.instance.value != null
        summary = VncService.summary()
        tileAvailable = VncTileService.isAvailable(context)
        shellManager?.refreshShizukuAsync()
        shellManager?.usbScript?.refresh()
        helperStatus = shellManager?.engine?.status?.value
        shizukuState = shellManager?.shizuku?.state?.value
        transport = shellManager?.engine?.transport ?: ShellTransport.Auto
    }

    LaunchedEffect(Unit) { withContext(Dispatchers.IO) { refresh() } }
    // 从授权框/系统设置回来时状态已经变了,回来就重读一遍
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { refresh() }

    val consent = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val data = result.data
        if (result.resultCode == android.app.Activity.RESULT_OK && data != null) {
            // 关键:同意录屏的同一刻,VNC 拉起来;授权由 AI/远程桌面共用
            VncController.onProjectionGranted(context, result.resultCode, data)
        }
        refresh()
    }
    val a11ySettings = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { refresh() }

    fun save(next: VncConfig) {
        store.save(next)
        config = next
        refresh()
    }

    PageScaffold(stringResource(R.string.vnc_title), onBack) {
        GroupLabel(stringResource(R.string.vnc_group_control))
        GroupCard {
            ListRow(
                MikaIcons.Desktop, stringResource(R.string.vnc_switch), stringResource(R.string.vnc_switch_sub),
                first = true,
                onClick = {
                    if (config.enabled) {
                        save(config.copy(enabled = false))
                        VncController.stop(context)
                    } else {
                        save(config.copy(enabled = true))
                        VncController.start(context)
                        // 开开关时:会走录屏通道才把系统的授权框拉出来(助手通道不要录屏授权),不给「开了却连不上」留机会
                        val helperUp = runCatching { PhoneServices.of(context).hub.shell.value != null }.getOrDefault(false)
                        if (!VncProjection.active() && !helperUp) consent.launch(VncProjection.consentIntent(context))
                    }
                },
            ) { MikaSwitch(config.enabled, { save(config.copy(enabled = it)) }) }
            ListRow(
                MikaIcons.Shield, stringResource(R.string.vnc_projection), stringResource(R.string.vnc_projection_sub),
                onClick = {
                    if (projectionOn) {
                        VncController.onProjectionLost(context)
                    } else {
                        consent.launch(VncProjection.consentIntent(context))
                    }
                    refresh()
                },
            ) { RowValue(if (projectionOn) tr(R.string.state_on) else tr(R.string.state_off)) }
            // 同意了录屏却拿不到投影(安卓 13/14 常见):把系统的真实原因说出来,不再让用户对着「还差一步」猜
            val grantFailure = VncProjection.lastGrantFailure()
            if (!projectionOn && grantFailure != null) {
                Text(
                    tr(R.string.vnc_projection_failed, grantFailure),
                    Modifier.fillMaxWidth().padding(start = 60.dp, end = 16.dp, bottom = 10.dp),
                    style = MikaType.Hint, color = MikaTheme.colors.warn,
                )
            }
            ListRow(
                MikaIcons.Screens, stringResource(R.string.vnc_source), stringResource(R.string.vnc_source_sub),
                onClick = {
                    val next = nextSource(config.source)
                    save(config.copy(source = next))
                },
            ) { RowValue(sourceText(context, config.source)) }
            ListRow(
                MikaIcons.Gear, stringResource(R.string.vnc_a11y), stringResource(R.string.vnc_a11y_sub),
                onClick = { a11ySettings.launch(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) },
            ) { RowValue(if (a11yOn) tr(R.string.state_on) else tr(R.string.state_off)) }
            ListRow(
                MikaIcons.Eye, stringResource(R.string.vnc_view_only), stringResource(R.string.vnc_view_only_sub),
                onClick = { save(config.copy(viewOnly = !config.viewOnly)) },
            ) { MikaSwitch(config.viewOnly, { save(config.copy(viewOnly = it)) }) }
        }
        // 免录屏授权的助手:无线调试 / Shizuku / 电脑 adb 命令,任一条都能把「助手画面」立起来,
        // 全程不弹录屏授权——引擎本就支持,这里把通道选择和状态露到 VNC 页,不用再跳去「手机操作」
        GroupLabel(stringResource(R.string.vnc_helper_group))
        GroupCard {
            // 固定分段:安卓 12+ 三选一(自动/无线调试/Shizuku),12 以下只有 自动/Shizuku
            val wireless = android.os.Build.VERSION.SDK_INT >= 31
            val options = buildList {
                add(ShellTransport.Auto to stringResource(R.string.phone_transport_auto))
                if (wireless) add(ShellTransport.WirelessDebugging to stringResource(R.string.phone_transport_wireless))
                add(ShellTransport.Shizuku to stringResource(R.string.phone_transport_shizuku))
            }
            SegmentedControl(
                options.map { it.second },
                options.indexOfFirst { it.first == transport },
                { picked ->
                    transport = options[picked].first
                    shellManager?.engine?.selectTransport(options[picked].first)
                    helperStatus = shellManager?.engine?.status?.value
                },
                Modifier.padding(12.dp),
            )
            val helperText = when (helperStatus) {
                is BuiltinShellStatus.Running -> tr(R.string.vnc_helper_running)
                is BuiltinShellStatus.Connecting -> tr(R.string.vnc_helper_connecting)
                else -> tr(R.string.vnc_helper_absent)
            }
            // Shizuku 通道下缺哪一步就照实说(复用「手机操作」页的状态文案)
            val shizukuDetail = if (transport == ShellTransport.Shizuku && helperStatus !is BuiltinShellStatus.Running) {
                val s = shizukuState
                " · " + tr(
                    when {
                        s == null || !s.installed -> R.string.phone_shizuku_not_installed
                        !s.running -> R.string.phone_shizuku_not_running
                        !s.permissionGranted -> R.string.phone_shizuku_perm_needed
                        else -> R.string.vnc_helper_connecting
                    },
                )
            } else {
                ""
            }
            ListRow(
                MikaIcons.Shield, stringResource(R.string.vnc_helper_status),
                onClick = { refresh() },
                first = true,
            ) { RowValue(helperText + shizukuDetail) }
            // 助手没在跑才亮「电脑命令」:一条 adb 起助手(免授权免配对),点一下复制
            if (helperStatus !is BuiltinShellStatus.Running) {
                val usbCommand = shellManager?.usbScript?.command()
                if (usbCommand != null) {
                    ListRow(
                        MikaIcons.Desktop, stringResource(R.string.vnc_helper_usb), usbCommand,
                        onClick = {
                            val cm = context.getSystemService(android.content.ClipboardManager::class.java)
                            cm?.setPrimaryClip(android.content.ClipData.newPlainText("vnc", usbCommand))
                            android.widget.Toast.makeText(context, tr(R.string.vnc_command_copied), android.widget.Toast.LENGTH_SHORT).show()
                        },
                    )
                }
            }
        }
        FooterNote(stringResource(R.string.vnc_helper_sub))
        GroupLabel(stringResource(R.string.vnc_group_connection))
        GroupCard {
            if (!config.viewOnly && !a11yOn) {
                Text(
                    stringResource(R.string.vnc_no_input_note),
                    Modifier.fillMaxWidth().padding(start = 60.dp, end = 16.dp, bottom = 10.dp),
                    style = MikaType.Hint, color = MikaTheme.colors.warn,
                )
            }
            InputRow(stringResource(R.string.vnc_port), config.port.toString(), { text ->
                text.toIntOrNull()?.let { save(config.copy(port = it)) }
            }, stringResource(R.string.vnc_port), keyboard = androidx.compose.ui.text.input.KeyboardType.Number)
            InputRow(stringResource(R.string.vnc_password), config.password, { text ->
                save(config.copy(password = text))
            }, stringResource(R.string.vnc_password_empty), secret = true)
            ListRow(
                MikaIcons.Screens, stringResource(R.string.vnc_scale), stringResource(R.string.vnc_scale_sub),
                onClick = {
                    val next = nextScale(config.scaleShort)
                    scaleLabel = scaleText(next)
                    save(config.copy(scaleShort = next))
                },
            ) { RowValue(scaleLabel) }
            val others = VncService.localAddresses().drop(1)
            val clipboard = context.getSystemService(android.content.ClipboardManager::class.java)
            val addressLines = listOfNotNull(
                if (VncService.isRunning()) summary else null,
                others.takeIf { it.isNotEmpty() }?.joinToString(" · ", prefix = tr(R.string.vnc_address_more)),
                tr(R.string.vnc_copy_hint),
            ).joinToString("\n")
            ListRow(
                MikaIcons.Link, stringResource(R.string.vnc_address),
                // 副行说状态(等待授权/端口被占/已核实);多网卡时把其余能连的地址也列上(Wi-Fi 在前、蜂窝在后);点一下复制首选地址
                addressLines.takeIf { it.isNotEmpty() },
                onClick = {
                    if (VncService.isRunning()) {
                        clipboard?.setPrimaryClip(android.content.ClipData.newPlainText("vnc", VncService.addressSummary(config.port)))
                        android.widget.Toast.makeText(context, tr(R.string.vnc_address_copied), android.widget.Toast.LENGTH_SHORT).show()
                    }
                },
            ) {
                RowValue(
                    when {
                        !VncService.isRunning() -> tr(R.string.vnc_address_off)
                        else -> VncService.addressSummary(config.port)
                    }
                )
            }
            // 从电脑(或任何有 adb / shell 权限的地方,含 Shizuku)一条命令远程点亮:命令给全,点一下复制
            val adbCommand = "adb shell am start-foreground-service -n ${context.packageName}/.vnc.VncService --ez enable true"
            ListRow(
                MikaIcons.Desktop, stringResource(R.string.vnc_adb_title), adbCommand,
                onClick = {
                    clipboard?.setPrimaryClip(android.content.ClipData.newPlainText("vnc", adbCommand))
                    android.widget.Toast.makeText(context, tr(R.string.vnc_command_copied), android.widget.Toast.LENGTH_SHORT).show()
                },
            )
        }
        GroupLabel(stringResource(R.string.vnc_group_persist))
        GroupCard {
            ListRow(
                MikaIcons.Clock, stringResource(R.string.vnc_boot), stringResource(R.string.vnc_boot_sub), first = true,
                onClick = { save(config.copy(bootStart = !config.bootStart)) },
            ) { MikaSwitch(config.bootStart, { save(config.copy(bootStart = it)) }) }
            // 快捷设置磁贴:默认不挂,在这里挂上;之后下拉通知栏一点就能开关远程桌面,不用打开 App
            ListRow(
                MikaIcons.Screens, stringResource(R.string.vnc_tile), stringResource(R.string.vnc_tile_sub),
                onClick = { tileAvailable = !tileAvailable; VncTileService.setAvailable(context, tileAvailable) },
            ) { MikaSwitch(tileAvailable, { tileAvailable = it; VncTileService.setAvailable(context, it) }) }
        }
    }
}

private fun nextScale(current: Int): Int {
    val scales = VncSettings.SCALES
    val index = scales.indexOf(current).let { if (it < 0) 1 else it }
    return scales[(index + 1) % scales.size]
}

/** 画面来源轮换:自动 → 无线调试助手 → 录屏授权 → 自动。 */
private fun nextSource(current: VncSource): VncSource {
    val order = listOf(VncSource.AUTO, VncSource.SHELL, VncSource.PROJECTION)
    return order[(order.indexOf(current) + 1).mod(order.size)]
}

/** 来源行现在显示哪条通道(自动模式说清「现在会用哪条」:助手在跑优先助手)。 */
private fun sourceText(context: android.content.Context, source: VncSource): String {
    val shellUp = runCatching { PhoneServices.of(context).hub.shell.value != null }.getOrDefault(false)
    val effective = VncSource.resolve(source, shellUp, VncProjection.active())
    val label = when (source) {
        VncSource.AUTO -> tr(R.string.vnc_source_auto)
        VncSource.SHELL -> tr(R.string.vnc_source_shell)
        VncSource.PROJECTION -> tr(R.string.vnc_source_projection)
    }
    return if (source == VncSource.AUTO && effective != null && effective != source) {
        "$label · " + if (effective == VncSource.SHELL) tr(R.string.vnc_source_shell) else tr(R.string.vnc_source_projection)
    } else {
        label
    }
}

private fun scaleText(value: Int): String = when (value) {
    0 -> "100%"
    360 -> "360 px"
    720 -> "720 px"
    1080 -> "1080 px"
    else -> "$value px"
}
