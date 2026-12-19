// SPDX-License-Identifier: GPL-3.0-only
package dev.sloopnative

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.PopupMenu
import java.io.File

/**
 * The app: SLOOP's synth, sequencer and screens compiled for the phone (no emulation), behind a drawn
 * FM-1 panel. Projects, presets and settings live in one file laid out like the FM-1's flash.
 */
class MainActivity : Activity() {
    private lateinit var panel: PanelView
    private lateinit var midi: MidiInput
    private val prefs by lazy { getSharedPreferences("sloop", Context.MODE_PRIVATE) }
    private val ui = Handler(Looper.getMainLooper())
    private var showStatus = false
    private var message: String? = null

    private val flashFile get() = File(filesDir, "sloop-flash.bin")

    private val statusTick = object : Runnable {
        override fun run() {
            panel.status = listOfNotNull(message, if (showStatus) Native.status() else null)
                .joinToString("  |  ").ifEmpty { null }
            ui.postDelayed(this, 500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        panel = PanelView(this)
        panel.onMenu = { showMenu(panel) }
        setContentView(panel)
        showStatus = prefs.getBoolean("status", false)
        Native.start(flashFile.path, prefs.getInt("buffer_ms", 20))?.let { say(it) }
        midi = MidiInput(this)
        midi.start()
    }

    override fun onResume() {
        super.onResume()
        hideSystemBars()
        Native.setPaused(false)
        panel.startFrames()
        ui.post(statusTick)
    }

    override fun onPause() {
        super.onPause()
        panel.releaseAll()
        panel.stopFrames()
        ui.removeCallbacks(statusTick)
        Native.setPaused(true)          // (the audio stops and the working project is saved)
    }

    override fun onDestroy() {
        midi.stop()
        if (isFinishing) Native.stop()
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    private fun say(text: String) {
        message = text
        ui.postDelayed({ if (message == text) message = null }, 4000)
    }

    // ---------------------------------------------------------------- the menu

    private fun showMenu(anchor: View) {
        val menu = PopupMenu(this, anchor, android.view.Gravity.END)
        val m = menu.menu
        val buf = m.addSubMenu(0, 1, 0, "Audio buffer")
        listOf(5, 10, 20, 40, 80).forEach {
            buf.add(1, 100 + it, 0, "$it ms" + if (prefs.getInt("buffer_ms", 20) == it) "  \u2713" else "")
        }
        m.add(0, 2, 0, if (showStatus) "Hide status line" else "Show status line")
        m.add(0, 3, 0, "MIDI devices")
        m.add(0, 4, 0, "Back up projects\u2026")
        m.add(0, 5, 0, "Restore projects from a backup\u2026")
        m.add(0, 6, 0, "Erase everything and start fresh\u2026")
        m.add(0, 8, 0, "Import presets (library JSON)\u2026")
        m.add(0, 7, 0, "About and licences")
        menu.setOnMenuItemClickListener { item ->
            when (val id = item.itemId) {
                2 -> { showStatus = !showStatus; prefs.edit().putBoolean("status", showStatus).apply() }
                3 -> info("MIDI devices", midi.devices.joinToString("\n").ifEmpty {
                    "None connected. Plug in a USB MIDI keyboard or controller: it plays into SLOOP's MIDI input." })
                4 -> backup()
                5 -> startActivityForResult(
                    Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), REQ_RESTORE)
                6 -> confirmErase()
                8 -> startActivityForResult(
                    Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), REQ_IMPORT)
                7 -> about()
                in 100..199 -> {
                    prefs.edit().putInt("buffer_ms", id - 100).apply()
                    Native.setBufferMs(id - 100)
                    say("Audio buffer ${id - 100} ms")
                }
                else -> return@setOnMenuItemClickListener false
            }
            true
        }
        menu.show()
    }

    // ---------------------------------------------------------------- backup and restore

    private fun backup() {
        Native.flush()
        ui.postDelayed({
            startActivityForResult(
                Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("application/octet-stream").putExtra(Intent.EXTRA_TITLE, "sloop-backup.bin"),
                REQ_BACKUP)
        }, 300)                                           // (the flush runs on the audio thread)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data
        if (resultCode != RESULT_OK || uri == null) return
        try {
            when (requestCode) {
                REQ_BACKUP -> {
                    contentResolver.openOutputStream(uri, "wt")!!.use { out -> flashFile.inputStream().use { it.copyTo(out) } }
                    say("Backed up")
                }
                REQ_IMPORT -> {
                    val r = LibraryImport.import(contentResolver.openInputStream(uri)!!.use { String(it.readBytes(), Charsets.UTF_8) })
                    info("Presets imported", "${r.imported} into the user presets (SAVE > USER)." +
                        if (r.skipped > 0) "\n${r.skipped} not imported: ${r.firstError}." else "")
                }
                REQ_RESTORE -> {
                    val bytes = contentResolver.openInputStream(uri)!!.use { it.readBytes() }
                    require(bytes.size == FLASH_SIZE) { "This is not a SLOOP backup from this app (it should be exactly 1 MiB)." }
                    AlertDialog.Builder(this)
                        .setTitle("Restore this backup?")
                        .setMessage("The projects, presets and settings in the app now are replaced by the backup's. SLOOP restarts.")
                        .setPositiveButton("Restore") { _, _ -> restart { flashFile.writeBytes(bytes) } }
                        .setNegativeButton("Cancel", null)
                        .show()
                }
            }
        } catch (e: Exception) {
            info("That did not work", e.message ?: e.toString())
        }
    }

    private fun confirmErase() {
        AlertDialog.Builder(this)
            .setTitle("Erase everything?")
            .setMessage("SLOOP starts again as freshly installed: every saved project, preset and setting in this app is deleted. Back up first if you may want them.")
            .setPositiveButton("Erase") { _, _ -> restart { flashFile.delete() } }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** Stops SLOOP (which saves), changes the flash file, and starts the app again in a new process. */
    private fun restart(change: () -> Unit) {
        Native.stop()
        change()
        val intent = packageManager.getLaunchIntentForPackage(packageName)!!
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        startActivity(intent)
        finishAffinity()
        Runtime.getRuntime().exit(0)
    }

    private fun info(title: String, text: String) {
        AlertDialog.Builder(this).setTitle(title).setMessage(text).setPositiveButton("OK", null).show()
    }

    private fun about() {
        info("About", """
            SLOOP 2.8.5 by isod89, based on Felucca by Leo Kuroshita / H\u00fcgelton Instruments, compiled to run on this phone: the same synth engines, sequencer and screens as on the FM-1, with no emulation.

            GPL-3.0. Source: https://github.com/jamesbiederbeck/sloop-fm1-android (this app) and https://github.com/isod89/sloop-fm1 (SLOOP). The FM operator code is derived from MSFA (Apache-2.0).

            Not affiliated with M-VAVE. FM-1 is M-VAVE's product name.

            Touch: tap keys and buttons, hold a button and play keys or turn knobs, slide across keys for a glissando, drag a knob up or right to turn it clockwise, drag MASTER for volume.
        """.trimIndent())
    }

    // ---------------------------------------------------------------- full screen

    private fun hideSystemBars() {
        if (Build.VERSION.SDK_INT >= 30) {
            window.insetsController?.let {
                it.hide(WindowInsets.Type.systemBars())
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION)
        }
    }

    private companion object {
        const val REQ_BACKUP = 1
        const val REQ_RESTORE = 2
        const val REQ_IMPORT = 3
        const val FLASH_SIZE = 1 shl 20
    }
}
