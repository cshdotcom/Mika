#!/usr/bin/env bash
# Mika 手机群控守护脚本(Linux/macOS)——「开机全自动」的电脑侧那一半:
#   识别设备在不在 → App 在不在/进程活没活 → 权限齐不齐 → 缺哪步补哪步,全部幂等可重复执行。
#
# 前提:电脑装了 adb(platform-tools),手机开了 USB 调试并插着(或已无线 adb connect)。
# 用法:
#   ./mika-activate.sh              # 检查并补齐一轮(一键激活:助手+权限+无障碍+App+VNC)
#   ./mika-activate.sh --watch      # 守护模式:每 30 秒巡一遍,掉了自动拉起(适合开机群控常驻)
#   ADB=/path/to/adb ./mika-activate.sh   # 指定 adb 路径
#
# 各步骤为什么这么做:
# - 助手(免录屏授权的 shell 通道):跑手机上 App 自己写好的 usb-start.sh——起的是与无线调试
#   同一个助手,录屏/投屏走它的免授权镜像,不弹任何系统授权框。
# - 权限:危险权限 adb 可直接 pm grant;无障碍没有 pm 授权,走 settings put secure(需 adb,
#   这是 droidrun/云手机群控的通行做法)。MediaProjection 录屏授权 adb 给不了——所以我们
#   默认用助手的免授权通道,VNC 的「画面来源」保持「自动」即可。
# - VNC 点亮:App 自己暴露的前台服务入口(am start-foreground-service --ez enable true)。
set -uo pipefail

PKG="com.wangzan101.mika"
A11Y_SERVICE="$PKG/com.wangzan101.mika.a11y.MikaAccessibilityService"
USB_SCRIPT="/sdcard/Android/data/$PKG/files/usb-start.sh"
ADB="${ADB:-adb}"
INTERVAL=30

sh_adb() { "$ADB" shell "$@" 2>/dev/null; }

has_device() { "$ADB" get-state 2>/dev/null | grep -q device; }

app_installed() { sh_adb "pm list packages $PKG" | grep -q "package:$PKG"; }

app_running() { [ -n "$(sh_adb "pidof $PKG")" ]; }

a11y_enabled() { sh_adb "settings get secure enabled_accessibility_services" | grep -q "$A11Y_SERVICE"; }

vnc_listening() {
    # 5900 = 0x170C;VNC 默认端口在 /proc/net/tcp* 里查(监听状态 0A)
    sh_adb "cat /proc/net/tcp /proc/net/tcp6 2>/dev/null" | awk '$4=="0A"' | grep -qi ":170C"
}

enable_a11y() {
    local cur
    cur="$(sh_adb "settings get secure enabled_accessibility_services" | tr -d '\r')"
    case "$cur" in
        *"$A11Y_SERVICE"*) ;;
        "") sh_adb "settings put secure enabled_accessibility_services $A11Y_SERVICE" ;;
        *)  sh_adb "settings put secure enabled_accessibility_services $cur:$A11Y_SERVICE" ;;
    esac
    sh_adb "settings put secure accessibility_enabled 1"
}

grant_perms() {
    # 老系统没有的权限会失败,忽略即可(pm grant 对不存在权限报错但不影响别的)
    for p in android.permission.POST_NOTIFICATIONS android.permission.RECORD_AUDIO android.permission.CALL_PHONE; do
        sh_adb "pm grant $PKG $p" >/dev/null
    done
}

start_helper() {
    if ! sh_adb "test -f $USB_SCRIPT"; then
        # 脚本是 App 启动时自己写的:App 从没起来过(刚刷机/重装)就先把 App 拉起来等它写
        echo "  [助手] 手机上还没有 $USB_SCRIPT,先把 App 拉起来让它生成…"
        sh_adb "monkey -p $PKG -c android.intent.category.LAUNCHER 1" >/dev/null
        for _ in $(seq 1 10); do sleep 2; sh_adb "test -f $USB_SCRIPT" && break; done
        sh_adb "test -f $USB_SCRIPT" || { echo "  [助手] ✗ App 起来后仍未生成脚本(检查 App 是否能正常启动)"; return 1; }
    fi
    echo "  [助手] 运行 $USB_SCRIPT(免录屏授权的 shell 通道)…"
    sh_adb "sh $USB_SCRIPT" >/dev/null
}

start_app_and_vnc() {
    echo "  [App+VNC] 拉起 App 并点亮 VNC 前台服务…"
    sh_adb "monkey -p $PKG -c android.intent.category.LAUNCHER 1" >/dev/null
    sleep 2
    sh_adb "am start-foreground-service -n $PKG/.vnc.VncService --ez enable true" >/dev/null
}

one_round() {
    echo "=== $(date '+%H:%M:%S') 巡检 ==="
    if ! has_device; then echo "  ✗ 没有已连接的设备(adb devices 看一眼;无线调试记得 adb connect IP:端口)"; return 2; fi
    if ! app_installed; then echo "  ✗ 手机上没装 Mika:先 adb install Mika-v*-android9.apk"; return 2; fi
    local need=""
    app_running     || need="$need app"
    a11y_enabled    || need="$need a11y"
    vnc_listening   || need="$need vnc"
    # 助手在不在手机侧没有可靠的直接探针;进程+VNC 都活着就认为链路在,否则补一遍助手
    app_running && vnc_listening && a11y_enabled && { echo "  ✓ 全部就绪(App 运行中/无障碍已开/VNC 5900 监听中)"; return 0; }
    echo "  缺:$need —— 开始补齐"
    grant_perms
    enable_a11y
    start_helper || true
    start_app_and_vnc
    # 给链路几秒钟,再核对一次
    sleep 8
    local ok="1"
    a11y_enabled  || ok="0"
    vnc_listening || ok="0"
    if [ "$ok" = "1" ]; then
        echo "  ✓ 激活完成(无障碍 ✓ / VNC 5900 ✓;画面走助手免录屏通道,无需任何系统弹窗)"
    else
        echo "  ⚠ 还有未就绪项:无障碍 $(a11y_enabled && echo ✓ || echo ✗) VNC $(vnc_listening && echo ✓ || echo ✗) —— 再跑一遍本脚本,或打开 App 的 设置›高级›VNC 看状态行"
    fi
}

if [ "${1:-}" = "--watch" ]; then
    echo "守护模式:每 ${INTERVAL}s 巡一遍,Ctrl-C 退出"
    while true; do one_round; sleep "$INTERVAL"; done
else
    one_round
fi
