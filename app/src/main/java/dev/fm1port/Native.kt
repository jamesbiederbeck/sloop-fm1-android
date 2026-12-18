package dev.fm1port

import java.nio.ByteBuffer

/** The Rust library (native/src/jni_api.rs): one emulated FM-1 at a time. */
object Native {
    init {
        System.loadLibrary("fm1android")
    }

    /** Boots a firmware package (.fwsc). Returns null, or why it did not start. */
    @JvmStatic external fun start(pkg: ByteArray, savePath: String?, latencyMs: Int, theme: Int): String?
    @JvmStatic external fun stop()
    @JvmStatic external fun pause(on: Boolean)
    @JvmStatic external fun save()

    /** A pointer in panel coordinates: [TOUCH_DOWN], [TOUCH_MOVE], [TOUCH_UP] or [TOUCH_CANCEL]. */
    @JvmStatic external fun touch(action: Int, pointerId: Int, x: Float, y: Float)
    @JvmStatic external fun midi(data: ByteArray, offset: Int, count: Int)

    /** Draws the panel into [buf] (width * height * 4 RGBA bytes); false when nothing changed. */
    @JvmStatic external fun draw(buf: ByteBuffer): Boolean
    @JvmStatic external fun status(): String
    @JvmStatic external fun setTheme(i: Int)
    @JvmStatic external fun themeCount(): Int
    @JvmStatic external fun themeName(i: Int): String
    @JvmStatic external fun panelWidth(): Int
    @JvmStatic external fun panelHeight(): Int

    const val TOUCH_DOWN = 0
    const val TOUCH_MOVE = 1
    const val TOUCH_UP = 2
    const val TOUCH_CANCEL = 3
}
