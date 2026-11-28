package com.wangzan101.mika.settings

import com.wangzan101.mika.core.device.shell.BuiltinShellFailure
import com.wangzan101.mika.core.device.shell.BuiltinShellStatus
import com.wangzan101.mika.core.device.shell.ShellTransport
import com.wangzan101.mika.core.device.shell.ShizukuPlatformState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PrerequisitesTest {
    private val ready = SystemStatus(
        sdkInt = 34,
        builtinShell = BuiltinShellStatus.Running,
        accessibility = AccessibilityState.On,
        notificationsAllowed = true,
    )

    @Test
    fun allReadyCanStart() {
        val c = Prerequisites.check(ready, hasMainModel = true)
        assertTrue(c.canStartTask)
        assertTrue(c.problems.isEmpty())
    }

    @Test
    fun android11CanStartWithoutPhoneControl() {
        // 12 以下不再一票「系统过旧」:助手没起、录屏也没授时,照常提示去把其中一条弄好
        val c = Prerequisites.check(ready.copy(sdkInt = 30), hasMainModel = true)
        assertTrue(c.canStartTask)
        assertTrue(c.blockers.isEmpty())
        // 助手(Shizuku/USB/root 起的)在跑,<31 同样一切就绪
        assertTrue(c.phoneReady)
        assertEquals(emptyList<Problem>(), c.problems)
    }

    @Test
    fun oldAndroidDoesNotAskToSetUpUnsupportedPhoneFeatures() {
        // <31 时两条通道都没着落:提示助手(文案引导 Shizuku/USB/录屏)+ 无障碍,不再说系统过旧
        val c = Prerequisites.check(
            ready.copy(sdkInt = 30, builtinShell = BuiltinShellStatus.NotPaired, accessibility = AccessibilityState.Off),
            hasMainModel = true,
        )
        assertTrue(c.canStartTask)
        assertFalse(c.phoneReady)
        assertEquals(
            listOf(Problem.PhoneHelper(BuiltinShellStatus.NotPaired), Problem.Accessibility(AccessibilityState.Off)),
            c.problems,
        )
    }

    @Test
    fun oldAndroidWithScreenRecordingOnlyNeedsAccessibility() {
        // <31 主屏通道(录屏已授)就绪:只差无障碍,不再提示助手
        val c = Prerequisites.check(
            ready.copy(sdkInt = 30, builtinShell = BuiltinShellStatus.NotPaired, screenRecording = true, accessibility = AccessibilityState.Off),
            hasMainModel = true,
        )
        assertEquals(listOf(Problem.Accessibility(AccessibilityState.Off)), c.problems)
        assertTrue(c.problems.none { it is Problem.PhoneHelper })
    }

    @Test
    fun oldAndroidWithHelperRunningNeedsOnlyAccessibility() {
        // <31 助手(Shizuku/USB/root 起的)在跑:同样只差无障碍
        val c = Prerequisites.check(
            ready.copy(sdkInt = 28, builtinShell = BuiltinShellStatus.Running, accessibility = AccessibilityState.Off),
            hasMainModel = true,
        )
        assertEquals(listOf(Problem.Accessibility(AccessibilityState.Off)), c.problems)
    }

    @Test
    fun oldAndroidStillNeedsAMainModel() {
        val c = Prerequisites.check(ready.copy(sdkInt = 30, screenRecording = true), hasMainModel = false)
        assertFalse(c.canStartTask)
        assertTrue(c.phoneReady)
        assertEquals(listOf(Problem.NoModel), c.blockers)
    }

    @Test
    fun noMainModelBlocksStart() {
        val c = Prerequisites.check(ready, hasMainModel = false)
        assertFalse(c.canStartTask)
        assertEquals(listOf(Problem.NoModel), c.blockers)
    }

    @Test
    fun accessibilityOnlyNeededForPhoneApps() {
        for (a in listOf(AccessibilityState.Off, AccessibilityState.EnabledNotRunning)) {
            val c = Prerequisites.check(ready.copy(accessibility = a), hasMainModel = true)
            assertTrue(c.canStartTask)
            assertFalse(c.phoneReady)
            assertEquals(listOf(Problem.Accessibility(a)), c.problems)
        }
    }

    @Test
    fun restrictedSettingsStateReachesTheAccessibilityProblem() {
        val c = Prerequisites.check(
            ready.copy(accessibility = AccessibilityState.EnabledNotRunning, restrictedSettings = true),
            hasMainModel = true,
        )
        assertEquals(
            listOf(Problem.Accessibility(AccessibilityState.EnabledNotRunning, restrictedSettings = true)),
            c.problems,
        )
    }

    @Test
    fun notificationsOffOnlyWarns() {
        val c = Prerequisites.check(ready.copy(notificationsAllowed = false), hasMainModel = true)
        assertTrue(c.canStartTask)
        assertEquals(listOf(Problem.NotificationsOff), c.problems)
        assertTrue(c.blockers.isEmpty())
    }

    @Test
    fun android12And13CanControlAppsWithAFocusWarning() {
        for (sdk in 31..33) {
            val c = Prerequisites.check(ready.copy(sdkInt = sdk), hasMainModel = true)
            assertTrue(c.canStartTask)
            assertTrue(c.phoneReady)
            assertEquals(listOf(Problem.FocusMayLeak), c.problems)
        }
        assertTrue(Prerequisites.check(ready.copy(sdkInt = 34), hasMainModel = true).problems.isEmpty())
        // <31 已有助手在跑(ready 里 Running):不再有「系统过旧」
        assertTrue(Prerequisites.check(ready.copy(sdkInt = 30), hasMainModel = true).problems.isEmpty())
    }

    @Test
    fun android12StillNeedsHelperAndAccessibilityForPhoneControl() {
        for (sdk in 31..32) {
            val c = Prerequisites.check(
                ready.copy(sdkInt = sdk, builtinShell = BuiltinShellStatus.NotPaired, accessibility = AccessibilityState.Off),
                hasMainModel = true,
            )
            assertTrue(c.canStartTask)
            assertFalse(c.phoneReady)
            assertEquals(listOf(Problem.PhoneHelper(BuiltinShellStatus.NotPaired), Problem.Accessibility(AccessibilityState.Off), Problem.FocusMayLeak), c.problems)
        }
    }

    @Test
    fun problemsOrderedBySeverity() {
        val c = Prerequisites.check(
            SystemStatus(33, BuiltinShellStatus.NotPaired, AccessibilityState.Off, false), hasMainModel = false,
        )
        assertEquals(
            listOf(
                Problem.PhoneHelper(BuiltinShellStatus.NotPaired), Problem.Accessibility(AccessibilityState.Off),
                Problem.NoModel, Problem.NotificationsOff, Problem.FocusMayLeak,
            ),
            c.problems,
        )
    }

    // 修复 1 M4:「需要你」提醒被用户或系统调低时提示,但不挡任务
    @Test
    fun attentionLoweredIsAWarning() {
        val c = Prerequisites.check(ready.copy(attentionLowered = true), hasMainModel = true)
        assertEquals(listOf<Problem>(Problem.AttentionLowered(attention = true, result = false)), c.problems)
        assertTrue(c.canStartTask)
    }

    // 「需要你处理」和「任务结果」两个频道各种组合:一处判断,带上是哪个被调低
    @Test
    fun loweredChannelCombinations() {
        fun problems(attention: Boolean, result: Boolean) =
            Prerequisites.check(ready.copy(attentionLowered = attention, resultLowered = result), hasMainModel = true).problems
        assertEquals(emptyList<Problem>(), problems(false, false))
        assertEquals(listOf<Problem>(Problem.AttentionLowered(true, false)), problems(true, false))
        assertEquals(listOf<Problem>(Problem.AttentionLowered(false, true)), problems(false, true))
        assertEquals(listOf<Problem>(Problem.AttentionLowered(true, true)), problems(true, true))
        assertTrue(Prerequisites.check(ready.copy(resultLowered = true), hasMainModel = true).canStartTask)
    }

    // 总开关关着时只报「通知未允许」,不重复提示频道
    @Test
    fun masterSwitchOffHidesChannelProblems() {
        val c = Prerequisites.check(
            ready.copy(notificationsAllowed = false, attentionLowered = true, resultLowered = true), hasMainModel = true,
        )
        assertEquals(listOf<Problem>(Problem.NotificationsOff), c.problems)
    }

    // 网页、沙箱任务不需要内置助手:照样能开始,用到手机时才报 phone_unavailable;问题照样列出来提示
    @Test
    fun phoneHelperOnlyNeededForPhoneApps() {
        listOf(
            BuiltinShellStatus.NotPaired, BuiltinShellStatus.WirelessDebuggingOff, BuiltinShellStatus.Connecting,
            BuiltinShellStatus.Failed(BuiltinShellFailure.WrongCode),
        ).forEach { s ->
            val c = Prerequisites.check(ready.copy(builtinShell = s), hasMainModel = true)
            assertTrue(c.canStartTask)
            assertFalse(c.phoneReady)
            assertEquals(listOf<Problem>(Problem.PhoneHelper(s)), c.problems)
        }
        // 安卓 12 以下同样报助手没就绪(文案引导 Shizuku/USB/录屏授权),不再报系统太旧
        assertEquals(
            listOf<Problem>(Problem.PhoneHelper(BuiltinShellStatus.NotPaired)),
            Prerequisites.check(ready.copy(sdkInt = 30, builtinShell = BuiltinShellStatus.NotPaired), hasMainModel = true).problems,
        )
    }

    @Test
    fun shizukuTransportFieldsAndPhoneHelperGating() {
        val shizukuStatus = ready.copy(
            shellTransport = ShellTransport.Shizuku,
            shizuku = ShizukuPlatformState(installed = true, running = true, permissionGranted = true),
            wirelessPaired = false,
            shizukuStart = true,
        )
        val ok = Prerequisites.check(shizukuStatus, hasMainModel = true)
        assertTrue(ok.canStartTask)
        assertTrue(ok.phoneReady)
        assertTrue(ok.problems.isEmpty())

        val needPerm = BuiltinShellStatus.Failed(BuiltinShellFailure.ShizukuPermissionNeeded)
        val blocked = Prerequisites.check(
            shizukuStatus.copy(
                builtinShell = needPerm,
                shizuku = ShizukuPlatformState(installed = true, running = true, permissionGranted = false),
            ),
            hasMainModel = true,
        )
        assertTrue(blocked.canStartTask)
        assertFalse(blocked.phoneReady)
        assertEquals(listOf<Problem>(Problem.PhoneHelper(needPerm)), blocked.problems)
    }
}
