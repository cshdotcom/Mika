# Mika 安卓九版（Android 9 / API 28）

基于 [wangzan101/Mika](https://github.com/wangzan101/Mika) **v0.1.51** 源码制作的 Android 9（Pie, API 28）适配发行版。当前版本 **0.1.53-a9**。

上游 v0.1.51 的 `minSdk = 29`（Android 10 起可安装），本分支降到 **API 28**，并处理了安卓九上真正会坏掉的部分；安卓九用不了的能力（无线调试那一套）按上游既有的 API 31 门禁整体禁用，不出现在引导和设置里。

## 适配内容

| 改动 | 说明 |
| --- | --- |
| `minSdk 29 → 28` | Android 9.0 设备可安装运行 |
| 浏览器下载改为应用自管（`LegacyBrowserDownloads`） | API 29+ 的 `MediaStore.Downloads`、公共目录 Scoped Storage 在安卓九不可用；安卓九上所有浏览器下载（含带 Cookie 的）由应用自带登录态下载到**应用外部专属目录** `Android/data/com.wangzan101.mika/files/Download`，下载列表、取消、打开、分享全部照常，零存储权限。API 29+ 行为不变。 |
| 沙箱准备服务 `startForeground` 加 API<29 回退 | 三参 `startForeground(id, notification, type)` 是 API 29+ 方法，安卓九上会抛 `NoSuchMethodError`；已加两参回退 |
| **安全 DNS（DoH）与 ECH 前置域名（0.1.52 新增，参照 fluxdo 的方案）** | 设置 › 高级 › 安全 DNS：DoH 完整支持、服务器可自定义（预设 AliDNS / DNSPod / Cloudflare / Google / Quad9）；同时覆盖 Mika 自己的请求（OkHttp）与内置浏览器（本机 DoH 转发代理）。「ECH 前置域名」可自定义域名列表，这些域名的 DNS 查询换成 Cloudflare 公共 ECH 入口（cloudflare-ech.com）再以真实主机名连接，与 fluxdo 同款 |
| 版本标识 `0.1.53-a9`（versionCode 5203） | 与上游同版本区分 |

## 安卓九上禁用/砍掉的功能

- **手机 App 操控**（无线调试配对、内置 shell 助手、Shizuku/root 启动通道）：无线调试是安卓 11 起的能力，App 操控要求安卓 12+；安卓九上这整条管线（配对协议、端口发现、助手看门狗、引导页手机设置步骤、任务中的操控手机能力）保持 API 31 门禁整体关闭——应用不会显示这些入口，相关任务会提示「系统过旧」。
- 其余依赖高版本 API 但已有优雅降级的特性按原样降级（如 WebView 的多 Profile、文档起始脚本等按 WebView 版本自动回退）。

## 安卓九上正常可用的功能

- AI 对话与各家模型 API Key 配置
- **内置浏览器（谷歌 WebView 内核）**：桌面级网页、标签、CDP 自动化、下载（见上）
- **安全 DNS（DoH）与 ECH 前置域名**：可自定义，App 连接与浏览器全覆盖；TLS 层 ECH 需安卓 17+ WebView，安卓九上以 fluxdo 同款前置域名方案提供同效防护
- Linux 沙箱（arm64 设备）
- 定时任务、记忆、MCP 网络通道、通知监听、语音输入（系统识别服务）

## 构建

```bash
./gradlew :app:assembleDebug
```

产物：`app/build/outputs/apk/debug/app-debug.apk`（调试签名，可直接侧载安装）。

GitHub Actions：本分支自带 `.github/workflows/android9.yml`，推送到 `android9` 分支自动跑单元测试 + 打包；推 `v*` 标签会自动创建 Release 并上传 APK（`Mika-v0.1.53-android9.apk`）。

## 状态说明

CI 编译与单元测试通过即发布；真机（安卓九）行为以实际为准，发现问题欢迎提 issue。

上游协议：Apache-2.0，遵循上游 LICENSE / NOTICE。
