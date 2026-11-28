package com.wangzan101.mika.about

import com.wangzan101.mika.R
import com.wangzan101.mika.i18n.tr
import java.net.URLEncoder

/** Mika 对外的地址都在这里:仓库、问题、检查更新用的两个来源。换地址只改这一处。 */
object MikaLinks {
    /** 本仓库(二次开发版):检查更新、问题反馈、发布页都指向这里。 */
    const val REPO = "https://github.com/cshdotcom/Mika"
    const val REPO_LABEL = "github.com/cshdotcom/Mika"
    const val README = "$REPO#readme"
    const val RELEASES = "$REPO/releases"
    const val NEW_ISSUE = "$REPO/issues/new"
    /** 原作者(上游)仓库:关于页保留入口,二次开发基于 wangzan101 的 Mika。 */
    const val UPSTREAM_REPO = "https://github.com/wangzan101/Mika"
    const val UPSTREAM_REPO_LABEL = "github.com/wangzan101/Mika"
    const val X = "https://x.com/wangzan101"
    const val X_HANDLE = "@wangzan101"
    /** 本发布的版本后缀(如 -a9):检查更新只认本版本的发布,另一条线的更新不推给这边。 */
    const val EDITION = "-a9"
    /** 检查更新只问 GitHub 发布页(不登录,每小时有次数限制);取发布列表,按 [EDITION] 挑本版本最新一条。 */
    const val LATEST_RELEASE_API = "https://api.github.com/repos/cshdotcom/Mika/releases?per_page=30"

    /** 反馈时预先填进问题模板的设备与版本信息。 */
    data class Device(
        val manufacturer: String,
        val model: String,
        val androidRelease: String,
        val sdk: Int,
        val versionName: String,
        val build: String,
    )

    /** 预先填好的问题正文:机型、安卓版本、Mika 版本三行,下面留空几段给用户写。 */
    fun issueBody(d: Device): String {
        val model = if (d.model.startsWith(d.manufacturer, ignoreCase = true)) d.model else "${d.manufacturer} ${d.model}"
        return buildString {
            append(tr(R.string.issue_body, model.trim(), d.androidRelease, d.sdk, d.versionName, d.build))
        }
    }

    /** 新建问题的地址,标题留空、正文预先填好;参数按 URL 编码(空格写成 %20)。 */
    fun issueUrl(d: Device): String = "$NEW_ISSUE?title=&body=${encode(issueBody(d))}"

    private fun encode(s: String): String = URLEncoder.encode(s, "UTF-8").replace("+", "%20")
}
