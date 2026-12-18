package dev.fm1port

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.Choreographer
import android.view.MotionEvent
import android.view.View
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The emulated front panel, scaled to fit the view. The Rust side draws it (upstream's panel code)
 * into a direct buffer at each vsync when something changed, and takes the pointers in panel
 * coordinates.
 */
class PanelView(context: Context) : View(context), Choreographer.FrameCallback {
    private val pw = Native.panelWidth()
    private val ph = Native.panelHeight()
    private val pixels: ByteBuffer = ByteBuffer.allocateDirect(pw * ph * 4).order(ByteOrder.nativeOrder())
    private val bitmap: Bitmap = Bitmap.createBitmap(pw, ph, Bitmap.Config.ARGB_8888)
    private val dst = RectF()
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private var scale = 1f
    private var running = false

    init {
        setBackgroundColor(Color.BLACK)
        isHapticFeedbackEnabled = false
    }

    fun resume() {
        if (!running) {
            running = true
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    fun pause() {
        running = false
        Choreographer.getInstance().removeFrameCallback(this)
    }

    override fun doFrame(frameTimeNanos: Long) {
        if (!running) return
        if (Native.draw(pixels)) {
            pixels.rewind()
            bitmap.copyPixelsFromBuffer(pixels)
            pixels.rewind()
            invalidate()
        }
        Choreographer.getInstance().postFrameCallback(this)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        scale = minOf(w.toFloat() / pw, h.toFloat() / ph)
        val dw = pw * scale
        val dh = ph * scale
        dst.set((w - dw) / 2, (h - dh) / 2, (w + dw) / 2, (h + dh) / 2)
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawBitmap(bitmap, null, dst, paint)
    }

    private fun send(action: Int, ev: MotionEvent, index: Int) {
        val x = (ev.getX(index) - dst.left) / scale
        val y = (ev.getY(index) - dst.top) / scale
        Native.touch(action, ev.getPointerId(index), x, y)
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> send(Native.TOUCH_DOWN, ev, ev.actionIndex)
            MotionEvent.ACTION_MOVE -> for (i in 0 until ev.pointerCount) send(Native.TOUCH_MOVE, ev, i)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> send(Native.TOUCH_UP, ev, ev.actionIndex)
            MotionEvent.ACTION_CANCEL -> Native.touch(Native.TOUCH_CANCEL, 0, 0f, 0f)
        }
        return true
    }
}
