package com.apichat.cartranslator

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.ParcelFileDescriptor
import android.view.KeyEvent
import java.io.IOException
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import java.util.Locale

/**
 * Foreground Service ที่ฟังเสียงวนไปเรื่อย ๆ -> แปล -> อ่านออกเสียง
 * ยังทำงานต่อได้แม้จะล็อกจอหรือสลับไปแอปอื่น (มีแจ้งเตือนค้างไว้ตลอด)
 */
class TranslatorService : Service() {

    companion object {
        private const val TAG = "CarTranslator"
        private const val CHANNEL = "translator"
        private const val NOTIF_ID = 1
        const val ACTION_STOP = "stop"
        private val THAI_CHARS = Regex("[฀-๿]")
        private val TH = Locale("th", "TH")
        private val EN = Locale.US
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var recognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private lateinit var enToTh: Translator
    private lateinit var thToEn: Translator
    private var wakeLock: PowerManager.WakeLock? = null
    private var running = false
    private var mutedNotif = false

    // --- โหมดไม่ขัดเพลง ---
    private val audioManager by lazy { getSystemService(Context.AUDIO_SERVICE) as AudioManager }
    private val speechAttrs = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE) // แบบเดียวกับ Google Maps
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()
    private val duckRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
        .setAudioAttributes(speechAttrs)
        .build()
    @Volatile private var micRunning = false
    private var micThread: Thread? = null
    private var pipeFailures = 0
    private var lastWasPipe = false
    @Volatile private var offlineReady = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (running) return START_STICKY
        running = true

        startAsForeground()
        acquireWakeLock()
        muteRecognizerBeep()
        initTts()

        // เริ่มฟังได้ทันที ระหว่างรอโมเดลออฟไลน์จะใช้การแปลออนไลน์ไปก่อน
        startListening()
        scope.launch {
            var attempt = 0
            while (running && !offlineReady) {
                attempt++
                ConversationRepo.offline.value = "⏳ กำลังโหลดโมเดลออฟไลน์ (ครั้งที่ $attempt) • ระหว่างนี้แปลออนไลน์"
                try {
                    withTimeout(5 * 60 * 1000L) { prepareTranslators() }
                    offlineReady = true
                    ConversationRepo.offline.value = "✓ แปลออฟไลน์พร้อม"
                } catch (e: CancellationException) {
                    if (!running) break
                    ConversationRepo.offline.value = "⚠ โหลดโมเดลออฟไลน์ช้าเกินไป จะลองใหม่"
                    delay(30_000)
                } catch (e: Exception) {
                    ConversationRepo.offline.value = "⚠ โหลดโมเดลออฟไลน์ไม่ได้ (${e.javaClass.simpleName}) จะลองใหม่"
                    delay(30_000)
                }
            }
        }
        return START_STICKY
    }

    // ---------- Foreground / ระบบ ----------

    private fun startAsForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "กำลังแปล", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val openApp = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, TranslatorService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        val notif: Notification = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("แปลในรถ กำลังฟังอยู่")
            .setContentText("ไทย ⇄ อังกฤษ")
            .setContentIntent(openApp)
            .addAction(0, "หยุด", stop)
            .setOngoing(true)
            .build()
        ServiceCompat.startForeground(
            this, NOTIF_ID, notif,
            if (Build.VERSION.SDK_INT >= 30) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
        )
    }

    private fun acquireWakeLock() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "CarTranslator:listen").apply {
            acquire(4 * 60 * 60 * 1000L) // สูงสุด 4 ชั่วโมงต่อครั้ง
        }
    }

    /** SpeechRecognizer จะส่งเสียง "ติ๊ง" ทุกครั้งที่เริ่มฟังใหม่ ปิดเสียงไว้ระหว่างใช้งาน */
    private fun muteRecognizerBeep() {
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            am.adjustStreamVolume(AudioManager.STREAM_NOTIFICATION, AudioManager.ADJUST_MUTE, 0)
            mutedNotif = true
        } catch (e: SecurityException) {
            // บางเครื่องไม่ให้ปรับถ้าเปิดโหมดห้ามรบกวนอยู่ ก็ข้ามไป
        }
    }

    private fun unmuteBeep() {
        if (!mutedNotif) return
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            am.adjustStreamVolume(AudioManager.STREAM_NOTIFICATION, AudioManager.ADJUST_UNMUTE, 0)
        } catch (_: SecurityException) { }
    }

    // ---------- แปลภาษา (ML Kit บนเครื่อง) ----------

    private suspend fun prepareTranslators() {
        if (::enToTh.isInitialized) enToTh.close()
        if (::thToEn.isInitialized) thToEn.close()
        enToTh = Translation.getClient(
            TranslatorOptions.Builder()
                .setSourceLanguage(TranslateLanguage.ENGLISH)
                .setTargetLanguage(TranslateLanguage.THAI).build()
        )
        thToEn = Translation.getClient(
            TranslatorOptions.Builder()
                .setSourceLanguage(TranslateLanguage.THAI)
                .setTargetLanguage(TranslateLanguage.ENGLISH).build()
        )
        val cond = DownloadConditions.Builder().build() // อนุญาตให้ใช้เน็ตมือถือได้
        enToTh.downloadModelIfNeeded(cond).await()
        thToEn.downloadModelIfNeeded(cond).await()
    }

    // ---------- อ่านออกเสียง ----------

    private fun initTts() {
        tts = TextToSpeech(this) { st ->
            ttsReady = st == TextToSpeech.SUCCESS
            tts?.setAudioAttributes(speechAttrs)
            if (ttsReady) {
                val r = tts?.isLanguageAvailable(TH) ?: TextToSpeech.LANG_NOT_SUPPORTED
                if (r < TextToSpeech.LANG_AVAILABLE) {
                    ConversationRepo.message.value =
                        "เครื่องยังไม่มีเสียงอ่านภาษาไทย: ตั้งค่า > การช่วยเหลือพิเศษ > เอาต์พุตการอ่านออกเสียง > ติดตั้งภาษาไทย"
                }
            }
        }
        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) {}
            override fun onDone(id: String?) { abandonDuck(); scope.launch { if (running) startListening() } }
            @Deprecated("Deprecated in Java")
            override fun onError(id: String?) { abandonDuck(); scope.launch { if (running) startListening() } }
        })
    }

    private fun speak(text: String, locale: Locale) {
        val t = tts
        if (t == null || !ttsReady) { startListening(); return }
        t.language = locale
        t.setSpeechRate(ConversationRepo.speechRate.value)
        // ลดเสียงเพลงลงชั่วคราวระหว่างพูดคำแปล (ไม่หยุดเพลง) แล้วคืนเสียงเมื่อพูดจบ
        audioManager.requestAudioFocus(duckRequest)
        ConversationRepo.status.value = Status.SPEAKING
        // ปิดไมค์ระหว่างพูด เพื่อไม่ให้แอปได้ยินเสียงตัวเองแล้วแปลวนซ้ำ
        t.speak(text, TextToSpeech.QUEUE_FLUSH, null, "utt-${System.nanoTime()}")
    }

    // ---------- รู้จำเสียง ----------

    private fun abandonDuck() {
        audioManager.abandonAudioFocusRequest(duckRequest)
    }

    /**
     * วิธีฟังเสียง เรียงจากไม่ขัดเพลงมากสุด -> น้อยสุด
     * แอปจะเช็กเองว่าเพลงหยุดไหม ถ้าหยุดจะขยับไปวิธีถัดไปอัตโนมัติ
     */
    private enum class Engine(val label: String) {
        ON_DEVICE("ฟังบนเครื่อง"),
        CLOUD_PIPE("ฟังออนไลน์ (ส่งเสียงเอง)"),
        CLOUD_RESUME("ฟังออนไลน์ + สั่งเล่นเพลงต่อ"),
        CLOUD("ฟังออนไลน์ปกติ (เพลงอาจหยุด)")
    }

    private fun engineCandidates(): List<Engine> = buildList {
        if (!ConversationRepo.musicFriendly.value) { add(Engine.CLOUD); return@buildList }
        if (Build.VERSION.SDK_INT >= 33 &&
            SpeechRecognizer.isOnDeviceRecognitionAvailable(this@TranslatorService) &&
            !onDeviceBroken) add(Engine.ON_DEVICE)
        if (Build.VERSION.SDK_INT >= 33) add(Engine.CLOUD_PIPE)
        add(Engine.CLOUD_RESUME)
        add(Engine.CLOUD)
    }

    private var engineIndex = 0
    private var onDeviceBroken = false
    private var recognizerEngine: Engine? = null
    private var lastMusicFriendly = true
    private var musicWasActive = false
    private var pauseStrikes = 0
    private var resumeUsedThisCycle = false
    private var cycleStart = 0L
    private var quickFailsAfterResume = 0

    private fun currentEngine(): Engine {
        if (lastMusicFriendly != ConversationRepo.musicFriendly.value) {
            lastMusicFriendly = ConversationRepo.musicFriendly.value
            engineIndex = 0
        }
        val list = engineCandidates()
        if (engineIndex >= list.size) engineIndex = list.size - 1
        return list[engineIndex]
    }

    private fun advanceEngine(reason: String) {
        val list = engineCandidates()
        if (engineIndex < list.size - 1) {
            engineIndex++
            pauseStrikes = 0; pipeFailures = 0; quickFailsAfterResume = 0
            ConversationRepo.message.value = "$reason → เปลี่ยนเป็น: ${list[engineIndex].label}"
        }
    }

    private fun updateEngineInfo(e: Engine) {
        ConversationRepo.engineInfo.value = "Android ${Build.VERSION.RELEASE} • ${e.label}"
    }

    /**
     * อัดเสียงจากไมค์เอง แล้วส่งต่อให้ตัวรู้จำเสียงผ่าน pipe
     * ตัวรู้จำเสียงจึงไม่ต้องเปิดไมค์เอง และไม่ไปสั่งหยุดเพลงของแอปอื่น
     * แถมเปิดตัวตัดเสียงสะท้อน/เสียงรบกวน เพื่อลดเสียงเพลงที่เข้าไมค์
     */
    @SuppressLint("MissingPermission")
    private fun startMicPipe(): ParcelFileDescriptor? {
        stopMicPipe()
        val rate = 16000
        val minBuf = AudioRecord.getMinBufferSize(
            rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        val ar = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION, rate,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuf, 6400) * 2
            )
        } catch (e: Exception) { return null }
        if (ar.state != AudioRecord.STATE_INITIALIZED) { ar.release(); return null }

        val aec = if (AcousticEchoCanceler.isAvailable())
            AcousticEchoCanceler.create(ar.audioSessionId)?.apply { enabled = true } else null
        val ns = if (NoiseSuppressor.isAvailable())
            NoiseSuppressor.create(ar.audioSessionId)?.apply { enabled = true } else null

        val pipe = ParcelFileDescriptor.createPipe()
        val readSide = pipe[0]
        val out = ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])
        try { ar.startRecording() } catch (e: Exception) {
            ar.release(); readSide.close(); out.close(); return null
        }
        micRunning = true
        micThread = Thread {
            val buf = ByteArray(3200) // 100ms
            try {
                while (micRunning) {
                    val n = ar.read(buf, 0, buf.size)
                    if (n > 0) out.write(buf, 0, n)
                }
            } catch (_: IOException) {
                // ตัวรู้จำเสียงปิด pipe แล้ว = จบประโยค
            } finally {
                try { out.close() } catch (_: IOException) {}
                try { ar.stop() } catch (_: Exception) {}
                aec?.release(); ns?.release()
                ar.release()
            }
        }.apply { name = "mic-pipe"; start() }
        return readSide
    }

    private fun stopMicPipe() {
        micRunning = false
        micThread?.join(300)
        micThread = null
    }

    private fun buildIntent(pfd: ParcelFileDescriptor? = null): Intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
        if (pfd != null && Build.VERSION.SDK_INT >= 33) {
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, pfd)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, 16000)
        }
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
        putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1200L)

        when (ConversationRepo.mode.value) {
            Mode.THAI -> putExtra(RecognizerIntent.EXTRA_LANGUAGE, "th-TH")
            Mode.ENGLISH -> putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-US")
            Mode.AUTO -> {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "th-TH")
                // Google recognizer รองรับการฟังหลายภาษาพร้อมกัน
                putExtra("android.speech.extra.EXTRA_ADDITIONAL_LANGUAGES", arrayOf("en-US"))
                if (Build.VERSION.SDK_INT >= 34) {
                    putExtra(RecognizerIntent.EXTRA_ENABLE_LANGUAGE_DETECTION, true)
                    putStringArrayListExtra(
                        RecognizerIntent.EXTRA_LANGUAGE_DETECTION_ALLOWED_LANGUAGES,
                        arrayListOf("th-TH", "en-US")
                    )
                }
            }
        }
    }

    private fun ensureRecognizer(engine: Engine): SpeechRecognizer? {
        if (recognizer != null && recognizerEngine != engine) {
            recognizer?.destroy(); recognizer = null
        }
        if (recognizer == null) {
            recognizer = if (engine == Engine.ON_DEVICE && Build.VERSION.SDK_INT >= 31) {
                SpeechRecognizer.createOnDeviceSpeechRecognizer(this)
            } else {
                if (!SpeechRecognizer.isRecognitionAvailable(this)) {
                    fail("เครื่องนี้ไม่มีบริการรู้จำเสียง (ติดตั้ง/อัปเดตแอป Google)")
                    return null
                }
                SpeechRecognizer.createSpeechRecognizer(this)
            }.apply { setRecognitionListener(listener) }
            recognizerEngine = engine
        }
        return recognizer
    }

    private fun startListening() {
        if (!running) return
        val engine = currentEngine()
        updateEngineInfo(engine)
        val r = ensureRecognizer(engine) ?: return
        ConversationRepo.status.value = Status.LISTENING
        ConversationRepo.partial.value = ""
        musicWasActive = ConversationRepo.musicFriendly.value && audioManager.isMusicActive
        resumeUsedThisCycle = false
        cycleStart = System.currentTimeMillis()
        try {
            if (engine == Engine.ON_DEVICE || engine == Engine.CLOUD_PIPE) {
                val pfd = startMicPipe()
                lastWasPipe = pfd != null
                r.startListening(buildIntent(pfd))
                pfd?.close() // ระบบสำเนา fd ไปให้ตัวรู้จำเสียงแล้ว
            } else {
                lastWasPipe = false
                r.startListening(buildIntent())
            }
        } catch (e: Exception) {
            Log.w(TAG, "startListening failed", e)
            restartSoon(800, recreate = true)
        }
    }

    private fun restartSoon(ms: Long, recreate: Boolean = false) {
        scope.launch {
            if (recreate) {
                recognizer?.destroy()
                recognizer = null
            }
            delay(ms)
            if (running) startListening()
        }
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            if (!musicWasActive) return
            val engine = recognizerEngine ?: return
            scope.launch {
                delay(400)
                if (ConversationRepo.status.value != Status.LISTENING || audioManager.isMusicActive) {
                    pauseStrikes = 0; return@launch
                }
                if (engine == Engine.CLOUD_RESUME) {
                    // ตัวฟังของ Google สั่งพักเพลง -> กดเล่นเพลงต่อให้
                    for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                        audioManager.dispatchMediaKeyEvent(KeyEvent(action, KeyEvent.KEYCODE_MEDIA_PLAY))
                    }
                    resumeUsedThisCycle = true
                } else if (engine != Engine.CLOUD && ++pauseStrikes >= 2) {
                    advanceEngine("วิธีนี้ทำให้เพลงหยุด")
                }
            }
        }
        override fun onBeginningOfSpeech() { pipeFailures = 0; quickFailsAfterResume = 0 }
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onEvent(eventType: Int, params: Bundle?) {}

        override fun onPartialResults(partialResults: Bundle?) {
            partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()?.let { ConversationRepo.partial.value = it }
        }

        override fun onResults(results: Bundle?) {
            stopMicPipe()
            pipeFailures = 0
            val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()?.trim().orEmpty()
            val detected = if (Build.VERSION.SDK_INT >= 34)
                results?.getString(SpeechRecognizer.DETECTED_LANGUAGE) else null
            ConversationRepo.partial.value = ""
            if (text.isBlank()) { startListening(); return }
            handleSpeech(text, detected)
        }

        override fun onError(error: Int) {
            stopMicPipe()
            val engine = recognizerEngine
            // ภาษาไทยยังไม่มีในตัวฟังบนเครื่อง -> สั่งดาวน์โหลด แล้วใช้วิธีอื่นไปก่อน
            if (engine == Engine.ON_DEVICE && (error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED ||
                    error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE)) {
                if (Build.VERSION.SDK_INT >= 33) {
                    try { recognizer?.triggerModelDownload(buildIntent()) } catch (_: Exception) {}
                }
                onDeviceBroken = true
                engineIndex = 0
                ConversationRepo.message.value = "ตัวฟังบนเครื่องยังไม่มีภาษานี้ (สั่งโหลดแล้ว) → ใช้วิธีอื่นไปก่อน"
            } else if (lastWasPipe && (error == SpeechRecognizer.ERROR_CLIENT ||
                    error == SpeechRecognizer.ERROR_AUDIO ||
                    error == SpeechRecognizer.ERROR_CANNOT_CHECK_SUPPORT)) {
                if (++pipeFailures >= 3) advanceEngine("เครื่องไม่รองรับวิธีนี้")
            }
            // ถ้ากดเล่นเพลงต่อแล้วตัวฟังล้มทันทีซ้ำ ๆ แปลว่าใช้ร่วมกันไม่ได้
            if (resumeUsedThisCycle && System.currentTimeMillis() - cycleStart < 2500 &&
                error != SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                if (++quickFailsAfterResume >= 2) advanceEngine("สั่งเล่นเพลงต่อแล้วตัวฟังหยุด")
            }
            when (error) {
                SpeechRecognizer.ERROR_NO_MATCH,
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> restartSoon(100)
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY,
                SpeechRecognizer.ERROR_CLIENT -> restartSoon(600, recreate = true)
                SpeechRecognizer.ERROR_NETWORK,
                SpeechRecognizer.ERROR_NETWORK_TIMEOUT,
                SpeechRecognizer.ERROR_SERVER -> {
                    ConversationRepo.message.value = "สัญญาณเน็ตไม่ดี กำลังลองใหม่…"
                    restartSoon(1500, recreate = true)
                }
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
                    fail("ไม่ได้รับสิทธิ์ใช้ไมโครโฟน")
                else -> restartSoon(1000, recreate = true)
            }
        }
    }

    // ---------- ประมวลผลประโยค ----------

    private fun handleSpeech(text: String, detectedLang: String?) {
        val isThai = when (ConversationRepo.mode.value) {
            Mode.THAI -> true
            Mode.ENGLISH -> false
            Mode.AUTO -> when {
                detectedLang?.startsWith("th") == true -> true
                detectedLang?.startsWith("en") == true -> false
                else -> THAI_CHARS.containsMatchIn(text) // ดูจากตัวอักษรไทยในข้อความ
            }
        }
        scope.launch {
            try {
                val translated = translate(text, isThai)
                ConversationRepo.add(Line(text, translated, fromThai = isThai))
                ConversationRepo.message.value = ""
                if (ConversationRepo.speakAloud.value) {
                    speak(translated, if (isThai) EN else TH)
                } else {
                    startListening()
                }
            } catch (e: Exception) {
                ConversationRepo.message.value = "แปลไม่สำเร็จ: เน็ตหรือบริการแปลขัดข้อง (${e.message?.take(40)})"
                startListening()
            }
        }
    }

    /** ใช้ ML Kit ออฟไลน์ถ้าพร้อม ไม่งั้นใช้ Google Translate ออนไลน์ */
    private suspend fun translate(text: String, fromThai: Boolean): String {
        if (offlineReady) {
            try {
                return (if (fromThai) thToEn else enToTh).translate(text).await()
            } catch (e: Exception) { /* ลองออนไลน์ต่อ */ }
        }
        return translateOnline(text, if (fromThai) "th" else "en", if (fromThai) "en" else "th")
    }

    private suspend fun translateOnline(text: String, sl: String, tl: String): String =
        withContext(Dispatchers.IO) {
            val q = URLEncoder.encode(text, "UTF-8")
            // 1) Google Translate (บางเครือข่ายโดน Google บล็อก)
            try {
                val body = httpGet(
                    "https://translate.googleapis.com/translate_a/single?client=gtx&dt=t&sl=$sl&tl=$tl&q=$q"
                )
                val parts = JSONArray(body).getJSONArray(0)
                val out = buildString {
                    for (i in 0 until parts.length()) append(parts.optJSONArray(i)?.optString(0) ?: "")
                }
                if (out.isNotBlank()) return@withContext out
            } catch (e: Exception) { /* ลองตัวถัดไป */ }
            // 2) MyMemory (ฟรี ไม่ต้องใช้ key)
            val body = httpGet("https://api.mymemory.translated.net/get?q=$q&langpair=$sl%7C$tl")
            val out = JSONObject(body).getJSONObject("responseData").optString("translatedText")
            if (out.isBlank()) throw IOException("empty")
            out
        }

    private fun httpGet(u: String): String {
        val conn = (URL(u).openConnection() as HttpURLConnection).apply {
            connectTimeout = 5000; readTimeout = 7000
            instanceFollowRedirects = false
            setRequestProperty(
                "User-Agent",
                "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Mobile Safari/537.36"
            )
        }
        try {
            if (conn.responseCode != 200) throw IOException("HTTP ${conn.responseCode}")
            return conn.inputStream.bufferedReader().use { it.readText() }
        } finally { conn.disconnect() }
    }

    private fun fail(msg: String) {
        ConversationRepo.message.value = msg
        ConversationRepo.status.value = Status.ERROR
        stopSelf()
    }

    override fun onDestroy() {
        running = false
        stopMicPipe()
        abandonDuck()
        scope.cancel()
        recognizer?.destroy()
        recognizer = null
        tts?.stop(); tts?.shutdown()
        if (::enToTh.isInitialized) enToTh.close()
        if (::thToEn.isInitialized) thToEn.close()
        wakeLock?.let { if (it.isHeld) it.release() }
        unmuteBeep()
        if (ConversationRepo.status.value != Status.ERROR) {
            ConversationRepo.status.value = Status.STOPPED
        }
        ConversationRepo.partial.value = ""
        super.onDestroy()
    }
}
