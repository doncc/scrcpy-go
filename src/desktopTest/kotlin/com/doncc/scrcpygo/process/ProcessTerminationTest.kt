package com.doncc.scrcpygo.process

import com.doncc.scrcpygo.utils.PlatformUtils
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ProcessTerminationTest {

    @Test
    fun terminateProcessTreeKillsBothParentAndDescendantProcesses() {
        val parent = startParentWithSleepingChild()
        try {
            // 等待子进程拉起完成
            val childHandle = waitForChildHandle(parent, timeoutMs = 3_000L)
            assertTrue(parent.isAlive, "父进程应处于运行中")
            assertTrue(childHandle != null && childHandle.isAlive, "子进程应已被拉起并存活")

            ProcessManager.terminateProcessTree(parent, gracefulWaitMs = 150L)

            // 给操作系统极短时间完成回收
            val deadline = System.currentTimeMillis() + 2_000L
            while ((parent.isAlive || childHandle.isAlive) && System.currentTimeMillis() < deadline) {
                Thread.sleep(25)
            }

            assertFalse(parent.isAlive, "父进程应已被终止")
            assertFalse(childHandle.isAlive, "衍生子进程应随进程树一并终止，不应残留")
        } finally {
            ProcessManager.terminateProcessTree(parent, gracefulWaitMs = 0L)
        }
    }

    @Test
    fun clearAllProcessesTerminatesManagedProcessesAndTrees() {
        val parent = startParentWithSleepingChild()
        try {
            val childHandle = waitForChildHandle(parent, timeoutMs = 3_000L)
            assertTrue(childHandle != null && childHandle.isAlive, "纳管进程的子进程应存活")

            ProcessManager.registerManagedProcess(parent)
            ProcessManager.clearAllProcesses()

            val deadline = System.currentTimeMillis() + 2_000L
            while ((parent.isAlive || childHandle.isAlive) && System.currentTimeMillis() < deadline) {
                Thread.sleep(25)
            }

            assertFalse(parent.isAlive, "纳管父进程应被 clearAllProcesses 清理")
            assertFalse(childHandle.isAlive, "纳管进程的后代进程应被一并清理")
        } finally {
            ProcessManager.unregisterManagedProcess(parent)
            ProcessManager.terminateProcessTree(parent, gracefulWaitMs = 0L)
        }
    }

    @Test
    fun terminatingAlreadyExitedProcessIsSafe() {
        val cmd = if (PlatformUtils.isWindows) {
            listOf("cmd", "/c", "exit", "0")
        } else {
            listOf("sh", "-c", "exit 0")
        }
        val process = ProcessBuilder(cmd).start()
        assertTrue(process.waitFor(3, TimeUnit.SECONDS))
        // 对已退出进程重复调用不应抛异常
        ProcessManager.terminateProcessTree(process, gracefulWaitMs = 50L)
        assertFalse(process.isAlive)
    }

    private fun startParentWithSleepingChild(): Process {
        val cmd = if (PlatformUtils.isWindows) {
            listOf("cmd", "/c", "ping -n 30 127.0.0.1 >nul")
        } else {
            // 显式捕获 SIGTERM 以验证超时后强杀逻辑能够连同后代一并清理
            listOf("sh", "-c", "trap '' TERM; sleep 60 & wait")
        }
        return ProcessBuilder(cmd).start()
    }

    private fun waitForChildHandle(parent: Process, timeoutMs: Long): ProcessHandle? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val child = parent.toHandle().descendants().findFirst().orElse(null)
            if (child != null && child.isAlive) {
                return child
            }
            Thread.sleep(25)
        }
        return null
    }
}
