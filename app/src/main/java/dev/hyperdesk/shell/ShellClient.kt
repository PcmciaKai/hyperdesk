package dev.hyperdesk.shell

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.graphics.Bitmap
import android.graphics.Rect
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.DeadObjectException
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import org.json.JSONArray
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

data class Task(
    val id: Int, val display: Int, val pkg: String, val visible: Boolean, val focused: Boolean,
    val bounds: Rect, val scale: Float, val mode: Int, val ffmode: Int, val cls: String = "",
)

/** App-side connection to [ShellServer] (via Shizuku [IShellService] or legacy [HelperProvider]). */
object ShellClient {
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var shizuku: IShellService? = null
    @Volatile private var remote: IBinder? = null
    private val self = Binder()

    val connected: Boolean
        get() = shizuku?.asBinder()?.isBinderAlive == true || remote?.isBinderAlive == true

    /** True when the active connection is managed by Shizuku UserService. */
    val viaShizuku: Boolean
        get() = shizuku?.asBinder()?.isBinderAlive == true

    /** Listeners told (on the main thread) when the helper appears. */
    val onConnected = CopyOnWriteArrayList<() -> Unit>()

    fun attachShizuku(service: IShellService) {
        shizuku = service
        try {
            service.asBinder().linkToDeath({
                if (shizuku === service) shizuku = null
            }, 0)
        } catch (_: Exception) {
        }
        main.post { onConnected.toList().forEach { it() } }
    }

    fun detachShizuku(service: IShellService? = null) {
        if (service == null || shizuku === service) shizuku = null
    }

    fun attach(binder: IBinder) {
        remote = binder
        val data = Parcel.obtain()
        try {
            data.writeStrongBinder(self)
            binder.transact(ShellServer.TRANSACT_REGISTER, data, null, 0)
        } catch (_: Exception) {
        } finally {
            data.recycle()
        }
        main.post { onConnected.toList().forEach { it() } }
    }

    private fun parseReply(line: String, r: String?): String? {
        if (r == null) return null
        return if (r.startsWith("ok\t")) r.substring(3) else {
            android.util.Log.w("HyperDesk", "helper: $line -> $r")
            null
        }
    }

    private fun requestSync(line: String): String? {
        val svc = shizuku
        if (svc != null) {
            return try {
                parseReply(line, svc.request(line))
            } catch (e: Exception) {
                if (e is DeadObjectException || !svc.asBinder().isBinderAlive) {
                    if (shizuku === svc) shizuku = null
                }
                null
            }
        }
        val b = remote ?: return null
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeString(line)
            if (!b.transact(ShellServer.TRANSACT_REQUEST, data, reply, 0)) return null
            parseReply(line, reply.readString())
        } catch (_: Exception) {
            if (!b.isBinderAlive && remote === b) remote = null
            null
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    /** Blocking request for background threads (never call from the main thread). */
    fun requestBlocking(vararg parts: Any): String? = requestSync(parts.joinToString("\t"))

    /** Sends a request; [cb] gets the payload on the main thread, or null on failure. */
    fun request(vararg parts: Any, cb: ((String?) -> Unit)? = null) {
        val line = parts.joinToString("\t")
        io.execute {
            val r = requestSync(line)
            if (cb != null) main.post { cb(r) }
        }
    }

    /** Captures what a window currently shows, for drawing a drag preview. Null if unavailable. */
    fun snapshot(taskId: Int, cb: (Bitmap?) -> Unit) {
        io.execute {
            var bmp: Bitmap? = null
            val svc = shizuku
            if (svc != null) {
                try {
                    val hb = svc.snapshot(taskId)
                    if (hb != null) bmp = hb.use { Bitmap.wrapHardwareBuffer(it, null) }
                } catch (e: Exception) {
                    if (e is DeadObjectException || !svc.asBinder().isBinderAlive) {
                        if (shizuku === svc) shizuku = null
                    }
                }
            } else {
                val b = remote
                if (b != null) {
                    val data = Parcel.obtain()
                    val reply = Parcel.obtain()
                    try {
                        data.writeInt(taskId)
                        if (b.transact(ShellServer.TRANSACT_SNAPSHOT, data, reply, 0) && reply.readInt() == 1) {
                            val hb = android.hardware.HardwareBuffer.CREATOR.createFromParcel(reply)
                            bmp = hb.use { Bitmap.wrapHardwareBuffer(it, null) }
                        }
                    } catch (_: Exception) {
                    } finally {
                        data.recycle()
                        reply.recycle()
                    }
                }
            }
            main.post { cb(bmp) }
        }
    }

    /** Ask the helper for a desktop display drawing into [surface]. [cb] gets its id on the main thread, or -1. */
    fun createDisplay(surface: android.view.Surface, width: Int, height: Int, dpi: Int, cb: (Int) -> Unit) {
        io.execute {
            var id = -1
            val svc = shizuku
            if (svc != null) {
                try {
                    id = svc.createDisplay(surface, width, height, dpi)
                } catch (e: Exception) {
                    if (e is DeadObjectException || !svc.asBinder().isBinderAlive) {
                        if (shizuku === svc) shizuku = null
                    }
                }
            } else {
                val b = remote
                if (b != null) {
                    val data = Parcel.obtain()
                    val reply = Parcel.obtain()
                    try {
                        surface.writeToParcel(data, 0)
                        data.writeInt(width); data.writeInt(height); data.writeInt(dpi)
                        if (b.transact(ShellServer.TRANSACT_DISPLAY, data, reply, 0)) id = reply.readInt()
                    } catch (_: Exception) {
                    } finally {
                        data.recycle()
                        reply.recycle()
                    }
                }
            }
            main.post { cb(id) }
        }
    }

    /** One-way pointer event for the virtual mouse; cheap enough to send for every touch move. */
    fun pointer(kind: Int, a: Int, b: Int) {
        val svc = shizuku
        if (svc != null) {
            try {
                svc.pointer(kind, a, b)
            } catch (e: Exception) {
                if (e is DeadObjectException || !svc.asBinder().isBinderAlive) {
                    if (shizuku === svc) shizuku = null
                }
            }
            return
        }
        val r = remote ?: return
        val data = Parcel.obtain()
        try {
            data.writeInt(kind); data.writeInt(a); data.writeInt(b)
            r.transact(ShellServer.TRANSACT_POINTER, data, null, IBinder.FLAG_ONEWAY)
        } catch (e: Exception) {
            if (!r.isBinderAlive && remote === r) remote = null
        } finally {
            data.recycle()
        }
    }

    /** Starts streaming raw evdev touch frames from the built-in touchscreen. [cb] gets true if active. */
    fun startTouch(callback: ITouchCallback, cb: (Boolean) -> Unit) {
        io.execute {
            var ok = false
            val svc = shizuku
            if (svc != null) {
                try {
                    ok = svc.startTouch(callback)
                } catch (e: Exception) {
                    if (e is DeadObjectException || !svc.asBinder().isBinderAlive) {
                        if (shizuku === svc) shizuku = null
                    }
                }
            } else {
                val b = remote
                if (b != null) {
                    val data = Parcel.obtain()
                    val reply = Parcel.obtain()
                    try {
                        data.writeStrongBinder(callback.asBinder())
                        if (b.transact(ShellServer.TRANSACT_TOUCH_START, data, reply, 0)) ok = reply.readInt() == 1
                    } catch (_: Exception) {
                    } finally {
                        data.recycle()
                        reply.recycle()
                    }
                }
            }
            main.post { cb(ok) }
        }
    }

    /** Stops the raw evdev touch reader in the helper. */
    fun stopTouch() {
        io.execute {
            val svc = shizuku
            if (svc != null) {
                try {
                    svc.stopTouch()
                } catch (e: Exception) {
                    if (e is DeadObjectException || !svc.asBinder().isBinderAlive) {
                        if (shizuku === svc) shizuku = null
                    }
                }
                return@execute
            }
            val b = remote ?: return@execute
            val data = Parcel.obtain()
            try {
                b.transact(ShellServer.TRANSACT_TOUCH_STOP, data, null, IBinder.FLAG_ONEWAY)
            } catch (_: Exception) {
            } finally {
                data.recycle()
            }
        }
    }

    private val pending = HashMap<String, String>()

    /** Like [request], but while one is queued under [key] a newer one replaces it. For per-frame updates. */
    fun latest(key: String, vararg parts: Any) {
        val line = parts.joinToString("\t")
        synchronized(pending) { if (pending.put(key, line) != null) return }
        io.execute {
            val l = synchronized(pending) { pending.remove(key) } ?: return@execute
            requestSync(l)
        }
    }

    fun tasks(display: Int, cb: (List<Task>?) -> Unit) = request("tasks", display) { r ->
        cb(r?.let(::parseTasks))
    }

    private fun parseTasks(json: String): List<Task> {
        val arr = JSONArray(json)
        return (0 until arr.length()).map {
            val o = arr.getJSONObject(it)
            val b = o.optJSONArray("bounds")
            Task(
                o.getInt("id"), o.optInt("display"), o.optString("pkg"), o.optBoolean("visible"), o.optBoolean("focused"),
                if (b != null) Rect(b.getInt(0), b.getInt(1), b.getInt(2), b.getInt(3)) else Rect(),
                o.optDouble("scale", 1.0).toFloat(), o.optInt("mode"), o.optInt("ffmode", -1), o.optString("cls"),
            )
        }
    }
}

/** Receives the helper's binder when started over adb via scripts/start-helper.sh. Only shell (or root) may call it. */
class HelperProvider : ContentProvider() {
    override fun onCreate() = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val uid = Binder.getCallingUid()
        if (uid != 2000 && uid != 0) throw SecurityException("not shell")
        if (method == "binder") {
            extras?.getBinder("binder")?.let(ShellClient::attach)
            val ctx = context
            if (ctx != null) Handler(Looper.getMainLooper()).postDelayed({ dev.hyperdesk.Sys.ensureServiceBound(ctx) }, 3000)
        }
        // Test hook for the shell user only (checked above): drive features that need a real keyboard or mouse.
        if (method == "debug" && arg != null) {
            Handler(Looper.getMainLooper()).post { dev.hyperdesk.DeskService.instance?.desk?.debug(arg) }
        }
        return Bundle()
    }

    override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, s: String?, a: Array<out String>?) = 0
    override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<out String>?) = 0
}
