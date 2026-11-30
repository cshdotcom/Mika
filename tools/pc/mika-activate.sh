#!/usr/bin/env bash
# Mika 手机群控脚本(Linux/macOS)——「开机全自动」的电脑侧那一半:
#   识别设备在不在 → App 在不在/进程活没活 → 权限齐不齐 → 缺哪步补哪步,全部幂等可重复执行。
#
# 批量模式(默认):所有在线设备同时操作——每台设备一个并行子进程,互不等待;
#   单台设备出错只记一行日志(⚠ 前缀),不影响其他设备、不影响本轮其他步骤。
#
# 用法:
#   ./mika-activate.sh                     # 对全部在线设备做一轮检查+补齐(单台在线即单机模式)
#   ./mika-activate.sh --watch             # 守护模式:每 30 秒巡一遍全部设备,掉了自动拉起
#   ./mika-activate.sh --serial <串号> ...  # 只操作指定的一台
#
# 参数(完整列表):
#   --serial <串号>    只操作这一台设备(批量模式内部复用;和 --all 互斥)
#   --all              显式批量:全部在线设备(不带 --serial 时本就是默认)
#   --watch            守护模式,默认关闭
#   --interval <秒>    守护模式的循环周期,默认 30
#   --vnc-port <端口>  VNC 端口,默认 5900;给了就把 --ei port 传给 App 的 VncService,
#                      并按这个端口核对监听(不传则不动 App 里已存的端口,按 5900 核对)
#   --no-vnc           不点亮 VNC(只补权限/无障碍/助手)
#   --no-helper        不起助手(只补权限/无障碍/App/VNC)
#   --no-a11y          不开无障碍(只补权限/App/助手/VNC)
#   --package <包名>   默认 com.wangzan101.mika
#   --settle <秒>      补齐后核对前的等待秒数,默认 8
#   --adb <路径>       adb 路径(也可用环境变量 ADB)
#   --log <文件>       把日志同时写到文件(追加;批量巡检留档)
#   --help             这份说明
#
# 各步骤为什么这么做:
# - 助手(免录屏授权的 shell 通道):跑手机上 App 自己写好的 usb-start.sh——起的是与无线调试
#   同一个助手,录屏/投屏走它的免授权镜像,不弹任何系统授权框。
# - 权限:危险权限 adb 可直接 pm grant;无障碍没有 pm 授权,走 settings put secure(需 adb,
#   这是 droidrun/云手机群控的通行做法)。MediaProjection 录屏授权 adb 给不了——所以我们
#   默认用助手的免授权通道,VNC 的「画面来源」保持「自动」即可。
# - VNC 点亮:App 自己暴露的前台服务入口(am start-foreground-service --ez enable true
#   [--ei port 端口])。
set -uo pipefail

PKG="com.wangzan101.mika"
A11Y_SERVICE="$PKG/com.wangzan101.mika.a11y.MikaAccessibilityService"
ADB="${ADB:-adb}"
INTERVAL=30
VNC_PORT=5900
VNC_PORT_EXPLICIT=0
SETTLE=8
WATCH=0
SERIAL=""
DO_VNC=1
DO_HELPER=1
DO_A11Y=1
LOG_FILE=""

usage() { sed -n '2,30p' "$0" | sed 's/^# \{0,1\}//'; }

while [ $# -gt 0 ]; do
    case "$1" in
        --serial)   SERIAL="${2:-}"; shift 2 ;;
        --all)      SERIAL=""; shift ;;
        --watch)    WATCH=1; shift ;;
        --interval) INTERVAL="${2:-30}"; shift 2 ;;
        --vnc-port) VNC_PORT="${2:-5900}"; VNC_PORT_EXPLICIT=1; shift 2 ;;
        --no-vnc)   DO_VNC=0; shift ;;
        --no-helper) DO_HELPER=0; shift ;;
        --no-a11y)  DO_A11Y=0; shift ;;
        --package)  PKG="${2:-$PKG}"; shift 2 ;;
        --settle)   SETTLE="${2:-8}"; shift 2 ;;
        --adb)      ADB="${2:-adb}"; shift 2 ;;
        --log)      LOG_FILE="${2:-}"; shift 2 ;;
        --help|-h)  usage; exit 0 ;;
        *) echo "未知参数:$1(--help 看完整列表)"; exit 2 ;;
    esac
done
A11Y_SERVICE="$PKG/com.wangzan101.mika.a11y.MikaAccessibilityService"
USB_SCRIPT="/sdcard/Android/data/$PKG/files/usb-start.sh"

# 指定 --serial 时走单机模式,不带前缀;批量子进程会带自己的前缀
TAG=""
log() { if [ -n "$TAG" ]; then echo "[$TAG] $*"; else echo "$*"; fi; }

[ -n "$LOG_FILE" ] && exec > >(tee -a "$LOG_FILE") 2>&1

# 单台设备的一轮(只在子进程/单机模式里跑;所有错误只记日志不外抛)
sh_adb() { "$ADB" ${SERIAL:+-s "$SERIAL"} shell "$@" 2>/dev/null; }

online_devices() { "$ADB" devices 2>/dev/null | awk 'NR>1 && $2=="device" {print $1}'; }

app_installed() { sh_adb "pm list packages $PKG" | grep -q "package:$PKG"; }
app_running()   { [ -n "$(sh_adb "pidof $PKG")" ]; }
a11y_enabled()  { sh_adb "settings get secure enabled_accessibility_services" | grep -q "$A11Y_SERVICE"; }

vnc_listening() {
    # 端口在 /proc/net/tcp* 里查(监听状态 0A);端口号按十六进制大写比对
    local hex
    hex="$(printf '%04X' "$VNC_PORT")"
    sh_adb "cat /proc/net/tcp /proc/net/tcp6 2>/dev/null" | awk '$4=="0A"' | grep -qi ":$hex"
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
    local p
    for p in android.permission.POST_NOTIFICATIONS android.permission.RECORD_AUDIO android.permission.CALL_PHONE; do
        sh_adb "pm grant $PKG $p" >/dev/null
    done
}

start_helper() {
    if ! sh_adb "test -f $USB_SCRIPT"; then
        # 脚本是 App 启动时自己写的:App 从没起来过(刚刷机/重装)就先把 App 拉起来等它写
        log "  [助手] 手机上还没有 $USB_SCRIPT,先把 App 拉起来让它生成…"
        sh_adb "monkey -p $PKG -c android.intent.category.LAUNCHER 1" >/dev/null
        local i
        for i in $(seq 1 10); do sleep 2; sh_adb "test -f $USB_SCRIPT" && break; done
        sh_adb "test -f $USB_SCRIPT" || { log "  [助手] ⚠ App 起来后仍未生成脚本(检查 App 是否能正常启动),跳过助手"; return 1; }
    fi
    log "  [助手] 运行 $USB_SCRIPT(免录屏授权的 shell 通道)…"
    sh_adb "sh $USB_SCRIPT" >/dev/null
}

start_app_and_vnc() {
    log "  [App+VNC] 拉起 App 并点亮 VNC 前台服务(端口 $VNC_PORT)…"
    sh_adb "monkey -p $PKG -c android.intent.category.LAUNCHER 1" >/dev/null
    sleep 2
    if [ "$DO_VNC" = "1" ]; then
        if [ "$VNC_PORT_EXPLICIT" = "1" ]; then
            sh_adb "am start-foreground-service -n $PKG/.vnc.VncService --ez enable true --ei port $VNC_PORT" >/dev/null
        else
            sh_adb "am start-foreground-service -n $PKG/.vnc.VncService --ez enable true" >/dev/null
        fi
    fi
}

one_round() {
    log "=== $(date '+%H:%M:%S') 巡检 ==="
    if ! app_installed; then log "  ✗ 手机上没装 Mika:先 adb ${SERIAL:+-s $SERIAL }install Mika-v*-android9.apk"; return 2; fi
    local need=""
    app_running     || need="$need app"
    [ "$DO_A11Y" = "1" ] && { a11y_enabled || need="$need a11y"; }
    [ "$DO_VNC" = "1" ]  && { vnc_listening || need="$need vnc"; }
    # 助手在不在手机侧没有可靠的直接探针;进程+VNC 都活着就认为链路在,否则补一遍助手
    local ready="1"
    [ -n "$need" ] && ready="0"
    [ "$DO_HELPER" = "1" ] && ! app_running && ready="0"
    if [ "$ready" = "1" ]; then
        local parts="App 运行中"
        [ "$DO_A11Y" = "1" ] && parts="$parts/无障碍已开"
        [ "$DO_VNC" = "1" ] && parts="$parts/VNC $VNC_PORT 监听中"
        log "  ✓ 全部就绪($parts)"
        return 0
    fi
    log "  缺:$need —— 开始补齐"
    grant_perms
    [ "$DO_A11Y" = "1" ] && enable_a11y
    [ "$DO_HELPER" = "1" ] && { start_helper || true; }
    start_app_and_vnc
    # 给链路几秒钟,再核对一次
    sleep "$SETTLE"
    local ok="1"
    [ "$DO_A11Y" = "1" ] && { a11y_enabled || ok="0"; }
    [ "$DO_VNC" = "1" ] && { vnc_listening || ok="0"; }
    if [ "$ok" = "1" ]; then
        log "  ✓ 激活完成(画面走助手免录屏通道,无需任何系统弹窗)"
    else
        local a="-" v="-"
        [ "$DO_A11Y" = "1" ] && { a11y_enabled && a="✓" || a="✗"; }
        [ "$DO_VNC" = "1" ] && { vnc_listening && v="✓" || v="✗"; }
        log "  ⚠ 还有未就绪项:无障碍 $a VNC $v —— 下轮再补,或打开 App 的 设置›高级›VNC 看状态行"
    fi
    return 0
}

# ---- 单机模式:--serial 指定,或恰好只有一台在线 ----
run_single() {
    SERIAL="$1"
    TAG="${SERIAL:0:8}"
    one_round
    local rc=$?
    SERIAL=""
    return $rc
}

if [ -n "$SERIAL" ]; then
    # --serial:就这一台(批量模式里每台设备一个这样的子进程)
    TAG="${SERIAL:0:8}"
    one_round
    exit $?
fi

# ---- 批量模式 ----
map_devices() { online_devices; }

DEVS="$(map_devices)"
if [ -z "$DEVS" ]; then
    echo "✗ 没有已连接的设备(adb devices 看一眼;无线调试记得 adb connect IP:端口)"
    exit 2
fi
N=$(printf '%s\n' "$DEVS" | wc -l | tr -d ' ')
if [ "$N" = "1" ]; then
    run_single "$DEVS"
    exit $?
fi

echo "批量模式:$N 台在线设备并行操作(单台出错只记日志,不影响别的)"
if [ "$WATCH" = "1" ]; then
    echo "守护模式:每 ${INTERVAL}s 巡一遍全部设备,Ctrl-C 退出"
    while true; do
        PIDS=""; OKN=0
        for d in $DEVS; do
            "$0" --serial "$d" $( [ "$VNC_PORT_EXPLICIT" = "1" ] && echo --vnc-port "$VNC_PORT" ) \
                $( [ "$DO_VNC" = "0" ] && echo --no-vnc ) $( [ "$DO_HELPER" = "0" ] && echo --no-helper ) \
                $( [ "$DO_A11Y" = "0" ] && echo --no-a11y ) $( [ "$SETTLE" != "8" ] && echo --settle "$SETTLE" ) \
                $( [ "$PKG" != "com.wangzan101.mika" ] && echo --package "$PKG" ) \
                $( [ "$ADB" != "adb" ] && echo --adb "$ADB" ) \
                $( [ -n "$LOG_FILE" ] && echo --log "$LOG_FILE" ) &
            PIDS="$PIDS $!"
        done
        for p in $PIDS; do wait "$p" || OKN=$((OKN+1)); done
        sleep "$INTERVAL"
        DEVS="$(map_devices)"
        [ -z "$DEVS" ] && echo "✗ 本轮没有在线设备,继续等…"
    done
else
    PIDS=""; FAILN=0
    for d in $DEVS; do
        "$0" --serial "$d" $( [ "$VNC_PORT_EXPLICIT" = "1" ] && echo --vnc-port "$VNC_PORT" ) \
            $( [ "$DO_VNC" = "0" ] && echo --no-vnc ) $( [ "$DO_HELPER" = "0" ] && echo --no-helper ) \
            $( [ "$DO_A11Y" = "0" ] && echo --no-a11y ) $( [ "$SETTLE" != "8" ] && echo --settle "$SETTLE" ) \
            $( [ "$PKG" != "com.wangzan101.mika" ] && echo --package "$PKG" ) \
            $( [ "$ADB" != "adb" ] && echo --adb "$ADB" ) \
            $( [ -n "$LOG_FILE" ] && echo --log "$LOG_FILE" ) &
        PIDS="$PIDS $!"
    done
    for p in $PIDS; do wait "$p" || FAILN=$((FAILN+1)); done
    echo "本轮完成:$((N-FAILN))/$N 台就绪$( [ "$FAILN" -gt 0 ] && echo ",$FAILN 台未装 App 或未就绪(见上方 ⚠/✗ 行)" )"
    [ "$FAILN" -gt 0 ] && exit 2
    exit 0
fi
