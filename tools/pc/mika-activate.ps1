# Mika 手机群控守护脚本(Windows PowerShell)——「开机全自动」的电脑侧那一半:
#   识别设备在不在 → App 在不在/进程活没活 → 权限齐不齐 → 缺哪步补哪步,全部幂等可重复执行。
#
# 前提:电脑装了 adb(platform-tools,https://developer.android.com/tools/releases/platform-tools),
#       手机开了 USB 调试并插着(或已无线 adb connect)。找不到 adb 时把本文件同目录放
#       platform-tools,或用环境变量 $env:ADB 指定 adb.exe 完整路径。
# 用法:
#   powershell -ExecutionPolicy Bypass -File .\mika-activate.ps1            # 一轮检查+补齐
#   powershell -ExecutionPolicy Bypass -File .\mika-activate.ps1 -Watch     # 守护模式,每 30 秒一巡
#
# 各步骤为什么这么做:
# - 助手(免录屏授权的 shell 通道):跑手机上 App 自己写好的 usb-start.sh——起的是与无线调试
#   同一个助手,录屏/投屏走它的免授权镜像,不弹任何系统授权框。
# - 权限:危险权限 adb 可直接 pm grant;无障碍没有 pm 授权,走 settings put secure(需 adb,
#   这是 droidrun/云手机群控的通行做法)。MediaProjection 录屏授权 adb 给不了——所以我们
#   默认用助手的免授权通道,VNC 的「画面来源」保持「自动」即可。
# - VNC 点亮:App 自己暴露的前台服务入口(am start-foreground-service --ez enable true)。
param([switch]$Watch, [string]$AdbPath = "")

$ErrorActionPreference = "Continue"
$PKG = "com.wangzan101.mika"
$A11Y_SERVICE = "$PKG/com.wangzan101.mika.a11y.MikaAccessibilityService"
$USB_SCRIPT = "/sdcard/Android/data/$PKG/files/usb-start.sh"
$INTERVAL = 30

if (-not $AdbPath) {
    $AdbPath = @("adb.exe", "$PSScriptRoot\adb.exe", "$PSScriptRoot\platform-tools\adb.exe") |
        Where-Object { Get-Command $_ -ErrorAction SilentlyContinue } | Select-Object -First 1
}
if (-not $AdbPath) { Write-Host "✗ 找不到 adb:装 platform-tools 后把它加进 PATH,或 -AdbPath 指定 adb.exe"; exit 2 }
$adb = $AdbPath

function Sh([string]$cmd) { (& $adb shell $cmd 2>$null) -join " " }

function HasDevice { ((& $adb get-state 2>$null) -join "") -match "device" }
function AppInstalled { (Sh "pm list packages $PKG") -match "package:$PKG" }
function AppRunning { [bool]((Sh "pidof $PKG").Trim()) }
function A11yEnabled { (Sh "settings get secure enabled_accessibility_services") -match [regex]::Escape($A11Y_SERVICE) }
function VncListening {
    # 5900 = 0x170C;VNC 默认端口在 /proc/net/tcp* 里查(监听状态 0A)
    $rows = Sh "cat /proc/net/tcp /proc/net/tcp6 2>/dev/null"
    foreach ($line in ($rows -split "`n")) {
        $f = ($line.Trim() -split "\s+")
        if ($f.Count -ge 4 -and $f[3] -eq "0A" -and $f[1] -match ":170C$") { return $true }
    }
    $false
}

function Enable-A11y {
    $cur = (Sh "settings get secure enabled_accessibility_services").Trim()
    if ($cur -notmatch [regex]::Escape($A11Y_SERVICE)) {
        $new = if ([string]::IsNullOrWhiteSpace($cur) -or $cur -eq "null") { $A11Y_SERVICE } else { "$cur`:$A11Y_SERVICE" }
        Sh "settings put secure enabled_accessibility_services $new" | Out-Null
    }
    Sh "settings put secure accessibility_enabled 1" | Out-Null
}

function Grant-Perms {
    # 老系统没有的权限会失败,忽略即可
    foreach ($p in @("android.permission.POST_NOTIFICATIONS", "android.permission.RECORD_AUDIO", "android.permission.CALL_PHONE")) {
        Sh "pm grant $PKG $p" | Out-Null
    }
}

function Start-Helper {
    if ((Sh "test -f $USB_SCRIPT; echo `$?") -notmatch "0") {
        # 脚本是 App 启动时自己写的:App 从没起来过(刚刷机/重装)就先把 App 拉起来等它写
        Write-Host "  [助手] 手机上还没有 $USB_SCRIPT,先把 App 拉起来让它生成…"
        Sh "monkey -p $PKG -c android.intent.category.LAUNCHER 1" | Out-Null
        for ($i = 0; $i -lt 10; $i++) {
            Start-Sleep 2
            if ((Sh "test -f $USB_SCRIPT; echo `$?") -match "0") { break }
        }
        if ((Sh "test -f $USB_SCRIPT; echo `$?") -notmatch "0") {
            Write-Host "  [助手] ✗ App 起来后仍未生成脚本(检查 App 是否能正常启动)"
            return
        }
    }
    Write-Host "  [助手] 运行 $USB_SCRIPT(免录屏授权的 shell 通道)…"
    Sh "sh $USB_SCRIPT" | Out-Null
}

function Start-AppAndVnc {
    Write-Host "  [App+VNC] 拉起 App 并点亮 VNC 前台服务…"
    Sh "monkey -p $PKG -c android.intent.category.LAUNCHER 1" | Out-Null
    Start-Sleep 2
    Sh "am start-foreground-service -n $PKG/.vnc.VncService --ez enable true" | Out-Null
}

function Invoke-Round {
    Write-Host "=== $(Get-Date -Format HH:mm:ss) 巡检 ==="
    if (-not (HasDevice)) { Write-Host "  ✗ 没有已连接的设备(adb devices 看一眼;无线调试记得 adb connect IP:端口)"; return 2 }
    if (-not (AppInstalled)) { Write-Host "  ✗ 手机上没装 Mika:先 adb install Mika-v0.1.63-android9.apk"; return 2 }
    $need = @()
    if (-not (AppRunning)) { $need += "app" }
    if (-not (A11yEnabled)) { $need += "a11y" }
    if (-not (VncListening)) { $need += "vnc" }
    if ($need.Count -eq 0) { Write-Host "  ✓ 全部就绪(App 运行中/无障碍已开/VNC 5900 监听中)"; return 0 }
    Write-Host "  缺:$($need -join ' ') —— 开始补齐"
    Grant-Perms
    Enable-A11y
    Start-Helper
    Start-AppAndVnc
    Start-Sleep 8
    $okA = A11yEnabled; $okV = VncListening
    if ($okA -and $okV) {
        Write-Host "  ✓ 激活完成(无障碍 ✓ / VNC 5900 ✓;画面走助手免录屏通道,无需任何系统弹窗)"
    } else {
        Write-Host ("  ⚠ 还有未就绪项:无障碍 {0} VNC {1} —— 再跑一遍本脚本,或打开 App 的 设置›高级›VNC 看状态行" -f `
            ($(if ($okA) {"✓"} else {"✗"})), ($(if ($okV) {"✓"} else {"✗"})))
    }
}

if ($Watch) {
    Write-Host "守护模式:每 $INTERVAL 秒巡一遍,Ctrl-C 退出"
    while ($true) { Invoke-Round; Start-Sleep $INTERVAL }
} else {
    Invoke-Round
}
