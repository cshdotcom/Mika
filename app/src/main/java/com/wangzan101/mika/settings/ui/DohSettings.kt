package com.wangzan101.mika.settings.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.wangzan101.mika.R
import com.wangzan101.mika.cap.web.WebProxy
import com.wangzan101.mika.core.net.DohConfig
import com.wangzan101.mika.core.net.DOH_PRESETS
import com.wangzan101.mika.core.net.Doh
import com.wangzan101.mika.i18n.tr
import com.wangzan101.mika.ui.components.DetailNote
import com.wangzan101.mika.ui.components.MikaDialog
import com.wangzan101.mika.ui.components.MikaSwitch
import com.wangzan101.mika.ui.components.MikaTextField
import com.wangzan101.mika.ui.theme.MikaTheme
import com.wangzan101.mika.ui.theme.MikaType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch

/**
 * 设置 › 安全 DNS 的文案(纯函数,便于测试)。
 * [browser] 为空表示还没查浏览器这边的情况;设了网络代理时浏览器走上游,DoH 只覆盖应用请求。
 */
object DohCopy {
    val TITLE: String get() = tr(R.string.doh_title)
    val SUMMARY: String get() = tr(R.string.doh_summary)
    val SERVER_HINT: String get() = tr(R.string.doh_server_hint)
    val INVALID: String get() = tr(R.string.doh_invalid)

    /** 设置首页那一行右边:关着写「未设置」,开了写服务器地址(预设名)。 */
    fun value(config: DohConfig?): String {
        val c = config ?: return tr(R.string.settings_not_set)
        if (!c.enabled) return tr(R.string.settings_not_set)
        DOH_PRESETS.firstOrNull { it.url == c.server.trim() }?.let { return it.name }
        return c.server.trim()
    }

    /** 那一行下面的说明。 */
    fun subtitle(config: DohConfig?, browser: WebProxy.Mode?, proxySet: Boolean): String = when {
        config == null || !config.enabled -> tr(R.string.doh_row_off)
        proxySet -> tr(R.string.doh_row_upstream)
        browser == WebProxy.Mode.Unsupported -> tr(R.string.doh_row_browser_off)
        browser != null -> tr(R.string.doh_row_browser_on)
        else -> tr(R.string.doh_row_sub)
    }
}

/** 改安全 DNS:DoH 服务器(预设/自定义)+「ECH 前置域名」开关与域名列表。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DohDialog(initial: DohConfig, onDismiss: () -> Unit, onSave: (DohConfig) -> Unit) {
    var enabled by remember { mutableStateOf(initial.enabled) }
    var server by remember { mutableStateOf(initial.server) }
    var bootstrap by remember { mutableStateOf(initial.bootstrap) }
    var echEnabled by remember { mutableStateOf(initial.ech.enabled) }
    var domains by remember { mutableStateOf(initial.ech.domains.joinToString("\n")) }
    var preferIpv6 by remember { mutableStateOf(initial.preferIpv6) }
    // 服务器测速:每个预设实测一次真实解析的毫秒数(失败为 null);测之前是空表
    val scope = rememberCoroutineScope()
    val latencies = remember { mutableStateMapOf<String, Long?>() }
    var testing by remember { mutableStateOf(false) }

    val serverOk = server.isBlank() || DohConfig.validServer(server)
    // 服务器地址每行一个;填了地址但写不对时不能存
    val valid = !enabled || serverOk
    MikaDialog(
        onDismissRequest = onDismiss,
        title = { Text(DohCopy.TITLE) },
        text = {
            Column {
                DetailNote(DohCopy.SUMMARY, DohCopy.SERVER_HINT, Modifier.padding(bottom = 4.dp))
                Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(tr(R.string.doh_use), Modifier.padding(top = 12.dp))
                    MikaSwitch(enabled, { enabled = it })
                }
                // 预设一键填地址(填地址自动带 bootstrap)
                Row(Modifier.fillMaxWidth().padding(top = 2.dp)) {
                    Text(tr(R.string.doh_presets), Modifier.padding(top = 12.dp))
                }
                FlowRow(
                    Modifier.fillMaxWidth().padding(top = 4.dp).horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    DOH_PRESETS.forEach { preset ->
                        TextButton({
                            server = preset.url
                            bootstrap = preset.bootstrap
                        }) { Text(latencies[preset.url]?.let { "${preset.name} ${it} ms" } ?: preset.name, style = MikaType.Hint) }
                    }
                }
                // 一键测速:各预设并行实测一次真实解析(含建连和 TLS),延迟标在按钮上,照着最快的选
                Row(Modifier.fillMaxWidth().padding(top = 2.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(tr(R.string.doh_test_note), Modifier.padding(top = 12.dp), style = MikaType.Hint, color = MikaTheme.colors.ink3)
                    TextButton(
                        enabled = !testing,
                        onClick = {
                            testing = true
                            scope.launch {
                                DOH_PRESETS.map { preset ->
                                    async(Dispatchers.IO) { preset.url to Doh.probe(preset) }
                                }.awaitAll().forEach { (url, ms) -> latencies[url] = ms }
                                testing = false
                            }
                        },
                    ) { Text(tr(if (testing) R.string.doh_testing else R.string.doh_test)) }
                }
                MikaTextField(
                    server, { server = it; }, Modifier.fillMaxWidth().padding(top = 8.dp),
                    singleLine = true, enabled = enabled, isError = enabled && !DohConfig.validServer(server),
                    placeholder = { Text("https://dns.alidns.com/dns-query") },
                )
                if (enabled && !DohConfig.validServer(server)) {
                    Text(DohCopy.INVALID, Modifier.padding(top = 4.dp), style = MikaType.Hint, color = MikaTheme.colors.bad)
                }
                MikaTextField(
                    bootstrap, { bootstrap = it }, Modifier.fillMaxWidth().padding(top = 8.dp),
                    singleLine = true, enabled = enabled,
                    placeholder = { Text(DohCopy.SERVER_HINT) },
                )
                // IPv6 优先(与 fluxdo 的 preferIPv6 同款)
                Row(Modifier.fillMaxWidth().padding(top = 12.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                    Column(Modifier.weight(1f)) {
                        Text(tr(R.string.doh_ipv6))
                        Text(tr(R.string.doh_ipv6_sub), style = MikaType.Hint, color = MikaTheme.colors.ink3)
                    }
                    MikaSwitch(preferIpv6, { preferIpv6 = it })
                }
                Text(tr(R.string.doh_ech_title), Modifier.padding(top = 16.dp), style = MikaType.Label, color = MikaTheme.colors.ink2)
                Text(tr(R.string.doh_ech_summary), Modifier.padding(top = 4.dp), style = MikaType.Hint, color = MikaTheme.colors.ink3)
                Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(tr(R.string.doh_ech_use), Modifier.padding(top = 12.dp))
                    MikaSwitch(echEnabled, { echEnabled = it })
                }
                MikaTextField(
                    domains, { domains = it }, Modifier.fillMaxWidth().padding(top = 8.dp),
                    singleLine = false, minLines = 2, maxLines = 4, enabled = echEnabled,
                    placeholder = { Text("example.com\nanother.org") },
                )
            }
        },
        confirmButton = {
            TextButton({
                onSave(
                    DohConfig(
                        enabled = enabled && DohConfig.validServer(server),
                        server = server.trim(),
                        bootstrap = bootstrap.trim(),
                        ech = initial.ech.copy(enabled = echEnabled, domains = parseDomains(domains)),
                        preferIpv6 = preferIpv6,
                    ),
                )
            }, enabled = valid) { Text(stringResource(R.string.save)) }
        },
        dismissButton = { TextButton(onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

/** 域名列表文本(换行/逗号分隔)解析成列表;写法不对的丢弃。 */
internal fun parseDomains(text: String): List<String> =
    text.split('\n', ',', ';').map { it.trim().trimEnd('.') }
        .filter { it.isNotEmpty() && DohConfig.validDomain(it) }
        .distinct()
