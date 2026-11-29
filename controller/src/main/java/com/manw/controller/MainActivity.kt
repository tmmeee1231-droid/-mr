package com.manw.controller

import android.graphics.BitmapFactory
import android.content.ContentValues
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.Inet4Address
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean

private val Red = Color(0xFFFF2638)
private val Bg = Color(0xFF070709)
private val Panel = Color(0xFF171014)

class MainActivity : ComponentActivity() {
    @Volatile private var streamSocket: Socket? = null
    @Volatile private var commandOutput: OutputStream? = null
    private val streaming = AtomicBoolean(false)

    private fun applyImmersiveMode(enabled: Boolean) {
        WindowCompat.setDecorFitsSystemWindows(window, !enabled)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        if (enabled) {
            controller.hide(WindowInsetsCompat.Type.systemBars())
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        } else controller.show(WindowInsetsCompat.Type.systemBars())
    }

    override fun onDestroy() {
        applyImmersiveMode(false)
        stopScreen()
        super.onDestroy()
    }

    private fun stopScreen() {
        streaming.set(false)
        runCatching { streamSocket?.close() }
        streamSocket = null
        commandOutput = null
    }

    private fun saveScreenshot(bitmap: ImageBitmap): String? {
        if (Build.VERSION.SDK_INT < 29) return null
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "MANW_${System.currentTimeMillis()}.jpg")
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/MANW")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        val saved = runCatching {
            contentResolver.openOutputStream(uri)?.use { output ->
                bitmap.asAndroidBitmap().compress(android.graphics.Bitmap.CompressFormat.JPEG, 94, output)
            } ?: false
        }.getOrDefault(false)
        if (saved) {
            contentResolver.update(uri, ContentValues().apply {
                put(MediaStore.Images.Media.IS_PENDING, 0)
            }, null, null)
            return uri.toString()
        }
        contentResolver.delete(uri, null, null)
        return null
    }

    private fun sendInput(command: String) {
        runCatching {
            val output = commandOutput ?: return
            synchronized(output) {
                output.write((command + "\n").toByteArray(Charsets.UTF_8))
                output.flush()
            }
        }
    }

    private fun readLine(input: java.io.InputStream): String {
        val bytes = ByteArrayOutputStream()
        while (bytes.size() < 256) {
            val b = input.read()
            if (b < 0 || b == 10) break
            if (b != 13) bytes.write(b)
        }
        return bytes.toString(Charsets.UTF_8.name())
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            var ip by remember { mutableStateOf("") }
            var phone by remember { mutableStateOf("") }
            var foundDevice by remember { mutableStateOf("") }
            var pin by remember { mutableStateOf("") }
            var status by remember { mutableStateOf("DISCONNECTED") }
            var busy by remember { mutableStateOf(false) }
            var fullscreen by remember { mutableStateOf(false) }
            var connected by remember { mutableStateOf(false) }
            var screen by remember { mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null) }
            var textToSend by remember { mutableStateOf("") }
            var appPackage by remember { mutableStateOf("") }

            fun connectScreen() {
                if (ip.isBlank() || pin.length != 6 || busy) {
                    status = "ابحث عن الجهاز برقم الهاتف ثم أدخل رمز الربط"
                    return
                }
                busy = true
                status = "CONNECTING..."
                streaming.set(true)
                Thread {
                    try {
                        Socket().use { socket ->
                            socket.connect(InetSocketAddress(ip.trim(), 45821), 7000)
                            socket.tcpNoDelay = true
                            socket.soTimeout = 15000
                            streamSocket = socket
                            val input = socket.getInputStream()
                            val output = socket.getOutputStream()
                            commandOutput = output
                            output.write("PAIR|$pin\nSCREEN\n".toByteArray(Charsets.UTF_8))
                            output.flush()
                            val paired = readLine(input)
                            check(paired == "PAIRED") { if (paired == "DENIED") "رمز الربط غير صحيح" else "فشل الربط: $paired" }
                            val ready = readLine(input)
                            check(ready == "SCREEN_READY") { if (ready == "NO_PROJECTION") "وافق على مشاركة الشاشة في الهاتف الآخر أولاً" else "الشاشة غير جاهزة: $ready" }
                            runOnUiThread { busy = false; connected = true; status = "تم الاتصال؛ في انتظار أول صورة من الهاتف..." }
                            var firstFrame = true
                            while (!socket.isClosed) {
                                val header = ByteArray(4)
                                var got = 0
                                while (got < 4) {
                                    val n = input.read(header, got, 4 - got)
                                    if (n < 0) return@Thread
                                    got += n
                                }
                                val size = ((header[0].toInt() and 255) shl 24) or
                                    ((header[1].toInt() and 255) shl 16) or
                                    ((header[2].toInt() and 255) shl 8) or
                                    (header[3].toInt() and 255)
                                if (size !in 1..2_000_000) error("إطار شاشة غير صالح")
                                val bytes = ByteArray(size)
                                var offset = 0
                                while (offset < size) {
                                    val n = input.read(bytes, offset, size - offset)
                                    if (n < 0) return@Thread
                                    offset += n
                                }
                                val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: continue
                                if (firstFrame) {
                                    firstFrame = false
                                    socket.soTimeout = 0
                                    runOnUiThread { status = "الشاشة تعمل • التحكم جاهز" }
                                }
                                runOnUiThread { screen = bitmap.asImageBitmap() }
                            }
                        }
                    } catch (e: Exception) {
                        runOnUiThread { status = e.message ?: "انقطع الاتصال"; connected = false; busy = false; screen = null }
                    } finally {
                        val wasActive = streaming.getAndSet(false)
                        commandOutput = null
                        streamSocket = null
                        if (wasActive) runOnUiThread { connected = false; busy = false; screen = null; if (status == "الشاشة تعمل • التحكم جاهز" || status.startsWith("تم الاتصال")) status = "انقطع بث الشاشة؛ أعد الاتصال" }
                    }
                }.start()
            }

            fun discoverPhone() {
                val wanted = phone.filter { it.isDigit() || it == '+' }
                if (wanted.length < 8 || busy) {
                    status = "اكتب رقم الهاتف المسجّل على الجهاز الآخر"
                    return
                }
                busy = true
                foundDevice = ""
                status = "جاري البحث داخل نقطة الاتصال..."
                Thread {
                    var foundIp: String? = null
                    var foundName = ""
                    try {
                        DatagramSocket().use { udp ->
                            udp.broadcast = true
                            udp.soTimeout = 2800
                            val destinations = LinkedHashSet<InetAddress>()
                            destinations.add(InetAddress.getByName("255.255.255.255"))
                            runCatching {
                                Collections.list(NetworkInterface.getNetworkInterfaces()).forEach { ni ->
                                    ni.interfaceAddresses.mapNotNull { it.broadcast }.forEach { destinations.add(it) }
                                }
                            }
                            val request = "MANW_DISCOVER|$wanted".toByteArray(Charsets.UTF_8)
                            destinations.forEach { address ->
                                runCatching { udp.send(DatagramPacket(request, request.size, address, 45822)) }
                            }
                            val buffer = ByteArray(512)
                            val packet = DatagramPacket(buffer, buffer.size)
                            try {
                                udp.receive(packet)
                                val response = String(packet.data, packet.offset, packet.length, Charsets.UTF_8).split("|")
                                if (response.size >= 5 && response[0] == "MANW_FOUND" && response[1] == wanted) {
                                    foundName = response[2]
                                    foundIp = response[3]
                                }
                            } catch (_: java.net.SocketTimeoutException) { }
                        }
                    } catch (_: Exception) { }
                    runOnUiThread {
                        busy = false
                        if (foundIp != null) {
                            ip = foundIp!!
                            foundDevice = foundName
                            status = "تم العثور على الجهاز: $foundName • $ip"
                            if (pin.length == 6) {
                                status = "تم العثور على الهاتف؛ جاري فتح التحكم تلقائيًا..."
                                connectScreen()
                            }
                        } else {
                            status = "لم يتم العثور عليه. تأكد أن الهاتفين على نفس نقطة الاتصال والاستقبال يعمل."
                        }
                    }
                }.start()
            }

            MaterialTheme(colorScheme = darkColorScheme(primary = Red, background = Bg, surface = Panel)) {
                if (fullscreen && connected) {
                    Box(Modifier.fillMaxSize().background(Color.Black)) {
                        screen?.let { bitmap ->
                            Image(bitmap, contentDescription = "شاشة الهاتف البعيد",
                                modifier = Modifier.fillMaxSize()
                                    .pointerInput(Unit) {
                                        detectTapGestures { p ->
                                            sendInput("TAP|"+(p.x/size.width)+"|"+(p.y/size.height))
                                        }
                                    }
                                    .pointerInput(Unit) {
                                        var start = Offset.Zero
                                        var end = Offset.Zero
                                        detectDragGestures(
                                            onDragStart = { start = it; end = it },
                                            onDrag = { change, _ -> end = change.position },
                                            onDragEnd = {
                                                sendInput("SWIPE|"+(start.x/size.width)+"|"+(start.y/size.height)+"|"+(end.x/size.width)+"|"+(end.y/size.height)+"|400")
                                            }
                                        )
                                    },
                                contentScale = ContentScale.FillBounds
                            )
                        }
                        Row(Modifier.align(androidx.compose.ui.Alignment.TopCenter).fillMaxWidth()
                            .background(Color(0xCC09090B)).padding(6.dp),
                            horizontalArrangement = Arrangement.SpaceEvenly) {
                            TextButton(onClick = { sendInput("BACK") }) { Text("رجوع", color = Color.White) }
                            TextButton(onClick = { sendInput("HOME") }) { Text("الرئيسية", color = Color.White) }
                            TextButton(onClick = { sendInput("RECENTS") }) { Text("التطبيقات", color = Color.White) }
                            TextButton(onClick = { sendInput("NOTIFICATIONS") }) { Text("الإشعارات", color = Color.White) }
                            TextButton(onClick = { fullscreen = false; applyImmersiveMode(false) }) { Text("خروج", color = Red) }
                        }
                        Text("MANW • LIVE", Modifier.align(androidx.compose.ui.Alignment.BottomStart)
                            .background(Color(0xAA09090B)).padding(8.dp), color = Color.White, fontSize = 10.sp)
                    }
                } else {
                    Column(Modifier.fillMaxSize().background(Bg).padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("MANW", color = Red, fontSize = 32.sp, fontWeight = FontWeight.Black)
                        Text("CONTROLLER // FULL REMOTE VIEW", color = Color.LightGray, fontSize = 11.sp)
                        OutlinedTextField(phone, { value ->
                            phone = value.filter { ch -> ch.isDigit() || ch == '+' }.take(16)
                        }, label = { Text("رقم الهاتف المسجّل في MANW Agent") }, singleLine = true, modifier = Modifier.fillMaxWidth(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                            Button(onClick = { discoverPhone() }, enabled = !busy, colors = ButtonDefaults.buttonColors(containerColor = Red)) { Text("البحث عن الجهاز") }
                            if (foundDevice.isNotBlank()) Text(foundDevice, color = Color(0xFF57E389), fontSize = 11.sp)
                        }
                        if (ip.isNotBlank()) Text("عنوان الجهاز المحلي: $ip", color = Color.Gray, fontSize = 11.sp)
                        OutlinedTextField(pin, { value ->
                            pin = value.filter(Char::isDigit).take(6)
                            if (phone.filter { ch -> ch.isDigit() || ch == '+' }.length >= 8 && pin.length == 6) discoverPhone()
                        }, label = { Text("رمز الربط (6 أرقام)") }, singleLine = true, modifier = Modifier.fillMaxWidth(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = { connectScreen() }, enabled = !busy && !connected,
                                colors = ButtonDefaults.buttonColors(containerColor = Red)) { Text(if (busy) "جاري الاتصال" else "فتح الشاشة") }
                            OutlinedButton(onClick = { stopScreen(); connected = false; busy = false; screen = null; status = "STOPPED" }) { Text("إيقاف", color = Red) }
                            if (connected) OutlinedButton(onClick = { fullscreen = true; applyImmersiveMode(true) }) { Text("ملء الشاشة", color = Red) }
                        }
                        Text(status, color = if (connected) Color(0xFF57E389) else Color.White)
                        Card(colors = CardDefaults.cardColors(containerColor = Panel), modifier = Modifier.fillMaxWidth().weight(1f)) {
                            Box(Modifier.fillMaxSize().padding(4.dp)) {
                                if (screen != null) {
                                    Image(screen!!, contentDescription = "شاشة الهاتف",
                                        modifier = Modifier.fillMaxSize()
                                            .pointerInput(Unit) {
                                                detectTapGestures { p -> sendInput("TAP|"+(p.x/size.width)+"|"+(p.y/size.height)) }
                                            }
                                            .pointerInput(Unit) {
                                                var start = Offset.Zero
                                                var end = Offset.Zero
                                                detectDragGestures(onDragStart = { start = it; end = it },
                                                    onDrag = { change, _ -> end = change.position },
                                                    onDragEnd = { sendInput("SWIPE|"+(start.x/size.width)+"|"+(start.y/size.height)+"|"+(end.x/size.width)+"|"+(end.y/size.height)+"|400") })
                                            }, contentScale = ContentScale.FillBounds)
                                } else Text("ستظهر الشاشة هنا بعد موافقة صاحب الهاتف", color = Color.Gray)
                            }
                        }
                        OutlinedTextField(textToSend, { textToSend = it }, label = { Text("اكتب نصًا لإرساله للهاتف") },
                            modifier = Modifier.fillMaxWidth(), singleLine = true)
                        Button(onClick = { if (textToSend.isNotEmpty()) { sendInput("TYPE|"+textToSend); textToSend = "" } },
                            enabled = connected && textToSend.isNotEmpty(), modifier = Modifier.fillMaxWidth(),
                            colors = ButtonDefaults.buttonColors(containerColor = Red)) { Text("إرسال النص") }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = { sendInput("BACK") }, enabled = connected) { Text("رجوع") }
                            OutlinedButton(onClick = { sendInput("HOME") }, enabled = connected) { Text("الرئيسية") }
                            OutlinedButton(onClick = { sendInput("RECENTS") }, enabled = connected) { Text("التطبيقات") }
                            OutlinedButton(onClick = { sendInput("NOTIFICATIONS") }, enabled = connected) { Text("الإشعارات") }
                            OutlinedButton(onClick = { sendInput("QUICK_SETTINGS") }, enabled = connected) { Text("الإعدادات السريعة") }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = { sendInput("VOLUME_UP") }, enabled = connected) { Text("صوت +") }
                            OutlinedButton(onClick = { sendInput("VOLUME_DOWN") }, enabled = connected) { Text("صوت −") }
                            OutlinedButton(onClick = { sendInput("MUTE") }, enabled = connected) { Text("كتم") }
                            OutlinedButton(onClick = { sendInput("POWER_DIALOG") }, enabled = connected) { Text("الطاقة") }
                        }
                        OutlinedTextField(
                            value = appPackage,
                            onValueChange = { appPackage = it.filter { ch -> ch.isLetterOrDigit() || ch == '.' || ch == '_' }.take(120) },
                            label = { Text("اسم حزمة التطبيق (مثال: com.whatsapp)") },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = { if (appPackage.contains('.')) sendInput("OPEN_APP|$appPackage") },
                                enabled = connected && appPackage.contains('.'),
                                colors = ButtonDefaults.buttonColors(containerColor = Red)) { Text("فتح التطبيق") }
                            OutlinedButton(onClick = { sendInput("OPEN_CAMERA") }, enabled = connected) { Text("فتح الكاميرا") }
                            OutlinedButton(onClick = {
                                val current = screen
                                if (current != null) Thread {
                                    val saved = saveScreenshot(current)
                                    runOnUiThread {
                                        status = if (saved != null) "تم حفظ لقطة الشاشة في Pictures/MANW" else "تعذر حفظ اللقطة على هذا الإصدار"
                                    }
                                }.start()
                            }, enabled = connected && screen != null) { Text("حفظ لقطة") }
                        }
                        Text("فتح الكاميرا يعرض تطبيق الكاميرا على الهاتف الآخر؛ التصوير يتم من واجهته وبعلم صاحبه.", color = Color.Gray, fontSize = 10.sp)
                        Text("اللمس والسحب وفتح التطبيقات يتطلب تفعيل خدمة إمكانية الوصول على الهاتف الهدف.", color = Color.Gray, fontSize = 10.sp)
                    }
                }
            }
        }
    }
}