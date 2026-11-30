package com.manw.agent

import android.app.*
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.util.Log
import java.io.DataOutputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

class ManwAgentService : Service() {
    @Volatile private var server: ServerSocket? = null
    @Volatile private var discoverySocket: DatagramSocket? = null
    @Volatile private var discoveryWorker: Thread? = null
    @Volatile private var worker: Thread? = null
    @Volatile private var projection: MediaProjection? = null
    @Volatile private var virtualDisplay: VirtualDisplay? = null
    @Volatile private var reader: ImageReader? = null
    @Volatile private var streamOut: DataOutputStream? = null
    private var imageThread: HandlerThread? = null
    private val streaming = AtomicBoolean(false)

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "MANW اتصال ومشاركة شاشة", NotificationManager.IMPORTANCE_LOW)
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopAll()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        val projectionData = if (Build.VERSION.SDK_INT >= 33)
            intent?.getParcelableExtra(EXTRA_PROJECTION_DATA, Intent::class.java)
        else @Suppress("DEPRECATION") (intent?.getParcelableExtra(EXTRA_PROJECTION_DATA))
        val wantsProjection = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED) == Activity.RESULT_OK && projectionData != null
        val stopIntent = PendingIntent.getService(
            this, 0, Intent(this, ManwAgentService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("MANW Agent نشط")
            .setContentText(if (wantsProjection) "مشاركة الشاشة نشطة" else "استقبال محلي ظاهر للمستخدم")
            .addAction(android.R.drawable.ic_media_pause, "إيقاف", stopIntent)
            .setOngoing(true).build()
        if (Build.VERSION.SDK_INT >= 29) {
            var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            if (wantsProjection) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            startForeground(NOTIFICATION_ID, notification, types)
        } else startForeground(NOTIFICATION_ID, notification)
        if (worker?.isAlive != true) startServer()
        if (discoveryWorker?.isAlive != true) startDiscovery()
        if (wantsProjection && projection == null) beginProjection(intent!!.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED), projectionData!!)
        return START_STICKY
    }

    private fun beginProjection(resultCode: Int, data: Intent) {
        try {
            val manager = getSystemService(MediaProjectionManager::class.java)
            val mp = manager.getMediaProjection(resultCode, data)
            projection = mp
            val metrics = resources.displayMetrics
            val width = metrics.widthPixels.coerceAtMost(960)
            val height = (width.toFloat() * metrics.heightPixels / metrics.widthPixels).toInt().coerceAtLeast(1)
            val density = metrics.densityDpi
            val imageReader = ImageReader.newInstance(width, height, android.graphics.PixelFormat.RGBA_8888, 3)
            reader = imageReader
            imageThread = HandlerThread("MANW-Screen-Capture").also { it.start() }
            val handler = Handler(imageThread!!.looper)
            mp.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() { stopProjection() }
            }, handler)
            imageReader.setOnImageAvailableListener({ source ->
                val image = source.acquireLatestImage() ?: return@setOnImageAvailableListener
                try {
                    // Convert each RGBA pixel using the actual row/pixel strides.
                    // This avoids BufferUnderflow/incorrect padding on devices whose
                    // ImageReader rowStride differs from width * 4.
                    val plane = image.planes[0]
                    val buffer: ByteBuffer = plane.buffer
                    val pixelStride = plane.pixelStride
                    val rowStride = plane.rowStride
                    val pixels = IntArray(width * height)
                    for (y in 0 until height) {
                        val rowStart = buffer.position() + y * rowStride
                        for (x in 0 until width) {
                            val index = rowStart + x * pixelStride
                            val red = buffer.get(index).toInt() and 0xff
                            val green = buffer.get(index + 1).toInt() and 0xff
                            val blue = buffer.get(index + 2).toInt() and 0xff
                            val alpha = buffer.get(index + 3).toInt() and 0xff
                            pixels[y * width + x] = (alpha shl 24) or (red shl 16) or (green shl 8) or blue
                        }
                    }
                    val frame = Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
                    val bytes = java.io.ByteArrayOutputStream().use { out ->
                        frame.compress(Bitmap.CompressFormat.JPEG, 55, out); out.toByteArray()
                    }
                    frame.recycle()
                    val output = streamOut
                    if (streaming.get() && output != null && bytes.isNotEmpty() && bytes.size < 2_000_000) synchronized(output) {
                        output.writeInt(bytes.size); output.write(bytes); output.flush()
                    }
                } catch (error: Exception) { Log.e("MANW", "Screen frame capture/encode failed", error) }
                finally { image.close() }
            }, handler)
            virtualDisplay = mp.createVirtualDisplay("MANW-Screen", width, height, density,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, imageReader.surface, null, handler)
        } catch (error: Exception) { Log.e("MANW", "MediaProjection initialization failed", error); stopProjection() }
    }

    private fun startServer() {
        worker = Thread {
            try {
                ServerSocket(PORT).use { listener ->
                    server = listener
                    while (!listener.isClosed) {
                        val client = listener.accept()
                        Thread { handleClient(client) }.start()
                    }
                }
            } catch (_: Exception) { } finally { server = null }
        }.apply { name = "MANW-Local-Agent"; start() }
    }

    // Local-only UDP discovery: the phone number is an identifier, never an authentication secret.
    private fun startDiscovery() {
        discoveryWorker = Thread {
            try {
                DatagramSocket(DISCOVERY_PORT).use { udp ->
                    discoverySocket = udp
                    udp.broadcast = true
                    val buffer = ByteArray(512)
                    while (!udp.isClosed) {
                        val packet = DatagramPacket(buffer, buffer.size)
                        udp.receive(packet)
                        val request = String(packet.data, packet.offset, packet.length, Charsets.UTF_8)
                        val parts = request.split("|", limit = 2)
                        if (parts.size == 2 && parts[0] == "MANW_DISCOVER") {
                            val savedPhone = getSharedPreferences(PREFS, MODE_PRIVATE)
                                .getString(KEY_PHONE, "")?.filter { it.isDigit() || it == '+' } ?: ""
                            val requestedPhone = parts[1].filter { it.isDigit() || it == '+' }
                            if (savedPhone.isNotBlank() && savedPhone == requestedPhone) {
                                val localIp = runCatching {
                                    Collections.list(NetworkInterface.getNetworkInterfaces())
                                        .flatMap { Collections.list(it.inetAddresses) }
                                        .filterIsInstance<Inet4Address>()
                                        .firstOrNull { !it.isLoopbackAddress && it.isSiteLocalAddress }
                                        ?.hostAddress
                                }.getOrNull() ?: ""
                                if (localIp.isNotBlank()) {
                                    val deviceName = android.os.Build.MODEL.replace("|", " ").take(40)
                                    val response = "MANW_FOUND|$savedPhone|$deviceName|$localIp|$PORT"
                                        .toByteArray(Charsets.UTF_8)
                                    udp.send(DatagramPacket(response, response.size, packet.address, packet.port))
                                }
                            }
                        }
                    }
                }
            } catch (_: Exception) {
            } finally { discoverySocket = null }
        }.apply { name = "MANW-LAN-Discovery"; isDaemon = true; start() }
    }

    private fun readLine(input: java.io.InputStream): String {
        val bytes = java.io.ByteArrayOutputStream()
        while (bytes.size() < 256) {
            val b = input.read()
            if (b < 0 || b == 10) break
            if (b != 13) bytes.write(b)
        }
        return bytes.toString(Charsets.UTF_8.name())
    }

    private fun handleClient(client: Socket) {
        client.use { socket ->
            try {
                socket.soTimeout = 15000
                val input = socket.getInputStream()
                val output = DataOutputStream(socket.getOutputStream())
                val request = readLine(input)
                val expected = getSharedPreferences(PREFS, MODE_PRIVATE).getString(KEY_PIN, "") ?: ""
                if (request != "PAIR|$expected") { output.write("DENIED\n".toByteArray()); output.flush(); return }
                output.write("PAIRED\n".toByteArray()); output.flush()
                when (readLine(input)) {
                    "STATUS" -> { output.write("MANW AGENT • الخدمة تعمل في الخلفية\n".toByteArray()); output.flush() }
                    "SCREEN" -> {
                        if (projection == null) { output.write("NO_PROJECTION\n".toByteArray()); output.flush(); return }
                        output.write("SCREEN_READY\n".toByteArray()); output.flush()
                        socket.soTimeout = 0
                        streaming.set(true)
                        streamOut = output
                        Thread {
                            try {
                                while (!socket.isClosed) {
                                    val command = readLine(input)
                                    if (command.isBlank()) break
                                    val parts = command.split("|")
                                    when (parts.firstOrNull()) {
                                        "TAP" -> if (parts.size == 3) ManwRemoteAccessibilityService.tap(parts[1].toFloatOrNull() ?: -1f, parts[2].toFloatOrNull() ?: -1f)
                                        "SWIPE" -> if (parts.size == 6) ManwRemoteAccessibilityService.swipe(
                                            parts[1].toFloatOrNull() ?: -1f, parts[2].toFloatOrNull() ?: -1f,
                                            parts[3].toFloatOrNull() ?: -1f, parts[4].toFloatOrNull() ?: -1f,
                                            parts[5].toLongOrNull() ?: 350L
                                        )
                                        "BACK" -> ManwRemoteAccessibilityService.globalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
                                        "HOME" -> ManwRemoteAccessibilityService.globalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME)
                                        "RECENTS" -> ManwRemoteAccessibilityService.globalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_RECENTS)
                                        "NOTIFICATIONS" -> ManwRemoteAccessibilityService.globalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS)
                                        "QUICK_SETTINGS" -> ManwRemoteAccessibilityService.globalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS)
                                        "POWER_DIALOG" -> ManwRemoteAccessibilityService.globalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_POWER_DIALOG)
                                        "LOCK_SCREEN" -> if (Build.VERSION.SDK_INT >= 28) ManwRemoteAccessibilityService.globalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN)
                                        "VOLUME_UP" -> getSystemService(android.media.AudioManager::class.java).adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC, android.media.AudioManager.ADJUST_RAISE, android.media.AudioManager.FLAG_SHOW_UI)
                                        "VOLUME_DOWN" -> getSystemService(android.media.AudioManager::class.java).adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC, android.media.AudioManager.ADJUST_LOWER, android.media.AudioManager.FLAG_SHOW_UI)
                                        "MUTE" -> getSystemService(android.media.AudioManager::class.java).adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC, android.media.AudioManager.ADJUST_MUTE, android.media.AudioManager.FLAG_SHOW_UI)
                                        "OPEN_APP" -> if (parts.size == 2) ManwRemoteAccessibilityService.launchApp(parts[1])
                                        "OPEN_CAMERA" -> ManwRemoteAccessibilityService.openCamera()
                                        "TYPE" -> if (parts.size >= 2) ManwRemoteAccessibilityService.typeText(parts.drop(1).joinToString("|"))
                                    }
                                }
                            } catch (_: Exception) { }
                        }.apply { name = "MANW-Input-Commands"; isDaemon = true; start() }
                        try { while (!socket.isClosed && streaming.get()) Thread.sleep(250) }
                        finally { streaming.set(false); streamOut = null }
                    }
                }
            } catch (_: Exception) { streaming.set(false); streamOut = null }
        }
    }

    private fun stopProjection() {
        streaming.set(false); streamOut = null
        runCatching { virtualDisplay?.release() }; virtualDisplay = null
        runCatching { reader?.close() }; reader = null
        runCatching { projection?.stop() }; projection = null
        imageThread?.quitSafely(); imageThread = null
    }

    private fun stopAll() {
        stopProjection()
        runCatching { server?.close() }; server = null; worker = null
        runCatching { discoverySocket?.close() }; discoverySocket = null; discoveryWorker = null
    }

    override fun onDestroy() { stopAll(); super.onDestroy() }
    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val PORT = 45821
        const val DISCOVERY_PORT = 45822
        const val KEY_PHONE = "registered_phone"
        const val ACTION_STOP = "com.manw.agent.STOP"
        const val EXTRA_RESULT_CODE = "projection_result_code"
        const val EXTRA_PROJECTION_DATA = "projection_data"
        const val PREFS = "manw_agent"
        const val KEY_PIN = "pair_pin"
        private const val CHANNEL = "manw_agent_connection"
        private const val NOTIFICATION_ID = 45821
    }
}