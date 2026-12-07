package com.apichat.cartranslator

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle

class MainActivity : ComponentActivity() {

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { granted ->
        if (granted[Manifest.permission.RECORD_AUDIO] == true) startService()
        else ConversationRepo.message.value = "ต้องอนุญาตไมโครโฟนก่อนจึงจะใช้งานได้"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Surface(Modifier.fillMaxSize(), color = Color(0xFF101418)) {
                    Screen(onStart = ::requestAndStart, onStop = ::stopService)
                }
            }
        }
    }

    private fun requestAndStart() {
        val perms = buildList {
            add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
        }
        val missing = perms.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) startService() else permLauncher.launch(missing.toTypedArray())
    }

    private fun startService() {
        ConversationRepo.message.value = ""
        ContextCompat.startForegroundService(this, Intent(this, TranslatorService::class.java))
    }

    private fun stopService() {
        stopService(Intent(this, TranslatorService::class.java))
    }
}

@Composable
private fun Screen(onStart: () -> Unit, onStop: () -> Unit) {
    val lines by ConversationRepo.lines.collectAsStateWithLifecycle()
    val status by ConversationRepo.status.collectAsStateWithLifecycle()
    val partial by ConversationRepo.partial.collectAsStateWithLifecycle()
    val message by ConversationRepo.message.collectAsStateWithLifecycle()
    val speak by ConversationRepo.speakAloud.collectAsStateWithLifecycle()
    val mode by ConversationRepo.mode.collectAsStateWithLifecycle()
    val musicFriendly by ConversationRepo.musicFriendly.collectAsStateWithLifecycle()
    val offline by ConversationRepo.offline.collectAsStateWithLifecycle()
    val engineInfo by ConversationRepo.engineInfo.collectAsStateWithLifecycle()
    val rate by ConversationRepo.speechRate.collectAsStateWithLifecycle()
    val active = status == Status.LISTENING || status == Status.SPEAKING || status == Status.PREPARING

    Column(Modifier.fillMaxSize().safeDrawingPadding().padding(16.dp)) {
        // แถบสถานะ
        Row(verticalAlignment = Alignment.CenterVertically) {
            val (label, color) = when (status) {
                Status.LISTENING -> "🎙 กำลังฟัง" to Color(0xFF4CAF50)
                Status.SPEAKING -> "🔊 กำลังพูดคำแปล" to Color(0xFF2196F3)
                Status.PREPARING -> "⏳ กำลังเตรียม" to Color(0xFFFFC107)
                Status.ERROR -> "⚠ เกิดข้อผิดพลาด" to Color(0xFFF44336)
                Status.STOPPED -> "⏸ หยุดอยู่" to Color.Gray
            }
            Text(label, color = color, fontSize = 22.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f))
            Text("พูดออกเสียง", color = Color.White)
            Spacer(Modifier.width(8.dp))
            Switch(checked = speak, onCheckedChange = { ConversationRepo.speakAloud.value = it })
        }

        if (engineInfo.isNotBlank() && active) {
            Text("🎧 $engineInfo", color = Color(0xFFA5D6A7), fontSize = 14.sp,
                modifier = Modifier.padding(top = 4.dp))
        }
        if (offline.isNotBlank() && active) {
            Text(offline, color = Color(0xFF90CAF9), fontSize = 14.sp,
                modifier = Modifier.padding(top = 4.dp))
        }
        if (message.isNotBlank()) {
            Text(message, color = Color(0xFFFFC107), fontSize = 15.sp,
                modifier = Modifier.padding(top = 6.dp))
        }

        // เลือกโหมดภาษา
        Spacer(Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(Mode.AUTO to "อัตโนมัติ", Mode.THAI to "คนพูดไทย", Mode.ENGLISH to "English speaker")
                .forEach { (m, label) ->
                    FilterChip(
                        selected = mode == m,
                        onClick = { ConversationRepo.mode.value = m },
                        label = { Text(label) }
                    )
                }
        }

        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 4.dp)) {
            Text("🎵 ไม่ขัดเพลง YouTube", color = Color.White, modifier = Modifier.weight(1f))
            Switch(checked = musicFriendly, onCheckedChange = { ConversationRepo.musicFriendly.value = it })
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("🐢 ความเร็วเสียง ${"%.2f".format(rate)}x", color = Color.White,
                modifier = Modifier.width(170.dp))
            Slider(
                value = rate,
                onValueChange = { ConversationRepo.speechRate.value = (it * 20).toInt() / 20f },
                valueRange = 0.4f..1.2f,
                modifier = Modifier.weight(1f)
            )
        }

        // ข้อความที่กำลังได้ยิน
        Text(
            if (partial.isBlank()) " " else "…$partial",
            color = Color.LightGray, fontSize = 18.sp,
            modifier = Modifier.padding(vertical = 10.dp)
        )

        // บทสนทนา (ใหม่สุดอยู่บน ตัวอักษรใหญ่ อ่านง่ายในรถ)
        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            items(lines.asReversed()) { line ->
                val bg = if (line.fromThai) Color(0xFF1E3A5F) else Color(0xFF3B2F1E)
                Column(
                    Modifier.fillMaxWidth()
                        .background(bg, RoundedCornerShape(14.dp))
                        .padding(14.dp)
                ) {
                    Text(
                        (if (line.fromThai) "🇹🇭 " else "🇬🇧 ") + line.original,
                        color = Color(0xFFB0BEC5), fontSize = 16.sp
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        (if (line.fromThai) "🇬🇧 " else "🇹🇭 ") + line.translated,
                        color = Color.White, fontSize = 26.sp, fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }

        Spacer(Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Button(
                onClick = { if (active) onStop() else onStart() },
                modifier = Modifier.weight(1f).height(64.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (active) Color(0xFFC62828) else Color(0xFF2E7D32),
                    contentColor = Color.White
                )
            ) { Text(if (active) "หยุด" else "เริ่มแปล", fontSize = 22.sp) }

            OutlinedButton(
                onClick = { ConversationRepo.clear() },
                modifier = Modifier.height(64.dp)
            ) { Text("ล้าง", color = Color.White, fontSize = 18.sp) }
        }
    }
}
