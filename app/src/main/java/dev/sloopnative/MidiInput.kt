// SPDX-License-Identifier: GPL-3.0-only
package dev.sloopnative

import android.content.Context
import android.media.midi.MidiDevice
import android.media.midi.MidiDeviceInfo
import android.media.midi.MidiManager
import android.media.midi.MidiOutputPort
import android.media.midi.MidiReceiver
import android.os.Handler
import android.os.Looper

/**
 * Every MIDI device's output ports (USB keyboards and controllers, virtual devices of other apps)
 * into SLOOP's MIDI input (the parser of its MIDI IN jack). Devices that
 * come and go while the app runs are followed.
 */
class MidiInput(context: Context) {
    private val manager = context.getSystemService(Context.MIDI_SERVICE) as MidiManager?
    private val handler = Handler(Looper.getMainLooper())
    private val open = mutableMapOf<Int, Pair<MidiDevice, List<MidiOutputPort>>>()

    private val receiver = object : MidiReceiver() {
        override fun onSend(msg: ByteArray, offset: Int, count: Int, timestamp: Long) {
            Native.midi(msg, offset, count)
        }
    }

    private val callback = object : MidiManager.DeviceCallback() {
        override fun onDeviceAdded(info: MidiDeviceInfo) = openDevice(info)
        override fun onDeviceRemoved(info: MidiDeviceInfo) = closeDevice(info.id)
    }

    /** The names of the devices being listened to. */
    val devices: List<String>
        get() = open.values.map { (d, _) ->
            d.info.properties.getString(MidiDeviceInfo.PROPERTY_NAME) ?: "MIDI device ${d.info.id}"
        }

    fun start() {
        val m = manager ?: return
        @Suppress("DEPRECATION") // (getDevicesForTransport is API 33)
        m.devices.forEach { openDevice(it) }
        @Suppress("DEPRECATION")
        m.registerDeviceCallback(callback, handler)
    }

    fun stop() {
        manager?.unregisterDeviceCallback(callback)
        open.keys.toList().forEach { closeDevice(it) }
    }

    private fun openDevice(info: MidiDeviceInfo) {
        val m = manager ?: return
        if (info.outputPortCount == 0 || open.containsKey(info.id)) return
        m.openDevice(info, { device ->
            if (device == null) return@openDevice
            val ports = (0 until info.outputPortCount).mapNotNull { device.openOutputPort(it) }
            ports.forEach { it.connect(receiver) }
            open[info.id] = device to ports
        }, handler)
    }

    private fun closeDevice(id: Int) {
        val (device, ports) = open.remove(id) ?: return
        ports.forEach { runCatching { it.disconnect(receiver); it.close() } }
        runCatching { device.close() }
    }
}
