// SPDX-License-Identifier: GPL-3.0-only
package dev.sloopnative

import java.nio.ByteBuffer

/** SLOOP's firmware, compiled for this phone (app/src/main/cpp). Every call is safe from the UI thread. */
object Native {
    init { System.loadLibrary("sloop") }

    /** Starts the firmware and its audio; null, or a warning to show. The flash file holds the projects. */
    @JvmStatic external fun start(flashPath: String, bufferMs: Int): String?
    @JvmStatic external fun stop()
    @JvmStatic external fun setPaused(paused: Boolean)
    @JvmStatic external fun setBufferMs(ms: Int)
    /** The working project and the settings into the flash file now. */
    @JvmStatic external fun flush()

    /** A library preset into a user slot (-1: the first free one). The slot, or <0: -1 none free, -2 bad, -3 flash, -4 no answer. */
    @JvmStatic external fun importPreset(slot: Int, engine: Int, name: String, params: ShortArray, notes: ByteArray?, flags: ByteArray?): Int

    /** A key, 0 = F3 .. 26 = G5. */
    @JvmStatic external fun key(key: Int, down: Boolean)
    /** A button by its label ([Btn]). */
    @JvmStatic external fun button(label: Int, down: Boolean)
    /** Detents of a knob ([Enc]), + = clockwise. */
    @JvmStatic external fun knob(role: Int, detents: Int)
    /** The MASTER pot, 0..1023. */
    @JvmStatic external fun master(level: Int)
    @JvmStatic external fun midi(data: ByteArray, offset: Int, count: Int)

    /** The screen (240 x 240 RGB565) into [dst] if its revision is not [have]; returns the revision. */
    @JvmStatic external fun screen(dst: ByteBuffer, have: Int): Int
    /** The light of each id (0..13 buttons by matrix id, 14..40 keys): 0 off, 1 backlight, 2 glow, 3 lit. */
    @JvmStatic external fun leds(out: ByteArray)
    /** The matrix id of a button label (its index in [leds]). */
    @JvmStatic external fun buttonId(label: Int): Int
    @JvmStatic external fun status(): String

    /** Button labels (the firmware's panel.c B_*). */
    object Btn {
        const val FX = 0; const val SEL = 1; const val ENV = 2; const val LFO = 3; const val EDIT = 4; const val GLO = 5
        const val HOME = 6; const val SAVE = 7; const val ARP = 8; const val SEQ = 9; const val PLAY = 10; const val REC = 11
        const val OCT_DOWN = 12; const val OCT_UP = 13
    }

    /** Knob roles (panel.c EN_*). */
    object Enc {
        const val SELECT = 0; const val ALGORITHM = 1; const val PRESETS = 2
        const val K1 = 3; const val K2 = 4; const val K3 = 5; const val K4 = 6
    }
}
