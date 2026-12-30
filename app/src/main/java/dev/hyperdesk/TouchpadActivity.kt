package dev.hyperdesk

import android.app.Activity
import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Paint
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
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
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

    private val ui = Handler(Looper.getMainLooper())
    private lateinit var typer: EditText
    private var padView: PadView? = null
    private val holdButtons = ArrayList<HoldButton>()
    private var status: TextView? = null
    private var dragBadge: TextView? = null
    private var dim = true
    private var resumed = false
    private var wantKeyboard = false
    private var boundDisplayId = -1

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

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra("keyboard", false)) { wantKeyboard = true; if (resumed) setKeyboard(true) }
    }

    override fun onPause() {
        resumed = false
        ShellClient.onConnected.remove(onHelperConnected)
        padView?.release()
        holdButtons.forEach { it.release() }
        padLeftHeld = false
        btnLeftHeld = false
        updateLeftButton()
        super.onPause()
    }

    override fun onDestroy() {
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
        button("Left", 2f, onTouch = { down ->
            btnLeftHeld = down
            updateLeftButton()
        })
        button("Right", 2f, onTouch = { down -> ShellClient.pointer(Pointer.BUTTON, BTN_RIGHT, if (down) 1 else 0) })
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
                status?.setText(R.string.touchpad_connect_monitor)
            }
            !ShellClient.connected -> {
                boundDisplayId = -1
                status?.setText(R.string.touchpad_helper_not_running)
                if (Prefs.enabled && ShizukuHelper.hasPermission()) ShizukuHelper.start(this, quiet = true)
            }
            else -> {
                status?.setText(R.string.touchpad_instructions)
                if (!force && boundDisplayId == d.id) return
                val targetId = d.id
                ShellClient.request("pointer_start", targetId) { r ->
                    if (!resumed) return@request
                    if (r == "1") {
                        boundDisplayId = targetId
                        status?.setText(R.string.touchpad_instructions)
                    } else if (!retried) {
                        ui.postDelayed({ if (resumed) syncPointer(force = true, retried = true) }, 350)
                    } else {
                        boundDisplayId = -1
                        status?.setText(R.string.touchpad_mouse_error)
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        padView?.refreshAccent()
        (dragBadge?.background as? GradientDrawable)?.setColor(Prefs.accent)
        ShellClient.onConnected.add(onHelperConnected)
        if (wantKeyboard) { wantKeyboard = false; setKeyboard(true) }
        syncPointer(force = true)
    }

    private class HoldButton(ctx: Context, private val onHold: (Boolean) -> Unit) : TextView(ctx) {
        private var held = false

        fun release() {
            if (!held) return
            held = false
            alpha = 1f
            onHold(false)
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> if (!held) { held = true; alpha = 0.55f; onHold(true) }
                MotionEvent.ACTION_UP -> { release(); performClick() }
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
            // Scale smoothly with Prefs.mouseSensitivity (default 5 -> 1.0x).
            val sens = 0.45f + (Prefs.mouseSensitivity - 1) * (1.75f / 9f)
            val gain = if (Prefs.mouseAcceleration) {
                val instSpeed = (hypot(dx, dy) / resources.displayMetrics.density) * (16.6f / dt)
                smoothSpeed = if (smoothSpeed == 0f) instSpeed else smoothSpeed * 0.55f + instSpeed * 0.45f
                (1.15f + smoothSpeed * 0.085f).coerceAtMost(4.0f) * sens
            } else {
                1.4f * sens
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

        override fun onTouchEvent(e: MotionEvent): Boolean {
            val now = SystemClock.uptimeMillis()
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.x; downY = e.y
                    lastX = e.x; lastY = e.y
                    downTime = now
                    lastMoveTime = e.eventTime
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

                MotionEvent.ACTION_POINTER_DOWN -> {
                    maxFingers = maxOf(maxFingers, e.pointerCount)
                    val (cx, cy) = centroid(e)
                    lastX = cx; lastY = cy
                    if (tapped) { downX = cx; downY = cy }
                    lastMoveTime = e.eventTime
                    smoothSpeed = 0f
                    scrollX = 0f; scrollY = 0f

                    if (secondTapPending) {
                        ui.removeCallbacks(commitHoldToDrag)
                        secondTapPending = false
                    }
                    // Three-finger drag: hold BTN_LEFT and drag with 3 fingers, zero tapping required.
                    if (e.pointerCount >= 3 && !scrollActive) {
                        tapped = false
                        moved = true
                        threeFingerDrag = true
                        beginPadDrag()
                    }
                }

                MotionEvent.ACTION_POINTER_UP -> {
                    val remaining = e.pointerCount - 1
                    val (cx, cy) = centroid(e, skipIndex = e.actionIndex)
                    lastX = cx; lastY = cy
                    if (tapped) { downX = cx; downY = cy }
                    lastMoveTime = e.eventTime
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

                MotionEvent.ACTION_MOVE -> {
                    if (suppressMoveUntilUp) return true
                    val (x, y) = centroid(e)
                    val dx = x - lastX
                    val dy = y - lastY
                    val totalDist = hypot(x - downX, y - downY)

                    when {
                        // Three-finger drag moves the pointer while holding BTN_LEFT.
                        threeFingerDrag -> {
                            lastX = x; lastY = y
                            sendMoveDelta(dx, dy, e.eventTime)
                        }
                        // Two-finger scroll.
                        e.pointerCount >= 2 -> {
                            if (!scrollActive) {
                                if (totalDist < twoFingerSlop) return true
                                scrollActive = true
                                tapped = false
                                moved = true
                                lastX = x; lastY = y
                                lastMoveTime = e.eventTime
                                return true
                            }
                            lastX = x; lastY = y
                            lastMoveTime = e.eventTime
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
                                if (totalDist < moveThreshold) return true
                                moved = true
                                tapped = false
                                if (secondTapPending) {
                                    // Transition seamlessly into drag without ever firing Tap 1's click.
                                    beginPadDrag()
                                }
                            }
                            lastX = x; lastY = y
                            sendMoveDelta(dx, dy, e.eventTime)
                        }
                    }
                }

                MotionEvent.ACTION_UP -> {
                    val isQuickTap = tapped && !moved && (now - downTime) < TAP_MAX_MS
                    when {
                        threeFingerDrag -> endPadDrag()
                        secondTapPending -> {
                            ui.removeCallbacks(commitHoldToDrag)
                            secondTapPending = false
                            if (!btnLeftHeld) {
                                // Quick second tap without movement -> clean double-click.
                                performClick()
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
                            performClick()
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
                }

                MotionEvent.ACTION_CANCEL -> {
                    release()
                }
            }
            return true
        }

        override fun performClick(): Boolean = super.performClick()
    }
}
