# 电脑侧群控脚本

`mika-activate.sh`(Linux/macOS)与 `mika-activate.ps1`(Windows):识别设备→查 App/进程/权限→
缺哪步补哪步,幂等可重复;`--watch`/`-Watch` 进守护模式(默认 30 秒一巡,适合开机群控常驻)。

## 批量模式(默认)

**所有在线设备同时操作**:每台设备一个并行子进程,互不等待;单台设备出错只记一行日志
(⚠/✗ 前缀,附设备串号),不影响其他设备、也不影响本轮其他步骤。结束后给一行汇总
(几台就绪/几台未就绪)。只有一台在线时等同单机模式;`--serial <串号>`/`-Serial <串号>`
只操作指定的一台。

一轮做的事:
1. `pm grant` 补危险权限(通知/录音/电话);
2. `settings put secure enabled_accessibility_services` 开无障碍(adb 才有的能力);
3. 跑手机上 App 写好的 `usb-start.sh` 起助手——**免录屏授权的 shell 通道**,VNC 投屏走它,
   不弹任何系统授权框(手机刚刷机/重装时脚本会先把 App 拉起来让它生成);
4. `am start-foreground-service ... --ez enable true` 点亮 VNC(默认 5900)。

## 参数(完整列表,两个脚本同名同义)

| 参数 | sh 写法 | ps1 写法 | 默认 | 说明 |
|---|---|---|---|---|
| 只操作一台 | `--serial <串号>` | `-Serial <串号>` | 全部在线设备 | 批量模式内部复用 |
| 显式批量 | `--all` | `-All` | 默认即批量 | 不带 serial 时本就是全部 |
| 守护模式 | `--watch` | `-Watch` | 关 | 每轮之间等待循环周期 |
| 循环周期 | `--interval <秒>` | `-Interval <秒>` | 30 | 守护模式用 |
| VNC 端口 | `--vnc-port <端口>` | `-VncPort <端口>` | 5900 | 给了就传 `--ei port` 给 VncService 并按它核对监听;不给则不动 App 里已存的端口 |
| 不点亮 VNC | `--no-vnc` | `-NoVnc` | 开 | 只补权限/无障碍/助手 |
| 不起助手 | `--no-helper` | `-NoHelper` | 起 | 只补权限/无障碍/App/VNC |
| 不开无障碍 | `--no-a11y` | `-NoA11y` | 开 | 只补权限/App/助手/VNC |
| 包名 | `--package <包>` | `-Package <包>` | com.wangzan101.mika | 分叉/改名版用 |
| 补齐后等待 | `--settle <秒>` | `-Settle <秒>` | 8 | 核对前给链路喘口气 |
| adb 路径 | `--adb <路径>` 或 `ADB=` 环境变量 | `-AdbPath <路径>` | PATH 里找 | |
| 日志留档 | `--log <文件>`(追加) | `... *>&1 \| Tee-Object fleet.log` | 不留 | 批量巡检留档 |
| 帮助 | `--help` | `-Help` | | |

例:

```sh
./mika-activate.sh                                   # 全部在线设备,一轮
./mika-activate.sh --watch --interval 15 --log /var/log/mika-fleet.log
./mika-activate.sh --vnc-port 5901 --no-a11y        # 自定义端口、不动无障碍
./mika-activate.sh --serial HT9XYZABCD --no-vnc     # 只点亮一台、不开 VNC
```

```powershell
powershell -ExecutionPolicy Bypass -File .\mika-activate.ps1 -Watch -Interval 15
powershell -ExecutionPolicy Bypass -File .\mika-activate.ps1 -VncPort 5901 -NoA11y
```

要求:电脑装 adb(platform-tools),手机开 USB 调试(或无线 adb connect)。
