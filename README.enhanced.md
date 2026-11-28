# Mika 增强版（Enhanced / 0.1.53-e1）

基于 [wangzan101/Mika](https://github.com/wangzan101/Mika) **v0.1.51** 原版源码制作的增强发行版（`enhanced` 分支）。

自 0.1.53-e1 起 **支持安卓九（Android 9 / API 28，`minSdk` 28）**：与安卓九版同门槛，安装即可用；所有 API>=29 调用带 Build.VERSION 门禁回退。

与 `android9` 分支（安卓九专用适配）不同，本分支保留原版的全部系统要求，在其上做增强。

## 新增能力

### 1. 安全 DNS（DoH）与 ECH 前置域名（可自定义）

- **DoH 完整支持**：设置 › 高级 › 安全 DNS。预设 AliDNS / DNSPod / Cloudflare / Google / Quad9，或填任意自定义服务器地址（可带 bootstrap IP）。
- 覆盖两条链路：App 自身的请求（OkHttp，经 `NetProxy.sharedDns` 动态解析，查询失败自动回退系统解析），以及内置浏览器（本机 DoH 转发代理：CONNECT 隧道 + 明文 HTTP 转发，DNS 全部经 DoH 解析后再连）。
- **ECH 前置域名**（参照 fluxdo 的 `EchDnsPolicy`）：列表里域名的 DNS 查询替换为 Cloudflare 公共 ECH 入口 `cloudflare-ech.com`，再以真实主机名连接——本机 DNS 拦不住、改不了这些查询。TLS 层 ECH 需要安卓 17+ 的系统 API，应用层以该方案提供同效防护。

### 2. 安卓 12 以下自动主屏通道（核心增强）

原版在安卓 12 以下直接拒绝手机 App 操作（`系统过旧`）。增强版在没有无线调试的设备（Android 9 / 10 / 11）上自动切换到**主屏后备通道**（`MainScreenShell`）：

| 环节 | 原版（安卓 12+，内置助手） | 增强版后备通道（安卓 < 12） |
| --- | --- | --- |
| 画面 | 助手建私有虚拟屏 + ImageReader | **录屏（MediaProjection）**镜像主屏到 ImageReader |
| 输入 | shell InputManager 注入 | **无障碍手势**（点按/滑动/返回/主页/多任务） |
| 文字输入 | shell ASCII 键盘 | 无障碍焦点 SET_TEXT |
| 打开 App | 助手 startApp 到虚拟屏 | 主屏 startActivity（任务过程用户可见） |
| 剪贴板 | shell 身份设置 | App 身份 ClipboardManager（部分系统弹「已复制」） |

- 使用条件：无障碍服务已开启 + 在设置 › 后台能力 里完成一次录屏授权（MediaProjection 授权不落盘，重启后需再授一次）。
- 后备通道上的任务在真实主屏执行，操作过程对用户可见；多任务并行仍由原有任务框架调度。
- 安卓 12 及以上不变：优先走无线调试的内置助手通道（虚拟屏、不被打扰），主屏通道仅在版本不够时自动启用。

### 3. 后台能力（强力后台）

设置 › 高级 › 后台能力，集中授权：

- **录屏授权**（主屏通道用，一键同意）
- **电池优化豁免**（`REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`，点行弹出系统豁免对话框）
- **无障碍服务**状态与直达设置入口
- **开机自启动**：`RECEIVE_BOOT_COMPLETED` 随安装授予，重启后定时任务与闹钟经既有 `BootRestoreReceiver` 自动恢复

### 4. 版本标识

`0.1.53-e1`（versionCode 5303），与原版同源但版本独立演进。

## 构建

```bash
./gradlew :app:assembleDebug
```

GitHub Actions：`.github/workflows/enhanced.yml`，推 `enhanced` 分支自动跑单元测试 + 打包；推 `v*` 标签自动建 Release 挂 APK（`Mika-v0.1.53-enhanced.apk`）。

## 状态说明

CI 编译与单元测试通过即发布。主屏通道在真机上的行为以实际为准（各厂商对录屏、无障碍、后台的限制差异大），发现问题欢迎提 issue。

上游协议：Apache-2.0，遵循上游 LICENSE / NOTICE。
