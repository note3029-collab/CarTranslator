package com.apichat.cartranslator

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

data class Line(
    val original: String,
    val translated: String,
    val fromThai: Boolean,
    val time: Long = System.currentTimeMillis(),
)

enum class Status { STOPPED, PREPARING, LISTENING, SPEAKING, ERROR }

/** AUTO = ตรวจจับภาษาเอง, THAI/ENGLISH = บังคับว่าคนที่พูดตอนนี้ใช้ภาษาอะไร (แม่นกว่า) */
enum class Mode { AUTO, THAI, ENGLISH }

/** ที่เก็บข้อมูลกลาง ให้ Service เขียน และหน้าจอคอยอ่าน */
object ConversationRepo {
    val lines = MutableStateFlow<List<Line>>(emptyList())
    val status = MutableStateFlow(Status.STOPPED)
    val partial = MutableStateFlow("")
    val message = MutableStateFlow("")
    val speakAloud = MutableStateFlow(true)
    val mode = MutableStateFlow(Mode.AUTO)
    val offline = MutableStateFlow("")
    val engineInfo = MutableStateFlow("")
    /** ความเร็วเสียงพูด 1.0 = ปกติ */
    val speechRate = MutableStateFlow(0.75f)
    /** ไม่ขัดเพลง: ไม่ให้ตัวฟังเสียงไปหยุดเพลง YouTube และลดเสียงเพลงลงแค่ตอนพูดคำแปล */
    val musicFriendly = MutableStateFlow(true)

    fun add(line: Line) = lines.update { (it + line).takeLast(200) }
    fun clear() { lines.value = emptyList() }
}
