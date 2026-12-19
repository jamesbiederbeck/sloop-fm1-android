// SPDX-License-Identifier: GPL-3.0-only
package dev.sloopnative

import org.json.JSONObject

/** Imports a "felucca-library" JSON (kind "library": patches with engine, name, params and an optional pattern) into the user presets. */
object LibraryImport {
    class Result(val imported: Int, val skipped: Int, val firstError: String?)

    fun import(text: String): Result {
        val root = JSONObject(text)
        require(root.optString("format") == "felucca-library") { "Not a felucca-library file." }
        val patches = root.getJSONArray("patches")
        var ok = 0; var bad = 0; var err: String? = null
        for (i in 0 until patches.length()) {
            val p = patches.getJSONObject(i)
            val name = p.optString("name", "IMPORT")
            val pa = p.getJSONArray("params")
            val params = ShortArray(pa.length()) { pa.getInt(it).coerceIn(-8192, 8191).toShort() }
            var notes: ByteArray? = null; var flags: ByteArray? = null
            val pat = p.optJSONObject("pattern")
            if (pat != null) {                                  // {"notes":[16], "flags":[16]}, when the exporter has one
                val n = pat.optJSONArray("notes"); val f = pat.optJSONArray("flags")
                if (n != null && n.length() >= 16) {
                    notes = ByteArray(16) { n.getInt(it).toByte() }
                    flags = ByteArray(16) { if (f != null && it < f.length()) f.getInt(it).toByte() else 0 }
                }
            }
            val rc = Native.importPreset(-1, p.getInt("engine"), name, params, notes, flags)
            if (rc >= 0) ok++ else {
                bad++
                if (err == null) err = when (rc) { -1 -> "all 32 user slots are full"; -3 -> "the flash did not take it"; -4 -> "the audio engine is not running"; else -> "\"$name\" is not a valid preset" }
            }
            if (rc == -1) { bad += patches.length() - i - 1; break }
        }
        return Result(ok, bad, err)
    }
}
