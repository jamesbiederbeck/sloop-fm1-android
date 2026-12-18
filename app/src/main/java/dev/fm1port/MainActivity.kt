package dev.fm1port

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.PopupMenu
import android.widget.TextView
import java.io.File
import java.security.MessageDigest

/**
 * The app: one screen with the emulated FM-1's panel, a menu button in the corner and an optional
 * status line. The firmware is SLOOP 2.8.5 as bundled, or any .fwsc package the user opens.
 */
class MainActivity : Activity() {
    private lateinit var panel: PanelView
    private lateinit var statusLine: TextView
    private lateinit var midi: MidiInput
    private val prefs by lazy { getSharedPreferences("fm1", Context.MODE_PRIVATE) }
    private val ui = Handler(Looper.getMainLooper())
    private var showStatus = false
    private var message: String? = null

    private val statusTick = object : Runnable {
        override fun run() {
            val s = Native.status()
            statusLine.text = listOfNotNull(message, if (showStatus || s.startsWith("Stopped")) s else null).joinToString("  |  ")
            statusLine.visibility = if (statusLine.text.isEmpty()) View.GONE else View.VISIBLE
            ui.postDelayed(this, 500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        panel = PanelView(this)
        statusLine = TextView(this).apply {
            setTextColor(Color.WHITE)
            setBackgroundColor(0x99000000.toInt())
            textSize = 12f
            setPadding(16, 6, 16, 6)
            visibility = View.GONE
        }
        val menuButton = TextView(this).apply {
            text = "\u22EE"
            textSize = 26f
            setTextColor(0xCCFFFFFF.toInt())
            setPadding(28, 8, 28, 8)
            contentDescription = "Menu"
            setOnClickListener { showMenu(it) }
        }
        val root = FrameLayout(this).apply {
            addView(panel, FrameLayout.LayoutParams(-1, -1))
            addView(statusLine, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))
            addView(menuButton, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END))
        }
        setContentView(root)
        showStatus = prefs.getBoolean("status", false)
        midi = MidiInput(this)
        boot()
        midi.start()
    }

    override fun onResume() {
        super.onResume()
        hideSystemBars()
        Native.pause(false)
        panel.resume()
        ui.post(statusTick)
    }

    override fun onPause() {
        super.onPause()
        panel.pause()
        ui.removeCallbacks(statusTick)
        Native.touch(Native.TOUCH_CANCEL, 0, 0f, 0f)
        Native.pause(true) // (and the flash is saved)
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

    // ---------------------------------------------------------------- the firmware

    private val bundled = "firmware/sloop-2.8.5.fwsc"
    private val userFirmware get() = File(filesDir, "firmware/current.fwsc")

    /** The firmware to run: the one the user opened last, else SLOOP as bundled. */
    private fun firmware(): Pair<String, ByteArray> {
        val f = userFirmware
        if (prefs.getBoolean("user_fw", false) && f.exists()) {
            return (prefs.getString("user_fw_name", null) ?: "your firmware") to f.readBytes()
        }
        return "SLOOP 2.8.5" to assets.open(bundled).use { it.readBytes() }
    }

    /** Each package keeps its own flash (its projects, presets and settings): one file per package. */
    private fun savePath(pkg: ByteArray): File {
        val id = MessageDigest.getInstance("SHA-256").digest(pkg).take(12).joinToString("") { "%02x".format(it) }
        return File(filesDir, "saves").apply { mkdirs() }.resolve("$id.flash")
    }

    private fun boot() {
        val (name, pkg) = firmware()
        val err = Native.start(pkg, savePath(pkg).path, prefs.getInt("latency_ms", 20), prefs.getInt("theme", 0))
        if (err != null) {
            AlertDialog.Builder(this)
                .setTitle("$name did not start")
                .setMessage(err)
                .setPositiveButton("Use SLOOP 2.8.5") { _, _ -> useBundled() }
                .setNegativeButton("Close", null)
                .show()
        } else {
            flash("$name")
        }
    }

    private fun useBundled() {
        prefs.edit().putBoolean("user_fw", false).apply()
        boot()
    }

    private fun flash(text: String) {
        message = text
        ui.postDelayed({ if (message == text) message = null }, 2500)
    }

    private val openFirmware = 1

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data
        if (requestCode != openFirmware || resultCode != RESULT_OK || uri == null) return
        try {
            val bytes = contentResolver.openInputStream(uri)!!.use { it.readBytes() }
            userFirmware.parentFile!!.mkdirs()
            userFirmware.writeBytes(bytes)
            prefs.edit().putBoolean("user_fw", true).putString("user_fw_name", displayName(uri)).apply()
            boot()
        } catch (e: Exception) {
            AlertDialog.Builder(this).setTitle("Could not open the file").setMessage(e.toString())
                .setPositiveButton("OK", null).show()
        }
    }

    private fun displayName(uri: Uri): String =
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        } ?: "your firmware"

    // ---------------------------------------------------------------- the menu

    private fun showMenu(anchor: View) {
        val menu = PopupMenu(this, anchor)
        val m = menu.menu
        m.add(0, 1, 0, "Open firmware (.fwsc)\u2026")
        m.add(0, 2, 0, "Use SLOOP 2.8.5 (bundled)")
        val themes = m.addSubMenu(0, 3, 0, "Panel theme")
        for (i in 0 until Native.themeCount()) themes.add(1, 100 + i, i, Native.themeName(i))
        val lat = m.addSubMenu(0, 4, 0, "Audio buffer")
        listOf(10, 20, 40, 80).forEach { lat.add(2, 200 + it, 0, "$it ms" + if (prefs.getInt("latency_ms", 20) == it) "  \u2713" else "") }
        m.add(0, 5, 0, if (showStatus) "Hide status line" else "Show status line")
        m.add(0, 6, 0, "MIDI devices")
        m.add(0, 7, 0, "Erase this firmware's saved flash\u2026")
        m.add(0, 8, 0, "About and licences")
        menu.setOnMenuItemClickListener { item ->
            when (val id = item.itemId) {
                1 -> startActivityForResult(
                    Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), openFirmware)
                2 -> useBundled()
                5 -> { showStatus = !showStatus; prefs.edit().putBoolean("status", showStatus).apply() }
                6 -> info("MIDI devices", midi.devices.joinToString("\n").ifEmpty {
                    "None connected. Plug in a USB MIDI keyboard or controller: it plays into the FM-1's MIDI IN jack." })
                7 -> confirmErase()
                8 -> about()
                in 100..199 -> { Native.setTheme(id - 100); prefs.edit().putInt("theme", id - 100).apply() }
                in 200..299 -> { prefs.edit().putInt("latency_ms", id - 200).apply(); boot() }
                else -> return@setOnMenuItemClickListener false
            }
            true
        }
        menu.show()
    }

    private fun confirmErase() {
        val (name, pkg) = firmware()
        AlertDialog.Builder(this)
            .setTitle("Erase the saved flash?")
            .setMessage("$name starts again as freshly installed: its saved projects, presets and settings in this app are deleted.")
            .setPositiveButton("Erase") { _, _ ->
                Native.stop()
                savePath(pkg).delete()
                boot()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun info(title: String, text: String) {
        AlertDialog.Builder(this).setTitle(title).setMessage(text).setPositiveButton("OK", null).show()
    }

    private fun about() {
        info("About", """
            An Android port of fm1-emu by Joakim Eriksson (MIT licence): the M-VAVE FM-1's two cores, screen, keys, knobs and audio, emulated, with hot code compiled to ARM64.
            https://github.com/joakimeriksson/fm1-emu

            Bundled firmware: SLOOP 2.8.5 by isod89, based on Felucca by Leo Kuroshita / Hügelton Instruments. GPL-3.0: you may get its complete source at https://github.com/isod89/sloop-fm1 (tag v2.8.5). Its licence text is in this app's assets (firmware/SLOOP-LICENSE-GPL-3.0.txt).

            Not affiliated with M-VAVE. FM-1 is M-VAVE's product name.

            Touch: tap keys and buttons (lower on a key is harder; slide across keys for a glissando), drag a knob up or right to turn it clockwise, drag MASTER up or down for volume.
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
}
