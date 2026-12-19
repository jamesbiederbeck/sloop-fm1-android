// SPDX-License-Identifier: GPL-3.0-only
package dev.sloopnative

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.view.Choreographer
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * The FM-1's panel, drawn with the platform's Canvas at the screen's own resolution: the screen in the
 * middle, the four knobs on each side, the twelve buttons, OCT- / OCT+ and the 27 keys. Laid out in a
 * 2000 x 900 space, scaled to fit. Every finger is its own control: hold a button and play keys or turn
 * knobs (SLOOP's layers), slide across keys, drag a knob up or right to turn it clockwise.
 */
class PanelView(context: Context) : View(context), Choreographer.FrameCallback {
    var onMenu: () -> Unit = {}
    var status: String? = null
        set(v) { field = v; invalidate() }

    // ---------------------------------------------------------------- layout (2000 x 900)
    private val vw = 2000f
    private val vh = 900f

    private class Knob(val role: Int, val label: String, val cx: Float, val cy: Float, val r: Float) {
        var angle = 0f            // degrees, 0 = up
    }
    private class Btn(val label: Int, val text: String, val rect: RectF)
    private class Key(val id: Int, val black: Boolean, val rect: RectF)

    private val MASTER = -1
    private val knobs = listOf(
        Knob(MASTER, "MASTER", 150f, 175f, 72f),
        Knob(Native.Enc.SELECT, "SELECT", 375f, 175f, 72f),
        Knob(Native.Enc.PRESETS, "PRESETS", 150f, 420f, 72f),
        Knob(Native.Enc.ALGORITHM, "ALGORITHM", 375f, 420f, 72f),
        Knob(Native.Enc.K1, "KNOB 1", 1340f, 160f, 62f),
        Knob(Native.Enc.K2, "KNOB 2", 1500f, 160f, 62f),
        Knob(Native.Enc.K3, "KNOB 3", 1660f, 160f, 62f),
        Knob(Native.Enc.K4, "KNOB 4", 1820f, 160f, 62f),
    )
    private val buttons: List<Btn> = buildList {
        add(Btn(Native.Btn.OCT_DOWN, "OCT-", RectF(55f, 535f, 245f, 600f)))
        add(Btn(Native.Btn.OCT_UP, "OCT+", RectF(280f, 535f, 470f, 600f)))
        val top = listOf(Native.Btn.FX to "FX", Native.Btn.SEL to "SEL", Native.Btn.ENV to "ENV",
            Native.Btn.LFO to "LFO", Native.Btn.EDIT to "EDIT", Native.Btn.GLO to "GLO")
        val bottom = listOf(Native.Btn.HOME to "HOME", Native.Btn.SAVE to "SAVE", Native.Btn.ARP to "ARP",
            Native.Btn.SEQ to "SEQ", Native.Btn.PLAY to "PLAY", Native.Btn.REC to "REC")
        for ((row, list) in listOf(top, bottom).withIndex())
            for ((i, b) in list.withIndex()) {
                val x = 1268f + i * 116f
                val y = 300f + row * 118f
                add(Btn(b.first, b.second, RectF(x, y, x + 104f, y + 104f)))
            }
    }
    private val keys: List<Key> = buildList {
        val whites = intArrayOf(0, 2, 4, 6, 7, 9, 11, 12, 14, 16, 18, 19, 21, 23, 24, 26)   // F3 G3 A3 B3 C4 .. G5
        val left = 55f; val pitch = (vw - 2 * left) / whites.size; val w = pitch - 14f
        for ((i, id) in whites.withIndex())
            add(Key(id, false, RectF(left + i * pitch + 7f, 770f, left + i * pitch + 7f + w, 880f)))
        for ((i, id) in whites.withIndex()) {
            val sharp = id + 1
            if (i + 1 < whites.size && whites[i + 1] == id + 2) {      // a black key between this white and the next
                val cx = left + (i + 1) * pitch
                add(Key(sharp, true, RectF(cx - w / 2f, 640f, cx + w / 2f, 750f)))
            }
        }
    }
    private val lcdRect = RectF(610f, 25f, 1170f, 585f)
    private val menuRect = RectF(1900f, 0f, 2000f, 110f)   // (a big target in the corner: 3 dots, not a hairline)

    // ---------------------------------------------------------------- state from the firmware
    private val lcd = Bitmap.createBitmap(240, 240, Bitmap.Config.RGB_565)
    private val lcdBuf = ByteBuffer.allocateDirect(240 * 240 * 2).order(ByteOrder.nativeOrder())
    private var lcdRev = Int.MIN_VALUE
    private val leds = ByteArray(41)
    private val ledsShown = ByteArray(41)
    private val btnId = IntArray(14) { -1 }
    private var masterLevel = 900
    private var running = false

    fun startFrames() {
        if (running) return
        running = true
        for (i in 0 until 14) btnId[i] = Native.buttonId(i)
        Native.master(masterLevel)
        Choreographer.getInstance().postFrameCallback(this)
    }

    fun stopFrames() {
        running = false
        Choreographer.getInstance().removeFrameCallback(this)
    }

    override fun doFrame(frameTimeNanos: Long) {
        if (!running) return
        var dirty = false
        val rev = Native.screen(lcdBuf, lcdRev)
        if (rev != lcdRev) {
            lcdRev = rev
            lcdBuf.rewind()
            lcd.copyPixelsFromBuffer(lcdBuf)
            dirty = true
        }
        Native.leds(leds)
        if (!leds.contentEquals(ledsShown)) {
            leds.copyInto(ledsShown)
            dirty = true
        }
        if (dirty) invalidate()
        Choreographer.getInstance().postFrameCallback(this)
    }

    // ---------------------------------------------------------------- drawing
    private var scale = 1f
    private var ox = 0f
    private var oy = 0f

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        scale = min(w / vw, h / vh)
        ox = (w - vw * scale) / 2f
        oy = (h - vh * scale) / 2f
    }

    private val mono = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = mono; textAlign = Paint.Align.CENTER }
    private val lcdPaint = Paint().apply { isFilterBitmap = false }
    private val tmp = RectF()

    private val BODY = Color.rgb(84, 87, 92)
    private val BODY_EDGE = Color.rgb(64, 66, 70)
    private val LABEL = Color.rgb(214, 216, 220)
    private val CAP = Color.rgb(58, 60, 64)
    private val CAP_DOWN = Color.rgb(44, 45, 48)
    private val KEY = Color.rgb(96, 74, 78)
    private val KEY_DOWN = Color.rgb(74, 56, 60)

    private fun ledColor(label: Int): Int = when (label) {
        Native.Btn.PLAY -> Color.rgb(90, 200, 110)
        Native.Btn.REC -> Color.rgb(230, 70, 60)
        else -> Color.rgb(232, 160, 70)
    }

    override fun onDraw(c: Canvas) {
        c.drawColor(Color.BLACK)
        c.save()
        c.translate(ox, oy)
        c.scale(scale, scale)
        fill.color = BODY
        c.drawRoundRect(0f, 0f, vw, vh, 36f, 36f, fill)
        fill.color = BODY_EDGE
        c.drawRoundRect(35f, 615f, vw - 35f, 893f, 26f, 26f, fill)          // the keyboard's well
        c.drawRoundRect(30f, 515f, 495f, 620f, 20f, 20f, fill)              // OCT- / OCT+ tray
        c.drawRoundRect(1252f, 284f, 1964f, 538f, 20f, 20f, fill)           // the button grid's tray

        // the screen
        fill.color = Color.rgb(20, 20, 22)
        c.drawRoundRect(lcdRect.left - 24f, lcdRect.top - 18f, lcdRect.right + 24f, lcdRect.bottom + 18f, 26f, 26f, fill)
        c.drawBitmap(lcd, null, lcdRect, lcdPaint)
        text.color = Color.rgb(150, 152, 156)
        text.textSize = 17f
        c.drawText("SLOOP  FM-1", lcdRect.centerX(), lcdRect.bottom + 22f + 14f, text)

        for (k in knobs) drawKnob(c, k)
        for (b in buttons) drawButton(c, b)
        for (k in keys) drawKey(c, k)

        // menu
        fill.color = LABEL
        for (i in 0 until 3) c.drawCircle(menuRect.centerX(), 30f + i * 26f, 8f, fill)

        status?.let {
            text.textSize = 22f
            text.color = LABEL
            c.drawText(it, vw / 2f, 612f, text)
        }
        c.restore()
    }

    private fun drawKnob(c: Canvas, k: Knob) {
        text.color = LABEL
        text.textSize = 26f
        c.drawText(k.label, k.cx, k.cy - k.r - 22f, text)
        fill.color = Color.rgb(36, 37, 40)
        c.drawCircle(k.cx, k.cy, k.r + 6f, fill)
        fill.color = Color.rgb(70, 72, 76)
        c.drawCircle(k.cx, k.cy, k.r, fill)
        fill.color = Color.rgb(60, 62, 66)
        c.drawCircle(k.cx, k.cy, k.r * 0.72f, fill)
        val a = Math.toRadians(k.angle.toDouble())
        stroke.color = Color.rgb(235, 235, 235)
        stroke.strokeWidth = 7f
        stroke.strokeCap = Paint.Cap.ROUND
        val r0 = k.r * 0.28f; val r1 = k.r * 0.82f
        c.drawLine(k.cx + (sin(a) * r0).toFloat(), k.cy - (cos(a) * r0).toFloat(),
            k.cx + (sin(a) * r1).toFloat(), k.cy - (cos(a) * r1).toFloat(), stroke)
    }

    private fun drawButton(c: Canvas, b: Btn) {
        val id = btnId[b.label]
        val led = if (id in 0..40) ledsShown[id].toInt() else 0
        val down = b.label in buttonsDown
        fill.color = if (down) CAP_DOWN else CAP
        c.drawRoundRect(b.rect, 14f, 14f, fill)
        if (led > 0) {
            val col = ledColor(b.label)
            fill.color = col
            fill.alpha = when (led) { 3 -> 255; 2 -> 90; else -> 45 }
            tmp.set(b.rect); tmp.inset(5f, 5f)
            c.drawRoundRect(tmp, 11f, 11f, fill)
            fill.alpha = 255
        }
        text.color = if (led == 3) Color.rgb(30, 30, 30) else LABEL
        text.textSize = if (b.text.length > 3) 27f else 30f
        c.drawText(b.text, b.rect.centerX(), b.rect.centerY() + 10f, text)
    }

    private fun drawKey(c: Canvas, k: Key) {
        val led = ledsShown[14 + k.id].toInt()
        val down = k.id in keysDown
        fill.color = if (down) KEY_DOWN else KEY
        val rad = k.rect.width() / 2.2f
        c.drawRoundRect(k.rect, rad, rad, fill)
        if (led > 0) {
            fill.color = Color.rgb(255, 214, 200)
            fill.alpha = when (led) { 3 -> 200; 2 -> 70; else -> 35 }
            tmp.set(k.rect); tmp.inset(6f, 6f)
            c.drawRoundRect(tmp, rad - 6f, rad - 6f, fill)
            fill.alpha = 255
        }
        stroke.color = Color.argb(150, 230, 220, 222)
        stroke.strokeWidth = 6f
        stroke.strokeCap = Paint.Cap.ROUND
        c.drawLine(k.rect.centerX(), k.rect.top + 24f, k.rect.centerX(), k.rect.bottom - 24f, stroke)
    }

    // ---------------------------------------------------------------- touch
    private sealed class Grab {
        data class OnKey(val id: Int) : Grab()
        data class OnBtn(val label: Int) : Grab()
        data class OnKnob(val knob: Knob, var x: Float, var y: Float, var acc: Float) : Grab()
        object Menu : Grab()
        class Lcd(val x: Float, val y: Float, var run: Runnable? = null) : Grab()   // a press on the display: held, it opens the menu
        object None : Grab()
    }

    private val grabs = HashMap<Int, Grab>()
    private val keysDown = HashMap<Int, Int>()          // key id -> fingers on it
    private val buttonsDown = HashMap<Int, Int>()

    private fun vx(x: Float) = (x - ox) / scale
    private fun vy(y: Float) = (y - oy) / scale

    private fun keyAt(x: Float, y: Float): Key? {
        keys.firstOrNull { it.black && it.rect.contains(x, y) }?.let { return it }
        return keys.firstOrNull { !it.black && it.rect.contains(x, y) }
            ?: keys.minByOrNull { k ->                                       // near a key (between two): the nearest
                val dx = maxOf(k.rect.left - x, 0f, x - k.rect.right)
                val dy = maxOf(k.rect.top - y, 0f, y - k.rect.bottom)
                dx * dx + dy * dy
            }?.takeIf { y > 625f }
    }

    private fun hit(x: Float, y: Float): Grab {
        if (menuRect.contains(x, y)) return Grab.Menu
        if (lcdRect.contains(x, y)) return Grab.Lcd(x, y)
        if (y > 625f) keyAt(x, y)?.let { return Grab.OnKey(it.id) }
        buttons.firstOrNull { tmp.set(it.rect); tmp.inset(-6f, -6f); tmp.contains(x, y) }?.let { return Grab.OnBtn(it.label) }
        knobs.firstOrNull { val dx = x - it.cx; val dy = y - it.cy; dx * dx + dy * dy < (it.r + 30f) * (it.r + 30f) }
            ?.let { return Grab.OnKnob(it, x, y, 0f) }
        return Grab.None
    }

    private fun keyOn(id: Int) {
        val n = keysDown[id] ?: 0
        keysDown[id] = n + 1
        if (n == 0) { Native.key(id, true); performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP) }
    }

    private fun keyOff(id: Int) {
        val n = (keysDown[id] ?: return) - 1
        if (n <= 0) { keysDown.remove(id); Native.key(id, false) } else keysDown[id] = n
    }

    private fun btnOn(label: Int) {
        val n = buttonsDown[label] ?: 0
        buttonsDown[label] = n + 1
        if (n == 0) { Native.button(label, true); performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP) }
    }

    private fun btnOff(label: Int) {
        val n = (buttonsDown[label] ?: return) - 1
        if (n <= 0) { buttonsDown.remove(label); Native.button(label, false) } else buttonsDown[label] = n
    }

    private fun begin(pid: Int, x: Float, y: Float) {
        val g = hit(x, y)
        grabs[pid] = g
        when (g) {
            is Grab.OnKey -> keyOn(g.id)
            is Grab.OnBtn -> btnOn(g.label)
            Grab.Menu -> onMenu()
            is Grab.Lcd -> {
                g.run = Runnable {
                    if (grabs[pid] === g) { g.run = null; performHapticFeedback(HapticFeedbackConstants.LONG_PRESS); onMenu() }
                }
                postDelayed(g.run, android.view.ViewConfiguration.getLongPressTimeout().toLong())
            }
            else -> {}
        }
        invalidate()
    }

    private fun move(pid: Int, x: Float, y: Float) {
        when (val g = grabs[pid] ?: return) {
            is Grab.OnKey -> {                                               // a glissando
                val k = keyAt(x, y)
                if (k != null && k.id != g.id) {
                    keyOn(k.id); keyOff(g.id)
                    grabs[pid] = Grab.OnKey(k.id)
                    invalidate()
                }
            }
            is Grab.OnKnob -> {
                val d = (x - g.x) + (g.y - y)                                // right or up: clockwise
                g.x = x; g.y = y
                if (g.knob.role == MASTER) {
                    masterLevel = (masterLevel + (d * 2.2f).roundToInt()).coerceIn(0, 1023)
                    g.knob.angle = -135f + 270f * masterLevel / 1023f
                    Native.master(masterLevel)
                    invalidate()
                } else {
                    g.acc += d
                    val det = (g.acc / DRAG_PER_DETENT).toInt()
                    if (det != 0) {
                        g.acc -= det * DRAG_PER_DETENT
                        Native.knob(g.knob.role, det)
                        g.knob.angle = (g.knob.angle + det * 15f) % 360f
                        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        invalidate()
                    }
                }
            }
            is Grab.Lcd -> {                                                 // a finger that wanders off is not a long press
                val dx = x - g.x; val dy = y - g.y
                if (dx * dx + dy * dy > 40f * 40f) { g.run?.let { removeCallbacks(it) }; g.run = null }
            }
            else -> {}
        }
    }

    private fun end(pid: Int) {
        when (val g = grabs.remove(pid) ?: return) {
            is Grab.OnKey -> keyOff(g.id)
            is Grab.OnBtn -> btnOff(g.label)
            is Grab.Lcd -> g.run?.let { removeCallbacks(it) }
            else -> {}
        }
        invalidate()
    }

    /** Lets go of everything (the app leaves the screen). */
    fun releaseAll() {
        grabs.keys.toList().forEach { end(it) }
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val i = e.actionIndex
                begin(e.getPointerId(i), vx(e.getX(i)), vy(e.getY(i)))
            }
            MotionEvent.ACTION_MOVE -> for (i in 0 until e.pointerCount) move(e.getPointerId(i), vx(e.getX(i)), vy(e.getY(i)))
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> end(e.getPointerId(e.actionIndex))
            MotionEvent.ACTION_CANCEL -> releaseAll()
        }
        return true
    }

    init {
        knobs[0].angle = -135f + 270f * masterLevel / 1023f
        isHapticFeedbackEnabled = true
    }

    private companion object {
        const val DRAG_PER_DETENT = 16f
    }
}
