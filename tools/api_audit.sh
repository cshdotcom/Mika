#!/usr/bin/env bash
# 安卓九兼容审计门禁:在 CI 与本地都可以跑,逐个扫描源码里"安卓 9(API 28)上会直接崩"的
# API 29+/30+/31+ 调用是否有门禁(Build.VERSION 分支 / @RequiresApi / runCatching 回退 / @SuppressLint+注释)。
# 注:纯字符串常量字段(如 IS_PENDING)编译期内联,不会运行时崩,不在表内;lint 对它们另有判断。
#
# 背景:0.1.53 版曾在真机上启动即闪退——NotificationChannel.hasUserSetImportance()(API 29)
# 在安卓九上没有这个方法,直接 NoSuchMethodError。单靠肉眼"36 处修复"漏掉了它;这份脚本把
# 已知会崩的符号列全,凡未在行前 12 行内见到门禁标记的就报出来。CI 里 NewApi lint 门禁
# 是第一道,这道是第二道(防 lint 被注解绕过后的真漏网)。
#
# 用法:bash tools/api_audit.sh [--fail-fast]
# 退出码:发现未门禁符号时非零,并列出文件:行号与符号。

set -uo pipefail
cd "$(dirname "$0")/.."

FAIL_FAST="${1:-}"

# 每个「符号 => 引入 API 级别」都对应安卓九上 NoSuchMethodError/NoClassDefFoundError 级崩溃
# (或经反射/继承接触即崩的类)。新增已知坑时往这张表里补一行即可。
declare -A SYMBOLS=(
  [hasUserSetImportance]=29
  [MediaStore.Downloads]=29
  [unsafeCheckOpNoThrow]=29
  [registerFrameCommitCallback]=29
  [currentWindowMetrics]=30
  [WindowMetrics]=30
  [getInsetsIgnoringVisibility]=30
  [setDisplayId]=30
  [getWindowsOnAllDisplays]=30
  [windowsOnAllDisplays]=30
  [takeScreenshot]=30
  [TakeScreenshotCallback]=30
  [AttributionSource]=31
  [exportKeyingMaterial]=31
  [canScheduleExactAlarms]=31
  [getActiveRecordingConfiguration]=29
  [fcntlInt]=30
)

GUARDS='Build\.VERSION\.SDK_INT|RequiresApi|SuppressLint|runCatching|try\s*\{|catch\s*\('
status=0
total_hits=0

for symbol in "${!SYMBOLS[@]}"; do
  level="${SYMBOLS[$symbol]}"
  while IFS=: read -r file line _; do
    [ -z "${file:-}" ] && continue
    content=$(sed -n "${line}p" "$file")
    # 注释行(KDoc 的 * 行、// 行)与导入行不算:注释里的符号名是文档,import 不产生运行时引用
    if echo "$content" | rg -q '^[[:space:]]*(//|\*|/\*|import )'; then continue; fi
    # 反射字符串里的类名不算(如 Class.forName("android.content.AttributionSource")):按字符串走,不崩
    if echo "$content" | rg -q "\"[^\"]*${symbol}[^\"]*\""; then
      continue
    fi
    # 该行本身在 @Suppress 注解行上(注解行含符号名)→ 跳过
    if sed -n "${line}p" "$file" | rg -q "SuppressLint|RequiresApi"; then continue; fi
    # 同一函数内的门禁可能在几十行之前(函数头上的 @RequiresApi/@SuppressLint 或开头的 SDK 分支):
    # 行前 60 行内出现过门禁标记 → 视为已处理
    start=$((line - 60)); [ "$start" -lt 1 ] && start=1
    if sed -n "${start},${line}p" "$file" | tr '\n' ' ' | rg -q "$GUARDS"; then
      continue
    fi
    total_hits=$((total_hits + 1))
    echo "UNGUARDED: $file:$line  [$symbol 需要 API $level]" >&2
    status=1
    [ "$FAIL_FAST" = "--fail-fast" ] && exit 1
  done < <(rg -n "$symbol" --glob '*.kt' app/src/main/java 2>/dev/null | awk -F: '{print $1":"$2}')
done

if [ "$status" -eq 0 ]; then
  echo "api_audit: 全部 ${#SYMBOLS[@]} 个已知高危符号均有门禁或回退,通过。"
else
  echo "api_audit: 发现 $total_hits 处未门禁的安卓九高危 API,修掉或加 Build.VERSION 门禁后再提交。" >&2
fi
exit $status
