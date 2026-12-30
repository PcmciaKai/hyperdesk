package dev.hyperdesk.shell

import android.content.Context
import android.hardware.HardwareBuffer
import android.view.Surface
import kotlin.system.exitProcess

/**
 * Shizuku UserService entry point running in a separate shell (uid 2000) or root (uid 0) process.
 * Delegates all privileged window, input, audio and display operations to [ShellServer].
 */
class ShellUserService : IShellService.Stub {
    private val allowedUid: Int

    constructor() {
        allowedUid = -1
    }

    @Suppress("unused")
    constructor(context: Context) {
        allowedUid = context.applicationInfo.uid
    }

    private fun checkCaller() {
        val uid = getCallingUid()
        if (uid != 0 && uid != 2000 && allowedUid != -1 && uid != allowedUid) {
            throw SecurityException("unauthorized uid $uid")
        }
    }

    override fun destroy() {
        ShellServer.cleanup()
        exitProcess(0)
    }

    override fun request(line: String?): String {
        checkCaller()
        return ShellServer.handleRequest(line ?: "")
    }

    override fun snapshot(taskId: Int): HardwareBuffer? {
        checkCaller()
        return ShellServer.takeSnapshot(taskId)
    }

    override fun pointer(kind: Int, a: Int, b: Int) {
        checkCaller()
        ShellServer.Pointer.event(kind, a, b)
    }

    override fun createDisplay(surface: Surface?, width: Int, height: Int, dpi: Int): Int {
        checkCaller()
        if (surface == null) return -1
        return ShellServer.createDesktopDisplay(surface, width, height, dpi)
    }

    override fun startTouch(callback: ITouchCallback?): Boolean {
        checkCaller()
        if (callback == null) return false
        return ShellServer.Touch.start(callback)
    }

    override fun stopTouch() {
        checkCaller()
        ShellServer.Touch.stop()
    }
}
