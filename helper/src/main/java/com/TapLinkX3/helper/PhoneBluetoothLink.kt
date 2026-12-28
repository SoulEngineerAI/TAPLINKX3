package com.TapLinkX3.helper

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Keeps a Bluetooth link to the TapLink controller app on the phone, on the phone's helper
 * service ([HELPER_UUID], separate from TapLink's own controller link), and calls [onOpenTapLink]
 * when the phone asks. Reconnects by itself, backing off while the phone is not reachable.
 */
class PhoneBluetoothLink(
        private val context: Context,
        private val isDisplayOn: () -> Boolean,
        private val onOpenTapLink: (source: String) -> Unit,
        private val onWake: (source: String) -> Unit
) {
    private val running = AtomicBoolean(false)
    @Volatile private var socket: BluetoothSocket? = null
    private var thread: Thread? = null
    private val prefs = context.getSharedPreferences("phone_link", Context.MODE_PRIVATE)

    fun start() {
        if (!running.compareAndSet(false, true)) return
        thread = Thread(::run, "TapLinkHelperBluetooth").apply {
            isDaemon = true
            start()
        }
    }

    /** Tells the phone whether the glasses' display is on, so its button can offer to wake them. */
    fun sendDisplayState(on: Boolean) {
        val target = socket ?: return
        try {
            synchronized(this) {
                target.outputStream.write(displayStateLine(on))
                target.outputStream.flush()
            }
        } catch (_: IOException) {}
    }

    fun stop() {
        running.set(false)
        try {
            socket?.close()
        } catch (_: IOException) {}
        thread?.interrupt()
    }

    private fun run() {
        var backoffMs = MIN_BACKOFF_MS
        while (running.get()) {
            val adapter =
                    (context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
            if (adapter?.isEnabled != true || !hasPermission()) {
                if (!sleep(MIN_BACKOFF_MS)) return
                continue
            }
            var connectedThisRound = false
            for (device in candidates(adapter.bondedDevices.orEmpty())) {
                if (!running.get()) return
                if (connectAndServe(device, adapter)) {
                    connectedThisRound = true
                    break
                }
            }
            backoffMs = if (connectedThisRound) MIN_BACKOFF_MS else minOf(backoffMs * 2, MAX_BACKOFF_MS)
            if (!sleep(if (connectedThisRound) MIN_BACKOFF_MS else backoffMs)) return
        }
    }

    /** Returns true if it connected (and has now disconnected again). */
    @SuppressLint("MissingPermission")
    private fun connectAndServe(device: BluetoothDevice, adapter: android.bluetooth.BluetoothAdapter): Boolean {
        val btSocket =
                try {
                    device.createRfcommSocketToServiceRecord(HELPER_UUID)
                } catch (e: Exception) {
                    return false
                }
        socket = btSocket
        try {
            try {
                adapter.cancelDiscovery()
            } catch (_: SecurityException) {}
            btSocket.connect()
        } catch (e: Exception) {
            closeQuietly(btSocket)
            socket = null
            return false
        }
        prefs.edit().putString(KEY_PHONE_ADDRESS, device.address).apply()
        Log.i(TAG, "Connected to the phone over Bluetooth")
        sendDisplayState(isDisplayOn())
        try {
            btSocket.inputStream.bufferedReader().use { reader ->
                while (running.get()) {
                    val line = reader.readLine() ?: break
                    when {
                        line.contains("\"openTapLink\"") -> onOpenTapLink("bluetooth")
                        line.contains("\"wake\"") -> onWake("bluetooth")
                    }
                }
            }
        } catch (_: IOException) {
        } finally {
            closeQuietly(btSocket)
            socket = null
            Log.i(TAG, "Bluetooth link to the phone closed")
        }
        return true
    }

    /** The phone that worked last time first, then other phones, then anything else paired. */
    @SuppressLint("MissingPermission")
    private fun candidates(bonded: Set<BluetoothDevice>): List<BluetoothDevice> {
        val saved = prefs.getString(KEY_PHONE_ADDRESS, null)
        val phones =
                bonded.filter {
                    it.bluetoothClass?.majorDeviceClass == BluetoothClass.Device.Major.PHONE
                }
        val ordered = (bonded.filter { it.address == saved } + phones).distinct()
        return ordered.ifEmpty { bonded.toList() }
    }

    private fun hasPermission(): Boolean {
        val permission =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Manifest.permission.BLUETOOTH_CONNECT
                else Manifest.permission.BLUETOOTH
        return ContextCompat.checkSelfPermission(context, permission) ==
                PackageManager.PERMISSION_GRANTED
    }

    private fun sleep(ms: Long): Boolean =
            try {
                Thread.sleep(ms)
                true
            } catch (_: InterruptedException) {
                false
            }

    private fun closeQuietly(s: BluetoothSocket?) {
        try {
            s?.close()
        } catch (_: IOException) {}
    }

    companion object {
        private const val TAG = HelperService.TAG
        private const val KEY_PHONE_ADDRESS = "phone_address"
        private const val MIN_BACKOFF_MS = 5_000L
        private const val MAX_BACKOFF_MS = 30_000L

        private fun displayStateLine(on: Boolean) =
                ("{\"type\":\"display\",\"on\":$on}\n").toByteArray(Charsets.UTF_8)

        /** Must match the controller app (TapLinkHelperLink.HELPER_UUID). */
        val HELPER_UUID: UUID = UUID.fromString("6f6a3a52-2b1e-4c55-9a51-7461704c6b48")
    }
}
