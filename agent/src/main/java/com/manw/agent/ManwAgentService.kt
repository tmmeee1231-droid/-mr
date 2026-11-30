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
                val length = (headers["content-length"] ?: "0").toIntOrNull()?.coerceIn(0, 4096) ?: 0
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
                    method == "POST" && path == "/api/auth" -> {
                        val expected = getSharedPreferences(PREFS, MODE_PRIVATE).getString(KEY_PIN, "") ?: ""
                        if (body == expected && expected.length == 6) {
                            writeHttp(socket, 200, "application/json", """{"ok":true}""",
                                "Set-Cookie: MANW=$expected; Path=/; SameSite=Strict")
                        } else writeHttp(socket, 401, "application/json", """{"ok":false,"error":"رمز الربط غير صحيح"}""")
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

    private fun dashboardHtml(): String = """
<!doctype html><html lang="ar" dir="rtl"><meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no">
<title>MANW Control</title><style>
*{box-sizing:border-box}body{margin:0;background:#08080b;color:#eee;font-family:Arial,sans-serif}header{padding:18px;background:#140b10;border-bottom:1px solid #b21f32}h1{margin:0;color:#ff2638;letter-spacing:3px}small{color:#aaa}.wrap{padding:14px;max-width:900px;margin:auto}.panel{background:#171116;border:1px solid #38202a;border-radius:14px;padding:13px;margin:12px 0}.row{display:flex;gap:8px;flex-wrap:wrap}input,button{border-radius:9px;padding:12px;border:1px solid #62303a;background:#0c0b0e;color:white;font-size:15px}input{width:100%}button{background:#a9152b;border:0;font-weight:bold;flex:1;min-width:90px}button.alt{background:#292027;border:1px solid #65303b}.screen{width:100%;max-height:68vh;object-fit:contain;background:#000;border-radius:10px;touch-action:none;display:block}.status{color:#62df91;min-height:22px}.hidden{display:none}.hint{color:#aaa;font-size:12px;line-height:1.6}
</style><header><h1>MANW</h1><small>LOCAL REMOTE PANEL // NO INTERNET</small></header><main class="wrap">
<section id="login" class="panel"><b>تسجيل دخول الجلسة</b><p class="hint">أدخل رمز الربط الظاهر داخل تطبيق MANW على الهاتف.</p><input id="pin" inputmode="numeric" maxlength="6" placeholder="رمز الربط - 6 أرقام"><p><button onclick="login()">اتصال</button></p><div id="loginStatus" class="status"></div></section>
<section id="controls" class="hidden"><div class="panel"><div class="row"><button class="alt" onclick="cmd('BACK')">رجوع</button><button class="alt" onclick="cmd('HOME')">الرئيسية</button><button class="alt" onclick="cmd('RECENTS')">التطبيقات</button></div><div class="row"><button class="alt" onclick="cmd('NOTIFICATIONS')">الإشعارات</button><button class="alt" onclick="cmd('QUICK_SETTINGS')">الإعدادات السريعة</button><button class="alt" onclick="cmd('POWER_DIALOG')">الطاقة</button></div><div class="row"><button class="alt" onclick="cmd('VOLUME_UP')">صوت +</button><button class="alt" onclick="cmd('VOLUME_DOWN')">صوت −</button><button class="alt" onclick="cmd('MUTE')">كتم</button><button class="alt" onclick="cmd('OPEN_CAMERA')">فتح الكاميرا</button></div><div class="row"><input id="app" placeholder="اسم حزمة التطبيق مثل com.whatsapp"><button onclick="openApp()">فتح تطبيق</button></div><div class="row"><input id="typed" placeholder="اكتب نصًا لإرساله"><button onclick="typeText()">إرسال</button></div></div>
<div class="panel"><img id="screen" class="screen" alt="بث الشاشة"><p class="status" id="status">بانتظار أول صورة...</p><p class="hint">المس الشاشة للتحكم، واسحب لتحريكها. المشاركة مستمرة فقط بموافقة صاحب الهاتف.</p></div></section></main>
<script>
let timer=null;const $=id=>document.getElementById(id);
async function login(){let pin=$('pin').value.trim();if(!/^\d{6}$/.test(pin)){$('loginStatus').textContent='أدخل رمزًا من 6 أرقام';return}
try{let r=await fetch('/api/auth',{method:'POST',body:pin});if(!r.ok)throw Error('رمز الربط غير صحيح');$('login').classList.add('hidden');$('controls').classList.remove('hidden');refresh();timer=setInterval(refresh,450);$('status').textContent='تم الاتصال باللوحة المحلية'}catch(e){$('loginStatus').textContent=e.message}}
async function refresh(){$('screen').src='/api/frame?ts='+Date.now()}
async function cmd(c){try{let r=await fetch('/api/cmd',{method:'POST',body:c});if(!r.ok)throw Error('تعذر تنفيذ الأمر؛ تحقق من تفعيل إذن التحكم');$('status').textContent='تم إرسال الأمر'}catch(e){$('status').textContent=e.message}}
function openApp(){let p=$('app').value.trim();if(/^[A-Za-z0-9_]+(\.[A-Za-z0-9_]+)+$/.test(p))cmd('OPEN_APP|'+p);else $('status').textContent='اسم الحزمة غير صحيح'}
function typeText(){let t=$('typed').value;if(t){cmd('TYPE|'+t);$('typed').value=''}}
let start=null;const img=$('screen');
img.addEventListener('pointerdown',e=>{const r=img.getBoundingClientRect();start={x:(e.clientX-r.left)/r.width,y:(e.clientY-r.top)/r.height};img.setPointerCapture(e.pointerId)});
img.addEventListener('pointerup',e=>{if(!start)return;const r=img.getBoundingClientRect(),x=(e.clientX-r.left)/r.width,y=(e.clientY-r.top)/r.height;const dx=x-start.x,dy=y-start.y;if(Math.hypot(dx,dy)>.025)cmd('SWIPE|'+start.x+'|'+start.y+'|'+x+'|'+y+'|400');else cmd('TAP|'+x+'|'+y);start=null});
</script></html>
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