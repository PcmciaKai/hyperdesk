package dev.hyperdesk

import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.DataSpace
import android.hardware.HardwareBuffer
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.view.Display
import android.view.Gravity
import android.view.Surface
import android.view.SurfaceControl
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import dev.hyperdesk.shell.ShellClient

/**
 * Android 17 (HyperOS 4) keeps a connected monitor in mirroring mode, and a mirroring display may not show app
 * windows. HyperDesk works around that without root: the helper creates a desktop display of its own (a virtual
 * display, which is allowed to host apps), and this full-screen window shows that display's picture on the monitor.
 * The desk, the mouse and the keyboard all live on the desktop display.
 *
 * The window also keeps the monitor from mirroring the phone: Android does not mirror onto a display that has
 * content of its own.
 *
 * Frames from the virtual display are handed off zero-copy via [ImageReader] + [SurfaceControl.Transaction.setBuffer]
 * so we can tag them with [DataSpace.DATASPACE_DISPLAY_P3] on wide-color external monitors. Otherwise, SurfaceFlinger
 * composites sRGB buffers into a P3 client target when idle (narrowing saturation) while HWC scans out the raw buffer
 * directly during mouse movement (restoring full saturation), causing visible color shifts whenever the cursor moves.
 */
class Bridge(private val svc: DeskService, val monitor: Display, private val changed: () -> Unit) {
    private val ctx = svc.createDisplayContext(monitor)
        .createWindowContext(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, null)
    private val wm = ctx.getSystemService(WindowManager::class.java)

    private val surfaceLock = Any()
    private val targetDataSpace =
        if (monitor.isWideColorGamut) DataSpace.DATASPACE_DISPLAY_P3 else DataSpace.DATASPACE_SRGB

    private var root: FrameLayout? = null
    private var message: TextView? = null
    private var surface: Surface? = null
    private var imageReader: ImageReader? = null
    private var bufferSc: SurfaceControl? = null
    private var frameThread: HandlerThread? = null
    private var requesting = false

    /** The desktop display, once the helper has created it; -1 until then. */
    var displayId = -1
        private set

    /** True when the virtual display was created with VIRTUAL_DISPLAY_FLAG_SECURE (root Shizuku). */
    var isSecure = false
        private set

    private val width get() = wm.maximumWindowMetrics.bounds.width().coerceAtLeast(1)
    private val height get() = wm.maximumWindowMetrics.bounds.height().coerceAtLeast(1)
    private val dpi get() = ctx.resources.displayMetrics.densityDpi

    /** Highest refresh-rate mode that keeps the monitor's current physical resolution. */
    private fun bestMode(): Display.Mode? {
        val cur = monitor.mode
        return monitor.supportedModes
            .filter { it.physicalWidth == cur.physicalWidth && it.physicalHeight == cur.physicalHeight }
            .maxByOrNull { it.refreshRate }
    }

    fun start() = addWindow()

    private fun addWindow() {
        val r = FrameLayout(ctx)
        r.setBackgroundColor(Color.BLACK)
        val msg = TextView(ctx).apply {
            setTextColor(0xFF9AA0A6.toInt())
            textSize = 22f
            gravity = Gravity.CENTER
        }
        r.addView(msg, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        message = msg
        showStatus()

        r.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                attachSurfacePipeline(r)
            }

            override fun onViewDetachedFromWindow(v: View) {
                teardownSurfacePipeline()
                releaseDisplay()
            }
        })

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.OPAQUE,
        )
        lp.setFitInsetsTypes(0)
        lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        lp.preferMinimalPostProcessing = true
        bestMode()?.let {
            lp.preferredDisplayModeId = it.modeId
            lp.preferredRefreshRate = it.refreshRate
        }
        lp.title = "HyperDesk bridge"
        lp.windowAnimations = 0
        try {
            wm.addView(r, lp)
            root = r
        } catch (e: Exception) {
            android.util.Log.e("HyperDesk", "bridge window failed", e)
        }
    }

    private fun attachSurfacePipeline(r: FrameLayout) {
        if (root !== r || imageReader != null) return
        val attached = r.rootSurfaceControl
        if (attached == null) {
            r.post { attachSurfacePipeline(r) }
            return
        }
        val w = width
        val h = height
        val sc = SurfaceControl.Builder()
            .setName("HyperDesk desktop")
            .setOpaque(true)
            .setHidden(true)
            .build()
        val reparent = attached.buildReparentTransaction(sc)
        if (reparent == null) {
            sc.release()
            r.post { attachSurfacePipeline(r) }
            return
        }
        reparent.setLayer(sc, 1)
            .setPosition(sc, 0f, 0f)
            .setCrop(sc, Rect(0, 0, w, h))
            .setDataSpace(sc, targetDataSpace)
            .apply()
        reparent.close()

        val ht = HandlerThread("HyperDesk-Bridge", Process.THREAD_PRIORITY_DISPLAY).apply { start() }
        val handler = Handler(ht.looper)
        val reader = ImageReader.Builder(w, h)
            .setMaxImages(4)
            .setDefaultHardwareBufferFormat(HardwareBuffer.RGBA_8888)
            .setUsage(HardwareBuffer.USAGE_GPU_COLOR_OUTPUT or HardwareBuffer.USAGE_COMPOSER_OVERLAY)
            .setDefaultDataSpace(targetDataSpace)
            .build()

        synchronized(surfaceLock) {
            bufferSc = sc
            frameThread = ht
            imageReader = reader
            surface = reader.surface
        }
        reader.setOnImageAvailableListener(::onFrame, handler)
        request()
    }

    private fun onFrame(reader: ImageReader) {
        synchronized(surfaceLock) {
            if (reader !== imageReader) return
            val sc = bufferSc ?: return
            if (!sc.isValid) return
            val image = try {
                reader.acquireLatestImage()
            } catch (_: Throwable) {
                null
            } ?: return

            val hwBuf = image.hardwareBuffer
            if (hwBuf == null) {
                image.close()
                return
            }
            val acquireFence = try {
                image.fence
            } catch (_: Throwable) {
                null
            }
            var submitted = false
            val t = SurfaceControl.Transaction()
            try {
                t.setBuffer(sc, hwBuf, acquireFence) { releaseFence ->
                    try {
                        if (releaseFence.isValid) image.fence = releaseFence
                    } catch (_: Throwable) {
                    } finally {
                        try { releaseFence.close() } catch (_: Throwable) {}
                    }
                    try { image.close() } catch (_: Throwable) {}
                }
                t.setDataSpace(sc, targetDataSpace)
                t.setOpaque(sc, true)
                t.setVisibility(sc, true)
                t.apply()
                submitted = true
            } catch (_: Throwable) {
            } finally {
                t.close()
                try { acquireFence?.close() } catch (_: Throwable) {}
                try { hwBuf.close() } catch (_: Throwable) {}
                if (!submitted) {
                    try { image.close() } catch (_: Throwable) {}
                }
            }
        }
    }

    private fun teardownSurfacePipeline() {
        val sc: SurfaceControl?
        val reader: ImageReader?
        val ht: HandlerThread?
        synchronized(surfaceLock) {
            sc = bufferSc
            reader = imageReader
            ht = frameThread
            bufferSc = null
            imageReader = null
            frameThread = null
            surface = null
        }
        if (sc != null) {
            if (sc.isValid) {
                try {
                    val t = SurfaceControl.Transaction()
                    t.setBuffer(sc, null)
                    t.reparent(sc, null)
                    t.apply()
                    t.close()
                } catch (_: Throwable) {
                }
            }
            sc.release()
        }
        try { reader?.setOnImageAvailableListener(null, null) } catch (_: Throwable) {}
        try { reader?.close() } catch (_: Throwable) {}
        ht?.quitSafely()
    }

    fun stop() {
        releaseDisplay()
        teardownSurfacePipeline()
        removeWindow()
    }

    private fun removeWindow() {
        root?.let { try { wm.removeViewImmediate(it) } catch (_: Exception) {} }
        root = null
    }

    /** The helper has (re)connected: create the desktop display if we have somewhere to draw it. */
    fun onHelperConnected() {
        showStatus()
        request()
    }

    /**
     * The desktop display disappeared (the helper stopped). It is created again when the helper is back, on a fresh
     * surface: a new virtual display on the surface the old one used is not drawn on HyperOS.
     */
    fun displayLost() {
        displayId = -1
        isSecure = false
        teardownSurfacePipeline()
        removeWindow()
        addWindow()
    }

    private fun request() {
        val s = surface ?: return
        if (requesting || displayId > 0 || !ShellClient.connected) return
        requesting = true
        ShellClient.createDisplay(s, width, height, dpi) { id ->
            requesting = false
            displayId = id
            isSecure = false
            if (id > 0) ShellClient.request("display_secure") { r -> isSecure = r == "1" }
            showStatus(if (id <= 0) "HyperDesk could not create its desktop display." else null)
            changed()
        }
    }

    private fun releaseDisplay() {
        if (displayId > 0) ShellClient.request("display_release")
        displayId = -1
        isSecure = false
        changed()
    }

    private fun showStatus(error: String? = null) {
        message?.text = when {
            error != null -> error
            displayId > 0 -> ""
            !ShellClient.connected -> "HyperDesk is waiting for its window helper.\nOpen HyperDesk on the phone to start it."
            else -> "Starting the desktop…"
        }
    }
}
