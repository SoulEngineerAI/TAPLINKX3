package com.TapLinkX3.helper

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.util.Log
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Keeps running while TapLink is closed (the RayNeo launcher force-stops TapLink when it leaves
 * the screen), reports the display state to the phone, and wakes the glasses or opens TapLink
 * when the phone asks: over Bluetooth through [PhoneBluetoothLink],
 * over Wi-Fi as a UDP message {"type":"openTapLink"} on [PORT], or through the
 * [ACTION_OPEN_TAPLINK] intent from adb.
 *
 * Opening an app from the background needs "display over other apps", granted once over adb.
 */
class HelperService : Service() {
    private val running = AtomicBoolean(false)
    @Volatile private var socket: DatagramSocket? = null
    private val phoneLink by lazy {
        PhoneBluetoothLink(
                this,
                isDisplayOn = { getSystemService(android.os.PowerManager::class.java).isInteractive },
                onOpenTapLink = ::openTapLink,
                onWake = ::wakeDisplay
        )
    }
    private val displayReceiver =
            object : android.content.BroadcastReceiver() {
                override fun onReceive(context: android.content.Context, intent: Intent) {
                    phoneLink.sendDisplayState(intent.action == Intent.ACTION_SCREEN_ON)
                }
            }

    override fun onCreate() {
        super.onCreate()
        startAsForeground()
        running.set(true)
        Thread(::receiveLoop, "TapLinkHelperUdp").apply { isDaemon = true }.start()
        phoneLink.start()
        registerReceiver(
                displayReceiver,
                android.content.IntentFilter().apply {
                    addAction(Intent.ACTION_SCREEN_ON)
                    addAction(Intent.ACTION_SCREEN_OFF)
                }
        )
        if (!Settings.canDrawOverlays(this)) {
            Log.w(TAG, "\"Display over other apps\" is not granted, so TapLink cannot be opened")
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_OPEN_TAPLINK -> openTapLink("intent")
            ACTION_WAKE -> wakeDisplay("intent")
        }
        return START_STICKY
    }

    override fun onDestroy() {
        running.set(false)
        socket?.close()
        phoneLink.stop()
        unregisterReceiver(displayReceiver)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startAsForeground() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "TapLink helper", NotificationManager.IMPORTANCE_MIN)
        )
        val notification =
                Notification.Builder(this, CHANNEL_ID)
                        .setContentTitle("TapLink helper")
                        .setContentText("Ready to open TapLink from the phone")
                        .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                        .setOngoing(true)
                        .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun receiveLoop() {
        try {
            val udp = DatagramSocket(null).apply {
                reuseAddress = true
                bind(InetSocketAddress(PORT))
            }
            socket = udp
            val buffer = ByteArray(512)
            while (running.get()) {
                val packet = DatagramPacket(buffer, buffer.size)
                udp.receive(packet)
                val text = String(packet.data, packet.offset, packet.length, Charsets.UTF_8)
                when {
                    text.contains("\"openTapLink\"") ->
                            openTapLink("udp from ${packet.address.hostAddress}")
                    text.contains("\"wake\"") -> wakeDisplay("udp from ${packet.address.hostAddress}")
                }
            }
        } catch (e: Exception) {
            if (running.get()) Log.w(TAG, "UDP listener stopped: ${e.message}")
        }
    }

    /**
     * Turns the display on. This works after the power button or a timeout; RayNeo firmware
     * refuses it while the glasses are off the head (only a hardware key wakes them then).
     */
    @Suppress("DEPRECATION")
    private fun wakeDisplay(source: String) {
        val power = getSystemService(android.os.PowerManager::class.java)
        if (power.isInteractive) return
        power.newWakeLock(
                        android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                                android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP,
                        "TapLinkHelper:wake"
                )
                .acquire(WAKE_HOLD_MS)
        Log.i(TAG, "Wake requested ($source); display on=${power.isInteractive}")
    }

    private fun openTapLink(source: String) {
        wakeDisplay(source)
        val intent =
                Intent(Intent.ACTION_MAIN)
                        .addCategory(Intent.CATEGORY_LAUNCHER)
                        .setClassName(BuildConfig.TAPLINK_PACKAGE, "com.TapLinkX3.app.MainActivity")
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        try {
            startActivity(intent)
            Log.i(TAG, "Opened TapLink ($source)")
        } catch (e: Exception) {
            Log.w(TAG, "Could not open TapLink ($source): ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    companion object {
        const val TAG = "TapLinkHelper"
        const val PORT = 37695
        const val ACTION_OPEN_TAPLINK = "com.TapLinkX3.helper.OPEN_TAPLINK"
        const val ACTION_WAKE = "com.TapLinkX3.helper.WAKE"
        private const val WAKE_HOLD_MS = 3000L
        private const val CHANNEL_ID = "helper"
        private const val NOTIFICATION_ID = 1
    }
}
