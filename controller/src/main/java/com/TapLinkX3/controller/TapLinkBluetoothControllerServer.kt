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
import androidx.core.app.ActivityCompat
import android.util.Log
import java.io.IOException
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject

class TapLinkBluetoothControllerServer(private val context: Context) {
    var onConnectionChanged: ((Boolean) -> Unit)? = null
    var onStatusChanged: ((String) -> Unit)? = null
    var onKeyboardVisibilityRequested: ((Boolean) -> Unit)? = null
    var onGroqApiKeyReceived: ((String) -> Unit)? = null
    var onModeRequested: ((ControllerMode) -> Unit)? = null

    private var bluetoothAdapter: BluetoothAdapter? = null
    private var serverSocket: BluetoothServerSocket? = null
    private var clientSocket: BluetoothSocket? = null
    private var outputStream: OutputStream? = null
    private var acceptThread: Thread? = null
    private var readerThread: Thread? = null
    private val isRunning = AtomicBoolean(false)
    private val isConnected = AtomicBoolean(false)
    private val networkTransport = TapLinkNetworkControllerTransport()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val serverSocketLock = Any()

    // True from start() until stop(). While true and the server could not start (Bluetooth off
    // or permission not granted yet), start() is retried so the link comes up on its own.
    private val startWanted = AtomicBoolean(false)
    private val startRetry = Runnable {
        if (startWanted.get() && !isRunning.get()) start()
    }

    /** Must be called on the main thread. */
    fun start(): Boolean {
        startWanted.set(true)
        mainHandler.removeCallbacks(startRetry)
        if (isRunning.get()) return true
        networkTransport.start()

        val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        bluetoothAdapter = bluetoothManager.adapter
        if (bluetoothAdapter == null) {
            onStatusChanged?.invoke("Bluetooth is not available on this device.")
            return false
        }
        if (bluetoothAdapter?.isEnabled != true) {
            onStatusChanged?.invoke("Turn on Bluetooth — the controller will connect automatically.")
            mainHandler.postDelayed(startRetry, START_RETRY_DELAY_MS)
            return false
        }
        if (!hasPermission()) {
            onStatusChanged?.invoke("Bluetooth permission is required.")
            mainHandler.postDelayed(startRetry, START_RETRY_DELAY_MS)
            return false
        }

        return startServer()
    }

    fun stop() {
        startWanted.set(false)
        mainHandler.removeCallbacks(startRetry)
        synchronized(serverSocketLock) {
            isRunning.set(false)
            try {
                serverSocket?.close()
            } catch (_: IOException) {}
            serverSocket = null
        }
        isConnected.set(false)
        try {
            clientSocket?.close()
        } catch (_: IOException) {}
        clientSocket = null
        outputStream = null
        acceptThread?.interrupt()
        acceptThread = null
        networkTransport.stop()
        onConnectionChanged?.invoke(false)
    }

    fun isConnected(): Boolean = isConnected.get()

    fun isKeyboardUdpAvailable(): Boolean = networkTransport.isReachable()

    fun lastGlassesAddress(): java.net.InetAddress? = networkTransport.lastGlassesAddress()

    /** TapLink is running and answering over Wi-Fi, even if Bluetooth is down. */
    fun isTapLinkAnsweringOverWifi(): Boolean =
            networkTransport.heardFromGlassesWithin(WIFI_ALIVE_WINDOW_MS)

    fun setMode(mode: ControllerMode) {
        send(JSONObject().put("type", "mode").put("mode", mode.wireName))
    }

    fun sendAirMouseRay(x: Float, y: Float, select: Boolean) {
        // Use raw string for high-frequency sensor events to avoid JSONObject overhead
        val cx = x.coerceIn(0f, 1f)
        val cy = y.coerceIn(0f, 1f)
        val data = """{"type":"airMouse","x":$cx,"y":$cy,"select":$select}"""
        if (!networkTransport.sendLatest(data)) {
            sendRaw(data)
        }
    }

    fun sendTrackpadDelta(
            dx: Float,
            dy: Float,
            pointerCount: Int = 1,
            action: TrackpadAction = TrackpadAction.MOVE
    ) {
        // Use raw string for high-frequency touch events to avoid JSONObject overhead
        val data =
                """{"type":"trackpad","action":"${action.wireName}","dx":$dx,"dy":$dy,"pointerCount":${pointerCount.coerceAtLeast(1)}}"""
        if (!networkTransport.send(data)) {
            sendRaw(data)
        }
    }

    fun sendTrackpadGesture(action: TrackpadAction, pointerCount: Int = 1) {
        sendTrackpadDelta(0f, 0f, pointerCount, action)
    }

    fun sendScroll(dx: Float, dy: Float) {
        val data = """{"type":"scroll","dx":$dx,"dy":$dy}"""
        if (!networkTransport.send(data)) {
            sendRaw(data)
        }
    }

    /**
     * Bluetooth is the primary link for taps: it is ordered and does not depend on Wi-Fi. When
     * Bluetooth is not connected, the tap goes over reliable UDP (acked and retried); if UDP gets
     * no ack it falls back to Bluetooth with the same messageId, which the glasses dedupe.
     */
    fun sendTap() {
        val data = """{"type":"tap"}"""
        if (isConnected.get()) {
            sendRaw(data)
            return
        }
        // Bluetooth is down, so UDP is the only link: send even if no ack arrived recently.
        networkTransport.sendReliable(data, requireRecentAck = false) { reliableData ->
            writeRawToOutput(reliableData)
        }
    }

    fun sendKey(key: String) {
        val data = JSONObject().put("type", "key").put("key", key).toString()
        // With Bluetooth up, a stale UDP link falls straight back to Bluetooth (fast). With
        // Bluetooth down, UDP is the only link, so try it even if no ack arrived recently.
        val queuedReliable =
                networkTransport.sendReliable(data, requireRecentAck = isConnected.get()) { reliableData ->
                    writeRawToOutput(reliableData)
                }
        if (!queuedReliable) {
            sendRaw(data)
        }
    }

    fun sendGroqApiKey(key: String) {
        send(JSONObject().put("type", "groqApiKey").put("key", key))
    }

    fun sendAiPrompt(prompt: String) {
        send(JSONObject().put("type", "aiPrompt").put("prompt", prompt))
    }

    fun sendTouch(action: TouchAction, x: Float, y: Float) {
        send(
                JSONObject()
                        .put("type", "touch")
                        .put("action", action.wireName)
                        .put("x", x.coerceIn(0f, 1f).toDouble())
                        .put("y", y.coerceIn(0f, 1f).toDouble())
        )
    }

    @SuppressLint("MissingPermission")
    private fun startServer(): Boolean {
        return try {
            Log.d(TAG, "Creating RFCOMM server socket with UUID=$SPP_UUID")
            serverSocket = bluetoothAdapter?.listenUsingRfcommWithServiceRecord(SERVICE_NAME, SPP_UUID)
            isRunning.set(true)
            acceptThread =
                    Thread({ acceptConnections() }, "TapLinkControllerAccept").apply {
                        isDaemon = true
                        start()
                    }
            Log.d(TAG, "Server started, waiting for glasses to connect...")
            onStatusChanged?.invoke("Waiting for TapLink glasses...")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start Bluetooth server: ${e.message}")
            onStatusChanged?.invoke("Failed to start Bluetooth server: ${e.message}")
            false
        }
    }

    private fun acceptConnections() {
        while (isRunning.get()) {
            // The server socket dies when Bluetooth is turned off; reopen it once Bluetooth is
            // usable again instead of spinning on a closed socket.
            val server = serverSocket ?: reopenServerSocket()
            if (server == null) {
                if (!sleepBeforeServerRetry()) break
                continue
            }
            try {
                Log.d(TAG, "Waiting for accept()...")
                val socket = server.accept() ?: continue
                try { Log.d(TAG, "Connection accepted from ${socket.remoteDevice?.name ?: "unknown"}") } catch (e: SecurityException) { Log.d(TAG, "Connection accepted, but missing permission to get device name.") }

                // Close old connection and wait for its reader to exit
                readerThread?.let { oldReader ->
                    try { clientSocket?.close() } catch (_: IOException) {}
                    oldReader.interrupt()
                    try { oldReader.join(500) } catch (_: InterruptedException) {}
                }

                clientSocket = socket
                outputStream = socket.outputStream
                isConnected.set(true)
                onConnectionChanged?.invoke(true)
                onStatusChanged?.invoke("Connected to TapLink glasses")
                readerThread = Thread({ readMessages(socket) }, "TapLinkControllerReader").apply {
                    isDaemon = true
                    start()
                }
            } catch (e: Exception) {
                if (!isRunning.get()) break
                Log.e(TAG, "Accept failed: ${e.message} — reopening server socket")
                try {
                    server.close()
                } catch (_: IOException) {}
                if (serverSocket === server) serverSocket = null
                onStatusChanged?.invoke("Bluetooth unavailable — will reconnect automatically.")
                if (!sleepBeforeServerRetry()) break
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun reopenServerSocket(): BluetoothServerSocket? {
        if (bluetoothAdapter?.isEnabled != true || !hasPermission()) return null
        return try {
            val reopened =
                    bluetoothAdapter?.listenUsingRfcommWithServiceRecord(SERVICE_NAME, SPP_UUID)
                            ?: return null
            synchronized(serverSocketLock) {
                if (!isRunning.get()) {
                    // stop() ran while this was opening; do not leave a socket holding the service.
                    try {
                        reopened.close()
                    } catch (_: IOException) {}
                    return null
                }
                serverSocket = reopened
            }
            reopened.also {
                Log.d(TAG, "Bluetooth server socket reopened")
                if (!isConnected.get()) {
                    onStatusChanged?.invoke("Waiting for TapLink glasses...")
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Reopening Bluetooth server socket failed: ${e.message}")
            null
        }
    }

    /** Returns false if the accept thread was interrupted (server stopping). */
    private fun sleepBeforeServerRetry(): Boolean =
            try {
                Thread.sleep(SERVER_RETRY_DELAY_MS)
                true
            } catch (_: InterruptedException) {
                false
            }

    private fun handleDisconnect(socket: BluetoothSocket) {
        if (clientSocket != socket) return
        isConnected.set(false)
        outputStream = null
        try {
            clientSocket?.close()
        } catch (_: IOException) {}
        clientSocket = null
        onConnectionChanged?.invoke(false)
        if (isRunning.get()) {
            onStatusChanged?.invoke("Waiting for TapLink glasses...")
        }
    }

    private fun readMessages(socket: BluetoothSocket) {
        // readLine() throws when the link drops (glasses out of range, Bluetooth turned off).
        // This runs on its own thread, so an uncaught exception would crash the whole app.
        try {
            readMessagesUntilClosed(socket)
        } catch (e: Exception) {
            Log.d(TAG, "Bluetooth read ended: ${e.javaClass.simpleName}: ${e.message}")
        } finally {
            Log.d(TAG, "readMessages loop ended — glasses disconnected")
            handleDisconnect(socket)
        }
    }

    private fun readMessagesUntilClosed(socket: BluetoothSocket) {
        Log.d(TAG, "Sending hello message to glasses")
        send(JSONObject().put("type", "hello").put("name", "TapLink Controller"))
        val reader = BufferedReader(InputStreamReader(socket.inputStream))
        while (isRunning.get() && socket.isConnected) {
            val line = reader.readLine() ?: break
            val json =
                    try {
                        JSONObject(line)
                    } catch (_: Exception) {
                        continue
                    }
            if (json.optString("type") == "keyboard") {
                onKeyboardVisibilityRequested?.invoke(json.optBoolean("visible", false))
            } else if (json.optString("type") == "groqApiKey") {
                onGroqApiKeyReceived?.invoke(json.optString("key"))
            } else if (json.optString("type") == "mode") {
                val modeStr = json.optString("mode")
                val parsedMode = when (modeStr) {
                    "airMouse" -> ControllerMode.AIR_MOUSE
                    "meta" -> ControllerMode.META
                    else -> ControllerMode.TRACKPAD
                }
                onModeRequested?.invoke(parsedMode)
            } else if (json.optString("type") == TapLinkNetworkControllerTransport.TYPE_ENDPOINT) {
                val port =
                        json.optInt(
                                "port",
                                TapLinkNetworkControllerTransport.GLASSES_INPUT_PORT
                        )
                val addressesJson = json.optJSONArray("addresses")
                val addresses =
                        if (addressesJson == null) {
                            emptyList()
                        } else {
                            buildList {
                                for (i in 0 until addressesJson.length()) {
                                    val address = addressesJson.optString(i)
                                    if (address.isNotBlank()) add(address)
                                }
                            }
                        }
                networkTransport.updateEndpoint(addresses, port)
            }
        }
    }

    private val writeExecutor: java.util.concurrent.ExecutorService =
            java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "TapLinkControllerWriter").apply { isDaemon = true }
            }

    private fun send(json: JSONObject) {
        sendRaw(json.toString())
    }

    /** Fast path for high-frequency messages — skips JSONObject allocation. */
    private fun sendRaw(data: String) {
        if (!isConnected.get()) return
        writeExecutor.execute {
            writeRawToOutput(data)
        }
    }

    private fun writeRawToOutput(data: String) {
        val output = outputStream ?: return
        try {
            synchronized(output) {
                output.write(data.toByteArray(Charsets.UTF_8))
                output.write('\n'.code)
                output.flush()
            }
        } catch (_: IOException) {
            val sock = clientSocket
            if (sock != null) handleDisconnect(sock)
        }
    }

    private fun hasPermission(): Boolean =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                ActivityCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) ==
                        PackageManager.PERMISSION_GRANTED
            } else {
                ActivityCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH) ==
                        PackageManager.PERMISSION_GRANTED
            }

    enum class ControllerMode(val wireName: String) {
        AIR_MOUSE("airMouse"),
        TRACKPAD("trackpad"),
        META("meta")
    }

    enum class TouchAction(val wireName: String) {
        DOWN("down"),
        MOVE("move"),
        UP("up"),
        CANCEL("cancel")
    }

    enum class TrackpadAction(val wireName: String) {
        DOWN("down"),
        MOVE("move"),
        POINTER("pointer"),
        UP("up"),
        CANCEL("cancel")
    }

    companion object {
        private const val TAG = "TapLinkBTServer"
        private const val SERVICE_NAME = "TapLinkController"
        private const val START_RETRY_DELAY_MS = 3000L
        private const val SERVER_RETRY_DELAY_MS = 2000L
        // TapLink acks the phone's Wi-Fi probes every few seconds while it runs.
        private const val WIFI_ALIVE_WINDOW_MS = 10_000L
        val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    }
}
