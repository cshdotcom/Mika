# Mika 增强版（Enhanced / 0.1.58-e3）

基于 [wangzan101/Mika](https://github.com/wangzan101/Mika) **v0.1.51** 原版源码制作的增强发行版（`enhanced` 分支）；当前版本 **0.1.58-e3**（versionCode 5308）。
自 0.1.53-e1 起 **支持安卓九（Android 9 / API 28，`minSdk` 28）**：与安卓九版同门槛，安装即可用；所有 API>=29 调用带 Build.VERSION 门禁回退。
由 GitHub Actions 编译测试通过后自动打 tag（`v0.1.58-e3`）发 Release，APK 名 `Mika-v0.1.58-enhanced.apk`，附带 `SHA256SUMS.txt`。

与 `android9` 分支（安卓九专用适配）不同，本分支保留原版的全部系统要求，在其上做增强。

## 新增能力

### 1. 安全 DNS（DoH）与 ECH 前置域名（可自定义）

- **DoH 完整支持**：设置 › 高级 › 安全 DNS。预设 AliDNS / DNSPod / Cloudflare / Google / Quad9，或填任意自定义服务器地址（可带 bootstrap IP）。
- 覆盖两条链路：App 自身的请求（OkHttp，经 `NetProxy.sharedDns` 动态解析，查询失败自动回退系统解析），以及内置浏览器（本机 DoH 转发代理：CONNECT 隧道 + 明文 HTTP 转发，DNS 全部经 DoH 解析后再连）。
- **ECH 前置域名**（参照 fluxdo 的 `EchDnsPolicy`）：列表里域名的 DNS 查询替换为 Cloudflare 公共 ECH 入口 `cloudflare-ech.com`，再以真实主机名连接——本机 DNS 拦不住、改不了这些查询。TLS 层 ECH 需要安卓 17+ 的系统 API，应用层以该方案提供同效防护。
- **0.1.58 参照 fluxdo 补齐两项**：**IPv6 优先**开关（解析出 AAAA 就优先走 IPv6）、**服务器一键测速**（每个预设实测一次真实解析，延迟标在按钮上，照着最快的选）。

### 2. 安卓 12 以下自动主屏通道（核心增强）

原版在安卓 12 以下直接拒绝手机 App 操作（`系统过旧`）。增强版在没有无线调试的设备（Android 9 / 10 / 11）上自动切换到**主屏后备通道**（`MainScreenShell`）：

| 环节 | 原版（安卓 12+，内置助手） | 增强版后备通道（安卓 < 12） |
| --- | --- | --- |
| 画面 | 助手建私有虚拟屏 + ImageReader | **录屏（MediaProjection）镜像主屏** |
| 输入 | shell InputManager 注入 | **无障碍手势**（点按/滑动/返回/主页/多任务） |
| 文字输入 | shell ASCII 键盘 | 无障碍焦点 SET_TEXT |
| 打开 App | 助手 startApp 到虚拟屏 | 主屏 startActivity（任务过程用户可见），启动后核实目标窗口真的上了屏才报成功 |
| 剪贴板 | shell 身份设置 | App 身份 ClipboardManager（部分系统弹「已复制」） |

- 使用条件：无障碍服务已开启 + 在设置 › 后台能力 里完成一次录屏授权。
- **安卓 10+ 的硬前提（0.1.58 修复的根因）**：用户一同意录屏，就拉起一个 `mediaProjection` 类型的前台服务（`ProjectionHolderService`）一直持住投影，授权撤了才收。之前缺这一步，安卓 10–13 上镜像屏建不出来：AI 打不开应用、看不到画面、工具全部报错。它同时就是「无 Shizuku 的保活链」：录屏 + 无障碍授权过 → 前台服务常驻、进程留在后台、投影不丢，关屏、切后台、任务反复用都不用再授。
- **录屏授权跟着进程活**：授权票据是系统交到进程里的 Binder，手机重启、进程被杀后任何安卓版本都要重新同意一次（系统规则，落盘存不下来）。进程重新起来后一打开 Mika，系统录屏框自动弹回来（VNC 开着、或以前同意过录屏就弹），点一下「开始」远程桌面和主屏通道同时恢复。
- 后备通道上的任务在真实主屏执行，操作过程对用户可见；AI 在主屏操控时胶囊/卡片不再整个消失，收成右上角一颗小圆点（点它随时强制展开），任务结束自动恢复；助手通道（有自己的虚拟屏）不收。
0.1.58 还修了「点小圆点没反应」的根子：窗口显隐现在每轮渲染都重新对齐——之前点小圆点只是收掉圆点，三个窗口仍停在「不可见」，要等下一次避让变化才回来。
- 安卓 12 及以上不变：优先走无线调试的内置助手通道（虚拟屏、不被打扰），主屏通道仅在版本不够时自动启用。

### 3. 后台能力（强力后台）

设置 › 高级 › 后台能力，集中授权：

- **录屏授权**（主屏通道与 VNC 共用，一键同意）
- **电池优化豁免**（`REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`，点行弹出系统豁免对话框）
- **无障碍服务**状态与直达设置入口
- **开机自启动**：`RECEIVE_BOOT_COMPLETED` 随安装授予，重启后定时任务与闹钟经既有 `BootRestoreReceiver` 自动恢复

### 4. 内置 VNC 远程桌面

设置 › 高级 › VNC 远程桌面：同意录屏 → 打开开关 → 电脑上的 VNC 客户端（TigerVNC / TightVNC / AVNC / noVNC 等）连 `手机IP:5900`。

- 画面：Zlib 压缩 + 32px 瓦片差量；短边 360/720/1080 或原始分辨率可选
- 输入：鼠标点按、拖动、滚轮、右键 = 返回、文字输入，走无障碍服务（「只看不操作」可关）
- 连接地址页把所有能连的地址都列出来（Wi-Fi 在前、蜂窝在后），点一下复制

**激活方案（全部方式）**

| 方式 | 命令 / 操作 | 说明 |
| --- | --- | --- |
| 手机上 | 设置 › 高级 › VNC 打开开关 | 没授过录屏会直接弹系统授权框 |
| 开机自启 | 设置 › 高级 › VNC › 开机自启（默认开） | 开机广播把服务拉起来守着；重启后系统要重新同意录屏，停在「等待授权」 |
| 打开 Mika 时 | 打开 App 即可 | VNC 开着而服务没在跑，自动拉起；授权没了就把系统录屏框弹回来，点「开始」即恢复 |
| 快捷设置磁贴 | 设置 › 高级 › VNC › 快捷设置磁贴挂上后，下拉通知栏一点 | 不用打开 App，一点开关远程桌面 |
| 桌面快捷方式 | 桌面长按 Mika 图标 → 「远程桌面」 | 直达 VNC 设置页，顺手把 VNC 拉起来 |
| 电脑 adb 点亮 | `adb shell am start-foreground-service -n com.wangzan101.mika/.vnc.VncService --ez enable true` | 不论手机上的开关是开是关都点亮；可加 `--ei port 5900` 改端口 |
| 电脑 adb 关停 | `adb shell am start-foreground-service -n com.wangzan101.mika/.vnc.VncService --ez enable false` | 等同把开关关掉 |
| Shizuku 的 shell | 同上两条命令去掉开头的 `adb shell ` | shell 身份不受「后台不许起前台服务」限制（安卓 12+） |

上面两条 adb 命令在 VNC 设置页里有一行，点一下就复制。前提：手机上同意过一次录屏。手机重启后系统一律要重新同意录屏（任何 App 都绕不过的系统规则）：此时服务停在「等待授权」，打开一次 Mika、系统录屏框自动弹出，点一下「开始」即可。

AI 助手（完整管线）的激活：装 Shizuku（有线调试）激活一次并在 Shizuku 里给 Mika 授权，或电脑连着时跑引导页「激活助手」给出的 USB 一条命令（`adb shell sh …`），或 root；都没有时任务自动落到主屏通道。

「设置手机操作」引导的无障碍一步是四行编号图示（系统设置 → 无障碍 → 已下载的应用 → 打开 Mika 的开关），附各家系统入口名字差异一句；也可以把系统的「无障碍快捷方式/按钮」指向 Mika，之后长按两个音量键随时开关 Mika 的无障碍。

### 5. 版本标识

`0.1.58-e3`（versionCode 5308），与原版同源但版本独立演进；关于页与自动更新按后缀 `-e3` 过滤本仓库的发行。

## 构建

```bash
./gradlew :app:testDebugUnitTest :app:assembleDebug
# 本地门禁：./gradlew :app:lintDebug && bash tools/api_audit.sh
```

GitHub Actions：`.github/workflows/enhanced.yml`，推 `enhanced` 分支自动跑单元测试 + 打包，全绿后自动打 tag 并建 Release 挂 APK（`Mika-v0.1.58-enhanced.apk`）。

## 状态说明

CI 编译与单元测试通过即发行。主屏通道在真机上的行为以实际为准（各厂商对录屏、无障碍、后台的限制差异大），发现问题欢迎提 issue。

上游协议：Apache-2.0，遵循上游 LICENSE / NOTICE。
