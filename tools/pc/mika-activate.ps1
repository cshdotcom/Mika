# Mika 手机群控脚本(Windows PowerShell)——「开机全自动」的电脑侧那一半:
#   识别设备在不在 → App 在不在/进程活没活 → 权限齐不齐 → 缺哪步补哪步,全部幂等可重复执行。
#
# 批量模式(默认):所有在线设备同时操作——每台设备一个并行子进程,互不等待;
#   单台设备出错只记一行日志(⚠ 前缀),不影响其他设备、不影响本轮其他步骤。
#
# 前提:电脑装了 adb(platform-tools,https://developer.android.com/tools/releases/platform-tools),
#       手机开了 USB 调试并插着(或已无线 adb connect)。找不到 adb 时把本文件同目录放
#       platform-tools,或用参数 -AdbPath 指定 adb.exe 完整路径。
#
# 用法:
#   powershell -ExecutionPolicy Bypass -File .\mika-activate.ps1            # 全部在线设备一轮检查+补齐
#   powershell -ExecutionPolicy Bypass -File .\mika-activate.ps1 -Watch     # 守护模式,每 30 秒一巡
#
# 参数(完整列表,-Watch 同样适用):
#   -Serial <串号>    只操作这一台设备(批量模式内部复用;和 -All 互斥)
#   -All              显式批量:全部在线设备(不带 -Serial 时本就是默认)
#   -Watch            守护模式,默认关闭
#   -Interval <秒>    守护模式的循环周期,默认 30
#   -VncPort <端口>   VNC 端口,默认 5900;给了就把 --ei port 传给 App 的 VncService,
#                     并按这个端口核对监听(不传则不动 App 里已存的端口,按 5900 核对)
#   -NoVnc            不点亮 VNC(只补权限/无障碍/助手)
#   -NoHelper         不起助手(只补权限/无障碍/App/VNC)
#   -NoA11y           不开无障碍(只补权限/App/助手/VNC)
#   -Package <包名>   默认 com.wangzan101.mika
#   -Settle <秒>      补齐后核对前的等待秒数,默认 8
#   -AdbPath <路径>   adb.exe 路径(默认从 PATH / 脚本同目录找)
#   -Help             这份说明
#
# 各步骤为什么这么做:
# - 助手(免录屏授权的 shell 通道):跑手机上 App 自己写好的 usb-start.sh——起的是与无线调试
#   同一个助手,录屏/投屏走它的免授权镜像,不弹任何系统授权框。
# - 权限:危险权限 adb 可直接 pm grant;无障碍没有 pm 授权,走 settings put secure(需 adb,
#   这是 droidrun/云手机群控的通行做法)。MediaProjection 录屏授权 adb 给不了——所以我们
#   默认用助手的免授权通道,VNC 的「画面来源」保持「自动」即可。
# - VNC 点亮:App 自己暴露的前台服务入口(am start-foreground-service --ez enable true
#   [--ei port 端口])。
param(
    [switch]$Watch, [switch]$All, [string]$Serial = "",
    [int]$Interval = 30, [int]$VncPort = 5900,
    [switch]$NoVnc, [switch]$NoHelper, [switch]$NoA11y,
    [string]$Package = "com.wangzan101.mika", [int]$Settle = 8,
    [string]$AdbPath = "", [switch]$Help
)

$ErrorActionPreference = "Continue"
if ($Help) {
    Get-Content $PSCommandPath | Select-Object -Skip 1 -First 40 | ForEach-Object { $_ -replace '^# ?', '' }
    exit 0
}
$PKG = $Package
$A11Y_SERVICE = "$PKG/com.wangzan101.mika.a11y.MikaAccessibilityService"
$USB_SCRIPT = "/sdcard/Android/data/$PKG/files/usb-start.sh"
$VNC_PORT_EXPLICIT = $PSBoundParameters.ContainsKey('VncPort')
$Tag = if ($Serial) { $Serial.Substring(0, [Math]::Min(8, $Serial.Length)) } else { "" }

function Log([string]$msg) { if ($Tag) { Write-Host "[$Tag] $msg" } else { Write-Host $msg } }

if (-not $AdbPath) {
    # 找 adb:脚本同目录 → 同目录 platform-tools → PATH;全部拿到的是字符串路径(子进程要复用)
    $AdbPath = @("$PSScriptRoot\adb.exe", "$PSScriptRoot\platform-tools\adb.exe") |
        Where-Object { Test-Path $_ } | Select-Object -First 1
    if (-not $AdbPath) {
        $cmd = Get-Command adb.exe -ErrorAction SilentlyContinue
        if ($cmd) { $AdbPath = $cmd.Source }
    }
}
if (-not $AdbPath) { Write-Host "✗ 找不到 adb:装 platform-tools 后把它加进 PATH,或 -AdbPath 指定 adb.exe"; exit 2 }
$adb = $AdbPath

# 带串号的一次 adb shell;输出聚成一行(假象:adb 每次一条命令)
function Sh([string]$cmd) {
    $args2 = @()
    if ($Serial) { $args2 += @("-s", $Serial) }
    $args2 += @("shell", $cmd)
    (& $adb @args2 2>$null) -join "`n"
}

function OnlineDevices {
    $lines = (& $adb devices 2>$null) | Select-Object -Skip 1
    $devs = @()
    foreach ($l in $lines) {
        $f = ($l -split "\s+") | Where-Object { $_ }
        if ($f.Count -ge 2 -and $f[1] -eq "device") { $devs += $f[0] }
    }
    $devs
}

function AppInstalled { (Sh "pm list packages $PKG") -match "package:$PKG" }
function AppRunning { [bool]((Sh "pidof $PKG").Trim()) }
function A11yEnabled { (Sh "settings get secure enabled_accessibility_services") -match [regex]::Escape($A11Y_SERVICE) }
function VncListening {
    # 端口在 /proc/net/tcp* 里查(监听状态 0A);端口号按十六进制大写比对
    $hex = '{0:X4}' -f $VncPort
    $rows = Sh "cat /proc/net/tcp /proc/net/tcp6 2>/dev/null"
    foreach ($line in ($rows -split "`n")) {
        $f = ($line.Trim() -split "\s+")
        if ($f.Count -ge 4 -and $f[3] -eq "0A" -and $f[1] -match ":$hex`$") { return $true }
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
        Log "  [助手] 手机上还没有 $USB_SCRIPT,先把 App 拉起来让它生成…"
        Sh "monkey -p $PKG -c android.intent.category.LAUNCHER 1" | Out-Null
        for ($i = 0; $i -lt 10; $i++) {
            Start-Sleep 2
            if ((Sh "test -f $USB_SCRIPT; echo `$?") -match "0") { break }
        }
        if ((Sh "test -f $USB_SCRIPT; echo `$?") -notmatch "0") {
            Log "  [助手] ⚠ App 起来后仍未生成脚本(检查 App 是否能正常启动),跳过助手"
            return
        }
    }
    Log "  [助手] 运行 $USB_SCRIPT(免录屏授权的 shell 通道)…"
    Sh "sh $USB_SCRIPT" | Out-Null
}

function Start-AppAndVnc {
    Log "  [App+VNC] 拉起 App 并点亮 VNC 前台服务(端口 $VncPort)…"
    Sh "monkey -p $PKG -c android.intent.category.LAUNCHER 1" | Out-Null
    Start-Sleep 2
    if (-not $NoVnc) {
        if ($VNC_PORT_EXPLICIT) {
            Sh "am start-foreground-service -n $PKG/.vnc.VncService --ez enable true --ei port $VncPort" | Out-Null
        } else {
            Sh "am start-foreground-service -n $PKG/.vnc.VncService --ez enable true" | Out-Null
        }
    }
}

function Invoke-Round {
    Log "=== $(Get-Date -Format HH:mm:ss) 巡检 ==="
    if (-not (AppInstalled)) { Log "  ✗ 手机上没装 Mika:先 adb $(if ($Serial) { "-s $Serial " })install Mika-v*-android9.apk"; return 2 }
    $need = @()
    if (-not (AppRunning)) { $need += "app" }
    if (-not $NoA11y -and -not (A11yEnabled)) { $need += "a11y" }
    if (-not $NoVnc -and -not (VncListening)) { $need += "vnc" }
    $ready = $need.Count -eq 0
    if ($ready -and -not $NoHelper -and -not (AppRunning)) { $ready = $false }
    if ($ready) {
        $parts = "App 运行中"
        if (-not $NoA11y) { $parts += "/无障碍已开" }
        if (-not $NoVnc) { $parts += "/VNC $VncPort 监听中" }
        Log "  ✓ 全部就绪($parts)"
        return 0
    }
    Log "  缺:$($need -join ' ') —— 开始补齐"
    Grant-Perms
    if (-not $NoA11y) { Enable-A11y }
    if (-not $NoHelper) { Start-Helper }
    Start-AppAndVnc
    Start-Sleep $Settle
    $okA = $NoA11y -or (A11yEnabled)
    $okV = $NoVnc -or (VncListening)
    if ($okA -and $okV) {
        Log "  ✓ 激活完成(画面走助手免录屏通道,无需任何系统弹窗)"
    } else {
        Log ("  ⚠ 还有未就绪项:无障碍 {0} VNC {1} —— 下轮再补,或打开 App 的 设置›高级›VNC 看状态行" -f `
            ($(if ($okA) {"✓"} else {"✗"})), ($(if ($okV) {"✓"} else {"✗"})))
    }
    return 0
}

# ---- 单机:--serial 指定,或恰好只有一台在线 ----
if ($Serial) { exit (Invoke-Round) }

$devs = OnlineDevices
if ($devs.Count -eq 0) { Write-Host "✗ 没有已连接的设备(adb devices 看一眼;无线调试记得 adb connect IP:端口)"; exit 2 }
if ($devs.Count -eq 1) { $Serial = $devs[0]; $Tag = $Serial.Substring(0, [Math]::Min(8, $Serial.Length)); exit (Invoke-Round) }

# ---- 批量:每台设备一个并行子进程(同一个脚本 -Serial 复用自身),单台出错互不影响 ----
# Start-Process 的 -ArgumentList 不自动加引号:带空格的路径手工引好
function Q([string]$s) { if ($s -match '\s') { '"{0}"' -f $s } else { $s } }

function Spawn-Child([string]$dev) {
    $a = @("-NoProfile", "-ExecutionPolicy", "Bypass", "-File", (Q $PSCommandPath), "-Serial", $dev)
    if ($VNC_PORT_EXPLICIT) { $a += @("-VncPort", "$VncPort") }
    if ($NoVnc) { $a += "-NoVnc" }
    if ($NoHelper) { $a += "-NoHelper" }
    if ($NoA11y) { $a += "-NoA11y" }
    if ($Package -ne "com.wangzan101.mika") { $a += @("-Package", (Q $Package)) }
    if ($Settle -ne 8) { $a += @("-Settle", "$Settle") }
    if ($AdbPath -and $AdbPath -ne "adb.exe") { $a += @("-AdbPath", (Q $AdbPath)) }
    Start-Process powershell -ArgumentList $a -PassThru -NoNewWindow
}

Write-Host "批量模式:$($devs.Count) 台在线设备并行操作(单台出错只记日志,不影响别的)"
if ($Watch) {
    Write-Host "守护模式:每 $Interval 秒巡一遍全部设备,Ctrl-C 退出"
    while ($true) {
        $procs = @(); foreach ($d in $devs) { $procs += (Spawn-Child $d) }
        $procs | Wait-Process
        Start-Sleep $Interval
        $devs = OnlineDevices
        if ($devs.Count -eq 0) { Write-Host "✗ 本轮没有在线设备,继续等…" }
    }
} else {
    $procs = @(); foreach ($d in $devs) { $procs += (Spawn-Child $d) }
    $procs | Wait-Process
    $fail = 0; foreach ($p in $procs) { if ($p.ExitCode -ne 0) { $fail++ } }
    Write-Host "本轮完成:$($devs.Count - $fail)/$($devs.Count) 台就绪$(if ($fail -gt 0) { ",$fail 台未装 App 或未就绪(见上方 ⚠/✗ 行)" })"
    if ($fail -gt 0) { exit 2 }
    exit 0
}
