# 电脑侧群控脚本

`mika-activate.sh`(Linux/macOS)与 `mika-activate.ps1`(Windows):识别设备→查 App/进程/权限→
缺哪步补哪步,幂等可重复;`--watch`/`-Watch` 进守护模式(默认 30 秒一巡,适合开机群控常驻)。

一轮做的事:
1. `pm grant` 补危险权限(通知/录音/电话);
2. `settings put secure enabled_accessibility_services` 开无障碍(adb 才有的能力);
3. 跑手机上 App 写好的 `usb-start.sh` 起助手——**免录屏授权的 shell 通道**,VNC 投屏走它,
   不弹任何系统授权框(手机刚刷机/重装时脚本会先把 App 拉起来让它生成);
4. `am start-foreground-service ... --ez enable true` 点亮 VNC(5900)。

要求:电脑装 adb(platform-tools),手机开 USB 调试(或无线 adb connect)。
