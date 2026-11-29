package com.wangzan101.mika.vnc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * VNC 画面来源的解析守护:来源怎么选、什么时候算「还没有可用来源」——
 * VNC 服务据此决定起不起监听、状态行说哪句真实原因,选错一档就是「开着却连不上」或「黑屏」。
 */
class VncSourceTest {

    @Test
    fun autoPrefersHelperWhenAvailable() {
        // 助手在跑优先助手:不弹授权、不受安卓 14+ 令牌单次限制,与自动任务同一条路
        assertEquals(VncSource.SHELL, VncSource.resolve(VncSource.AUTO, shellRunning = true, projectionActive = true))
        assertEquals(VncSource.SHELL, VncSource.resolve(VncSource.AUTO, shellRunning = true, projectionActive = false))
    }

    @Test
    fun autoFallsBackToProjection() {
        assertEquals(VncSource.PROJECTION, VncSource.resolve(VncSource.AUTO, shellRunning = false, projectionActive = true))
    }

    @Test
    fun autoHasNothingWithoutEither() {
        // 两个都没有:没有画面来源,服务层必须停在「等待」而不是硬起一个黑屏的服务
        assertNull(VncSource.resolve(VncSource.AUTO, shellRunning = false, projectionActive = false))
    }

    @Test
    fun pinnedSourcesOnlyUseThemselves() {
        // 选定助手:助手没跑就是没来源(不悄悄换录屏);选定录屏:没授权就是没来源
        assertEquals(VncSource.SHELL, VncSource.resolve(VncSource.SHELL, shellRunning = true, projectionActive = false))
        assertNull(VncSource.resolve(VncSource.SHELL, shellRunning = false, projectionActive = true))
        assertEquals(VncSource.PROJECTION, VncSource.resolve(VncSource.PROJECTION, shellRunning = false, projectionActive = true))
        assertNull(VncSource.resolve(VncSource.PROJECTION, shellRunning = true, projectionActive = false))
    }

    @Test
    fun unknownStoredKeyFallsBackToAuto() {
        // 老版本存的/坏的键:回到默认自动,不能因此打不开 VNC
        assertEquals(VncSource.AUTO, VncSource.of(null))
        assertEquals(VncSource.AUTO, VncSource.of("made-up"))
        assertEquals(VncSource.SHELL, VncSource.of("shell"))
        assertEquals(VncSource.PROJECTION, VncSource.of("projection"))
        assertEquals(VncSource.AUTO, VncSource.of("auto"))
    }
}
