package com.wangzan101.mika.settings

/**
 * 手机操控走哪条通道(设置 › 手机操作 › 操控模式,用户可手动换):
 * - [Auto](默认):助手优先——无线调试(12+)、Shizuku、电脑 USB 启动命令或 root 起的助手是完整管线(自己的虚拟屏);
 *   安卓 12 以下拿不到助手时自动退回 [MainScreen]。
 * - [Helper]:只用助手通道,起不来就如实报错并引导激活。
 * - [MainScreen]:只在主屏通道(录屏镜像 + 无障碍手势,见 cap.phone.mainscreen.MainScreenShell),任何版本都可用。
 */
enum class PhoneChannelMode { Auto, Helper, MainScreen }
