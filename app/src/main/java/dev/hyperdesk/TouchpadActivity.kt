package dev.hyperdesk

import android.app.Activity
import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import dev.hyperdesk.shell.ITouchCallback
import dev.hyperdesk.shell.ShellClient
import dev.hyperdesk.shell.ShellServer.Pointer
import java.lang.ref.WeakReference
import kotlin.math.hypot

/**
 * Turns the phone's screen into a touchpad and keyboard for the monitor.
 *
 * Gestures:
 * - One finger: move pointer; tap to left-click; double-tap to double-click.
 * - Double-tap & hold (with brief drag-lock to reposition finger), three-finger drag, or holding the
 *   Left button while moving on the pad: drag without triggering an accidental double-click.
 * - Two fingers: natural scroll; two-finger tap to right-click.
 *
 * On Android 16/17, AccessibilityInputFilter's multi-device policy cancels an active touchscreen
 * gesture (ACTION_CANCEL) the instant our virtual uinput mouse emits HOVER_MOVE. When the shell
 * helper can read the built-in touchscreen evdev node, we stream raw kernel multi-touch frames
 * while this activity is focused so continuous drags are never interrupted.
 */
class TouchpadActivity : Activity() {
    companion object {
        private const val BTN_LEFT = 272
        private const val BTN_RIGHT = 273
        private const val DOUBLE_TAP_WINDOW_MS = 180L
        private const val HOLD_TO_DRAG_MS = 170L
        private const val DRAG_LOCK_MS = 260L
        private const val TAP_MAX_MS = 250L

        @Volatile private var instance: WeakReference<TouchpadActivity>? = null

        /** Bring the touchpad to the front on the phone with its keyboard up. */
        fun showKeyboard(ctx: Context) {
            val a = instance?.get()
            if (a != null && a.resumed) a.setKeyboard(true) else open(ctx, keyboard = true)
        }

        fun hideKeyboard() { instance?.get()?.setKeyboard(false) }

        fun onDeskChanged() {
            instance?.get()?.let { a -> a.runOnUiThread { if (a.resumed) a.syncPointer() } }
        }

        fun open(ctx: Context, keyboard: Boolean = false) {
            val i = Intent(ctx, TouchpadActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra("keyboard", keyboard)
            val o = ActivityOptions.makeBasic()
            o.launchDisplayId = 0
            try { ctx.startActivity(i, o.toBundle()) } catch (_: Exception) {}
        }
    }

    private enum class RawOwner { PAD, LEFT_BTN, RIGHT_BTN, IGNORED }

    private val ui = Handler(Looper.getMainLooper())
    private lateinit var typer: EditText
    private var padView: PadView? = null
    private var leftButton: HoldButton? = null
    private var rightButton: HoldButton? = null
    private val holdButtons = ArrayList<HoldButton>()
    private var status: TextView? = null
    private var dragBadge: TextView? = null
    private var dim = true
    private var resumed = false
    private var windowFocused = false
    private var wantKeyboard = false
    private var boundDisplayId = -1

    // Raw kernel evdev touch stream state (bypasses AccessibilityInputFilter ACTION_CANCEL).
    @Volatile private var rawTouchActive = false
    private var rawTouchRequested = false
    private val rawOwners = HashMap<Int, RawOwner>()
    private val rawLoc = IntArray(2)
    private val padScreenRect = Rect()
    private val leftScreenRect = Rect()
    private val rightScreenRect = Rect()
    private val rawPadIds = IntArray(10)
    private val rawPadXs = FloatArray(10)
    private val rawPadYs = FloatArray(10)

    private val rawTouchCallback = object : ITouchCallback.Stub() {
        override fun onTouchFrame(uptimeMs: Long, ids: IntArray?, xs: FloatArray?, ys: FloatArray?) {
            if (!rawTouchActive || ids == null || xs == null || ys == null) return
            ui.post { handleRawTouchFrame(uptimeMs, ids, xs, ys) }
        }
    }

    // Coordinated ownership of BTN_LEFT so pad gestures and the physical-style Left button never conflict.
    private var padLeftHeld = false
    private var btnLeftHeld = false
    private var sentLeftDown = false

    private val onHelperConnected: () -> Unit = {
        ui.post { if (resumed) syncPointer(force = true) }
    }

    private fun updateLeftButton() {
        val want = padLeftHeld || btnLeftHeld
        if (want != sentLeftDown) {
            sentLeftDown = want
            ShellClient.pointer(Pointer.BUTTON, BTN_LEFT, if (want) 1 else 0)
            padView?.invalidate()
            dragBadge?.visibility = if (want) View.VISIBLE else View.GONE
        }
    }

    private fun startRawTouch() {
        if (rawTouchActive || rawTouchRequested) return
        if (!resumed || !windowFocused || boundDisplayId <= 0 || !ShellClient.connected) return
        rawTouchRequested = true
        ShellClient.startTouch(rawTouchCallback) { ok ->
            rawTouchRequested = false
            if (ok && resumed && windowFocused && boundDisplayId > 0) {
                rawOwners.clear()
                padView?.resetRawTracking()
                rawTouchActive = true
            } else if (ok) {
                ShellClient.stopTouch()
            }
        }
    }

    private fun stopRawTouch() {
        val wasRunning = rawTouchActive || rawTouchRequested
        rawTouchActive = false
        rawTouchRequested = false
        rawOwners.clear()
        padView?.resetRawTracking()
        if (wasRunning && ShellClient.connected) ShellClient.stopTouch()
    }

    private fun viewScreenRect(v: View?, out: Rect): Boolean {
        if (v == null || !v.isAttachedToWindow || v.width <= 0 || v.height <= 0) return false
        v.getLocationOnScreen(rawLoc)
        out.set(rawLoc[0], rawLoc[1], rawLoc[0] + v.width, rawLoc[1] + v.height)
        return true
    }

    private fun handleRawTouchFrame(uptimeMs: Long, ids: IntArray, xs: FloatArray, ys: FloatArray) {
        if (!rawTouchActive || !resumed || !windowFocused) return
        val n = minOf(ids.size, xs.size, ys.size)
        val screenBounds = windowManager.maximumWindowMetrics.bounds
        val sw = screenBounds.width().toFloat()
        val sh = screenBounds.height().toFloat()
        if (sw <= 0f || sh <= 0f) return

        val pad = padView ?: return
        val hasPadRect = viewScreenRect(pad, padScreenRect)
        val hasLeftRect = viewScreenRect(leftButton, leftScreenRect)
        val hasRightRect = viewScreenRect(rightButton, rightScreenRect)
        if (!hasPadRect) return

        // Keep physical screen-edge strips free for Android's edge-back and home-bar gestures.
        val edgeGuard = dp(10)
        val hitLeft = maxOf(padScreenRect.left, edgeGuard)
        val hitTop = maxOf(padScreenRect.top, edgeGuard)
        val hitRight = minOf(padScreenRect.right, screenBounds.width() - edgeGuard)
        val hitBottom = minOf(padScreenRect.bottom, screenBounds.height() - edgeGuard)

        val rot = display?.rotation ?: Surface.ROTATION_0
        var padCount = 0
        var leftDown = false
        var rightDown = false

        // Remove lifted pointers from ownership table.
        if (rawOwners.isNotEmpty()) {
            val it = rawOwners.keys.iterator()
            while (it.hasNext()) {
                val existing = it.next()
                var stillPresent = false
                for (i in 0 until n) {
                    if (ids[i] == existing) {
                        stillPresent = true
                        break
                    }
                }
                if (!stillPresent) it.remove()
            }
        }

        for (i in 0 until n) {
            val id = ids[i]
            val nx = xs[i]
            val ny = ys[i]
            val sx: Float
            val sy: Float
            when (rot) {
                Surface.ROTATION_90 -> { sx = ny * sw; sy = (1f - nx) * sh }
                Surface.ROTATION_180 -> { sx = (1f - nx) * sw; sy = (1f - ny) * sh }
                Surface.ROTATION_270 -> { sx = (1f - ny) * sw; sy = nx * sh }
                else -> { sx = nx * sw; sy = ny * sh }
            }
            val owner = rawOwners.getOrPut(id) {
                val ix = sx.toInt()
                val iy = sy.toInt()
                when {
                    ix in hitLeft until hitRight && iy in hitTop until hitBottom -> RawOwner.PAD
                    hasLeftRect && leftScreenRect.contains(ix, iy) -> RawOwner.LEFT_BTN
                    hasRightRect && rightScreenRect.contains(ix, iy) -> RawOwner.RIGHT_BTN
                    else -> RawOwner.IGNORED
                }
            }
            when (owner) {
                RawOwner.PAD -> if (padCount < rawPadIds.size) {
                    rawPadIds[padCount] = id
                    rawPadXs[padCount] = sx - padScreenRect.left
                    rawPadYs[padCount] = sy - padScreenRect.top
                    padCount++
                }
                RawOwner.LEFT_BTN -> leftDown = true
                RawOwner.RIGHT_BTN -> rightDown = true
                RawOwner.IGNORED -> {}
            }
        }

        leftButton?.setHeld(leftDown)
        rightButton?.setHeld(rightDown)
        pad.onRawPointers(uptimeMs, rawPadIds, rawPadXs, rawPadYs, padCount)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra("keyboard", false)) { wantKeyboard = true; if (resumed) setKeyboard(true) }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        windowFocused = hasFocus
        if (hasFocus) {
            if (resumed && boundDisplayId > 0) startRawTouch()
        } else {
            stopRawTouch()
            padView?.release()
            holdButtons.forEach { it.release() }
            padLeftHeld = false
            btnLeftHeld = false
            updateLeftButton()
        }
    }

    override fun onPause() {
        resumed = false
        windowFocused = false
        stopRawTouch()
        ShellClient.onConnected.remove(onHelperConnected)
        padView?.release()
        holdButtons.forEach { it.release() }
        padLeftHeld = false
        btnLeftHeld = false
        updateLeftButton()
        super.onPause()
    }

    override fun onDestroy() {
        stopRawTouch()
        ui.removeCallbacksAndMessages(null)
        ShellClient.onConnected.remove(onHelperConnected)
        if (instance?.get() === this) instance = null
        super.onDestroy()
    }

    fun setKeyboard(show: Boolean) {
        val imm = getSystemService(InputMethodManager::class.java)
        if (show) {
            typer.requestFocus()
            // The window may have only just gained focus; the keyboard request is ignored before that.
            typer.postDelayed({ imm.showSoftInput(typer, 0) }, 120)
        } else {
            imm.hideSoftInputFromWindow(typer.windowToken, 0)
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density + 0.5f).toInt()
    private fun desk() = DeskService.instance?.desk

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.init(this)
        instance = WeakReference(this)
        wantKeyboard = intent.getBooleanExtra("keyboard", false)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(0xFF000000.toInt())
        root.setPadding(dp(12), dp(12), dp(12), dp(12))

        val pad = PadView(this)
        padView = pad
        root.addView(pad, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        val buttons = LinearLayout(this)
        buttons.orientation = LinearLayout.HORIZONTAL
        fun button(text: String, weight: Float, onTouch: ((Boolean) -> Unit)? = null, onClick: (() -> Unit)? = null): TextView {
            val b = if (onTouch != null) HoldButton(this, onTouch).also(holdButtons::add) else TextView(this)
            b.text = text
            b.gravity = Gravity.CENTER
            b.setTextColor(0xFFB8BDC6.toInt())
            b.textSize = 14f
            b.background = GradientDrawable().apply { setColor(0xFF15171B.toInt()); cornerRadius = dp(14).toFloat(); setStroke(dp(1), 0x24FFFFFF) }
            if (onClick != null) b.setOnClickListener { onClick() }
            val lp = LinearLayout.LayoutParams(0, dp(58), weight)
            lp.setMargins(dp(4), dp(10), dp(4), 0)
            buttons.addView(b, lp)
            return b
        }
        // Hold Left while sliding on the pad for classic laptop-style dragging.
        leftButton = button("Left", 2f, onTouch = { down ->
            btnLeftHeld = down
            updateLeftButton()
        }) as HoldButton
        rightButton = button("Right", 2f, onTouch = { down ->
            ShellClient.pointer(Pointer.BUTTON, BTN_RIGHT, if (down) 1 else 0)
        }) as HoldButton
        button("Keyboard", 1.6f, onClick = ::toggleKeyboard)
        button("Dim", 1f, onClick = { dim = !dim; applyDim() })
        root.addView(buttons)

        // Off-screen text field that only exists to bring up the phone's keyboard and catch what is typed.
        typer = EditText(this)
        typer.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        typer.imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
        typer.setText(" ")
        typer.setSelection(1)
        typer.addTextChangedListener(object : TextWatcher {
            private var busy = false
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable) {
                if (busy) return
                // The field always holds one space: shorter means backspace, longer means new characters.
                val d = desk()
                if (s.isEmpty()) d?.sendKey(KeyEvent.KEYCODE_DEL)
                else if (s.length > 1) {
                    for (part in s.substring(1).split('\n').withIndex()) {
                        if (part.index > 0) d?.sendKey(KeyEvent.KEYCODE_ENTER)
                        if (part.value.isNotEmpty()) d?.typeText(part.value)
                    }
                }
                busy = true
                s.replace(0, s.length, " ")
                typer.setSelection(1)
                busy = false
            }
        })
        typer.setOnEditorActionListener { _, _, _ -> desk()?.sendKey(KeyEvent.KEYCODE_ENTER); true }
        root.addView(typer, LinearLayout.LayoutParams(1, 1))

        val frame = FrameLayout(this)
        frame.addView(root)
        status = TextView(this).apply {
            setTextColor(0xFF6B7280.toInt())
            textSize = 13f
            gravity = Gravity.CENTER
            isClickable = false
        }
        frame.addView(
            status,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER)
                .apply { leftMargin = dp(40); rightMargin = dp(40); bottomMargin = dp(60) },
        )
        dragBadge = TextView(this).apply {
            setText(R.string.touchpad_dragging)
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 12f
            setPadding(dp(12), dp(5), dp(12), dp(5))
            background = GradientDrawable().apply {
                setColor(Prefs.accent)
                cornerRadius = dp(999).toFloat()
            }
            visibility = View.GONE
            isClickable = false
        }
        frame.addView(
            dragBadge,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL)
                .apply { topMargin = dp(24) },
        )
        setContentView(frame)
        // Keep clear of the status bar, the navigation buttons and the keyboard when it is up.
        frame.setOnApplyWindowInsetsListener { v, insets ->
            val bars = insets.getInsets(android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout())
            val ime = insets.getInsets(android.view.WindowInsets.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, ime.bottom))
            insets
        }
        applyDim()
    }

    private fun applyDim() {
        val lp = window.attributes
        lp.screenBrightness = if (dim) 0.03f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        window.attributes = lp
    }

    private fun toggleKeyboard() =
        setKeyboard(window.decorView.rootWindowInsets?.isVisible(android.view.WindowInsets.Type.ime()) != true)

    private fun syncPointer(force: Boolean = false, retried: Boolean = false) {
        val d = desk()
        when {
            d == null -> {
                boundDisplayId = -1
                stopRawTouch()
                status?.setText(R.string.touchpad_connect_monitor)
            }
            !ShellClient.connected -> {
                boundDisplayId = -1
                stopRawTouch()
                status?.setText(R.string.touchpad_helper_not_running)
                if (Prefs.enabled && ShizukuHelper.hasPermission()) ShizukuHelper.start(this, quiet = true)
            }
            else -> {
                status?.setText(R.string.touchpad_instructions)
                if (!force && boundDisplayId == d.id) {
                    if (windowFocused) startRawTouch()
                    return
                }
                val targetId = d.id
                ShellClient.request("pointer_start", targetId) { r ->
                    if (!resumed) return@request
                    if (r == "1") {
                        boundDisplayId = targetId
                        status?.setText(R.string.touchpad_instructions)
                        if (windowFocused) startRawTouch()
                    } else if (!retried) {
                        ui.postDelayed({ if (resumed) syncPointer(force = true, retried = true) }, 350)
                    } else {
                        boundDisplayId = -1
                        stopRawTouch()
                        status?.setText(R.string.touchpad_mouse_error)
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        windowFocused = hasWindowFocus()
        padView?.refreshAccent()
        (dragBadge?.background as? GradientDrawable)?.setColor(Prefs.accent)
        ShellClient.onConnected.add(onHelperConnected)
        if (wantKeyboard) { wantKeyboard = false; setKeyboard(true) }
        syncPointer(force = true)
    }

    private inner class HoldButton(ctx: Context, private val onHold: (Boolean) -> Unit) : TextView(ctx) {
        private var held = false

        fun setHeld(down: Boolean) {
            if (held == down) return
            held = down
            alpha = if (down) 0.55f else 1f
            onHold(down)
        }

        fun release() = setHeld(false)

        override fun onTouchEvent(e: MotionEvent): Boolean {
            // Hardware touchscreen presses are driven by the raw evdev stream when active so
            // AccessibilityInputFilter never cancels a held Left button while moving the cursor.
            if (rawTouchActive && e.deviceId > 0) return true
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> setHeld(true)
                MotionEvent.ACTION_UP -> { setHeld(false); performClick() }
                MotionEvent.ACTION_CANCEL -> release()
            }
            return true
        }

        override fun performClick(): Boolean = super.performClick()
    }

    /**
     * Touch surface with unified tap/move thresholds, delayed-tap double-tap-and-drag (so title bars
     * don't double-click maximize when starting a drag), brief drag-lock for finger repositioning,
     * three-finger drag, and natural two-finger scrolling.
     */
    private inner class PadView(ctx: Context) : View(ctx) {
        private val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x24FFFFFF; style = Paint.Style.STROKE; strokeWidth = dp(1).toFloat() }
        private val outlineDrag = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Prefs.accent; style = Paint.Style.STROKE; strokeWidth = dp(2).toFloat() }
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF0B0C0E.toInt() }
        private val twoFingerSlop = ViewConfiguration.get(ctx).scaledTouchSlop.toFloat()
        private val moveThreshold = dp(5).toFloat()
        private val scrollStep = dp(14).toFloat()

        private var downX = 0f
        private var downY = 0f
        private var lastX = 0f
        private var lastY = 0f
        private var downTime = 0L
        private var lastMoveTime = 0L
        private var smoothSpeed = 0f
        private var moved = false
        private var tapped = true
        private var maxFingers = 0
        private var scrollActive = false
        private var suppressMoveUntilUp = false

        // Tap-to-click / double-tap-to-drag / drag-lock / three-finger-drag state.
        private var pendingSingleClick = false
        private var secondTapPending = false
        private var dragging = false
        private var dragLockPending = false
        private var resumedFromDragLock = false
        private var threeFingerDrag = false

        private var scrollX = 0f
        private var scrollY = 0f
        private var remX = 0f
        private var remY = 0f

        // Previous raw evdev pointer set (to synthesize down/pointerDown/move/pointerUp/up cleanly).
        private val prevRawIds = IntArray(10)
        private var prevRawCount = 0

        private val bounds = RectF()

        private val commitSingleClick = Runnable {
            if (!pendingSingleClick) return@Runnable
            pendingSingleClick = false
            if (!btnLeftHeld) {
                ShellClient.pointer(Pointer.BUTTON, BTN_LEFT, 1)
                ShellClient.pointer(Pointer.BUTTON, BTN_LEFT, 0)
            }
        }

        private val commitHoldToDrag = Runnable {
            if (!secondTapPending) return@Runnable
            secondTapPending = false
            beginPadDrag()
        }

        private val releaseDragLock = Runnable {
            if (!dragLockPending) return@Runnable
            dragLockPending = false
            endPadDrag()
        }

        private val commitSecondClick = Runnable {
            if (!btnLeftHeld) {
                ShellClient.pointer(Pointer.BUTTON, BTN_LEFT, 1)
                ShellClient.pointer(Pointer.BUTTON, BTN_LEFT, 0)
            }
        }

        fun refreshAccent() {
            outlineDrag.color = Prefs.accent
            invalidate()
        }

        fun resetRawTracking() {
            prevRawCount = 0
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            if (w > 0 && h > 0) {
                // Protect the vertical center band of both edges (within Android's 200dp per-edge cap)
                // so horizontal drags across the pad do not trigger the system back gesture.
                val band = minOf(h, dp(190))
                val top = (h - band) / 2
                val edge = dp(32)
                systemGestureExclusionRects = listOf(
                    Rect(0, top, edge, top + band),
                    Rect(w - edge, top, w, top + band),
                )
            }
        }

        private fun beginPadDrag() {
            ui.removeCallbacks(commitSingleClick)
            ui.removeCallbacks(commitHoldToDrag)
            ui.removeCallbacks(releaseDragLock)
            pendingSingleClick = false
            secondTapPending = false
            dragLockPending = false
            if (!dragging) {
                dragging = true
                padLeftHeld = true
                updateLeftButton()
            }
        }

        private fun endPadDrag() {
            ui.removeCallbacks(releaseDragLock)
            dragLockPending = false
            resumedFromDragLock = false
            threeFingerDrag = false
            if (dragging) {
                dragging = false
                padLeftHeld = false
                updateLeftButton()
            }
        }

        fun release() {
            ui.removeCallbacks(commitSingleClick)
            ui.removeCallbacks(commitHoldToDrag)
            ui.removeCallbacks(releaseDragLock)
            ui.removeCallbacks(commitSecondClick)
            pendingSingleClick = false
            secondTapPending = false
            dragLockPending = false
            resumedFromDragLock = false
            threeFingerDrag = false
            scrollActive = false
            suppressMoveUntilUp = false
            prevRawCount = 0
            if (dragging) {
                dragging = false
                padLeftHeld = false
                updateLeftButton()
            }
            smoothSpeed = 0f
        }

        override fun onDraw(c: Canvas) {
            bounds.set(0f, 0f, width.toFloat(), height.toFloat())
            c.drawRoundRect(bounds, dp(22).toFloat(), dp(22).toFloat(), fill)
            val stroke = if (sentLeftDown) outlineDrag else outline
            val inset = stroke.strokeWidth / 2f
            bounds.inset(inset, inset)
            c.drawRoundRect(bounds, dp(22).toFloat(), dp(22).toFloat(), stroke)
        }

        private fun centroid(e: MotionEvent, skipIndex: Int = -1): Pair<Float, Float> {
            var x = 0f; var y = 0f; var n = 0
            for (i in 0 until e.pointerCount) {
                if (i == skipIndex) continue
                x += e.getX(i); y += e.getY(i); n++
            }
            return if (n > 0) (x / n) to (y / n) else lastX to lastY
        }

        private fun sendMoveDelta(dx: Float, dy: Float, eventTime: Long) {
            val dt = (eventTime - lastMoveTime).coerceIn(4L, 50L)
            lastMoveTime = eventTime
            // CursorInputMapper already scales HyperDesk Touchpad by Android's pointer_speed setting,
            // so apply only a gentle touchpad gain curve here without double-scaling mouseSensitivity.
            val gain = if (Prefs.mouseAcceleration) {
                val instSpeed = (hypot(dx, dy) / resources.displayMetrics.density) * (16.6f / dt)
                smoothSpeed = if (smoothSpeed == 0f) instSpeed else smoothSpeed * 0.55f + instSpeed * 0.45f
                (1.1f + smoothSpeed * 0.065f).coerceAtMost(3.4f)
            } else {
                1.25f
            }
            remX += dx * gain
            remY += dy * gain
            val ix = remX.toInt()
            val iy = remY.toInt()
            if (ix != 0 || iy != 0) {
                ShellClient.pointer(Pointer.MOVE, ix, iy)
                remX -= ix
                remY -= iy
            }
        }

        private fun onPadDown(x: Float, y: Float, eventTime: Long) {
            downX = x; downY = y
            lastX = x; lastY = y
            downTime = SystemClock.uptimeMillis()
            lastMoveTime = eventTime
            smoothSpeed = 0f
            moved = false
            tapped = true
            maxFingers = 1
            scrollActive = false
            suppressMoveUntilUp = false
            threeFingerDrag = false
            resumedFromDragLock = false
            remX = 0f; remY = 0f
            scrollX = 0f; scrollY = 0f

            when {
                // Finger returned during drag-lock grace window: keep holding BTN_LEFT.
                dragLockPending -> {
                    ui.removeCallbacks(releaseDragLock)
                    dragLockPending = false
                    resumedFromDragLock = true
                }
                // Second touch arrived before Tap 1 committed: cancel Tap 1 click so we can
                // cleanly start a drag (on move or short hold) or emit a double-click (on quick release).
                pendingSingleClick && !btnLeftHeld -> {
                    ui.removeCallbacks(commitSingleClick)
                    pendingSingleClick = false
                    secondTapPending = true
                    ui.postDelayed(commitHoldToDrag, HOLD_TO_DRAG_MS)
                }
            }
        }

        private fun onPadPointerDown(count: Int, cx: Float, cy: Float, eventTime: Long) {
            maxFingers = maxOf(maxFingers, count)
            lastX = cx; lastY = cy
            if (tapped) { downX = cx; downY = cy }
            lastMoveTime = eventTime
            smoothSpeed = 0f
            scrollX = 0f; scrollY = 0f

            if (secondTapPending) {
                ui.removeCallbacks(commitHoldToDrag)
                secondTapPending = false
            }
            // Three-finger drag: hold BTN_LEFT and drag with 3 fingers, zero tapping required.
            if (count >= 3 && !scrollActive) {
                tapped = false
                moved = true
                threeFingerDrag = true
                beginPadDrag()
            }
        }

        private fun onPadPointerUp(remaining: Int, cx: Float, cy: Float, eventTime: Long) {
            lastX = cx; lastY = cy
            if (tapped) { downX = cx; downY = cy }
            lastMoveTime = eventTime
            smoothSpeed = 0f
            scrollX = 0f; scrollY = 0f

            if (threeFingerDrag && remaining < 2) {
                endPadDrag()
                suppressMoveUntilUp = true
            } else if (scrollActive && remaining == 1) {
                // Prevent stray cursor movement while lifting fingers off a 2-finger scroll.
                suppressMoveUntilUp = true
            }
        }

        private fun onPadMove(count: Int, x: Float, y: Float, eventTime: Long) {
            if (suppressMoveUntilUp) return
            val dx = x - lastX
            val dy = y - lastY
            val totalDist = hypot(x - downX, y - downY)

            when {
                // Three-finger drag moves the pointer while holding BTN_LEFT.
                threeFingerDrag -> {
                    lastX = x; lastY = y
                    sendMoveDelta(dx, dy, eventTime)
                }
                // Two-finger scroll.
                count >= 2 -> {
                    if (!scrollActive) {
                        if (totalDist < twoFingerSlop) return
                        scrollActive = true
                        tapped = false
                        moved = true
                        lastX = x; lastY = y
                        lastMoveTime = eventTime
                        return
                    }
                    lastX = x; lastY = y
                    lastMoveTime = eventTime
                    scrollX += dx; scrollY += dy
                    val v = (scrollY / scrollStep).toInt()
                    val h = (scrollX / scrollStep).toInt()
                    if (v != 0 || h != 0) {
                        ShellClient.pointer(Pointer.SCROLL, v, -h)
                        scrollY -= v * scrollStep
                        scrollX -= h * scrollStep
                    }
                }
                // Single-finger cursor move (or drag if BTN_LEFT is held).
                else -> {
                    if (!moved) {
                        if (totalDist < moveThreshold) return
                        moved = true
                        tapped = false
                        if (secondTapPending) {
                            // Transition seamlessly into drag without ever firing Tap 1's click.
                            beginPadDrag()
                        }
                    }
                    lastX = x; lastY = y
                    sendMoveDelta(dx, dy, eventTime)
                }
            }
        }

        private fun onPadUp(): Boolean {
            val now = SystemClock.uptimeMillis()
            val isQuickTap = tapped && !moved && (now - downTime) < TAP_MAX_MS
            var clicked = false
            when {
                threeFingerDrag -> endPadDrag()
                secondTapPending -> {
                    ui.removeCallbacks(commitHoldToDrag)
                    secondTapPending = false
                    if (!btnLeftHeld) {
                        // Quick second tap without movement -> clean double-click.
                        clicked = true
                        ShellClient.pointer(Pointer.BUTTON, BTN_LEFT, 1)
                        ShellClient.pointer(Pointer.BUTTON, BTN_LEFT, 0)
                        ui.removeCallbacks(commitSecondClick)
                        ui.postDelayed(commitSecondClick, 35)
                    }
                }
                dragging -> {
                    if (resumedFromDragLock && isQuickTap) {
                        // Quick tap during drag-lock releases immediately.
                        endPadDrag()
                    } else {
                        // Hold BTN_LEFT briefly so user can reposition their finger across the screen.
                        dragLockPending = true
                        ui.removeCallbacks(releaseDragLock)
                        ui.postDelayed(releaseDragLock, DRAG_LOCK_MS)
                    }
                }
                isQuickTap -> {
                    clicked = true
                    if (maxFingers >= 2) {
                        ShellClient.pointer(Pointer.BUTTON, BTN_RIGHT, 1)
                        ShellClient.pointer(Pointer.BUTTON, BTN_RIGHT, 0)
                    } else if (!btnLeftHeld) {
                        // Delay Tap 1 click slightly so a follow-up touch can turn into a clean drag.
                        pendingSingleClick = true
                        ui.removeCallbacks(commitSingleClick)
                        ui.postDelayed(commitSingleClick, DOUBLE_TAP_WINDOW_MS)
                    }
                }
            }
            scrollActive = false
            suppressMoveUntilUp = false
            resumedFromDragLock = false
            smoothSpeed = 0f
            return clicked
        }

        fun onRawPointers(uptimeMs: Long, ids: IntArray, xs: FloatArray, ys: FloatArray, count: Int) {
            val prev = prevRawCount
            if (prev == 0 && count == 0) return

            var sameIds = prev == count
            if (sameIds) {
                for (i in 0 until count) {
                    var found = false
                    for (j in 0 until prev) {
                        if (prevRawIds[j] == ids[i]) { found = true; break }
                    }
                    if (!found) { sameIds = false; break }
                }
            }

            var cx = 0f
            var cy = 0f
            if (count > 0) {
                for (i in 0 until count) { cx += xs[i]; cy += ys[i] }
                cx /= count
                cy /= count
            }

            when {
                prev == 0 && count > 0 -> {
                    onPadDown(cx, cy, uptimeMs)
                    if (count >= 2) onPadPointerDown(count, cx, cy, uptimeMs)
                }
                prev > 0 && count == 0 -> if (onPadUp()) performClick()
                count > prev -> onPadPointerDown(count, cx, cy, uptimeMs)
                count < prev -> onPadPointerUp(count, cx, cy, uptimeMs)
                !sameIds -> {
                    // Pointer set swapped within a single scan frame: re-anchor centroid without jumping.
                    lastX = cx; lastY = cy; lastMoveTime = uptimeMs
                }
                else -> onPadMove(count, cx, cy, uptimeMs)
            }

            prevRawCount = count
            for (i in 0 until count) prevRawIds[i] = ids[i]
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            // Hardware touchscreen events are handled directly from evdev when active, so
            // AccessibilityInputFilter's multi-device ACTION_CANCEL cannot interrupt a drag.
            if (rawTouchActive && e.deviceId > 0) return true
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> onPadDown(e.x, e.y, e.eventTime)
                MotionEvent.ACTION_POINTER_DOWN -> {
                    val (cx, cy) = centroid(e)
                    onPadPointerDown(e.pointerCount, cx, cy, e.eventTime)
                }
                MotionEvent.ACTION_POINTER_UP -> {
                    val (cx, cy) = centroid(e, skipIndex = e.actionIndex)
                    onPadPointerUp(e.pointerCount - 1, cx, cy, e.eventTime)
                }
                MotionEvent.ACTION_MOVE -> {
                    val (cx, cy) = centroid(e)
                    onPadMove(e.pointerCount, cx, cy, e.eventTime)
                }
                MotionEvent.ACTION_UP -> if (onPadUp()) performClick()
                MotionEvent.ACTION_CANCEL -> release()
            }
            return true
        }

        override fun performClick(): Boolean = super.performClick()
    }
}
