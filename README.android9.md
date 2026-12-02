# Mika 安卓九版（Android 9 / API 28）

基于 [wangzan101/Mika](https://github.com/wangzan101/Mika) 源码制作的 Android 9 适配版；当前版本 **0.1.67-a9**（versionCode 5217）。
由 GitHub Actions 编译测试通过后自动打 tag 发 Release，APK 名 `Mika-v0.1.67-android9.apk`，附带 `SHA256SUMS.txt`。

> 与官方源码的完整改动档案见仓库 [`CHANGES.md`](CHANGES.md)（改动细节与代码位置按版本倒序记录，每次修改都会追加）。

## 适配内容

- `minSdk 29 → 28`：安卓 9.0 可安装运行；API 29+ 行为不变
- 内置浏览器（WebView）完整可用；安卓九上下载落到应用专属目录 `Android/data/com.wangzan101.mika/files/Download`
- 所有 API 29+ 调用逐一门禁（CI 两道关卡：NewApi lint 强制门禁 + `tools/api_audit.sh` 高危符号审计）

## 手机操作（AI 操控手机）的三条通道

| 通道 | 需要什么 | 适合 |
| --- | --- | --- |
| 助手通道（完整管线，自己的虚拟屏，不打扰主屏） | Shizuku（电脑经 USB 调试激活一次，并在 Shizuku 里给 Mika 授权）；或电脑连着时跑引导页给出的 USB 一条命令（`adb shell sh …`）；或 root | 推荐先试这个 |
| 主屏通道（录屏镜像读画面 + 无障碍手势） | 录屏授权 + 无障碍服务，设置 › 高级 › 后台能力 一处授权（与 VNC 共用） | 没有助手时自动落到这里 |

主屏通道在 0.1.58 补上了安卓 10+ 的硬前提：用户一同意录屏，就拉起一个 `mediaProjection` 类型的前台服务（`ProjectionHolderService`）一直持住投影，授权撤了才收。之前正是因为缺这一步，安卓 10–13 上镜像屏建不出来：AI 打不开应用、看不到画面、工具全部报错。安卓 9 没有这个硬要求，不起这个服务、也不挂通知。它同时就是「无 Shizuku 的保活链」：录屏 + 无障碍授权过 → 前台服务常驻、进程留在后台、投影不丢，关屏、切后台、任务反复用都不用再授。

录屏授权是系统交到进程里的一张票据，只能跟着进程活——手机重启、进程被杀后，**任何安卓版本**都要重新同意一次（系统规则，落盘存不下来）。所以自动化做到这一步：进程重新起来后，用户一打开 Mika，系统的录屏框就自动弹回来（VNC 开着、或以前同意过录屏就弹），点一下「开始」，远程桌面和主屏通道同时恢复，不用再进设置页找。

AI 在主屏操控时，胶囊/卡片不再整个消失，收成右上角一颗小圆点（点它随时强制展开），任务结束自动恢复；助手通道不收。
0.1.58 还修了「点小圆点没反应」的根子：窗口显隐现在每轮渲染都重新对齐——之前点小圆点只是收掉圆点，三个窗口仍停在「不可见」，要等下一次避让变化才回来。

## VNC 远程桌面

设置 › 高级 › VNC 远程桌面：同意录屏 → 打开开关 → 电脑上的 VNC 客户端（TigerVNC / TightVNC / AVNC / noVNC 等）连 `手机IP:5900`。

- 画面：Zlib 压缩 + 32px 瓦片差量；短边 360/720/1080 或原始分辨率可选
- 输入：鼠标点按、拖动、滚轮、右键 = 返回、文字输入，走无障碍服务（「只看不操作」可关）
- 连接地址页把所有能连的地址都列出来（Wi-Fi 在前、蜂窝在后），点一下复制
- 录屏授权跟着进程活：进程在（前台服务保活）就不用再授；手机重启或进程被杀后打开一次 Mika，系统录屏框自动弹回来，点一下「开始」即恢复（各安卓版本皆然）

### 激活方案（全部方式）

| 方式 | 命令 / 操作 | 说明 |
| --- | --- | --- |
| 手机上 | 设置 › 高级 › VNC 打开开关 | 没授过录屏会直接弹系统授权框 |
| 开机自启 | 设置 › 高级 › VNC › 开机自启（默认开） | 开机广播把服务拉起来守着；重启后系统要重新同意录屏，停在「等待授权」 |
| 打开 Mika 时 | 打开 App 即可 | VNC 开着而服务没在跑，自动拉起；授权没了就把系统录屏框弹回来，点「开始」即恢复 |
| 快捷设置磁贴 | 设置 › 高级 › VNC › 快捷设置磁贴挂上后，下拉通知栏一点 | 不用打开 App，一点开关远程桌面 |
| 桌面快捷方式 | 桌面长按 Mika 图标 → 「远程桌面」 | 直达 VNC 设置页，顺手把 VNC 拉起来 |
| 电脑 adb 点亮 | `adb shell am start-foreground-service -n com.wangzan101.mika/.vnc.VncService --ez enable true` | 不论手机上的开关是开是关都点亮（等同把开关打开）；可加 `--ei port 5900` 改端口 |
| 电脑 adb 关停 | `adb shell am start-foreground-service -n com.wangzan101.mika/.vnc.VncService --ez enable false` | 等同把开关关掉 |
| Shizuku 的 shell | 同上两条命令去掉开头的 `adb shell ` | shell 身份不受「后台不许起前台服务」限制（安卓 12+） |

上面两条 adb 命令在 VNC 设置页里有一行，点一下就复制。前提：手机上同意过一次录屏。手机重启后系统一律要重新同意录屏（任何 App 都绕不过的系统规则）：此时服务停在「等待授权」，打开一次 Mika、系统录屏框自动弹出，点一下「开始」即可。

AI 助手（完整管线）的激活：装 Shizuku 经电脑 USB 调试激活一次并在 Shizuku 里给 Mika 授权，或电脑连着时跑引导页「激活助手」给出的 USB 一条命令（`adb shell sh …`），或 root；都没有时任务自动落到主屏通道。

「设置手机操作」引导的无障碍一步是四行编号图示（系统设置 → 无障碍 → 已下载的应用 → 打开 Mika 的开关），附各家系统入口名字差异一句；也可以把系统的「无障碍快捷方式/按钮」指向 Mika，之后长按两个音量键随时开关 Mika 的无障碍。

## 安全 DNS（DoH）与 ECH 前置域名

设置 › 高级 › 安全 DNS：DoH 预设（AliDNS / DNSPod / Cloudflare / Google / Quad9）或自定义地址 + bootstrap IP；ECH 前置域名列表（DNS 查询换成 cloudflare-ech.com，再以真实主机名连接，与 fluxdo 同款）。
0.1.58 参照 fluxdo 补齐：**IPv6 优先**开关、**服务器一键测速**（每个预设实测一次真实解析，延迟标在按钮上）。
TLS 层 ECH 需要安卓 17+ 的 WebView API，本版做不了。

## 构建

```bash
./gradlew :app:testDebugUnitTest :app:assembleDebug
# 产物：app/build/outputs/apk/debug/app-debug.apk
# 本地门禁：./gradlew :app:lintDebug && bash tools/api_audit.sh
```

## 状态说明

- 安卓九上无线调试不可用（系统没有），助手通道走 Shizuku / USB 命令 / root
- 真机行为以实际为准；CI 编译与单测通过后自动发行
