# 分叉改动全记录（CHANGES.md）

> **本文件是本仓库（cshdotcom/Mika，fork 自 [wangzan101/Mika](https://github.com/wangzan101/Mika)）相对官方源码的完整改动档案。**
> 目的：把每一条改动「改了什么、为什么改、代码在哪」钉在仓库里，防止上下文丢失后源码状态错乱、重复或冲突修改。
> **规则：之后的每次修改都必须在本文末尾「按版本倒序」追加新条目**（新条目插在改动史顶部），与提交一一对应。
>
> 两条发行分支 `android9`（-a9，versionCode 5217 起）与 `enhanced`（-e3，versionCode 5317 起）**内容完全一致**，仅以下「身份文件」不同，改动在这两棵树之间逐字同步（合并冲突解决与逐行取舍保持一致）：
> - `app/build.gradle.kts` 的 `versionCode` / `versionName`（a9 与 e3 各自升位）
> - `app/src/main/java/com/wangzan101/mika/about/MikaLinks.kt` 的 `EDITION`（`-a9` / `-e3`）与更新来源行为
> - `.github/workflows/android9.yml` 与 `enhanced.yml`（资产名、发行说明措辞各自成文）
> - `README.android9.md` / README 徽标与版本行
> 其余任何文件（含本文件）两分支内容保持一致；本文件的 e3 侧仅在身份描述上差异。

---

## 基线与版本现状

- **分叉基线（merge-base）**：官方 `main` 的 `834f331a`（官方 v0.1.52 发布点之后 46 提交处；此前多次合并的官方线合计 125 提交，见提交 `10c42c59`、`91dbe390`、`14efc8d0`）。
- **官方对照读法**：`git diff 834f331a..HEAD` 即「本发行相对官方的全部净改动」；`git log --oneline 834f331a..HEAD` 为本方全部提交（截至本文件撰写共 60+ 提交）。
- **版本现状**：`android9` = `0.1.67-a9`（versionCode **5217**）；`enhanced` = `0.1.67-e3`（versionCode **5317**）。BETA=false（正式版）。
- **门禁**：CI 每次 push 跑 单测 `:app:testDebugUnitTest` → `:app:lintDebug`（`[NewApi]` 零容忍）→ `tools/api_audit.sh`（17 个高危符号零输出）；全绿后自动打 tag（`v0.1.67-a9` / `v0.1.67-e3`）并发行 APK + 群控脚本 + SHA256SUMS。

---

## 改动史（版本倒序）

### 0.1.67（本提交）——Debug 模式与错误日志系统 + VNC 协议加固

**背景**：用户反馈「合并新源码后引入很多错误：手机连接配置项不起作用、免授权无效、VNC 连上、桌面出来后突然报意外错误」，并要求 ① 基于最新源码复查安卓 9 回退；② 增加仓库内完整改动记录（即本文件）；③ 增加 Debug 模式驱动的错误日志系统（详细交互规格见下）。0.1.66 已修复的更新器死循环与 12 以下操控选项见下节。

#### A. 错误日志系统（新增 `app/src/main/java/com/wangzan101/mika/log/` 包）

| 文件 | 职责 |
| --- | --- |
| `log/ErrorLogStore.kt` | 纯 JVM 存储：`filesDir/logs/error-log.txt` 一行一条（`id\tatMs\tlevel\ttag\tmessage\tstack`，字段内 `\t`/换行转义），坏行丢弃不致命；容量上限 **2000 条/约 4MB**（超限删最旧）；`prune(olderThanMs)` 保留时长清理；`changes: StateFlow<Long>` 版本号供界面实时刷新；`ErrorLogQuery`（级别/仅崩溃/搜索词）纯函数过滤。**单测**：`app/src/test/java/com/wangzan101/mika/log/ErrorLogStoreTest.kt`（9 例：顺序、转义往返、坏行、清空、保留策略、容量、查询组合、导出文本） |
| `log/ErrorLog.kt` | 门面与设置：`SharedPreferences("error_log")` 存 `debug`（总开关）/`warn_too`（仅 Error / Error+Warn）/`retention_days`（1/3/7/30/0=永久）/`seen_crash`（崩溃已看标记）。采集入口 `capture`（Error）/`warn`（按级别开关）在单线程 executor 排队；**未捕获崩溃**处理器（`installCrashHandler`）同步写盘 + **fsync** 后才交回系统处理器，保证进程死前最后一条完整落地；`unseenCrash()`/`markCrashesSeen()` 供启动提示 |
| `log/ui/ErrorLogsScreen.kt` | 日志查看页（设置 › 高级 › Debug 模式 › 错误日志）：**默认只展示错误类**（Error/崩溃；Warn 由设置档决定），「仅错误 / 全部日志」一键切换即时刷新；搜索框匹配报错文字/异常类名/Tag；「仅崩溃」一档；**实时滚动**（新错误自动到底、手动上滑暂停、计数提示+「回到最新」恢复）；单条长按菜单【复制内容】【复制完整堆栈】；批量【导出】走系统分享（失败弹窗给原因）、【清空】二次确认；堆栈折叠/展开；页脚兜底说明（未经应用收集入口的底层/系统异常需系统 Logcat 查看） |
| 字符串 | `app/src/main/res/values*/strings_log.xml` **× 13 语言目录全量**（values/-zh/-b+zh+Hant/ar/es/fa/in/ja/ko/pt/ru/tr/vi），占位符 `%1$d`/`%1$s` 各语言一致 |
| 设置入口 | `settings/ui/SettingsScreen.kt` 的 `AdvancedSettingsContent` 新增「调试与错误日志」分组（**正式版也可见**，不锁在 DEBUG 构建的开发者选项里）：Debug 模式开关（含说明文字「开启后捕获业务报错、异常堆栈、未捕获崩溃；普通信息日志不强制记录；关闭则不再新增错误日志，旧日志保留」）、级别二选一（SegmentedControl）、保留时长点按轮换（1/3/7/30 天/永久 + 容量上限提示）、错误日志入口行 |
| 启动崩溃提示 | `ui/MainActivity.kt` 的 `MikaRoot`：启动时若有未看过的崩溃记录，弹窗「检测到崩溃错误日志」→【查看】进设置›高级›错误日志页 /【跳过】；两键都 `markCrashesSeen()`，下次启动不再提示。`SettingsPage.Logs` 新页（`settings/ui/SettingsNavigation.kt`，parent=Developer），`SettingsScreen` 增加 `openLogs`/`onLogsOpened` 直达参数（对齐 openVnc 模式） |

**采集接线**（业务错误 → 日志，均受 Debug 开关门控）：
- `MikaApp.onCreate`：装崩溃处理器 + 启动时按保留时长/容量清理。
- `task/TaskLaunchOps.kt`：任务失败四个 catch 臂（RemoteException=shell 死、UnattendedLockException、AppAccessDenied、通用 Exception 带完整堆栈）。
- `vnc/VncServer.kt`：会话以**非 IO 异常**收场（协议解析/压缩等服务端自己的错）→ 记 `vnc` 条目；IO 异常=客户端断线不算错。
- `vnc/VncService.kt`：端口被占记 Error；等画面来源的真实原因记 Warn（仅 Error+Warn 档）。
- `cap/phone/setup/BuiltinShellManager.kt`：引擎状态进入 Failed → 记 `phone`（「连上了但没能准备好」一类从此有据可查）。

#### B. VNC 协议加固（`vnc/VncServer.kt`，修「连上、桌面出来后突然被关」）

旧代码对一切不认识的客户端消息一律 `throw IOException("unknown message")` 断线。0.1.67 按 RFB 消息注册表（IANA）补齐三类常见扩展的**安全解析**：
- **248 ClientFence**（TigerVNC/gtk 家族，RTT 测量）：解析 3 空位 + flags u8 + 长度 u64(≤64) + 载荷；带 Request 位(0x01) 的回一条同格式 Fence 应答（Request 位清零）——流不掉队、会话不断。
- **150 EnableContinuousUpdates**（TightVNC 家族）：解析 9 字节定长后**立即回 150 EndOfContinuousUpdates** 把客户端赶回轮询模式——不回的话客户端从此不再发更新请求，画面冻在第一帧（正是「连上却再也不更新」的一类根子）。
- **251 SetDesktopSize**（Pierre Ossman 扩展）：解析 9 字节头（x/y/w/h u16 + flags u8）+ 屏幕数 u8 + 每屏 16 字节后忽略（手机屏幕不可能跟着客户端改尺寸）。
其余未知消息仍断线（长度未知无法安全跳过，符合协议要求）。常量集中在 companion（`MSG_CLIENT_FENCE` 等）。

#### C. 主屏通道 API 守卫（`cap/phone/mainscreen/MainScreenProjection.kt`）

`MediaProjection.registerCallback`/`MediaProjection.Callback` 均为 **API 34**（安卓 14）新增：旧代码靠 `runCatching` 吞 `NoSuchMethodError`/`NoClassDefFoundError`。现改为显式 `SDK_INT >= 34` 分支，≤13 不再尝试（投影被系统收走由界面 active 状态与下一次使用如实报出），与安卓 9-13 行为一致且不再依赖被吞的链接错误。

#### D. 复核结论（用户报告项逐条对账）

- 「手机连接配置项不起作用」：0.1.66 已把 设置›手机操作 全版本可达、传输档按 12+ 裁、操控模式三选一接线到任务管线（见下节）；本版复核确认 `flags.phoneChannel()` 在 `task/RunPhoneStage.kt:136` 真被消费（Auto=助手优先、12 以下自动退主屏；Helper/MainScreen 为用户指定单一通道），非摆设。
- 「免授权没效果」：0.1.66 修复 HelperProcess 在安卓 <12 的交接（3 参 provider `call(method,arg,extras)`，见下节）；配合本版 `BuiltinShellManager` 失败采集，交接失败会给出真实原因。
- 「开发者选项很多功能用不了」：安卓 12 以下系统里本就没有「无线调试」——0.1.65 起该步在 `core` 的 `PhoneSetupFlow` 换义为「激活助手」（Shizuku 就绪自动打勾，USB 命令/Shizuku/root 任一通道起助手），配对步记跳过。
- 「VNC 连上桌面出来后突然报意外错误」：见上 B 的协议加固；同时 0.1.67 起此类意外错误会带完整堆栈进错误日志（设置›高级›错误日志），下一次反馈可直接给出定位线索。
- **提交研读**：按用户要求通读了 `834f331a..HEAD` 全部提交，未发现逻辑重复或冲突的遗留（历史上三处编译级冲突——`a3c2467d` 字符串块插错位置、`1b65081f` VncService 双 companion、`7fd7fcb5` 29-33 前台服务三参——均已在各自提交内修复）；`values-in` 曾缺 96 键也已补齐（`4f6bdeb6`）。

---

### 0.1.66 —— 更新器死循环根治 + 安卓 12 以下操控选项补全

**用户报告**：应用内更新下载完成后卡住、随后整包重新下载、循环往复，始终进不了安装状态。

**根因与修复**（提交 `7868e2a1`，测试修正 `52fd1bb5`；enhanced 侧 `45b6d50a`/`c0d691a3`）：
- 「与来源无关」的校验拒绝（版本不比已装新、签名不同、包内版本与发布不符）此前会触发**换源整包重下**——换源重下的还是同一个包，必然再被拒，形成死循环。现引入 `download/VerifiedDownload.kt` 的 `IntrinsicRejection` 标记接口：校验器抛它 → 不换源、任务立即终止、原因随进度带出。
- `about/ApkIntegrity.kt`：`ApkRejected.Reason` 增加 `Version`；`intrinsic = this != Corrupt`（字节级损坏仍照常换源）；新增 `ApkIntrinsicRejected` 包装类实现 `IntrinsicRejection`；`requireReleaseVersion` 版本不符改抛 `Version` 拒绝。
- `about/ApkUpdater.kt`：镜像自管下载的校验回调把 intrinsic 的 `ApkRejected` 包一层；`ApkDownloadState` 增加 `rejection` 字段给界面。
- `about/AutomaticUpdates.kt`：`reject(release)` 记住被拒发布 URL（SharedPreferences `rejected` 键），同会话/跨启动不再自动重下；手动下载不受影响。
- `about/ui/UpdateDownloadControls.kt`：下载停在 100% 时明确显示「正在校验下载的安装包」；失败原因按 `rejection` 细分文案（新增 `about_update_bad_version`）。
- `cap/phone/shell/HelperProcess.kt`：**安卓 12 以下助手交接**——`call(AttributionSource,…)` 5 参是 12+ 才有；<12 改走 API 1 起就有的 3 参 `call(method, arg, extras)`（HandoffProvider 实现的正是它）。这是「电脑 USB 命令/root 起的助手交接不上」的修复。
- `settings/ui/PhoneOpsScreen.kt`：助手/Shizuku 行全版本列出（12+ 无线调试起、12 以下 Shizuku/USB 命令起的是同一条助手管线）；12 以下隐藏「解除配对」行；传输选择 12 以下去掉无线调试档；系统版本行只在「助手没跑且主屏通道也没授权」时才亮「不支持」。新增**操控模式**分段控件（Auto/只用助手/只用主屏，`settings/PhoneChannelMode.kt` + `FeatureFlags.phoneChannel()/setPhoneChannel`）。
- `task/RunPhoneStage.kt`：通道选择真正接入任务管线（见上）。
- `settings/ui/RecoverySection.kt` + `SettingsScreen.kt`：恢复与修复页 12 以下可达（无线调试自动恢复项按 12+ 裁）。
- `about/DiagnosticsCollector.kt`：`SetupInputs.wirelessCapable = sdkInt >= 12`、`shizukuReady` 真实传入；`PhoneSetupScreen/PhoneSetupCopy` 携带 `wirelessCapable`（12 以下激活步的「遇到问题」按 USB/Shizuku 的路数说）。
- core 的 `PhoneSetupFlow.kt`（0.1.65 已备）：12 以下「无线调试」步换义「激活助手」（detected=Shizuku 就绪）、配对步记跳过；**单测** `core/…/PhoneSetupFlowTest.kt`。
- 字符串：`about_update_verifying` / `about_update_bad_version` × 13 语言（`strings_about.xml`）。
- **单测**：`VerifiedDownloadTest`（intrinsic 不换源、任务失败原因带出）、`ProxiedApkDownloadTest`（状态带拒绝原因）、`ApkIntegrityTest`（intrinsic 标记/包装）。
- 发版：`bdd14b51` 升位 5216 / `0.1.66-a9`；tag `v0.1.66-a9`（及 e3 侧 5316）已发行。

### 0.1.65 —— 官方 v0.1.52 后 46 提交合并 + 测试稳定性

- `14efc8d0`：合并官方 main 到 `834f331a`（AI 电话本机加密录音、定时任务跑完自动退出、远程任务锁屏自解锁、手机操作引导页改简约列表、胶囊扇形启动器、默认助理入口/Anthropic 列模型/MCP 子代理修复、繁中通话收尾判定、Gemini /v1beta 双拼修复等）。冲突取舍：语言并集、胶囊两特性并存、引导页重写+两点重放、字段并集；**VNC 全线保留**。
- `a653a573`：修 CapsulePreviewTest 偶发未捕获异常根因（被取消的下载协程在测试收尾后走 catch 调 `android.util.Log`，JVM 单测未 mock 必抛，异常经 stderr 归到下一个测试头上）——`testOptions.unitTests.returnDefaultValues = true` + `WebDownloadsTest` 收尾 `cancelAndJoin`（`14af1241` 补导入）双保险。
- `d7196f98`：`PhoneSetupContent` 加 `wirelessCapable` 参数（hoist 在 Screen、用点在 Content）。

### 0.1.63–0.1.64 —— 固定签名、群控脚本、官方 125 提交大合并

- `10c42c59`/`91dbe390`：合并官方 0.1.52 线 125 提交（助手面板、系统内录音频、后台读剪贴板、按 SIM 发短信、默认数字助理、启动广告跳过、手机座位）——32 处冲突逐个取舍，VNC 全线保留、两边功能都在；`api_audit` 零输出 / NewApi 0 / 单测 4294 全绿。
- `b3525696`：0.1.63 固定正式签名（`keystore/` 入库，按仓库所有者要求；缺失时回退默认不失败——不碰签名密钥是硬约束，此为仓库自带）+ 电脑群控脚本发行附件（`tools/pc/mika-activate.sh/.ps1`，参数表见 `tools/pc/README.md`：`--interval`/`--vnc-port`/`--no-vnc`/`--no-helper`/`--no-a11y`/`--package`/`--settle`/`--adb`/`--log`）。
- `d018355b`：群控脚本批量升级（全部在线设备并行、单台出错只记日志不拦别人）；`53a3c777` 发行附件带脚本与 SHA256SUMS。
- `bc5e6117`：0.1.64 正式版（关于页去 Beta 标记，`BETA=false`）。
- `6383c4e4`/`5aadc25b`：CI 内存（Kotlin 守护进程 5g、测试与出包拆两次顺序调用）。

### 0.1.59–0.1.62 —— VNC 全链路修复（多轮真机反馈闭环）

按用户各轮反馈逐个根治（VNC 是本分叉新增的整块能力，官方源码没有，对照时可整包阅读 `vnc/` 目录）：
- `94636dc0`（0.1.53 时代）：新增 VNC 远程桌面——与 AI 共用录屏授权的一体化方案（`VncServer` RFB3.8 服务器、`VncCapture` 双通道画面、`VncInput` 无障碍输入、`VncService` 前台服务、`VncSettings`、`VncTileService` 磁贴、`VncBootReceiver`、`VncController` 编排）。
- `73cc6049`（0.1.59）：版本号解析错位一位导致 3.7/3.8 客户端全被按 3.3 应答、握手必然失败（「VNC 用不了」的根因）；VNC-Auth 失败路径先 flush 再断线；尊重客户端 SetPixelFormat（16/24/32bpp、大小端、位移缩放）；容忍 QEMU 扩展键盘消息；附 JVM 全链路模拟测试（`scripts/vnc_sim`）。
- `ba8e7cce`（0.1.60）：画面来源三档（自动/无线调试助手/录屏），修「死活给不了授权」；助手通道=镜像屏不要录屏授权（`IMikaShell.createMirrorDisplay`）。
- `b3ff3458`（0.1.61）：本地全链仿真发现的转屏通知协议值修正 + 看门狗重设计（「一段时间没新帧」不再当故障——静态画面本来就不出新帧，误报会反复重挂）。
- `98314417`（0.1.62）：连上即被踢的两个根子——①扩展剪贴板长度字高 4 位是标志位（负数被当非法长度断会话）；②助手换实例时整个拆服务器把所有客户端踢下线（改为仅 `capture.refresh()` 重挂镜像）。
- `f92b9b0f`（0.1.58）：主屏通道根因（持投影前台服务是安卓 10+ 建镜像屏的硬前提，`ProjectionHolderService`）；VNC 帧尺寸/像素格式/握手限时/地址排序修正；adb/Shizuku 可直接点亮/关停/改端口；录屏授权重启后如实重新同意（打开 App 自动弹系统录屏框）；本地地址按把握排序（Wi-Fi 最前、蜂窝 10.x 不再抢前）。
- `35431374`：悬浮窗显隐每轮渲染重对齐；VNC 磁贴与桌面快捷方式；无障碍开启可视化指导。
- `eade447b`：**移除**安全 DNS（DoH/ECH 前置）——OkHttp/Conscrypt 无 TLS 层 ECH 能力，仅 DNS 前置挡不住 SNI 封锁；按用户指示删除（此前 `74ca482c`/`9104e2d8`/`011fa49a`/`959cac89` 引入并多轮修复的 DoH 链路整体退役，NetProxy/WebProxy 接线清理，系统解析照旧）。**如未来重提此能力，先读该提交的删除说明。**

### 0.1.53–0.1.58 —— 安卓九适配基座

- `e48b1aa8`（0.1.53 基线）：`minSdk 29 → 28`；浏览器下载应用自管到应用专属目录（`Android/data/.../Download`，零存储权限）；沙箱前台服务 API<29 回退。
- `c2172482`/`a5f26401`：安卓九启动即闪退的真机日志定位 + 36 处 API≥29 未门禁调用补 `Build.VERSION` 回退 + 全量 NewApi 校对；**CI 双门禁**（`[NewApi]` lint 零容忍 + `tools/api_audit.sh` 17 个高危符号审计，符号表按真机崩溃逐个补录）。
- `7fd7fcb5`：29-33 前台服务改两参（`specialUse` 类型低于 34 会抛异常）；VNC 密码逐键不再重启服务器；指针状态 volatile。
- `ff839de9`（0.1.56）：安卓≤11 操控解禁、主屏通道、手动操控模式（详见 README.android9.md 通道表）。
- `7919d21c`：主屏通道 AI 读不到屏幕内容根因——镜像屏号不能当任务屏号，任务屏报主屏本身，无障碍树/元素/ref/手势/事件/输入整条原生机制生效。
- `98afe8a3`：官方主线按 minSdk 29 写的三处 API 的 28 回退（`isEmergencyNumber` Q+、`registerFrameCommitCallback` Q+、`TaskInfo.taskId` Q+ 用 `RecentTaskInfo.id`）。
- `3c8264f1`：两条下载白名单语义区分（语音包清单按上游放行 / 更新包入口显式拒绝上游，`DownloadUrls.requireRelease(allowUpstream)`）。

---

## 与官方源码的差异读法（速查）

1. `git diff 834f331a..HEAD --stat` —— 净改动文件面（核心集中在：`vnc/` 整包新增、`cap/phone/`（mainscreen/shell）、`task/RunPhoneStage.kt`、`settings/ui/Phone*.kt`、`about/`（更新器）、`download/`、`log/`（0.1.67 新增）、`tools/pc/`、`tools/api_audit.sh`、两份 workflow、13 语言 `strings_vnc|phone|about|log.xml`）。
2. 官方有的我们没动的主干逻辑（对话、模型、沙箱执行、记忆等）保持逐字一致（合并时冲突才取舍，取舍记录见上）。
3. 本文件与 `README.android9.md`（用户向说明）互补：本文件面向开发者/维护者，README 面向使用者。

## 维护守则（给未来的每一轮修改）

1. **改完必须在本文件顶部追加条目**：写清「用户报告 → 根因 → 修复点（文件:行号级描述）→ 单测/门禁结果 → 版本升位」。
2. 双分支内容一致原则：内容改动在 `android9` 落地后，`enhanced` 侧以同一棵树 cherry-pick/同文重放；只有身份文件（版本行/MikaLinks/README/工作流）按各自发行线改。
3. 门禁不变：`minSdk=28`；API 29+ 必须有回退；`tools/api_audit.sh` 零输出；lintDebug `[NewApi]`=0；新增高危符号（真机 NoSuchMethodError/NoClassDefFoundError 类）要补进 `tools/api_audit.sh` 的符号表。
4. 不碰 `keystore/` 与签名；不 force push；不动 `origin/main`。
5. 新增用户可见文案必须 13 语言目录同步（`tools/i18n/test_translations.py` 本地跑通后再提交）。
6. 发现疑似重复/冲突代码时：先 `git log -p -- <文件>` 通读该文件历史再动手；本文件记录最终取舍。
