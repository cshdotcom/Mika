package com.wangzan101.mika.settings.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.wangzan101.mika.BuildConfig
import com.wangzan101.mika.R
import com.wangzan101.mika.cap.phone.a11y.ScreenAccessibility
import com.wangzan101.mika.cap.phone.mainscreen.MainScreenProjection
import com.wangzan101.mika.i18n.tr
import com.wangzan101.mika.ui.components.*
import com.wangzan101.mika.ui.theme.MikaIcons
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 设置 › 后台能力(增强版):把任务在后台稳稳跑完需要的几项授权集中在一起——
 * - 录屏授权(MediaProjection):安卓 12 以下手机 App 操作的主屏通道靠它读画面;
 * - 电池优化豁免:别让省电机制拦了长时间任务;开机自启已随安装授予(重启后自动恢复定时任务);
 * - 无障碍服务:主屏通道的读屏与手势输入。
 * 安卓 12 及以上走无线调试的内置助手通道,这些仍然有用但不拦任务。
 */
@Composable
fun BackgroundCapabilitiesScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    var recording by remember { mutableStateOf(MainScreenProjection.active()) }
    var batteryIgnored by remember { mutableStateOf<Boolean?>(null) }
    var a11yOn by remember { mutableStateOf(false) }
    val belowS = Build.VERSION.SDK_INT < 31

    fun refresh() {
        recording = MainScreenProjection.active()
        batteryIgnored = (context.getSystemService(PowerManager::class.java))?.isIgnoringBatteryOptimizations(context.packageName)
        a11yOn = ScreenAccessibility.instance.value != null
    }

    LaunchedEffect(Unit) { withContext(Dispatchers.IO) { refresh() } }

    val consent = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val data = result.data
        if (result.resultCode == android.app.Activity.RESULT_OK && data != null) {
            // 同一份授权交给主屏通道;VNC 记住授权并(若已开)同一刻拉起,与 AI 共用、不弹第二次
            com.wangzan101.mika.vnc.VncController.onProjectionGranted(context, result.resultCode, data)
        }
        refresh()
    }
    val battery = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { refresh() }
    val a11ySettings = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { refresh() }

    PageScaffold(stringResource(R.string.background_title), onBack) {
        GroupLabel(stringResource(R.string.background_control))
        GroupCard {
            ListRow(
                MikaIcons.Shield, stringResource(R.string.background_recording),
                stringResource(if (belowS) R.string.background_recording_sub_a11 else R.string.background_recording_sub),
                first = true, note = if (belowS) stringResource(R.string.background_recording_note) else null,
                onClick = {
                    if (recording) {
                        com.wangzan101.mika.vnc.VncController.onProjectionLost(context)
                    } else {
                        consent.launch(MainScreenProjection.consentIntent(context))
                    }
                    refresh()
                },
            ) { RowValue(if (recording) tr(R.string.background_on) else tr(R.string.background_off)) }
            ListRow(
                MikaIcons.Leaf, stringResource(R.string.background_battery),
                stringResource(R.string.background_battery_sub),
                onClick = {
                    battery.launch(
                        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${context.packageName}")),
                    )
                    refresh()
                },
            ) { RowValue(if (batteryIgnored == true) tr(R.string.background_on) else tr(R.string.background_off)) }
            ListRow(
                MikaIcons.Gear, stringResource(R.string.background_a11y),
                stringResource(R.string.background_a11y_sub),
                onClick = { a11ySettings.launch(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) },
            ) { RowValue(if (a11yOn) tr(R.string.background_on) else tr(R.string.background_off)) }
        }
        GroupLabel(stringResource(R.string.background_boot_group))
        GroupCard {
            ListRow(
                MikaIcons.Clock, stringResource(R.string.background_boot),
                stringResource(R.string.background_boot_sub), first = true,
            ) { RowValue(BuildConfig.VERSION_NAME) }
        }
    }
}
