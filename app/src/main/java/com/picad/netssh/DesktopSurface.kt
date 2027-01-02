package com.picad.netssh

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.os.SystemClock
import android.text.InputType
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.InputDevice
import android.view.MotionEvent
import android.view.PointerIcon
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/** Keys by their Android number, for the ones that aren't characters. */
internal fun desktopKey(code: Int): Int? = when (code) {
    KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_DPAD_CENTER -> RfbKeys.RETURN
    KeyEvent.KEYCODE_ESCAPE -> RfbKeys.ESCAPE; KeyEvent.KEYCODE_DEL -> RfbKeys.BACKSPACE; KeyEvent.KEYCODE_TAB -> RfbKeys.TAB
    in KeyEvent.KEYCODE_F1..KeyEvent.KEYCODE_F12 -> RfbKeys.f(code - KeyEvent.KEYCODE_F1 + 1)
    KeyEvent.KEYCODE_INSERT -> RfbKeys.INSERT; KeyEvent.KEYCODE_FORWARD_DEL -> RfbKeys.DELETE
    KeyEvent.KEYCODE_MOVE_HOME -> RfbKeys.HOME; KeyEvent.KEYCODE_MOVE_END -> RfbKeys.END; KeyEvent.KEYCODE_PAGE_UP -> RfbKeys.PAGE_UP; KeyEvent.KEYCODE_PAGE_DOWN -> RfbKeys.PAGE_DOWN
    KeyEvent.KEYCODE_DPAD_LEFT -> RfbKeys.LEFT; KeyEvent.KEYCODE_DPAD_RIGHT -> RfbKeys.RIGHT; KeyEvent.KEYCODE_DPAD_UP -> RfbKeys.UP; KeyEvent.KEYCODE_DPAD_DOWN -> RfbKeys.DOWN
    KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.KEYCODE_CTRL_RIGHT -> RfbKeys.CTRL; KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.KEYCODE_SHIFT_RIGHT -> RfbKeys.SHIFT
    KeyEvent.KEYCODE_ALT_LEFT -> RfbKeys.ALT; KeyEvent.KEYCODE_META_LEFT, KeyEvent.KEYCODE_META_RIGHT -> RfbKeys.SUPER
    else -> null   // also the right Alt key: it types letters such as @ on many keyboards
}

/** The picture of the desktop, and what the user does to it with fingers, a mouse and keys. */
@SuppressLint("ViewConstructor")
class DesktopSurface(context: Context, private val model: DesktopModel) : View(context) {
    private val density = resources.displayMetrics.density
    /** Places are in dp, so sliding and zooming feel the same on every phone. */
    private val place = DesktopView()
    private val fingers = DesktopFingers()
    var trackpad by fingers::trackpad

    /** Android refuses to draw pictures over about 100 MB, and only the parts that changed have to go to the graphics chip again. */
    private class Tile(val x: Int, val y: Int, val picture: Bitmap)
    private var tiles = emptyList<Tile>(); private var shown: RfbScreen? = null
    private val changed = Rect(); private val at = RectF(); private val waiting = AtomicBoolean()
    private val smooth = Paint(Paint.FILTER_BITMAP_FLAG)
    private var buttons = 0; private var lastInput = 0L; private var mouseAt: DesktopFingers.At? = null
    /** The hardware keys that are down, and what each sent, so the same is let go. */
    private val keysDown = HashMap<Int, Int>(); private var accent = 0
    private val tick = Runnable { fingers.deadline?.let { perform(fingers.tick(it)) } }

    private var cursorPicture: Bitmap? = null
    var cursor: RfbCursor? = null
        set(c) { field = c; cursorPicture = c?.takeIf { it.width > 0 && it.height > 0 && it.pixels.size == it.width * it.height }?.let { Bitmap.createBitmap(it.pixels, it.width, it.height, Bitmap.Config.ARGB_8888) }; invalidate() }

    init {
        isFocusable = true; isFocusableInTouchMode = true; setBackgroundColor(Color.BLACK); contentDescription = "Desktop of ${model.host.title}"
        defaultFocusHighlightEnabled = false
        cursor = model.cursor
    }
    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        waiting.set(false); model.frames.all(); model.frames.wake = { if (waiting.compareAndSet(false, true)) postInvalidateDelayed(16) }   // drawn once for many small changes
        controlChanged()
    }
    override fun onDetachedFromWindow() { model.frames.wake = null; if (model.surface === this) { model.letGo(); model.surface = null }; super.onDetachedFromWindow() }
    override fun onWindowFocusChanged(has: Boolean) { super.onWindowFocusChanged(has); if (!has) model.letGo() }   // the end of a key press would go to the other window
    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) = place.setView(w / density, h / density)

    // ---- Drawing ----
    override fun onDraw(c: Canvas) {
        waiting.set(false)
        val s = model.frames.take(changed)
        if (s != null && s !== shown) {
            tiles = emptyList(); shown = null
            tiles = try { (0 until s.height step SIDE).flatMap { y -> (0 until s.width step SIDE).map { x -> Tile(x, y, Bitmap.createBitmap(minOf(SIDE, s.width - x), minOf(SIDE, s.height - y), Bitmap.Config.ARGB_8888).apply { setHasAlpha(false); setHasMipMap(true) }) } } }
                catch (_: OutOfMemoryError) { emptyList() }   // black, and the rest goes on working
            shown = s; place.setDesktop(s.width, s.height); changed.set(0, 0, s.width, s.height)
        }
        if (s == null) return
        for (t in tiles) {
            val l = maxOf(t.x, changed.left); val u = maxOf(t.y, changed.top); val r = minOf(t.x + t.picture.width, changed.right); val b = minOf(t.y + t.picture.height, changed.bottom)
            if (l < r && u < b) t.picture.setPixels(s.pixels, u * s.width + l, s.width, l - t.x, u - t.y, r - l, b - u)
        }
        val k = place.scale * density; val left = place.left * density; val top = place.top * density
        // Whole pixels, or lines would show between the parts.
        for (t in tiles) {
            at.set((left + t.x * k).roundToInt().toFloat(), (top + t.y * k).roundToInt().toFloat(), (left + (t.x + t.picture.width) * k).roundToInt().toFloat(), (top + (t.y + t.picture.height) * k).roundToInt().toFloat())
            if (at.intersects(0f, 0f, width.toFloat(), height.toFloat())) c.drawBitmap(t.picture, null, at, smooth)
        }
        drawPointer(c, left, top, k); drawMap(c, s)
    }
    private fun drawPointer(c: Canvas, left: Float, top: Float, k: Float) {
        // A server that draws the pointer into the picture sends none.
        val (x, y) = if (model.ready) place.px to place.py else model.pointer?.takeIf { cursorPicture != null }?.let { it.first.toFloat() to it.second.toFloat() } ?: return
        val size = place.scale.coerceIn(0.75f, 2f) * density   // not as small as the rest: on a phone it would be a dot
        c.save(); c.translate(left + x * k, top + y * k); c.scale(size, size)
        val p = cursorPicture; val i = cursor
        if (p != null && i != null) c.drawBitmap(p, -i.hotX.toFloat(), -i.hotY.toFloat(), smooth) else { c.drawPath(ARROW, WHITE); c.drawPath(ARROW, BLACK) }
        c.restore()
    }
    /** Which part of the desktop shows, when it is zoomed in. */
    private fun drawMap(c: Canvas, s: RfbScreen) {
        if (place.zoom <= 1.01f) return
        val h = minOf(96f * s.height / s.width, 120f); val w = h * s.width / s.height
        c.save(); c.scale(density, density); c.translate(width / density - w - 12, height / density - h - 12)
        at.set(0f, 0f, w, h); c.drawRoundRect(at, 6f, 6f, MAP); c.drawRoundRect(at, 6f, 6f, MAP_LINE)
        val fw = s.width * place.scale; val fh = s.height * place.scale; val l = maxOf(0f, -place.left) / fw * w; val t = maxOf(0f, -place.top) / fh * h
        at.set(l, t, l + minOf(1f, width / density / fw) * w, t + minOf(1f, height / density / fh) * h); c.drawRoundRect(at, 2f, 2f, VIEW_LINE)
        c.restore()
    }

    // ---- The pointer ----
    private fun send() { lastInput = SystemClock.uptimeMillis(); model.client?.pointer(place.px.toInt(), place.py.toInt(), buttons); invalidate() }

    /** Something else moved it. Not while the user does: the server's news is older than what they see. */
    fun serverPointer() { model.pointer?.let { if (model.ready && SystemClock.uptimeMillis() - lastInput > 500) place.setPointer(it.first.toFloat(), it.second.toFloat(), false) }; invalidate() }

    /** After the switch between view only and control, or a new connection. */
    fun controlChanged() {
        fingers.control = model.ready
        if (model.ready) { (model.pointer?.let { it.first.toFloat() to it.second.toFloat() } ?: place.at(width / density / 2, height / density / 2)).let { place.setPointer(it.first, it.second, true) }; requestFocus() }
        else keyboard(false)
        pointerIcon = if (model.ready) PointerIcon.getSystemIcon(context, PointerIcon.TYPE_NULL) else null   // the desktop's own pointer is enough
        invalidate()
    }
    /** Forgets what is down. The model tells the desktop. */
    fun forget() { removeCallbacks(tick); fingers.cancel(); buttons = 0; keysDown.clear(); accent = 0 }

    private fun perform(actions: List<DesktopFingers.Action>) {
        for (a in actions) when (a) {
            is DesktopFingers.Pan -> { place.pan(a.x, a.y); invalidate() }
            is DesktopFingers.Zoom -> { place.zoomBy(a.by, a.x, a.y); invalidate() }
            is DesktopFingers.Move -> { place.movePointer(a.x, a.y); send() }
            is DesktopFingers.Point -> moveTo(a.x, a.y)
            is DesktopFingers.Button -> { buttons = a.down; send() }
            is DesktopFingers.Scroll -> { lastInput = SystemClock.uptimeMillis(); model.client?.scroll(place.px.toInt(), place.py.toInt(), a.down, a.right) }
        }
        removeCallbacks(tick); fingers.deadline?.let { postDelayed(tick, maxOf(0, it - SystemClock.uptimeMillis())) }
    }
    private fun moveTo(x: Float, y: Float) { place.pointAt(x, y); send() }

    @SuppressLint("ClickableViewAccessibility")   // a tap is a place on the desktop, so there is nothing a screen reader could press
    override fun onTouchEvent(e: MotionEvent): Boolean {
        // Two fingers on a laptop's trackpad come as one that slides, or as two that pinch.
        val gesture = if (Build.VERSION.SDK_INT >= 34) e.classification else 0
        if (gesture == TWO_FINGER_SWIPE) { swipe(e); return true }
        if (gesture != PINCH && e.isFromSource(InputDevice.SOURCE_MOUSE)) { mouse(e); return true }
        if (e.actionMasked == MotionEvent.ACTION_CANCEL) { perform(fingers.cancel()); return true }
        val gone = when (e.actionMasked) { MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> e.actionIndex; else -> -1 }
        val down = (0 until e.pointerCount).filter { it != gone }.map { DesktopFingers.At(e.getX(it) / density, e.getY(it) / density) }
        perform(fingers.touch(down, e.eventTime))
        return true
    }
    private fun swipe(e: MotionEvent) {
        val now = DesktopFingers.At(e.x / density, e.y / density); val from = mouseAt; mouseAt = now
        if (e.actionMasked == MotionEvent.ACTION_MOVE && from != null) slide(now.x - from.x, now.y - from.y)
    }
    private fun slide(dx: Float, dy: Float) = perform(if (model.ready) listOfNotNull(fingers.wheel(dx, dy)) else listOf(DesktopFingers.Pan(dx, dy)))

    override fun onGenericMotionEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_SCROLL -> slide(-e.getAxisValue(MotionEvent.AXIS_HSCROLL) * DesktopFingers.NOTCH, e.getAxisValue(MotionEvent.AXIS_VSCROLL) * DesktopFingers.NOTCH)
            MotionEvent.ACTION_HOVER_MOVE, MotionEvent.ACTION_BUTTON_PRESS, MotionEvent.ACTION_BUTTON_RELEASE -> if (e.isFromSource(InputDevice.SOURCE_MOUSE)) mouse(e) else return super.onGenericMotionEvent(e)
            else -> return super.onGenericMotionEvent(e)
        }
        return true
    }
    private fun mouse(e: MotionEvent) {
        val now = DesktopFingers.At(e.x / density, e.y / density); val from = mouseAt; val b = if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) 0 else e.buttonState
        mouseAt = now.takeIf { e.actionMasked != MotionEvent.ACTION_UP }
        if (!model.ready) { if (e.actionMasked == MotionEvent.ACTION_MOVE && from != null) perform(listOf(DesktopFingers.Pan(now.x - from.x, now.y - from.y))); return }
        fun on(button: Int, bit: Int) = if (b and button != 0) bit else 0
        buttons = on(MotionEvent.BUTTON_PRIMARY, 1) or on(MotionEvent.BUTTON_TERTIARY, 2) or on(MotionEvent.BUTTON_SECONDARY, 4)
        moveTo(now.x, now.y)
    }

    // ---- Keys ----
    fun keyboard(show: Boolean) {
        val m = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        if (show) { requestFocus(); m.restartInput(this); m.showSoftInput(this, 0) } else m.hideSoftInputFromWindow(windowToken, 0)
    }
    override fun onCheckIsTextEditor() = model.ready
    override fun onCreateInputConnection(info: EditorInfo): InputConnection? {
        if (!model.ready) return null
        // The desktop's own programs correct and complete; doubled up it would garble. Most keyboards send each letter at once for this type.
        info.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        info.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_ACTION_NONE or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        return object : BaseInputConnection(this, true) {
            private var sent = ""   // the end of what went to the desktop, to know what is deleted
            private fun send() { val t = editable ?: return; if (t.isNotEmpty()) { model.type(t.toString()); sent = (sent + t).takeLast(200); t.clear() } }
            private fun delete(before: Int, after: Int) { repeat(before.coerceIn(0, 100)) { model.press(RfbKeys.BACKSPACE) }; repeat(after.coerceIn(0, 100)) { model.press(RfbKeys.DELETE) } }
            override fun commitText(text: CharSequence?, at: Int): Boolean { super.commitText(text, at); send(); return true }
            override fun finishComposingText(): Boolean { super.finishComposingText(); send(); return true }
            // An emoji counts as two here, but is one key press on the desktop.
            override fun deleteSurroundingText(before: Int, after: Int): Boolean { val known = sent.takeLast(maxOf(0, before)); sent = sent.dropLast(known.length); delete(before - known.length + known.codePointCount(0, known.length), after); return true }
            override fun deleteSurroundingTextInCodePoints(before: Int, after: Int): Boolean { repeat(before.coerceIn(0, 200)) { sent = sent.dropLast(if (sent.length > 1 && sent.last().isLowSurrogate()) 2 else 1) }; delete(before, after); return true }
        }
    }
    override fun onKeyDown(code: Int, e: KeyEvent): Boolean {
        if (!model.ready || e.isSystem) return super.onKeyDown(code, e)
        if (code == KeyEvent.KEYCODE_ALT_RIGHT) return true
        val sym = keysDown[code] ?: desktopKey(code) ?: letter(e) ?: return super.onKeyDown(code, e)
        when { sym == 0 -> {}; model.armed.isEmpty() -> { keysDown[code] = sym; model.client?.key(sym, true) }; else -> model.press(sym) }   // a key that is held repeats
        return true
    }
    override fun onKeyUp(code: Int, e: KeyEvent): Boolean { model.client?.key(keysDown.remove(code) ?: return super.onKeyUp(code, e), false); return true }

    /** The character of a key. 0: an accent, which waits for its letter. */
    private fun letter(e: KeyEvent): Int? {
        // Ctrl+C must stay a C, and so must Alt with the left key. The right one types letters.
        var meta = e.metaState and (KeyEvent.META_CTRL_MASK or KeyEvent.META_META_MASK).inv()
        if (meta and KeyEvent.META_ALT_RIGHT_ON == 0) meta = meta and KeyEvent.META_ALT_MASK.inv()
        val c = e.getUnicodeChar(meta); if (c == 0) return null
        if (c and KeyCharacterMap.COMBINING_ACCENT != 0) { accent = c and KeyCharacterMap.COMBINING_ACCENT_MASK; return 0 }
        val both = if (accent != 0) KeyCharacterMap.getDeadChar(accent, c) else 0; accent = 0
        return RfbKeys.of(if (both != 0) both else c)
    }

    private companion object {
        const val SIDE = 1024
        const val TWO_FINGER_SWIPE = 3; const val PINCH = 5   // MotionEvent.CLASSIFICATION_..., new in Android 14
        val WHITE = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        val BLACK = line(Color.BLACK, 1f); val MAP_LINE = line(0xFF7FD1FF.toInt(), 1.5f); val VIEW_LINE = line(Color.WHITE, 1f)
        val MAP = Paint().apply { color = 0xBF0B0F14.toInt() }
        fun line(c: Int, w: Float) = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = c; style = Paint.Style.STROKE; strokeWidth = w }
        /** For servers that don't send a picture of the pointer. */
        val ARROW = Path().apply { moveTo(0f, 0f); listOf(0 to 16, 4 to 12, 7 to 19, 10 to 18, 7 to 11, 12 to 11).forEach { lineTo(it.first.toFloat(), it.second.toFloat()) }; close() }
    }
}
