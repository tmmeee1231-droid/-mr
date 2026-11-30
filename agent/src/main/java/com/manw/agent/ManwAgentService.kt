package com.manw.agent

import android.app.*
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.MediaPlayer
import android.net.Uri
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.util.Log
import java.io.DataOutputStream
import java.io.BufferedOutputStream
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
    @Volatile private var httpServer: ServerSocket? = null
    @Volatile private var httpWorker: Thread? = null
    @Volatile private var latestFrame: ByteArray? = null
    @Volatile private var discoverySocket: DatagramSocket? = null
    @Volatile private var discoveryWorker: Thread? = null
    @Volatile private var worker: Thread? = null
    @Volatile private var projection: MediaProjection? = null
    @Volatile private var virtualDisplay: VirtualDisplay? = null
    @Volatile private var reader: ImageReader? = null
    @Volatile private var streamOut: DataOutputStream? = null
    private var imageThread: HandlerThread? = null
    private val streaming = AtomicBoolean(false)
    @Volatile private var audioPlayer: MediaPlayer? = null

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "MANW اتصال ومشاركة شاشة", NotificationManager.IMPORTANCE_LOW)
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_AUDIO_PLAY -> { playSelectedAudio(); return START_STICKY }
            ACTION_AUDIO_PAUSE -> { runCatching { audioPlayer?.pause() }; return START_STICKY }
            ACTION_AUDIO_STOP -> { stopAudio(); return START_STICKY }
        }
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
        if (httpWorker?.isAlive != true) startHttpServer()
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
                    // Fast path: copy the padded RGBA buffer directly into a bitmap.
                    // Fall back to stride-aware pixel conversion only on unusual pixel layouts.
                    val plane = image.planes[0]
                    val buffer: ByteBuffer = plane.buffer
                    val pixelStride = plane.pixelStride
                    val rowStride = plane.rowStride
                    val frame = if (pixelStride == 4 && rowStride % 4 == 0) {
                        val paddedWidth = rowStride / 4
                        val padded = Bitmap.createBitmap(paddedWidth, height, Bitmap.Config.ARGB_8888)
                        padded.copyPixelsFromBuffer(buffer.duplicate())
                        if (paddedWidth == width) padded
                        else Bitmap.createBitmap(padded, 0, 0, width, height).also { padded.recycle() }
                    } else {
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
                        Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
                    }
                    val bytes = java.io.ByteArrayOutputStream().use { out ->
                        frame.compress(Bitmap.CompressFormat.JPEG, 55, out); out.toByteArray()
                    }
                    frame.recycle()
                    latestFrame = bytes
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


    // Local browser dashboard. Every API request is authenticated by the device PIN cookie.
    private fun startHttpServer() {
        httpWorker = Thread {
            try {
                ServerSocket(HTTP_PORT).use { listener ->
                    httpServer = listener
                    while (!listener.isClosed) {
                        val client = listener.accept()
                        Thread { handleHttpClient(client) }.apply { name = "MANW-Web-Client"; isDaemon = true; start() }
                    }
                }
            } catch (error: Exception) {
                if (httpServer?.isClosed != true) Log.e("MANW", "Local web server stopped", error)
            } finally { httpServer = null }
        }.apply { name = "MANW-Local-Web"; isDaemon = true; start() }
    }

    private fun handleHttpClient(client: Socket) {
        client.use { socket ->
            try {
                if (!socket.inetAddress.isLoopbackAddress && !socket.inetAddress.isSiteLocalAddress) {
                    writeHttp(socket, 403, "text/plain; charset=utf-8", "Local network only")
                    return
                }
                socket.soTimeout = 5000
                val input = socket.getInputStream()
                val requestLine = readLine(input)
                val parts = requestLine.split(" ")
                if (parts.size < 2) { writeHttp(socket, 400, "text/plain", "Bad request"); return }
                val method = parts[0]
                val path = parts[1].substringBefore("?")
                val headers = HashMap<String, String>()
                while (true) {
                    val line = readLine(input)
                    if (line.isEmpty()) break
                    val index = line.indexOf(':')
                    if (index > 0) headers[line.substring(0, index).trim().lowercase()] = line.substring(index + 1).trim()
                }
                val maxBody = if (path == "/api/wallpaper") 5 * 1024 * 1024 else 4096
                val length = (headers["content-length"] ?: "0").toIntOrNull()?.coerceIn(0, maxBody) ?: 0
                val bodyBytes = ByteArray(length)
                var offset = 0
                while (offset < length) {
                    val count = input.read(bodyBytes, offset, length - offset)
                    if (count < 0) break
                    offset += count
                }
                val body = String(bodyBytes, 0, offset, Charsets.UTF_8).trim()
                when {
                    method == "GET" && path == "/" -> writeHttp(socket, 200, "text/html; charset=utf-8", dashboardHtml())
                    method == "GET" && path == "/wallpaper" -> {
                        val file = java.io.File(filesDir, "site_wallpaper")
                        if (file.exists() && file.length() > 0) writeHttp(socket, 200, "image/jpeg", file.readBytes())
                        else writeHttp(socket, 200, "image/svg+xml; charset=utf-8", wallpaperSvg())
                    }
                    method == "POST" && path == "/api/wallpaper-reset" -> {
                        if (!authorized(headers)) { writeHttp(socket, 401, "application/json", """{"ok":false}"""); return }
                        runCatching { java.io.File(filesDir, "site_wallpaper").delete() }
                        writeHttp(socket, 200, "application/json", """{"ok":true}""")
                    }
                    method == "POST" && path == "/api/wallpaper" -> {
                        if (!authorized(headers)) { writeHttp(socket, 401, "application/json", """{"ok":false}"""); return }
                        val type = headers["content-type"] ?: ""
                        if (!type.startsWith("image/") || offset < 4 || offset >= maxBody) {
                            writeHttp(socket, 400, "application/json", """{"ok":false,"error":"اختر صورة صالحة أقل من 5 ميجابايت"}""")
                        } else {
                            val decoded = android.graphics.BitmapFactory.decodeByteArray(bodyBytes, 0, offset)
                            if (decoded == null) {
                                writeHttp(socket, 400, "application/json", """{"ok":false,"error":"ملف الصورة غير صالح"}""")
                            } else {
                                java.io.File(filesDir, "site_wallpaper").outputStream().use { out ->
                                    decoded.compress(Bitmap.CompressFormat.JPEG, 88, out)
                                }
                                decoded.recycle()
                                writeHttp(socket, 200, "application/json", """{"ok":true}""")
                            }
                        }
                    }
                    method == "GET" && path == "/wallpaper.svg" -> writeHttp(socket, 200, "image/svg+xml; charset=utf-8", wallpaperSvg())
                    method == "POST" && path == "/api/auth" -> {
                        val expected = getSharedPreferences(PREFS, MODE_PRIVATE).getString(KEY_PIN, "") ?: ""
                        if (body == expected && expected.length == 6) {
                            writeHttp(socket, 200, "application/json", """{"ok":true}""",
                                "Set-Cookie: MANW=$expected; Path=/; SameSite=Strict")
                        } else writeHttp(socket, 401, "application/json", """{"ok":false,"error":"رمز الربط غير صحيح"}""")
                    }
                    method == "POST" && path == "/api/audio" -> {
                        if (!authorized(headers)) { writeHttp(socket, 401, "application/json", """{"ok":false}"""); return }
                        val ok = when (body) {
                            "PLAY" -> playSelectedAudio()
                            "PAUSE" -> runCatching { audioPlayer?.pause(); audioPlayer != null }.getOrDefault(false)
                            "STOP" -> { stopAudio(); true }
                            else -> false
                        }
                        writeHttp(socket, if (ok) 200 else 409, "application/json",
                            if (ok) """{"ok":true}""" else """{"ok":false,"error":"اختار ملف صوت من إعدادات التطبيق أولاً"}""")
                    }
                    method == "GET" && path == "/api/frame" -> {
                        if (!authorized(headers)) { writeHttp(socket, 401, "text/plain", "Unauthorized"); return }
                        val frame = latestFrame
                        if (frame == null) writeHttp(socket, 503, "text/plain; charset=utf-8", "وافق على مشاركة الشاشة أولاً")
                        else writeHttp(socket, 200, "image/jpeg", frame)
                    }
                    method == "POST" && path == "/api/cmd" -> {
                        if (!authorized(headers)) { writeHttp(socket, 401, "application/json", """{"ok":false}"""); return }
                        if (projection == null) { writeHttp(socket, 409, "application/json", """{"ok":false,"error":"مشاركة الشاشة غير نشطة"}"""); return }
                        val accepted = dispatchWebCommand(body)
                        writeHttp(socket, if (accepted) 200 else 400, "application/json",
                            if (accepted) """{"ok":true}""" else """{"ok":false,"error":"أمر غير صالح"}""")
                    }
                    else -> writeHttp(socket, 404, "text/plain", "Not found")
                }
            } catch (error: Exception) { Log.w("MANW", "Web request ended", error) }
        }
    }

    private fun playSelectedAudio(): Boolean {
        val uriText = getSharedPreferences(PREFS, MODE_PRIVATE).getString("selected_audio_uri", null) ?: return false
        return try {
            stopAudio()
            val player = MediaPlayer()
            player.setDataSource(this, Uri.parse(uriText))
            player.setOnCompletionListener { stopAudio() }
            player.prepare()
            player.start()
            audioPlayer = player
            true
        } catch (error: Exception) {
            Log.e("MANW", "Audio playback failed", error)
            stopAudio()
            false
        }
    }

    private fun stopAudio() {
        runCatching { audioPlayer?.stop() }
        runCatching { audioPlayer?.release() }
        audioPlayer = null
    }

    private fun authorized(headers: Map<String, String>): Boolean {
        val cookie = headers["cookie"] ?: return false
        val supplied = cookie.split(";").map { it.trim() }.firstOrNull { it.startsWith("MANW=") }?.substringAfter("=") ?: return false
        val expected = getSharedPreferences(PREFS, MODE_PRIVATE).getString(KEY_PIN, "") ?: ""
        return expected.length == 6 && supplied == expected
    }

    private fun writeHttp(socket: Socket, status: Int, contentType: String, body: String, extraHeader: String = "") {
        writeHttp(socket, status, contentType, body.toByteArray(Charsets.UTF_8), extraHeader)
    }

    private fun writeHttp(socket: Socket, status: Int, contentType: String, body: ByteArray, extraHeader: String = "") {
        val reason = when (status) { 200 -> "OK"; 400 -> "Bad Request"; 401 -> "Unauthorized"; 403 -> "Forbidden"; 404 -> "Not Found"; 409 -> "Conflict"; 503 -> "Service Unavailable"; else -> "Error" }
        val out = BufferedOutputStream(socket.getOutputStream())
        out.write(("HTTP/1.1 $status $reason\r\nContent-Type: $contentType\r\nContent-Length: ${body.size}\r\nCache-Control: no-store\r\nConnection: close\r\n$extraHeader\r\n").toByteArray(Charsets.US_ASCII))
        out.write(body)
        out.flush()
    }

    private fun dispatchWebCommand(command: String): Boolean {
        val parts = command.split("|")
        return when (parts.firstOrNull()) {
            "TAP" -> if (parts.size == 3) {
                val x = parts[1].toFloatOrNull() ?: return false
                val y = parts[2].toFloatOrNull() ?: return false
                if (x !in 0f..1f || y !in 0f..1f) false else ManwRemoteAccessibilityService.tap(x, y)
            } else false
            "SWIPE" -> if (parts.size == 6) {
                val values = parts.drop(1).map { it.toFloatOrNull() ?: return false }
                if (values.take(4).any { it !in 0f..1f }) false
                else ManwRemoteAccessibilityService.swipe(values[0], values[1], values[2], values[3], values[4].toLong().coerceIn(100, 1200))
            } else false
            "BACK" -> ManwRemoteAccessibilityService.globalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
            "HOME" -> ManwRemoteAccessibilityService.globalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME)
            "RECENTS" -> ManwRemoteAccessibilityService.globalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_RECENTS)
            "NOTIFICATIONS" -> ManwRemoteAccessibilityService.globalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS)
            "QUICK_SETTINGS" -> ManwRemoteAccessibilityService.globalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS)
            "POWER_DIALOG" -> ManwRemoteAccessibilityService.globalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_POWER_DIALOG)
            "VOLUME_UP" -> { getSystemService(android.media.AudioManager::class.java).adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC, android.media.AudioManager.ADJUST_RAISE, android.media.AudioManager.FLAG_SHOW_UI); true }
            "VOLUME_DOWN" -> { getSystemService(android.media.AudioManager::class.java).adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC, android.media.AudioManager.ADJUST_LOWER, android.media.AudioManager.FLAG_SHOW_UI); true }
            "MUTE" -> { getSystemService(android.media.AudioManager::class.java).adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC, android.media.AudioManager.ADJUST_MUTE, android.media.AudioManager.FLAG_SHOW_UI); true }
            "OPEN_APP" -> if (parts.size == 2 && parts[1].matches(Regex("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+"))) ManwRemoteAccessibilityService.launchApp(parts[1]) else false
            "OPEN_CAMERA" -> ManwRemoteAccessibilityService.openCamera()
            "TYPE" -> if (parts.size == 2 && parts[1].length <= 500) ManwRemoteAccessibilityService.typeText(parts[1]) else false
            else -> false
        }
    }

    private fun wallpaperSvg(): String = """
<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 900 1400">
<defs><radialGradient id="moon"><stop stop-color="#b41431"/><stop offset="1" stop-color="#21030b"/></radialGradient><linearGradient id="cloak" x2="0" y2="1"><stop stop-color="#242027"/><stop offset="1" stop-color="#030306"/></linearGradient><filter id="glow"><feGaussianBlur stdDeviation="12"/></filter></defs>
<rect width="900" height="1400" fill="#050407"/><circle cx="450" cy="330" r="260" fill="url(#moon)" opacity=".9"/><circle cx="450" cy="330" r="290" fill="none" stroke="#a10b2a" stroke-width="8" opacity=".35"/>
<path d="M75 1400 115 720 185 340 300 150 450 55 600 150 715 340 785 720 825 1400Z" fill="url(#cloak)" stroke="#390b18" stroke-width="14"/>
<path d="M175 570 260 275 450 125 640 275 725 570 650 900 450 1080 250 900Z" fill="#08070b" stroke="#4c1423" stroke-width="18"/>
<path d="M260 550 330 360 450 275 570 360 640 550 580 735 450 835 320 735Z" fill="#151018"/>
<path d="M290 535 385 440 450 410 515 440 610 535 555 675 450 760 345 675Z" fill="#030307"/>
<path d="m310 520 145-45-55 90-85 18Z M590 520 445 475l55 90 85 18Z" fill="#ff1239"/>
<path d="m450 600 42 42-42 78-42-78Z" fill="#7b0a23"/>
<path d="M450 35 480 110 560 125 500 180 515 260 450 215 385 260 400 180 340 125 420 110Z" fill="#c31538" stroke="#ff4b64" stroke-width="9"/>
<path d="M70 1090 220 980 450 1050 680 980 830 1090 900 1400H0Z" fill="#08070a"/>
<g fill="#ff1c43" opacity=".8"><circle cx="130" cy="250" r="8"/><circle cx="770" cy="210" r="7"/><circle cx="95" cy="760" r="6"/><circle cx="810" cy="730" r="8"/></g>
<text x="450" y="1265" text-anchor="middle" fill="#ff2748" font-family="serif" font-size="66" font-weight="bold" letter-spacing="5">MANW𓄿AHMED</text>
<text x="450" y="1325" text-anchor="middle" fill="#c8a6ad" font-family="sans-serif" font-size="24" letter-spacing="9">LOCAL CONTROL TERMINAL</text>
</svg>
""".trimIndent()

    private fun dashboardHtml(): String = """
<!doctype html>
<html lang="ar" dir="rtl">
<head>
<meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no">
<title>𝑴𝑨𝑵𝑾𓄿𝑨𝑯𝑴𝑬𝑫 | CONTROL</title>
<style>
:root{--red:#ff1838;--dark:#070609;--panel:rgba(16,10,14,.94);--line:#72202f}
*{box-sizing:border-box}
body{margin:0;background:radial-gradient(ellipse at 50% 0%,#3b0711 0,#12070c 34%,#050507 78%);color:#f6edf0;font-family:Arial,Tahoma,sans-serif;min-height:100vh}
body:before{content:"";position:fixed;inset:0;pointer-events:none;opacity:.17;background:repeating-linear-gradient(0deg,transparent 0 3px,rgba(255,0,35,.12) 4px,transparent 5px);z-index:0}
body:after{content:"";position:fixed;inset:0;pointer-events:none;opacity:.19;background:var(--site-wallpaper,url('/wallpaper')) center 12%/cover no-repeat;z-index:0}
header{position:sticky;top:0;z-index:3;padding:14px 16px;background:rgba(5,4,7,.94);border-bottom:1px solid #8e1228;box-shadow:0 5px 28px #000}
.brand{font-size:clamp(19px,5vw,28px);font-weight:900;color:#ff3049;text-shadow:0 0 14px #b00025;letter-spacing:1px}
.sub{font-size:10px;color:#bbaab0;letter-spacing:2px;margin-top:4px}
.wrap{padding:12px;max-width:1000px;margin:auto;position:relative;z-index:1}
.panel{background:var(--panel);border:1px solid #5a1a29;border-radius:13px;padding:13px;margin:12px 0;box-shadow:0 0 18px rgba(180,0,35,.12),inset 0 0 18px rgba(110,0,20,.08)}
h2{font-size:15px;color:#ff5266;margin:0 0 10px}
.row{display:flex;gap:8px;flex-wrap:wrap;align-items:center}
input,button{border-radius:8px;padding:12px;border:1px solid #762337;background:#09080b;color:white;font-size:14px}
input{width:100%;min-width:0}
button{background:linear-gradient(135deg,#a80e2b,#4e0718);border:1px solid #ff314c;font-weight:bold;cursor:pointer;flex:1;min-width:88px;box-shadow:0 0 10px #790d24}
button.alt{background:#191117;border-color:#692235;box-shadow:none}
button:active{transform:scale(.98)}
.status{color:#67ee9c;min-height:22px;font-size:13px}
.hint{color:#b5a7ac;font-size:11px;line-height:1.7}
.hidden{display:none!important}
.screen-wrap{overflow:auto;text-align:center;background:#020203;border:1px solid #6e1c2b;border-radius:10px;padding:8px;max-height:72vh}
.screen{width:100%;height:auto;max-width:none;max-height:none;object-fit:fill;display:block;margin:0 auto;border-radius:5px;touch-action:none;user-select:none;-webkit-user-drag:none}
.scale-row{display:flex;align-items:center;gap:10px;margin:8px 0}
.scale-row input{flex:1;accent-color:#ff2945;padding:0}
.scale-value{min-width:48px;color:#ff8795;text-align:center;font-weight:bold}
.full-overlay{position:fixed;inset:0;z-index:10;background:rgba(2,1,4,.96);display:grid;place-items:center;padding:22px}
.full-card{width:min(440px,100%);text-align:center;background:linear-gradient(150deg,#210811,#09070a 65%);border:1px solid #b41c36;border-radius:18px;padding:26px;box-shadow:0 0 50px #8c0c28}
.skull{font-size:48px;filter:drop-shadow(0 0 12px #f13)}
.full-card h2{font-size:22px;color:#ff3049}
footer{text-align:center;color:#8d777e;font-size:10px;padding:20px;letter-spacing:2px}
@media(min-width:760px){.control-grid{display:grid;grid-template-columns:1fr 1fr;gap:10px}.screen-wrap{max-height:78vh}}
</style>
</head>
<body>
<div id="fullPrompt" class="full-overlay">
 <div class="full-card"><div class="skull">☠</div><h2>𝑴𝑨𝑵𝑾𓄿𝑨𝑯𝑴𝑬𝑫</h2>
 <p>تم الدخول إلى بوابة التحكم المحلية</p><p class="hint">لأفضل عرض وتحكم، افتح الصفحة بوضع ملء الشاشة.</p>
 <button onclick="enterFullscreen()">⛶ دخول ملء الشاشة</button>
 <button class="alt" onclick="closePrompt()">متابعة بدون ملء الشاشة</button></div>
</div>
<header><div class="brand">☠ 𝑴𝑨𝑵𝑾𓄿𝑨𝑯𝑴𝑬𝑫</div><div class="sub">LOCAL CONTROL TERMINAL // PRIVATE SESSION</div></header>
<main class="wrap">
<section id="login" class="panel"><h2>بوابة الدخول المشفّرة محليًا</h2><p class="hint">أدخل رمز الربط الظاهر على الهاتف المستهدف.</p><input id="pin" inputmode="numeric" maxlength="6" placeholder="رمز الربط المكوّن من 6 أرقام"><p><button onclick="login()">دخول النظام</button></p><div id="loginStatus" class="status"></div></section>
<section id="controls" class="hidden">
<div class="panel"><div class="row"><h2 style="flex:1">الإعدادات</h2><button class="alt" onclick="toggleSettings()">⚙ الإعدادات</button></div>
<div id="settings" class="hidden"><p class="hint">غيّر خلفية الموقع بصورة من جهازك. سيتم حفظها على الهاتف المستهدف حتى تغيّرها مرة أخرى.</p>
<input id="wallpaperFile" type="file" accept="image/*"><div class="row"><button onclick="uploadWallpaper()">حفظ الخلفية</button><button class="alt" onclick="resetWallpaper()">استعادة الخلفية الأصلية</button></div><div id="wallpaperStatus" class="status"></div></div></div>
<div class="panel"><h2>الصوت على الهاتف</h2><p class="hint">اختار ملفًا صوتيًا من إعدادات التطبيق على الهاتف المستهدف، ثم شغّله أو أوقفه من هنا.</p><div class="row"><button onclick="audioCmd('PLAY')">▶ تشغيل الصوت</button><button class="alt" onclick="audioCmd('PAUSE')">⏸ إيقاف مؤقت</button><button class="alt" onclick="audioCmd('STOP')">■ إيقاف</button></div><div id="audioStatus" class="status"></div></div>
<div class="panel"><h2>لوحة الأوامر</h2><div class="control-grid">
 <div class="row"><button class="alt" onclick="cmd('BACK')">رجوع</button><button class="alt" onclick="cmd('HOME')">الرئيسية</button><button class="alt" onclick="cmd('RECENTS')">التطبيقات الأخيرة</button></div>
 <div class="row"><button class="alt" onclick="cmd('NOTIFICATIONS')">الإشعارات</button><button class="alt" onclick="cmd('QUICK_SETTINGS')">الإعدادات السريعة</button><button class="alt" onclick="cmd('POWER_DIALOG')">قائمة الطاقة</button></div>
 <div class="row"><button class="alt" onclick="cmd('VOLUME_UP')">صوت +</button><button class="alt" onclick="cmd('VOLUME_DOWN')">صوت −</button><button class="alt" onclick="cmd('MUTE')">كتم</button><button class="alt" onclick="cmd('OPEN_CAMERA')">فتح الكاميرا</button></div>
 <div class="row"><input id="app" placeholder="اسم حزمة التطبيق مثل com.whatsapp"><button onclick="openApp()">فتح التطبيق</button></div>
 <div class="row"><input id="typed" placeholder="اكتب نصًا في الحقل النشط"><button onclick="typeText()">إرسال النص</button></div>
</div></div>
<div class="panel"><div class="row"><h2 style="flex:1">الشاشة المباشرة</h2><button class="alt" onclick="enterFullscreen()">⛶ ملء الشاشة</button></div>
 <div class="scale-row"><span class="hint">حجم العرض</span><input id="scale" type="range" min="50" max="150" step="5" value="100" oninput="setScale(this.value)"><span id="scaleValue" class="scale-value">100%</span></div>
 <div class="scale-row"><span class="hint">سرعة التحديث</span><input id="speed" type="range" min="150" max="500" step="25" value="180" oninput="setSpeed(this.value)"><span id="speedValue" class="scale-value">180ms</span></div>
 <div class="row" style="margin-bottom:8px"><button class="alt" onclick="setScale(75)">75%</button><button class="alt" onclick="setScale(100)">100%</button><button class="alt" onclick="setScale(125)">125%</button><button class="alt" onclick="setScale(150)">150%</button></div>
 <div class="screen-wrap" id="screenWrap"><img id="screen" class="screen" alt="بث شاشة الهاتف"></div>
 <p class="status" id="status">بانتظار موافقة مشاركة الشاشة...</p><p class="hint">المس الشاشة للنقر واسحب لتنفيذ حركة سحب. غيّر حجم العرض من شريط التحكم أعلاه.</p>
</div>
</section>
<footer>𝑴𝑨𝑵𝑾𓄿𝑨𝑯𝑴𝑬𝑫 • CONTROL SESSION • أوقف الجلسة من تطبيق الهاتف</footer>
</main>
<script>
let frameTimer=null,frameBusy=false,lastObjectUrl=null,gestureStart=null;
const $=id=>document.getElementById(id);
function closePrompt(){$('fullPrompt').classList.add('hidden')}
function toggleSettings(){$('settings').classList.toggle('hidden')}
async function uploadWallpaper(){const f=$('wallpaperFile').files[0];if(!f){$('wallpaperStatus').textContent='اختار صورة الأول';return}if(f.size>5*1024*1024){$('wallpaperStatus').textContent='حجم الصورة أكبر من 5 ميجابايت';return}try{const r=await fetch('/api/wallpaper',{method:'POST',headers:{'Content-Type':f.type},body:f,cache:'no-store'});if(!r.ok)throw Error('تعذر حفظ الخلفية');document.body.style.setProperty('--site-wallpaper','url(/wallpaper?ts='+Date.now()+')');$('wallpaperStatus').textContent='تم حفظ الخلفية بنجاح'}catch(e){$('wallpaperStatus').textContent=e.message}}
async function resetWallpaper(){try{const r=await fetch('/api/wallpaper-reset',{method:'POST',cache:'no-store'});if(!r.ok)throw Error('تعذر استعادة الخلفية');document.body.style.removeProperty('--site-wallpaper');$('wallpaperStatus').textContent='تمت استعادة الخلفية الأصلية'}catch(e){$('wallpaperStatus').textContent=e.message}}
async function audioCmd(action){try{const r=await fetch('/api/audio',{method:'POST',body:action,cache:'no-store'});const j=await r.json();if(!r.ok)throw Error(j.error||'تعذر تشغيل الصوت');$('audioStatus').textContent=action==='PLAY'?'الصوت يعمل على الهاتف':action==='PAUSE'?'تم إيقاف الصوت مؤقتًا':'تم إيقاف الصوت'}catch(e){$('audioStatus').textContent=e.message}}
async function enterFullscreen(){try{if(!document.fullscreenElement)await document.documentElement.requestFullscreen()}catch(e){}closePrompt()}
function setScale(v){$('scale').value=v;$('scaleValue').textContent=v+'%';$('screen').style.width=v+'%'}
function setSpeed(v){$('speed').value=v;$('speedValue').textContent=v+'ms';if(frameTimer){clearInterval(frameTimer);frameTimer=setInterval(refresh,Number(v))}}
async function login(){const pin=$('pin').value.trim();if(!/^\d{6}$/.test(pin)){$('loginStatus').textContent='أدخل رمزًا صحيحًا من 6 أرقام';return}
try{const r=await fetch('/api/auth',{method:'POST',body:pin,cache:'no-store'});if(!r.ok)throw Error('رمز الربط غير صحيح');$('login').classList.add('hidden');$('controls').classList.remove('hidden');closePrompt();setScale(100);refresh();frameTimer=setInterval(refresh,180);$('status').textContent='اتصال مباشر • جاهز للتحكم'}catch(e){$('loginStatus').textContent=e.message}}
async function refresh(){if(frameBusy)return;frameBusy=true;try{const r=await fetch('/api/frame?ts='+Date.now(),{cache:'no-store'});if(!r.ok)throw Error('انتظر موافقة مشاركة الشاشة');const blob=await r.blob();const url=URL.createObjectURL(blob);const old=lastObjectUrl;lastObjectUrl=url;$('screen').onload=()=>{if(old)URL.revokeObjectURL(old)};$('screen').src=url}catch(e){$('status').textContent=e.message}finally{frameBusy=false}}
async function cmd(c){try{const r=await fetch('/api/cmd',{method:'POST',body:c,cache:'no-store'});if(!r.ok)throw Error('تعذر تنفيذ الأمر؛ افحص إذن التحكم');$('status').textContent='تم تنفيذ الأمر'}catch(e){$('status').textContent=e.message}}
function openApp(){const p=$('app').value.trim();if(/^[A-Za-z0-9_]+(\.[A-Za-z0-9_]+)+$/.test(p))cmd('OPEN_APP|'+p);else $('status').textContent='اسم الحزمة غير صحيح'}
function typeText(){const t=$('typed').value;if(t){cmd('TYPE|'+t);$('typed').value=''}}
function imagePoint(e){const r=$('screen').getBoundingClientRect();if(!r.width||!r.height)return null;const x=(e.clientX-r.left)/r.width,y=(e.clientY-r.top)/r.height;if(x<0||x>1||y<0||y>1)return null;return{x:Math.max(0,Math.min(1,x)),y:Math.max(0,Math.min(1,y))}}
const img=$('screen');
img.addEventListener('pointerdown',e=>{const p=imagePoint(e);if(!p)return;gestureStart=p;img.setPointerCapture(e.pointerId);e.preventDefault()});
img.addEventListener('pointerup',e=>{if(!gestureStart)return;const p=imagePoint(e);if(p){const d=Math.hypot(p.x-gestureStart.x,p.y-gestureStart.y);if(d>.018)cmd('SWIPE|'+gestureStart.x+'|'+gestureStart.y+'|'+p.x+'|'+p.y+'|180');else cmd('TAP|'+p.x+'|'+p.y)}gestureStart=null;e.preventDefault()});
img.addEventListener('pointercancel',()=>gestureStart=null);img.addEventListener('contextmenu',e=>e.preventDefault());
</script></body></html>
""".trimIndent()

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
        streaming.set(false); streamOut = null; latestFrame = null
        runCatching { virtualDisplay?.release() }; virtualDisplay = null
        runCatching { reader?.close() }; reader = null
        runCatching { projection?.stop() }; projection = null
        imageThread?.quitSafely(); imageThread = null
    }

    private fun stopAll() {
        stopAudio()
        stopProjection()
        runCatching { server?.close() }; server = null; worker = null
        runCatching { httpServer?.close() }; httpServer = null; httpWorker = null
        latestFrame = null
        runCatching { discoverySocket?.close() }; discoverySocket = null; discoveryWorker = null
    }

    override fun onDestroy() { stopAll(); super.onDestroy() }
    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val PORT = 45821
        const val DISCOVERY_PORT = 45822
        const val HTTP_PORT = 8080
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