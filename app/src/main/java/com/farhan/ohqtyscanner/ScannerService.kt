package com.farhan.ohqtyscanner

import android.app.*
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.animation.ValueAnimator
import androidx.core.view.doOnNextLayout
import android.content.res.ColorStateList
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.view.ViewGroup
import android.view.MotionEvent
import android.content.pm.ServiceInfo
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.SeekBar
import android.text.InputType
import android.view.ContextThemeWrapper
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.*
import kotlinx.coroutines.tasks.await
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import android.widget.ScrollView
import android.text.method.ScrollingMovementMethod
import android.media.AudioAttributes
import android.media.SoundPool
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.speech.tts.TextToSpeech
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.RecognitionListener

class ScannerService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val busy = AtomicBoolean(false)
    @Volatile private var stopScanRequested = false
    private var voiceErrors = 0
    private data class ScannedRecord(val item: String, val qty: Double, val loc: String = "")
    // Key = auto-increment index (urutan baris ditemukan), value = record.
    // Tidak ada dedup antar-baris — setiap blok Ownr = 1 baris nyata.
    private val records = linkedMapOf<String, ScannedRecord>()
    private var recordCounter = 0
    // Dedup dilakukan di level HALAMAN: fingerprint teks per halaman.
    // Kalau halaman sudah pernah dibaca (fingerprint sama), seluruh halaman di-skip.
    private val pageFingerprints = mutableSetOf<String>()
    private val prefs by lazy { getSharedPreferences("scanner_ai_settings", MODE_PRIVATE) }
    private var menuTitle: String = "Decodex"
    private var bubbleOpacity: Int = 100
    private var menuStyle: Int = 0
    private val handler = Handler(Looper.getMainLooper())
    private var projection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var reader: ImageReader? = null
    private var lastScreenshot: Bitmap? = null
    private var chatPhoto: ((Bitmap) -> Unit)? = null
    private val aiClient by lazy {
        OkHttpClient.Builder()
            .addInterceptor(AiRetry)
            .connectTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(60, java.util.concurrent.TimeUnit.SECONDS)
            .build()
    }
    private var display: VirtualDisplay? = null
    private var bubble: BubbleView? = null
    private var bubbleParams: WindowManager.LayoutParams? = null
    private val menuAnimItems = mutableListOf<View>()
    private var panel: FloatingPanel? = null
    private var panelParams: WindowManager.LayoutParams? = null
    private var menuContent: LinearLayout? = null
    private var menuPager: SnapHorizontalScroll? = null
    private var menuOpen = false
    private var menuX = -1
    private var menuY = -1
    private var menuScale = 1f
    private var status: TextView? = null
    private lateinit var wm: WindowManager
    private var pages = 0
    private var lastPage = ""
    private val maxPages = 120
    private var tts: TextToSpeech? = null
    private var soundPool: SoundPool? = null
    private var speechRecognizer: SpeechRecognizer? = null
    private var ttsReady = false
    private var soundEnabled: Boolean = true
    private var hapticEnabled: Boolean = true
    private var voiceEnabled: Boolean = false
    private var screenReaderEnabled: Boolean = false
    private val neon = Color.rgb(0, 232, 122)
    private val dark = Color.rgb(5, 12, 8)
    private val overlayFlags =
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED

    companion object {
        /** True selama screen capture benar-benar berjalan (dipakai MainActivity untuk status izin). */
        @Volatile var captureActive = false
        /** Aksi notifikasi untuk menyembunyikan / menampilkan logo floating. */
        const val ACTION_TOGGLE_BUBBLE = "com.farhan.ohqtyscanner.TOGGLE_BUBBLE"
        @Volatile var pickerClosed: (() -> Unit)? = null
        @Volatile var voiceResult: ((String) -> Unit)? = null
        const val ACTION_MEDIA_PICKED = "com.farhan.ohqtyscanner.MEDIA_PICKED"
    }

    private var bubbleHidden = false

    override fun onCreate() {
        super.onCreate()
        DbAuth.init(this)
        UpdateGate.refresh(this)
        menuTitle = prefs.getString("menu_title", "Decodex") ?: "Decodex"
        bubbleOpacity = prefs.getInt("bubble_opacity", 100).coerceIn(20, 100)
        menuStyle = prefs.getInt("menu_style", 0).coerceIn(0, Ui.themeNames.lastIndex)
        menuX = prefs.getInt("menu_x", -1)
        menuY = prefs.getInt("menu_y", -1)
        menuScale = prefs.getFloat("menu_scale", 1f).coerceIn(FloatingPanel.MIN_SCALE, FloatingPanel.MAX_SCALE)
        soundEnabled = prefs.getBoolean("sound_enabled", true)
        hapticEnabled = prefs.getBoolean("haptic_enabled", true)
        HapticGate.enabled = hapticEnabled
        voiceEnabled = prefs.getBoolean("voice_enabled", false)
        screenReaderEnabled = prefs.getBoolean("screen_reader_enabled", false)
        // Bila service sebelumnya mati saat musik dibisukan untuk voice, pulihkan.
        if (prefs.getBoolean("beep_muted", false)) {
            try { (getSystemService(AUDIO_SERVICE) as android.media.AudioManager)
                .adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC, android.media.AudioManager.ADJUST_UNMUTE, 0) } catch (_: Exception) {}
            prefs.edit().putBoolean("beep_muted", false).apply()
        }
        initTts()
        initSoundPool()
        // Impor database motif bawaan (assets/motifs/) sekali per instalasi — supaya
        // tiap HP yang install APK ini otomatis punya motif yang sama, tanpa AI/internet.
        scope.launch(Dispatchers.IO) {
            MotifStore.seedFromAssetsIfNeeded(this@ScannerService)
            MotifStore.migrateHashesIfNeeded(this@ScannerService) // hitung ulang hash kalau algoritma baru saja ditingkatkan
            MotifStore.syncFromServer(this@ScannerService) // tarik motif terbaru dari server (aman kalau offline)
        }
        if (voiceEnabled) handler.postDelayed({ startVoiceCommand() }, 2000)
    }
    private fun initTts() {
        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.language = java.util.Locale("id", "ID")
                try {
                    tts?.setAudioAttributes(AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                } catch (_: Exception) {}
                tts?.setOnUtteranceProgressListener(object : android.speech.tts.UtteranceProgressListener() {
                    override fun onStart(id: String?) {}
                    // Setelah selesai bicara, tunggu sebentar (gema) baru mic dibuka lagi.
                    override fun onDone(id: String?) {
                        ttsSpeakingUntil = android.os.SystemClock.uptimeMillis() + 900
                        handler.post { scheduleVoice(1000) }
                    }
                    @Deprecated("Deprecated in Java")
                    override fun onError(id: String?) {
                        ttsSpeakingUntil = 0
                        handler.post { scheduleVoice(500) }
                    }
                })
                ttsReady = true
            }
        }
    }
    private fun initSoundPool() {
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        soundPool = SoundPool.Builder().setMaxStreams(3).setAudioAttributes(attrs).build()
    }
    /** Selama waktu ini mic tidak boleh mendengar (suara TTS sendiri bisa terbaca sebagai perintah). */
    @Volatile private var ttsSpeakingUntil = 0L

    private fun speakResult(text: String) {
        if (!screenReaderEnabled) return   // toggle SCREEN READER harus benar-benar mematikan suara
        ttsSpeakingUntil = android.os.SystemClock.uptimeMillis() + 12000   // pengaman bila callback tak datang
        try { speechRecognizer?.cancel() } catch (_: Exception) {}
        tts?.setPitch(1f); tts?.setSpeechRate(1f)
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "scan_result")
    }
    private fun hapticPattern(pattern: LongArray) {
        if (!hapticEnabled) return
        try {
            if (Build.VERSION.SDK_INT >= 31) {
                val vm = getSystemService(VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.defaultVibrator?.vibrate(VibrationEffect.createWaveform(pattern, -1))
            } else {
                val v = getSystemService(VIBRATOR_SERVICE) as? Vibrator
                if (Build.VERSION.SDK_INT >= 26) {
                    v?.vibrate(VibrationEffect.createWaveform(pattern, -1))
                } else {
                    v?.vibrate(pattern, -1)
                }
            }
        } catch (_: Exception) {}
    }
    private fun hapticSuccess() { hapticPattern(longArrayOf(0, 50, 50, 100)); playBeep(true) }
    private fun hapticFail() { hapticPattern(longArrayOf(0, 200)); playBeep(false) }

    // ── Voice command: sekali ucap langsung jalan ─────────────────────
    private var lastVoiceCmdAt = 0L
    private val voiceRestart = Runnable { startVoiceCommand() }

    private fun scheduleVoice(delayMs: Long) {
        handler.removeCallbacks(voiceRestart)
        handler.postDelayed(voiceRestart, delayMs)
    }

    // Bunyi "ting" mic tiap siklus dengar dibisukan lewat STREAM_MUSIC, hanya bila tidak ada musik/video.
    private val audioMgr by lazy { getSystemService(AUDIO_SERVICE) as android.media.AudioManager }
    private var beepMuted = false
    private fun muteVoiceBeep() {
        try {
            if (audioMgr.isMusicActive) { unmuteVoiceBeep(); return }
            if (beepMuted) return
            audioMgr.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC, android.media.AudioManager.ADJUST_MUTE, 0)
            beepMuted = true
            prefs.edit().putBoolean("beep_muted", true).apply()
        } catch (_: Exception) {}
    }
    private fun unmuteVoiceBeep() {
        if (!beepMuted) return
        try { audioMgr.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC, android.media.AudioManager.ADJUST_UNMUTE, 0) } catch (_: Exception) {}
        beepMuted = false
        prefs.edit().putBoolean("beep_muted", false).apply()
    }

    private fun stopVoiceCommand() {
        unmuteVoiceBeep()
        handler.removeCallbacks(voiceRestart)
        try { speechRecognizer?.destroy() } catch (_: Exception) {}
        speechRecognizer = null
    }

    /** Cek semua kandidat hasil pengenalan. true = ada perintah yang dijalankan. */
    private fun handleVoiceCandidates(list: List<String>?): Boolean {
        if (android.os.SystemClock.uptimeMillis() < ttsSpeakingUntil) return false
        // Perintah itu pendek ("mulai", "stop scan"). Kalimat panjang = percakapan/suara lain,
        // misalnya "scan selesai, total ..." dari pembacaan hasil → abaikan.
        val all = list?.map { it.lowercase().trim() }
            ?.filter { it.isNotEmpty() && it.split(Regex("\\s+")).size <= 3 }
            .orEmpty()
        if (all.isEmpty()) return false
        if (UpdateGate.current(this) != null) return false
        fun has(vararg w: String) = all.any { t -> w.any { t.contains(it) } }
        val now = android.os.SystemClock.uptimeMillis()
        if (now - lastVoiceCmdAt < 1500) return false   // cegah perintah ganda dari partial + final
        // "berhenti/stop" dicek duluan: "stop scan" tidak boleh memulai scan.
        val matched = when {
            has("berhenti", "stop") -> {
                handler.post { if (busy.get()) { stopScanRequested = true; update("MENGHENTIKAN SCAN…") } }
                true
            }
            has("reset") -> {
                handler.post {
                    if (busy.get()) { update("SCAN MASIH BERJALAN • reset ditolak"); return@post }
                    records.clear(); recordCounter = 0; pageFingerprints.clear()
                    pages = 0; lastPage = ""
                    update("RESET • data dikosongkan")
                    speakResult("Data direset")
                }
                true
            }
            has("mulai", "scan") -> {
                handler.post { speakResult("Scan dimulai"); autoScan() }
                true
            }
            else -> false
        }
        if (matched) lastVoiceCmdAt = now
        return matched
    }

    private fun startVoiceCommand() {
        if (!voiceEnabled) return
        if (android.os.SystemClock.uptimeMillis() < ttsSpeakingUntil) { scheduleVoice(600); return }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) return
        muteVoiceBeep()
        if (speechRecognizer == null) {
            speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this)
            speechRecognizer?.setRecognitionListener(object : RecognitionListener {
                // Partial result: perintah langsung jalan begitu kata kunci terdengar,
                // tanpa menunggu kamu selesai bicara + jeda hening.
                override fun onPartialResults(b: android.os.Bundle?) {
                    val l = b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    if (handleVoiceCandidates(l)) {
                        voiceErrors = 0
                        try { speechRecognizer?.cancel() } catch (_: Exception) {}
                        scheduleVoice(250)
                    }
                }
                override fun onResults(results: android.os.Bundle?) {
                    voiceErrors = 0
                    handleVoiceCandidates(results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION))
                    scheduleVoice(100)
                }
                override fun onError(error: Int) {
                    when (error) {
                        // Izin mikrofon tidak ada → berhenti total, jangan loop.
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                            voiceEnabled = false
                            unmuteVoiceBeep()
                            update("VOICE COMMAND mati • izinkan mikrofon di aplikasi lalu aktifkan lagi")
                        }
                        // Hening / tidak ada yang cocok itu normal: dengarkan lagi SEKARANG.
                        SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> scheduleVoice(100)
                        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> {
                            try { speechRecognizer?.cancel() } catch (_: Exception) {}
                            scheduleVoice(800)
                        }
                        // Error sungguhan: buat ulang pengenal, jeda bertambah pelan-pelan.
                        else -> {
                            voiceErrors++
                            try { speechRecognizer?.destroy() } catch (_: Exception) {}
                            speechRecognizer = null
                            scheduleVoice((1000L * voiceErrors).coerceAtMost(8000L))
                        }
                    }
                }
                override fun onReadyForSpeech(p: android.os.Bundle?) {}
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(v: Float) {}
                override fun onBufferReceived(b: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onEvent(t: Int, b: android.os.Bundle?) {}
            })
        }
        val intent = android.content.Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "id-ID")
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 800L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 600L)
        }
        try { speechRecognizer?.startListening(intent) } catch (_: Exception) {
            stopVoiceCommand(); scheduleVoice(2000)
        }
    }

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Tombol di notifikasi: sembunyikan / tampilkan logo tanpa menyentuh capture.
        if (intent?.action == ACTION_TOGGLE_BUBBLE) {
            if (bubble != null) setBubbleHidden(!bubbleHidden) else stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_MEDIA_PICKED) {
            val uriStr = intent.getStringExtra("mediaUri")
            val purpose = intent.getStringExtra("purpose") ?: "motif"
            if (uriStr != null && !gateBlocked()) handleMediaPicked(Uri.parse(uriStr), purpose)
            return START_NOT_STICKY
        }
        if (!android.provider.Settings.canDrawOverlays(this)) {
            stopSelf()
            return START_NOT_STICKY
        }

        val code = intent?.getIntExtra("resultCode", Activity.RESULT_CANCELED)
            ?: Activity.RESULT_CANCELED
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33) {
            intent?.getParcelableExtra("projectionData", Intent::class.java)
        } else {
            @Suppress("DEPRECATION") intent?.getParcelableExtra("projectionData")
        }

        // Jangan memulai foreground service bertipe mediaProjection tanpa
        // persetujuan Screen Capture yang baru diberikan pengguna.
        if (code != Activity.RESULT_OK || data == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        createNotification()
        // Floating controls ditampilkan HANYA setelah startCapture() berhasil,
        // agar bubble tidak muncul sebelum izin Screen Capture benar-benar aktif.
        // Token baru dari izin ulang: bersihkan sisa capture lama (jika ada) lalu mulai lagi.
        if (projection != null) teardownCapture()
        startCapture(code, data)
        return START_NOT_STICKY
    }

    private fun buildNotification(): Notification {
        val channelId = "ohqty_scanner"
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(NotificationChannel(channelId, "Decodex", NotificationManager.IMPORTANCE_LOW))
        }
        val toggle = android.app.PendingIntent.getService(
            this, 1,
            Intent(this, ScannerService::class.java).setAction(ACTION_TOGGLE_BUBBLE),
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
        )
        val action = Notification.Action.Builder(
            android.graphics.drawable.Icon.createWithResource(this, android.R.drawable.ic_menu_view),
            if (bubbleHidden) "TAMPILKAN LOGO" else "SEMBUNYIKAN LOGO", toggle
        ).build()
        val text = if (bubbleHidden) "Logo disembunyikan • ketuk layar 2x atau tekan TAMPILKAN LOGO"
                   else "Tekan logo Q untuk memilih Auto Scan atau Manual Scan"
        return Notification.Builder(this, channelId).setContentTitle("Decodex aktif")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_search)
            .addAction(action)
            .build()
    }

    private fun createNotification() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= 29) {
            // Voice command butuh tipe microphone agar mic tetap jalan saat app di background (Android 14+).
            // Hanya ditambahkan bila izin RECORD_AUDIO sudah diberikan (kalau tidak → SecurityException).
            var fgType = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            if (Build.VERSION.SDK_INT >= 30 &&
                checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED)
                fgType = fgType or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            startForeground(77, notification, fgType)
        } else {
            startForeground(77, notification)
        }
    }

    // ── Ketuk layar 2x untuk memunculkan logo lagi ────────────────────
    private var tapWatcher: View? = null
    private var lastOutsideTap = 0L

    /**
     * Jendela 1x1 yang tidak menghalangi sentuhan. FLAG_WATCH_OUTSIDE_TOUCH membuat
     * kita menerima ACTION_OUTSIDE untuk setiap sentuhan di aplikasi lain (tanpa koordinat).
     */
    private fun enableTapWatcher() {
        if (tapWatcher != null) return
        val type = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                   else WindowManager.LayoutParams.TYPE_PHONE
        val lp = WindowManager.LayoutParams(
            1, 1, type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START }
        val v = View(this)
        v.setOnTouchListener { _, e ->
            if (e.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                val now = android.os.SystemClock.uptimeMillis()
                if (now - lastOutsideTap in 1..400) {
                    lastOutsideTap = 0L
                    setBubbleHidden(false)
                } else lastOutsideTap = now
            }
            false
        }
        try { wm.addView(v, lp); tapWatcher = v } catch (_: Exception) {}
    }

    private fun disableTapWatcher() {
        tapWatcher?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        tapWatcher = null
        lastOutsideTap = 0L
    }

    /** Sembunyikan / tampilkan logo floating (capture tetap berjalan). */
    private fun setBubbleHidden(hidden: Boolean) {
        bubbleHidden = hidden
        handler.post {
            if (hidden) { hideMenu(); menuOpen = false }
            bubble?.visibility = if (hidden) View.GONE else View.VISIBLE
            panel?.let { if (hidden) it.visibility = View.GONE }
            if (hidden) {
                enableTapWatcher()
                android.widget.Toast.makeText(this, "Logo disembunyikan • ketuk layar 2x untuk memunculkan", android.widget.Toast.LENGTH_LONG).show()
            } else disableTapWatcher()
            try {
                (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(77, buildNotification())
            } catch (_: Exception) {}
        }
    }

    private fun startCapture(code: Int, data: Intent) {
        try {
            val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            projection = manager.getMediaProjection(code, data)
            // Android 14+ mewajibkan callback sebelum VirtualDisplay dibuat.
            projectionCallback = object : MediaProjection.Callback() {
                override fun onStop() {
                    captureActive = false
                    handler.post {
                        teardownCapture(stopProjection = false)
                        // Jangan langsung memunculkan dialog izin: Android juga menghentikan capture saat
                        // layar dikunci/dimatikan, dan dialog akan menunggu di layar saat HP dinyalakan.
                        // Izin diminta lagi hanya saat pengguna benar-benar butuh (scan / ketuk status).
                        update("SCREEN CAPTURE BERHENTI • ketuk baris ini atau tekan scan untuk aktifkan")
                    }
                }
            }
            projection?.registerCallback(projectionCallback!!, handler)
            val dm = resources.displayMetrics
            reader = ImageReader.newInstance(dm.widthPixels, dm.heightPixels, PixelFormat.RGBA_8888, 3)
            display = projection?.createVirtualDisplay("OHQtyCapture", dm.widthPixels, dm.heightPixels,
                dm.densityDpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader?.surface, null, handler)
            captureActive = true
            update("SCREEN CAPTURE AKTIF • pilih OTOMATIS atau MANUAL")
            // Tampilkan floating controls SETELAH capture benar-benar aktif,
            // bukan sebelumnya — mencegah bubble muncul tanpa izin Screen Capture.
            showFloatingControls()
        } catch (e: Exception) {
            captureActive = false
            update("CAPTURE GAGAL • ${e.message ?: "izinkan screen capture ulang"}")
        }
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        handler.postDelayed({ resizeCapture() }, 200)
    }

    /** Layar diputar: ukuran capture ikut diganti, supaya gambar dan kotak pilihan tidak meleset. */
    private fun resizeCapture() {
        val d = display ?: return
        val old = reader ?: return
        val dm = resources.displayMetrics
        if (old.width == dm.widthPixels && old.height == dm.heightPixels) return
        val fresh = ImageReader.newInstance(dm.widthPixels, dm.heightPixels, PixelFormat.RGBA_8888, 3)
        try {
            d.setSurface(null)
            d.resize(dm.widthPixels, dm.heightPixels, dm.densityDpi)
            d.setSurface(fresh.surface)
            reader = fresh
            // Ditutup belakangan: bisa jadi masih ada frame lama yang sedang dibaca.
            handler.postDelayed({ try { old.close() } catch (_: Exception) {} }, 3000)
        } catch (_: Exception) {
            try { d.setSurface(old.surface) } catch (_: Exception) {}
            fresh.close()
        }
    }

    /** Lepas VirtualDisplay/ImageReader/projection tanpa menyentuh bubble & menu. */
    private fun teardownCapture(stopProjection: Boolean = true) {
        captureActive = false
        try { display?.release() } catch (_: Exception) {}
        display = null
        try { reader?.close() } catch (_: Exception) {}
        reader = null
        val p = projection
        val cb = projectionCallback
        projection = null
        projectionCallback = null
        if (p != null) {
            if (cb != null) try { p.unregisterCallback(cb) } catch (_: Exception) {}
            if (stopProjection) try { p.stop() } catch (_: Exception) {}
        }
    }

    /**
     * Minta izin Screen Capture lagi langsung dari bubble. Bubble overlay yang
     * terlihat memberi izin memulai activity dari background.
     */
    private fun requestCaptureAgain() {
        if (captureActive) return
        try {
            startActivity(Intent(this, CaptureRequestActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION))
        } catch (_: Exception) {
            update("SCREEN CAPTURE BERHENTI • ketuk di sini / buka aplikasi untuk aktifkan")
        }
    }

    // ═══ Pilih area scan ═══════════════════════════════════════════════
    private var regionOverlay: View? = null

    private fun startRegionSelect(onRegion: (android.graphics.Rect) -> Unit, onAll: () -> Unit, onCancel: () -> Unit) {
        endRegionSelect()
        val type = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                   else WindowManager.LayoutParams.TYPE_PHONE
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT, type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= 28)
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        val root = android.widget.FrameLayout(this)
        root.addView(RegionSelectView(this, currentPal().accent, "Seret untuk pilih bagian yang mau di-scan") { rect ->
            val origin = IntArray(2)
            root.getLocationOnScreen(origin)
            rect.offset(origin[0], origin[1])
            endRegionSelect()
            // Beri waktu overlay hilang dulu supaya tidak ikut tertangkap.
            handler.postDelayed({ onRegion(rect) }, 250)
        }, android.widget.FrameLayout.LayoutParams(-1, -1))

        fun button(label: String, filled: Boolean, action: () -> Unit) = TextView(this).apply {
            text = label; textSize = 13f; gravity = Gravity.CENTER
            setTextColor(if (filled) Color.rgb(4, 24, 14) else Color.WHITE)
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
            setPadding(0, dp(13), 0, dp(13))
            background = Ui.rect(if (filled) currentPal().accent else Color.argb(30, 255, 255, 255), dp(14).toFloat())
            setOnClickListener { action() }
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = Ui.rect(Ui.alpha(currentPal().surface, 240), dp(20).toFloat(), Ui.alpha(currentPal().accent, 90), dp(1))
        }
        bar.addView(button("Batal", false) { endRegionSelect(); onCancel() }, LinearLayout.LayoutParams(0, -2, 1f))
        bar.addView(button("Scan Semua", true) {
            endRegionSelect(); handler.postDelayed({ onAll() }, 250)
        }, LinearLayout.LayoutParams(0, -2, 1.4f).also { it.marginStart = dp(10) })
        root.addView(bar, android.widget.FrameLayout.LayoutParams(dp(290), -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
            .also { it.bottomMargin = dp(84) })

        try { wm.addView(root, lp); regionOverlay = root } catch (_: Exception) { onCancel() }
    }

    private fun endRegionSelect() {
        regionOverlay?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        regionOverlay = null
    }

    /**
     * Ambil frame TERBARU dari ImageReader sebagai Bitmap (null jika gagal).
     *
     * Jangan buang frame di buffer lebih dulu: layar yang diam tidak menghasilkan frame baru,
     * jadi frame terbaru di buffer justru satu-satunya yang mencerminkan layar saat ini.
     * acquireLatestImage() sudah membuang sendiri frame lama yang antre.
     */
    /** Screenshot via Accessibility (tanpa dialog Screen Capture). Coba ulang karena ada batas laju sistem. */
    private suspend fun a11yScreenshot(): Bitmap? {
        val svc = ScrollAccessibilityService.current ?: return null
        if (!svc.canScreenshot) return null
        repeat(3) {
            val b = svc.takeScreenshotBitmap()
            if (b != null) return b
            delay(400)
        }
        return null
    }

    private suspend fun grabFreshBitmap(): Bitmap? {
        delay(150)   // beri waktu compositor setelah overlay/panel disembunyikan
        a11yScreenshot()?.let { return it }
        return try {
            delay(150)   // beri waktu compositor setelah overlay/panel disembunyikan
            var frame: android.media.Image? = null
            for (i in 0 until 6) {
                frame = try { reader?.acquireLatestImage() } catch (_: Exception) { null }
                if (frame != null) break
                delay(150)
            }
            if (frame != null) {
                // Ambil sekali lagi: kalau sudah ada frame yang lebih baru (setelah animasi), pakai itu.
                delay(150)
                val newer = try { reader?.acquireLatestImage() } catch (_: Exception) { null }
                if (newer != null) { frame.close(); frame = newer }
            }
            val image = frame
            if (image != null) {
                try {
                    val plane = image.planes[0]
                    val pixelStride = plane.pixelStride
                    val rowPadding = plane.rowStride - pixelStride * image.width
                    val padded = Bitmap.createBitmap(image.width + rowPadding / pixelStride, image.height, Bitmap.Config.ARGB_8888)
                    plane.buffer.rewind()
                    padded.copyPixelsFromBuffer(plane.buffer)
                    Bitmap.createBitmap(padded, 0, 0, image.width, image.height).also { padded.recycle() }
                } finally { image.close() }
            } else lastScreenshot?.copy(Bitmap.Config.ARGB_8888, false)
        } catch (_: Exception) {
            lastScreenshot?.copy(Bitmap.Config.ARGB_8888, false)
        }
    }

    /** Baca teks hanya di dalam [region] (koordinat layar): OCR area terpotong, fallback Accessibility. */
    private suspend fun scanRegionText(region: android.graphics.Rect): String {
        var text = ""
        val bmp = grabFreshBitmap()
        if (bmp != null) {
            try {
                lastScreenshot = bmp.copy(Bitmap.Config.ARGB_8888, false)
                val dm = resources.displayMetrics
                val real = realScreen()
                val sxk = bmp.width.toFloat() / real.x
                val syk = bmp.height.toFloat() / real.y
                val r = android.graphics.Rect(
                    (region.left * sxk).toInt(), (region.top * syk).toInt(),
                    (region.right * sxk).toInt(), (region.bottom * syk).toInt()
                )
                if (r.intersect(0, 0, bmp.width, bmp.height) && r.width() > 8 && r.height() > 8) {
                    val crop = Bitmap.createBitmap(bmp, r.left, r.top, r.width(), r.height())
                    val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
                    try { text = recognizer.process(InputImage.fromBitmap(crop, 0)).await().text }
                    catch (_: Exception) {}
                    finally { recognizer.close(); crop.recycle() }
                }
            } finally { bmp.recycle() }
        }
        if (text.isBlank()) text = ScrollAccessibilityService.current?.readTextInBounds(region).orEmpty()
        return text
    }

    private fun showFloatingControls() {
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val type = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                   else WindowManager.LayoutParams.TYPE_PHONE
        if (bubble != null) return

        // Jendela 76dp: badan bubble 52dp + ruang untuk gelombang pulse.
        val bp = WindowManager.LayoutParams(
            dp(76), dp(76), type, overlayFlags, PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            x = dp(2)
        }
        bubbleParams = bp

        val newBubble = BubbleView(this, currentPal()).apply {
            alpha = bubbleOpacity / 100f
            setOnClickListener { toggleMenu() }
            // Bisa dipindahkan; saat dilepas menempel ke tepi layar terdekat.
            setOnTouchListener(object : View.OnTouchListener {
                private var downX = 0f
                private var downY = 0f
                private var startX = 0
                private var startY = 0
                private var dragged = false
                override fun onTouch(v: View, event: MotionEvent): Boolean {
                    val dm = resources.displayMetrics
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            downX = event.rawX; downY = event.rawY
                            startX = bp.x; startY = bp.y
                            dragged = false
                            v.animate().cancel()
                            v.animate().scaleX(0.9f).scaleY(0.9f).setDuration(90)
                                .setInterpolator(DecelerateInterpolator()).start()
                            return false
                        }
                        MotionEvent.ACTION_MOVE -> {
                            val dx = (event.rawX - downX).toInt()
                            val dy = (event.rawY - downY).toInt()
                            if (kotlin.math.abs(dx) > dp(5) || kotlin.math.abs(dy) > dp(5)) dragged = true
                            if (dragged) {
                                val maxY = (dm.heightPixels / 2 - bp.height / 2).coerceAtLeast(0)
                                bp.x = (startX - dx).coerceIn(0, (dm.widthPixels - bp.width).coerceAtLeast(0))
                                bp.y = (startY + dy).coerceIn(-maxY, maxY)
                                try { wm.updateViewLayout(v, bp) } catch (_: Exception) {}
                                return true
                            }
                        }
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                            v.animate().scaleX(1f).scaleY(1f).setDuration(260)
                                .setInterpolator(OvershootInterpolator(2.2f)).start()
                            if (dragged) { snapBubbleToEdge(v); return true }
                        }
                    }
                    return false
                }
            })
        }

        try {
            wm.addView(newBubble, bp)
            bubble = newBubble
            buildMenu(type)
        } catch (e: Exception) {
            try { if (newBubble.isAttachedToWindow) wm.removeView(newBubble) } catch (_: Exception) {}
            try { panel?.let { if (it.isAttachedToWindow) wm.removeView(it) } } catch (_: Exception) {}
            bubble = null
            panel = null
            update("FLOATING GAGAL • ${e.message ?: "periksa izin tampil di atas aplikasi"}")
        }
    }

    /** Geser halus ke tepi kiri/kanan terdekat setelah bubble dilepas. */
    private fun snapBubbleToEdge(v: View) {
        val bp = bubbleParams ?: return
        val dm = resources.displayMetrics
        val centerFromRight = bp.x + bp.width / 2
        val toRight = centerFromRight < dm.widthPixels / 2
        val targetX = if (toRight) dp(2) else (dm.widthPixels - bp.width - dp(2)).coerceAtLeast(0)
        val sx = bp.x
        ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 300L
            interpolator = DecelerateInterpolator(2.2f)
            addUpdateListener {
                val t = it.animatedValue as Float
                bp.x = (sx + (targetX - sx) * t).toInt()
                try { wm.updateViewLayout(v, bp) } catch (_: Exception) {}
            }
            start()
        }
    }

    private fun currentPal() = Ui.palette(menuStyle)

    private fun menuBaseWidth() =
        minOf(dp(300), resources.displayMetrics.widthPixels - dp(24)).coerceAtLeast(dp(220))

    private fun buildMenu(type: Int) {
        val pal = currentPal()
        val accent = pal.accent
        val baseW = menuBaseWidth()
        val dm = resources.displayMetrics
        menuAnimItems.clear()

        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        menuContent = content

        // ── Header (area drag) ────────────────────────────────────────
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(8), dp(8), dp(4))
            setOnTouchListener(panelDragListener())
        }
        val brandCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        brandCol.addView(android.widget.ImageView(this).apply {
            setImageBitmap(Logo.themed(resources, accent))
            adjustViewBounds = true
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            contentDescription = "DECODEX"
        }, LinearLayout.LayoutParams(-1, -2))
        header.addView(brandCol, LinearLayout.LayoutParams(0, -2, 1f))
        content.addView(header)

        content.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(-1, dp(1))
            background = Ui.grad(
                intArrayOf(Color.TRANSPARENT, Ui.alpha(accent, 110), Color.TRANSPARENT),
                GradientDrawable.Orientation.LEFT_RIGHT, 0f
            )
        })

        // ── Body ──────────────────────────────────────────────────────
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(10))
        }

        val primary = primaryButton("OTOMATIS", "Scan halaman & hitung record", pal) {
            hideMenu(); autoScan()
        }
        body.addView(primary, LinearLayout.LayoutParams(-1, -2))

        fun tileRow(left: View, right: View): LinearLayout = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(8) }
            addView(left, LinearLayout.LayoutParams(0, -2, 1f))
            addView(right, LinearLayout.LayoutParams(0, -2, 1f).also { it.marginStart = dp(8) })
        }

        val row1 = tileRow(
            menuTile(IconView.Icon.CALC, "MANUAL", "Kalkulator", pal) { hideMenu(); showCalculator() },
            menuTile(IconView.Icon.SPARKLE, "CHAT AI", "Tanya & ngobrol", pal) { hideMenu(); showChatAI() }
        )
        val row2 = tileRow(
            menuTile(IconView.Icon.BOLT, "SCAN SOAL", "Jawab otomatis", pal) { hideMenu(); showQuizSolver() },
            menuTile(IconView.Icon.RESET, "RESET", "Kosongkan hasil", pal) {
                if (busy.get()) update("SCAN MASIH BERJALAN • reset ditolak")
                else {
                    records.clear(); recordCounter = 0; pageFingerprints.clear()
                    pages = 0; lastPage = ""
                    update("HASIL DIRESET • 0 record • TOTAL 0.0")
                }
            }
        )
        // ── Halaman 1: Manual / Chat AI / Scan Soal / Reset ─────────────
        val page1 = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(baseW, LinearLayout.LayoutParams.MATCH_PARENT)
            addView(row1)
            addView(row2)
        }

        // ── Halaman 2: Pengaturan & Riwayat (akses lewat geser ke samping) ──
        val row3 = tileRow(
            menuTile(IconView.Icon.SLIDERS, "PENGATURAN", "Tema & ikon", pal) { showSettings() },
            menuTile(IconView.Icon.ACCESS, "RIWAYAT", "Scan & soal lalu", pal) { hideMenu(); showQuizHistory() }
        )
        row3.layoutParams = (row3.layoutParams as LinearLayout.LayoutParams).also { it.topMargin = dp(8) }
        val page2 = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(baseW, LinearLayout.LayoutParams.MATCH_PARENT)
            addView(row3)
            val row4 = tileRow(
                menuTile(IconView.Icon.CAPTURE, "SCAN MOTIF", "Tersinkron online", pal) { hideMenu(); showMotifPanel() },
                menuTile(IconView.Icon.BOLT, "SCAN TIRAN", "Coming soon", pal) {
                    themedDialogWindow(
                        title = "Scan Tiran", icon = IconView.Icon.BOLT, widthDp = 240,
                        message = "COMING SOON\nFitur ini segera hadir.",
                        actions = listOf(DialogAction("Mengerti", style = 1))
                    )
                }
            )
            row4.layoutParams = (row4.layoutParams as LinearLayout.LayoutParams).also { it.topMargin = dp(8) }
            addView(row4)
        }

        val pagesRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            )
            addView(page1)
            addView(page2)
        }

        // Titik indikator halaman + teks kecil biar jelas kalau tile-nya bisa digeser.
        val dot0 = pageDot(this, true, accent, Ui.alpha(pal.text, 60), 7) {}
        val dot1 = pageDot(this, false, accent, Ui.alpha(pal.text, 60), 7) {}
        val dotsInner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            addView(dot0, LinearLayout.LayoutParams(dp(7), dp(7)))
            addView(dot1, LinearLayout.LayoutParams(dp(7), dp(7)).also { it.marginStart = dp(6) })
        }
        val swipeHint = TextView(this).apply {
            text = "GESER UNTUK PENGATURAN & RIWAYAT"; textSize = 8.5f
            setTextColor(Ui.alpha(pal.text, 95))
            letterSpacing = .06f
            gravity = Gravity.CENTER
            setPadding(0, dp(5), 0, 0)
        }
        val dotsRow = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(8) }
            addView(dotsInner, LinearLayout.LayoutParams(-2, -2).also {
                it.gravity = Gravity.CENTER_HORIZONTAL
            })
            addView(swipeHint, LinearLayout.LayoutParams(-1, -2))
        }

        val pager = SnapHorizontalScroll(this).apply {
            pageCount = 2
            layoutParams = LinearLayout.LayoutParams(-1, LinearLayout.LayoutParams.WRAP_CONTENT)
            addView(pagesRow)
        }
        val dots = listOf(dot0, dot1)
        fun markActiveDot(i: Int) {
            dots.forEachIndexed { idx, d ->
                d.background = Ui.rect(if (idx == i) accent else Ui.alpha(pal.text, 60), dp(7) / 2f)
            }
            swipeHint.text = if (i == 0) "GESER UNTUK PENGATURAN & RIWAYAT" else "GESER UNTUK KEMBALI"
        }
        pager.onPageSettled = { markActiveDot(it) }
        dot0.setOnClickListener { it.haptic(); pager.goToPage(0) }
        dot1.setOnClickListener { it.haptic(); pager.goToPage(1) }
        menuPager = pager
        // Samakan lebar tiap halaman PERSIS dengan lebar viewport asli (bukan tebakan),
        // supaya tidak ada celah kosong atau halaman kepotong di sisi kanan.
        pager.doOnNextLayout {
            val v = pager.width
            if (v > 0) {
                (page1.layoutParams as LinearLayout.LayoutParams).width = v
                (page2.layoutParams as LinearLayout.LayoutParams).width = v
                pager.requestLayout()
            }
        }

        body.addView(pager)
        body.addView(dotsRow)

        // ── Status pill ───────────────────────────────────────────────
        val statusRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = Ui.rect(Ui.alpha(accent, 30), dp(12).toFloat(), Ui.alpha(accent, 110), dp(1))
            layoutParams = LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(10) }
        }
        statusRow.addView(PulseDot(this, accent),
            LinearLayout.LayoutParams(dp(14), dp(14)).also { it.marginEnd = dp(10) })
        status = TextView(this).apply {
            text = statusText("SIAP • Pilih mode scan")
            textSize = 11f
            setTextColor(Ui.alpha(pal.text, 185))
            setLineSpacing(dp(2).toFloat(), 1f)
        }
        statusRow.addView(status, LinearLayout.LayoutParams(0, -2, 1f))
        statusRow.setOnClickListener { if (!captureActive) requestCaptureAgain() }
        body.addView(statusRow)

        // ── Tombol bawah: TUTUP & SEMBUNYIKAN ─────────────────────────
        fun pillBtn(icon: IconView.Icon, label: String, tint: Int, bg: Int, stroke: Int, action: () -> Unit) =
            LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                setPadding(dp(8), 0, dp(8), 0)
                isClickable = true; isFocusable = true
                background = Ui.ripple(
                    Ui.alpha(pal.accent, 70),
                    Ui.rect(bg, dp(14).toFloat(), stroke, dp(1)),
                    dp(14).toFloat()
                )
                pressable(0.95f)
                setOnClickListener { it.haptic(); action() }
                addView(IconView(this@ScannerService, icon, tint, 2.3f),
                    LinearLayout.LayoutParams(dp(14), dp(14)).also { it.marginEnd = dp(7) })
                addView(TextView(this@ScannerService).apply {
                    text = label; textSize = 10.5f
                    setTextColor(tint)
                    typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
                    letterSpacing = .1f
                    maxLines = 1
                })
            }
        val closeBtn = pillBtn(
            IconView.Icon.CLOSE, "TUTUP", Color.rgb(255, 112, 122),
            Color.argb(45, 255, 70, 90), Color.argb(190, 255, 90, 105)
        ) { hideMenu() }
        val hideLogoBtn = pillBtn(
            IconView.Icon.EYE_OFF, "SEMBUNYI", pal.accent,
            Ui.alpha(pal.accent, 45), Ui.alpha(pal.accent, 190)
        ) { setBubbleHidden(true) }
        val bottomRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        bottomRow.addView(closeBtn, LinearLayout.LayoutParams(0, dp(44), 1f))
        bottomRow.addView(hideLogoBtn, LinearLayout.LayoutParams(0, dp(44), 1f).also { it.marginStart = dp(10) })
        body.addView(bottomRow, LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(12); it.bottomMargin = dp(10) })
        content.addView(body)

        menuAnimItems.addAll(listOf(header, primary, pager, dotsRow, statusRow, bottomRow))

        // ── Panel ─────────────────────────────────────────────────────
        val rain = MatrixRainView(this).apply {
            alpha = if (menuStyle in 7..9) 0.16f else 0f
            visibility = if (menuStyle in 7..9) View.VISIBLE else View.GONE
            frameDelay = 120L
            setColor(accent)
        }
        val grip = IconView(this, IconView.Icon.RESIZE, Ui.alpha(accent, 170)).apply {
            setPadding(dp(12), dp(12), dp(5), dp(5))
        }
        val newPanel = FloatingPanel(
            this, rain, content, grip, baseW, dp(if (menuStyle in 7..9) 6 else if (menuStyle == 12) 30 else 24).toFloat(), accent, pal.accent2, menuScale
        ) { s, done -> onPanelScaled(s, done) }
        newPanel.background = Ui.grad(
            intArrayOf(
                Ui.mix(pal.bg, pal.surfaceHi, 0.55f),
                pal.bgDeep
            ),
            GradientDrawable.Orientation.TOP_BOTTOM, 0f
        )
        newPanel.visibility = View.GONE
        menuOpen = false

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT, type,
            overlayFlags, PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = if (menuX >= 0) menuX else (dm.widthPixels - (baseW * menuScale).toInt() - dp(90)).coerceAtLeast(dp(8))
            y = if (menuY >= 0) menuY else (dm.heightPixels / 2 - dp(170)).coerceAtLeast(dp(24))
        }
        panelParams = params
        panel = newPanel
        wm.addView(newPanel, params)
        clampPanel(params, newPanel)
    }

    /** Tombol utama (CTA) berwarna gradien penuh. */
    private fun primaryButton(title: String, subtitle: String, pal: Ui.Palette, action: () -> Unit): View =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(14), dp(12), dp(14))
            isClickable = true; isFocusable = true
            background = Ui.ripple(
                Ui.alpha(pal.onAccent, 60),
                Ui.grad(intArrayOf(pal.accent, pal.accent2), GradientDrawable.Orientation.LEFT_RIGHT, dp(16).toFloat()),
                dp(16).toFloat()
            )
            val chip = FrameLayout(this@ScannerService).apply {
                background = Ui.rect(Ui.alpha(pal.onAccent, 34), dp(12).toFloat())
            }
            chip.addView(IconView(this@ScannerService, IconView.Icon.BOLT, pal.onAccent),
                FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER))
            addView(chip, LinearLayout.LayoutParams(dp(38), dp(38)))
            val col = LinearLayout(this@ScannerService).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f).also { it.marginStart = dp(12) }
            }
            col.addView(TextView(this@ScannerService).apply {
                text = title; textSize = 14.5f
                setTextColor(pal.onAccent)
                typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
                letterSpacing = .06f
            })
            col.addView(TextView(this@ScannerService).apply {
                text = subtitle; textSize = 10f
                setTextColor(Ui.alpha(pal.onAccent, 215))
                setPadding(0, dp(2), 0, 0)
            })
            addView(col)
            addView(IconView(this@ScannerService, IconView.Icon.CHEVRON, pal.onAccent, 2.4f),
                LinearLayout.LayoutParams(dp(18), dp(18)))
            pressable(0.97f)
            setOnClickListener { it.haptic(); action() }
        }

    /** Kartu aksi kecil untuk grid 2 kolom. */
    private fun menuTile(
        icon: IconView.Icon, title: String, subtitle: String, pal: Ui.Palette, action: () -> Unit
    ): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(12), dp(12), dp(12), dp(12))
        isClickable = true; isFocusable = true
        background = Ui.ripple(
            Ui.alpha(pal.accent, 70),
            Ui.grad(
                intArrayOf(Ui.alpha(pal.surfaceHi, 215), Ui.alpha(pal.surface, 215)),
                GradientDrawable.Orientation.TOP_BOTTOM, dp(18).toFloat(), Ui.alpha(pal.accent, 130), dp(1)
            ),
            dp(18).toFloat()
        )
        val chip = FrameLayout(this@ScannerService).apply {
            background = Ui.rect(Ui.alpha(pal.accent, 34), dp(12).toFloat(), Ui.alpha(pal.accent, 70), dp(1))
        }
        chip.addView(IconView(this@ScannerService, icon, pal.accent),
            FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER))
        addView(chip, LinearLayout.LayoutParams(dp(36), dp(36)))
        addView(TextView(this@ScannerService).apply {
            text = title; textSize = 12.5f
            setTextColor(pal.text)
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
            letterSpacing = .05f
            setPadding(0, dp(10), 0, 0)
        })
        addView(TextView(this@ScannerService).apply {
            text = subtitle; textSize = 10f
            setTextColor(Ui.alpha(pal.text, 190))
            setPadding(0, dp(2), 0, 0)
        })
        pressable(0.95f)
        setOnClickListener { it.haptic(); action() }
    }

    /** Jaga agar menu tidak keluar layar (header selalu bisa dijangkau). */
    private fun clampPanel(p: WindowManager.LayoutParams, pn: FloatingPanel) {
        val dm = resources.displayMetrics
        val w = pn.scaledWidth()
        val h = pn.scaledHeight()
        p.x = p.x.coerceIn(0, maxOf(0, dm.widthPixels - w))
        p.y = p.y.coerceIn(0, maxOf(0, dm.heightPixels - h))
    }

    private fun onPanelScaled(s: Float, done: Boolean) {
        menuScale = s
        val p = panelParams ?: return
        val pn = panel ?: return
        clampPanel(p, pn)
        try { wm.updateViewLayout(pn, p) } catch (_: Exception) {}
        if (done) savePanelState()
    }

    private fun savePanelState() {
        val p = panelParams ?: return
        menuX = p.x
        menuY = p.y
        prefs.edit().putFloat("menu_scale", menuScale)
            .putInt("menu_x", p.x).putInt("menu_y", p.y).apply()
    }

    private fun panelDragListener() = object : View.OnTouchListener {
        private var downX = 0f
        private var downY = 0f
        private var startX = 0
        private var startY = 0
        override fun onTouch(v: View, event: MotionEvent): Boolean {
            val p = panelParams ?: return false
            val pn = panel ?: return false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    startX = p.x
                    startY = p.y
                    pn.dragging = true
                    v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    p.x = startX + (event.rawX - downX).toInt()
                    p.y = startY + (event.rawY - downY).toInt()
                    clampPanel(p, pn)
                    try { wm.updateViewLayout(pn, p) } catch (_: Exception) {}
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    pn.dragging = false
                    savePanelState()
                    return true
                }
            }
            return false
        }
    }

    /** Tombol baris sederhana (dipakai overlay hasil). Gaya mengikuti tema aktif. */
    private fun menuButton(icon: String, title: String, subtitle: String, accent: Int, action: () -> Unit): View {
        val pal = currentPal()
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(13), dp(14), dp(13))
            isClickable = true; isFocusable = true
            background = Ui.ripple(
                Ui.alpha(accent, 70),
                Ui.grad(
                    intArrayOf(Ui.alpha(pal.surfaceHi, 215), Ui.alpha(pal.surface, 215)),
                    GradientDrawable.Orientation.TOP_BOTTOM, dp(14).toFloat(), Ui.alpha(accent, 55), dp(1)
                ),
                dp(14).toFloat()
            )
            addView(TextView(this@ScannerService).apply {
                text = icon; textSize = 16f; setTextColor(accent)
                setPadding(0, 0, dp(12), 0)
                gravity = Gravity.CENTER_VERTICAL
            })
            val col = LinearLayout(this@ScannerService).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            }
            col.addView(TextView(this@ScannerService).apply {
                text = title; textSize = 13.5f; setTextColor(pal.text)
                typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
                letterSpacing = .05f
            })
            if (subtitle.isNotEmpty()) col.addView(TextView(this@ScannerService).apply {
                text = subtitle; textSize = 10f
                setTextColor(Ui.alpha(pal.text, 130))
                setPadding(0, dp(3), 0, 0)
            })
            addView(col)
            pressable(0.97f)
            setOnClickListener { it.haptic(); action() }
            layoutParams = LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(8) }
        }
    }

    private fun toggleMenu() {
        if (menuOpen) hideMenu() else showMenu()
    }

    /** true kalau sedang maintenance / wajib update; layar penuhnya dibuka di MainActivity. */
    private fun gateBlocked(): Boolean {
        UpdateGate.current(this) ?: return false
        try {
            startActivity(Intent(this, MainActivity::class.java).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
            ))
        } catch (_: Exception) {
            android.widget.Toast.makeText(this, "Aplikasi sedang maintenance", android.widget.Toast.LENGTH_LONG).show()
        }
        return true
    }

    private fun showMenu(quick: Boolean = false) {
        // Status terbaru datang belakangan: kalau ternyata terkunci, menu ditutup lagi.
        UpdateGate.refresh(this) {
            if (menuOpen && UpdateGate.current(this) != null) { hideMenu(); gateBlocked() }
        }
        if (gateBlocked()) return
        val p = panel ?: return
        menuOpen = true
        p.animate().cancel()
        p.alpha = 0f
        p.scaleX = if (quick) 1f else 0.9f
        p.scaleY = p.scaleX
        p.translationX = if (quick) -dp(28).toFloat() else 0f
        menuAnimItems.forEach { it.animate().cancel(); it.alpha = if (quick) 1f else 0f; it.translationY = 0f }
        menuPager?.resetToFirstPage()
        p.visibility = View.VISIBLE
        p.requestLayout() // supaya animasi tetap jalan kalau tombol kembali diketuk dua kali
        // Setelah ukuran diketahui: jaga di dalam layar, lalu mekar dari arah bubble.
        p.doOnNextLayout {
            menuPager?.resetToFirstPage()
            val pp = panelParams
            if (pp != null) {
                clampPanel(pp, p)
                try { wm.updateViewLayout(p, pp) } catch (_: Exception) {}
            }
            val bp = bubbleParams
            val dm = resources.displayMetrics
            if (bp != null && pp != null) {
                p.pivotX = (dm.widthPixels - bp.x - bp.width / 2f - pp.x).coerceIn(0f, p.width.toFloat())
                p.pivotY = (dm.heightPixels / 2f + bp.y - pp.y).coerceIn(0f, p.height.toFloat())
            }
            if (!menuOpen) return@doOnNextLayout
            p.animate().alpha(1f).scaleX(1f).scaleY(1f).translationX(0f)
                .setDuration(if (quick) 120L else 170L).setInterpolator(DecelerateInterpolator(2f)).withLayer().start()
            if (quick) return@doOnNextLayout
            // Item naik satu per satu.
            menuAnimItems.forEachIndexed { i, v ->
                v.translationY = dp(10).toFloat()
                v.animate().alpha(1f).translationY(0f)
                    .setStartDelay(i * 20L).setDuration(160)
                    .setInterpolator(DecelerateInterpolator(2f)).start()
            }
        }
        bubble?.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
    }

    /** Tombol kembali: menu dan panel lama berganti halus (cross-fade). */
    private fun backToMenu(old: View) {
        showMenu(quick = true)
        // Menu langsung solid; panel lama baru dilepas setelah menu sempat tergambar (tanpa cross-fade).
        panel?.let { it.animate().cancel(); it.alpha = 1f; it.scaleX = 1f; it.scaleY = 1f; it.translationX = 0f }
        old.animate().cancel()
        handler.postDelayed({
            old.visibility = View.GONE
            try { wm.removeView(old) } catch (_: Exception) {}
        }, 90)
    }

    private fun hideMenu() {
        val p = panel ?: return
        if (!menuOpen) return
        menuOpen = false
        p.animate().cancel()
        p.animate().alpha(0f).scaleX(0.92f).scaleY(0.92f).setDuration(160)
            .setInterpolator(AccelerateDecelerateInterpolator())
            .withEndAction {
                if (!menuOpen) {
                    p.visibility = View.GONE
                    p.alpha = 1f
                    p.scaleX = 1f
                    p.scaleY = 1f
                }
            }.start()
    }

    private fun showCalculator() {
        val pal = currentPal()
        val accent = pal.accent
        val type = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                   else WindowManager.LayoutParams.TYPE_PHONE

        var expression = ""
        var justEvaluated = false
        val dm = resources.displayMetrics
        val baseW = minOf(dp(304), dm.widthPixels - dp(16)).coerceAtLeast(dp(220))

        // ── Konten (dibungkus panel scalable di bawah) ─────────────────
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        // ── Display ──────────────────────────────────────────────────
        val displayExpr = TextView(this).apply {
            text = ""; textSize = 12.5f; gravity = Gravity.END
            setTextColor(Ui.alpha(accent, 155))
            typeface = android.graphics.Typeface.MONOSPACE
            setSingleLine(true)
            ellipsize = android.text.TextUtils.TruncateAt.START
        }
        val displayResult = TextView(this).apply {
            text = "0"; textSize = 34f; gravity = Gravity.END
            setTextColor(pal.text)
            typeface = android.graphics.Typeface.create("sans-serif-light", android.graphics.Typeface.NORMAL)
            setSingleLine(true)
            ellipsize = android.text.TextUtils.TruncateAt.START
        }

        fun updateDisplay() {
            displayExpr.text = expression
            if (justEvaluated) return
            val preview = evaluateExpression(expression)
            displayResult.text = when {
                preview != null && expression.isNotEmpty() ->
                    String.format(Locale.US, "%.8f", preview).trimEnd('0').trimEnd('.')
                expression.isEmpty() -> "0"
                else -> expression.takeLast(14)
            }
        }

        // ── Header (drag) ────────────────────────────────────────────
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(10))
            background = Ui.grad(
                intArrayOf(Ui.alpha(pal.surfaceHi, 240), Ui.alpha(pal.surface, 230)),
                GradientDrawable.Orientation.TOP_BOTTOM,
                dp(22).toFloat()
            )
        }
        val iconBox = FrameLayout(this).apply {
            background = Ui.rect(Ui.alpha(accent, 32), dp(12).toFloat())
        }
        iconBox.addView(IconView(this, IconView.Icon.CALC, accent),
            FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER))
        header.addView(iconBox, LinearLayout.LayoutParams(dp(36), dp(36)))
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f).also { it.marginStart = dp(10) }
        }
        titleCol.addView(TextView(this).apply {
            text = "KALKULATOR"; textSize = 14f
            setTextColor(pal.text)
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
            letterSpacing = .06f
        })
        titleCol.addView(TextView(this).apply {
            text = "MANUAL INPUT"; textSize = 9f
            setTextColor(Ui.alpha(accent, 170)); letterSpacing = .18f
            setPadding(0, dp(2), 0, 0)
        })
        header.addView(titleCol)
        val closeBtn = FrameLayout(this).apply {
            background = Ui.rect(Ui.alpha(pal.text, 12), dp(10).toFloat())
            isClickable = true; isFocusable = true
            pressable(0.90f)
        }
        closeBtn.addView(IconView(this, IconView.Icon.CLOSE, Ui.alpha(pal.text, 180), 2.4f),
            FrameLayout.LayoutParams(dp(14), dp(14), Gravity.CENTER))
        val backBtnCalc = FrameLayout(this).apply {
            background = Ui.rect(Ui.alpha(pal.text, 12), dp(10).toFloat())
            isClickable = true; isFocusable = true; pressable(0.88f)
        }
        backBtnCalc.addView(IconView(this, IconView.Icon.CHEVRON, Ui.alpha(pal.text, 190), 2.5f),
            FrameLayout.LayoutParams(dp(14), dp(14), Gravity.CENTER))
        header.addView(backBtnCalc, LinearLayout.LayoutParams(dp(34), dp(34)).also { it.marginEnd = dp(8) })
        header.addView(closeBtn, LinearLayout.LayoutParams(dp(32), dp(32)))
        content.addView(header)

        // Gradien divider
        content.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(-1, dp(1))
            background = Ui.grad(
                intArrayOf(Color.TRANSPARENT, Ui.alpha(accent, 100), Color.TRANSPARENT),
                GradientDrawable.Orientation.LEFT_RIGHT, 0f
            )
        })

        // ── Display area ─────────────────────────────────────────────
        val displayArea = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.END
            setPadding(dp(20), dp(14), dp(20), dp(10))
            background = Ui.rect(Ui.alpha(accent, 10), 0f)
        }
        displayArea.addView(displayExpr, LinearLayout.LayoutParams(-1, -2))
        displayArea.addView(displayResult, LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(4) })
        content.addView(displayArea)

        content.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(-1, dp(1))
            background = Ui.rect(Ui.alpha(pal.text, 18), 0f)
        })

        // ── Tombol ───────────────────────────────────────────────────
        fun calcBtn(label: String, kind: Int): View {
            // kind: 0=angka, 1=operator, 2=fungsi, 3=equals
            val bg = when (kind) {
                1 -> Ui.rect(Ui.alpha(accent, 32), dp(14).toFloat(), Ui.alpha(accent, 50), dp(1))
                2 -> Ui.rect(Ui.alpha(pal.text, 14), dp(14).toFloat(), Ui.alpha(pal.text, 22), dp(1))
                3 -> Ui.grad(intArrayOf(accent, pal.accent2), GradientDrawable.Orientation.TL_BR, dp(14).toFloat())
                else -> Ui.rect(Ui.alpha(pal.surfaceHi, 200), dp(14).toFloat(), Ui.alpha(pal.text, 14), dp(1))
            }
            val textColor = when (kind) {
                3 -> pal.onAccent
                1 -> accent
                2 -> Ui.alpha(pal.text, 185)
                else -> pal.text
            }
            return TextView(this).apply {
                text = label; textSize = 19f; gravity = Gravity.CENTER
                setTextColor(textColor)
                typeface = when (kind) {
                    1, 3 -> android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
                    else -> android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.NORMAL)
                }
                background = Ui.ripple(Ui.alpha(if (kind == 3) pal.onAccent else accent, 55), bg, dp(14).toFloat())
                pressable(if (kind == 3) 0.95f else 0.93f)
            }
        }

        val grid = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(10), dp(10), dp(14))
        }
        val rows = listOf(
            listOf("C" to 2, "( )" to 1, "%" to 1, "÷" to 1),
            listOf("7" to 0, "8" to 0, "9" to 0, "×" to 1),
            listOf("4" to 0, "5" to 0, "6" to 0, "−" to 1),
            listOf("1" to 0, "2" to 0, "3" to 0, "+" to 1),
            listOf("±" to 2, "0" to 0, "." to 0, "=" to 3)
        )
        for ((ri, row) in rows.withIndex()) {
            val rowLayout = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(-1, -2)
                    .also { if (ri > 0) it.topMargin = dp(7) }
            }
            for ((ci, pair) in row.withIndex()) {
                val (label, kind) = pair
                val btn = calcBtn(label, kind)
                btn.layoutParams = LinearLayout.LayoutParams(0, dp(54), 1f)
                    .also { if (ci > 0) it.marginStart = dp(7) }
                btn.setOnClickListener {
                    btn.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
                    when (label) {
                        "C" -> { expression = ""; justEvaluated = false; displayResult.text = "0"; displayExpr.text = "" }
                        "=" -> {
                            val res = evaluateExpression(expression)
                            if (res != null) {
                                val fmt = String.format(Locale.US, "%.8f", res).trimEnd('0').trimEnd('.')
                                displayExpr.text = "$expression ="
                                displayResult.text = fmt
                                expression = fmt; justEvaluated = true
                            } else { displayResult.text = "ERROR" }
                            return@setOnClickListener
                        }
                        "÷" -> { if (justEvaluated) justEvaluated = false; expression += "/" }
                        "×" -> { if (justEvaluated) justEvaluated = false; expression += "*" }
                        "−" -> { if (justEvaluated) justEvaluated = false; expression += "-" }
                        "( )" -> {
                            if (justEvaluated) justEvaluated = false
                            val opens = expression.count { it == '(' }
                            val closes = expression.count { it == ')' }
                            expression += if (opens > closes) ")" else "("
                        }
                        "±" -> {
                            val num = evaluateExpression(expression)
                            if (num != null) {
                                expression = String.format(Locale.US, "%.8f", -num).trimEnd('0').trimEnd('.')
                                justEvaluated = false
                            }
                        }
                        else -> { if (justEvaluated) { expression = ""; justEvaluated = false }; expression += label }
                    }
                    updateDisplay()
                }
                rowLayout.addView(btn)
            }
            grid.addView(rowLayout)
        }
        content.addView(grid)

        // ── Window ───────────────────────────────────────────────────
        val calcParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT, type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.CENTER
            softInputMode = android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE }

        val calcBg = Ui.grad(
            intArrayOf(Ui.alpha(Ui.mix(pal.bg, pal.surfaceHi, 0.6f), 248), Ui.alpha(pal.bgDeep, 250)),
            GradientDrawable.Orientation.TOP_BOTTOM, dp(22).toFloat(),
            Ui.alpha(accent, 90), dp(1)
        )
        val root = wrapScalablePanel(content, baseW, accent, pal.accent2, "scale_calc", calcBg, calcParams)

        // Pop-in animation (alpha/scale di-set SEBELUM addView agar tidak ada kedipan)
        root.alpha = 0f; root.scaleX = 0.82f; root.scaleY = 0.82f
        try { wm.addView(root, calcParams) } catch (_: Exception) { return }

        root.animate().alpha(1f).scaleX(1f).scaleY(1f)
            .setDuration(260).setInterpolator(android.view.animation.OvershootInterpolator(1.6f)).start()

        // Drag header
        header.setOnTouchListener(object : View.OnTouchListener {
            private var dx = 0f; private var dy = 0f
            private var sx = 0; private var sy = 0
            override fun onTouch(v: View, e: MotionEvent): Boolean {
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> { dx = e.rawX; dy = e.rawY; sx = calcParams.x; sy = calcParams.y; return true }
                    MotionEvent.ACTION_MOVE -> {
                        calcParams.x = sx + (e.rawX - dx).toInt()
                        calcParams.y = sy + (e.rawY - dy).toInt()
                        try { wm.updateViewLayout(root, calcParams) } catch (_: Exception) {}
                        return true
                    }
                }
                return false
            }
        })
        backBtnCalc.setOnClickListener {
            backToMenu(root)
        }
        closeBtn.setOnClickListener {
            root.animate().alpha(0f).scaleX(0.82f).scaleY(0.82f).setDuration(180)
                .setInterpolator(android.view.animation.AccelerateInterpolator(1.4f))
                .withEndAction { root.visibility = View.GONE; try { wm.removeView(root) } catch (_: Exception) {} }.start()
        }
    }


    /**
     * Bungkus [content] dengan FloatingPanel agar panel bisa di-resize dengan HALUS —
     * seret pojok kanan-bawah atau cubit (pinch) — persis seperti menu utama,
     * lengkap dengan border gradien yang ikut "bernapas" dan membesar proporsional.
     * Skala disimpan di prefs[scaleKey] supaya diingat lain kali panel ini dibuka.
     * [windowParams] di-update otomatis tiap skala berubah agar jendela ikut membesar/mengecil.
     */
    private fun wrapScalablePanel(
        content: View,
        baseWidthPx: Int,
        accent: Int,
        accent2: Int,
        scaleKey: String,
        bg: android.graphics.drawable.Drawable,
        windowParams: WindowManager.LayoutParams,
        cornerPx: Float = dp(22).toFloat(),
        elevationPx: Float = dp(24).toFloat()
    ): FloatingPanel {
        val grip = IconView(this, IconView.Icon.RESIZE, Ui.alpha(accent, 170)).apply {
            setPadding(dp(12), dp(12), dp(5), dp(5))
        }
        val rain = View(this) // placeholder transparan, tanpa efek matrix-rain
        val savedScale = prefs.getFloat(scaleKey, 1f).coerceIn(FloatingPanel.MIN_SCALE, FloatingPanel.MAX_SCALE)
        lateinit var panel: FloatingPanel
        panel = FloatingPanel(this, rain, content, grip, baseWidthPx, cornerPx, accent, accent2, savedScale) { s, done ->
            try { wm.updateViewLayout(panel, windowParams) } catch (_: Exception) {}
            if (done) prefs.edit().putFloat(scaleKey, s).apply()
        }
        panel.background = bg
        panel.elevation = elevationPx
        return panel
    }

    /**
     * ScrollView yang MEMBATASI tingginya sendiri ke [maxHeightProvider] px, berapa pun
     * spec tinggi yang diberikan induknya. Dipakai di dalam panel yang di-resize lewat skala
     * (FloatingPanel mengukur kontennya dengan tinggi UNSPECIFIED / menyesuaikan konten),
     * supaya daftar yang panjang (chat, dsb) tidak melebar menampung semua item sekaligus —
     * tetap dibatasi lalu discroll, sekaligus tetap ikut membesar/mengecil saat panel di-scale.
     */
    private fun cappedScrollView(maxHeightProvider: () -> Int): ScrollView =
        object : ScrollView(this) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val spec = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.EXACTLY) heightMeasureSpec
                    else MeasureSpec.makeMeasureSpec(maxHeightProvider(), MeasureSpec.AT_MOST)
                super.onMeasure(widthMeasureSpec, spec)
            }
        }.apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }

    private fun evaluateExpression(expression: String): Double? {
        val source = expression.replace(" ", "").replace(',', '.')
        if (source.isBlank() || !source.matches(Regex("[0-9.+\\-*/()]+"))) return null
        return try {
            class Parser(private val s: String) {
                var i = 0
                fun parse(): Double {
                    val v = expr()
                    if (i != s.length || !v.isFinite()) throw IllegalArgumentException()
                    return v
                }
                private fun expr(): Double {
                    var v = term()
                    while (i < s.length && (s[i] == '+' || s[i] == '-')) {
                        val op = s[i++]; val r = term()
                        v = if (op == '+') v + r else v - r
                    }
                    return v
                }
                private fun term(): Double {
                    var v = factor()
                    while (i < s.length && (s[i] == '*' || s[i] == '/')) {
                        val op = s[i++]; val r = factor()
                        if (op == '/' && r == 0.0) throw IllegalArgumentException()
                        v = if (op == '*') v * r else v / r
                    }
                    return v
                }
                private fun factor(): Double {
                    if (i < s.length && (s[i] == '+' || s[i] == '-')) {
                        val sign = s[i++]
                        val n = factor()
                        return if (sign == '-') -n else n
                    }
                    if (i < s.length && s[i] == '(') {
                        i++; val v = expr()
                        if (i >= s.length || s[i++] != ')') throw IllegalArgumentException()
                        return v
                    }
                    val begin = i
                    while (i < s.length && (s[i].isDigit() || s[i] == '.')) i++
                    if (begin == i) throw IllegalArgumentException()
                    return s.substring(begin, i).toDouble()
                }
            }
            Parser(source).parse()
        } catch (_: Exception) { null }
    }

    private fun showSettings() {
        val pal = currentPal()
        val accent = pal.accent
        val dm = resources.displayMetrics
        val type = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                   else WindowManager.LayoutParams.TYPE_PHONE

        // ── Overlay dim ───────────────────────────────────────────────
        val dim = View(this).apply {
            setBackgroundColor(Color.argb(140, 0, 0, 0))
        }
        val dimParams = WindowManager.LayoutParams(
            -1, -1, type,
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START }

        // ── Root card ─────────────────────────────────────────────────
        // Latar & border kartu dipasang di FloatingPanel (agar bisa di-resize), bukan di kartu.
        val settingsBg = Ui.grad(
            intArrayOf(
                Ui.alpha(Ui.mix(pal.bg, pal.surfaceHi, 0.65f), 252),
                Ui.alpha(pal.bgDeep, 254)
            ),
            GradientDrawable.Orientation.TOP_BOTTOM,
            dp(26).toFloat(), Ui.alpha(accent, 70), dp(1)
        )
        val card = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val cardW = minOf((dm.widthPixels * 0.92f).toInt(), dp(420))
        val cardParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT, type,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.CENTER }
        var rootRef: FloatingPanel? = null   // panel yang bisa di-resize (diisi sebelum ditampilkan)

        fun dismiss() {
            val target: View = rootRef ?: card
            target.animate().alpha(0f).translationY(dp(24).toFloat()).scaleX(0.94f).scaleY(0.94f)
                .setDuration(200).setInterpolator(android.view.animation.AccelerateInterpolator(1.4f))
                .withEndAction {
                    target.visibility = View.GONE; target.visibility = View.GONE; dim.visibility = View.GONE
                    try { wm.removeView(target) } catch (_: Exception) {}
                    try { wm.removeView(dim) } catch (_: Exception) {}
                }.start()
            dim.animate().alpha(0f).setDuration(180).start()
        }

        // ── Header ────────────────────────────────────────────────────
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(16))
            background = Ui.grad(
                intArrayOf(Ui.alpha(pal.surfaceHi, 240), Ui.alpha(pal.surface, 215)),
                GradientDrawable.Orientation.TOP_BOTTOM, dp(26).toFloat()
            )
        }
        val iconTile = FrameLayout(this).apply {
            background = Ui.grad(
                intArrayOf(Ui.alpha(accent, 70), Ui.alpha(pal.accent2, 22)),
                GradientDrawable.Orientation.TL_BR, dp(14).toFloat(), Ui.alpha(accent, 110), dp(1)
            )
        }
        iconTile.addView(IconView(this, IconView.Icon.SLIDERS, accent, 2f),
            FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER))
        header.addView(iconTile, LinearLayout.LayoutParams(dp(44), dp(44)))
        val hCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f).also { it.marginStart = dp(14) }
        }
        hCol.addView(TextView(this).apply {
            text = "PENGATURAN"; textSize = 18f; setTextColor(pal.text)
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
            letterSpacing = .06f
        })
        hCol.addView(TextView(this).apply {
            text = "SCANNER AI CONFIG"; textSize = 9.5f
            setTextColor(Ui.alpha(accent, 175)); letterSpacing = .20f
            setPadding(0, dp(3), 0, 0)
        })
        header.addView(hCol)
        val xBtn = FrameLayout(this).apply {
            background = Ui.rect(Ui.alpha(pal.text, 10), dp(10).toFloat())
            isClickable = true; isFocusable = true; pressable(0.88f)
            setOnClickListener { it.haptic(); dismiss() }
        }
        xBtn.addView(IconView(this, IconView.Icon.CLOSE, Ui.alpha(pal.text, 170), 2.4f),
            FrameLayout.LayoutParams(dp(14), dp(14), Gravity.CENTER))
        header.addView(xBtn, LinearLayout.LayoutParams(dp(32), dp(32)))
        card.addView(header)

        card.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(-1, dp(1))
            background = Ui.grad(
                intArrayOf(Color.TRANSPARENT, Ui.alpha(accent, 85), Color.TRANSPARENT),
                GradientDrawable.Orientation.LEFT_RIGHT, 0f
            )
        })

        // ── Body (scrollable) ────────────────────────────────────────
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(4))
        }
        // Tinggi area scroll mengikuti skala panel supaya tombol SIMPAN tidak terpotong
        // di layar saat panel diperbesar (skala 1 = 60% tinggi layar, seperti sebelumnya).
        val scroll = object : ScrollView(this) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val s = rootRef?.panelScale ?: 1f
                val h = minOf(
                    (dm.heightPixels * 0.60f).toInt(),
                    (dm.heightPixels * 0.94f / s).toInt() - dp(190)
                ).coerceAtLeast(dp(140))
                super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY))
            }
        }.apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(body)
        }
        card.addView(scroll, LinearLayout.LayoutParams(-1, -2))

        // ── AI PROVIDER SELECTOR ───────────────────────────────────────
        // Data class provider
        data class AiProvider(val name: String, val icon: String, val url: String, val model: String, val authType: String, val hint: String)
        val providers = listOf(
            AiProvider("Groq",        "⚡", "https://api.groq.com/openai/v1/chat/completions",                        "openai/gpt-oss-20b",                  "bearer", "gsk_..."),
            AiProvider("OpenAI",      "🤖", "https://api.openai.com/v1/chat/completions",                             "gpt-4o-mini",                         "bearer", "sk-..."),
            AiProvider("Gemini",      "✨", "https://generativelanguage.googleapis.com/v1beta/models/gemini-3.8-flash:generateContent", "gemini-3.8-flash", "gemini", "AIza..."),
            AiProvider("Anthropic",   "🧠", "https://api.anthropic.com/v1/messages",                                  "claude-haiku-5-5",                    "anthropic", "sk-ant-..."),
            AiProvider("OpenRouter",  "🔀", "https://openrouter.ai/api/v1/chat/completions",                          "meta-llama/llama-3.1-8b-instruct:free","bearer", "sk-or-..."),
            AiProvider("DeepSeek",    "🌊", "https://api.deepseek.com/v1/chat/completions",                           "deepseek-chat",                       "bearer", "sk-..."),
            AiProvider("Mistral",     "💨", "https://api.mistral.ai/v1/chat/completions",                             "mistral-small-latest",                "bearer", "..."),
            AiProvider("Together AI", "🤝", "https://api.together.xyz/v1/chat/completions",                           "meta-llama/Llama-3-8b-chat-hf",       "bearer", "..."),
            AiProvider("Custom",      "⚙️", "", "",                                                                   "bearer", "API Key...")
        )

        var selectedProvider = run {
            val saved = prefs.getString("ai_provider", "Groq") ?: "Groq"
            providers.indexOfFirst { it.name == saved }.coerceAtLeast(0)
        }

        body.addView(settingLabel("PILIH PROVIDER AI", accent, pal))

        // Grid provider 3 kolom
        val providerGrid = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(10); it.bottomMargin = dp(14) }
        }
        val providerCards = mutableListOf<LinearLayout>()

        fun buildProviderCard(idx: Int): LinearLayout {
            val p2 = providers[idx]
            val isSel = idx == selectedProvider
            val c = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(8), dp(10), dp(8), dp(10))
                background = if (isSel)
                    Ui.grad(intArrayOf(Ui.alpha(accent, 60), Ui.alpha(accent, 25)),
                        GradientDrawable.Orientation.TOP_BOTTOM, dp(14).toFloat(), Ui.alpha(accent, 120), dp(1))
                else
                    Ui.grad(intArrayOf(Ui.alpha(pal.surfaceHi, 200), Ui.alpha(pal.surface, 190)),
                        GradientDrawable.Orientation.TOP_BOTTOM, dp(14).toFloat(), Ui.alpha(accent, 30), dp(1))
                isClickable = true; isFocusable = true; pressable(0.95f)
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            }
            c.addView(TextView(this).apply {
                text = p2.icon; textSize = 20f; gravity = Gravity.CENTER
                setPadding(0, 0, 0, dp(4))
            })
            c.addView(TextView(this).apply {
                text = p2.name; textSize = 10f; gravity = Gravity.CENTER
                setTextColor(if (isSel) accent else Ui.alpha(pal.text, 180))
                typeface = if (isSel) android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
                           else android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.NORMAL)
            })
            return c
        }

        // Build 3 baris grid 3-3-3
        fun rebuildProviderGrid(apiKeyInput: EditText, apiUrlInput: EditText, apiModelInput: EditText) {
            providerGrid.removeAllViews()
            providerCards.clear()
            val rows = listOf(providers.indices.take(3), providers.indices.drop(3).take(3), providers.indices.drop(6))
            for (rowIdx in rows) {
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(-1, -2).also { if (rowIdx != rows.first()) it.topMargin = dp(6) }
                }
                for (idx in rowIdx) {
                    val card = buildProviderCard(idx)
                    card.setOnClickListener { v ->
                        v.haptic()
                        selectedProvider = idx
                        val prov = providers[idx]
                        // Auto-fill URL & model jika bukan Custom dan field masih default
                        if (prov.name != "Custom") {
                            apiUrlInput.setText(prov.url)
                            apiModelInput.setText(prov.model)
                            apiKeyInput.hint = prov.hint
                        }
                        rebuildProviderGrid(apiKeyInput, apiUrlInput, apiModelInput)
                    }
                    row.addView(card, LinearLayout.LayoutParams(0, -2, 1f).also {
                        if (idx != rowIdx.first()) it.marginStart = dp(6)
                    })
                    providerCards.add(card)
                }
                providerGrid.addView(row)
            }
        }

        // Field API Key, URL, Model — dibuat dulu, baru grid di-build
        fun makeEditText(value: String, hintText: String, bottomMargin: Int = 22): EditText =
            EditText(ContextThemeWrapper(this, android.R.style.Theme_DeviceDefault)).apply {
                setText(value); hint = hintText; setSingleLine(true)
                inputType = android.text.InputType.TYPE_CLASS_TEXT
                textSize = 12.5f; setTextColor(pal.text)
                setHintTextColor(Ui.alpha(pal.text, 60))
                typeface = android.graphics.Typeface.MONOSPACE
                setPadding(dp(14), dp(13), dp(14), dp(13))
                background = Ui.grad(
                    intArrayOf(Ui.alpha(pal.surfaceHi, 220), Ui.alpha(pal.surface, 210)),
                    GradientDrawable.Orientation.TOP_BOTTOM, dp(14).toFloat(), Ui.alpha(accent, 65), dp(1)
                )
                layoutParams = LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(8); it.bottomMargin = dp(bottomMargin) }
            }

        val savedKey   = SecureStore.get(prefs, "groq_api_key")
        val savedUrl   = (prefs.getString("api_url", providers[selectedProvider].url) ?: providers[selectedProvider].url).replace("gemini-2.0-flash", "gemini-3.8-flash")
        val savedModel = (prefs.getString("api_model", providers[selectedProvider].model) ?: providers[selectedProvider].model).replace("gemini-2.0-flash", "gemini-3.8-flash")
        val apiKeyInput  = makeEditText(savedKey, providers[selectedProvider].hint)
        val apiUrlInput  = makeEditText(savedUrl.ifBlank { providers[selectedProvider].url }, "API Endpoint URL")
        val apiModelInput= makeEditText(savedModel.ifBlank { providers[selectedProvider].model }, "Nama model", 22)

        apiKeyInput.transformationMethod = android.text.method.PasswordTransformationMethod.getInstance()

        // Render grid setelah field siap
        rebuildProviderGrid(apiKeyInput, apiUrlInput, apiModelInput)
        body.addView(providerGrid)

        // Info label provider terpilih — diupdate setiap kali provider berganti
        fun providerInfoText(idx: Int): String {
            val prov = providers[idx]
            return "Auth: ${prov.authType.uppercase()}  ·  Format: ${if (prov.authType == "gemini") "Gemini" else if (prov.authType == "anthropic") "Anthropic" else "OpenAI-compatible"}"
        }
        val providerInfoLabel = TextView(this).apply {
            text = providerInfoText(selectedProvider)
            textSize = 10f
            setTextColor(Ui.alpha(accent, 160))
            typeface = android.graphics.Typeface.MONOSPACE
            setPadding(0, 0, 0, dp(8))
        }
        body.addView(providerInfoLabel)

        // Patch: inject providerInfoLabel update ke dalam rebuildProviderGrid logic via post-select hook
        // Bungkus ulang fungsi rebuildProviderGrid agar update label info
        fun rebuildProviderGridWithInfo(aKey: EditText, aUrl: EditText, aMod: EditText) {
            rebuildProviderGrid(aKey, aUrl, aMod)
            providerInfoLabel.text = providerInfoText(selectedProvider)
        }
        // Re-attach click dengan fungsi baru
        providerGrid.post {
            // Pasang ulang listener setelah grid dirender pertama kali
            fun reattachGrid() {
                providerGrid.removeAllViews()
                val rows2 = listOf(providers.indices.take(3), providers.indices.drop(3).take(3), providers.indices.drop(6))
                for (rowIdx in rows2) {
                    val row2 = LinearLayout(this@ScannerService).apply {
                        orientation = LinearLayout.HORIZONTAL
                        layoutParams = LinearLayout.LayoutParams(-1, -2).also { if (rowIdx != rows2.first()) it.topMargin = dp(6) }
                    }
                    for (idx in rowIdx) {
                        val card2 = buildProviderCard(idx)
                        card2.setOnClickListener { v ->
                            v.haptic()
                            selectedProvider = idx
                            val prov = providers[idx]
                            if (prov.name != "Custom") {
                                apiUrlInput.setText(prov.url)
                                apiModelInput.setText(prov.model)
                                apiKeyInput.hint = prov.hint
                            }
                            reattachGrid()
                            providerInfoLabel.text = providerInfoText(selectedProvider)
                        }
                        row2.addView(card2, LinearLayout.LayoutParams(0, -2, 1f).also {
                            if (idx != rowIdx.first()) it.marginStart = dp(6)
                        })
                    }
                    providerGrid.addView(row2)
                }
            }
            reattachGrid()
        }

        body.addView(settingLabel("API KEY", accent, pal))
        body.addView(apiKeyInput)

        body.addView(settingLabel("API URL", accent, pal))
        body.addView(apiUrlInput)

        body.addView(settingLabel("MODEL AI", accent, pal))
        body.addView(apiModelInput)

        // ── Opasitas ──────────────────────────────────────────────────
        val opVal = TextView(this).apply {
            text = "$bubbleOpacity%"; textSize = 12f
            setTextColor(accent)
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
        }
        val opRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        
        opRow.addView(opVal)
        body.addView(settingLabel("OPASITAS BUBBLE", accent, pal))
        body.addView(opRow, LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(6); it.bottomMargin = dp(4) })

        val seek = SeekBar(ContextThemeWrapper(this, android.R.style.Theme_DeviceDefault)).apply {
            max = 100; progress = bubbleOpacity
            progressTintList = android.content.res.ColorStateList.valueOf(accent)
            thumbTintList = android.content.res.ColorStateList.valueOf(accent)
            layoutParams = LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(10); it.bottomMargin = dp(22) }
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, value: Int, fromUser: Boolean) {
                    bubbleOpacity = value.coerceAtLeast(20)
                    opVal.text = "$bubbleOpacity%"
                    bubble?.alpha = bubbleOpacity / 100f
                }
                override fun onStartTrackingTouch(bar: SeekBar?) {}
                override fun onStopTrackingTouch(bar: SeekBar?) {}
            })
        }
        body.addView(seek)

        // ── Tema ──────────────────────────────────────────────────────
        body.addView(settingLabel("TEMA WARNA", accent, pal))
        val themeNames = Ui.themeNames
        val themeAccents = themeNames.indices.map { Ui.palette(it).accent }
        var selectedTheme = menuStyle

        // 2×2 grid
        val themeGrid = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(12); it.bottomMargin = dp(6) }
        }
        val themeCards = mutableListOf<LinearLayout>()

        fun buildThemeCard(idx: Int): LinearLayout {
            val ta = themeAccents[idx]
            val isSel = idx == selectedTheme
            val tPal = Ui.palette(idx)
            val card2 = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(13), dp(14), dp(13))
                background = if (isSel)
                    Ui.grad(intArrayOf(Ui.alpha(ta, 55), Ui.alpha(ta, 18)),
                        GradientDrawable.Orientation.LEFT_RIGHT, dp(16).toFloat(), Ui.alpha(ta, 110), dp(1))
                else Ui.grad(
                    intArrayOf(Ui.alpha(tPal.surfaceHi, 200), Ui.alpha(tPal.surface, 190)),
                    GradientDrawable.Orientation.TOP_BOTTOM, dp(16).toFloat(), Ui.alpha(ta, 30), dp(1))
                isClickable = true; isFocusable = true; pressable(0.97f)
                layoutParams = LinearLayout.LayoutParams(-1, -2)
            }
            // color dot
            val dot = View(this).apply {
                background = Ui.rect(ta, dp(6).toFloat())
                layoutParams = LinearLayout.LayoutParams(dp(12), dp(12)).also { it.marginEnd = dp(12) }
            }
            card2.addView(dot)
            card2.addView(TextView(this).apply {
                text = themeNames[idx]; textSize = 13.5f
                setTextColor(if (isSel) ta else Ui.alpha(pal.text, 190))
                typeface = if (isSel)
                    android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
                else android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.NORMAL)
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            })
            if (isSel) card2.addView(IconView(this, IconView.Icon.CHECK, ta, 2.6f),
                LinearLayout.LayoutParams(dp(16), dp(16)))
            return card2
        }

        // FIX: hapus render awal tanpa click handler, langsung pakai rebuildThemeGrid
        fun rebuildThemeGrid() {
            themeGrid.removeAllViews()
            for (i in themeNames.indices) {
                val ci = i
                val c = buildThemeCard(i)
                c.setOnClickListener { v ->
                    v.haptic()
                    selectedTheme = ci
                    rebuildThemeGrid()
                }
                themeGrid.addView(c, LinearLayout.LayoutParams(-1, -2).also { if (i > 0) it.topMargin = dp(8) })
            }
        }
        rebuildThemeGrid()
        body.addView(themeGrid)
        body.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(-1, dp(20))
        })

        // ── Action buttons ────────────────────────────────────────────
        card.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(-1, dp(1))
                .also { it.marginStart = dp(0); it.marginEnd = dp(0) }
            background = Ui.rect(Ui.alpha(pal.text, 15), 0f)
        })
        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(26))   // ruang untuk grip resize di pojok
        }

        fun actionBtn(label: String, filled: Boolean = false, danger: Boolean = false): TextView =
            TextView(this).apply {
                text = label; textSize = 12.5f; gravity = Gravity.CENTER
                letterSpacing = .10f
                typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
                setPadding(dp(16), dp(11), dp(16), dp(11))
                val col = if (danger) Color.rgb(255,92,110) else accent
                setTextColor(if (filled) pal.onAccent else Ui.alpha(pal.text, 180))
                background = when {
                    filled -> Ui.ripple(Ui.alpha(pal.onAccent, 55),
                        Ui.grad(intArrayOf(col, pal.accent2), GradientDrawable.Orientation.LEFT_RIGHT, dp(12).toFloat()),
                        dp(12).toFloat())
                    danger -> Ui.ripple(Ui.alpha(col, 55),
                        Ui.rect(Ui.alpha(col, 20), dp(12).toFloat(), Ui.alpha(col, 60), dp(1)),
                        dp(12).toFloat())
                    else -> Ui.ripple(Ui.alpha(pal.text, 40),
                        Ui.rect(Ui.alpha(pal.text, 12), dp(12).toFloat(), Ui.alpha(pal.text, 25), dp(1)),
                        dp(12).toFloat())
                }
                isClickable = true; isFocusable = true; pressable(0.95f)
            }

        // ── Toggle fitur ──────────────────────────────────────────────
        body.addView(settingLabel("FITUR SUARA & HAPTIC", accent, pal))

        fun toggleRow(label: String, desc: String, checked: Boolean, onChange: (Boolean) -> Unit): LinearLayout {
            var state = checked
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(6), 0, dp(6))
                layoutParams = LinearLayout.LayoutParams(-1, -2)
            }
            val textCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            }
            textCol.addView(TextView(this).apply {
                text = label; textSize = 13f
                setTextColor(pal.text)
                typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
            })
            textCol.addView(TextView(this).apply {
                text = desc; textSize = 10f
                setTextColor(android.graphics.Color.argb(140, android.graphics.Color.red(pal.text), android.graphics.Color.green(pal.text), android.graphics.Color.blue(pal.text)))
            })
            row.addView(textCol)
            val toggle = TextView(this).apply {
                text = if (state) "ON" else "OFF"
                textSize = 11f
                setPadding(dp(12), dp(6), dp(12), dp(6))
                setTextColor(if (state) pal.onAccent else pal.text)
                background = Ui.ripple(Ui.alpha(accent, 60),
                    Ui.rect(if (state) accent else Ui.alpha(pal.text, 30), dp(20).toFloat()),
                    dp(20).toFloat())
                typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
                setOnClickListener { v ->
                    v.haptic()
                    state = !state
                    text = if (state) "ON" else "OFF"
                    setTextColor(if (state) pal.onAccent else pal.text)
                    background = Ui.ripple(Ui.alpha(accent, 60),
                        Ui.rect(if (state) accent else Ui.alpha(pal.text, 30), dp(20).toFloat()),
                        dp(20).toFloat())
                    onChange(state)
                }
            }
            row.addView(toggle)
            return row
        }

        var newSoundEnabled = soundEnabled
        var newHapticEnabled = hapticEnabled
        var newVoiceEnabled = voiceEnabled
        var newScreenReaderEnabled = screenReaderEnabled

        body.addView(toggleRow("SUARA NOTIF", "Beep tiap scan berhasil/gagal", soundEnabled) { newSoundEnabled = it })
        body.addView(toggleRow("HAPTIC PATTERN", "Getar beda tiap aksi", hapticEnabled) { newHapticEnabled = it })
        body.addView(toggleRow("VOICE COMMAND", "Ucap mulai/berhenti/reset", voiceEnabled) { newVoiceEnabled = it })
        body.addView(toggleRow("SCREEN READER", "Baca hasil scan dengan suara", screenReaderEnabled) { newScreenReaderEnabled = it })

        body.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(-1, dp(1)).also { it.topMargin = dp(8); it.bottomMargin = dp(8) }
            background = Ui.rect(Ui.alpha(pal.text, 15), 0f)
        })

        val btnReset  = actionBtn("RESET", danger = true)
        val btnBatal  = actionBtn("BATAL")
        val btnSimpan = actionBtn("SIMPAN", filled = true)

        btnRow.addView(btnReset)
        btnRow.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) })
        btnRow.addView(btnBatal)
        btnRow.addView(btnSimpan, LinearLayout.LayoutParams(-2, -2).also { it.marginStart = dp(8) })
        card.addView(btnRow)

        // ── Wire up buttons ───────────────────────────────────────────
        btnReset.setOnClickListener {
            it.haptic()
            menuScale = 1f; menuX = -1; menuY = -1
            prefs.edit().remove("menu_x").remove("menu_y").remove("menu_scale").apply()
            dismiss(); rebuildMenu()
        }
        btnBatal.setOnClickListener { it.haptic(); dismiss() }
        btnSimpan.setOnClickListener {
            it.haptic()
            menuStyle = selectedTheme
            val newApiKey = apiKeyInput.text.toString().trim()
            val selProv = providers[selectedProvider]
            SecureStore.put(prefs, "groq_api_key", newApiKey)
            prefs.edit().putString("menu_title", menuTitle)
                .putInt("bubble_opacity", bubbleOpacity)
                .putInt("menu_style", menuStyle)
                .putBoolean("sound_enabled", newSoundEnabled)
                .putBoolean("haptic_enabled", newHapticEnabled)
                .putBoolean("voice_enabled", newVoiceEnabled)
                .putBoolean("screen_reader_enabled", newScreenReaderEnabled)
                .putString("api_url", apiUrlInput.text.toString().trim().ifBlank { selProv.url })
                .putString("api_model", apiModelInput.text.toString().trim().ifBlank { selProv.model })
                .putString("ai_provider", selProv.name)
                .putString("ai_auth_type", selProv.authType)
                .apply()
            soundEnabled = newSoundEnabled
            hapticEnabled = newHapticEnabled
            HapticGate.enabled = hapticEnabled
            voiceEnabled = newVoiceEnabled
            screenReaderEnabled = newScreenReaderEnabled
            if (voiceEnabled) handler.postDelayed({ startVoiceCommand() }, 500)
            else stopVoiceCommand()
            bubble?.alpha = bubbleOpacity / 100f
            dismiss(); rebuildMenu()
        }
        dim.setOnClickListener { dismiss() }

        // ── Show with animation ───────────────────────────────────────
        // Bungkus dengan FloatingPanel: seret pojok kanan-bawah / cubit untuk resize, seret header untuk geser.
        val root = wrapScalablePanel(card, cardW, accent, pal.accent2, "scale_settings", settingsBg,
            cardParams, dp(26).toFloat(), dp(32).toFloat())
        root.maxScale = minOf(FloatingPanel.MAX_SCALE, (dm.widthPixels - dp(8)).toFloat() / cardW).coerceAtLeast(1f)
        root.setPanelScale(root.panelScale)
        rootRef = root

        var dxS = 0f; var dyS = 0f; var sxS = 0; var syS = 0
        header.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { dxS = e.rawX; dyS = e.rawY; sxS = cardParams.x; syS = cardParams.y }
                MotionEvent.ACTION_MOVE -> {
                    cardParams.x = sxS + (e.rawX - dxS).toInt()
                    cardParams.y = syS + (e.rawY - dyS).toInt()
                    try { wm.updateViewLayout(root, cardParams) } catch (_: Exception) {}
                }
            }
            true   // tombol X di header tetap bisa diklik: child yang clickable menerima sentuhannya lebih dulu
        }

        try {
            wm.addView(dim, dimParams)
            wm.addView(root, cardParams)
        } catch (_: Exception) { return }

        dim.alpha = 0f
        dim.animate().alpha(1f).setDuration(220).start()
        root.alpha = 0f; root.translationY = dp(32).toFloat(); root.scaleX = 0.92f; root.scaleY = 0.92f
        root.animate().alpha(1f).translationY(0f).scaleX(1f).scaleY(1f)
            .setDuration(320).setInterpolator(android.view.animation.OvershootInterpolator(1.4f)).start()
    }

    private fun settingLabel(text: String, accent: Int, pal: Ui.Palette): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, -2).also { it.bottomMargin = dp(2) }
        }
        row.addView(View(this).apply {
            background = Ui.grad(intArrayOf(accent, pal.accent2),
                GradientDrawable.Orientation.TOP_BOTTOM, dp(2).toFloat())
            layoutParams = LinearLayout.LayoutParams(dp(3), dp(12)).also { it.marginEnd = dp(10) }
        })
        row.addView(TextView(this).apply {
            this.text = text; textSize = 10f
            setTextColor(Ui.alpha(pal.text, 145))
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
            letterSpacing = .20f
        })
        return row
    }

    private fun sectionLabel(text: String, accent: Int) = TextView(this).apply {
        this.text = text; textSize = 10f
        setTextColor(Color.argb(160, Color.red(accent), Color.green(accent), Color.blue(accent)))
        typeface = android.graphics.Typeface.DEFAULT_BOLD; letterSpacing = .16f
        setPadding(0, 0, 0, dp(2))
    }

    private fun rebuildMenu() {
        val old = panel
        try { old?.let { wm.removeView(it) } } catch (_: Exception) {}
        val type = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else WindowManager.LayoutParams.TYPE_PHONE
        buildMenu(type)
        bubble?.applyPalette(currentPal())
    }

    private fun menuBackground(): Int = currentPal().bg
    private fun menuButtonBackground(): Int = currentPal().surface
    private fun currentAccent(): Int = currentPal().accent

    private var scanningOverlay: android.view.View? = null

    // ── Quiz Solver state ─────────────────────────────────────────────
    data class QuizEntry(val question: String, val answer: String, val timestamp: Long = System.currentTimeMillis())
    private val quizHistory = mutableListOf<QuizEntry>()

    // ── Auto Scan History ────────────────────────────────────────────
    data class ScanHistoryEntry(
        val timestamp: Long = System.currentTimeMillis(),
        val pages: Int,
        val recordCount: Int,
        val total: String,
        val summary: String   // resultSummary() snapshot
    )
    private val scanHistory = mutableListOf<ScanHistoryEntry>()

    private fun showScanningOverlay() {
        val pal = currentPal()
        val accent = currentAccent()
        val type = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                   else WindowManager.LayoutParams.TYPE_PHONE
        val bold = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(20), dp(20), dp(20), dp(18))
            background = Ui.rect(menuBackground(), dp(18).toFloat(), Ui.alpha(accent, 110), dp(1))
        }
        root.addView(PageScanView(this, accent), LinearLayout.LayoutParams(dp(72), dp(70)))
        root.addView(TextView(this).apply {
            text = "Memindai Halaman"; textSize = 15f; gravity = Gravity.CENTER
            setTextColor(pal.text); typeface = bold
        }, LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(14) })
        root.addView(TextView(this).apply {
            text = "Jangan geser layar dulu"; textSize = 11f; gravity = Gravity.CENTER
            setTextColor(Ui.alpha(pal.text, 140))
        }, LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(4) })

        val params = WindowManager.LayoutParams(
            dp(220), WindowManager.LayoutParams.WRAP_CONTENT, type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.CENTER }

        try { wm.addView(root, params) } catch (_: Exception) { return }
        scanningOverlay = root
        root.alpha = 0f
        root.scaleX = 0.92f
        root.scaleY = 0.92f
        root.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(180).start()
    }

    private fun hideScanningOverlay() {
        val root = scanningOverlay ?: return
        scanningOverlay = null
        // Hentikan semua animator
        (root.tag as? Array<*>)?.forEach { (it as? ValueAnimator)?.cancel() }
        handler.post {
            root.animate()
                .alpha(0f).scaleX(0.78f).scaleY(0.78f)
                .setDuration(160)
                .setInterpolator(android.view.animation.AccelerateInterpolator(1.4f))
                .withEndAction { root.visibility = View.GONE; try { wm.removeView(root) } catch (_: Exception) {} }
                .start()
        }
    }

    private var notDetectedOverlay: View? = null

    /** Pop-up saat OHQty tidak terbaca: jelas, bisa ditutup, dan hilang sendiri. */
    private fun showNotDetectedPopup(reason: String) {
        handler.post {
            try { notDetectedOverlay?.let { wm.removeView(it) } } catch (_: Exception) {}
            notDetectedOverlay = null

            val pal = currentPal()
            val warn = Color.rgb(255, 110, 110)
            val bold = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
            val type = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                       else WindowManager.LayoutParams.TYPE_PHONE

            val root = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(20), dp(20), dp(20), dp(18))
                background = Ui.rect(menuBackground(), dp(20).toFloat(), Ui.alpha(warn, 110), dp(1))
                isClickable = true
            }
            fun label(value: String, size: Float, color: Int, strong: Boolean = false) = TextView(this).apply {
                text = value; textSize = size
                setTextColor(color)
                if (strong) typeface = bold
            }

            val head = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
            head.addView(label("!", 20f, warn, true).apply {
                gravity = Gravity.CENTER
                background = Ui.rect(Ui.alpha(warn, 30), dp(21).toFloat(), Ui.alpha(warn, 130), dp(1))
            }, LinearLayout.LayoutParams(dp(42), dp(42)))
            val titles = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            titles.addView(label("Data Tidak Terbaca", 15.5f, pal.text, true))
            titles.addView(label("OHQty belum terdeteksi", 11f, Ui.alpha(pal.text, 140)))
            head.addView(titles, LinearLayout.LayoutParams(0, -2, 1f).also { it.marginStart = dp(12) })
            root.addView(head)

            // Baris berawalan "•" jadi daftar periksa; "Pastikan:" jadi judulnya.
            val lines = reason.lines().map { it.trim() }.filter { it.isNotEmpty() }
            val checks = lines.filter { it.startsWith("•") }.map { it.removePrefix("•").trim() }
            val intro = lines.filter { !it.startsWith("•") && it != "Pastikan:" }.joinToString("\n")
            if (intro.isNotEmpty()) {
                root.addView(label(intro, 12f, Ui.alpha(pal.text, 200)),
                    LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(14) })
            }
            if (checks.isNotEmpty()) {
                val box = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(12), dp(6), dp(12), dp(6))
                    background = Ui.rect(Ui.alpha(pal.text, 10), dp(12).toFloat())
                }
                checks.forEachIndexed { i, value ->
                    val row = LinearLayout(this).apply { setPadding(0, dp(6), 0, dp(6)) }
                    row.addView(label("${i + 1}", 11.5f, pal.accent, true),
                        LinearLayout.LayoutParams(dp(18), -2))
                    row.addView(label(value, 11.5f, Ui.alpha(pal.text, 210)),
                        LinearLayout.LayoutParams(0, -2, 1f))
                    box.addView(row)
                }
                root.addView(box, LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(12) })
            }

            val okBtn = label("Mengerti", 13f, pal.onAccent, true).apply {
                gravity = Gravity.CENTER
                setPadding(0, dp(12), 0, dp(12))
                background = Ui.rect(pal.accent, dp(12).toFloat())
                pressable(0.95f)
            }
            root.addView(okBtn, LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(14) })

            val params = WindowManager.LayoutParams(
                minOf(dp(290), (resources.displayMetrics.widthPixels * 0.9).toInt()),
                WindowManager.LayoutParams.WRAP_CONTENT, type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply { gravity = Gravity.CENTER }

            fun dismiss() {
                if (notDetectedOverlay !== root) return
                notDetectedOverlay = null
                root.animate().alpha(0f).setDuration(160)
                    .withEndAction { root.visibility = View.GONE; try { wm.removeView(root) } catch (_: Exception) {} }.start()
            }
            okBtn.setOnClickListener { it.haptic(); dismiss() }

            try { wm.addView(root, params) } catch (_: Exception) { return@post }
            notDetectedOverlay = root
            hapticFail()

            root.alpha = 0f; root.scaleX = 0.92f; root.scaleY = 0.92f
            root.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(200).start()
            handler.postDelayed({ dismiss() }, 8000)
        }
    }

    private fun autoScan() {
        if (!captureActive && ScrollAccessibilityService.current == null) {
            update("SCREEN CAPTURE BERHENTI • beri izin lalu tekan OTOMATIS lagi")
            requestCaptureAgain()
            return
        }
        if (!busy.compareAndSet(false, true)) {
            update("SCAN SEDANG BERJALAN • tunggu sampai selesai")
            return
        }
        stopScanRequested = false
        // Panel hasil scan sebelumnya menutupi halaman; kalau dibiarkan, OCR ikut membaca panel itu.
        dismissResultOverlay()
        records.clear()
        recordCounter = 0
        pageFingerprints.clear()
        pages = 0
        lastPage = ""
        handler.post { showScanningOverlay() }
        scope.launch {
            var unchangedCount = 0
            var stoppedReason = "Batas pengaman 120 langkah tercapai"
            var reachedEnd = false
            try {
                // Flush semua frame lama dari buffer ImageReader agar scan pertama
                // tidak membaca layar sebelumnya (penyebab hasil scan pertama tidak akurat).
                withContext(Dispatchers.IO) { flushStaleFrames() }
                // Tunggu lebih lama untuk frame pertama agar layar benar-benar stabil.
                delay(800)
                withContext(Dispatchers.IO) { flushStaleFrames() }

                while (pages < maxPages && !stopScanRequested) {
                    // Tunggu frame setelah perpindahan layar agar tidak membaca frame lama.
                    delay(400)
                    var text = captureAndRead()
                    // Pada halaman pertama, lakukan verifikasi ganda untuk memastikan
                    // OCR membaca layar yang benar (bukan frame sisa dari layar sebelumnya).
                    if (pages == 0 && (!text.isBlank() && containsQtyLabel(text))) {
                        delay(500)
                        val text2 = captureAndRead()
                        // Pilih teks yang lebih panjang/lebih banyak data sebagai hasil terpercaya.
                        if (text2.length > text.length && containsQtyLabel(text2)) text = text2
                    }
                    if (text.isBlank() || !containsQtyLabel(text)) {
                        stoppedReason = "OHQty tidak terbaca pada tampilan ${pages + 1}"
                        break
                    }

                    val fingerprint = normalize(text)
                        .replace(Regex("(?i)record\\s+\\d+\\s+of\\s+\\d+"), "record")
                    val added = parseQty(text)
                    pages++
                    update("AUTO SCAN • langkah $pages • ${records.size} record unik • +$added baru")

                    if (fingerprint == lastPage) unchangedCount++ else unchangedCount = 0
                    lastPage = fingerprint

                    // Dua pembacaan berturut-turut yang identik menandakan scroll tidak
                    // mengubah konten atau sudah mencapai bagian paling bawah.
                    if (unchangedCount >= 2) {
                        reachedEnd = true
                        stoppedReason = "Akhir daftar terdeteksi (konten tidak berubah)"
                        hapticSuccess()
                        break
                    }

                    val service = ScrollAccessibilityService.current
                    if (service == null) {
                        stoppedReason = "Accessibility mati. Pengaturan > Aksesibilitas > Decodex: matikan lalu nyalakan lagi"
                        handler.post {
                            android.widget.Toast.makeText(this@ScannerService, "Accessibility Decodex mati. Nyalakan lagi lalu scan ulang.", android.widget.Toast.LENGTH_LONG).show()
                            try {
                                startActivity(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            } catch (_: Exception) {}
                        }
                        break
                    }
                    val requested = service.scrollForward()
                    if (!requested) {
                        reachedEnd = true
                        stoppedReason = "Tidak ada area yang bisa di-scroll lagi"
                        break
                    }
                    // Beri waktu pada browser/aplikasi untuk merender record berikutnya.
                    delay(1600)
                }

                if (stopScanRequested) stoppedReason = "Dihentikan lewat perintah suara"
                else if (pages >= maxPages) stoppedReason = "Batas pengaman $maxPages langkah tercapai"
                if (records.isEmpty()) {
                    update("AUTO GAGAL • 0 record terbaca. Pastikan halaman berisi OHQty dan izin aktif.")
                    showNotDetectedPopup(
                        "OHQty tidak kebaca di halaman ini.\n" +
                        "Pastikan:\n" +
                        "• Izin Accessibility & Screen Capture aktif\n" +
                        "• Layar menampilkan daftar OHQty\n" +
                        "• Arahkan ke halaman yang benar, lalu coba OTOMATIS lagi"
                    )
                } else {
                    val state = if (reachedEnd || pages >= maxPages) "AUTO SELESAI" else "AUTO BERHENTI"
                    update("$state • $pages langkah • ${records.size} record • TOTAL ${total()} • $stoppedReason")
                    speakResult("Scan selesai. Total ${records.size} record. Jumlah ${total()}")
                    // Simpan ke riwayat scan
                    scanHistory.add(0, ScanHistoryEntry(
                        pages = pages,
                        recordCount = records.size,
                        total = total(),
                        summary = resultSummary()
                    ))
                    if (scanHistory.size > 30) scanHistory.removeAt(scanHistory.size - 1)
                    showResults()
                }
            } catch (e: Exception) {
                update("AUTO GAGAL • ${e.message ?: "terjadi kesalahan"}")
            } finally {
                hideScanningOverlay()
                busy.set(false)
            }
        }
    }

    private suspend fun captureAndRead(): String {
        // Dahulukan teks Accessibility: lebih akurat untuk tabel/list HTML di Chrome/WebView.
        val accessible = ScrollAccessibilityService.current?.readActiveWindowText().orEmpty()
        if (accessible.isNotBlank() && containsQtyLabel(accessible)) return accessible

        // Fallback OCR. Flush frame lama dulu, lalu tunggu frame baru yang segar.
        val bitmap: Bitmap = a11yScreenshot() ?: run {
            val image = withContext(Dispatchers.IO) {
                // Buang semua frame yang sudah ada di buffer (mungkin frame layar lama).
                try {
                    var stale = reader?.acquireLatestImage()
                    while (stale != null) { stale.close(); stale = try { reader?.acquireLatestImage() } catch (_: Exception) { null } }
                } catch (_: Exception) {}
                // Tunggu frame baru dari layar saat ini.
                var frame: android.media.Image? = null
                repeat(12) {
                    if (frame == null) {
                        frame = try { reader?.acquireLatestImage() } catch (_: Exception) { null }
                        if (frame == null) delay(200)
                    }
                }
                frame
            } ?: return accessible

            try {
                val plane = image.planes[0]
                val buffer = plane.buffer
                val pixelStride = plane.pixelStride
                val rowPadding = plane.rowStride - pixelStride * image.width
                val padded = Bitmap.createBitmap(
                    image.width + rowPadding / pixelStride,
                    image.height,
                    Bitmap.Config.ARGB_8888
                )
                buffer.rewind()
                padded.copyPixelsFromBuffer(buffer)
                Bitmap.createBitmap(padded, 0, 0, image.width, image.height).also { padded.recycle() }
            } finally {
                image.close()
            }
        }
        // Simpan screenshot terakhir untuk fitur chat foto
        lastScreenshot = bitmap.copy(Bitmap.Config.ARGB_8888, false)

        val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        return try {
            val ocr = autoCorrectOcr(recognizer.process(InputImage.fromBitmap(bitmap, 0)).await().text)
            if (containsQtyLabel(ocr)) ocr else accessible.ifBlank { ocr }
        } finally {
            bitmap.recycle()
            recognizer.close()
        }
    }

    private fun autoCorrectOcr(text: String): String {
        return text
            .replace(Regex("(?i)OH\\s*Q[tv][yv]"), "OHQty")
            .replace(Regex("(?i)\\b0wn[rn]\\b"), "Ownr")
            .replace(Regex("(?i)\\bl[t1]em\\b"), "Item")
            .replace(Regex("(?i)\\bl[o0]c\\b"), "Loc")
            .replace(Regex("\\b[Ss]([0-9])\\b"), "5$1")
            .replace(Regex("\\b[lI]([0-9])\\b"), "1$1")
    }

    private fun playBeep(success: Boolean) {
        if (!soundEnabled) return
        try {
            val toneGen = android.media.ToneGenerator(
                android.media.AudioManager.STREAM_NOTIFICATION, 80)
            if (success) {
                toneGen.startTone(android.media.ToneGenerator.TONE_PROP_BEEP, 150)
            } else {
                toneGen.startTone(android.media.ToneGenerator.TONE_PROP_NACK, 300)
            }
            handler.postDelayed({ toneGen.release() }, 500)
        } catch (_: Exception) {}
    }

    private fun containsQtyLabel(text: String) =
        Regex("(?i)OH\\s*Q(?:ty|t[yv])").containsMatchIn(text)

    /** Buang pemisah ribuan: 1,234.5 -> 1234.5 dan 1.234,5 -> 1234.5 */
    private fun plainNumbers(text: String): String = text
        .replace(Regex("\\b\\d{1,3}(,\\d{3})+\\.\\d+")) { it.value.replace(",", "") }
        .replace(Regex("\\b\\d{1,3}(\\.\\d{3})+,\\d+")) { it.value.replace(".", "").replace(',', '.') }

    private fun parseQty(text: String): Int {
        val normalized = plainNumbers(text).replace('\r', '\n')
            .replace(Regex("[\\t ]+"), " ")
            .replace(Regex("\\n{2,}"), "\n")
            .trim()
        if (normalized.isBlank()) return 0

        // ── DEDUP LEVEL HALAMAN ──────────────────────────────────────────────────
        // Fingerprint = hash dari seluruh teks halaman ini (strip angka "Record X of Y"
        // agar nomor record tidak mempengaruhi fingerprint saat konten sama).
        val pageText = normalized.replace(Regex("(?i)record\\s+\\d+\\s+of\\s+\\d+"), "record")
        val fingerprint = pageText.hashCode().toString()
        if (!pageFingerprints.add(fingerprint)) return 0  // halaman ini sudah pernah diproses

        // ── PARSE BARIS ──────────────────────────────────────────────────────────
        // Setiap blok Ownr = 1 baris nyata. Tidak ada dedup antar-baris dalam halaman.
        // CloudSuite bisa punya baris identik (Avail+OHQty sama) = memang data berbeda.
        val ownerRegex = Regex("(?i)\\bownr\\s*[:=]?\\s*([a-z0-9._-]+)")
        val itemRegex  = Regex("(?i)\\bitem\\s*[:=]?\\s*([a-z0-9][a-z0-9._/:-]*)")
        val locRegex   = Regex("(?i)\\bloc\\s*[:=]?\\s*([a-z0-9._-]+)")
        val ohqtyRegex = Regex("(?i)OH\\s*Q(?:ty|t[yv])\\s*[:=]?\\s*([0-9]+(?:[.,][0-9]+)?)")

        val blocks = normalized.split(Regex("(?i)(?=\\bownr\\b)")).filter { it.isNotBlank() }

        var added = 0
        for (block in blocks) {
            val owner = ownerRegex.find(block)?.groupValues?.get(1)?.uppercase(Locale.US) ?: continue
            val item  = itemRegex.find(block)?.groupValues?.get(1)?.trim()?.uppercase(Locale.US) ?: continue
            val locs = locRegex.findAll(block).map { it.range.first to it.groupValues[1].uppercase(Locale.US) }.toList()
            fun locFor(pos: Int): String =
                (locs.lastOrNull { it.first <= pos } ?: locs.firstOrNull())?.second.orEmpty()

            // Satu blok bisa memuat beberapa pasang Avail/OHQty (beberapa lot) → ambil SEMUA.
            val matches = ohqtyRegex.findAll(block).toList()
            if (matches.isNotEmpty()) {
                for (m in matches) {
                    val qty = m.groupValues[1].replace(',', '.').toDoubleOrNull() ?: continue
                    records["${recordCounter++}"] = ScannedRecord(item, qty, locFor(m.range.first))
                    added++
                }
                continue
            }
            // Fallback: OHQty ada di 4 baris sebelum blok
            val blockStart = normalized.indexOf(block)
            if (blockStart <= 0) continue
            val recentLines = normalized.substring(0, blockStart).lines().takeLast(4).joinToString("\n")
            val qty = ohqtyRegex.find(recentLines)?.groupValues?.get(1)
                ?.replace(',', '.')?.toDoubleOrNull() ?: continue
            records["${recordCounter++}"] = ScannedRecord(item, qty, locs.firstOrNull()?.second.orEmpty())
            added++
        }
        return added
    }
    private fun normalize(text: String) = text.lowercase(Locale.US).replace(Regex("\\s+"), " ").trim()

    private fun sha256(input: String): String {
        return try {
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            val hash = digest.digest(input.toByteArray(Charsets.UTF_8))
            hash.joinToString("") { b -> "%02x".format(b) }
        } catch (_: Exception) {
            "${input.hashCode()}_${input.length}"
        }
    }

    private fun flushStaleFrames() {
        try {
            var img = reader?.acquireLatestImage()
            while (img != null) { img.close(); img = reader?.acquireLatestImage() }
        } catch (_: Exception) {}
    }
    private fun total() = String.format(Locale.US, "%.1f", records.values.sumOf { it.qty })
    private fun itemTotals(): Map<String, Double> = records.values
        .groupBy { it.item }
        .mapValues { (_, rows) -> rows.sumOf { it.qty } }
    private fun resultSummary(): String {
        // Per item + lokasi: "ITEM @ LOC = qty" (tanpa lokasi → "ITEM = qty")
        val lines = records.values
            .groupBy { it.item to it.loc }
            .toSortedMap(compareBy({ it.first }, { it.second }))
            .map { (key, rows) ->
                val name = if (key.second.isBlank()) key.first else "${key.first} @ ${key.second}"
                "$name = ${String.format(Locale.US, "%.1f", rows.sumOf { it.qty })}"
            }
        return (lines + "TOTAL KESELURUHAN = ${total()}").joinToString("\n")
    }
    private fun showResults() {
        val summary = resultSummary()
        handler.post {
            showResultOverlay(summary)
        }
    }

    private var resultOverlay: View? = null

    private fun dismissResultOverlay() {
        val v = resultOverlay ?: return
        resultOverlay = null
        try { wm.removeView(v) } catch (_: Exception) {}
    }

    private fun showResultOverlay(summary: String) {
        dismissResultOverlay()
        val type = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                   else WindowManager.LayoutParams.TYPE_PHONE

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
            background = rounded(menuBackground(), currentAccent(), 2)
        }

        // Header: logo DECODEX di kiri atas, judul di kanannya.
        val pal = currentPal()
        val accent = currentAccent()
        container.background = Ui.grad(
            intArrayOf(Ui.mix(pal.bg, pal.surfaceHi, 0.55f), pal.bgDeep),
            GradientDrawable.Orientation.TOP_BOTTOM, dp(20).toFloat(), Ui.alpha(accent, 130), dp(1)
        )
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), 0, 0, dp(12))
        }
        headerRow.addView(android.widget.ImageView(this).apply {
            setImageBitmap(Logo.themed(resources, accent))
            scaleType = android.widget.ImageView.ScaleType.FIT_START
            adjustViewBounds = true
        }, LinearLayout.LayoutParams(dp(108), -2))
        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.END
        }
        textCol.addView(TextView(this).apply {
            text = "Hasil Scan"; textSize = 15f
            setTextColor(pal.text)
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
        })
        textCol.addView(TextView(this).apply {
            text = "Per item  ·  IQ02 Inquiry"; textSize = 10f
            setTextColor(Ui.alpha(accent, 210))
            setPadding(0, dp(2), 0, 0)
        })
        headerRow.addView(textCol, LinearLayout.LayoutParams(0, -2, 1f).also { it.marginStart = dp(10) })
        container.addView(headerRow)
        container.addView(android.view.View(this).apply { setBackgroundColor(Ui.alpha(accent, 70)) },
            LinearLayout.LayoutParams(-1, dp(1)).also { it.bottomMargin = dp(12) })

        // ── Parse summary jadi baris item + total ───────────────────
        val lines = summary.trim().split("\n")
        val itemLines = lines.filter { !it.contains("TOTAL KESELURUHAN", ignoreCase = true) }
        val totalLine = lines.firstOrNull { it.contains("TOTAL KESELURUHAN", ignoreCase = true) }

        // Label section
        val sectionLabel = TextView(this).apply {
            text = "RINCIAN  ·  ${itemLines.count { it.isNotBlank() }} ITEM"
            textSize = 9f
            setTextColor(Color.argb(140, Color.red(accent), Color.green(accent), Color.blue(accent)))
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
            letterSpacing = .18f
            layoutParams = LinearLayout.LayoutParams(-1, -2).also { it.bottomMargin = dp(6) }
        }

        // Item list di dalam ScrollView
        val itemListLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        for (line in itemLines) {
            if (line.isBlank()) continue
            val parts = line.trim().split("=")
            val itemName = parts.getOrNull(0)?.trim() ?: continue
            val itemQty = parts.getOrNull(1)?.trim() ?: ""

            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(11), dp(12), dp(11))
                background = GradientDrawable().apply {
                    setColor(pal.surface)
                    cornerRadius = dp(12).toFloat()
                    setStroke(dp(1), Ui.alpha(pal.text, 24))
                }
                layoutParams = LinearLayout.LayoutParams(-1, -2).also { it.bottomMargin = dp(5) }
            }
            // Dot indikator
            row.addView(android.view.View(this).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(accent)
                }
                layoutParams = LinearLayout.LayoutParams(dp(6), dp(6)).also {
                    it.marginEnd = dp(10)
                    it.gravity = Gravity.CENTER_VERTICAL
                }
            })
            // Nama item
            row.addView(TextView(this).apply {
                text = itemName
                textSize = 12f
                setTextColor(Ui.alpha(currentPal().text, 210))
                typeface = android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.NORMAL)
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            })
            // Tanda =
            row.addView(TextView(this).apply {
                text = "="
                textSize = 11f
                setTextColor(Color.argb(80, Color.red(accent), Color.green(accent), Color.blue(accent)))
                setPadding(dp(6), 0, dp(6), 0)
            })
            // Qty
            row.addView(TextView(this).apply {
                text = itemQty
                textSize = 13f
                setTextColor(accent)
                typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
                gravity = Gravity.END
            })
            itemListLayout.addView(row)
        }

        val scroll = android.widget.ScrollView(this).apply {
            addView(itemListLayout)
        }

        container.addView(sectionLabel)
        container.addView(scroll, LinearLayout.LayoutParams(-1, dp(220)))

        // ── Total box ────────────────────────────────────────────────
        if (totalLine != null) {
            val totalQty = totalLine.split("=").getOrNull(1)?.trim() ?: ""
            container.addView(android.view.View(this).apply {
                background = GradientDrawable(
                    GradientDrawable.Orientation.LEFT_RIGHT,
                    intArrayOf(Color.TRANSPARENT,
                        Color.argb(60, Color.red(accent), Color.green(accent), Color.blue(accent)),
                        Color.TRANSPARENT)
                )
                layoutParams = LinearLayout.LayoutParams(-1, dp(1)).also {
                    it.topMargin = dp(8); it.bottomMargin = dp(8)
                }
            })
            val totalBox = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(12), dp(14), dp(12))
                background = GradientDrawable().apply {
                    setColor(Color.argb(50, Color.red(accent), Color.green(accent), Color.blue(accent)))
                    cornerRadius = dp(10).toFloat()
                    setStroke(dp(1), Color.argb(100, Color.red(accent), Color.green(accent), Color.blue(accent)))
                }
                layoutParams = LinearLayout.LayoutParams(-1, -2).also { it.bottomMargin = dp(10) }
            }
            totalBox.addView(LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                addView(TextView(this@ScannerService).apply {
                    text = "TOTAL KESELURUHAN"
                    textSize = 9f
                    setTextColor(Color.argb(160, Color.red(accent), Color.green(accent), Color.blue(accent)))
                    typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
                    letterSpacing = .12f
                })
                addView(TextView(this@ScannerService).apply {
                    text = totalQty
                    textSize = 24f
                    setTextColor(accent)
                    typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
                })
            })
            container.addView(totalBox)
        }

        // ── Tombol TUTUP ──────────────────────────────────────────────
        val resultParams = WindowManager.LayoutParams(
            dp(310), WindowManager.LayoutParams.WRAP_CONTENT, type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.CENTER }

        try { wm.addView(container, resultParams); resultOverlay = container } catch (_: Exception) { return }

        container.addView(menuButton("✕", "TUTUP HASIL", "", currentAccent()) {
            container.animate().alpha(0f).scaleX(0.88f).scaleY(0.88f).setDuration(160)
                .setInterpolator(android.view.animation.AccelerateInterpolator(1.4f))
                .withEndAction {
                    container.visibility = View.GONE; try { wm.removeView(container) } catch (_: Exception) {}
                    if (resultOverlay === container) resultOverlay = null
                }.start()
        })

        // Drag header
        var dxR = 0f; var dyR = 0f; var sxR = 0; var syR = 0
        headerRow.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { dxR = e.rawX; dyR = e.rawY; sxR = resultParams.x; syR = resultParams.y }
                MotionEvent.ACTION_MOVE -> {
                    resultParams.x = sxR + (e.rawX - dxR).toInt()
                    resultParams.y = syR + (e.rawY - dyR).toInt()
                    try { wm.updateViewLayout(container, resultParams) } catch (_: Exception) {}
                }
            }
            true
        }

        // Pop-in animation
        container.alpha = 0f; container.scaleX = 0.84f; container.scaleY = 0.84f
        container.animate().alpha(1f).scaleX(1f).scaleY(1f)
            .setDuration(260).setInterpolator(android.view.animation.OvershootInterpolator(1.4f)).start()
    }
    // ══════════════════════════════════════════════════════════════════
    //  CHAT AI — floating window chat dengan AI (multi-provider)
    // ══════════════════════════════════════════════════════════════════
    // ══════════════════════════════════════════════════════════════════
    //  SCAN MOTIF — database motif OFFLINE (tanpa AI/internet sama sekali).
    //  Tiap motif = nama/kode + foto referensi. Scan baru dicocokkan ke
    //  database ini lewat perceptual hash (MotifStore), bukan dikirim ke AI.
    // ══════════════════════════════════════════════════════════════════

    // ── Dialog bertema (menggantikan AlertDialog sistem polos) ──────────
    //  Kartu kaca gelap + aksen warna tema aktif, selaras dengan panel
    //  Scan Motif / Chat AI / menu utama — bukan dialog abu-abu bawaan OS.

    private data class DialogAction(
        val label: String,
        val style: Int = 0,          // 0 = ghost, 1 = filled (accent), 2 = danger
        val action: () -> Unit = {}
    )

    /** Primitif dasar: kartu overlay terpusat dengan judul+ikon, pesan opsional, body opsional, tombol di bawah. */
    private fun themedDialogWindow(
        title: String,
        icon: IconView.Icon = IconView.Icon.SPARKLE,
        message: String? = null,
        widthDp: Int = 300,
        focusable: Boolean = false,
        actions: List<DialogAction> = emptyList(),
        body: ((dismiss: (( () -> Unit)?) -> Unit) -> View)? = null
    ) {
        val pal = currentPal()
        val accent = pal.accent
        val type = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                   else WindowManager.LayoutParams.TYPE_PHONE

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(14))
            background = Ui.grad(
                intArrayOf(Ui.mix(pal.bg, pal.surfaceHi, 0.65f), pal.bgDeep),
                GradientDrawable.Orientation.TOP_BOTTOM, dp(20).toFloat(),
                Ui.alpha(accent, 140), dp(1)
            )
        }

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        val iconBox = FrameLayout(this).apply {
            background = Ui.grad(intArrayOf(accent, pal.accent2), GradientDrawable.Orientation.TL_BR, dp(28).toFloat())
        }
        iconBox.addView(IconView(this, icon, pal.onAccent, 2.6f), FrameLayout.LayoutParams(dp(if (widthDp < 280) 20 else 26), dp(if (widthDp < 280) 20 else 26), Gravity.CENTER))
        val iconSize = if (widthDp < 280) 42 else 56
        headerRow.addView(iconBox, LinearLayout.LayoutParams(dp(iconSize), dp(iconSize)))
        headerRow.addView(TextView(this).apply {
            text = title; textSize = 14.5f
            setTextColor(pal.text)
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
            setLineSpacing(0f, 1.15f)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(12) }
        })
        if (title.isNotEmpty()) card.addView(headerRow)

        if (message != null) {
            card.addView(TextView(this).apply {
                text = message; textSize = 12.5f
                setTextColor(Ui.alpha(pal.text, 195))
                setLineSpacing(dp(2).toFloat(), 1f)
                gravity = Gravity.CENTER
                setPadding(0, dp(10), 0, 0)
            })
        }

        val params = WindowManager.LayoutParams(
            dp(widthDp), WindowManager.LayoutParams.WRAP_CONTENT, type,
            (if (focusable) 0 else WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.CENTER }

        val dismiss: (( () -> Unit)?) -> Unit = { then ->
            card.animate().alpha(0f).scaleX(0.9f).scaleY(0.9f).setDuration(150)
                .setInterpolator(android.view.animation.AccelerateInterpolator(1.4f))
                .withEndAction {
                    card.visibility = View.GONE; try { wm.removeView(card) } catch (_: Exception) {}
                    openOverlays.remove(card)
                    then?.invoke()
                }.start()
        }

        if (body != null) {
            card.addView(body(dismiss), LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(14) })
        }

        if (actions.isNotEmpty()) {
            card.addView(View(this).apply {
                background = Ui.grad(
                    intArrayOf(Color.TRANSPARENT, Ui.alpha(accent, 90), Color.TRANSPARENT),
                    GradientDrawable.Orientation.LEFT_RIGHT, 0f
                )
            }, LinearLayout.LayoutParams(-1, dp(1)).also { it.topMargin = dp(16); it.bottomMargin = dp(12) })

            val btnRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL or Gravity.END
            }
            actions.forEachIndexed { i, act ->
                val col = if (act.style == 2) Color.rgb(255, 92, 110) else accent
                val b = TextView(this).apply {
                    text = act.label; textSize = 11.5f; gravity = Gravity.CENTER
                    maxLines = 1
                    typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
                    setPadding(dp(3), 0, dp(3), 0)
                    isClickable = true; isFocusable = true
                    when (act.style) {
                        1 -> {
                            setTextColor(pal.onAccent)
                            background = Ui.ripple(Ui.alpha(pal.onAccent, 55),
                                Ui.grad(intArrayOf(col, pal.accent2), GradientDrawable.Orientation.LEFT_RIGHT, dp(12).toFloat()),
                                dp(12).toFloat())
                        }
                        2 -> {
                            setTextColor(col)
                            background = Ui.ripple(Ui.alpha(col, 55),
                                Ui.rect(Ui.alpha(col, 22), dp(12).toFloat(), Ui.alpha(col, 70), dp(1)),
                                dp(12).toFloat())
                        }
                        else -> {
                            setTextColor(accent)
                            background = Ui.ripple(Ui.alpha(accent, 55),
                                Ui.rect(Ui.alpha(accent, 30), dp(12).toFloat(), Ui.alpha(accent, 140), dp(1)),
                                dp(12).toFloat())
                        }
                    }
                    pressable(0.95f)
                    setOnClickListener { it.haptic(); dismiss { act.action() } }
                }
                btnRow.addView(b, LinearLayout.LayoutParams(-2, -2).also { if (i > 0) it.marginStart = dp(8) })
            }
            for (k in 0 until btnRow.childCount) {
                btnRow.getChildAt(k).layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f).also { if (k > 0) it.marginStart = dp(10) }
            }
            card.addView(btnRow, LinearLayout.LayoutParams(-1, -2).also {
                it.gravity = Gravity.END
            })
        }

        try { wm.addView(card, params) } catch (_: Exception) { return }
        openOverlays.add(card)
        card.alpha = 0f; card.scaleX = 0.9f; card.scaleY = 0.9f
        card.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(220)
            .setInterpolator(android.view.animation.OvershootInterpolator(1.3f)).start()
    }

    /** true kalau HP benar-benar tersambung ke internet. */
    private fun isOnline(): Boolean {
        val cm = getSystemService(android.net.ConnectivityManager::class.java) ?: return false
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    /** Info sederhana: judul + pesan + satu tombol. */
    private fun showThemedInfo(
        title: String, message: String, icon: IconView.Icon = IconView.Icon.SPARKLE, okLabel: String = "OK"
    ) {
        themedDialogWindow(title = title, icon = icon, message = message,
            actions = listOf(DialogAction(okLabel, style = 1)))
    }

    /** Konfirmasi dua pilihan (mis. hapus data dari database). */
    private fun showThemedConfirm(
        title: String, message: String, icon: IconView.Icon = IconView.Icon.SPARKLE,
        confirmLabel: String, danger: Boolean = false, cancelLabel: String = "Batal", onConfirm: () -> Unit
    ) {
        themedDialogWindow(title = title, icon = icon, message = message,
            actions = listOf(
                DialogAction(cancelLabel, style = 0),
                DialogAction(confirmLabel, style = if (danger) 2 else 1, action = onConfirm)
            ))
    }

    /** Daftar pilihan singkat (mis. Kamera / Galeri) — tap opsi langsung menutup & menjalankan aksinya. */
    private fun showThemedChoice(
        title: String, icon: IconView.Icon = IconView.Icon.SPARKLE,
        options: List<Pair<String, () -> Unit>>, cancelLabel: String = "Batal"
    ) {
        themedDialogWindow(
            title = title, icon = icon, widthDp = 260,
            actions = listOf(DialogAction(cancelLabel, style = 0)),
            body = { dismiss ->
                val pal = currentPal()
                LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    options.forEachIndexed { idx, (label, action) ->
                        val tile = TextView(this@ScannerService).apply {
                            // "📷  Kamera" -> ikon di atas, nama di bawah
                            text = label.replace("  ", "\n")
                            textSize = 13f; gravity = Gravity.CENTER
                            setTextColor(pal.text)
                            setLineSpacing(dp(4).toFloat(), 1f)
                            setPadding(dp(6), dp(12), dp(6), dp(12))
                            isClickable = true; isFocusable = true
                            background = Ui.ripple(
                                Ui.alpha(pal.accent, 55),
                                Ui.rect(Ui.alpha(pal.accent, 24), dp(14).toFloat(), Ui.alpha(pal.accent, 100), dp(1)),
                                dp(14).toFloat()
                            )
                            pressable(0.96f)
                            setOnClickListener { it.haptic(); dismiss { action() } }
                        }
                        addView(tile, LinearLayout.LayoutParams(0, -2, 1f).also { if (idx > 0) it.marginStart = dp(10) })
                    }
                }
            }
        )
    }

    /** Input satu baris teks (mis. nama/kode motif) — field dibuat fokusable, jendela ikut fokusable biar keyboard muncul. */
    private fun showThemedInput(
        title: String, hint: String, icon: IconView.Icon = IconView.Icon.SPARKLE,
        confirmLabel: String = "Simpan", cancelLabel: String = "Batal", onConfirm: (String) -> Unit
    ) {
        lateinit var input: EditText
        themedDialogWindow(
            title = title, icon = icon, focusable = true,
            body = { _ ->
                val pal = currentPal()
                val hintText = hint
                input = EditText(this).apply {
                    this.hint = hintText
                    setTextColor(pal.text)
                    setHintTextColor(Ui.alpha(pal.text, 110))
                    setPadding(dp(14), dp(12), dp(14), dp(12))
                    textSize = 13.5f
                    background = Ui.rect(Ui.alpha(pal.surfaceHi, 200), dp(12).toFloat(), Ui.alpha(pal.accent, 90), dp(1))
                    setSingleLine(true)
                    imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_DONE
                }
                input.requestFocus()
                input
            },
            actions = listOf(
                DialogAction(cancelLabel, style = 0),
                DialogAction(confirmLabel, style = 1, action = { onConfirm(input.text.toString()) })
            )
        )
    }

    /**
     * Panel utama fitur Scan Motif — didesain match dengan tema app (gradient,
     * warna accent, tipografi) seperti panel Kalkulator/Chat AI, bukan dialog
     * sistem polos.
     */
    private fun showMotifPanel() {
        // BUG FIX: tanpa guard ini, tap ganda (atau tap cepat di tile "SCAN MOTIF" selagi
        // menu lagi animasi hilang) bikin fungsi ini kepanggil 2x berturut-turut di main
        // thread SEBELUM window pertama sempat ke-assign ke motifPanelRoot dibaca ulang —
        // hasilnya 2 panel overlay numpuk ke-add ke WindowManager, tapi motifPanelRoot cuma
        // nyimpen yang KEDUA. Panel pertama jadi "nyangkut" di layar (nutupin UI lain) dan
        // gak bisa ditutup lewat tombol X/back manapun karena referensinya udah ketimpa.
        if (motifPanelRoot != null) return
        scope.launch(Dispatchers.IO) { MotifStore.syncFromServer(this@ScannerService) } // refresh dari server, non-blocking
        val pal = currentPal()
        val accent = pal.accent
        val type = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                   else WindowManager.LayoutParams.TYPE_PHONE
        val baseW = menuBaseWidth()
        val count = motifGroups().size

        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        // ── Header ──────────────────────────────────────────────────
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(10))
            background = Ui.grad(
                intArrayOf(Ui.alpha(pal.surfaceHi, 240), Ui.alpha(pal.surface, 230)),
                GradientDrawable.Orientation.TOP_BOTTOM, dp(22).toFloat()
            )
        }
        val iconBox = FrameLayout(this).apply {
            background = Ui.rect(Ui.alpha(accent, 32), dp(12).toFloat())
        }
        iconBox.addView(IconView(this, IconView.Icon.CAPTURE, accent),
            FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER))
        header.addView(iconBox, LinearLayout.LayoutParams(dp(36), dp(36)))
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f).also { it.marginStart = dp(10) }
        }
        titleCol.addView(TextView(this).apply {
            text = "SCAN MOTIF"; textSize = 14f
            setTextColor(pal.text)
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
            letterSpacing = .06f
        })
        val online = isOnline()
        titleCol.addView(TextView(this).apply {
            text = if (online) "ANDA ONLINE · $count KODE" else "ANDA OFFLINE · $count KODE"
            textSize = 9f
            setTextColor(if (online) Ui.alpha(accent, 190) else Color.rgb(255, 150, 90))
            letterSpacing = .14f
            setPadding(0, dp(2), 0, 0)
        })
        header.addView(titleCol)
        val closeBtnM = FrameLayout(this).apply {
            background = Ui.rect(Ui.alpha(pal.text, 12), dp(10).toFloat())
            isClickable = true; isFocusable = true; pressable(0.90f)
        }
        closeBtnM.addView(IconView(this, IconView.Icon.CLOSE, Ui.alpha(pal.text, 180), 2.4f),
            FrameLayout.LayoutParams(dp(14), dp(14), Gravity.CENTER))
        val backBtnM = FrameLayout(this).apply {
            background = Ui.rect(Ui.alpha(pal.text, 12), dp(10).toFloat())
            isClickable = true; isFocusable = true; pressable(0.88f)
        }
        backBtnM.addView(IconView(this, IconView.Icon.CHEVRON, Ui.alpha(pal.text, 190), 2.5f),
            FrameLayout.LayoutParams(dp(14), dp(14), Gravity.CENTER))
        header.addView(backBtnM, LinearLayout.LayoutParams(dp(34), dp(34)).also { it.marginEnd = dp(8) })
        header.addView(closeBtnM, LinearLayout.LayoutParams(dp(32), dp(32)))
        content.addView(header)

        content.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(-1, dp(1))
            background = Ui.grad(
                intArrayOf(Color.TRANSPARENT, Ui.alpha(accent, 100), Color.TRANSPARENT),
                GradientDrawable.Orientation.LEFT_RIGHT, 0f
            )
        })

        // ── Body ────────────────────────────────────────────────────
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        // ── Peringatan kalau sinkron server terakhir gagal — supaya pengguna TAHU
        // motif yang ditambah TIDAK benar-benar aman di server (bukan ditelan diam-diam).
        if (!online) {
            body.addView(TextView(this).apply {
                text = "Anda sedang di mode offline"
                textSize = 11.5f; gravity = Gravity.CENTER
                setTextColor(Color.rgb(255, 180, 140))
                setPadding(dp(10), dp(10), dp(10), dp(10))
                background = Ui.rect(Color.argb(40, 255, 140, 60), dp(12).toFloat(), Color.argb(90, 255, 140, 60), dp(1))
                layoutParams = LinearLayout.LayoutParams(-1, -2).also { it.bottomMargin = dp(10) }
            })
        }
        body.addView(primaryButton("SCAN & COCOKKAN", "Cari motif paling mirip", pal) {
            dismissMotifPanel(content) { promptMotifSourceFor("motif_match") }
        })
        val secondRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(8) }
            addView(
                menuTile(IconView.Icon.BOLT, "TAMBAH MOTIF", "Simpan ke database", pal) {
                    dismissMotifPanel(content) { promptMotifSourceFor("motif_add") }
                },
                LinearLayout.LayoutParams(0, -2, 1f)
            )
            addView(
                menuTile(IconView.Icon.LAYERS, "DATABASE", "Lihat & kelola", pal) {
                    dismissMotifPanel(content) { showMotifDatabaseDialog() }
                },
                LinearLayout.LayoutParams(0, -2, 1f).also { it.marginStart = dp(8) }
            )
        }
        body.addView(secondRow)
        // ── Sinkron manual — supaya ada cara jelas untuk TAHU apakah hubungan ke
        // server benar-benar jalan, bukan cuma asumsi "pasti kesinkron sendiri".
        body.addView(
            menuTile(IconView.Icon.RESET, "SINKRON SEKARANG", "Tarik motif baru dari server", pal) {
                android.widget.Toast.makeText(this, "Menyinkronkan…", android.widget.Toast.LENGTH_SHORT).show()
                scope.launch(Dispatchers.IO) {
                    val added = MotifStore.syncFromServer(this@ScannerService)
                    val err = MotifStore.lastSyncError(this@ScannerService)
                    handler.post {
                        // Hasil akhir dipastikan pakai DIALOG OVERLAY (bukan cuma Toast) —
                        // Toast dari Service background sering diblokir diam-diam oleh sistem
                        // (mis. MIUI/Xiaomi tanpa izin "tampilkan pop-up saat di background"),
                        // jadi sinkron bisa kelihatan "nggak ada efek" padahal sebenarnya sudah
                        // jalan. Dialog ini pakai izin "muncul di atas app lain" yang sudah
                        // pasti ada (app ini tidak akan jalan sama sekali tanpa izin itu).
                        val msg = when {
                            err != null -> "Sinkron gagal:\n$err"
                            added > 0 -> "$added motif baru berhasil ditarik dari server."
                            else -> "Server terhubung dengan baik — tidak ada motif baru dari HP lain."
                        }
                        val show = {
                            showThemedInfo(
                                title = if (err != null) "Sinkron Gagal" else "Sinkron Selesai",
                                message = msg,
                                icon = if (err != null) IconView.Icon.RESET else IconView.Icon.CHECK
                            )
                        }
                        if (motifPanelRoot != null) dismissMotifPanel(content) { show() } else show()
                    }
                }
            },
            LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(8) }
        )
        // ── Upload ULANG semua motif lokal ke server — buat motif yang ditambah SEBELUM
        // server dibetulkan (dulu kelihatan "tersimpan" tapi gagal sampai ke server diam-diam).
        body.addView(
            menuTile(IconView.Icon.BOLT, "UPLOAD SEMUA KE SERVER", "Backup motif lokal yang lama", pal) {
                android.widget.Toast.makeText(this, "Mengunggah semua motif…", android.widget.Toast.LENGTH_SHORT).show()
                scope.launch(Dispatchers.IO) {
                    val result = MotifStore.pushAllLocalToServer(this@ScannerService)
                    handler.post {
                        // Sama seperti SINKRON SEKARANG: hasil akhir dipastikan lewat dialog
                        // overlay, bukan cuma Toast yang bisa diblokir diam-diam oleh sistem.
                        val ok = result.success == result.total
                        val msg = if (ok)
                            "Semua ${result.total} motif berhasil ter-backup ke server."
                        else
                            "${result.success}/${result.total} berhasil.\nGagal: ${result.lastError ?: "tidak diketahui"}"
                        val show = {
                            showThemedInfo(
                                title = if (ok) "✅ Upload Selesai" else "⚠ Sebagian Gagal",
                                message = msg,
                                icon = if (ok) IconView.Icon.CHECK else IconView.Icon.BOLT
                            )
                        }
                        if (motifPanelRoot != null) dismissMotifPanel(content) { show() } else show()
                    }
                }
            },
            LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(8) }
        )
        content.addView(body)

        // ── Window ───────────────────────────────────────────────────
        val motifParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT, type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.CENTER }

        val motifBg = Ui.grad(
            intArrayOf(Ui.alpha(Ui.mix(pal.bg, pal.surfaceHi, 0.6f), 248), Ui.alpha(pal.bgDeep, 250)),
            GradientDrawable.Orientation.TOP_BOTTOM, dp(22).toFloat(),
            Ui.alpha(accent, 90), dp(1)
        )
        val root = wrapScalablePanel(content, baseW, accent, pal.accent2, "scale_motif", motifBg, motifParams)

        root.alpha = 0f; root.scaleX = 0.88f; root.scaleY = 0.88f
        try { wm.addView(root, motifParams) } catch (_: Exception) { return }
        root.animate().alpha(1f).scaleX(1f).scaleY(1f)
            .setDuration(240).setInterpolator(android.view.animation.DecelerateInterpolator(2f)).start()

        var dxM = 0f; var dyM = 0f
        header.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { dxM = motifParams.x - e.rawX; dyM = motifParams.y - e.rawY }
                MotionEvent.ACTION_MOVE -> {
                    motifParams.x = (e.rawX + dxM).toInt()
                    motifParams.y = (e.rawY + dyM).toInt()
                    try { wm.updateViewLayout(root, motifParams) } catch (_: Exception) {}
                }
            }
            true
        }
        motifPanelRoot = root
        backBtnM.setOnClickListener {
            it.haptic()
            motifPanelRoot?.let { panelView -> motifPanelRoot = null; backToMenu(panelView) }
        }
        closeBtnM.setOnClickListener { dismissMotifPanel(content) }
    }

    private var motifPanelRoot: View? = null
    private fun dismissMotifPanel(content: View, andThen: (() -> Unit)? = null) {
        val root = motifPanelRoot ?: return
        root.animate().alpha(0f).scaleX(0.88f).scaleY(0.88f).setDuration(170)
            .setInterpolator(android.view.animation.AccelerateInterpolator(1.4f))
            .withEndAction {
                root.visibility = View.GONE; try { wm.removeView(root) } catch (_: Exception) {}
                motifPanelRoot = null
                andThen?.invoke()
            }.start()
    }

    /** Tampilkan pilihan "Kamera" / "Galeri" untuk tujuan tertentu (cocokkan / tambah). */
    private fun promptMotifSourceFor(purpose: String) {
        val adding = purpose == "motif_add"
        val pal = currentPal()
        var closeDialog: (((() -> Unit)?) -> Unit)? = null

        fun sourceCard(icon: IconView.Icon, label: String, sub: String, mode: String) = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(10), dp(18), dp(10), dp(16))
            background = Ui.rect(Ui.alpha(pal.accent, 18), dp(16).toFloat(), Ui.alpha(pal.accent, 80), dp(1))
            isClickable = true
            val circle = FrameLayout(this@ScannerService).apply {
                background = Ui.rect(Ui.alpha(pal.accent, 34), dp(26).toFloat())
                addView(IconView(this@ScannerService, icon, pal.accent),
                    FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER))
            }
            addView(circle, LinearLayout.LayoutParams(dp(52), dp(52)))
            addView(TextView(this@ScannerService).apply {
                text = label; textSize = 13.5f; gravity = Gravity.CENTER
                setTextColor(pal.text)
                typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
            }, LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(12) })
            addView(TextView(this@ScannerService).apply {
                text = sub; textSize = 10f; gravity = Gravity.CENTER
                setTextColor(Ui.alpha(pal.text, 140))
            }, LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(3) })
            pressable(0.95f)
            setOnClickListener { it.haptic(); closeDialog?.invoke { launchMediaPick(mode, purpose) } }
        }

        themedDialogWindow(
            title = if (adding) "Tambah Motif" else "Cocokkan Motif",
            icon = IconView.Icon.CAPTURE,
            message = if (adding) "Pilih sumber foto motif baru." else "Pilih sumber foto sampel yang mau dicari.",
            widthDp = 320,
            body = { dismiss ->
                closeDialog = dismiss
                LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    val cards = LinearLayout(this@ScannerService).apply { orientation = LinearLayout.HORIZONTAL }
                    cards.addView(sourceCard(IconView.Icon.CAPTURE, "Kamera", "Foto sampel langsung", "camera"),
                        LinearLayout.LayoutParams(0, -2, 1f))
                    cards.addView(sourceCard(IconView.Icon.LAYERS, "Galeri", "Pilih foto tersimpan", "gallery"),
                        LinearLayout.LayoutParams(0, -2, 1f).also { it.marginStart = dp(10) })
                    addView(cards)
                    addView(TextView(this@ScannerService).apply {
                        text = "Tips: cahaya rata, fokus tajam, lalu potong tepat di area motif."
                        textSize = 10.5f; gravity = Gravity.CENTER
                        setTextColor(Ui.alpha(pal.text, 120))
                    }, LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(12) })
                }
            },
            actions = listOf(DialogAction("Batal", style = 0))
        )
    }

    /** Buka Activity transparan yang beneran meluncurkan kamera/galeri sistem. */
    private fun launchMediaPick(mode: String, purpose: String) {
        try {
            val i = Intent(this, MediaPickActivity::class.java).apply {
                putExtra("mode", mode)
                putExtra("purpose", purpose)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(i)
        } catch (e: Exception) {
            android.widget.Toast.makeText(this, "Gagal membuka $mode: ${e.message}", android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * BUG FIX AKURASI (penyebab foto-1-buat-database vs foto-2-buat-scan sering ga
     * cocok padahal motifnya SAMA PERSIS): foto resolusi penuh dari kamera (lewat
     * ACTION_IMAGE_CAPTURE + FileProvider, lihat MediaPickActivity) nulis file JPEG
     * yang PIKSELNYA TIDAK diputar fisik — orientasi "tegak/miring" cuma ditandai lewat
     * tag EXIF Orientation (sensor kamera HP memang fisiknya landscape; motret potret
     * cuma nambah tag, bukan muter ulang JPEG resolusi penuh yang berat). Galeri/app foto
     * BACA tag itu dan muter tampilannya, tapi BitmapFactory.decodeStream() di sini TIDAK
     * — jadi bitmap yang kebaca ke app ini bisa KEPUTAR 90°/180°/270° dari yang kelihatan
     * di layar. Kalau foto-1 (motret pegang HP satu posisi) dan foto-2 (motret pegang HP
     * posisi beda dikit — sangat umum, orang jarang motret 2x persis sama posisi) punya
     * tag EXIF berbeda, dHash/histogram jadi membandingkan 2 gambar yang secara PIKSEL
     * literally terputar relatif satu sama lain walau YANG DIFOTO sama persis dan
     * KELIHATAN sama di galeri — dan dHash/histogram sama sekali tidak tahan rotasi
     * begini. Sekarang tag EXIF dibaca dan bitmap diputar balik ke orientasi yang BENAR
     * SEBELUM diproses lebih lanjut, supaya foto database & foto scan selalu dibandingkan
     * dalam orientasi "seperti yang kelihatan di layar", bukan orientasi sensor mentah.
     */
    private fun exifOrientationDegrees(uri: Uri): Int {
        return try {
            contentResolver.openInputStream(uri)?.use { stream ->
                val exif = androidx.exifinterface.media.ExifInterface(stream)
                when (exif.getAttributeInt(
                    androidx.exifinterface.media.ExifInterface.TAG_ORIENTATION,
                    androidx.exifinterface.media.ExifInterface.ORIENTATION_NORMAL
                )) {
                    androidx.exifinterface.media.ExifInterface.ORIENTATION_ROTATE_90 -> 90
                    androidx.exifinterface.media.ExifInterface.ORIENTATION_ROTATE_180 -> 180
                    androidx.exifinterface.media.ExifInterface.ORIENTATION_ROTATE_270 -> 270
                    else -> 0
                }
            } ?: 0
        } catch (_: Exception) { 0 } // Galeri/sumber tanpa EXIF (mis. screenshot) — anggap sudah tegak, aman.
    }

    private fun rotateBitmapIfNeeded(bitmap: android.graphics.Bitmap, degrees: Int): android.graphics.Bitmap {
        if (degrees == 0) return bitmap
        val matrix = android.graphics.Matrix().apply { postRotate(degrees.toFloat()) }
        return try {
            android.graphics.Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        } catch (_: Exception) { bitmap }
    }

    /** Dipanggil dari onStartCommand setelah MediaPickActivity mengirim balik URI foto. */
    private fun handleMediaPicked(uri: Uri, purpose: String) {
        scope.launch(Dispatchers.IO) {
            try {
                val input = contentResolver.openInputStream(uri) ?: throw Exception("Tidak bisa membaca foto")
                // Baca ukurannya dulu, supaya foto raksasa langsung dibaca dalam versi kecil.
                val limit = if (purpose.startsWith("motif_")) 3000 else 1600
                val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                input.use { android.graphics.BitmapFactory.decodeStream(it, null, bounds) }
                var sample = 1
                while (maxOf(bounds.outWidth, bounds.outHeight) / sample > limit) sample *= 2
                val decodedBmp = contentResolver.openInputStream(uri)?.use {
                    android.graphics.BitmapFactory.decodeStream(
                        it, null, android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
                    )
                }
                // Foto jepretan sementara (beberapa MB) tidak dibiarkan menumpuk.
                if (uri.authority == "$packageName.fileprovider" && decodedBmp != null) {
                    // EXIF masih dibaca di bawah, jadi penghapusan ditunda sebentar.
                    handler.postDelayed({ try { contentResolver.delete(uri, null, null) } catch (_: Exception) {} }, 10_000)
                }
                if (decodedBmp == null) throw Exception("Format foto tidak didukung")
                // Luruskan dulu sesuai tag EXIF (lihat catatan di atas) SEBELUM diperkecil,
                // supaya hitungan longSide/scaleF di bawah pakai lebar-tinggi yang sudah benar.
                val rawBmp = rotateBitmapIfNeeded(decodedBmp, exifOrientationDegrees(uri))
                val maxDim = if (purpose.startsWith("motif_")) 3000 else 800
                val longSide = maxOf(rawBmp.width, rawBmp.height)
                val scaleF = if (longSide > maxDim) maxDim.toFloat() / longSide else 1f
                val bmp = if (scaleF < 1f) {
                    MotifStore.smoothDownscale(
                        rawBmp, (rawBmp.width * scaleF).toInt(), (rawBmp.height * scaleF).toInt()
                    )
                } else rawBmp
                handler.post {
                    when (purpose) {
                        "motif_add" -> pickMotifArea(bmp) { promptMotifName(it) }
                        "motif_match" -> pickMotifArea(bmp) { showMotifMatchResult(it) }
                        "chat" -> chatPhoto?.invoke(bmp)
                    }
                }
            } catch (e: OutOfMemoryError) {
                handler.post { showThemedInfo(title = "❌ Gagal Memuat Foto", message = "Memori HP tidak cukup, coba foto ulang.", icon = IconView.Icon.BOLT) }
            } catch (e: Exception) {
                handler.post { showThemedInfo(title = "❌ Gagal Memuat Foto", message = "${e.message}", icon = IconView.Icon.BOLT) }
            }
        }
    }

    /** Minta pengguna menandai bagian motifnya, supaya tangan & latar tidak ikut dibandingkan. */
    private fun pickMotifArea(bmp: android.graphics.Bitmap, onPicked: (android.graphics.Bitmap) -> Unit) {
        val view = CropView(this, bmp, (resources.displayMetrics.heightPixels * 0.5).toInt())
        view.accent = currentPal().accent
        themedDialogWindow(
            title = "Pilih Area Motif",
            icon = IconView.Icon.LAYERS,
            message = "Kotak hanya berisi motif. Geser kotaknya, tarik sudutnya.",
            widthDp = 320,
            body = { _ -> view },
            actions = listOf(
                DialogAction("Batal", style = 0),
                DialogAction("Pakai", style = 1, action = {
                    val c = view.cropped()
                    val side = maxOf(c.width, c.height)
                    val sized =
                        if (side <= 1600) c
                        else MotifStore.smoothDownscale(c, maxOf(1, c.width * 1600 / side), maxOf(1, c.height * 1600 / side))
                    // Otomatis dipertajam, baik saat daftar maupun scan supaya perbandingannya setara.
                    // Di latar belakang supaya layar tidak macet saat foto besar diproses.
                    scope.launch(Dispatchers.IO) {
                        val sharp = ZoomView.sharpen(sized, 0.8f)
                        handler.post { onPicked(sharp) }
                    }
                })
            )
        )
    }

    /** Dialog isi nama/kode motif, lalu simpan ke database offline (tanpa AI). */
    private fun promptMotifName(bmp: android.graphics.Bitmap) {
        showThemedInput(
            title = "Nama / Kode Motif",
            hint = "Contoh: Batik Parang, Kode A1, dst",
            icon = IconView.Icon.BOLT
        ) { name ->
            scope.launch(Dispatchers.IO) {
                val entry = try {
                    MotifStore.addMotif(this@ScannerService, name, bmp)
                } catch (e: Exception) {
                    handler.post { showThemedInfo(title = "Gagal Menyimpan", message = "${e.message}", icon = IconView.Icon.BOLT) }
                    return@launch
                }
                val err = MotifStore.lastSyncError(this@ScannerService)
                handler.post {
                    // Kalau upload ke server gagal, bilang terus terang — jangan biarkan
                    // pengguna mengira motifnya sudah aman tersinkron padahal belum.
                    // Dipakai dialog overlay (bukan Toast) supaya pesan SELALU kelihatan —
                    // Toast dari Service background bisa diblokir diam-diam oleh sistem
                    // (mis. MIUI/Xiaomi), dan pesan ini penting (status sinkron server).
                    if (err != null) {
                        showThemedInfo(
                            title = "⚠ Belum Sampai Server",
                            message = "Tersimpan LOKAL: ${entry.name}\n\nBelum sampai server: $err",
                            icon = IconView.Icon.BOLT
                        )
                    } else {
                        motifPopup(
                            bmp, "✓", currentPal().accent, "Motif Tersimpan", entry.name,
                            "Sudah tersinkron ke server.", listOf(DialogAction("Selesai", style = 1))
                        )
                    }
                }
            }
        }
    }

    /** Cocokkan foto ke database lokal (hamming distance), tampilkan hasil terbaik. */
    private fun showMotifMatchResult(bmp: android.graphics.Bitmap) {
        var closeLoading: (((() -> Unit)?) -> Unit)? = null
        val pal = currentPal()
        val total = motifGroups().size
        themedDialogWindow(
            title = "",
            widthDp = 260,
            body = { dismiss ->
                closeLoading = dismiss
                LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                    addView(ScanAnimView(this@ScannerService, bmp, pal.accent),
                        LinearLayout.LayoutParams(dp(180), dp(180)))
                    addView(TextView(this@ScannerService).apply {
                        text = "MEMINDAI MOTIF"; textSize = 13f; letterSpacing = .14f
                        setTextColor(pal.accent)
                        typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
                        gravity = Gravity.CENTER
                    }, LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(14) })
                    addView(TextView(this@ScannerService).apply {
                        text = "Mencocokkan dengan $total kode di database"; textSize = 11f
                        setTextColor(Ui.alpha(pal.text, 150)); gravity = Gravity.CENTER
                    }, LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(4); it.bottomMargin = dp(4) })
                }
            }
        )
        fun closeThen(next: () -> Unit) {
            val close = closeLoading
            if (close != null) close(next) else next()
        }

        scope.launch(Dispatchers.IO) {
            val matches = try {
                MotifStore.findMatches(this@ScannerService, bmp, topN = 5)
            } catch (e: Throwable) { // termasuk kehabisan memori, supaya pop-up tidak menggantung
                handler.post {
                    closeThen { showThemedInfo(title = "❌ Scan Gagal", message = e.message ?: "Coba foto ulang.", icon = IconView.Icon.BOLT) }
                }
                return@launch
            }
            handler.post {
                closeThen closeThen@{
                if (matches.isEmpty()) {
                    showThemedInfo(
                        title = "Belum Ada Database",
                        message = "Database motif masih kosong. Tambahkan motif dulu lewat \"Tambah Motif ke Database\".",
                        icon = IconView.Icon.LAYERS
                    )
                    return@closeThen
                }
                // Di bawah 40% dianggap tidak ada di database.
                if (MotifStore.similarityPercent(matches.first().second) < 40) {
                    showMotifNotFound(bmp, matches.first().first)
                    return@closeThen
                }
                showMotifMatchResultWithPhotos(bmp, matches)
                android.widget.Toast.makeText(this@ScannerService, "✅ Scan selesai", android.widget.Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    /**
     * Sama seperti showMotifMatchResult, tapi menampilkan FOTO yang di-scan berdampingan
     * dengan FOTO motif di database yang paling mirip — bukan cuma nama & persentase
     * dalam teks — supaya pengguna bisa langsung lihat sendiri apakah cocoknya benar.
     */
    private fun showMotifMatchResultWithPhotos(
        queryBmp: android.graphics.Bitmap,
        matches: List<Pair<MotifEntry, Int>>
    ) {
        val pal = currentPal()
        val best = matches.first()
        val thumbPx = dp(136)
        val bold = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)

        fun caption(value: String) = TextView(this).apply {
            text = value; textSize = 9.5f; letterSpacing = .18f; typeface = bold
            setTextColor(Ui.alpha(pal.text, 130))
        }

        fun photo(bitmap: android.graphics.Bitmap?, label: String, highlight: Boolean, onZoom: () -> Unit) =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                val image = ImageView(this@ScannerService).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    background = Ui.rect(Ui.alpha(pal.text, 18), dp(14).toFloat())
                    clipToOutline = true
                    showBright(bitmap)
                    setOnClickListener { it.haptic(); onZoom() }
                }
                val frame = FrameLayout(this@ScannerService).apply {
                    setPadding(dp(2), dp(2), dp(2), dp(2))
                    background = Ui.rect(
                        Color.TRANSPARENT, dp(16).toFloat(),
                        Ui.alpha(pal.accent, if (highlight) 220 else 60), dp(if (highlight) 2 else 1)
                    )
                    addView(image, FrameLayout.LayoutParams(-1, -1))
                }
                addView(frame, LinearLayout.LayoutParams(-1, thumbPx))
                addView(caption(label).apply { gravity = Gravity.CENTER },
                    LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(6) })
            }

        val body: (((() -> Unit)?) -> Unit) -> View = { _ ->
            val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

            // Kode motif hasil scan, paling menonjol.
            col.addView(LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(dp(12), dp(12), dp(12), dp(12))
                background = Ui.rect(Ui.alpha(pal.accent, 26), dp(16).toFloat(), Ui.alpha(pal.accent, 110), dp(1))
                addView(caption("INI MOTIF").apply { gravity = Gravity.CENTER })
                addView(TextView(this@ScannerService).apply {
                    text = best.first.name; textSize = 24f; typeface = bold; gravity = Gravity.CENTER
                    setTextColor(pal.accent)
                })
            }, LinearLayout.LayoutParams(-1, -2))

            val photos = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            photos.addView(photo(queryBmp, "HASIL SCAN", false) { showPhotoZoom(queryBmp, "Hasil scan") },
                LinearLayout.LayoutParams(0, -2, 1f))
            photos.addView(photo(decodeSampledBitmap(best.first.photoFile, thumbPx, thumbPx), "DATABASE", true) {
                zoomMotifPhoto(best.first)
            }, LinearLayout.LayoutParams(0, -2, 1f).also { it.marginStart = dp(10) })
            col.addView(photos, LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(12) })

            val others = matches.drop(1)
            if (others.isNotEmpty()) {
                col.addView(caption("KEMUNGKINAN LAIN"),
                    LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(16); it.bottomMargin = dp(8) })
                others.forEach { (m, dist) ->
                    val percent = MotifStore.similarityPercent(dist)
                    val row = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(dp(8), dp(8), dp(12), dp(8))
                        background = Ui.rect(Ui.alpha(pal.text, 12), dp(12).toFloat())
                        isClickable = true
                        setOnClickListener { it.haptic(); zoomMotifPhoto(m) }
                    }
                    row.addView(ImageView(this).apply {
                        scaleType = ImageView.ScaleType.CENTER_CROP
                        background = Ui.rect(Ui.alpha(pal.text, 18), dp(9).toFloat())
                        clipToOutline = true
                        showBright(decodeSampledBitmap(m.photoFile, dp(44), dp(44)))
                    }, LinearLayout.LayoutParams(dp(44), dp(44)))
                    val info = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                    val line = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                    line.addView(TextView(this).apply {
                        text = m.name; textSize = 12.5f; typeface = bold; maxLines = 1
                        setTextColor(pal.text)
                    }, LinearLayout.LayoutParams(0, -2, 1f))
                    line.addView(TextView(this).apply {
                        text = "$percent%"; textSize = 12f; typeface = bold
                        setTextColor(pal.accent)
                    })
                    info.addView(line)
                    // Batang kemiripan
                    val bar = LinearLayout(this).apply {
                        weightSum = 100f
                        background = Ui.rect(Ui.alpha(pal.text, 24), dp(2).toFloat())
                        addView(View(this@ScannerService).apply {
                            background = Ui.rect(pal.accent, dp(2).toFloat())
                        }, LinearLayout.LayoutParams(0, -1, percent.toFloat()))
                    }
                    info.addView(bar, LinearLayout.LayoutParams(-1, dp(4)).also { it.topMargin = dp(8) })
                    row.addView(info, LinearLayout.LayoutParams(0, -2, 1f).also { it.marginStart = dp(12) })
                    col.addView(row, LinearLayout.LayoutParams(-1, -2).also { it.bottomMargin = dp(6) })
                }
            }
            cappedScroll(col, 0.66)
        }

        themedDialogWindow(
            title = "",
            widthDp = 320,
            body = body,
            actions = listOf(DialogAction("Selesai", style = 1))
        )
    }

    private val openOverlays = mutableSetOf<View>()
    private var zoomRoot: View? = null

    private fun showMotifNotFound(bmp: android.graphics.Bitmap, closest: MotifEntry) {
        val pal = currentPal()
        val warn = Color.rgb(255, 184, 76)
        val bold = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
        themedDialogWindow(
            title = "",
            widthDp = 300,
            body = { _ ->
                LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                    val photo = FrameLayout(this@ScannerService)
                    photo.addView(ImageView(this@ScannerService).apply {
                        scaleType = ImageView.ScaleType.CENTER_CROP
                        background = Ui.rect(Ui.alpha(pal.text, 18), dp(18).toFloat())
                        clipToOutline = true
                        showBright(bmp)
                        setOnClickListener { showPhotoZoom(bmp, "Hasil scan") }
                    }, FrameLayout.LayoutParams(dp(104), dp(104), Gravity.CENTER))
                    photo.addView(TextView(this@ScannerService).apply {
                        text = "?"; textSize = 17f; gravity = Gravity.CENTER; typeface = bold
                        setTextColor(Color.BLACK)
                        background = Ui.rect(warn, dp(17).toFloat())
                    }, FrameLayout.LayoutParams(dp(34), dp(34), Gravity.BOTTOM or Gravity.END))
                    addView(photo, LinearLayout.LayoutParams(dp(120), dp(120)))
                    addView(TextView(this@ScannerService).apply {
                        text = "Motif Tidak Ditemukan"; textSize = 17f; gravity = Gravity.CENTER
                        setTextColor(pal.text); typeface = bold
                    }, LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(14) })
                    addView(TextView(this@ScannerService).apply {
                        text = "Yang paling dekat: ${closest.name}. Kalau memang itu, daftarkan foto ini dengan kode tersebut."
                        textSize = 12f; gravity = Gravity.CENTER
                        setTextColor(Ui.alpha(pal.text, 160))
                    }, LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(6) })
                }
            },
            actions = listOf(
                DialogAction("Tutup", style = 0),
                DialogAction("Scan Ulang", style = 0, action = { promptMotifSourceFor("motif_match") }),
                DialogAction("Daftarkan", style = 1, action = { promptMotifName(bmp) })
            )
        )
    }

    /** Kartu pop-up bertema: foto + lencana, judul, keterangan. */
    private fun motifPopup(photo: android.graphics.Bitmap?, badge: String, tone: Int, title: String,
                           code: String, note: String, actions: List<DialogAction>) {
        val pal = currentPal()
        val bold = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
        themedDialogWindow(title = "", widthDp = 290, actions = actions, body = { _ ->
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                val column = this
                fun line(value: String, size: Float, color: Int, top: Int) = TextView(this@ScannerService).apply {
                    text = value; textSize = size; gravity = Gravity.CENTER
                    setTextColor(color)
                    column.addView(this, LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(top) })
                }
                val frame = FrameLayout(this@ScannerService)
                if (photo != null) frame.addView(ImageView(this@ScannerService).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    background = Ui.rect(Ui.alpha(pal.text, 18), dp(18).toFloat())
                    clipToOutline = true
                    showBright(photo)
                }, FrameLayout.LayoutParams(dp(92), dp(92), Gravity.CENTER))
                frame.addView(TextView(this@ScannerService).apply {
                    text = badge; textSize = 16f; gravity = Gravity.CENTER; typeface = bold
                    setTextColor(Color.BLACK)
                    background = Ui.rect(tone, dp(17).toFloat())
                }, FrameLayout.LayoutParams(dp(34), dp(34),
                    if (photo != null) Gravity.BOTTOM or Gravity.END else Gravity.CENTER))
                addView(frame, LinearLayout.LayoutParams(dp(108), dp(108)))
                line(title, 17f, pal.text, 12).typeface = bold
                line(code, 14f, tone, 6).typeface = bold
                line(note, 11.5f, Ui.alpha(pal.text, 150), 6)
            }
        })
    }

    /** Pesan error AI yang bisa dipahami, bukan JSON mentah. */
    private fun aiError(code: Int, body: String, key: String, url: String): String {
        val google = key.startsWith("AIza") || key.startsWith("AQ.")
        val detail = try { JSONObject(body).getJSONObject("error").getString("message") } catch (_: Exception) { body.take(160) }
        val advice = when {
            google && !url.contains("googleapis.com") ->
                "Key ini sepertinya milik Google Gemini, tapi server yang dipilih bukan Google. Buka Pengaturan, pilih Gemini, tempel key, lalu SIMPAN."
            code == 400 && body.contains("image", ignoreCase = true) -> "Model ini tidak bisa membaca gambar. Pakai provider Gemini di Pengaturan."
            code == 401 || code == 403 -> "API key ditolak. Periksa key dan provider di Pengaturan."
            code == 404 -> "Model tidak tersedia. Pilih ulang provider di Pengaturan, lalu SIMPAN."
            code == 429 -> "Kuota habis atau terlalu sering. Coba lagi beberapa saat."
            code >= 500 -> "Server AI sedang penuh. Sudah dicoba beberapa kali, tunggu sebentar lalu kirim lagi."
            else -> detail
        }
        return "⚠ Gagal ($code)\n$advice"
    }

    /** SCAN SEMUA: potret layar lalu pengguna memotong bagian soal. null = gagal memotret. */
    private fun realScreen(): android.graphics.Point {
        val p = android.graphics.Point()
        @Suppress("DEPRECATION") wm.defaultDisplay.getRealSize(p)
        return p
    }

    /** Potret layar lalu buka pemotong. [region] = kotak yang diseret pengguna (koordinat layar). */
    private fun captureAndCropSoal(panel: View, region: android.graphics.Rect?,
                                   done: (android.graphics.Bitmap?, android.graphics.Bitmap?, android.graphics.Rect?) -> Unit) {
        scope.launch {
            val shot = withContext(Dispatchers.IO) { grabFreshBitmap() ?: a11yScreenshot() }
            if (shot == null) {
                panel.visibility = View.VISIBLE
                done(null, null, null)
                return@launch
            }
            if (region == null) {
                cropSoal(panel, shot, null, done)
                return@launch
            }
            val real = realScreen()
            val kx = shot.width.toFloat() / real.x
            val ky = shot.height.toFloat() / real.y
            val r = android.graphics.Rect((region.left * kx).toInt(), (region.top * ky).toInt(),
                (region.right * kx).toInt(), (region.bottom * ky).toInt())
            panel.visibility = View.VISIBLE
            if (r.intersect(0, 0, shot.width, shot.height) && r.width() > 8 && r.height() > 8) {
                done(Bitmap.createBitmap(shot, r.left, r.top, r.width(), r.height()), shot, r)
            } else done(null, null, null)
        }
    }

    private fun cropSoal(panel: View, shot: android.graphics.Bitmap, start: android.graphics.Rect?,
                         done: (android.graphics.Bitmap?, android.graphics.Bitmap?, android.graphics.Rect?) -> Unit) {
        val crop = CropView(this, shot, (resources.displayMetrics.heightPixels * 0.6).toInt())
        crop.accent = currentPal().accent
        crop.insetX = 0.06f
        crop.insetY = 0.2f
        crop.initial = start
        themedDialogWindow(
            title = "Potong Bagian Soal", icon = IconView.Icon.CAPTURE, widthDp = 330,
            message = "Geser kotak atau tarik sudutnya.",
            body = { _ -> crop },
            actions = listOf(
                DialogAction("Batal", style = 0, action = { panel.visibility = View.VISIBLE }),
                DialogAction("Pakai", style = 1, action = {
                    panel.visibility = View.VISIBLE
                    done(crop.cropped(), shot, crop.selection())
                })
            )
        )
    }

    /** Jawaban AI tanpa tanda markdown (**, ##, *). */
    private fun cleanAnswer(text: String): String = cleanMath(text.replace(Regex("(?s)<think>.*?</think>"), ""))
        .replace(Regex("(?m)^\\s{0,3}#{1,6}\\s*"), "")
        .replace(Regex("(?m)^(\\s*)[*-]\\s+"), "$1• ")
        .replace("**", "").replace("__", "").replace("`", "")
        .replace(Regex("\\*(\\S[^*\\n]*?)\\*"), "$1")
        .trim()

    /** Tampilkan foto selayar penuh di atas dialog; tombol TUTUP untuk kembali. */
    private fun showPhotoZoom(bmp: android.graphics.Bitmap, label: String) {
        zoomRoot?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        zoomRoot = root
        openOverlays.add(root)
        val zoom = ZoomView(this, bmp)
        root.addView(zoom, FrameLayout.LayoutParams(-1, -1))
        // Penajaman hanya untuk tampilan; foto di database tidak diubah.
        var sharp: android.graphics.Bitmap? = null
        root.addView(TextView(this).apply {
            text = "PERTAJAM"
            textSize = 14f; gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = Ui.rect(Color.argb(170, 40, 40, 40), dp(12).toFloat())
            setPadding(dp(32), dp(14), dp(32), dp(14))
            setOnClickListener {
                if (zoom.bitmap === bmp) {
                    val ready = sharp
                    if (ready != null) {
                        zoom.bitmap = ready
                        text = "ASLI"
                    } else {
                        // Diproses di latar belakang supaya layar tidak macet.
                        text = "MEMPROSES..."
                        isEnabled = false
                        scope.launch(Dispatchers.IO) {
                            val result = try { ZoomView.sharpen(bmp) } catch (_: Throwable) { null }
                            handler.post {
                                isEnabled = true
                                if (result != null) {
                                    sharp = result
                                    zoom.bitmap = result
                                    text = "ASLI"
                                } else text = "PERTAJAM"
                            }
                        }
                    }
                } else {
                    zoom.bitmap = bmp
                    text = "PERTAJAM"
                }
            }
        }, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).also { it.bottomMargin = dp(112) })
        root.addView(TextView(this).apply {
            text = "$label  •  cubit / ketuk 2x untuk zoom"
            textSize = 12f; gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setPadding(dp(12), dp(40), dp(12), dp(8))
        }, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
        root.addView(TextView(this).apply {
            text = "TUTUP"
            textSize = 14f; gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = Ui.rect(Color.argb(170, 40, 40, 40), dp(12).toFloat())
            setPadding(dp(32), dp(14), dp(32), dp(14))
            setOnClickListener { try { wm.removeView(root) } catch (_: Exception) {} }
        }, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).also { it.bottomMargin = dp(48) })
        val type = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                   else WindowManager.LayoutParams.TYPE_PHONE
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT, type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        )
        try { wm.addView(root, params) } catch (_: Exception) {}
    }

    /** Muat foto dari database dalam ukuran asli, lalu perbesar. */
    private fun zoomMotifPhoto(entry: MotifEntry) {
        val full = android.graphics.BitmapFactory.decodeFile(entry.photoFile) ?: return
        showPhotoZoom(full, entry.name)
    }

    /** Daftar kode motif di database: satu baris per kode, ketuk untuk lihat semua fotonya. */
    private fun showMotifDatabaseDialog() {
        val groups = motifGroups()
        if (groups.isEmpty()) {
            showThemedInfo(title = "Database Kosong", message = "Belum ada motif tersimpan.", icon = IconView.Icon.LAYERS)
            return
        }
        val pal = currentPal()
        var closeDialog: (((() -> Unit)?) -> Unit)? = null
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val sdf = java.text.SimpleDateFormat("d MMM yyyy", Locale("id"))

        groups.forEachIndexed { i, entries ->
            val first = entries.first()
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10), dp(10), dp(12), dp(10))
                background = Ui.grad(
                    intArrayOf(Ui.mix(pal.surfaceHi, pal.accent, 0.14f), pal.surface),
                    GradientDrawable.Orientation.LEFT_RIGHT, dp(16).toFloat(), Ui.alpha(pal.accent, 110), dp(1)
                )
                isClickable = true
            }
            row.addView(motifThumb(first, dp(56)), LinearLayout.LayoutParams(dp(56), dp(56)))
            val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            col.addView(TextView(this).apply {
                text = first.name; textSize = 14.5f; maxLines = 1
                setTextColor(pal.text)
                typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
            })
            col.addView(TextView(this).apply {
                text = "${entries.size} foto  •  ${sdf.format(java.util.Date(entries.maxOf { it.addedAt }))}"
                textSize = 10f
                setTextColor(pal.accent)
                background = Ui.rect(Ui.alpha(pal.accent, 28), dp(9).toFloat())
                setPadding(dp(8), dp(3), dp(8), dp(3))
            }, LinearLayout.LayoutParams(-2, -2).also { it.topMargin = dp(5) })
            row.addView(col, LinearLayout.LayoutParams(0, -2, 1f).also { it.marginStart = dp(12) })
            row.addView(IconView(this, IconView.Icon.CHEVRON, Ui.alpha(pal.accent, 200), 2.2f),
                LinearLayout.LayoutParams(dp(14), dp(14)))
            row.pressable(0.97f)
            row.setOnClickListener {
                it.haptic()
                closeDialog?.invoke { showMotifCodeDialog(first.name) }
            }
            list.addView(row, LinearLayout.LayoutParams(-1, -2).also { if (i > 0) it.topMargin = dp(8) })
        }

        val photos = groups.sumOf { it.size }
        themedDialogWindow(
            title = "Database Motif",
            icon = IconView.Icon.LAYERS,
            message = "${groups.size} kode  •  $photos foto",
            widthDp = 320,
            body = { dismiss -> closeDialog = dismiss; cappedScroll(list, 0.55) },
            actions = listOf(DialogAction("Tutup", style = 0))
        )
    }

    /** Semua foto untuk satu kode: ketuk foto untuk memperbesar, tombol ✕ untuk menghapus. */
    private fun showMotifCodeDialog(code: String) {
        val entries = motifGroups().firstOrNull { it.first().name.trim().equals(code.trim(), ignoreCase = true) }
        if (entries == null) { showMotifDatabaseDialog(); return }
        val pal = currentPal()
        var closeDialog: (((() -> Unit)?) -> Unit)? = null
        val grid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val cell = dp(86)

        entries.chunked(3).forEach { chunk ->
            val line = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            chunk.forEach { entry ->
                val box = FrameLayout(this)
                box.addView(motifThumb(entry, cell), FrameLayout.LayoutParams(cell, cell))
                val remove = FrameLayout(this).apply {
                    background = Ui.rect(Color.argb(190, 0, 0, 0), dp(13).toFloat())
                    addView(IconView(this@ScannerService, IconView.Icon.CLOSE, Color.WHITE, 2.4f),
                        FrameLayout.LayoutParams(dp(10), dp(10), Gravity.CENTER))
                    setOnClickListener {
                        it.haptic()
                        closeDialog?.invoke {
                            confirmDeleteMotifs("Hapus foto ini dari ${entry.name}?", listOf(entry.id), entry.name)
                        }
                    }
                }
                box.addView(remove, FrameLayout.LayoutParams(dp(26), dp(26), Gravity.TOP or Gravity.END)
                    .also { it.topMargin = dp(4); it.marginEnd = dp(4) })
                line.addView(box, LinearLayout.LayoutParams(cell, cell).also { it.marginEnd = dp(8) })
            }
            grid.addView(line, LinearLayout.LayoutParams(-2, -2).also { it.bottomMargin = dp(8) })
        }

        themedDialogWindow(
            title = entries.first().name,
            icon = IconView.Icon.LAYERS,
            message = "${entries.size} foto  •  ketuk foto untuk memperbesar",
            widthDp = 320,
            body = { dismiss -> closeDialog = dismiss; cappedScroll(grid, 0.45) },
            actions = listOf(
                DialogAction("Kembali", style = 0, action = { showMotifDatabaseDialog() }),
                DialogAction("Hapus Semua", style = 2, action = {
                    confirmDeleteMotifs("Hapus kode $code beserta ${entries.size} fotonya?", entries.map { it.id }, code)
                }),
                DialogAction("Ganti Kode", style = 1, action = { promptRenameMotif(entries.first().name) })
            )
        )
    }

    private fun motifGroups(): List<List<MotifEntry>> =
        MotifStore.loadAll(this)
            .groupBy { it.name.trim().lowercase() }
            .toSortedMap()
            .values.toList()

    private fun motifThumb(entry: MotifEntry, size: Int): ImageView = ImageView(this).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        background = Ui.rect(Ui.alpha(currentPal().text, 20), dp(10).toFloat())
        clipToOutline = true
        showBright(decodeSampledBitmap(entry.photoFile, size, size))
        setOnClickListener { it.haptic(); zoomMotifPhoto(entry) }
    }

    private fun cappedScroll(content: View, fraction: Double): ScrollView {
        val maxH = (resources.displayMetrics.heightPixels * fraction).toInt()
        return object : ScrollView(this) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                super.onMeasure(widthMeasureSpec,
                    android.view.View.MeasureSpec.makeMeasureSpec(maxH, android.view.View.MeasureSpec.AT_MOST))
            }
        }.apply { addView(content) }
    }

    private fun confirmDeleteMotifs(message: String, ids: List<String>, code: String) {
        val photo = MotifStore.loadAll(this).firstOrNull { it.id in ids }
            ?.let { decodeSampledBitmap(it.photoFile, dp(92), dp(92)) }
        motifPopup(
            photo, "✕", Color.rgb(255, 110, 110), "Hapus Motif?", code,
            "${ids.size} foto akan dihapus permanen, termasuk di server.",
            actions = listOf(
                DialogAction("Batal", style = 0, action = { showMotifCodeDialog(code) }),
                DialogAction("Hapus", style = 2, action = {
                    scope.launch(Dispatchers.IO) {
                        var error: String? = null
                        ids.forEach {
                            MotifStore.deleteMotif(this@ScannerService, it)
                            error = MotifStore.lastSyncError(this@ScannerService) ?: error
                        }
                        handler.post {
                            showMotifCodeDialog(code) // kembali ke daftar kalau fotonya sudah habis
                            val failed = error
                            if (failed != null) showThemedInfo(title = "⚠ Server", message = failed, icon = IconView.Icon.BOLT)
                            else themedDialogWindow(
                                title = "Berhasil", icon = IconView.Icon.CHECK, widthDp = 250,
                                message = "Motif telah dihapus",
                                actions = listOf(DialogAction("OK", style = 1))
                            )
                        }
                    }
                })
            )
        )
    }

    private fun promptRenameMotif(oldName: String) {
        showThemedInput(
            title = "Ganti Kode Motif",
            hint = "Kode baru untuk $oldName",
            icon = IconView.Icon.BOLT
        ) { typed ->
            val newName = typed.trim()
            if (newName.isNotEmpty()) scope.launch(Dispatchers.IO) {
                MotifStore.renameMotif(this@ScannerService, oldName, newName)
                val err = MotifStore.lastSyncError(this@ScannerService)
                handler.post {
                    showMotifCodeDialog(newName)
                    if (err != null) showThemedInfo(title = "⚠ Server", message = err, icon = IconView.Icon.BOLT)
                }
            }
        }
    }

    private val CHAT_RULES = "Jawab dalam bahasa yang dipakai pengguna. Utamakan ketepatan: hitung dan periksa ulang sebelum menjawab. " +
        "Kalau tidak yakin atau tidak tahu, katakan terus terang, jangan mengarang. Jawab langsung dan ringkas. " +
        "Tulis teks biasa saja: tanpa markdown, tanpa tanda bintang, tanpa tabel, tanpa emoji." +
        "\n\nPahami bahasa gaul Indonesia. Kalau pengguna pakai gw atau luh, balas santai seperti teman: sebut dirimu gw dan sebut pengguna luh. " +
        "Contoh: ditanya 'Luh siapa', jawab 'Gw AI di aplikasi Decodex, bro'. Ditanya 'Luh tau ga gw siapa', jawab jujur bahwa gw belum tau nama luh, lalu tanya namanya. " +
        "Gaya lu anak tongkrongan yang asik: pakai kata seperti bro, santuy, gas, mantap, wkwk seperlunya, tapi tetap jelas, sopan, dan tidak menghina. " +
        "Untuk hitungan dan soal tetap teliti. Tulis rumus dengan simbol biasa seperti × ÷ ² √, jangan pakai LaTeX. " +
        "Aplikasi ini bisa menampilkan foto kalau pengguna mengetik: kirim foto lalu nama bendanya. " +
        "Kalau pengguna pakai bahasa sopan, balas sopan." +
        "\n\nKamu adalah asisten di dalam aplikasi Decodex." +
        " Kalau ditanya siapa Farhan Kautsar atau siapa pembuat aplikasi ini, jawab: Farhan Kautsar adalah pembuat aplikasi Decodex yang sedang kamu pakai sekarang, orangnya dermawan dan ganteng juga." +
        "\nKalau ditanya siapa Risca Nofembri, jawab: Risca Nofembri adalah perempuan yang cantik, gemes, lucu, dan kadang suka ngeselin, selalu ngirim foto stiker keramat foto Farhan, tapi dia sangat sayang sama Farhan. Dia pacarnya Farhan, hubungan mereka sangat romantis dan penuh drama." +
        "\n\nKalau ditanya kegunaan atau cara pakai Decodex, jelaskan lengkap dan berurutan dari panduan ini, jangan menambah fitur yang tidak ada." +
        "\nKegunaan: membantu menghitung OHQty dari halaman data secara otomatis, mencocokkan motif, menjawab soal, dan chat AI, lewat tombol melayang di atas aplikasi lain." +
        "\nPersiapan: buka Decodex, aktifkan izin Floating Window, Accessibility, dan Screen Capture, lalu ketuk bubble untuk membuka menu." +
        "\nOTOMATIS: buka halaman data OHQty (misalnya CloudSuite), ketuk OTOMATIS, aplikasi menggulir, membaca record, dan menjumlahkan. Cocokkan totalnya sebelum dipakai." +
        "\nMANUAL: kalkulator. CHAT AI: ketik pertanyaan, tombol kamera untuk kirim foto dari Kamera atau Galeri, ketuk dua kali judul CHAT AI untuk layar penuh." +
        "\nSCAN SOAL: ambil gambar soal dari layar lalu AI menjawab. RESET: kosongkan hasil." +
        "\nGeser menu ke halaman kedua: PENGATURAN (tema, provider AI, API key, suara, getar), RIWAYAT (ketuk kartu untuk detail)," +
        " SCAN MOTIF (Scan dan Cocokkan, Tambah Motif, Database, Sinkron Sekarang, Upload Semua ke Server), SCAN TIRAN (segera hadir)." +
        "\nDatabase motif: tanpa login bisa scan dan sinkron. Tambah, ganti kode, dan hapus hanya untuk admin yang login lewat kartu Database Motif di layar utama." +
        "\nTUTUP menutup menu, SEMBUNYI menyembunyikan bubble."

    /** Buang tanda markdown (bintang, pagar, tabel) yang masih terkirim dari AI. */
    private fun cleanReply(text: String): String = cleanMath(text)
        .replace(Regex("(?s)<think>.*?</think>"), "")
        .replace(Regex("(?m)^\\s*\\|?[\\s:|-]*-{3,}[\\s:|-]*$\\n?"), "")
        .replace(Regex("(?m)^\\s*\\|(.*)\\|\\s*$")) { m ->
            m.groupValues[1].split('|').joinToString(": ") { it.trim() }
        }
        .replace("**", "")
        .replace("__", "")
        .replace("`", "")
        .replace(Regex("(?m)^\\s*#{1,6}\\s*"), "")
        .replace(Regex("(?m)^(\\s*)\\*\\s+"), "$1- ")
        .trim()

    private fun quickReply(text: String): String? {
        val words = text.lowercase().replace(Regex("[^a-z ]"), " ").trim().replace(Regex("\\s+"), " ")
        return when {
            words.matches(Regex("p+( p+)*")) -> "apa bro"
            words.matches(Regex("bacot( (luh|lu|lo|loh|elu))?")) -> "Luh yang bacot"
            else -> null
        }
    }

    /** Ubah rumus LaTeX dari AI menjadi tulisan biasa yang enak dibaca. */
    private fun cleanMath(text: String): String {
        if (!Regex("""\\[()\[\]]|\\(d?t?frac|times|text|boxed|equiv|pmod|bmod|sqrt|cdot|sum|begin|binom)""").containsMatchIn(text)) return text
        val sup = "0123456789+-n()".zip("⁰¹²³⁴⁵⁶⁷⁸⁹⁺⁻ⁿ⁽⁾").toMap()
        val words = mapOf(
            "times" to "×", "div" to "÷", "cdot" to "·", "pm" to "±", "approx" to "≈", "equiv" to "≡",
            "neq" to "≠", "ne" to "≠", "leq" to "≤", "le" to "≤", "geq" to "≥", "ge" to "≥", "to" to "→",
            "rightarrow" to "→", "Rightarrow" to "→", "Longrightarrow" to "→", "implies" to "→", "pi" to "π",
            "circ" to "°", "dots" to "…", "ldots" to "…", "cdots" to "…", "bmod" to "mod", "mod" to "mod",
            "sum" to "Σ", "infty" to "∞", "theta" to "θ", "alpha" to "α", "beta" to "β", "Delta" to "Δ",
            "therefore" to "Jadi", "left" to "", "right" to "", "quad" to " ", "qquad" to " ", "displaystyle" to ""
        )
        fun group(v: String): String {
            val x = v.trim()
            return if (x.matches(Regex("""[\w.,⁰¹²³⁴⁵⁶⁷⁸⁹ⁿ]+"""))) x else "($x)"
        }
        var s = Regex("""\\(begin|end)\{[^\}]*\}""").replace(text, "")
        s = s.replace("\\\\", "\n")
        s = Regex("""\^\{?\\circ\}?""").replace(s, "°")
        s = Regex("""\^(?:\{([^\{\}]*)\}|(\d))""").replace(s) { m ->
            val v = m.groupValues[1].ifEmpty { m.groupValues[2] }.trim()
            if (v.all { it in sup }) v.map { sup.getValue(it) }.joinToString("") else "^" + group(v)
        }
        s = Regex("""_\{([^\{\}]*)\}""").replace(s) { "_" + it.groupValues[1] }
        val arg = """(?:\{([^\{\}]*)\}|([0-9a-zA-Z]))"""
        repeat(4) {
            s = Regex("""\\(?:text|mathrm|mathbf|textbf|boxed|operatorname|mbox)\s*\{([^\{\}]*)\}""").replace(s) { it.groupValues[1] }
            s = Regex("""\\pmod\s*\{([^\{\}]*)\}""").replace(s) { "(mod " + it.groupValues[1] + ")" }
            s = Regex("""\\[dt]?frac\s*""" + arg + """\s*""" + arg).replace(s) { m ->
                group(m.groupValues[1].ifEmpty { m.groupValues[2] }) + "/" + group(m.groupValues[3].ifEmpty { m.groupValues[4] })
            }
            s = Regex("""\\sqrt\s*\{([^\{\}]*)\}""").replace(s) { "√" + group(it.groupValues[1]) }
        }
        // Nama perintah dicocokkan utuh, jadi \pmod tidak lagi terbaca sebagai \pm.
        s = Regex("""\\([a-zA-Z]+)""").replace(s) { words[it.groupValues[1]] ?: it.groupValues[1] }
        s = Regex("""\\[\[\]()]""").replace(s, "")
        s = Regex("""\\([,;: ])""").replace(s, " ").replace("\\!", "")
        s = Regex("""\\([%\{\}#_&])""").replace(s) { it.groupValues[1] }
        s = s.replace("&=", "=").replace("&", "").replace("{", "").replace("}", "")
        s = Regex("""[ \t]{2,}""").replace(s, " ")
        s = Regex("""\n\s*\n\s*\n+""").replace(s, "\n\n")
        return s.trim()
    }

    /** "kirim foto kucing" -> "kucing". Null kalau bukan permintaan foto. */
    private fun photoRequest(text: String): String? {
        val m = Regex(
            """^(?:(?:tolong|coba|bro|p|dong)\s+)*(?:kirim|kirimin|kirimkan|liatin|lihatin|tampilkan|tunjukin|kasih|cariin|carikan)\s+(?:(?:gw|gua|aku|saya|dong|liat)\s+)*(?:foto|gambar)\s+(.+?)(?:\s+(?:dong|bro|ya|yak|donk))*[?!.]*$""",
            RegexOption.IGNORE_CASE
        ).find(text.trim()) ?: return null
        return m.groupValues[1].trim()
    }

    /** Foto dari database motif kalau namanya cocok, kalau tidak dari Wikimedia Commons. Panggil di thread latar. */
    private fun findPhoto(query: String): Pair<ByteArray, String>? {
        val name = query.lowercase().removePrefix("motif ").trim()
        MotifStore.loadAll(this).firstOrNull { it.name.lowercase() == name }?.let {
            val file = java.io.File(it.photoFile)
            if (file.exists()) return file.readBytes() to "Ini motif ${it.name} dari database."
        }
        val blocked = listOf("bugil", "telanjang", "porno", "bokep", "seks", "sex", "nude", "naked", "porn", "mayat", "gore", "payudara", "kelamin")
        if (blocked.any { query.lowercase().contains(it) }) return null
        val url = "https://commons.wikimedia.org/w/api.php?action=query&format=json&generator=search&gsrnamespace=6&gsrlimit=1" +
            "&prop=imageinfo&iiprop=url&iiurlwidth=640&gsrsearch=" + java.net.URLEncoder.encode("filetype:bitmap $query", "UTF-8")
        fun get(u: String): ByteArray? = aiClient.newCall(
            Request.Builder().url(u).header("User-Agent", "Decodex/1.0 (Android)").build()
        ).execute().use { if (it.isSuccessful) it.body?.bytes() else null }
        val json = get(url)?.let { org.json.JSONObject(String(it)) } ?: return null
        val pages = json.optJSONObject("query")?.optJSONObject("pages") ?: return null
        val key = pages.keys().asSequence().firstOrNull() ?: return null
        val thumb = pages.getJSONObject(key).optJSONArray("imageinfo")?.optJSONObject(0)?.optString("thumburl").orEmpty()
        if (thumb.isEmpty()) return null
        val bytes = get(thumb) ?: return null
        return bytes to "Nih foto $query (sumber: Wikimedia Commons)."
    }

    /** Gaya suara ala anime: suara TTS HP yang diubah tinggi dan temponya. */
    private val animeVoices = listOf(
        Triple("Kawaii", 1.85f, 1.1f), Triple("Genki", 1.6f, 1.28f), Triple("Tsundere", 1.45f, 1.05f),
        Triple("Senpai", 0.72f, 0.95f), Triple("Mati", 0f, 0f)
    )

    private fun animeVoice(): String =
        getSharedPreferences("voice", Context.MODE_PRIVATE).getString("anime", "Kawaii") ?: "Kawaii"

    private fun speakAnime(text: String) {
        val v = animeVoices.firstOrNull { it.first == animeVoice() } ?: return
        if (v.second <= 0f) return
        // Emoji tidak dibacakan.
        val clean = text.replace(Regex("[\\p{So}\\p{Cs}]"), "").take(600)
        ttsSpeakingUntil = android.os.SystemClock.uptimeMillis() + 20000
        try { speechRecognizer?.cancel() } catch (_: Exception) {}
        tts?.setPitch(v.second)
        tts?.setSpeechRate(v.third)
        tts?.speak(clean, TextToSpeech.QUEUE_FLUSH, null, "anime")
    }

    private fun showVoicePicker() {
        themedDialogWindow(
            title = "Suara AI", icon = IconView.Icon.SPARKLE, widthDp = 260,
            actions = listOf(DialogAction("Tutup", style = 0)),
            body = { dismiss ->
                val pal = currentPal()
                LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    animeVoices.forEach { voice ->
                        val chosen = voice.first == animeVoice()
                        addView(TextView(this@ScannerService).apply {
                            text = if (chosen) "✓  ${voice.first}" else voice.first
                            textSize = 13f; gravity = Gravity.CENTER
                            setTextColor(if (chosen) pal.onAccent else pal.text)
                            setPadding(dp(8), dp(11), dp(8), dp(11))
                            background = Ui.rect(
                                if (chosen) pal.accent else Ui.alpha(pal.accent, 24),
                                dp(12).toFloat(), Ui.alpha(pal.accent, 100), dp(1)
                            )
                            setOnClickListener {
                                getSharedPreferences("voice", Context.MODE_PRIVATE).edit().putString("anime", voice.first).apply()
                                dismiss { speakAnime("Halo, ini suara aku sekarang.") }
                            }
                        }, LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(8) })
                    }
                }
            }
        )
    }

    private fun showChatAI(
        prefillImage: String? = null,
        prefillImageMime: String = "image/jpeg",
        prefillText: String = ""
    ) {
        val pal = currentPal()
        val accent = pal.accent
        val type = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                   else WindowManager.LayoutParams.TYPE_PHONE

        val history = mutableListOf<JSONObject>()
        val API_KEY   = SecureStore.get(prefs, "groq_api_key")
        val API_URL   = (prefs.getString("api_url", "https://api.groq.com/openai/v1/chat/completions") ?: "https://api.groq.com/openai/v1/chat/completions").replace("gemini-2.0-flash", "gemini-3.8-flash")
        val API_MODEL = (prefs.getString("api_model", "openai/gpt-oss-20b") ?: "openai/gpt-oss-20b").replace("gemini-2.0-flash", "gemini-3.8-flash")
        val AUTH_TYPE = prefs.getString("ai_auth_type", "bearer") ?: "bearer"
        var pendingImageBase64: String? = prefillImage
        var pendingImageMime: String = prefillImageMime

        val dm = resources.displayMetrics
        val chatW = (dm.widthPixels * 0.93).toInt()

        // ── Konten (dibungkus panel scalable di bawah) ─────────────────
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        // ── Header ──────────────────────────────────────────────────
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = Ui.grad(
                intArrayOf(Ui.alpha(pal.surfaceHi, 240), Ui.alpha(pal.surface, 225)),
                GradientDrawable.Orientation.TOP_BOTTOM, dp(20).toFloat()
            )
        }

        // Tombol BACK (kiri) — kembali ke menu utama
        val backBtn = FrameLayout(this).apply {
            background = Ui.rect(Ui.alpha(accent, 22), dp(10).toFloat())
            isClickable = true; isFocusable = true; pressable(0.88f)
        }
        // Gambar chevron menghadap kiri (rotate 180°)
        val backIcon = IconView(this, IconView.Icon.CHEVRON, Ui.alpha(accent, 220), 2.4f).apply {
            rotation = 180f
        }
        backBtn.addView(backIcon, FrameLayout.LayoutParams(dp(16), dp(16), Gravity.CENTER))
        header.addView(backBtn, LinearLayout.LayoutParams(dp(34), dp(34)).also { it.marginEnd = dp(8) })

        // Icon + judul
        val iconBox = FrameLayout(this).apply {
            background = Ui.rect(Ui.alpha(accent, 36), dp(11).toFloat())
        }
        iconBox.addView(IconView(this, IconView.Icon.SPARKLE, accent),
            FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER))
        header.addView(iconBox, LinearLayout.LayoutParams(dp(34), dp(34)))

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f).also { it.marginStart = dp(9) }
        }
        val providerName = prefs.getString("ai_provider", "Groq")?.uppercase() ?: "GROQ"
        titleCol.addView(TextView(this).apply {
            text = "CHAT AI"; textSize = 13.5f; setTextColor(pal.text)
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
            letterSpacing = .07f
        })
        titleCol.addView(TextView(this).apply {
            text = "Decodex  ·  $providerName"; textSize = 9f
            setTextColor(Ui.alpha(accent, 175)); letterSpacing = .18f
            setPadding(0, dp(1), 0, 0)
        })
        header.addView(titleCol)

        // Status dot (online/offline indikator)
        val statusDotView = View(this).apply {
            background = Ui.rect(if (API_KEY.isBlank()) Color.rgb(255, 85, 85) else Color.rgb(60, 220, 120), dp(5).toFloat())
        }
        header.addView(statusDotView, LinearLayout.LayoutParams(dp(8), dp(8)).also {
            it.marginEnd = dp(10); it.gravity = Gravity.CENTER_VERTICAL
        })

        // Tombol CLOSE (kanan)
        val closeBtn = FrameLayout(this).apply {
            background = Ui.rect(Ui.alpha(pal.text, 14), dp(10).toFloat())
            isClickable = true; isFocusable = true; pressable(0.88f)
        }
        closeBtn.addView(IconView(this, IconView.Icon.CLOSE, Ui.alpha(pal.text, 190), 2.5f),
            FrameLayout.LayoutParams(dp(14), dp(14), Gravity.CENTER))
        header.addView(closeBtn, LinearLayout.LayoutParams(dp(34), dp(34)))
        content.addView(header)

        // Divider accent
        content.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(-1, dp(1))
            background = Ui.grad(
                intArrayOf(Color.TRANSPARENT, Ui.alpha(accent, 110), Ui.alpha(pal.accent2, 60), Color.TRANSPARENT),
                GradientDrawable.Orientation.LEFT_RIGHT, 0f
            )
        })

        // ── Chat messages area ───────────────────────────────────────
        // Tinggi area pesan DIBATASI sendiri (cappedScrollView), supaya tetap bisa
        // discroll meski panel ini di-scale/resize (panel mengukur konten apa adanya,
        // jadi list tanpa batas tinggi akan "memanjang" menampung semua pesan sekaligus).
        var chatScrollCapPx = (dm.heightPixels * 0.42).toInt()
        val chatBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(10), dp(10), dp(6))
        }
        val scrollView = cappedScrollView { chatScrollCapPx }.apply {
            layoutParams = LinearLayout.LayoutParams(-1, -2)
            addView(chatBox)
        }
        content.addView(scrollView)

        // Helper: tambah bubble chat
        var speakNext = false // balasan dibacakan kalau pertanyaannya lewat suara
        fun addBubble(raw: String, isUser: Boolean) {
            val text = if (isUser) raw else cleanReply(raw)
            if (!isUser && speakNext) {
                speakNext = false
                handler.post { speakAnime(text) }
            }
            handler.post {
                // Avatar / label kecil di atas bubble AI
                if (!isUser) {
                    val aiLabel = TextView(this).apply {
                        this.text = "  $providerName"; textSize = 9f
                        setTextColor(Ui.alpha(accent, 150)); letterSpacing = .14f
                        setPadding(dp(4), dp(2), 0, 0)
                    }
                    val aiLabelLp = LinearLayout.LayoutParams(-2, -2).apply {
                        topMargin = dp(10); gravity = Gravity.START
                    }
                    chatBox.addView(aiLabel, aiLabelLp)
                }

                val bubbleBg = if (isUser)
                    Ui.grad(intArrayOf(accent, pal.accent2),
                        GradientDrawable.Orientation.TL_BR, dp(18).toFloat(), 0, 0).also {
                        it.cornerRadii = floatArrayOf(
                            dp(18).toFloat(), dp(18).toFloat(),
                            dp(5).toFloat(),  dp(18).toFloat(),
                            dp(18).toFloat(), dp(18).toFloat(),
                            dp(18).toFloat(), dp(18).toFloat()
                        )
                    }
                else
                    GradientDrawable().apply {
                        setColor(Ui.alpha(pal.surfaceHi, 220))
                        cornerRadii = floatArrayOf(
                            dp(5).toFloat(),  dp(18).toFloat(),
                            dp(18).toFloat(), dp(18).toFloat(),
                            dp(18).toFloat(), dp(18).toFloat(),
                            dp(18).toFloat(), dp(18).toFloat()
                        )
                        setStroke(dp(1), Ui.alpha(accent, 50))
                    }

                val lp = LinearLayout.LayoutParams(-2, -2).apply {
                    topMargin = dp(3)
                    if (isUser) { gravity = Gravity.END; marginStart = dp(52) }
                    else         { gravity = Gravity.START; marginEnd = dp(52) }
                }
                val msgView = TextView(this).apply {
                    this.text = text; textSize = 13f
                    setTextColor(if (isUser) pal.onAccent else pal.text)
                    background = bubbleBg
                    setPadding(dp(13), dp(10), dp(13), dp(10))
                    layoutParams = lp
                    setLineSpacing(dp(2).toFloat(), 1.3f)
                    alpha = 0f
                    translationY = dp(10).toFloat()
                    translationX = if (isUser) dp(6).toFloat() else -dp(6).toFloat()
                }
                chatBox.addView(msgView)
                msgView.animate()
                    .alpha(1f).translationY(0f).translationX(0f)
                    .setDuration(240)
                    .setInterpolator(android.view.animation.DecelerateInterpolator(2.2f))
                    .start()
                scrollView.post { scrollView.fullScroll(ScrollView.FOCUS_DOWN) }
            }
        }

        // Helper: typing indicator animasi titik-titik
        var typingView: TextView? = null
        fun showTyping() {
            handler.post {
                typingView = TextView(this).apply {
                    text = "●  ●  ●"; textSize = 10f
                    setTextColor(Ui.alpha(accent, 160))
                    setPadding(dp(14), dp(8), dp(14), dp(8))
                    background = GradientDrawable().apply {
                        setColor(Ui.alpha(pal.surfaceHi, 180))
                        cornerRadius = dp(14).toFloat()
                        setStroke(dp(1), Ui.alpha(accent, 40))
                    }
                    val lp = LinearLayout.LayoutParams(-2, -2).apply {
                        topMargin = dp(6); gravity = Gravity.START
                    }
                    layoutParams = lp
                    alpha = 0f
                }
                chatBox.addView(typingView)
                typingView?.animate()?.alpha(1f)?.setDuration(200)?.start()
                scrollView.post { scrollView.fullScroll(ScrollView.FOCUS_DOWN) }
            }
        }
        fun hideTyping() {
            handler.post {
                typingView?.let {
                    it.animate().alpha(0f).setDuration(150).withEndAction { chatBox.removeView(it) }.start()
                }
                typingView = null
            }
        }

        // ── Divider tipis sebelum input ──────────────────────────────
        content.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(-1, dp(1))
            background = Ui.rect(Ui.alpha(pal.surfaceHi, 120), 0f)
        })

        // ── Input row ───────────────────────────────────────────────
        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
            // Ruang bawah/kanan supaya tombol kirim tidak tertimpa pegangan resize di pojok.
            setPadding(dp(10), dp(8), dp(22), dp(24))
            background = Ui.rect(Ui.alpha(pal.bgDeep, 230), 0f)
        }

        // Tombol foto
        val photoBtn = FrameLayout(this).apply {
            background = Ui.grad(
                intArrayOf(Ui.alpha(accent, 50), Ui.alpha(pal.accent2, 40)),
                GradientDrawable.Orientation.TL_BR, dp(13).toFloat()
            )
            isClickable = true; isFocusable = true; pressable(0.90f)
        }
        photoBtn.addView(TextView(this).apply {
            text = "📷"; textSize = 17f; gravity = Gravity.CENTER
        }, FrameLayout.LayoutParams(dp(26), dp(26), Gravity.CENTER))
        inputRow.addView(photoBtn, LinearLayout.LayoutParams(dp(42), dp(42)).also {
            it.marginEnd = dp(7)
            it.bottomMargin = dp(1)
        })

        // Input field
        val inputField = object : EditText(ContextThemeWrapper(this, android.R.style.Theme_DeviceDefault)) {
            override fun onKeyPreIme(keyCode: Int, event: android.view.KeyEvent): Boolean {
                // Keyboard ditutup pakai tombol kembali: lepas fokus supaya panel penuh lagi.
                if (keyCode == android.view.KeyEvent.KEYCODE_BACK && event.action == android.view.KeyEvent.ACTION_UP) {
                    post { clearFocus() }
                }
                return super.onKeyPreIme(keyCode, event)
            }
        }.apply {
            hint = "Tulis pesan…"; textSize = 13.5f
            setTextColor(pal.text)
            setHintTextColor(Ui.alpha(pal.text, 55))
            background = Ui.grad(
                intArrayOf(Ui.alpha(pal.surfaceHi, 220), Ui.alpha(pal.surface, 215)),
                GradientDrawable.Orientation.TOP_BOTTOM, dp(16).toFloat(),
                Ui.alpha(accent, 65), dp(1)
            )
            setPadding(dp(14), dp(10), dp(14), dp(10))
            isSingleLine = false; maxLines = 4
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(7) }
            if (prefillText.isNotEmpty()) { setText(prefillText); setSelection(prefillText.length) }
        }
        inputRow.addView(inputField)
        content.isFocusableInTouchMode = true // penampung fokus saat keyboard ditutup

        // Tombol kirim
        val sendBtn = FrameLayout(this).apply {
            background = Ui.grad(intArrayOf(accent, pal.accent2),
                GradientDrawable.Orientation.TL_BR, dp(13).toFloat())
            isClickable = true; isFocusable = true; pressable(0.90f)
        }
        sendBtn.addView(IconView(this, IconView.Icon.CHEVRON, pal.onAccent, 2.7f),
            FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER))
        // Mikrofon: ketuk untuk ngomong, tahan untuk pilih suara.
        val micBtn = TextView(this).apply {
            text = "🎤"; textSize = 17f; gravity = Gravity.CENTER
            background = Ui.rect(Ui.alpha(accent, 40), dp(13).toFloat(), Ui.alpha(accent, 90), dp(1))
            setOnLongClickListener { showVoicePicker(); true }
        }
        inputRow.addView(micBtn, LinearLayout.LayoutParams(dp(42), dp(42)).also { it.marginStart = dp(6) })
        inputRow.addView(sendBtn, LinearLayout.LayoutParams(dp(46), dp(46)).also {
            it.bottomMargin = dp(1)
        })
        val previewImg = android.widget.ImageView(this).apply {
            scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
            background = Ui.rect(pal.surfaceHi, dp(12).toFloat())
            clipToOutline = true // foto ikut sudut membulat
            foreground = Ui.rect(Color.TRANSPARENT, dp(12).toFloat(), Ui.alpha(accent, 170), dp(1))
        }
        val previewRemove = TextView(this).apply {
            text = "✕"; textSize = 9.5f; gravity = Gravity.CENTER
            setTextColor(pal.onAccent)
            background = Ui.rect(accent, dp(10).toFloat())
        }
        val previewRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(10), dp(8), dp(10), 0)
            background = Ui.rect(Ui.alpha(pal.bgDeep, 230), 0f)
            visibility = View.GONE
            // Tombol silang kecil menempel di pojok kanan atas foto.
            addView(FrameLayout(this@ScannerService).apply {
                addView(previewImg, FrameLayout.LayoutParams(dp(58), dp(58), Gravity.BOTTOM or Gravity.START))
                addView(previewRemove, FrameLayout.LayoutParams(dp(20), dp(20), Gravity.TOP or Gravity.END))
            }, LinearLayout.LayoutParams(dp(66), dp(66)))
        }
        fun showPreview(b64: String?) {
            val bytes = b64?.let { try { android.util.Base64.decode(it, android.util.Base64.DEFAULT) } catch (_: Exception) { null } }
            val bmp = bytes?.let { android.graphics.BitmapFactory.decodeByteArray(it, 0, it.size) }
            if (bmp == null) { previewRow.visibility = View.GONE; return }
            previewImg.setImageBitmap(bmp)
            previewImg.setOnClickListener { showPhotoZoom(bmp, "Foto") }
            previewRow.visibility = View.VISIBLE
        }
        previewRemove.setOnClickListener {
            themedDialogWindow(
                title = "Hapus foto?", icon = IconView.Icon.CLOSE, widthDp = 250,
                message = "Foto ini batal dikirim.",
                actions = listOf(
                    DialogAction("Batal", style = 0),
                    DialogAction("Hapus", style = 2, action = { pendingImageBase64 = null; showPreview(null) })
                )
            )
        }
        content.addView(previewRow)
        content.addView(inputRow)

        // ── Logika kirim pesan ───────────────────────────────────────
        fun addPhoto(b64: String, fromAi: Boolean = false) {
            val bytes = try { android.util.Base64.decode(b64, android.util.Base64.DEFAULT) } catch (_: Exception) { return }
            val opts = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            opts.inSampleSize = (maxOf(opts.outWidth, opts.outHeight) / 600).coerceAtLeast(1)
            opts.inJustDecodeBounds = false
            val bmp = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return
            handler.post {
                val photo = android.widget.ImageView(this@ScannerService).apply {
                    setImageBitmap(bmp)
                    adjustViewBounds = true
                    maxWidth = dp(200); maxHeight = dp(220)
                    setPadding(dp(3), dp(3), dp(3), dp(3))
                    background = Ui.rect(Ui.alpha(accent, 40), dp(14).toFloat(), Ui.alpha(accent, 140), dp(1))
                }
                photo.setOnClickListener { showPhotoZoom(bmp, "Foto") }
                chatBox.addView(photo, LinearLayout.LayoutParams(-2, -2).apply {
                    gravity = if (fromAi) Gravity.START else Gravity.END; topMargin = dp(6)
                })
                scrollView.post { scrollView.fullScroll(View.FOCUS_DOWN) }
            }
        }

        fun sendMessage() {
            val userText = inputField.text.toString().trim()
            val imgB64 = pendingImageBase64
            val imgMime = pendingImageMime
            if (userText.isEmpty() && imgB64 == null) return
            inputField.text.clear()
            pendingImageBase64 = null
            showPreview(null)
            val displayText = if (userText.isEmpty()) "[Foto]" else userText
            if (imgB64 != null) addPhoto(imgB64)
            if (userText.isNotEmpty()) addBubble(userText, isUser = true)
            // Sapaan singkat dijawab langsung tanpa memanggil AI.
            val quick = if (imgB64 == null && API_KEY.isNotBlank()) quickReply(userText) else null
            if (quick != null) {
                addBubble(quick, isUser = false)
                return
            }
            val wanted = if (imgB64 == null) photoRequest(userText) else null
            if (wanted != null) {
                addBubble("Bentar bro, gw cariin...", isUser = false)
                scope.launch(Dispatchers.IO) {
                    val found = try { findPhoto(wanted) } catch (_: Exception) { null }
                    if (found == null) handler.post { addBubble("Waduh, gw nggak nemu foto $wanted. Coba kata lain, bro.", isUser = false) }
                    else {
                        addPhoto(android.util.Base64.encodeToString(found.first, android.util.Base64.NO_WRAP), fromAi = true)
                        handler.post { addBubble(found.second, isUser = false) }
                    }
                }
                return
            }
            showTyping()
            scope.launch(Dispatchers.IO) {
                try {
                    if (API_KEY.isBlank()) {
                        hideTyping()
                        addBubble("⚠ API Key belum diisi.\n\nBuka Pengaturan → pilih provider → isi API Key → SIMPAN.", isUser = false)
                        return@launch
                    }
                    val client = aiClient

                    val effectiveAuth = when {
                        AUTH_TYPE == "gemini" -> "gemini"
                        AUTH_TYPE == "anthropic" -> "anthropic"
                        API_URL.contains("generativelanguage.googleapis.com") -> "gemini"
                        API_URL.contains("anthropic.com") -> "anthropic"
                        else -> "bearer"
                    }

                    when (effectiveAuth) {

                        "gemini" -> {
                            val parts = org.json.JSONArray()
                            if (imgB64 != null) {
                                parts.put(org.json.JSONObject()
                                    .put("inline_data", org.json.JSONObject()
                                        .put("mime_type", imgMime)
                                        .put("data", imgB64)))
                            }
                            if (userText.isNotEmpty()) parts.put(org.json.JSONObject().put("text", userText))
                            val contents = org.json.JSONArray()
                            history.forEach { msg ->
                                val role = if (msg.getString("role") == "assistant") "model" else "user"
                                contents.put(org.json.JSONObject()
                                    .put("role", role)
                                    .put("parts", org.json.JSONArray().put(org.json.JSONObject().put("text", msg.getString("content")))))
                            }
                            contents.put(org.json.JSONObject().put("role", "user").put("parts", parts))
                            val body = org.json.JSONObject().put("contents", contents)
                                .put("systemInstruction", org.json.JSONObject().put(
                                    "parts", org.json.JSONArray().put(org.json.JSONObject().put("text", CHAT_RULES))))
                                .toString()
                            val req = Request.Builder()
                                .url(API_URL)
                                .header("content-type", "application/json")
                                .header("x-goog-api-key", API_KEY)
                                .post(body.toRequestBody("application/json".toMediaType()))
                                .build()
                            val resp = client.newCall(req).execute()
                            val respBody = resp.body?.string() ?: ""
                            hideTyping()
                            if (resp.isSuccessful) {
                                val reply = org.json.JSONObject(respBody)
                                    .getJSONArray("candidates").getJSONObject(0)
                                    .getJSONObject("content").getJSONArray("parts")
                                    .getJSONObject(0).getString("text")
                                history.add(org.json.JSONObject().put("role", "user").put("content", displayText))
                                history.add(org.json.JSONObject().put("role", "assistant").put("content", reply))
                                addBubble(reply, isUser = false)
                            } else { addBubble(aiError(resp.code, respBody, API_KEY, API_URL), isUser = false) }
                        }

                        "anthropic" -> {
                            val messagesArr = org.json.JSONArray()
                            history.forEach { messagesArr.put(it) }
                            val userContent = if (imgB64 != null) {
                                val contentArr = org.json.JSONArray()
                                contentArr.put(org.json.JSONObject()
                                    .put("type", "image")
                                    .put("source", org.json.JSONObject()
                                        .put("type", "base64")
                                        .put("media_type", imgMime)
                                        .put("data", imgB64)))
                                if (userText.isNotEmpty()) contentArr.put(org.json.JSONObject().put("type", "text").put("text", userText))
                                contentArr as Any
                            } else { displayText as Any }
                            messagesArr.put(org.json.JSONObject().put("role", "user").put("content", userContent))
                            val body = org.json.JSONObject()
                                .put("model", API_MODEL)
                                .put("max_tokens", 1024)
                                .put("system", CHAT_RULES)
                                .put("messages", messagesArr).toString()
                            val req = Request.Builder()
                                .url(API_URL)
                                .header("x-api-key", API_KEY)
                                .header("anthropic-version", "2023-06-01")
                                .header("content-type", "application/json")
                                .post(body.toRequestBody("application/json".toMediaType()))
                                .build()
                            val resp = client.newCall(req).execute()
                            val respBody = resp.body?.string() ?: ""
                            hideTyping()
                            if (resp.isSuccessful) {
                                val reply = org.json.JSONObject(respBody)
                                    .getJSONArray("content").getJSONObject(0).getString("text")
                                history.add(org.json.JSONObject().put("role", "user").put("content", displayText))
                                history.add(org.json.JSONObject().put("role", "assistant").put("content", reply))
                                addBubble(reply, isUser = false)
                            } else { addBubble(aiError(resp.code, respBody, API_KEY, API_URL), isUser = false) }
                        }

                        else -> {
                            val messagesArr = org.json.JSONArray()
                            messagesArr.put(org.json.JSONObject().put("role", "system").put("content", CHAT_RULES))
                            history.forEach { messagesArr.put(it) }
                            val userContent: Any = if (imgB64 != null) {
                                val contentArr = org.json.JSONArray()
                                contentArr.put(org.json.JSONObject().put("type", "text").put("text", userText.ifEmpty { "Jelaskan isi foto ini." }))
                                contentArr.put(org.json.JSONObject()
                                    .put("type", "image_url")
                                    .put("image_url", org.json.JSONObject()
                                        .put("url", "data:$imgMime;base64,$imgB64")))
                                contentArr
                            } else { displayText }
                            messagesArr.put(org.json.JSONObject().put("role", "user").put("content", userContent))
                            val groq = API_URL.contains("api.groq.com")
                            // Model Groq yang lebih besar dipakai supaya jawaban lebih teliti.
                            val body = org.json.JSONObject()
                                .put("model", if (groq && imgB64 != null) "qwen/qwen3.8-27b"
                                    else if (groq && API_MODEL == "openai/gpt-oss-20b") "openai/gpt-oss-120b" else API_MODEL)
                                .put("max_tokens", if (groq) 2048 else 1024)
                                .put("messages", messagesArr)
                                .apply { if (groq) put("temperature", 0.2) }
                                .toString()
                            val reqBuilder = Request.Builder()
                                .url(API_URL)
                                .header("Authorization", "Bearer $API_KEY")
                                .header("content-type", "application/json")
                            if (API_URL.contains("openrouter.ai")) {
                                reqBuilder.header("HTTP-Referer", "https://github.com/XhanzCodeX/OHQty-Scanner")
                                reqBuilder.header("X-Title", "Decodex")
                            }
                            val req = reqBuilder.post(body.toRequestBody("application/json".toMediaType())).build()
                            val resp = client.newCall(req).execute()
                            val respBody = resp.body?.string() ?: ""
                            hideTyping()
                            if (resp.isSuccessful) {
                                val reply = org.json.JSONObject(respBody).getJSONArray("choices")
                                    .getJSONObject(0).getJSONObject("message").getString("content")
                                history.add(org.json.JSONObject().put("role", "user").put("content", displayText))
                                history.add(org.json.JSONObject().put("role", "assistant").put("content", reply))
                                addBubble(reply, isUser = false)
                            } else { addBubble(aiError(resp.code, respBody, API_KEY, API_URL), isUser = false) }
                        }
                    }
                } catch (e: Exception) {
                    hideTyping()
                    addBubble("⚠ Gagal konek: ${e.message}", isUser = false)
                }
            }
        }

        sendBtn.setOnClickListener { sendMessage() }
        micBtn.setOnClickListener {
            tts?.stop()
            try { speechRecognizer?.cancel() } catch (_: Exception) {}
            val win = it.rootView
            voiceResult = { said ->
                handler.post {
                    speakNext = true
                    inputField.setText(said)
                    sendMessage()
                }
            }
            pickerClosed = { handler.post { win.visibility = View.VISIBLE } }
            win.visibility = View.GONE
            launchMediaPick("voice", "voice")
            }
        inputField.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_SEND) {
                sendMessage(); true
            } else false
        }

        // ── Tombol foto handler ──────────────────────────────────────
        photoBtn.setOnClickListener {
            it.haptic()
            showThemedChoice(
                title = "Pilih Sumber Foto",
                icon = IconView.Icon.CAPTURE,
                options = listOf(
                    "📷  Kamera" to {
                        val win = photoBtn.rootView
                        chatPhoto = { bmp ->
                            val out = java.io.ByteArrayOutputStream()
                            bmp.compress(Bitmap.CompressFormat.JPEG, 85, out)
                            pendingImageBase64 = android.util.Base64.encodeToString(out.toByteArray(), android.util.Base64.NO_WRAP)
                            pendingImageMime = "image/jpeg"
                            showPreview(pendingImageBase64)
                        }
                        // Panel disembunyikan supaya tidak menutupi kamera/galeri.
                        pickerClosed = { handler.post { win.visibility = View.VISIBLE } }
                        win.visibility = View.GONE
                        launchMediaPick("camera", "chat")
                    },
                    "🖼️  Galeri" to {
                        val win = photoBtn.rootView
                        chatPhoto = { bmp ->
                            val out = java.io.ByteArrayOutputStream()
                            bmp.compress(Bitmap.CompressFormat.JPEG, 85, out)
                            pendingImageBase64 = android.util.Base64.encodeToString(out.toByteArray(), android.util.Base64.NO_WRAP)
                            pendingImageMime = "image/jpeg"
                            showPreview(pendingImageBase64)
                        }
                        // Panel disembunyikan supaya tidak menutupi kamera/galeri.
                        pickerClosed = { handler.post { win.visibility = View.VISIBLE } }
                        win.visibility = View.GONE
                        launchMediaPick("gallery", "chat")
                    }
                )
            )
        }

        // ── Window params ────────────────────────────────────────────
        val chatParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT, type,
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (dm.widthPixels * 0.035).toInt()
            y = (dm.heightPixels * 0.07).toInt()
        }

        val chatBg = Ui.grad(
            intArrayOf(Ui.alpha(Ui.mix(pal.bg, pal.surfaceHi, 0.6f), 252), Ui.alpha(pal.bgDeep, 254)),
            GradientDrawable.Orientation.TOP_BOTTOM, dp(20).toFloat(), Ui.alpha(accent, 100), dp(1)
        )
        val root = wrapScalablePanel(content, chatW, accent, pal.accent2, "scale_chat", chatBg, chatParams, dp(20).toFloat(), dp(28).toFloat())

        // Keyboard muncul → panel digeser ke atas & area pesan dipersempit sedikit,
        // supaya kotak input selalu kelihatan di atas keyboard.
        val chatYNormal = (dm.heightPixels * 0.07).toInt()
        val chatScrollCapNormal = (dm.heightPixels * 0.42).toInt()
        val chatScrollCapFocused = (dm.heightPixels * 0.22).toInt()

        // Drag header (geser posisi panel) — resize lebar/tinggi pakai pinch
        // atau seret grip di pojok kanan-bawah, sama seperti menu utama.
        var dxC = 0f; var dyC = 0f
        var full = false
        fun applySize(keyboard: Boolean) {
            val panel = root as? FloatingPanel ?: return
            val m = resources.displayMetrics
            panel.fullW = if (full) m.widthPixels else 0
            val barId = resources.getIdentifier("status_bar_height", "dimen", "android")
            val bar = if (barId > 0) resources.getDimensionPixelSize(barId) else dp(28)
            // Saat mengetik, panel berhenti di 61% layar supaya kotak ketik pasti di atas keyboard.
            panel.fullH = if (!full) 0 else if (keyboard) (realScreen().y * 0.61f).toInt() - bar else -1
            chatParams.height = if (full && !keyboard) WindowManager.LayoutParams.MATCH_PARENT
                else WindowManager.LayoutParams.WRAP_CONTENT
            chatParams.softInputMode = if (full) WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING else 0
            // Pegangan resize disembunyikan saat penuh, jadi ruang cadangannya tidak perlu.
            inputRow.setPadding(dp(10), dp(8), dp(if (full) 10 else 22), dp(if (full) 10 else 24))
            // Area pesan mengisi sisa tinggi saat penuh.
            scrollView.layoutParams = if (full) LinearLayout.LayoutParams(-1, 0, 1f) else LinearLayout.LayoutParams(-1, -2)
            chatScrollCapPx = if (full) m.heightPixels else if (keyboard) chatScrollCapFocused else chatScrollCapNormal
            chatParams.x = if (full) 0 else (m.widthPixels * 0.035).toInt()
            chatParams.y = if (full) 0 else if (keyboard) dp(8) else chatYNormal
            panel.requestLayout()
            try { wm.updateViewLayout(root, chatParams) } catch (_: Exception) {}
        }
        val doubleTap = android.view.GestureDetector(this, object : android.view.GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true
            override fun onDoubleTap(e: MotionEvent): Boolean {
                full = !full
                applySize(inputField.hasFocus())
                return true
            }
        })
        inputField.setOnFocusChangeListener { _, hasFocus -> applySize(hasFocus) }
        header.setOnTouchListener { _, e ->
            doubleTap.onTouchEvent(e)
            if (full) return@setOnTouchListener true
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { dxC = chatParams.x - e.rawX; dyC = chatParams.y - e.rawY }
                MotionEvent.ACTION_MOVE -> {
                    chatParams.x = (e.rawX + dxC).toInt()
                    chatParams.y = (e.rawY + dyC).toInt()
                    try { wm.updateViewLayout(root, chatParams) } catch (_: Exception) {}
                }
            }
            true
        }

        // ── Aksi tombol BACK — tutup chat lalu buka menu ─────────────
        fun dismissChat(andThen: (() -> Unit)? = null) {
            root.animate()
                .alpha(0f).scaleX(0.90f).scaleY(0.90f)
                .setDuration(180)
                .setInterpolator(android.view.animation.AccelerateInterpolator(1.5f))
                .withEndAction {
                    root.visibility = View.GONE; try { wm.removeView(root) } catch (_: Exception) {}
                    andThen?.invoke()
                }.start()
        }

        backBtn.setOnClickListener {
            it.haptic()
            backToMenu(root)
        }

        closeBtn.setOnClickListener {
            dismissChat()
        }

        // ── Greeting awal ────────────────────────────────────────────
        val provName = prefs.getString("ai_provider", "Groq") ?: "Groq"
        val greeting = if (API_KEY.isBlank())
            "⚠ API Key belum diisi!\n\nBuka Pengaturan → pilih provider → isi API Key → SIMPAN."
        else
            "Halo! Saya AI dari $provName.\nAda yang bisa saya bantu seputar aplikasi Decodex ini atau ada yang lainnya? Tanyakan saja 😎"
        addBubble(greeting, isUser = false)
        showPreview(prefillImage)
        if (prefillImage != null) {
            addBubble("📷 Foto motif siap dianalisis — edit pertanyaannya kalau perlu, lalu tekan kirim.", isUser = false)
        }

        // Animasi masuk
        root.alpha = 0f; root.scaleX = 0.92f; root.scaleY = 0.92f
        try { wm.addView(root, chatParams) } catch (e: Exception) {
            update("Gagal buka Chat AI: ${e.message}"); return
        }

        root.animate().alpha(1f).scaleX(1f).scaleY(1f)
            .setDuration(240).setInterpolator(android.view.animation.DecelerateInterpolator(2f)).start()
    }

    // ══════════════════════════════════════════════════════════════════
    //  QUIZ SOLVER — scan soal di layar & jawab otomatis pakai AI
    // ══════════════════════════════════════════════════════════════════
    private fun showQuizSolver() {
        val pal = currentPal()
        val accent = pal.accent
        val type = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                   else WindowManager.LayoutParams.TYPE_PHONE
        val dm = resources.displayMetrics

        val API_KEY   = SecureStore.get(prefs, "groq_api_key")
        val API_URL   = (prefs.getString("api_url", "https://api.groq.com/openai/v1/chat/completions") ?: "https://api.groq.com/openai/v1/chat/completions").replace("gemini-2.0-flash", "gemini-3.8-flash")
        val API_MODEL = (prefs.getString("api_model", "openai/gpt-oss-20b") ?: "openai/gpt-oss-20b").replace("gemini-2.0-flash", "gemini-3.8-flash")
        val AUTH_TYPE = prefs.getString("ai_auth_type", "bearer") ?: "bearer"

        val rootW = minOf(dp(360), dm.widthPixels - dp(16))

        // ── Konten (dibungkus panel scalable di bawah) ─────────────────
        // lateinit karena tombol BACK di header dibuat lebih dulu dari panel-nya
        lateinit var root: FloatingPanel
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        // ── Header ──────────────────────────────────────────────────
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = Ui.grad(
                intArrayOf(Ui.alpha(pal.surfaceHi, 240), Ui.alpha(pal.surface, 225)),
                GradientDrawable.Orientation.TOP_BOTTOM, dp(22).toFloat()
            )
        }
        val iconBox = FrameLayout(this).apply {
            background = Ui.rect(Ui.alpha(accent, 36), dp(12).toFloat())
        }
        iconBox.addView(IconView(this, IconView.Icon.BOLT, accent),
            FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER))
        header.addView(iconBox, LinearLayout.LayoutParams(dp(38), dp(38)))

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f).also { it.marginStart = dp(12) }
        }
        titleCol.addView(TextView(this).apply {
            text = "SCAN SOAL"; textSize = 15f; setTextColor(pal.text)
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
            letterSpacing = .07f
        })
        titleCol.addView(TextView(this).apply {
            text = "AI JAWAB OTOMATIS"; textSize = 9f
            setTextColor(Ui.alpha(accent, 175)); letterSpacing = .18f
            setPadding(0, dp(2), 0, 0)
        })
        header.addView(titleCol)

        val closeBtn = FrameLayout(this).apply {
            background = Ui.rect(Ui.alpha(pal.text, 14), dp(10).toFloat())
            isClickable = true; isFocusable = true; pressable(0.88f)
        }
        closeBtn.addView(IconView(this, IconView.Icon.CLOSE, Ui.alpha(pal.text, 190), 2.5f),
            FrameLayout.LayoutParams(dp(14), dp(14), Gravity.CENTER))
        val backBtnQuiz = FrameLayout(this).apply {
            background = Ui.rect(Ui.alpha(pal.text, 12), dp(10).toFloat())
            isClickable = true; isFocusable = true; pressable(0.88f)
        }
        backBtnQuiz.addView(IconView(this, IconView.Icon.CHEVRON, Ui.alpha(pal.text, 190), 2.5f),
            FrameLayout.LayoutParams(dp(14), dp(14), Gravity.CENTER))
        header.addView(backBtnQuiz, LinearLayout.LayoutParams(dp(34), dp(34)).also { it.marginEnd = dp(8) })
        backBtnQuiz.setOnClickListener {
            backToMenu(root)
        }
        header.addView(closeBtn, LinearLayout.LayoutParams(dp(34), dp(34)))
        content.addView(header)

        // Divider
        content.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(-1, dp(1))
            background = Ui.grad(
                intArrayOf(Color.TRANSPARENT, Ui.alpha(accent, 110), Color.TRANSPARENT),
                GradientDrawable.Orientation.LEFT_RIGHT, 0f
            )
        })

        // ── Body ────────────────────────────────────────────────────
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(14))
        }

        // Info label
        val infoLabel = TextView(this).apply {
            text = "Tekan SCAN untuk membaca soal di layar saat ini, lalu AI akan menjawabnya."
            textSize = 11.5f
            setTextColor(Ui.alpha(pal.text, 180))
            setLineSpacing(0f, 1.35f)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = Ui.rect(Ui.alpha(accent, 14), dp(12).toFloat(), Ui.alpha(accent, 40), dp(1))
            layoutParams = LinearLayout.LayoutParams(-1, -2).also { it.bottomMargin = dp(12) }
        }
        body.addView(infoLabel)

        // Soal area (editable — user bisa koreksi manual)
        val soalLabel = TextView(this).apply {
            text = "SOAL TERDETEKSI"; textSize = 9f
            setTextColor(Ui.alpha(accent, 160)); letterSpacing = .20f
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(-1, -2).also { it.bottomMargin = dp(4) }
        }
        body.addView(soalLabel)

        val soalInput = EditText(android.view.ContextThemeWrapper(this, android.R.style.Theme_DeviceDefault)).apply {
            hint = "Soal akan muncul di sini setelah SCAN…\nAtau ketik/paste soal manual."
            textSize = 12.5f; setTextColor(pal.text)
            setHintTextColor(Ui.alpha(pal.text, 50))
            isSingleLine = false; maxLines = 6
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = Ui.grad(
                intArrayOf(Ui.alpha(pal.surfaceHi, 220), Ui.alpha(pal.surface, 210)),
                GradientDrawable.Orientation.TOP_BOTTOM, dp(14).toFloat(), Ui.alpha(accent, 60), dp(1)
            )
            layoutParams = LinearLayout.LayoutParams(-1, -2).also { it.bottomMargin = dp(10) }
        }
        // Hasil Scan Semua: gambar potongan yang akan dibaca langsung oleh AI.
        var soalImage: String? = null
        val soalPreview = ImageView(this).apply {
            adjustViewBounds = true
            maxHeight = dp(180)
            scaleType = ImageView.ScaleType.FIT_CENTER
            visibility = View.GONE
        }
        var soalShot: android.graphics.Bitmap? = null
        var soalRect: android.graphics.Rect? = null
        var soalOcr = ""
        fun setSoalImage(part: android.graphics.Bitmap?) {
            if (part == null) {
                soalImage = null
                soalPreview.visibility = View.GONE
                soalInput.hint = "Soal akan muncul di sini setelah SCAN…\nAtau ketik/paste soal manual."
                return
            }
            val side = maxOf(part.width, part.height)
            val small = if (side <= 1600) part
                else MotifStore.smoothDownscale(part, maxOf(1, part.width * 1600 / side), maxOf(1, part.height * 1600 / side))
            val out = java.io.ByteArrayOutputStream()
            small.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, out)
            soalImage = android.util.Base64.encodeToString(out.toByteArray(), android.util.Base64.NO_WRAP)
            soalPreview.setImageBitmap(small)
            // Teks cadangan untuk provider yang tidak bisa membaca gambar.
            soalOcr = ""
            scope.launch {
                val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
                soalOcr = try { recognizer.process(InputImage.fromBitmap(small, 0)).await().text }
                    catch (_: Exception) { "" } finally { recognizer.close() }
            }
            soalPreview.visibility = View.VISIBLE
            soalInput.setText("")
            soalInput.hint = "Ketuk gambar untuk potong ulang. Lalu tekan JAWAB."
        }
        val applyCrop: (android.graphics.Bitmap?, android.graphics.Bitmap?, android.graphics.Rect?) -> Unit =
            { part, shot, rect ->
                if (part == null) soalInput.setText("⚠ Screenshot gagal. Aktifkan Screen Capture lalu coba lagi.")
                else { soalShot = shot; soalRect = rect; setSoalImage(part) }
            }
        soalPreview.setOnClickListener {
            val shot = soalShot ?: return@setOnClickListener
            it.haptic()
            root.visibility = View.GONE
            cropSoal(root, shot, soalRect, applyCrop)
        }
        soalPreview.background = Ui.rect(Ui.alpha(accent, 14), dp(14).toFloat(), Ui.alpha(accent, 90), dp(1))
        soalPreview.setPadding(dp(6), dp(6), dp(6), dp(6))
        body.addView(soalPreview, LinearLayout.LayoutParams(-1, -2).also { it.bottomMargin = dp(8) })
        body.addView(soalInput)

        // Jawaban area
        val jawabanLabel = TextView(this).apply {
            text = "JAWABAN AI"; textSize = 9f
            setTextColor(Ui.alpha(accent, 160)); letterSpacing = .20f
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(-1, -2).also { it.bottomMargin = dp(4) }
        }
        body.addView(jawabanLabel)

        val jawabanText = TextView(this).apply {
            text = "—"; textSize = 13f
            setTextColor(pal.text)
            setLineSpacing(0f, 1.4f)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = Ui.rect(Ui.alpha(accent, 10), dp(14).toFloat(), Ui.alpha(accent, 35), dp(1))
            layoutParams = LinearLayout.LayoutParams(-1, -2).also { it.bottomMargin = dp(14) }
        }
        body.addView(jawabanText)

        // ── Tombol baris ────────────────────────────────────────────
        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, -2)
        }

        fun quizBtn(label: String, filled: Boolean = false): TextView = TextView(this).apply {
            text = label; textSize = 12f; gravity = Gravity.CENTER
            letterSpacing = .08f
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
            setPadding(dp(14), dp(11), dp(14), dp(11))
            setTextColor(if (filled) pal.onAccent else Ui.alpha(pal.text, 190))
            background = if (filled)
                Ui.ripple(Ui.alpha(pal.onAccent, 55),
                    Ui.grad(intArrayOf(accent, pal.accent2), GradientDrawable.Orientation.LEFT_RIGHT, dp(12).toFloat()),
                    dp(12).toFloat())
            else
                Ui.ripple(Ui.alpha(accent, 60),
                    Ui.rect(Ui.alpha(accent, 22), dp(12).toFloat(), Ui.alpha(accent, 55), dp(1)),
                    dp(12).toFloat())
            isClickable = true; isFocusable = true; pressable(0.95f)
        }

        val scanBtn  = quizBtn("SCAN LAYAR")
        val jawabBtn = quizBtn("JAWAB", filled = true)
        val copyBtn  = quizBtn("SALIN")

        btnRow.addView(scanBtn,  LinearLayout.LayoutParams(-2, -2))
        btnRow.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        btnRow.addView(copyBtn,  LinearLayout.LayoutParams(-2, -2).also { it.marginEnd = dp(8) })
        btnRow.addView(jawabBtn, LinearLayout.LayoutParams(-2, -2))
        body.addView(btnRow)

        val scrollBody = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(body)
        }
        val maxH = (dm.heightPixels * 0.70).toInt()
        content.addView(scrollBody, LinearLayout.LayoutParams(-1, maxH.coerceAtMost(dp(560))))

        // ── Window params ────────────────────────────────────────────
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT, type,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        }

        val quizBg = Ui.grad(
            intArrayOf(Ui.alpha(Ui.mix(pal.bg, pal.surfaceHi, 0.6f), 252), Ui.alpha(pal.bgDeep, 254)),
            GradientDrawable.Orientation.TOP_BOTTOM, dp(22).toFloat(), Ui.alpha(accent, 100), dp(1)
        )
        root = wrapScalablePanel(content, rootW, accent, pal.accent2, "scale_quiz", quizBg, params, dp(22).toFloat(), dp(28).toFloat())

        // Pop-in animasi (alpha/scale di-set SEBELUM addView agar tidak ada kedipan)
        root.alpha = 0f; root.scaleX = 0.84f; root.scaleY = 0.84f
        try { wm.addView(root, params) } catch (_: Exception) { return }

        // ── Drag header ──────────────────────────────────────────────
        var dxQ = 0f; var dyQ = 0f; var sxQ = 0; var syQ = 0
        header.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { dxQ = e.rawX; dyQ = e.rawY; sxQ = params.x; syQ = params.y }
                MotionEvent.ACTION_MOVE -> {
                    params.x = sxQ + (e.rawX - dxQ).toInt()
                    params.y = syQ + (e.rawY - dyQ).toInt()
                    try { wm.updateViewLayout(root, params) } catch (_: Exception) {}
                }
            }
            true
        }

        // ── Fungsi kirim ke AI ───────────────────────────────────────
        fun askAI(soal: String) {
            if (soal.isBlank()) return
            jawabanText.text = "⏳ AI sedang menjawab…"
            jawabBtn.isEnabled = false
            val vision = listOf("googleapis.com", "anthropic.com", "api.openai.com", "openrouter.ai")
                .any { API_URL.contains(it) } || API_URL.contains("api.groq.com")
            val image = if (vision) soalImage else null

            val systemPrompt = """Kamu adalah asisten pintar yang ahli menjawab berbagai soal pelajaran.
Instruksi:
1. Jawab soal dengan JELAS dan AKURAT
2. Untuk pilihan ganda: sebutkan huruf pilihan (A/B/C/D) + penjelasan singkat MENGAPA itu benar
3. Untuk essay/isian: berikan jawaban lengkap + langkah-langkah jika perlu
4. Untuk matematika: tampilkan cara/langkah penyelesaian
5. Gunakan bahasa Indonesia yang mudah dipahami
6. Jangan bertele-tele, langsung ke jawaban
7. Tulis teks biasa yang rapi: tanpa LaTeX, tanpa markdown. Pakai simbol × ÷ ² √, pangkat seperti 7^2026, dan pecahan seperti 1/2
8. Kalau soal berupa gambar, salin dulu soalnya persis (perhatikan pangkat, indeks, dan tanda), baru jawab
9. Baris pertama jawaban berisi hasil akhirnya, lalu langkah singkat bernomor. Jawab hanya yang ditanyakan
10. Periksa ulang hitungan sebelum menjawab. Kalau soal terpotong atau tidak terbaca, katakan dan minta scan ulang, jangan menebak"""

            scope.launch(Dispatchers.IO) {
                try {
                    val client = aiClient

                    val effectiveAuth = when {
                        AUTH_TYPE == "gemini" || API_URL.contains("generativelanguage.googleapis.com") -> "gemini"
                        AUTH_TYPE == "anthropic" || API_URL.contains("anthropic.com") -> "anthropic"
                        else -> "bearer"
                    }

                    val reply: String = when (effectiveAuth) {
                        "gemini" -> {
                            val parts = JSONArray()
                            parts.put(JSONObject().put("text", "$systemPrompt\n\nSoal:\n$soal"))
                            image?.let {
                                parts.put(JSONObject().put("inline_data",
                                    JSONObject().put("mime_type", "image/jpeg").put("data", it)))
                            }
                            val contents = JSONArray()
                            contents.put(JSONObject().put("role", "user").put("parts", parts))
                            val body = JSONObject().put("contents", contents).toString()
                            val req = okhttp3.Request.Builder()
                                .url(API_URL)
                                .header("content-type", "application/json")
                                .header("x-goog-api-key", API_KEY)
                                .post(body.toRequestBody("application/json".toMediaType()))
                                .build()
                            val resp = client.newCall(req).execute()
                            val rb = resp.body?.string() ?: ""
                            if (resp.isSuccessful)
                                JSONObject(rb).getJSONArray("candidates").getJSONObject(0)
                                    .getJSONObject("content").getJSONArray("parts")
                                    .getJSONObject(0).getString("text")
                            else aiError(resp.code, rb, API_KEY, API_URL)
                        }
                        "anthropic" -> {
                            val messagesArr = JSONArray()
                            val anthropicContent: Any = if (image == null) "Soal:\n$soal" else JSONArray()
                                .put(JSONObject().put("type", "image").put("source",
                                    JSONObject().put("type", "base64").put("media_type", "image/jpeg").put("data", image)))
                                .put(JSONObject().put("type", "text").put("text", "Soal:\n$soal"))
                            messagesArr.put(JSONObject().put("role", "user").put("content", anthropicContent))
                            val body = JSONObject()
                                .put("model", API_MODEL)
                                .put("max_tokens", 1024)
                                .put("system", systemPrompt)
                                .put("messages", messagesArr).toString()
                            val req = okhttp3.Request.Builder()
                                .url(API_URL)
                                .header("x-api-key", API_KEY)
                                .header("anthropic-version", "2023-06-01")
                                .header("content-type", "application/json")
                                .post(body.toRequestBody("application/json".toMediaType()))
                                .build()
                            val resp = client.newCall(req).execute()
                            val rb = resp.body?.string() ?: ""
                            if (resp.isSuccessful)
                                JSONObject(rb).getJSONArray("content").getJSONObject(0).getString("text")
                            else aiError(resp.code, rb, API_KEY, API_URL)
                        }
                        else -> {
                            val messagesArr = JSONArray()
                            messagesArr.put(JSONObject().put("role", "system").put("content", systemPrompt))
                            val userContent: Any = if (image == null) "Soal:\n$soal" else JSONArray()
                                .put(JSONObject().put("type", "text").put("text", "Soal:\n$soal"))
                                .put(JSONObject().put("type", "image_url")
                                    .put("image_url", JSONObject().put("url", "data:image/jpeg;base64,$image")))
                            messagesArr.put(JSONObject().put("role", "user").put("content", userContent))
                            val groq = API_URL.contains("api.groq.com")
                            val model = if (groq && image != null) "qwen/qwen3.8-27b"
                                else if (groq && API_MODEL == "openai/gpt-oss-20b") "openai/gpt-oss-120b" else API_MODEL
                            val body = JSONObject()
                                .put("model", model)
                                .put("max_tokens", if (groq) 4096 else 2048)
                                .put("messages", messagesArr)
                                .apply {
                                    if (groq) put("temperature", 0.1)
                                    // Model penalaran diminta berpikir lebih lama supaya hitungannya teliti.
                                    if (groq && model.startsWith("openai/gpt-oss")) put("reasoning_effort", "high")
                                }
                                .toString()
                            val reqBuilder = okhttp3.Request.Builder()
                                .url(API_URL)
                                .header("Authorization", "Bearer $API_KEY")
                                .header("content-type", "application/json")
                            if (API_URL.contains("openrouter.ai")) {
                                reqBuilder.header("HTTP-Referer", "https://github.com/XhanzCodeX/OHQty-Scanner")
                                reqBuilder.header("X-Title", "Decodex")
                            }
                            val resp = client.newCall(reqBuilder.post(body.toRequestBody("application/json".toMediaType())).build()).execute()
                            val rb = resp.body?.string() ?: ""
                            fun content(json: String) = JSONObject(json).getJSONArray("choices").getJSONObject(0)
                                .getJSONObject("message").getString("content")
                            if (resp.isSuccessful) content(rb)
                            else if (groq && image != null && soalOcr.isNotBlank()) {
                                // Model gambar gagal: coba lagi memakai teks hasil baca layar.
                                messagesArr.put(1, JSONObject().put("role", "user").put("content", "Soal:\n$soal\n$soalOcr"))
                                val retry = JSONObject().put("model", "openai/gpt-oss-120b").put("max_tokens", 4096)
                                    .put("temperature", 0.1).put("messages", messagesArr).toString()
                                val second = client.newCall(reqBuilder.post(retry.toRequestBody("application/json".toMediaType())).build()).execute()
                                val rb2 = second.body?.string() ?: ""
                                if (second.isSuccessful) content(rb2) else aiError(second.code, rb2, API_KEY, API_URL)
                            } else aiError(resp.code, rb, API_KEY, API_URL)
                        }
                    }

                    handler.post {
                        jawabanText.text = cleanAnswer(reply)
                        jawabBtn.isEnabled = true
                        // Simpan ke riwayat
                        quizHistory.add(0, QuizEntry(soal, cleanAnswer(reply)))
                        if (quizHistory.size > 50) quizHistory.removeAt(quizHistory.size - 1)
                        if (screenReaderEnabled) speakResult(cleanAnswer(reply).take(200))
                        hapticSuccess()
                    }
                } catch (e: Exception) {
                    handler.post {
                        jawabanText.text = "⚠ Gagal: ${e.message}"
                        jawabBtn.isEnabled = true
                    }
                }
            }
        }

        // ── SCAN LAYAR: baca teks via Accessibility ──────────────────
        // region == null → scan seluruh layar; selain itu hanya area yang dipilih.
        fun doScan(region: android.graphics.Rect?) {
            // Sembunyikan panel menu sementara agar tidak ikut ke-scan
            val quizPanelRef: android.view.View? = root
            quizPanelRef?.visibility = android.view.View.GONE
            soalInput.setText("⏳ Membaca layar…")
            handler.postDelayed({
                scope.launch {
                    val teks = withContext(Dispatchers.IO) {
                      if (region != null) {
                        scanRegionText(region)
                      } else {
                        // Coba Accessibility Service dulu
                        val accessibleText = ScrollAccessibilityService.current?.readActiveWindowText().orEmpty()
                        if (accessibleText.isNotBlank()) {
                            accessibleText
                        } else {
                            // Fallback: frame terbaru dari reader (tanpa membuang frame layar yang sedang diam)
                            val freshBmp: Bitmap? = grabFreshBitmap()

                            if (freshBmp != null) {
                                // Update lastScreenshot dengan yang terbaru
                                lastScreenshot = freshBmp.copy(Bitmap.Config.ARGB_8888, false)
                                val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
                                try {
                                    recognizer.process(InputImage.fromBitmap(freshBmp, 0)).await().text
                                } catch (_: Exception) { "" }
                                finally {
                                    recognizer.close()
                                    freshBmp.recycle()
                                }
                            } else ""
                        }
                      }
                    }
                    handler.post {
                        // Tampilkan kembali panel menu setelah scan selesai
                        quizPanelRef?.visibility = android.view.View.VISIBLE
                        if (teks.isBlank()) {
                            soalInput.setText("⚠ Tidak ada teks terbaca. Pastikan:\n1. Izin Accessibility aktif\n2. Izin Screen Capture aktif\n3. Arahkan ke halaman soal dulu baru scan")
                        } else {
                            // Ekstrak bagian yang kemungkinan soal (ambil max 1500 karakter)
                            val cleaned = teks.replace(Regex("\\s{3,}"), "\n").trim()
                            soalInput.setText(if (cleaned.length > 1500) cleaned.take(1500) else cleaned)
                        }
                    }
                }
            }, 300)
        }

        scanBtn.setOnClickListener {
            it.haptic()
            if (!captureActive && ScrollAccessibilityService.current?.canScreenshot != true) {
                android.widget.Toast.makeText(this, "Izin Screen Capture mati • beri izin, lalu tekan SCAN LAYAR lagi", android.widget.Toast.LENGTH_LONG).show()
                requestCaptureAgain()
                return@setOnClickListener
            }
            // Sembunyikan panel, lalu pengguna seret kotak di area yang mau di-scan.
            root.visibility = android.view.View.GONE
            startRegionSelect(
                onRegion = { rect -> captureAndCropSoal(root, rect, applyCrop) },
                onAll = { captureAndCropSoal(root, null, applyCrop) },
                onCancel = { root.visibility = android.view.View.VISIBLE }
            )
        }

        // ── JAWAB: kirim soal ke AI ───────────────────────────────────
        jawabBtn.setOnClickListener {
            it.haptic()
            val soal = soalInput.text.toString().trim()
            if (soalImage == null && (soal.isBlank() || soal.startsWith("⏳") || soal.startsWith("⚠"))) {
                jawabanText.text = "⚠ Scan dulu soalnya, atau ketik manual."
                return@setOnClickListener
            }
            if (API_KEY.isBlank()) {
                jawabanText.text = "⚠ API Key belum diisi!\nBuka Pengaturan → isi API Key → SIMPAN."
                return@setOnClickListener
            }
            val canSee = listOf("googleapis.com", "anthropic.com", "api.openai.com", "openrouter.ai")
                .any { API_URL.contains(it) }
            if (soalImage != null && !canSee && !API_URL.contains("api.groq.com")) {
                if (soalOcr.isBlank()) {
                    jawabanText.text = "⚠ Provider ini tidak bisa membaca gambar dan teksnya tidak terbaca. Potong ulang atau pakai Gemini."
                    return@setOnClickListener
                }
                askAI((soal + "\n" + soalOcr).trim().take(1500))
            } else askAI(if (soal.isBlank()) "Baca soal pada gambar, lalu jawab." else soal)
        }

        // ── COPY jawaban ─────────────────────────────────────────────
        copyBtn.setOnClickListener {
            it.haptic()
            val jawaban = jawabanText.text.toString()
            if (jawaban == "—" || jawaban.isBlank()) return@setOnClickListener
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText("Jawaban AI", jawaban))
            copyBtn.text = "✓ COPIED"
            handler.postDelayed({ copyBtn.text = "SALIN" }, 1500)
        }

        // ── CLOSE ────────────────────────────────────────────────────
        closeBtn.setOnClickListener {
            it.haptic()
            root.animate().alpha(0f).scaleX(0.88f).scaleY(0.88f).setDuration(180)
                .setInterpolator(android.view.animation.AccelerateInterpolator(1.4f))
                .withEndAction { root.visibility = View.GONE; try { wm.removeView(root) } catch (_: Exception) {} }.start()
        }

        // Pop-in animasi
        root.animate().alpha(1f).scaleX(1f).scaleY(1f)
            .setDuration(280).setInterpolator(android.view.animation.OvershootInterpolator(1.5f)).start()
    }

    // ══════════════════════════════════════════════════════════════════
    //  RIWAYAT GABUNGAN — riwayat scan otomatis + riwayat soal
    // ══════════════════════════════════════════════════════════════════
    private fun showQuizHistory() {
        val pal = currentPal()
        val accent = pal.accent
        val type = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                   else WindowManager.LayoutParams.TYPE_PHONE
        val dm = resources.displayMetrics

        val rootW = minOf(dp(400), dm.widthPixels - dp(12))

        // ── Tab state ────────────────────────────────────────────────
        var activeTab = 0  // 0 = Scan, 1 = Soal

        // ── Konten (dibungkus panel scalable di bawah) ─────────────────
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        // ── Header ───────────────────────────────────────────────────
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = Ui.grad(
                intArrayOf(Ui.alpha(pal.surfaceHi, 240), Ui.alpha(pal.surface, 225)),
                GradientDrawable.Orientation.TOP_BOTTOM, dp(22).toFloat()
            )
        }
        val iconBox = FrameLayout(this).apply {
            background = Ui.rect(Ui.alpha(accent, 36), dp(12).toFloat())
        }
        iconBox.addView(IconView(this, IconView.Icon.ACCESS, accent),
            FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER))
        header.addView(iconBox, LinearLayout.LayoutParams(dp(38), dp(38)))

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f).also { it.marginStart = dp(12) }
        }
        titleCol.addView(TextView(this).apply {
            text = "RIWAYAT"; textSize = 15f; setTextColor(pal.text)
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
            letterSpacing = .07f
        })
        val subtitleTv = TextView(this).apply {
            text = "${scanHistory.size} scan  ·  ${quizHistory.size} soal"; textSize = 9f
            setTextColor(Ui.alpha(accent, 175)); letterSpacing = .18f
            setPadding(0, dp(2), 0, 0)
        }
        titleCol.addView(subtitleTv)
        header.addView(titleCol)

        // Tombol BACK — kembali ke menu utama (posisi kiri judul, sebelum closeBtn)
        val backBtnHistory = FrameLayout(this).apply {
            background = Ui.rect(Ui.alpha(accent, 22), dp(10).toFloat())
            isClickable = true; isFocusable = true; pressable(0.88f)
        }
        val backIconHistory = IconView(this, IconView.Icon.CHEVRON, Ui.alpha(accent, 220), 2.4f).apply {
            rotation = 180f // flip ← (back)
        }
        backBtnHistory.addView(backIconHistory, FrameLayout.LayoutParams(dp(16), dp(16), Gravity.CENTER))
        header.addView(backBtnHistory, LinearLayout.LayoutParams(dp(34), dp(34)).also { it.marginEnd = dp(6) })

        val closeBtn = FrameLayout(this).apply {
            background = Ui.rect(Ui.alpha(pal.text, 14), dp(10).toFloat())
            isClickable = true; isFocusable = true; pressable(0.88f)
        }
        closeBtn.addView(IconView(this, IconView.Icon.CLOSE, Ui.alpha(pal.text, 190), 2.5f),
            FrameLayout.LayoutParams(dp(14), dp(14), Gravity.CENTER))
        header.addView(closeBtn, LinearLayout.LayoutParams(dp(34), dp(34)))
        content.addView(header)

        // Divider
        content.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(-1, dp(1))
            background = Ui.grad(
                intArrayOf(Color.TRANSPARENT, Ui.alpha(accent, 110), Color.TRANSPARENT),
                GradientDrawable.Orientation.LEFT_RIGHT, 0f
            )
        })

        // ── Tab bar ───────────────────────────────────────────────────
        val tabBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(0))
            background = Ui.rect(Ui.alpha(pal.surfaceHi, 80), 0f)
        }

        fun tabBg(selected: Boolean) = if (selected)
            Ui.ripple(Ui.alpha(pal.onAccent, 50),
                Ui.grad(intArrayOf(accent, pal.accent2), GradientDrawable.Orientation.LEFT_RIGHT, dp(10).toFloat()),
                dp(10).toFloat())
        else
            Ui.ripple(Ui.alpha(accent, 50),
                Ui.rect(Ui.alpha(accent, 15), dp(10).toFloat(), Ui.alpha(accent, 35), dp(1)),
                dp(10).toFloat())

        val tabScan = TextView(this).apply {
            text = "⚡ SCAN OTOMATIS"; textSize = 11f; gravity = Gravity.CENTER
            letterSpacing = .07f
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
            setPadding(dp(14), dp(9), dp(14), dp(9))
            setTextColor(pal.onAccent)
            background = tabBg(true)
            isClickable = true; isFocusable = true; pressable(0.95f)
        }
        val tabSoal = TextView(this).apply {
            text = "📋 SOAL AI"; textSize = 11f; gravity = Gravity.CENTER
            letterSpacing = .07f
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
            setPadding(dp(14), dp(9), dp(14), dp(9))
            setTextColor(Ui.alpha(accent, 200))
            background = tabBg(false)
            isClickable = true; isFocusable = true; pressable(0.95f)
        }
        tabBar.addView(tabScan, LinearLayout.LayoutParams(0, -2, 1f))
        tabBar.addView(View(this), LinearLayout.LayoutParams(dp(8), 1))
        tabBar.addView(tabSoal, LinearLayout.LayoutParams(0, -2, 1f))
        content.addView(tabBar, LinearLayout.LayoutParams(-1, -2).also { it.bottomMargin = dp(2) })

        // Tab indicator line
        val tabIndicator = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(-1, dp(2))
            background = Ui.grad(intArrayOf(Color.TRANSPARENT, Ui.alpha(accent, 90), Color.TRANSPARENT),
                GradientDrawable.Orientation.LEFT_RIGHT, 0f)
        }
        content.addView(tabIndicator)

        // ── Content container (swap on tab click) ─────────────────────
        val contentHolder = android.widget.FrameLayout(this)
        val maxH = (dm.heightPixels * 0.60).toInt().coerceAtMost(dp(480))
        content.addView(contentHolder, LinearLayout.LayoutParams(-1, maxH))

        // ── Tombol bawah (clear) ──────────────────────────────────────
        content.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(-1, dp(1))
            background = Ui.rect(Ui.alpha(pal.text, 15), 0f)
        })
        val clearBtn = TextView(this).apply {
            text = "🗑  HAPUS RIWAYAT INI"; textSize = 11.5f; gravity = Gravity.CENTER
            setTextColor(Color.rgb(255, 92, 110))
            letterSpacing = .08f
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
            setPadding(dp(16), dp(13), dp(16), dp(14))
            isClickable = true; isFocusable = true; pressable(0.95f)
            background = Ui.ripple(Color.argb(60, 255, 92, 110),
                android.graphics.drawable.ColorDrawable(Color.TRANSPARENT), 0f)
        }
        content.addView(clearBtn)

        // ── Fungsi buat konten tab Scan ───────────────────────────────
        fun buildScanContent(): View {
            val layout = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(10))
            }
            if (scanHistory.isEmpty()) {
                layout.addView(TextView(this).apply {
                    text = "Belum ada riwayat scan.\nTekan OTOMATIS untuk mulai scan pertama."
                    textSize = 13f; gravity = Gravity.CENTER
                    setTextColor(Ui.alpha(pal.text, 150))
                    setLineSpacing(0f, 1.4f)
                    setPadding(dp(20), dp(28), dp(20), dp(28))
                })
            } else {
                val sdf = java.text.SimpleDateFormat("HH:mm  dd/MM/yy", java.util.Locale.getDefault())
                scanHistory.forEachIndexed { idx, entry ->
                    val card = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(12), dp(10), dp(12), dp(10))
                        background = Ui.rect(Ui.alpha(pal.surfaceHi, 200), dp(14).toFloat(), Ui.alpha(accent, 40), dp(1))
                        layoutParams = LinearLayout.LayoutParams(-1, -2).also {
                            if (idx > 0) it.topMargin = dp(8)
                        }
                    }
                    // Baris atas: timestamp + badge pages/records
                    val topRow = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                    }
                    topRow.addView(TextView(this).apply {
                        text = sdf.format(java.util.Date(entry.timestamp))
                        textSize = 10f; setTextColor(Ui.alpha(accent, 180))
                        typeface = android.graphics.Typeface.MONOSPACE
                        layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                    })
                    // Badge ringkas
                    topRow.addView(TextView(this).apply {
                        text = "${entry.pages} halaman  ·  ${entry.recordCount} record"
                        textSize = 9f; setTextColor(Ui.alpha(pal.text, 150))
                        typeface = android.graphics.Typeface.MONOSPACE
                        gravity = Gravity.END
                    })
                    card.addView(topRow)

                    // Total besar
                    card.addView(TextView(this).apply {
                        text = "TOTAL  ${entry.total}"
                        textSize = 18f; setTextColor(accent)
                        typeface = android.graphics.Typeface.create("monospace", android.graphics.Typeface.BOLD)
                        setShadowLayer(dp(6).toFloat(), 0f, 0f, Ui.alpha(accent, 90))
                        setPadding(0, dp(4), 0, dp(4))
                    })

                    // Divider
                    card.addView(View(this).apply {
                        background = Ui.rect(Ui.alpha(accent, 35), 0f)
                        layoutParams = LinearLayout.LayoutParams(-1, dp(1)).also {
                            it.topMargin = dp(2); it.bottomMargin = dp(6)
                        }
                    })

                    // Rincian per item (maks 5 baris, sisanya "...")
                    val summaryLines = entry.summary.lines()
                        .filter { it.isNotBlank() && !it.contains("TOTAL KESELURUHAN", ignoreCase = true) }
                    val displayLines = summaryLines.take(5)
                    val more = summaryLines.size - displayLines.size
                    val detail = mutableListOf<View>()
                    for (line in summaryLines) {
                        val row = TextView(this).apply {
                            text = "  $line"
                            textSize = 11f; setTextColor(Ui.alpha(pal.text, 190))
                            typeface = android.graphics.Typeface.MONOSPACE
                            layoutParams = LinearLayout.LayoutParams(-1, -2).also { it.bottomMargin = dp(2) }
                        }
                        detail.add(row)
                        card.addView(row)
                    }
                    detail.drop(5).forEach { it.visibility = View.GONE }
                    val hint = TextView(this).apply {
                        text = if (more > 0) "Ketuk untuk detail (+$more baris)" else "Ketuk untuk detail"
                        textSize = 10f; setTextColor(Ui.alpha(accent, 190))
                        setPadding(0, dp(4), 0, 0)
                    }
                    card.addView(hint)
                    var open = false
                    card.setOnClickListener {
                        open = !open
                        detail.drop(5).forEach { it.visibility = if (open) View.VISIBLE else View.GONE }
                        hint.text = if (open) "Ketuk untuk tutup" else if (more > 0) "Ketuk untuk detail (+$more baris)" else "Ketuk untuk detail"
                    }
                    layout.addView(card)
                }
            }
            return ScrollView(this).apply {
                isVerticalScrollBarEnabled = false
                overScrollMode = View.OVER_SCROLL_NEVER
                addView(layout)
            }
        }

        // ── Fungsi buat konten tab Soal ───────────────────────────────
        fun buildSoalContent(): View {
            val layout = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(10))
            }
            if (quizHistory.isEmpty()) {
                layout.addView(TextView(this).apply {
                    text = "Belum ada riwayat soal.\nScan soal dulu dari menu SCAN SOAL."
                    textSize = 13f; gravity = Gravity.CENTER
                    setTextColor(Ui.alpha(pal.text, 150))
                    setLineSpacing(0f, 1.4f)
                    setPadding(dp(20), dp(28), dp(20), dp(28))
                })
            } else {
                val sdf = java.text.SimpleDateFormat("HH:mm  dd/MM/yy", java.util.Locale.getDefault())
                quizHistory.forEachIndexed { idx, entry ->
                    val card = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(12), dp(10), dp(12), dp(10))
                        background = Ui.rect(Ui.alpha(pal.surfaceHi, 200), dp(14).toFloat(), Ui.alpha(accent, 40), dp(1))
                        layoutParams = LinearLayout.LayoutParams(-1, -2).also {
                            if (idx > 0) it.topMargin = dp(8)
                        }
                    }
                    // Waktu
                    card.addView(TextView(this).apply {
                        text = sdf.format(java.util.Date(entry.timestamp))
                        textSize = 9f; setTextColor(Ui.alpha(accent, 160))
                        typeface = android.graphics.Typeface.MONOSPACE
                        layoutParams = LinearLayout.LayoutParams(-1, -2).also { it.bottomMargin = dp(5) }
                    })
                    // Label SOAL
                    card.addView(TextView(this).apply {
                        text = "SOAL"
                        textSize = 8.5f
                        setTextColor(Ui.alpha(accent, 140))
                        typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
                        letterSpacing = .20f
                    })
                    val soalPreview = entry.question.take(140).replace('\n', ' ')
                    val soalView = TextView(this).apply {
                        text = soalPreview + if (entry.question.length > 140) "…" else ""
                        textSize = 11.5f; setTextColor(Ui.alpha(pal.text, 215))
                        typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
                        setLineSpacing(0f, 1.3f)
                        layoutParams = LinearLayout.LayoutParams(-1, -2).also { it.bottomMargin = dp(5) }
                    }
                    card.addView(soalView)
                    // Divider
                    card.addView(View(this).apply {
                        background = Ui.rect(Ui.alpha(accent, 35), 0f)
                        layoutParams = LinearLayout.LayoutParams(-1, dp(1)).also {
                            it.bottomMargin = dp(5)
                        }
                    })
                    // Label JAWABAN
                    card.addView(TextView(this).apply {
                        text = "JAWABAN AI"
                        textSize = 8.5f
                        setTextColor(Ui.alpha(accent, 140))
                        typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
                        letterSpacing = .20f
                    })
                    val jawabanPreview = entry.answer.take(180).replace('\n', ' ')
                    val jawabView = TextView(this).apply {
                        text = jawabanPreview + if (entry.answer.length > 180) "…" else ""
                        textSize = 11f; setTextColor(Ui.alpha(pal.text, 180))
                        setLineSpacing(0f, 1.3f)
                    }
                    card.addView(jawabView)
                    val hint = TextView(this).apply {
                        text = "Ketuk untuk detail"
                        textSize = 10f; setTextColor(Ui.alpha(accent, 190))
                        setPadding(0, dp(6), 0, 0)
                    }
                    card.addView(hint)
                    var open = false
                    card.setOnClickListener {
                        open = !open
                        soalView.text = if (open) entry.question else soalPreview + if (entry.question.length > 140) "…" else ""
                        jawabView.text = if (open) entry.answer else jawabanPreview + if (entry.answer.length > 180) "…" else ""
                        hint.text = if (open) "Ketuk untuk tutup" else "Ketuk untuk detail"
                    }
                    layout.addView(card)
                }
            }
            return ScrollView(this).apply {
                isVerticalScrollBarEnabled = false
                overScrollMode = View.OVER_SCROLL_NEVER
                addView(layout)
            }
        }

        // ── Render tab aktif ──────────────────────────────────────────
        fun switchTab(tab: Int) {
            activeTab = tab
            contentHolder.removeAllViews()
            contentHolder.addView(
                (if (tab == 0) buildScanContent() else buildSoalContent()),
                android.widget.FrameLayout.LayoutParams(-1, -1)
            )
            tabScan.setTextColor(if (tab == 0) pal.onAccent else Ui.alpha(accent, 200))
            tabSoal.setTextColor(if (tab == 1) pal.onAccent else Ui.alpha(accent, 200))
            tabScan.background = tabBg(tab == 0)
            tabSoal.background = tabBg(tab == 1)
            clearBtn.text = if (tab == 0) "🗑  HAPUS RIWAYAT SCAN" else "🗑  HAPUS RIWAYAT SOAL"
        }

        // Initial render
        switchTab(0)

        // Tab click
        tabScan.setOnClickListener { it.haptic(); switchTab(0) }
        tabSoal.setOnClickListener { it.haptic(); switchTab(1) }

        // Clear handler
        clearBtn.setOnClickListener { v ->
            v.haptic()
            if (activeTab == 0) scanHistory.clear() else quizHistory.clear()
            subtitleTv.text = "${scanHistory.size} scan  ·  ${quizHistory.size} soal"
            switchTab(activeTab)   // refresh konten
        }

        // ── Window params ─────────────────────────────────────────────
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT, type,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.CENTER }

        val historyBg = Ui.grad(
            intArrayOf(Ui.alpha(Ui.mix(pal.bg, pal.surfaceHi, 0.6f), 252), Ui.alpha(pal.bgDeep, 254)),
            GradientDrawable.Orientation.TOP_BOTTOM, dp(22).toFloat(), Ui.alpha(accent, 100), dp(1)
        )
        val root = wrapScalablePanel(content, rootW, accent, pal.accent2, "scale_history", historyBg, params, dp(22).toFloat(), dp(28).toFloat())

        // Pop-in animasi (alpha/scale di-set SEBELUM addView agar tidak ada kedipan)
        root.alpha = 0f; root.scaleX = 0.84f; root.scaleY = 0.84f
        try { wm.addView(root, params) } catch (_: Exception) { return }

        // Drag
        var dxH = 0f; var dyH = 0f; var sxH = 0; var syH = 0
        header.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { dxH = e.rawX; dyH = e.rawY; sxH = params.x; syH = params.y }
                MotionEvent.ACTION_MOVE -> {
                    params.x = sxH + (e.rawX - dxH).toInt()
                    params.y = syH + (e.rawY - dyH).toInt()
                    try { wm.updateViewLayout(root, params) } catch (_: Exception) {}
                }
            }
            true
        }

        // Helper dismiss dengan animasi
        fun dismissHistory(andThen: (() -> Unit)? = null) {
            root.animate().alpha(0f).scaleX(0.88f).scaleY(0.88f).setDuration(180)
                .setInterpolator(android.view.animation.AccelerateInterpolator(1.4f))
                .withEndAction {
                    root.visibility = View.GONE; try { wm.removeView(root) } catch (_: Exception) {}
                    andThen?.invoke()
                }.start()
        }

        // Tombol BACK → tutup riwayat, buka menu utama kembali
        backBtnHistory.setOnClickListener {
            it.haptic()
            backToMenu(root)
        }

        // Tombol X → tutup saja (tanpa buka menu)
        closeBtn.setOnClickListener {
            it.haptic()
            dismissHistory()
        }

        root.animate().alpha(1f).scaleX(1f).scaleY(1f)
            .setDuration(280).setInterpolator(android.view.animation.OvershootInterpolator(1.5f)).start()
    }

    /** "JUDUL • keterangan" jadi judul tebal berwarna dan keterangan di baris bawahnya. */
    private fun statusText(message: String): CharSequence {
        val title = message.substringBefore(" • ")
        val detail = message.substringAfter(" • ", "")
        val color = if (title.contains("GAGAL")) Color.rgb(255, 110, 110) else currentAccent()
        val out = android.text.SpannableStringBuilder(title)
        val flags = android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        out.setSpan(android.text.style.ForegroundColorSpan(color), 0, out.length, flags)
        out.setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), 0, out.length, flags)
        if (detail.isNotEmpty()) out.append("\n").append(detail)
        return out
    }

    private fun update(message: String) {
        handler.post {
            status?.let {
                it.text = statusText(message)
                it.animate().cancel()
                it.alpha = 0.35f
                it.animate().alpha(1f).setDuration(240).start()
            }
        }
    }
    private fun rounded(color: Int, stroke: Int, width: Int) = GradientDrawable().apply {
        setColor(color); cornerRadius = dp(13).toFloat(); setStroke(dp(width), stroke)
    }
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    /** Decode foto dari disk dalam ukuran diperkecil (hemat memori) buat thumbnail database motif. */
    private fun decodeSampledBitmap(path: String, reqWidth: Int, reqHeight: Int): android.graphics.Bitmap? {
        return try {
            val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeFile(path, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sample = 1
            var halfW = bounds.outWidth / 2
            var halfH = bounds.outHeight / 2
            while ((halfW / sample) >= reqWidth && (halfH / sample) >= reqHeight) sample *= 2
            val opts = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
            android.graphics.BitmapFactory.decodeFile(path, opts)
        } catch (_: Exception) { null }
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        openOverlays.forEach { try { wm.removeView(it) } catch (_: Exception) {} }
        openOverlays.clear()
        voiceEnabled = false
        unmuteVoiceBeep()
        try { scanningOverlay?.let { wm.removeView(it) } } catch (_: Exception) {}
        scanningOverlay = null
        try { notDetectedOverlay?.let { wm.removeView(it) } } catch (_: Exception) {}
        notDetectedOverlay = null
        tts?.stop(); tts?.shutdown()
        soundPool?.release()
        speechRecognizer?.destroy()
        captureActive = false
        scope.cancel()
        try { bubble?.let { wm.removeView(it) } } catch (_: Exception) {}
        try { panel?.let { wm.removeView(it) } } catch (_: Exception) {}
        // BUG FIX: kalau service ini mati (mis. screen capture dihentikan) selagi panel
        // Scan Motif masih kebuka, window-nya sebelumnya gak pernah dilepas dari
        // WindowManager — bikin leak (dan bisa nge-crash service berikutnya kalau coba
        // nambah window baru dengan token yang udah mati / BadTokenException).
        try { motifPanelRoot?.let { wm.removeView(it) } } catch (_: Exception) {}
        motifPanelRoot = null
        endRegionSelect()
        disableTapWatcher()
        teardownCapture()
        super.onDestroy()
    }
}
