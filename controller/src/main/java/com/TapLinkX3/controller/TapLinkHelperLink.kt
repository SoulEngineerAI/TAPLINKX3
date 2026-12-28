package com.TapLinkX3.controller

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Link to the TapLink helper on the glasses. The helper keeps running after the RayNeo launcher
 * force-stops TapLink, so the phone can still ask it to open TapLink or wake the glasses, and it
 * reports whether the glasses' display is on.
 *
 * Bluetooth is the main path: the phone listens on its own RFCOMM service ([HELPER_UUID], separate
 * from TapLink's controller service) and the helper connects to it. If that link is down, the
 * request also goes over Wi-Fi (UDP [HELPER_UDP_PORT]) to the glasses' last known address.
 */
class TapLinkHelperLink(private val context: Context) {
    /** Called on the main thread. */
    var onConnectionChanged: ((Boolean) -> Unit)? = null

    /** Called on the main thread when the helper reports the glasses' display turning on or off. */
    var onDisplayStateChanged: (() -> Unit)? = null

    /** Whether the glasses' display is on, as last reported by the helper; null when unknown. */
    @Volatile var glassesDisplayOn: Boolean? = null
        private set

    private var adapter: BluetoothAdapter? = null
    @Volatile private var serverSocket: BluetoothServerSocket? = null
    @Volatile private var helperSocket: BluetoothSocket? = null
    private val running = AtomicBoolean(false)
    private val connected = AtomicBoolean(false)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val sendExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "TapLinkHelperSend").apply { isDaemon = true }
    }
    private val lock = Any()

    private val startRetry = Runnable { if (!running.get()) start() }

    fun isConnected(): Boolean = connected.get()

    /** Must be called on the main thread. Retries by itself while Bluetooth is off. */
    fun start() {
        mainHandler.removeCallbacks(startRetry)
        if (running.get()) return
        adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        if (adapter?.isEnabled != true || !hasPermission()) {
            mainHandler.postDelayed(startRetry, RETRY_DELAY_MS)
            return
        }
        running.set(true)
        Thread(::acceptLoop, "TapLinkHelperAccept").apply { isDaemon = true }.start()
    }

    fun stop() {
        mainHandler.removeCallbacks(startRetry)
        synchronized(lock) {
            running.set(false)
            closeQuietly(serverSocket)
            serverSocket = null
        }
        closeQuietly(helperSocket)
        helperSocket = null
        setConnected(false)
    }

    /**
     * Asks the helper to open TapLink. [wifiAddress] is the glasses' last known Wi-Fi address,
     * used when the Bluetooth link to the helper is down.
     */
    fun openTapLink(wifiAddress: InetAddress?) = sendToHelper(OPEN_MESSAGE, wifiAddress)

    /** Asks the helper to turn the glasses' display on. */
    fun wakeGlasses(wifiAddress: InetAddress?) = sendToHelper(WAKE_MESSAGE, wifiAddress)

    private fun sendToHelper(message: String, wifiAddress: InetAddress?) {
        sendExecutor.execute {
            val sentOverBluetooth =
                    helperSocket?.let { socket ->
                        try {
                            socket.outputStream.write((message + "\n").toByteArray(Charsets.UTF_8))
                            socket.outputStream.flush()
                            true
                        } catch (e: IOException) {
                            Log.d(TAG, "Bluetooth send to helper failed: ${e.message}")
                            false
                        }
                    } ?: false
            if (!sentOverBluetooth && wifiAddress != null) {
                try {
                    DatagramSocket().use { udp ->
                        val bytes = message.toByteArray(Charsets.UTF_8)
                        udp.send(DatagramPacket(bytes, bytes.size, wifiAddress, HELPER_UDP_PORT))
                    }
                } catch (e: Exception) {
                    Log.d(TAG, "Wi-Fi send to helper failed: ${e.message}")
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun acceptLoop() {
        while (running.get()) {
            val server = serverSocket ?: openServerSocket()
            if (server == null) {
                if (!sleepBeforeRetry()) break
                continue
            }
            try {
                val socket = server.accept() ?: continue
                closeQuietly(helperSocket)
                helperSocket = socket
                setConnected(true)
                Thread({ readUntilClosed(socket) }, "TapLinkHelperRead").apply {
                    isDaemon = true
                    start()
                }
            } catch (e: Exception) {
                if (!running.get()) break
                // The server socket dies when Bluetooth turns off; reopen it once it is back.
                closeQuietly(server)
                if (serverSocket === server) serverSocket = null
                if (!sleepBeforeRetry()) break
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun openServerSocket(): BluetoothServerSocket? {
        if (adapter?.isEnabled != true || !hasPermission()) return null
        return try {
            val opened =
                    adapter?.listenUsingRfcommWithServiceRecord(SERVICE_NAME, HELPER_UUID)
                            ?: return null
            synchronized(lock) {
                if (!running.get()) {
                    closeQuietly(opened)
                    return null
                }
                serverSocket = opened
            }
            opened
        } catch (e: Exception) {
            Log.d(TAG, "Opening helper server socket failed: ${e.message}")
            null
        }
    }

    // The helper reports display state; the read also detects when the link drops.
    private fun readUntilClosed(socket: BluetoothSocket) {
        try {
            socket.inputStream.bufferedReader().forEachLine { line ->
                if (line.contains("\"display\"")) {
                    glassesDisplayOn = line.contains("\"on\":true")
                    mainHandler.post { onDisplayStateChanged?.invoke() }
                }
            }
        } catch (_: IOException) {
        } finally {
            if (helperSocket === socket) {
                helperSocket = null
                glassesDisplayOn = null
                closeQuietly(socket)
                setConnected(false)
            }
        }
    }

    private fun setConnected(value: Boolean) {
        if (connected.getAndSet(value) != value) {
            mainHandler.post { onConnectionChanged?.invoke(value) }
        }
    }

    private fun hasPermission(): Boolean {
        // BLUETOOTH_CONNECT exists from Android 12; before that the install-time permission holds.
        val permission =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Manifest.permission.BLUETOOTH_CONNECT
                else Manifest.permission.BLUETOOTH
        return ContextCompat.checkSelfPermission(context, permission) ==
                PackageManager.PERMISSION_GRANTED
    }

    private fun sleepBeforeRetry(): Boolean =
            try {
                Thread.sleep(RETRY_DELAY_MS)
                true
            } catch (_: InterruptedException) {
                false
            }

    private fun closeQuietly(closeable: java.io.Closeable?) {
        try {
            closeable?.close()
        } catch (_: IOException) {}
    }

    companion object {
        private const val TAG = "TapLinkHelperLink"
        private const val SERVICE_NAME = "TapLinkHelper"
        private const val RETRY_DELAY_MS = 3000L
        private const val OPEN_MESSAGE = """{"type":"openTapLink"}"""
        private const val WAKE_MESSAGE = """{"type":"wake"}"""

        /** Must match the helper app. */
        val HELPER_UUID: UUID = UUID.fromString("6f6a3a52-2b1e-4c55-9a51-7461704c6b48")
        const val HELPER_UDP_PORT = 37695
    }
}
