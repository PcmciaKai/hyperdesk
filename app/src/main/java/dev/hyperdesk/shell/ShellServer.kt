package dev.hyperdesk.shell

import android.annotation.SuppressLint
import android.graphics.Rect
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Environment
import android.os.IBinder
import android.os.Looper
import android.view.InputDevice
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.PrintWriter
import kotlin.concurrent.thread

/**
 * Runs as the shell (uid 2000) or root (uid 0) user via Shizuku UserService or app_process.
 * It gives the app the window-management, display, audio and input calls that only shell or system may make.
 *
 * Protocol: one request per line, fields separated by tabs; one reply line, "ok\t<payload>" or "err\t<message>".
 */
@SuppressLint("PrivateApi", "BlockedPrivateApi")
object ShellServer {
    const val SOCKET = "hyperdesk_shell"
    const val VERSION = 3

    private val associated = HashMap<String, String>()
    private val unscaledDisplays = HashSet<Int>()

    @JvmStatic
    fun main(args: Array<String>) {
        if (args.firstOrNull() == "--call") {
            println(call(args.drop(1).joinToString("\t")))
            return
        }
        val allowedUid = args.firstOrNull()?.toIntOrNull() ?: -1
        if (Looper.myLooper() == null) Looper.prepareMainLooper()
        val server = try {
            LocalServerSocket(SOCKET)
        } catch (e: Exception) {
            System.err.println("already running? $e")
            return
        }
        println("hyperdesk shell server v$VERSION up, serving uid $allowedUid")
        appUid = allowedUid
        thread(isDaemon = true) {
            while (true) {
                try { if (!appLinked) sendBinder() } catch (t: Throwable) { System.err.println("sendBinder: $t") }
                Thread.sleep(3000)
            }
        }
        while (true) {
            val s = server.accept()
            val uid = try { s.peerCredentials.uid } catch (_: Exception) { -1 }
            if (uid != allowedUid && uid != 0 && uid != 2000) {
                s.close()
                continue
            }
            thread(isDaemon = true) { serve(s) }
        }
    }

    // ---- binder channel to the app (SELinux forbids apps from connecting to a shell socket) ----

    const val AUTHORITY = "dev.hyperdesk.helper"
    const val TRANSACT_REQUEST = 1
    const val TRANSACT_REGISTER = 2
    const val TRANSACT_SNAPSHOT = 3
    const val TRANSACT_POINTER = 4
    const val TRANSACT_DISPLAY = 5
    const val TRANSACT_TOUCH_START = 6
    const val TRANSACT_TOUCH_STOP = 7
    private var appUid = -1
    @Volatile private var appLinked = false

    internal fun handleRequest(line: String): String = try {
        "ok\t" + handle(line.split('\t'))
    } catch (t: Throwable) {
        val c = (t as? java.lang.reflect.InvocationTargetException)?.targetException ?: t
        "err\t$c"
    }

    internal fun takeSnapshot(taskId: Int): android.hardware.HardwareBuffer? = try {
        val snap = atmCall("takeTaskSnapshot", taskId, false)
        snap?.javaClass?.getMethod("getHardwareBuffer")?.invoke(snap) as? android.hardware.HardwareBuffer
    } catch (_: Throwable) {
        null
    }

    internal fun createDesktopDisplay(surface: android.view.Surface, width: Int, height: Int, dpi: Int): Int = try {
        DesktopDisplay.create(surface, width, height, dpi)
    } catch (t: Throwable) {
        val c = (t as? java.lang.reflect.InvocationTargetException)?.targetException ?: t
        System.err.println("desktop display: $c")
        -1
    }

    internal fun cleanup() {
        try { Touch.stop() } catch (_: Throwable) {}
        try { Pointer.stop() } catch (_: Throwable) {}
        try { DesktopDisplay.release() } catch (_: Throwable) {}
        try { mouse(-1) } catch (_: Throwable) {}
    }

    private val service = object : android.os.Binder() {
        override fun onTransact(code: Int, data: android.os.Parcel, reply: android.os.Parcel?, flags: Int): Boolean {
            val uid = getCallingUid()
            if (uid != appUid && uid != 0 && uid != 2000) return false
            when (code) {
                TRANSACT_REQUEST -> {
                    reply?.writeString(handleRequest(data.readString() ?: ""))
                    return true
                }
                TRANSACT_SNAPSHOT -> {
                    val buffer = takeSnapshot(data.readInt())
                    if (buffer == null) reply?.writeInt(0) else {
                        reply?.writeInt(1)
                        buffer.writeToParcel(reply!!, 0)
                    }
                    return true
                }
                TRANSACT_POINTER -> {
                    Pointer.event(data.readInt(), data.readInt(), data.readInt())
                    return true
                }
                TRANSACT_DISPLAY -> {
                    val surface = android.view.Surface.CREATOR.createFromParcel(data)
                    val id = createDesktopDisplay(surface, data.readInt(), data.readInt(), data.readInt())
                    reply?.writeInt(id)
                    return true
                }
                TRANSACT_TOUCH_START -> {
                    val cb = ITouchCallback.Stub.asInterface(data.readStrongBinder())
                    val ok = cb != null && Touch.start(cb)
                    reply?.writeInt(if (ok) 1 else 0)
                    return true
                }
                TRANSACT_TOUCH_STOP -> {
                    Touch.stop()
                    return true
                }
                TRANSACT_REGISTER -> {
                    val client = data.readStrongBinder()
                    appLinked = true
                    client?.linkToDeath({ appLinked = false }, 0)
                    return true
                }
            }
            return super.onTransact(code, data, reply, flags)
        }
    }

    /** Hands our binder to the app by calling its content provider (which also starts the app if needed). */
    private fun sendBinder() {
        val am = Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null)!!
        val token = android.os.Binder()
        val get = am.javaClass.methods.first { it.name == "getContentProviderExternal" && it.parameterTypes.size == 4 }
        val holder = get.invoke(am, AUTHORITY, 0, token, "hyperdesk") ?: return
        try {
            val provider = field(holder, "provider") ?: return
            val extras = android.os.Bundle()
            extras.putBinder("binder", service)
            val source = android.content.AttributionSource.Builder(android.os.Process.myUid()).setPackageName("com.android.shell").build()
            val call = provider.javaClass.methods.first { it.name == "call" && it.parameterTypes.size == 5 }
            call.invoke(provider, source, AUTHORITY, "binder", null, extras)
        } finally {
            try {
                am.javaClass.methods.first { it.name == "removeContentProviderExternalAsUser" }.invoke(am, AUTHORITY, token, 0)
            } catch (_: Throwable) {}
        }
    }

    private fun call(line: String): String {
        val s = LocalSocket()
        s.connect(LocalSocketAddress(SOCKET, LocalSocketAddress.Namespace.ABSTRACT))
        val out = PrintWriter(s.outputStream, true)
        out.println(line)
        val r = BufferedReader(InputStreamReader(s.inputStream)).readLine()
        s.close()
        return r ?: "err\tno reply"
    }

    private fun serve(s: LocalSocket) {
        try {
            val reader = BufferedReader(InputStreamReader(s.inputStream))
            val out = PrintWriter(s.outputStream, true)
            while (true) {
                val line = reader.readLine() ?: break
                val reply = try {
                    "ok\t" + handle(line.split('\t'))
                } catch (t: Throwable) {
                    val c = (t as? java.lang.reflect.InvocationTargetException)?.targetException ?: t
                    "err\t" + c.toString().replace('\n', ' ').replace('\t', ' ')
                }
                out.println(reply.replace('\n', '\u0001'))
            }
        } catch (_: Throwable) {
        } finally {
            try { s.close() } catch (_: Throwable) {}
        }
    }

    private fun handle(a: List<String>): String = when (a[0]) {
        "ping" -> "$VERSION"
        "tasks" -> tasks(a.getOrNull(1)?.toIntOrNull() ?: -1)
        "resize" -> { atmCall("resizeTask", a[1].toInt(), Rect(a[2].toInt(), a[3].toInt(), a[4].toInt(), a[5].toInt()), 0); "" }
        "close" -> atmCall("removeTask", a[1].toInt()).toString()
        "focus" -> { focus(a[1].toInt()); "" }
        "reorder" -> { focus(a[1].toInt(), a11yStyle = false); "" }
        "move" -> { atmCall("moveRootTaskToDisplay", a[1].toInt(), a[2].toInt()); "" }
        "place" -> { place(a[1].toInt(), Rect(a[2].toInt(), a[3].toInt(), a[4].toInt(), a[5].toInt()), a[6].toFloat()); "" }
        "wmode" -> { wmode(a[1].toInt(), a[2].toInt(), Rect(a[3].toInt(), a[4].toInt(), a[5].toInt(), a[6].toInt())); "" }
        "hide" -> { hide(a[1].toInt(), a[2] == "1"); "" }
        "mouse" -> mouse(a[1].toInt())
        "mouse_cfg" -> mouseCfg(a[1].toInt(), a[2] == "1", a.getOrNull(3)?.toIntOrNull() ?: -1)
        "panel" -> panel(a[1].toInt())
        "fixnav" -> fixNav()
        "display_release" -> { DesktopDisplay.release(); "" }
        "display_resize" -> { DesktopDisplay.resize(a[1].toInt(), a[2].toInt(), a[3].toInt()); "" }
        "display_secure" -> if (DesktopDisplay.isSecure) "1" else "0"
        "density" -> density(a[1].toInt(), a.getOrNull(2)?.toIntOrNull())
        "imepolicy" -> imePolicy(a[1].toInt(), a.getOrNull(2)?.toIntOrNull())
        "pointer_start" -> Pointer.start(a[1].toInt())
        "pointer_stop" -> { Pointer.stop(); "" }
        "pointer" -> { Pointer.event(a[1].toInt(), a[2].toInt(), a[3].toInt()); "" }
        "text" -> typeText(a[1].toInt(), a.drop(2).joinToString("\t"))
        "key" -> { key(a[1].toInt(), a[2].toInt(), a.getOrNull(3)?.toIntOrNull() ?: 0); "" }
        "shot" -> shot(a[1].toInt())
        "audio_list" -> audioList()
        "audio_set" -> audioSet(a[1].toInt())
        "audio_clear" -> audioClear()
        "audio_recover" -> audioRecover(a.getOrNull(1).orEmpty(), a.getOrNull(2).orEmpty())
        "kbd_list" -> kbdList()
        "kbd_set" -> kbdSet(a[1], a[2])
        "sh" -> sh(a.drop(1).joinToString(" "))
        else -> throw IllegalArgumentException("unknown command ${a[0]}")
    }

    // ---- activity task manager ----

    private val atm: Any by lazy {
        Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null)!!
    }

    private fun atmCall(name: String, vararg args: Any?): Any? {
        val m = atm.javaClass.methods.first { it.name == name && it.parameterTypes.size == args.size }
        return m.invoke(atm, *args)
    }

    /**
     * Bring a task to the front and give it focus. setFocusedTask only reorders; startActivityFromRecents
     * re-applies launch defaults, which on this display means Xiaomi's floating-window mode, so it is the fallback
     * only and is told to keep multi-window mode.
     */
    private fun focus(taskId: Int) = focus(taskId, a11yStyle = true)

    /**
     * Bring a task to the front. setFocusedTask is what the system itself calls when a window is clicked: it
     * reorders *and* runs the transition that restacks the surfaces. A bare WindowContainerTransaction reorder
     * changes the order on paper only, leaving the old window's pixels on top, so it is used only on request.
     */
    private fun focus(taskId: Int, a11yStyle: Boolean) {
        if (!a11yStyle) {
            val token = taskToken(taskId)
            val wctClass = Class.forName("android.window.WindowContainerTransaction")
            val tokenClass = Class.forName("android.window.WindowContainerToken")
            val wct = wctClass.getConstructor().newInstance()
            wctClass.getMethod("reorder", tokenClass, Boolean::class.javaPrimitiveType).invoke(wct, token, true)
            val org = Class.forName("android.window.WindowOrganizer")
            org.getMethod("applyTransaction", wctClass).invoke(org.getConstructor().newInstance(), wct)
            return
        }
        try {
            atmCall("setFocusedTask", taskId)
        } catch (_: Throwable) {
            val opts = android.os.Bundle().apply { putInt("android.activity.windowingMode", 6) }
            atmCall("startActivityFromRecents", taskId, opts)
        }
    }

    /** Task ids on a display in true stacking order, top-most first. */
    private fun stacking(displayId: Int): List<Int> = try {
        (atmCall("getAllRootTaskInfosOnDisplay", displayId) as List<*>).mapNotNull { field(it, "taskId") as? Int }
    } catch (t: Throwable) { emptyList() }

    // ---- window container transactions (bounds + Xiaomi floating-window scale / hidden state) ----

    private fun taskToken(taskId: Int): Any {
        val list = atmCall("getTasks", 200, false, false, -1) as List<*>
        val t = list.firstOrNull { field(it, "taskId") == taskId } ?: throw IllegalStateException("no task $taskId")
        return field(t, "token") ?: throw IllegalStateException("no token")
    }

    private fun applyChange(taskId: Int, bounds: Rect?, build: (Any) -> Unit) {
        val token = taskToken(taskId)
        val wctClass = Class.forName("android.window.WindowContainerTransaction")
        val tokenClass = Class.forName("android.window.WindowContainerToken")
        val wct = wctClass.getConstructor().newInstance()
        if (bounds != null) wctClass.getMethod("setBounds", tokenClass, Rect::class.java).invoke(wct, token, bounds)
        val changeClass = Class.forName("miui.app.MiuiFreeFormManager\$MiuiFreeFormInfoChange")
        val change = changeClass.getConstructor().newInstance()
        build(change)
        wctClass.getMethod("setMiuiFreeformInfoChange", tokenClass, changeClass).invoke(wct, token, change)
        val org = Class.forName("android.window.WindowOrganizer")
        org.getMethod("applyTransaction", wctClass).invoke(org.getConstructor().newInstance(), wct)
    }

    /** Scale goes through a window transaction (only when it differs); bounds go through resizeTask, which Xiaomi's frame follows cleanly. */
    private fun place(taskId: Int, bounds: Rect, scale: Float) {
        val cur = try { field(freeformInfo?.invoke(null, taskId), "freeFormScale") as? Float } catch (t: Throwable) { null }
        if (cur == null || kotlin.math.abs(cur - scale) > 0.01f) {
            applyChange(taskId, null) { c ->
                c.javaClass.getMethod("setMiuiFreeformScale", Float::class.javaPrimitiveType).invoke(c, scale)
            }
        }
        atmCall("resizeTask", taskId, bounds, 0)
    }

    /** Put a task in the given windowing mode with the given bounds, in one transaction. */
    private fun wmode(taskId: Int, mode: Int, bounds: Rect) {
        val token = taskToken(taskId)
        val wctClass = Class.forName("android.window.WindowContainerTransaction")
        val tokenClass = Class.forName("android.window.WindowContainerToken")
        val wct = wctClass.getConstructor().newInstance()
        wctClass.getMethod("setWindowingMode", tokenClass, Int::class.javaPrimitiveType).invoke(wct, token, mode)
        wctClass.getMethod("setBounds", tokenClass, Rect::class.java).invoke(wct, token, bounds)
        // Keep our windows above the display's home screen, so clicking the desktop does not bury them.
        try {
            wctClass.getMethod("setAlwaysOnTop", tokenClass, Boolean::class.javaPrimitiveType).invoke(wct, token, true)
        } catch (_: Throwable) {
        }
        val org = Class.forName("android.window.WindowOrganizer")
        org.getMethod("applyTransaction", wctClass).invoke(org.getConstructor().newInstance(), wct)
    }

    /** Saves a PNG of one display to the phone's Pictures/Screenshots folder and returns its path. */
    private fun shot(displayId: Int): String {
        val physical = (displayUniqueId(displayId) ?: throw IllegalStateException("no display")).substringAfter("local:")
        val name = "HyperDesk_" + java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US).format(java.util.Date()) + ".png"
        val dir = "${Environment.getExternalStorageDirectory().path}/Pictures/Screenshots"
        val path = "$dir/$name"
        sh("mkdir -p \"$dir\"; screencap -d $physical -p \"$path\"; am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d \"file://$path\" >/dev/null 2>&1")
        return path
    }

    /** Minimize = send the task behind the display's home screen; restore = bring it back to the top. */
    private fun hide(taskId: Int, hidden: Boolean) {
        val token = taskToken(taskId)
        val wctClass = Class.forName("android.window.WindowContainerTransaction")
        val tokenClass = Class.forName("android.window.WindowContainerToken")
        val wct = wctClass.getConstructor().newInstance()
        wctClass.getMethod("reorder", tokenClass, Boolean::class.javaPrimitiveType).invoke(wct, token, !hidden)
        val org = Class.forName("android.window.WindowOrganizer")
        org.getMethod("applyTransaction", wctClass).invoke(org.getConstructor().newInstance(), wct)
    }

    private fun field(o: Any?, name: String): Any? {
        if (o == null) return null
        var c: Class<*>? = o.javaClass
        while (c != null) {
            try {
                val f = c.getDeclaredField(name)
                f.isAccessible = true
                return f.get(o)
            } catch (_: NoSuchFieldException) {
                c = c.superclass
            }
        }
        return null
    }

    private val freeformInfo by lazy {
        try {
            Class.forName("miui.app.MiuiFreeFormManager").getMethod("getFreeFormStackInfoByStackId", Int::class.javaPrimitiveType)
        } catch (t: Throwable) { null }
    }

    private fun tasks(displayId: Int): String {
        val raw = atmCall("getTasks", 200, false, false, displayId) as List<*>
        // getTasks is in most-recently-used order; what is drawn on top is the stacking order.
        val z = if (displayId >= 0) stacking(displayId) else emptyList()
        val list = if (z.isEmpty()) raw else raw.sortedBy { t -> z.indexOf(field(t, "taskId") as Int).let { i -> if (i < 0) Int.MAX_VALUE else i } }
        val arr = JSONArray()
        for (t in list) {
            val o = JSONObject()
            val id = field(t, "taskId") as Int
            o.put("id", id)
            o.put("display", field(t, "displayId") ?: 0)
            val top = field(t, "baseActivity") ?: field(t, "realActivity") ?: field(t, "topActivity")
            val cn = top as? android.content.ComponentName
            o.put("pkg", cn?.packageName ?: "")
            o.put("cls", cn?.className ?: "")
            o.put("visible", field(t, "isVisible") ?: false)
            o.put("focused", field(t, "isFocused") ?: false)
            val wc = field(field(t, "configuration"), "windowConfiguration")
            val b = wc?.javaClass?.getMethod("getBounds")?.invoke(wc) as? Rect
            o.put("mode", wc?.javaClass?.getMethod("getWindowingMode")?.invoke(wc) ?: 0)
            if (b != null) o.put("bounds", JSONArray(listOf(b.left, b.top, b.right, b.bottom)))
            try {
                val info = freeformInfo?.invoke(null, id)
                if (info != null) {
                    o.put("scale", (field(info, "freeFormScale") as? Float)?.toDouble() ?: 1.0)
                    o.put("ffmode", field(info, "windowState") ?: -1)
                }
            } catch (_: Throwable) {
            }
            arr.put(o)
        }
        return arr.toString()
    }

    // ---- input: keep mice and touchpads on the external display ----

    private val im: Any by lazy {
        val b = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, "input") as IBinder
        Class.forName("android.hardware.input.IInputManager\$Stub").getMethod("asInterface", IBinder::class.java).invoke(null, b)!!
    }

    private fun displayUniqueId(displayId: Int): String? {
        val g = Class.forName("android.hardware.display.DisplayManagerGlobal").getMethod("getInstance").invoke(null)
        val info = g.javaClass.getMethod("getDisplayInfo", Int::class.javaPrimitiveType).invoke(g, displayId)
        return field(info, "uniqueId") as? String
    }

    private const val TOUCHPAD_NAME = "HyperDesk Touchpad"

    /** displayId < 0 removes all associations made by this server. Returns the number of external pointer devices bound. */
    private fun mouse(displayId: Int): String {
        val remove = im.javaClass.getMethod("removeUniqueIdAssociationByDescriptor", String::class.java)
        synchronized(associated) {
            if (displayId < 0) {
                for (d in associated.keys) try { remove.invoke(im, d) } catch (_: Throwable) {}
                val n = associated.size
                associated.clear()
                resetMouseScaling()
                return n.toString()
            }
            val unique = displayUniqueId(displayId) ?: throw IllegalStateException("no display $displayId")
            val add = im.javaClass.getMethod("addUniqueIdAssociationByDescriptor", String::class.java, String::class.java)
            val ids = im.javaClass.getMethod("getInputDeviceIds").invoke(im) as IntArray
            var n = 0
            for (id in ids) {
                val dev = im.javaClass.getMethod("getInputDevice", Int::class.javaPrimitiveType).invoke(im, id) as? InputDevice ?: continue
                if (!dev.isExternal || dev.isVirtual || dev.name == TOUCHPAD_NAME) continue
                val pointer = dev.supportsSource(InputDevice.SOURCE_MOUSE) || dev.supportsSource(InputDevice.SOURCE_TOUCHPAD)
                if (!pointer) continue
                val prev = associated[dev.descriptor]
                if (prev != unique) {
                    if (prev != null) try { remove.invoke(im, dev.descriptor) } catch (_: Throwable) {}
                    add.invoke(im, dev.descriptor, unique)
                    associated[dev.descriptor] = unique
                }
                n++
            }
            return n.toString()
        }
    }

    /** Associates only the virtual phone touchpad device with [displayId], without touching external mice. */
    private fun bindTouchpad(displayId: Int): String? {
        val unique = displayUniqueId(displayId) ?: throw IllegalStateException("no display $displayId")
        val add = im.javaClass.getMethod("addUniqueIdAssociationByDescriptor", String::class.java, String::class.java)
        val remove = im.javaClass.getMethod("removeUniqueIdAssociationByDescriptor", String::class.java)
        val ids = im.javaClass.getMethod("getInputDeviceIds").invoke(im) as IntArray
        for (id in ids) {
            val dev = im.javaClass.getMethod("getInputDevice", Int::class.javaPrimitiveType).invoke(im, id) as? InputDevice ?: continue
            if (dev.name != TOUCHPAD_NAME) continue
            try { remove.invoke(im, dev.descriptor) } catch (_: Throwable) {}
            add.invoke(im, dev.descriptor, unique)
            return dev.descriptor
        }
        return null
    }

    private fun unbindTouchpad(descriptor: String?) {
        if (descriptor == null) return
        try {
            im.javaClass.getMethod("removeUniqueIdAssociationByDescriptor", String::class.java).invoke(im, descriptor)
        } catch (_: Throwable) {
        }
    }

    private val hasGlobalMouseAccel: Boolean by lazy {
        if (android.os.Build.VERSION.SDK_INT >= 37) return@lazy true
        try {
            val cls = Class.forName("android.hardware.input.InputSettings")
            cls.methods.any {
                it.name == "setMouseAccelerationEnabled" ||
                    it.name == "isMousePointerAccelerationEnabled"
            }
        } catch (_: Throwable) {
            false
        }
    }

    private fun setMouseScaling(displayId: Int, enabled: Boolean) {
        try {
            val m = im.javaClass.methods.firstOrNull {
                (it.name == "setMouseScalingEnabled" || it.name == "setMousePointerAccelerationEnabled") &&
                    it.parameterTypes.contentEquals(arrayOf(Boolean::class.javaPrimitiveType, Int::class.javaPrimitiveType))
            } ?: return
            m.invoke(im, enabled, displayId)
            synchronized(unscaledDisplays) {
                if (enabled) unscaledDisplays.remove(displayId) else unscaledDisplays.add(displayId)
            }
        } catch (_: Throwable) {
        }
    }

    private fun resetMouseScaling() {
        val ids = synchronized(unscaledDisplays) { unscaledDisplays.toList().also { unscaledDisplays.clear() } }
        for (d in ids) setMouseScaling(d, true)
    }

    /**
     * Applies mouse sensitivity ([speed] in -7..+7) and pointer acceleration ([accel]).
     * Calls `tryPointerSpeed` first for immediate response, then persists both Settings.System keys
     * which `InputManagerService` observes to reconfigure `InputReader`.
     */
    private fun mouseCfg(speed: Int, accel: Boolean, displayId: Int): String {
        val clamped = speed.coerceIn(-7, 7)
        try {
            im.javaClass.getMethod("tryPointerSpeed", Int::class.javaPrimitiveType).invoke(im, clamped)
        } catch (_: Throwable) {
        }
        val accelVal = if (accel) 1 else 0
        sh("settings put system pointer_speed $clamped; settings put system mouse_pointer_acceleration_enabled $accelVal")
        // On earlier Android 16 builds without the global system toggle, fall back to per-display scaling if permitted.
        if (!hasGlobalMouseAccel) {
            if (accel) resetMouseScaling()
            else if (displayId > 0) setMouseScaling(displayId, false)
        }
        return "ok"
    }

    // ---- phone panel power (the monitor keeps running) ----

    private var panelViaDms = false

    /**
     * Load DisplayControl once and keep its ClassLoader alive: libandroid_servers.so registers JNI methods
     * against the first ClassLoader that opens it, so creating a fresh ClassLoader per call breaks every call
     * after the first with UnsatisfiedLinkError.
     */
    private val displayControl: Class<*> by lazy {
        val cp = android.system.Os.getenv("SYSTEMSERVERCLASSPATH")?.takeIf { it.isNotEmpty() }
            ?: "/system/framework/services.jar"
        val factory = Class.forName("com.android.internal.os.ClassLoaderFactory")
        val cl = factory.getDeclaredMethod(
            "createClassLoader", String::class.java, String::class.java, String::class.java,
            ClassLoader::class.java, Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType, String::class.java,
        ).invoke(null, cp, null, null, ClassLoader.getSystemClassLoader(), 0, true, null) as ClassLoader
        val dc = cl.loadClass("com.android.server.display.DisplayControl")
        val load = Runtime::class.java.getDeclaredMethod("loadLibrary0", Class::class.java, String::class.java)
        load.isAccessible = true
        load.invoke(Runtime.getRuntime(), dc, "android_servers")
        dc
    }

    private fun setSurfacePowerMode(physicalId: Long, mode: Int): Boolean = try {
        val token = displayControl.getMethod("getPhysicalDisplayToken", Long::class.javaPrimitiveType)
            .invoke(null, physicalId) as? IBinder ?: return false
        Class.forName("android.view.SurfaceControl")
            .getMethod("setDisplayPowerMode", IBinder::class.java, Int::class.javaPrimitiveType)
            .invoke(null, token, mode)
        true
    } catch (t: Throwable) {
        val c = (t as? java.lang.reflect.InvocationTargetException)?.targetException ?: t
        System.err.println("setSurfacePowerMode($mode): $c")
        false
    }

    private fun requestDisplayPower(mode: Int): Boolean = try {
        val g = Class.forName("android.hardware.display.DisplayManagerGlobal").getMethod("getInstance").invoke(null)
        // Android 15 QPR2+ / 16 / 17: requestDisplayPower(int displayId, int state)
        // Display.STATE_OFF = 1, Display.STATE_UNKNOWN = 0 (reset to expected power state).
        val intMethod = g.javaClass.methods.firstOrNull {
            it.name == "requestDisplayPower" &&
                it.parameterTypes.contentEquals(arrayOf(Int::class.javaPrimitiveType, Int::class.javaPrimitiveType))
        }
        val boolMethod = if (intMethod == null) {
            g.javaClass.methods.firstOrNull {
                it.name == "requestDisplayPower" &&
                    it.parameterTypes.contentEquals(arrayOf(Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType))
            }
        } else null
        when {
            intMethod != null -> intMethod.invoke(g, 0, if (mode == 0) 1 else 0) as? Boolean ?: false
            boolMethod != null -> boolMethod.invoke(g, 0, mode != 0) as? Boolean ?: false
            else -> false
        }
    } catch (t: Throwable) {
        val c = (t as? java.lang.reflect.InvocationTargetException)?.targetException ?: t
        System.err.println("requestDisplayPower($mode): $c")
        false
    }

    private fun panelPowerMode(physicalId: Long): String? {
        val out = sh("dumpsys SurfaceFlinger | grep -E '^Display |powerMode='")
        var inBlock = false
        for (line in out.lines()) {
            val trimmed = line.trim()
            if (trimmed == "Display $physicalId") {
                inBlock = true
            } else if (inBlock) {
                val m = Regex("powerMode=(\\S+)").find(trimmed)
                if (m != null) return m.groupValues[1]
                if (trimmed.startsWith("Display ")) inBlock = false
            }
        }
        return null
    }

    /**
     * Powers the phone's built-in display off (mode 0) or restores it (mode != 0).
     * Returns "hw" when the panel is confirmed off in SurfaceFlinger, "fallback" when hardware power-off
     * is rejected or ignored (the app then relies on its OLED blackout overlay), or "ok" on restore.
     */
    private fun panel(mode: Int): String {
        val unique = displayUniqueId(0) ?: throw IllegalStateException("no default display")
        val physicalId = unique.substringAfter("local:").toLong()
        if (mode != 0) {
            if (panelViaDms) {
                requestDisplayPower(mode)
                panelViaDms = false
            }
            setSurfacePowerMode(physicalId, mode)
            return "ok"
        }
        if (setSurfacePowerMode(physicalId, 0) && panelPowerMode(physicalId).equals("Off", ignoreCase = true)) {
            panelViaDms = false
            return "hw"
        }
        if (requestDisplayPower(0) && panelPowerMode(physicalId).equals("Off", ignoreCase = true)) {
            panelViaDms = true
            return "hw"
        }
        // If SurfaceFlinger already reported Off before either call failed, accept it as hw off.
        if (panelPowerMode(physicalId).equals("Off", ignoreCase = true)) return "hw"
        return "fallback"
    }

    /**
     * HyperOS sometimes gives the phone the external display's navigation bar (no recents button).
     * Flipping the gesture-navigation setting and restoring it makes SystemUI rebuild the bar.
     */
    private fun fixNav(): String {
        val out = sh("dumpsys window windows | grep -A3 -E 'Window\\{.* NavigationBar' | grep -E 'Window #|mDisplayId'")
        var name = ""
        var broken = false
        for (line in out.lines()) {
            Regex("NavigationBar(\\d+)").find(line)?.let { name = it.groupValues[1] }
            Regex("mDisplayId=(\\d+)").find(line)?.let { if (it.groupValues[1] == "0" && name != "0") broken = true }
        }
        if (!broken) return "ok"
        val cur = sh("settings get global force_fsg_nav_bar").trim().let { if (it == "1") "1" else "0" }
        sh("settings put global force_fsg_nav_bar ${if (cur == "1") "0" else "1"}")
        Thread.sleep(1500)
        sh("settings put global force_fsg_nav_bar $cur")
        return "fixed"
    }

    // ---- desktop display (Android 17 / HyperOS 4) ----

    /**
     * On Android 17 a connected monitor is kept in mirroring mode, and a mirroring display may not show app windows.
     * A virtual display that holds its own content may, so the desktop runs on one of those instead, created here
     * with the shell's rights and drawn into a surface the app shows full-screen on the monitor.
     */
    object DesktopDisplay {
        // PUBLIC | OWN_CONTENT_ONLY | SUPPORTS_TOUCH | SHOULD_SHOW_SYSTEM_DECORATIONS | TRUSTED
        private const val FLAGS = 1 or 8 or 64 or 512 or 1024
        // VIRTUAL_DISPLAY_FLAG_SECURE (requires CAPTURE_SECURE_VIDEO_OUTPUT; succeeds with root Shizuku).
        private const val FLAG_SECURE = 4
        private var callback: Any? = null
        var id = -1
            private set
        var isSecure = false
            private set

        private val dms: Any by lazy {
            val b = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, "display") as IBinder
            Class.forName("android.hardware.display.IDisplayManager\$Stub").getMethod("asInterface", IBinder::class.java).invoke(null, b)!!
        }

        private fun call(name: String, vararg args: Any?): Any? =
            dms.javaClass.methods.first { it.name == name && it.parameterTypes.size == args.size }.invoke(dms, *args)

        private fun buildConfig(surface: android.view.Surface, width: Int, height: Int, dpi: Int, flags: Int): Any {
            val b = android.hardware.display.VirtualDisplayConfig.Builder("HyperDesk", width, height, dpi)
                .setFlags(flags)
                .setSurface(surface)
            // No requested refresh rate: HyperOS's compositor gates virtual displays that ask for one and can stop
            // drawing them altogether. Without it the display simply follows the phone's own rate.
            // Optional extras, not present on every build: let every app resize freely, and allow a home screen.
            for ((name, value) in listOf("setIgnoreActivitySizeRestrictions" to true, "setHomeSupported" to true)) {
                try { b.javaClass.getMethod(name, Boolean::class.javaPrimitiveType).invoke(b, value) } catch (_: Throwable) {}
            }
            return b.build()
        }

        private fun tryCreate(surface: android.view.Surface, width: Int, height: Int, dpi: Int, flags: Int): Pair<Int, Any>? {
            val pkgs = if (android.os.Process.myUid() == 0) listOf("android", "com.android.shell") else listOf("com.android.shell")
            for (pkg in pkgs) {
                try {
                    val cb = Class.forName("android.hardware.display.IVirtualDisplayCallback\$Stub")
                        .getMethod("asInterface", IBinder::class.java).invoke(null, android.os.Binder())!!
                    val newId = call("createVirtualDisplay", buildConfig(surface, width, height, dpi, flags), cb, null, pkg) as Int
                    if (newId >= 0) return newId to cb
                } catch (_: Throwable) {
                }
            }
            return null
        }

        @Synchronized
        fun create(surface: android.view.Surface, width: Int, height: Int, dpi: Int): Int {
            release()
            // Try with VIRTUAL_DISPLAY_FLAG_SECURE first so FLAG_SECURE apps (banking, password managers)
            // render on the monitor when running with root privileges; fall back to standard flags on non-root shell.
            val created = tryCreate(surface, width, height, dpi, FLAGS or FLAG_SECURE)?.also { isSecure = true }
                ?: tryCreate(surface, width, height, dpi, FLAGS)?.also { isSecure = false }
                ?: throw IllegalStateException("createVirtualDisplay failed")
            id = created.first
            callback = created.second
            return id
        }

        @Synchronized
        fun release() {
            val cb = callback ?: return
            callback = null
            id = -1
            isSecure = false
            try { call("releaseVirtualDisplay", cb) } catch (_: Throwable) {}
        }

        @Synchronized
        fun resize(width: Int, height: Int, dpi: Int) {
            call("resizeVirtualDisplay", callback ?: throw IllegalStateException("no desktop display"), width, height, dpi)
        }
    }

    // ---- phone as touchpad: a virtual mouse the system treats like a real one ----

    /**
     * Injected motion events do not move the on-screen pointer, so we register a genuine input device through
     * the platform's `uinput` tool (the shell user may do this) and feed it relative motion.
     */
    object Pointer {
        const val MOVE = 0; const val SCROLL = 1; const val BUTTON = 2
        private var proc: Process? = null
        private var out: java.io.Writer? = null
        private var descriptor: String? = null
        @Volatile private var lastDisplayId = -1
        private var lastRespawnAt = 0L

        private fun spawnLocked() {
            stopProcessLocked()
            val p = ProcessBuilder("uinput", "-").redirectErrorStream(true).start()
            proc = p
            out = p.outputStream.writer()
            thread(isDaemon = true) { try { p.inputStream.copyTo(java.io.OutputStream.nullOutputStream()) } catch (_: Throwable) {} }
            // EV_KEY + EV_REL; left/right/middle buttons; X, Y, horizontal wheel, wheel.
            writeLocked("""{"id":1,"command":"register","name":"$TOUCHPAD_NAME","vid":6353,"pid":20107,"bus":"usb","configuration":[{"type":100,"data":[1,2]},{"type":101,"data":[272,273,274]},{"type":102,"data":[0,1,6,8]}]}""")
        }

        private fun stopProcessLocked() {
            unbindTouchpad(descriptor)
            descriptor = null
            try { out?.close() } catch (_: Throwable) {}
            try { proc?.destroy() } catch (_: Throwable) {}
            proc = null
            out = null
        }

        private fun tryBindLocked(displayId: Int, attempts: Int): Boolean {
            for (i in 0 until attempts) {
                val bound = try { bindTouchpad(displayId) } catch (_: Throwable) { null }
                if (bound != null) {
                    descriptor = bound
                    return true
                }
                if (i + 1 < attempts) Thread.sleep(100)
            }
            return false
        }

        @Synchronized
        fun start(displayId: Int): String {
            lastDisplayId = displayId
            val fresh = proc?.isAlive != true
            if (fresh) spawnLocked()
            if (tryBindLocked(displayId, if (fresh || descriptor == null) 15 else 3)) return "1"
            // If an existing uinput process went stale without dying, respawn once and retry.
            if (!fresh) {
                spawnLocked()
                if (tryBindLocked(displayId, 15)) return "1"
            }
            return "0"
        }

        @Synchronized
        fun stop() {
            lastDisplayId = -1
            stopProcessLocked()
        }

        private fun writeLocked(line: String): Boolean {
            val o = out ?: return false
            return try {
                o.write(line)
                o.write("\n")
                o.flush()
                true
            } catch (_: Throwable) {
                stopProcessLocked()
                false
            }
        }

        @Synchronized
        fun event(kind: Int, a: Int, b: Int) {
            if (proc?.isAlive != true) {
                val d = lastDisplayId
                val now = android.os.SystemClock.uptimeMillis()
                if (d <= 0 || now - lastRespawnAt < 3_000L) return
                lastRespawnAt = now
                try {
                    spawnLocked()
                    tryBindLocked(d, 8)
                } catch (_: Throwable) {
                    return
                }
            }
            val ev = when (kind) {
                MOVE -> buildString {
                    if (a != 0) append("2,0,$a,")
                    if (b != 0) append("2,1,$b,")
                    if (isEmpty()) return
                    append("0,0,0")
                }
                SCROLL -> buildString {
                    if (a != 0) append("2,8,$a,")
                    if (b != 0) append("2,6,$b,")
                    if (isEmpty()) return
                    append("0,0,0")
                }
                BUTTON -> "1,$a,$b,0,0,0"
                else -> return
            }
            writeLocked("""{"id":1,"command":"inject","events":[$ev]}""")
        }
    }

    /**
     * Streams raw kernel multi-touch frames from the built-in touchscreen evdev node while the phone
     * touchpad is active. On Android 16/17, AccessibilityInputFilter's multi-device policy cancels an
     * active touchscreen stream (ACTION_CANCEL) the moment our virtual uinput mouse emits HOVER_MOVE;
     * reading evdev directly keeps continuous drags unbroken.
     */
    object Touch {
        private const val EV_SYN = 0x00
        private const val EV_KEY = 0x01
        private const val EV_ABS = 0x03
        private const val SYN_REPORT = 0x00
        private const val SYN_MT_REPORT = 0x02
        private const val SYN_DROPPED = 0x03
        private const val BTN_TOUCH = 0x14a
        private const val ABS_MT_SLOT = 0x2f
        private const val ABS_MT_POSITION_X = 0x35
        private const val ABS_MT_POSITION_Y = 0x36
        private const val ABS_MT_TRACKING_ID = 0x39
        private const val MAX_SLOTS = 10

        private data class Device(
            val path: String,
            val minX: Int,
            val maxX: Int,
            val minY: Int,
            val maxY: Int,
            val hasSlots: Boolean,
        )

        private class Slot {
            var trackingId = -1
            var rawX = 0
            var rawY = 0
            var active = false
        }

        private var cachedDevice: Device? = null
        @Volatile private var running = false
        private var readerThread: Thread? = null
        private var activeCallback: ITouchCallback? = null
        private var deathRecipient: IBinder.DeathRecipient? = null

        private fun findTouchscreen(): Device? {
            cachedDevice?.let { dev ->
                if (java.io.File(dev.path).canRead()) return dev
            }
            val out = try {
                sh("getevent -p 2>/dev/null")
            } catch (_: Throwable) {
                return null
            }
            val rangeRe = Regex("""\b00(2f|35|36|39)\s*:\s*value\s+-?\d+,\s*min\s+(-?\d+),\s*max\s+(-?\d+)""")
            var path: String? = null
            var name = ""
            var inAbs = false
            var direct = false
            var hasSlots = false
            var hasTracking = false
            var minX = 0; var maxX = -1
            var minY = 0; var maxY = -1
            var bestDirect: Device? = null
            var bestFallback: Device? = null

            fun finishBlock() {
                val p = path ?: return
                if (maxX > minX && maxY > minY && hasTracking && !name.contains("uinput", ignoreCase = true) && !name.contains("HyperDesk", ignoreCase = true)) {
                    val dev = Device(p, minX, maxX, minY, maxY, hasSlots)
                    if (direct && bestDirect == null) bestDirect = dev
                    else if (bestFallback == null) bestFallback = dev
                }
            }

            for (raw in out.lines()) {
                val line = raw.trim()
                if (line.startsWith("add device ")) {
                    finishBlock()
                    path = line.substringAfter(": ").trim().takeIf { it.startsWith("/dev/input/") }
                    name = ""
                    inAbs = false
                    direct = false
                    hasSlots = false
                    hasTracking = false
                    minX = 0; maxX = -1
                    minY = 0; maxY = -1
                    continue
                }
                if (line.startsWith("name:")) {
                    name = line.substringAfter("name:").trim().trim('"')
                    continue
                }
                if (line.startsWith("ABS (0003):")) {
                    inAbs = true
                } else if (line.startsWith("KEY (") || line.startsWith("REL (") || line.startsWith("MSC (") ||
                    line.startsWith("SW (") || line.startsWith("LED (") || line.startsWith("FF (") ||
                    line.startsWith("input props:")
                ) {
                    inAbs = false
                }
                if (line == "INPUT_PROP_DIRECT") {
                    direct = true
                    continue
                }
                if (inAbs) {
                    val m = rangeRe.find(line)
                    if (m != null) {
                        val mn = m.groupValues[2].toInt()
                        val mx = m.groupValues[3].toInt()
                        when (m.groupValues[1]) {
                            "2f" -> hasSlots = true
                            "35" -> { minX = mn; maxX = mx }
                            "36" -> { minY = mn; maxY = mx }
                            "39" -> hasTracking = true
                        }
                    }
                }
            }
            finishBlock()
            val chosen = bestDirect ?: bestFallback
            cachedDevice = chosen
            return chosen
        }

        @Synchronized
        fun start(cb: ITouchCallback): Boolean {
            stop()
            val dev = findTouchscreen() ?: return false
            val fd = try {
                android.system.Os.open(dev.path, android.system.OsConstants.O_RDONLY or android.system.OsConstants.O_NONBLOCK, 0)
            } catch (t: Throwable) {
                System.err.println("Touch.start open(${dev.path}): $t")
                return false
            }
            activeCallback = cb
            val dr = IBinder.DeathRecipient { stop() }
            deathRecipient = dr
            try {
                cb.asBinder().linkToDeath(dr, 0)
            } catch (_: Throwable) {
                try { android.system.Os.close(fd) } catch (_: Throwable) {}
                activeCallback = null
                deathRecipient = null
                return false
            }
            running = true
            readerThread = thread(isDaemon = true, name = "hyperdesk-touch") {
                runReader(fd, dev, cb)
            }
            return true
        }

        @Synchronized
        fun stop() {
            running = false
            val cb = activeCallback
            val dr = deathRecipient
            activeCallback = null
            deathRecipient = null
            if (cb != null && dr != null) {
                try { cb.asBinder().unlinkToDeath(dr, 0) } catch (_: Throwable) {}
            }
            val t = readerThread
            readerThread = null
            if (t != null && t !== Thread.currentThread()) {
                try { t.join(250) } catch (_: Throwable) {}
            }
        }

        private fun runReader(fd: java.io.FileDescriptor, dev: Device, cb: ITouchCallback) {
            val is64 = android.os.Process.is64Bit()
            val evSize = if (is64) 24 else 16
            val tOff = if (is64) 16 else 8
            val cOff = if (is64) 18 else 10
            val vOff = if (is64) 20 else 12
            val buf = ByteArray(evSize * 64)
            var pending = 0
            val slots = Array(MAX_SLOTS) { Slot() }
            var currentSlot = 0
            var hadActive = false
            val spanX = (dev.maxX - dev.minX).toFloat()
            val spanY = (dev.maxY - dev.minY).toFloat()
            val pfd = arrayOf(
                android.system.StructPollfd().apply {
                    this.fd = fd
                    events = android.system.OsConstants.POLLIN.toShort()
                },
            )

            try {
                while (running) {
                    val ready = try {
                        android.system.Os.poll(pfd, 50)
                    } catch (e: android.system.ErrnoException) {
                        if (e.errno == android.system.OsConstants.EINTR) continue
                        break
                    }
                    if (!running) break
                    if (ready <= 0) continue

                    val n = try {
                        android.system.Os.read(fd, buf, pending, buf.size - pending)
                    } catch (e: android.system.ErrnoException) {
                        if (e.errno == android.system.OsConstants.EAGAIN || e.errno == android.system.OsConstants.EINTR) continue
                        break
                    }
                    if (n <= 0) break
                    val total = pending + n
                    val aligned = total - (total % evSize)
                    var off = 0
                    while (off < aligned) {
                        val type = (buf[off + tOff].toInt() and 0xFF) or ((buf[off + tOff + 1].toInt() and 0xFF) shl 8)
                        val code = (buf[off + cOff].toInt() and 0xFF) or ((buf[off + cOff + 1].toInt() and 0xFF) shl 8)
                        val value = (buf[off + vOff].toInt() and 0xFF) or
                            ((buf[off + vOff + 1].toInt() and 0xFF) shl 8) or
                            ((buf[off + vOff + 2].toInt() and 0xFF) shl 16) or
                            (buf[off + vOff + 3].toInt() shl 24)
                        off += evSize

                        when (type) {
                            EV_ABS -> when (code) {
                                ABS_MT_SLOT -> currentSlot = value.coerceIn(0, MAX_SLOTS - 1)
                                ABS_MT_TRACKING_ID -> {
                                    val s = slots[currentSlot]
                                    if (value < 0) {
                                        s.trackingId = -1
                                        s.active = false
                                    } else {
                                        s.trackingId = value
                                        s.active = true
                                    }
                                }
                                ABS_MT_POSITION_X -> slots[currentSlot].rawX = value
                                ABS_MT_POSITION_Y -> slots[currentSlot].rawY = value
                            }
                            EV_KEY -> if (code == BTN_TOUCH && value == 0) {
                                for (s in slots) {
                                    s.trackingId = -1
                                    s.active = false
                                }
                            }
                            EV_SYN -> when (code) {
                                SYN_MT_REPORT -> if (!dev.hasSlots && currentSlot + 1 < MAX_SLOTS) currentSlot++
                                SYN_DROPPED -> {
                                    for (s in slots) {
                                        s.trackingId = -1
                                        s.active = false
                                    }
                                    currentSlot = 0
                                }
                                SYN_REPORT -> {
                                    var count = 0
                                    for (s in slots) if (s.active && s.trackingId >= 0) count++
                                    if (count > 0 || hadActive) {
                                        val ids = IntArray(count)
                                        val xs = FloatArray(count)
                                        val ys = FloatArray(count)
                                        var idx = 0
                                        for (s in slots) {
                                            if (s.active && s.trackingId >= 0) {
                                                ids[idx] = s.trackingId
                                                xs[idx] = ((s.rawX - dev.minX) / spanX).coerceIn(0f, 1f)
                                                ys[idx] = ((s.rawY - dev.minY) / spanY).coerceIn(0f, 1f)
                                                idx++
                                            }
                                        }
                                        hadActive = count > 0
                                        try {
                                            cb.onTouchFrame(android.os.SystemClock.uptimeMillis(), ids, xs, ys)
                                        } catch (_: Throwable) {
                                            running = false
                                            break
                                        }
                                    }
                                    if (!dev.hasSlots) {
                                        for (s in slots) {
                                            s.trackingId = -1
                                            s.active = false
                                        }
                                        currentSlot = 0
                                    }
                                }
                            }
                        }
                    }
                    pending = total - aligned
                    if (pending > 0) System.arraycopy(buf, aligned, buf, 0, pending)
                }
            } finally {
                try { android.system.Os.close(fd) } catch (_: Throwable) {}
            }
        }
    }

    // ---- keys and text for a specific display ----

    private val injector by lazy { im.javaClass.methods.first { it.name == "injectInputEvent" && it.parameterTypes.size == 2 } }

    private fun inject(ev: android.view.KeyEvent, displayId: Int) {
        try { ev.javaClass.getMethod("setDisplayId", Int::class.javaPrimitiveType).invoke(ev, displayId) } catch (_: Throwable) {}
        injector.invoke(im, ev, 0)
    }

    private fun key(displayId: Int, code: Int, meta: Int) {
        val now = android.os.SystemClock.uptimeMillis()
        for (action in intArrayOf(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.ACTION_UP)) {
            inject(android.view.KeyEvent(now, now, action, code, 0, meta, -1, 0, 0, InputDevice.SOURCE_KEYBOARD), displayId)
        }
    }

    /** Types text as key presses. Returns "partial" if some characters have no key (other scripts); the app then pastes instead. */
    private fun typeText(displayId: Int, text: String): String {
        val map = android.view.KeyCharacterMap.load(android.view.KeyCharacterMap.VIRTUAL_KEYBOARD)
        val events = map.getEvents(text.toCharArray()) ?: return "partial"
        for (e in events) inject(android.view.KeyEvent(e), displayId)
        return "ok"
    }

    /**
     * Where the on-screen keyboard appears for text fields on a display:
     * 0 = on that display, 1 = on the phone's screen instead, 2 = nowhere. Returns the policy now in force.
     */
    private fun imePolicy(displayId: Int, set: Int?): String {
        val wm = Class.forName("android.view.WindowManagerGlobal").getMethod("getWindowManagerService").invoke(null)!!
        if (set != null) {
            wm.javaClass.getMethod("setDisplayImePolicy", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType).invoke(wm, displayId, set)
        }
        return wm.javaClass.getMethod("getDisplayImePolicy", Int::class.javaPrimitiveType).invoke(wm, displayId)?.toString() ?: "0"
    }

    /**
     * Reads, and optionally sets, one display's density through the window manager itself (no shell parsing, so it
     * can never act on a different display). [set] = 0 clears the override. Returns "<native> <current>".
     */
    private fun density(displayId: Int, set: Int?): String {
        if (displayId <= 0) throw IllegalArgumentException("not an external display")
        val wm = Class.forName("android.view.WindowManagerGlobal").getMethod("getWindowManagerService").invoke(null)!!
        val int = Int::class.javaPrimitiveType
        val native = wm.javaClass.getMethod("getInitialDisplayDensity", int).invoke(wm, displayId) as Int
        if (native <= 0) throw IllegalStateException("display $displayId has no density")
        if (set != null) {
            // "Clearing" the override on an external display leaves it at the phone's density on HyperOS, not the
            // monitor's own, so native size is set explicitly instead.
            val value = if (set == 0) native else set.coerceIn(96, 640)
            wm.javaClass.getMethod("setForcedDisplayDensityForUser", int, int, int).invoke(wm, displayId, value, -2)
        }
        val current = wm.javaClass.getMethod("getBaseDisplayDensity", int).invoke(wm, displayId) as Int
        return "$native $current"
    }

    // ---- audio output routing (STRATEGY_MEDIA, requires shell's MODIFY_AUDIO_ROUTING) ----

    private val MEDIA_OUTPUT_TYPES = setOf(
        2,  // TYPE_BUILTIN_SPEAKER
        3,  // TYPE_WIRED_HEADSET
        4,  // TYPE_WIRED_HEADPHONES
        5,  // TYPE_LINE_ANALOG
        6,  // TYPE_LINE_DIGITAL
        8,  // TYPE_BLUETOOTH_A2DP
        9,  // TYPE_HDMI
        10, // TYPE_HDMI_ARC
        11, // TYPE_USB_DEVICE
        12, // TYPE_USB_ACCESSORY
        13, // TYPE_DOCK
        19, // TYPE_AUX_LINE
        22, // TYPE_USB_HEADSET
        23, // TYPE_HEARING_AID
        26, // TYPE_BLE_HEADSET
        27, // TYPE_BLE_SPEAKER
        29, // TYPE_HDMI_EARC
        30, // TYPE_BLE_BROADCAST
        31, // TYPE_DOCK_ANALOG
    )

    private val audioService: Any by lazy {
        val b = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, "audio") as IBinder
        Class.forName("android.media.IAudioService\$Stub").getMethod("asInterface", IBinder::class.java).invoke(null, b)!!
    }

    private val mediaAttributes: android.media.AudioAttributes by lazy {
        android.media.AudioAttributes.Builder().setUsage(android.media.AudioAttributes.USAGE_MEDIA).build()
    }

    private val mediaStrategyId: Int by lazy {
        try {
            val list = android.media.AudioManager::class.java.getMethod("getAudioProductStrategies").invoke(null) as List<*>
            val match = list.firstOrNull { s ->
                s?.javaClass?.getMethod("supportsAudioAttributes", android.media.AudioAttributes::class.java)
                    ?.invoke(s, mediaAttributes) == true
            }
            (match?.javaClass?.getMethod("getId")?.invoke(match) as? Int) ?: 0
        } catch (_: Throwable) {
            0
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun outputDevices(): List<android.media.AudioDeviceInfo> {
        val all = android.media.AudioManager::class.java
            .getMethod("getDevicesStatic", Int::class.javaPrimitiveType)
            .invoke(null, android.media.AudioManager.GET_DEVICES_OUTPUTS) as Array<android.media.AudioDeviceInfo>
        return all.filter { it.type in MEDIA_OUTPUT_TYPES }.distinctBy { d ->
            if (d.address.isNotEmpty()) "${d.type}:a:${d.address}" else "${d.type}:n:${d.productName}"
        }
    }

    private fun audioAttrList(methodName: String, vararg args: Any?): List<Pair<Int, String>> = try {
        val m = audioService.javaClass.methods.first { it.name == methodName && it.parameterTypes.size == args.size }
        val list = m.invoke(audioService, *args) as? List<*> ?: return emptyList()
        list.mapNotNull { a ->
            if (a == null) return@mapNotNull null
            val t = a.javaClass.getMethod("getType").invoke(a) as? Int ?: return@mapNotNull null
            val addr = (a.javaClass.getMethod("getAddress").invoke(a) as? String).orEmpty()
            t to addr
        }
    } catch (_: Throwable) {
        emptyList()
    }

    private fun matchesAudioAttr(
        dev: android.media.AudioDeviceInfo,
        attrs: List<Pair<Int, String>>,
        all: List<android.media.AudioDeviceInfo>,
    ): Boolean {
        val sameTypeCount = all.count { it.type == dev.type }
        val devAddr = dev.address
        return attrs.any { (t, addr) ->
            if (t != dev.type) return@any false
            addr == devAddr ||
                (addr.startsWith("XX:") && addr.length >= 5 && devAddr.length >= 5 && devAddr.endsWith(addr.takeLast(5), ignoreCase = true)) ||
                ((addr.isEmpty() || devAddr.isEmpty()) && sameTypeCount == 1)
        }
    }

    private fun toDeviceAttributes(dev: android.media.AudioDeviceInfo): Any {
        val cls = Class.forName("android.media.AudioDeviceAttributes")
        return try {
            cls.getConstructor(android.media.AudioDeviceInfo::class.java).newInstance(dev)
        } catch (_: Throwable) {
            // ROLE_OUTPUT = 2
            cls.getConstructor(Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, String::class.java)
                .newInstance(2, dev.type, dev.address)
        }
    }

    private data class AlsaCard(val card: Int, val usbId: String, val name: String, val playbackDevice: Int)

    private fun normalizeUsbId(raw: String): String {
        val parts = raw.trim().lowercase().split(':')
        if (parts.size != 2) return ""
        val v = parts[0].toIntOrNull(16) ?: return ""
        val p = parts[1].toIntOrNull(16) ?: return ""
        return "%04x:%04x".format(java.util.Locale.US, v, p)
    }

    private fun cardNumberOf(address: String): Int? =
        Regex("card=(\\d+);").find(address)?.groupValues?.get(1)?.toIntOrNull()

    /**
     * Reads attached USB ALSA cards from `/proc/asound`, falling back to `dumpsys usb` when SELinux
     * restricts `/proc/asound` for uid 2000.
     */
    private fun alsaUsbCards(): List<AlsaCard> {
        val out = ArrayList<AlsaCard>()
        val root = java.io.File("/proc/asound")
        if (root.isDirectory) {
            val playbackByCard = HashMap<Int, Int>()
            try {
                val pcm = java.io.File(root, "pcm")
                if (pcm.canRead()) {
                    val rx = Regex("^(\\d+)-(\\d+):.*playback", RegexOption.IGNORE_CASE)
                    for (line in pcm.readLines()) {
                        val m = rx.find(line.trim()) ?: continue
                        val card = m.groupValues[1].toIntOrNull() ?: continue
                        val dev = m.groupValues[2].toIntOrNull() ?: continue
                        val cur = playbackByCard[card]
                        if (cur == null || dev < cur) playbackByCard[card] = dev
                    }
                }
            } catch (_: Throwable) {
            }
            val dirs = try { root.listFiles() } catch (_: Throwable) { null }
            if (dirs != null) {
                for (dir in dirs) {
                    val m = Regex("^card(\\d+)$").matchEntire(dir.name) ?: continue
                    val card = m.groupValues[1].toIntOrNull() ?: continue
                    val usbId = try {
                        java.io.File(dir, "usbid").takeIf { it.canRead() }?.readText()?.let(::normalizeUsbId).orEmpty()
                    } catch (_: Throwable) {
                        ""
                    }
                    if (usbId.isEmpty()) continue
                    val idName = try {
                        java.io.File(dir, "id").takeIf { it.canRead() }?.readText()?.trim().orEmpty()
                    } catch (_: Throwable) {
                        ""
                    }
                    out.add(AlsaCard(card, usbId, idName, playbackByCard[card] ?: -1))
                }
            }
        }
        if (out.isNotEmpty()) return out.sortedBy { it.card }
        return alsaCardsFromDumpsys()
    }

    /** Fallback parser for `dumpsys usb` (AlsaCardsParser records printed by system_server). */
    private fun alsaCardsFromDumpsys(): List<AlsaCard> = try {
        val dump = sh("dumpsys usb 2>/dev/null")
        val out = ArrayList<AlsaCard>()
        val seen = HashSet<Int>()
        // Match lines containing cardNum / card and hasPlayback / cardName from UsbAlsaManager dumps.
        val cardRx = Regex("card(?:Num)?\\s*[:=]\\s*(\\d+)", RegexOption.IGNORE_CASE)
        val nameRx = Regex("(?:cardName|name)\\s*[:=]\\s*([^,\\]\\n]+)", RegexOption.IGNORE_CASE)
        val pbRx = Regex("hasPlayback\\s*[:=]\\s*(true|false)", RegexOption.IGNORE_CASE)
        val usbRx = Regex("([0-9a-fA-F]{4}:[0-9a-fA-F]{4})")
        for (line in dump.lines()) {
            val pb = pbRx.find(line) ?: continue
            val cm = cardRx.find(line) ?: continue
            val card = cm.groupValues[1].toIntOrNull() ?: continue
            if (!seen.add(card)) continue
            val hasPb = pb.groupValues[1].equals("true", ignoreCase = true)
            val name = nameRx.find(line)?.groupValues?.get(1)?.trim().orEmpty()
            val usbId = usbRx.find(line)?.groupValues?.get(1)?.let(::normalizeUsbId).orEmpty()
            out.add(AlsaCard(card, usbId, name, if (hasPb) 0 else -1))
        }
        out.sortedBy { it.card }
    } catch (_: Throwable) {
        emptyList()
    }

    private fun buildDeviceAttributes(type: Int, address: String, name: String): Any {
        val cls = Class.forName("android.media.AudioDeviceAttributes")
        return try {
            // ROLE_OUTPUT = 2
            cls.getConstructor(Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, String::class.java)
                .newInstance(2, type, address)
        } catch (_: Throwable) {
            val c = cls.constructors.first { it.parameterTypes.size == 6 }
            c.newInstance(2, type, address, name, emptyList<Any>(), emptyList<Any>())
        }
    }

    private fun setWiredDeviceState(type: Int, address: String, name: String, state: Int): Boolean {
        val attr = buildDeviceAttributes(type, address, name)
        val methods = audioService.javaClass.methods.filter { it.name == "setWiredDeviceConnectionState" }
        methods.firstOrNull { it.parameterTypes.size == 4 && it.parameterTypes[0].name == "android.media.AudioDeviceAttributes" }?.let { m ->
            m.invoke(audioService, attr, state, "hyperdesk", false)
            return true
        }
        methods.firstOrNull { it.parameterTypes.size == 3 && it.parameterTypes[0].name == "android.media.AudioDeviceAttributes" }?.let { m ->
            m.invoke(audioService, attr, state, "hyperdesk")
            return true
        }
        methods.firstOrNull { it.parameterTypes.size == 5 }?.let { m ->
            m.invoke(audioService, type, state, address, name, "hyperdesk")
            return true
        }
        return false
    }

    /**
     * When a USB hub has both a webcam and a real USB audio interface, Android's UsbAlsaManager often
     * claims the single USB audio slot for the webcam and ignores the audio interface. This disconnects
     * any conflicting webcam output and registers the evicted ALSA playback card with AudioService.
     */
    private fun audioRecover(webcamCsv: String, audioCsv: String): String {
        val webcamIds = webcamCsv.split(',').mapNotNull { normalizeUsbId(it).ifEmpty { null } }.toSet()
        val wantedAudioIds = audioCsv.split(',').mapNotNull { normalizeUsbId(it).ifEmpty { null } }.toSet()
        val cards = alsaUsbCards()
        if (cards.isEmpty()) return "none"
        val cardUsbMap = cards.associate { it.card to it.usbId }
        val devices = outputDevices()
        val registeredCards = devices.mapNotNull { cardNumberOf(it.address) }.toSet()

        val missing = cards.filter { c ->
            c.playbackDevice >= 0 &&
                c.card !in registeredCards &&
                (c.usbId.isEmpty() || c.usbId !in webcamIds) &&
                (c.usbId.isEmpty() || wantedAudioIds.isEmpty() || c.usbId in wantedAudioIds)
        }
        if (missing.isEmpty()) return "none"

        var disconnectedWebcam = false
        for (d in devices) {
            if (d.type != 11 && d.type != 22 && d.type != 12) continue
            val usbId = cardNumberOf(d.address)?.let { cardUsbMap[it] } ?: continue
            if (usbId.isNotEmpty() && usbId in webcamIds) {
                try {
                    if (setWiredDeviceState(d.type, d.address, d.productName?.toString().orEmpty(), 0)) {
                        disconnectedWebcam = true
                    }
                } catch (_: Throwable) {
                }
            }
        }
        if (disconnectedWebcam) {
            try { Thread.sleep(120) } catch (_: Throwable) {}
        }

        val target = missing.first()
        val addr = "card=${target.card};device=${target.playbackDevice}"
        val ok = setWiredDeviceState(11 /* TYPE_USB_DEVICE */, addr, target.name.ifEmpty { "USB Audio" }, 1)
        return if (ok) "recovered:${target.card}:${target.playbackDevice}" else "failed"
    }

    private fun audioList(): String {
        val devices = outputDevices()
        val cardUsbMap = alsaUsbCards().associate { it.card to it.usbId }
        val active = audioAttrList("getDevicesForAttributes", mediaAttributes)
            .ifEmpty { audioAttrList("getDevicesForAttributesUnprotected", mediaAttributes) }
        val preferred = audioAttrList("getPreferredDevicesForStrategy", mediaStrategyId)
        val arr = JSONArray()
        for (d in devices) {
            val o = JSONObject()
            o.put("id", d.id)
            o.put("type", d.type)
            o.put("name", d.productName?.toString().orEmpty())
            o.put("address", d.address)
            o.put("usbid", cardNumberOf(d.address)?.let { cardUsbMap[it] }.orEmpty())
            o.put("active", matchesAudioAttr(d, active, devices))
            o.put("preferred", matchesAudioAttr(d, preferred, devices))
            arr.put(o)
        }
        return JSONObject()
            .put("hasPreferred", preferred.isNotEmpty())
            .put("devices", arr)
            .toString()
    }

    private fun audioSet(deviceId: Int): String {
        val dev = outputDevices().firstOrNull { it.id == deviceId }
            ?: throw IllegalArgumentException("no audio output $deviceId")
        val attr = toDeviceAttributes(dev)
        val m = audioService.javaClass.methods.first { it.name == "setPreferredDevicesForStrategy" && it.parameterTypes.size == 2 }
        val rc = m.invoke(audioService, mediaStrategyId, listOf(attr)) as Int
        if (rc != 0) throw IllegalStateException("setPreferredDevicesForStrategy returned $rc")
        return "ok"
    }

    private fun audioClear(): String {
        val m = audioService.javaClass.methods.first { it.name == "removePreferredDevicesForStrategy" && it.parameterTypes.size == 1 }
        val rc = m.invoke(audioService, mediaStrategyId) as Int
        if (rc != 0) throw IllegalStateException("removePreferredDevicesForStrategy returned $rc")
        return "ok"
    }

    // ---- physical keyboard layouts (requires shell's SET_KEYBOARD_LAYOUT) ----

    private val imm: Any? by lazy {
        try {
            val b = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, "input_method") as? IBinder
                ?: return@lazy null
            Class.forName("com.android.internal.view.IInputMethodManager\$Stub").getMethod("asInterface", IBinder::class.java).invoke(null, b)
        } catch (_: Throwable) {
            null
        }
    }

    private fun currentUserId(): Int = try {
        Class.forName("android.app.ActivityManager").getMethod("getCurrentUser").invoke(null) as? Int ?: 0
    } catch (_: Throwable) {
        0
    }

    private fun extractSafeList(obj: Any?): List<*> {
        if (obj == null) return emptyList<Any>()
        if (obj is List<*>) return obj
        return try {
            obj.javaClass.getMethod("extractFrom", obj.javaClass).invoke(null, obj) as? List<*> ?: emptyList<Any>()
        } catch (_: Throwable) {
            emptyList<Any>()
        }
    }

    private fun currentIme(userId: Int): Pair<Any?, Any?> {
        val svc = imm ?: return null to null
        val imeInfo = try {
            svc.javaClass.getMethod("getCurrentInputMethodInfoAsUser", Int::class.javaPrimitiveType).invoke(svc, userId)
        } catch (_: Throwable) {
            null
        } ?: run {
            val list = try {
                val m = svc.javaClass.methods.firstOrNull { it.name == "getEnabledInputMethodList" && it.parameterTypes.size == 1 }
                    ?: svc.javaClass.methods.firstOrNull { it.name == "getEnabledInputMethodList" && it.parameterTypes.isEmpty() }
                extractSafeList(if (m == null) null else if (m.parameterTypes.size == 1) m.invoke(svc, userId) else m.invoke(svc))
            } catch (_: Throwable) {
                emptyList<Any>()
            }
            val def = sh("settings get secure default_input_method").trim()
            list.firstOrNull { it?.javaClass?.getMethod("getId")?.invoke(it) == def } ?: list.firstOrNull()
        }

        val imeSub = try {
            svc.javaClass.getMethod("getCurrentInputMethodSubtype", Int::class.javaPrimitiveType).invoke(svc, userId)
        } catch (_: NoSuchMethodException) {
            try { svc.javaClass.getMethod("getCurrentInputMethodSubtype").invoke(svc) } catch (_: Throwable) { null }
        } catch (_: Throwable) {
            null
        } ?: run {
            val id = try { imeInfo?.javaClass?.getMethod("getId")?.invoke(imeInfo) as? String } catch (_: Throwable) { null }
            if (id == null) return@run null
            val subs = try {
                val m = svc.javaClass.methods.firstOrNull { it.name == "getEnabledInputMethodSubtypeList" && it.parameterTypes.size == 3 }
                    ?: svc.javaClass.methods.firstOrNull { it.name == "getEnabledInputMethodSubtypeList" && it.parameterTypes.size == 2 }
                extractSafeList(
                    when (m?.parameterTypes?.size) {
                        3 -> m.invoke(svc, id, true, userId)
                        2 -> m.invoke(svc, id, true)
                        else -> null
                    },
                )
            } catch (_: Throwable) {
                emptyList<Any>()
            }
            subs.firstOrNull {
                try { it?.javaClass?.getMethod("getMode")?.invoke(it) == "keyboard" } catch (_: Throwable) { false }
            } ?: subs.firstOrNull()
        }
        return imeInfo to imeSub
    }

    private fun externalKeyboards(): List<InputDevice> {
        val ids = im.javaClass.getMethod("getInputDeviceIds").invoke(im) as IntArray
        val seen = HashSet<String>()
        val out = ArrayList<InputDevice>()
        for (id in ids) {
            val dev = im.javaClass.getMethod("getInputDevice", Int::class.javaPrimitiveType).invoke(im, id) as? InputDevice ?: continue
            if (!dev.isExternal || dev.isVirtual || !dev.isEnabled) continue
            if (dev.keyboardType != InputDevice.KEYBOARD_TYPE_ALPHABETIC) continue
            if (!dev.supportsSource(InputDevice.SOURCE_KEYBOARD)) continue
            if (dev.name.contains("HyperDesk")) continue
            if (seen.add(dev.descriptor)) out.add(dev)
        }
        return out
    }

    private val layoutOverrides = java.util.concurrent.ConcurrentHashMap<String, String>()

    private fun allKeyboardLayouts(): Array<*> =
        (im.javaClass.getMethod("getKeyboardLayouts").invoke(im) as? Array<*>) ?: emptyArray<Any>()

    private fun parseLayoutResult(res: Any?): Pair<String, Int> {
        if (res == null) return "" to 0
        val desc = (res.javaClass.getMethod("getLayoutDescriptor").invoke(res) as? String).orEmpty()
        val criteria = (res.javaClass.getMethod("getSelectionCriteria").invoke(res) as? Int) ?: 0
        return desc to criteria
    }

    /**
     * When the active IME has no subtypes, calling getKeyboardLayoutForInputDevice with a null subtype throws
     * SecurityException as uid 2000 on Android 15+. Probe any IME with a subtype for a device-level override
     * (`LAYOUT_SELECTION_CRITERIA_DEVICE` = 2), falling back to the override last set by this server.
     */
    private fun deviceOverrideLayout(
        ident: Any,
        descriptor: String,
        userId: Int,
        getLayout: java.lang.reflect.Method,
    ): Pair<String, Int> {
        val svc = imm
        if (svc != null) {
            val allImes = try {
                val m = svc.javaClass.methods.firstOrNull { it.name == "getInputMethodList" && it.parameterTypes.size == 2 }
                    ?: svc.javaClass.methods.firstOrNull { it.name == "getInputMethodList" && it.parameterTypes.size == 1 }
                extractSafeList(
                    when (m?.parameterTypes?.size) {
                        2 -> m.invoke(svc, userId, 0)
                        1 -> m.invoke(svc, userId)
                        else -> null
                    },
                )
            } catch (_: Throwable) {
                emptyList<Any>()
            }
            for (imi in allImes) {
                if (imi == null) continue
                val count = try { imi.javaClass.getMethod("getSubtypeCount").invoke(imi) as? Int ?: 0 } catch (_: Throwable) { 0 }
                if (count <= 0) continue
                val sub = try { imi.javaClass.getMethod("getSubtypeAt", Int::class.javaPrimitiveType).invoke(imi, 0) } catch (_: Throwable) { null }
                    ?: continue
                val (desc, criteria) = try {
                    parseLayoutResult(getLayout.invoke(im, ident, userId, imi, sub))
                } catch (_: Throwable) {
                    continue
                }
                if (criteria == 2 && desc.isNotEmpty()) return desc to criteria
            }
        }
        val cached = layoutOverrides[descriptor]
        return if (!cached.isNullOrEmpty()) cached to 2 else "" to 0
    }

    private fun activeKeyboardLayout(ident: Any, descriptor: String, userId: Int, imeInfo: Any?, imeSub: Any?): Pair<String, Int> {
        val getLayout = im.javaClass.methods.firstOrNull { it.name == "getKeyboardLayoutForInputDevice" && it.parameterTypes.size == 4 }
            ?: return "" to 0
        if (imeInfo != null) {
            val direct = try {
                parseLayoutResult(getLayout.invoke(im, ident, userId, imeInfo, imeSub))
            } catch (_: Throwable) {
                null
            }
            if (direct != null && (direct.first.isNotEmpty() || imeSub != null)) return direct
        }
        return deviceOverrideLayout(ident, descriptor, userId, getLayout)
    }

    private fun kbdList(): String {
        val userId = currentUserId()
        val (imeInfo, imeSub) = currentIme(userId)
        val rawLayouts = allKeyboardLayouts()
        val labelsByDesc = HashMap<String, String>()
        val layoutsJson = JSONArray()
        for (l in rawLayouts) {
            if (l == null) continue
            val desc = (l.javaClass.getMethod("getDescriptor").invoke(l) as? String).orEmpty()
            if (desc.isEmpty()) continue
            val label = (l.javaClass.getMethod("getLabel").invoke(l) as? String).orEmpty()
            labelsByDesc[desc] = label
            val col = try { (l.javaClass.getMethod("getCollection").invoke(l) as? String).orEmpty() } catch (_: Throwable) { "" }
            val lt = try { (l.javaClass.getMethod("getLayoutType").invoke(l) as? String).orEmpty() } catch (_: Throwable) { "" }
            val locales = try {
                val ll = l.javaClass.getMethod("getLocales").invoke(l) as? android.os.LocaleList
                ll?.toLanguageTags().orEmpty()
            } catch (_: Throwable) {
                ""
            }
            val vid = try { l.javaClass.getMethod("getVendorId").invoke(l) as? Int ?: -1 } catch (_: Throwable) { -1 }
            val pid = try { l.javaClass.getMethod("getProductId").invoke(l) as? Int ?: -1 } catch (_: Throwable) { -1 }
            layoutsJson.put(
                JSONObject()
                    .put("descriptor", desc)
                    .put("label", label)
                    .put("layoutType", lt)
                    .put("collection", col)
                    .put("locales", locales)
                    .put("vendorId", vid)
                    .put("productId", pid),
            )
        }

        val kbdsJson = JSONArray()
        for (dev in externalKeyboards()) {
            val ident = dev.javaClass.getMethod("getIdentifier").invoke(dev)!!
            val (layoutDesc, criteria) = activeKeyboardLayout(ident, dev.descriptor, userId, imeInfo, imeSub)
            kbdsJson.put(
                JSONObject()
                    .put("id", dev.id)
                    .put("descriptor", dev.descriptor)
                    .put("vendorId", dev.vendorId)
                    .put("productId", dev.productId)
                    .put("name", dev.name)
                    .put("layout", layoutDesc)
                    .put("layoutLabel", labelsByDesc[layoutDesc].orEmpty())
                    .put("criteria", criteria),
            )
        }
        return JSONObject()
            .put("keyboards", kbdsJson)
            .put("layouts", layoutsJson)
            .toString()
    }

    private fun kbdSet(deviceKey: String, layoutDescriptor: String): String {
        if (layoutDescriptor.isBlank()) throw IllegalArgumentException("empty keyboard layout descriptor")
        val targetId = deviceKey.toIntOrNull()
        val dev = externalKeyboards().firstOrNull { it.descriptor == deviceKey || (targetId != null && it.id == targetId) }
            ?: throw IllegalArgumentException("no external keyboard $deviceKey")
        val valid = allKeyboardLayouts().any { l ->
            l != null && (l.javaClass.getMethod("getDescriptor").invoke(l) as? String) == layoutDescriptor
        }
        if (!valid) throw IllegalArgumentException("unknown keyboard layout $layoutDescriptor")
        val ident = dev.javaClass.getMethod("getIdentifier").invoke(dev)!!

        val setLayout = im.javaClass.methods.firstOrNull { it.name == "setKeyboardLayoutForInputDevice" && it.parameterTypes.size == 5 }
            ?: throw IllegalStateException("keyboard layout API unavailable")
        val override = im.javaClass.methods.firstOrNull { it.name == "setKeyboardLayoutOverrideForInputDevice" && it.parameterTypes.size == 2 }
        val userId = currentUserId()
        val (imeInfo, imeSub) = currentIme(userId)
        when {
            imeInfo != null && imeSub != null -> {
                // Set device-level override as well (best-effort) so other IMEs/subtypes without an explicit user
                // mapping (e.g. voice or 0-subtype IMEs) also use the physical keyboard's layout.
                if (override != null) {
                    try {
                        override.invoke(im, ident, layoutDescriptor)
                        layoutOverrides[dev.descriptor] = layoutDescriptor
                    } catch (_: Throwable) {
                    }
                }
                setLayout.invoke(im, ident, userId, imeInfo, imeSub, layoutDescriptor)
            }
            override != null -> {
                override.invoke(im, ident, layoutDescriptor)
                layoutOverrides[dev.descriptor] = layoutDescriptor
            }
            imeInfo != null -> setLayout.invoke(im, ident, userId, imeInfo, null, layoutDescriptor)
            else -> throw IllegalStateException("no active input method for layout binding")
        }
        return "ok"
    }

    private fun sh(cmd: String): String {
        val p = ProcessBuilder("sh", "-c", cmd).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        p.waitFor()
        return out.trimEnd()
    }
}
