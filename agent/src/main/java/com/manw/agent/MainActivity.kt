package com.manw.agent

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.graphics.BitmapFactory
import androidx.compose.ui.graphics.asImageBitmap
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections

private val Red = Color(0xFFFF2638)
private val Bg = Color(0xFF070709)
private val Panel = Color(0xFF171014)

class MainActivity : ComponentActivity() {
    private val prefs by lazy { getSharedPreferences(ManwAgentService.PREFS, MODE_PRIVATE) }
    private val pin: String by lazy {
        prefs.getString(ManwAgentService.KEY_PIN, null)
            ?: (100000 + java.security.SecureRandom().nextInt(900000)).toString()
                .also { prefs.edit().putString(ManwAgentService.KEY_PIN, it).apply() }
    }
    private val projectionLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val service = Intent(this, ManwAgentService::class.java)
                .putExtra(ManwAgentService.EXTRA_RESULT_CODE, result.resultCode)
                .putExtra(ManwAgentService.EXTRA_PROJECTION_DATA, result.data)
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(service) else startService(service)
        }
    }
    private val wallpaperPicker = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) runCatching {
            contentResolver.openInputStream(uri)?.use { input ->
                java.io.File(filesDir, "app_wallpaper").outputStream().use { output -> input.copyTo(output) }
            }
            recreate()
        }
    }
    private val audioPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) runCatching {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            prefs.edit().putString("selected_audio_uri", uri.toString()).apply()
        }
    }
    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startLocalService()
    }

    private fun startLocalService() {
        val service = Intent(this, ManwAgentService::class.java)
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(service) else startService(service)
    }

    private fun requestScreenShare() {
        val manager = getSystemService(MediaProjectionManager::class.java)
        projectionLauncher.launch(manager.createScreenCaptureIntent())
    }

    private fun localUrls(): String = runCatching {
        val addresses = Collections.list(NetworkInterface.getNetworkInterfaces())
            .flatMap { Collections.list(it.inetAddresses) }
            .filterIsInstance<Inet4Address>()
            .filter { !it.isLoopbackAddress && it.isSiteLocalAddress }
            .mapNotNull { it.hostAddress }
            .distinct()
        if (addresses.isEmpty()) "شغّل نقطة الاتصال ثم اضغط تحديث الرابط"
        else addresses.joinToString("\n") { "http://$it:${ManwAgentService.HTTP_PORT}" }
    }.getOrDefault("تعذر قراءة عنوان الشبكة؛ حدّث الرابط بعد تشغيل نقطة الاتصال")

    private fun copyUrl(value: String) {
        val first = value.lines().firstOrNull { it.startsWith("http://") } ?: return
        val clipboard = getSystemService(ClipboardManager::class.java)
        clipboard.setPrimaryClip(ClipData.newPlainText("MANW local URL", first))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            var urls by remember { mutableStateOf(localUrls()) }
            var message by remember { mutableStateOf("جاهز للتشغيل") }
            var unlocked by remember { mutableStateOf(false) }
            var password by remember { mutableStateOf("") }
            var passwordError by remember { mutableStateOf("") }
            var settingsOpen by remember { mutableStateOf(false) }
            MaterialTheme(colorScheme = darkColorScheme(primary = Red, background = Bg, surface = Panel)) {
                if (!unlocked) {
                    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).imePadding().background(Bg).padding(24.dp), verticalArrangement = Arrangement.Center) {
                        Text("☠ 𝑴𝑨𝑵𝑾𓄿𝑨𝑯𝑴𝑬𝑫", color = Red, fontSize = 26.sp, fontWeight = FontWeight.Black)
                        Spacer(Modifier.height(24.dp))
                        Text("أدخل كلمة سر التطبيق", color = Color.White, fontSize = 18.sp)
                        Spacer(Modifier.height(12.dp))
                        OutlinedTextField(value = password, onValueChange = { password = it; passwordError = "" },
                            modifier = Modifier.fillMaxWidth(), singleLine = true, label = { Text("كلمة السر") },
                            visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation())
                        Spacer(Modifier.height(12.dp))
                        Button(onClick = {
                            val digest = java.security.MessageDigest.getInstance("SHA-256")
                                .digest(("MANW::2026::local::" + password).toByteArray()).joinToString("") { "%02x".format(it) }
                            if (digest == "35337c984d42bc8ce20b5539512e1e1835bda0f2d1a436044f28357db76e8706") {
                                unlocked = true; password = ""; passwordError = ""
                            } else passwordError = "كلمة السر غير صحيحة"
                        }, modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.buttonColors(containerColor = Red)) { Text("دخول") }
                        if (passwordError.isNotBlank()) Text(passwordError, color = Red)
                    }
                } else {
                Box(Modifier.fillMaxSize().background(Bg)) {
                    val appWallpaper = java.io.File(filesDir, "app_wallpaper")
                    val customBitmap = remember(appWallpaper.exists(), appWallpaper.lastModified()) {
                        if (appWallpaper.exists()) runCatching { BitmapFactory.decodeFile(appWallpaper.absolutePath)?.asImageBitmap() }.getOrNull() else null
                    }
                    if (customBitmap != null) {
                        Image(bitmap = customBitmap, contentDescription = "خلفية التطبيق", contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize().alpha(0.42f))
                    } else {
                        Image(painter = painterResource(id = R.drawable.manw_hacker_bg), contentDescription = null,
                            contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize().alpha(0.34f))
                    }
                    Column(
                        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).imePadding().background(Color(0x99070709)).padding(18.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                    Text("☠ 𝑴𝑨𝑵𝑾𓄿𝑨𝑯𝑴𝑬𝑫", color = Red, fontSize = 27.sp, fontWeight = FontWeight.Black)
                    Text("LOCAL CONTROL TERMINAL // NO INTERNET", color = Color.LightGray, fontSize = 11.sp)
                    Card(colors = CardDefaults.cardColors(containerColor = Panel), modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                                Text("الإعدادات", color = Red, fontWeight = FontWeight.Bold)
                                TextButton(onClick = { settingsOpen = !settingsOpen }) { Text(if (settingsOpen) "إغلاق" else "فتح الإعدادات", color = Color.White) }
                            }
                            if (settingsOpen) {
                                OutlinedButton(onClick = { wallpaperPicker.launch("image/*") }, modifier = Modifier.fillMaxWidth()) {
                                    Text("تغيير خلفية التطبيق", color = Red)
                                }
                                OutlinedButton(onClick = { audioPicker.launch(arrayOf("audio/*")) }, modifier = Modifier.fillMaxWidth()) {
                                    Text("اختيار ملف الصوت للموقع", color = Red)
                                }
                                Text("يتم حفظ الخلفية وملف الصوت على هذا الهاتف. تشغيل الصوت وإيقافه يتم من لوحة الموقع بعد اختيار الملف هنا.", color = Color.Gray, fontSize = 11.sp)
                            }
                        }
                    }
                    Card(colors = CardDefaults.cardColors(containerColor = Panel), shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("رابط لوحة التحكم", color = Red, fontWeight = FontWeight.Bold)
                            Text(urls, color = Color.White, fontSize = 15.sp)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(onClick = { urls = localUrls() }) { Text("تحديث الرابط", color = Red) }
                                Button(onClick = { copyUrl(urls); message = "تم نسخ أول رابط إلى الحافظة" }, colors = ButtonDefaults.buttonColors(containerColor = Red)) { Text("نسخ الرابط") }
                            }
                            Text("افتح الرابط في Chrome من الهاتف المتصل بنقطة الاتصال نفسها.", color = Color.Gray, fontSize = 11.sp)
                        }
                    }
                    Card(colors = CardDefaults.cardColors(containerColor = Panel), modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("رمز الربط", color = Red, fontWeight = FontWeight.Bold)
                            Text(pin, color = Color.White, fontSize = 38.sp, fontWeight = FontWeight.Black)
                            Text("أدخله في صفحة MANW داخل Chrome. لا تشاركه مع أجهزة غير موثوقة.", color = Color.Gray, fontSize = 11.sp)
                        }
                    }
                    Button(onClick = {
                        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                            message = "اسمح بالإشعارات ليظهر إشعار الجلسة"
                        } else {
                            startLocalService()
                            message = "السيرفر المحلي يعمل بإشعار ظاهر"
                            urls = localUrls()
                        }
                    }, modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.buttonColors(containerColor = Red)) {
                        Text("تشغيل لوحة التحكم المحلية")
                    }
                    OutlinedButton(onClick = { requestScreenShare() }, modifier = Modifier.fillMaxWidth()) {
                        Text("السماح بمشاركة الشاشة", color = Red)
                    }
                    OutlinedButton(onClick = { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }, modifier = Modifier.fillMaxWidth()) {
                        Text("تفعيل إذن التحكم باللمس", color = Red)
                    }
                    OutlinedButton(onClick = {
                        val hotspot = Intent("android.settings.WIFI_TETHER_SETTINGS")
                        if (hotspot.resolveActivity(packageManager) != null) startActivity(hotspot)
                        else startActivity(Intent(Settings.ACTION_WIRELESS_SETTINGS))
                    }, modifier = Modifier.fillMaxWidth()) {
                        Text("فتح إعدادات نقطة الاتصال", color = Red)
                    }
                    OutlinedButton(onClick = {
                        startService(Intent(this@MainActivity, ManwAgentService::class.java).setAction(ManwAgentService.ACTION_STOP))
                        message = "تم إيقاف لوحة التحكم ومشاركة الشاشة"
                    }, modifier = Modifier.fillMaxWidth()) {
                        Text("إيقاف الجلسة", color = Red)
                    }
                    Text("لا يبدأ بث الشاشة إلا بعد موافقتك من نافذة أندرويد. التحكم باللمس يتطلب تفعيل خدمة إمكانية الوصول يدويًا. يظهر إشعار دائم أثناء التشغيل.", color = Color.Gray, fontSize = 11.sp)
                    Text(message, color = Color(0xFF57E389), fontSize = 13.sp)
                    }
                }
                }
            }
        }
    }
}