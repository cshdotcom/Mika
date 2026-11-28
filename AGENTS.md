# AGENTS.md — AI 协作与自检规则(Mika 仓库)

> 这个仓库的两个发行分支(`android9`、`enhanced`)都要在**安卓 9(API 28)真机**上完整可用。
> 下面是给 AI(以及人类)的硬性规矩;违反任何一条都算任务没完成。

## 1. 安卓九兼容:任何改动之前先读这一段

- `minSdk = 28`。**每个**用到 API 29+ 符号的调用点必须有明确回退,四选一:
  1. `Build.VERSION.SDK_INT >= …` 分支 + 旧系统行为;
  2. `@RequiresApi(…)` 隔离到单独方法/类(注意:方法体里引用的 API 30 类要用"单独方法"隔离,否则 ART 验证时会打类找不到的警告);
  3. `runCatching`(它收 `Throwable`,连 `NoSuchMethodError` 这种 Error 也接得住)配 `getOrNull`/`getOrDefault` 回退;
  4. `@SuppressLint("NewApi")` + 注释写清"为什么旧系统到不了这行"(只允许真正的不可达路径)。
- **别忘了 `runCatching` 只在写了的地方兜底**;`catch (e: Exception)` 收不住 `NoSuchMethodError`(它是 Error)。音频诊断那类"只许成功读、不许弄崩"的代码用 `catch (_: Throwable)`。
- 事件复制用 `AccessibilityEvent.obtain(event)`(API 16+),不要用 `AccessibilityEvent(event)` 拷贝构造(API 30)。

历史教训(别再犯):
- 0.1.53 版启动即闪退:`PairingNotifier.ensureChannel` 里的 `hasUserSetImportance()`(API 29)没加门禁,`MainActivity` 启动路径必踩。
- 0.1.52-e 版 tag 构建失败:3726 个单测里一个 60 秒超时的 flaky 测试(`TerminalHubTest.deletingProjectClosesSharedProjectTerminal`),CI 满载时超时;现已放宽到 120 秒,但**任何新增等待测试都要想满载场景**。

## 2. 提交前自检清单(顺序执行,不许跳)

1. `bash tools/api_audit.sh` — 已知高危符号审计,必须零输出才通过。
2. `./gradlew :app:lintDebug` — NewApi 报告必须为 0(其它既有 lint 类型是上游遗留,不阻塞但别新增)。
3. `./gradlew :app:testDebugUnitTest :app:assembleDebug` — 全部绿。
4. 改了哪个分支,就把 CI 该分支的运行盯到 `completed success` 为止,不允许"推上去就当成功"。
5. 发行 tag 的 Release 说明里如实写清"新增/修复/已知不可用"三段。

## 3. 校对纪律("完整地校对一次"是硬要求)

- 提交前把本次改动**逐行重读一遍**,对照 lint 报告(`app/build/reports/lint-results-debug.txt`)确认 NewApi 清零;
- 涉及界面/服务/广播的改动,确认 `AndroidManifest.xml` 的注册与 `res/values*/strings_*.xml` 十二个语言目录同步(缺一种语言会在部分系统上回退到默认英文,不算完整);
- 两个分支的共有文件改动要**同步提交**(enhanced 从 android9 cherry-pick 或手工对齐),提交信息写清改了什么与为什么;
- 无法在沙箱里真机验证时,如实说"CI 通过 + 产物核验通过",不许说"真机可用"。

## 4. CI 工作流(`.github/workflows/android9.yml` / `enhanced.yml`)

- `NewApi lint (advisory)` 之后有 `NewApi gate (blocking)` 一步:解析 lint 报告,发现任何 `[NewApi]` 错误就让构建失败。**不要删除或放宽这道门禁**;
- 发行 APK 文件名、`versionName`、Release 说明三处的版本号要一致(见 `app/build.gradle.kts`);
- 发行后核对 Release 资产存在、SHA256SUMS 一致。

## 5. 目录速览

- `app/src/main/java/com/wangzan101/mika/vnc/` — 内置 VNC 远程桌面(RFB 3.8;与 AI 共用录屏授权);
- `app/src/main/java/com/wangzan101/mika/cap/phone/mainscreen/` — 增强版主屏通道(录屏镜像 + 无障碍手势);
- `app/src/main/java/com/wangzan101/mika/browser/` — 内置浏览器下载(API<29 走 `LegacyBrowserDownloads`);
- `openspec/` — 规格驱动的工作流(改动先立规格再落码);
- `tools/` — 仓库自用工具(`api_audit.sh` 就是第 2 步那道审计)。
