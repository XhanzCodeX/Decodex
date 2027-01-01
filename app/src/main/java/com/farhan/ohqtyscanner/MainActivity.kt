package com.farhan.ohqtyscanner

import android.animation.ValueAnimator
import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnLayout
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import android.content.pm.PackageManager

class MainActivity : Activity() {

    private val requestCode = 901
    private val handler = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("scanner_ai_settings", MODE_PRIVATE) }

    private var style = 0
    private lateinit var p: Ui.Palette

    private lateinit var info: TypewriterTextView
    private lateinit var scroll: ScrollView
    private lateinit var statusDot: PulseDot
    private lateinit var statusChip: TextView
    private lateinit var progressLabel: TextView
    private lateinit var stopBtn: View
    private val segments = mutableListOf<View>()
    private val permRows = mutableListOf<PermRow>()
    private val loops = mutableListOf<ValueAnimator>()
    private var firstResume = true

    private class PermRow(val root: View, val trailBox: FrameLayout, val trailIcon: IconView)

    private val danger = Color.rgb(255, 92, 110)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Layar pembuka tiap aplikasi dibuka dari ikon (tidak saat layar dibuat ulang, mis. ganti tema).
        // Tidak memakai penanda statis: proses tetap hidup karena layanan scanner/aksesibilitas.
        if (savedInstanceState == null && intent?.action == android.content.Intent.ACTION_MAIN) {
            val accent = Ui.palette(prefs.getInt("menu_style", 0).coerceIn(0, Ui.themeNames.lastIndex)).accent
            (window.decorView as android.view.ViewGroup).addView(
                SplashView(this, accent), android.view.ViewGroup.LayoutParams(-1, -1)
            )
        }
        style = prefs.getInt("menu_style", 0).coerceIn(0, Ui.themeNames.lastIndex)
        p = Ui.palette(style)

        // Edge-to-edge: konten tampil di bawah status/navigation bar, padding disesuaikan lewat insets.
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        // Tema terang: ikon status bar dibuat gelap supaya kelihatan.
        if (androidx.core.graphics.ColorUtils.calculateLuminance(Ui.palette(prefs.getInt("menu_style", 0)).bg) > 0.5) {
            window.decorView.post {
                @Suppress("DEPRECATION")
                window.decorView.systemUiVisibility = window.decorView.systemUiVisibility or
                    View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
            }
        }
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }

        val root = FrameLayout(this).apply {
            background = Ui.grad(intArrayOf(p.bg, p.bgDeep), GradientDrawable.Orientation.TOP_BOTTOM, 0f)
        }

        // Cahaya aurora lembut di atas (bernapas pelan)
        val auroraA = glowBlob(0.12f, 0f, 360f, Ui.alpha(p.accent, 64), Ui.alpha(p.accent2, 16))
        val auroraB = glowBlob(0.95f, 0.30f, 260f, Ui.alpha(p.accent2, 40), Ui.alpha(p.accent, 8))
        root.addView(auroraA, FrameLayout.LayoutParams(-1, dp(520)))
        root.addView(auroraB, FrameLayout.LayoutParams(-1, dp(520)))
        loops += auroraA.loopAnimator(5200L) { auroraA.alpha = 0.7f + 0.3f * it }
        loops += auroraB.loopAnimator(7000L) { auroraB.alpha = 0.55f + 0.45f * it }

        root.addView(MatrixRainView(this).apply {
            alpha = 0.09f; frameDelay = 80L; setColor(p.accent)
        }, FrameLayout.LayoutParams(-1, -1))

        scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            clipToPadding = false
            isFillViewport = true
        }
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(28))
        }
        // Responsif: di layar lebar (tablet) konten dibatasi dan diposisikan di tengah.
        val maxW = minOf(resources.displayMetrics.widthPixels, dp(560))
        scroll.addView(column, FrameLayout.LayoutParams(maxW, -2, Gravity.CENTER_HORIZONTAL))
        root.addView(scroll, FrameLayout.LayoutParams(-1, -1))

        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            scroll.setPadding(0, bars.top, 0, bars.bottom)
            insets
        }

        val sections = mutableListOf<View>()
        fun add(v: View, topMargin: Int = 0) {
            column.addView(v, LinearLayout.LayoutParams(-1, -2).also { it.topMargin = topMargin })
            sections += v
        }

        add(buildHero())
        add(sectionLabel("SYSTEM STATUS"), dp(28))
        add(buildStatusCard(), dp(10))
        add(sectionLabel("IZIN DIPERLUKAN"), dp(26))
        add(buildPermission(IconView.Icon.LAYERS, "Floating Window", "Diperlukan untuk tampil overlay") {
            if (!Settings.canDrawOverlays(this))
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            else info.typeText("Izin floating window sudah aktif.")
        }, dp(10))
        add(buildPermission(IconView.Icon.ACCESS, "Accessibility", "Scroll & baca konten layar") {
            info.typeText("Cari Decodex di daftar layanan, lalu aktifkan.")
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }, dp(10))
        add(buildPermission(IconView.Icon.CAPTURE, "Screen Capture", "Izinkan tangkap layar") {
            if (!Settings.canDrawOverlays(this))
                info.typeText("Aktifkan floating window terlebih dahulu.")
            else {
                val mgr = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                startActivityForResult(captureIntent(mgr), requestCode)
            }
        }, dp(10))
        add(buildDbLogin(), dp(22))
        add(buildStopButton(), dp(14))
        add(buildFooter(), dp(36))

        setContentView(root)

        refreshStates()
        info.setTextInstant("")

        // Animasi masuk: tiap bagian naik & muncul bergantian
        sections.forEachIndexed { i, v ->
            v.alpha = 0f
            v.translationY = dp(26).toFloat()
            v.animate().alpha(1f).translationY(0f)
                .setStartDelay(60L + i * 70L).setDuration(520)
                .setInterpolator(DecelerateInterpolator(2.2f)).start()
        }
    }

    override fun onResume() {
        super.onResume()
        renderGate()
        UpdateGate.refresh(this) { renderGate() }
        val saved = prefs.getInt("menu_style", 0).coerceIn(0, Ui.themeNames.lastIndex)
        if (saved != style) { recreate(); return }   // tema diganti dari Pengaturan
        loops.forEach { it.resume() }
        if (ContextCompat.checkSelfPermission(this, android.Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this,
                arrayOf(android.Manifest.permission.RECORD_AUDIO), 902)
        }
        refreshStates()
        if (firstResume) {
            firstResume = false
            handler.postDelayed({ info.typeText(idleMessage()) }, 380L)
        }
    }

    override fun onPause() {
        loops.forEach { it.pause() }
        super.onPause()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        gateDialog?.dismiss()
        gateDialog = null
        super.onDestroy()
    }

    // ── State izin ────────────────────────────────────────────────────
    private fun isAccessibilityOn(): Boolean {
        val enabled = Settings.Secure.getString(
            contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        return enabled.split(':').any {
            it.contains(packageName, ignoreCase = true) && it.contains("ScrollAccessibilityService", ignoreCase = true)
        }
    }

    private fun idleMessage() =
        if (ScannerService.captureActive)
            "Buka CloudSuite, lalu ketuk bubble AI."
        else "Siapkan izin untuk mengaktifkan floating scanner."

    private fun refreshStates() {
        val states = listOf(
            Settings.canDrawOverlays(this), isAccessibilityOn(), ScannerService.captureActive
        )
        states.forEachIndexed { i, ok -> setGranted(permRows[i], ok) }
        val n = states.count { it }
        progressLabel.text = "$n/3 IZIN"
        segments.forEachIndexed { i, s ->
            s.background = Ui.rect(if (i < n) p.accent else Ui.alpha(p.text, 28), dp(3).toFloat())
        }
        val active = ScannerService.captureActive
        statusChip.text = if (active) "SCANNER AKTIF" else "STANDBY"
        statusChip.setTextColor(if (active) p.accent else Ui.alpha(p.text, 150))
        statusDot.dotColor = if (active) p.accent else Ui.alpha(p.text, 110)
        stopBtn.animate().alpha(if (active) 1f else 0.45f).setDuration(200).start()
    }

    private fun setGranted(row: PermRow, granted: Boolean) {
        row.trailBox.background =
            if (granted) Ui.rect(p.accent, dp(14).toFloat())
            else Ui.rect(Ui.alpha(p.text, 18), dp(14).toFloat())
        row.trailIcon.sw = if (granted) 3f else 2.4f
        row.trailIcon.set(
            if (granted) IconView.Icon.CHECK else IconView.Icon.CHEVRON,
            if (granted) p.onAccent else Ui.alpha(p.text, 150)
        )
    }

    // ── Hero ──────────────────────────────────────────────────────────
    private fun buildHero(): View {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(LightningLogoView(this, p.accent).apply {
            setImageBitmap(Logo.themed(resources, p.accent))
            adjustViewBounds = true
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            contentDescription = "DECODEX"
        }, LinearLayout.LayoutParams(-1, -2))

        col.addView(TextView(this).apply {
            text = "V3.5  ·  MATRIX EDITION"
            textSize = 9.5f
            setTextColor(Ui.alpha(p.text, 170))
            letterSpacing = 0.2f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(dp(14), dp(7), dp(14), dp(7))
            background = Ui.rect(Ui.alpha(p.accent, 20), dp(20).toFloat(), Ui.alpha(p.accent, 60), dp(1))
        }, LinearLayout.LayoutParams(-2, -2).also { it.topMargin = dp(18) })
        return col
    }

    // ── Status ────────────────────────────────────────────────────────
    private fun glass(radius: Int, strong: Boolean = false) = Ui.grad(
        intArrayOf(Ui.alpha(p.surfaceHi, if (strong) 235 else 205), Ui.alpha(p.surface, if (strong) 225 else 195)),
        GradientDrawable.Orientation.TOP_BOTTOM, dp(radius).toFloat(), Ui.alpha(p.accent, 52), dp(1)
    )

    private fun buildStatusCard(): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(14))
            background = glass(18, strong = true)
        }

        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        statusDot = PulseDot(this, p.accent)
        top.addView(statusDot, LinearLayout.LayoutParams(dp(16), dp(16)).also { it.marginEnd = dp(10) })
        statusChip = TextView(this).apply {
            textSize = 15f
            letterSpacing = 0.06f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }
        top.addView(statusChip)
        progressLabel = TextView(this).apply {
            textSize = 10f
            letterSpacing = 0.1f
            setTextColor(p.accent)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            background = Ui.rect(Ui.alpha(p.accent, 28), dp(10).toFloat())
        }
        top.addView(progressLabel)
        card.addView(top)

        info = TypewriterTextView(this).apply {
            textSize = 11.5f
            setTextColor(Ui.alpha(p.text, 215))
            setLineSpacing(0f, 1.3f)
        }
        card.addView(info, LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(6) })

        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for (i in 0 until 3) {
            val seg = View(this)
            segments += seg
            bar.addView(seg, LinearLayout.LayoutParams(0, dp(4), 1f).also {
                if (i > 0) it.marginStart = dp(6)
            })
        }
        card.addView(bar, LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(10) })
        return card
    }

    // ── Izin ──────────────────────────────────────────────────────────
    private fun buildPermission(
        icon: IconView.Icon, title: String, sub: String, action: () -> Unit
    ): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(14))
            isClickable = true; isFocusable = true
            background = Ui.ripple(Ui.alpha(p.accent, 60), glass(18), dp(18).toFloat())
            pressable(0.97f)
            setOnClickListener { it.haptic(); action() }
        }
        val iconBox = FrameLayout(this).apply {
            background = Ui.rect(Ui.alpha(p.accent, 26), dp(14).toFloat(), Ui.alpha(p.accent, 70), dp(1))
        }
        iconBox.addView(IconView(this, icon, p.accent), FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER))
        row.addView(iconBox, LinearLayout.LayoutParams(dp(46), dp(46)))

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f).also { it.marginStart = dp(14); it.marginEnd = dp(8) }
        }
        col.addView(TextView(this).apply {
            text = title; textSize = 14.5f
            setTextColor(p.text)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        })
        col.addView(TextView(this).apply {
            text = sub; textSize = 11.5f
            setTextColor(Ui.alpha(p.text, 125))
            setPadding(0, dp(3), 0, 0)
        })
        row.addView(col)

        val trailBox = FrameLayout(this)
        val trailIcon = IconView(this, IconView.Icon.CHEVRON, Ui.alpha(p.text, 150), 2.4f)
        trailBox.addView(trailIcon, FrameLayout.LayoutParams(dp(14), dp(14), Gravity.CENTER))
        row.addView(trailBox, LinearLayout.LayoutParams(dp(28), dp(28)))

        permRows += PermRow(row, trailBox, trailIcon)
        return row
    }

    // ── Tombol matikan ────────────────────────────────────────────────
    private fun buildStopButton(): View {
        val btn = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            isClickable = true; isFocusable = true
            background = Ui.ripple(
                Ui.alpha(danger, 60),
                Ui.grad(
                    intArrayOf(Ui.alpha(danger, 40), Ui.alpha(danger, 16)),
                    GradientDrawable.Orientation.TOP_BOTTOM, dp(18).toFloat(), Ui.alpha(danger, 100), dp(1)
                ),
                dp(18).toFloat()
            )
            pressable(0.97f)
            setOnClickListener {
                it.haptic()
                stopService(Intent(this@MainActivity, ScannerService::class.java))
                info.typeText("Floating scanner dimatikan.")
                handler.postDelayed({ refreshStates() }, 350L)
            }
        }
        btn.addView(IconView(this, IconView.Icon.STOP, danger),
            LinearLayout.LayoutParams(dp(14), dp(14)).also { it.marginEnd = dp(12) })
        btn.addView(TextView(this).apply {
            text = "MATIKAN SCANNER"; textSize = 12.5f
            setTextColor(danger)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            letterSpacing = 0.12f
        })
        stopBtn = btn
        btn.minimumHeight = dp(56)
        return btn
    }

    // ── Footer ────────────────────────────────────────────────────────
    private fun buildFooter(): View {
        val bold = Typeface.create("sans-serif-medium", Typeface.BOLD)
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, dp(6), 0, dp(8))
            isClickable = true
            setOnClickListener { showDeveloperDialog() }
            addView(View(this@MainActivity).apply { setBackgroundColor(Ui.alpha(p.accent, 110)) },
                LinearLayout.LayoutParams(dp(40), dp(2)))
            addView(TextView(this@MainActivity).apply {
                text = "DEVELOPED BY"; textSize = 9.5f; letterSpacing = 0.32f; gravity = Gravity.CENTER
                setTextColor(Ui.alpha(p.text, 110))
            }, LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(14) })
            addView(TextView(this@MainActivity).apply {
                text = "Farhan Kautsar"; textSize = 19f; letterSpacing = 0.04f; gravity = Gravity.CENTER
                setTextColor(p.text); typeface = bold
            }, LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(4) })
            addView(TextView(this@MainActivity).apply {
                text = "Info project & tim  ›"; textSize = 11.5f; gravity = Gravity.CENTER
                setTextColor(p.accent)
            }, LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(6) })
        }
    }

    private fun showDeveloperDialog() {
        val dialog = android.app.Dialog(this)
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        val bold = Typeface.create("sans-serif-medium", Typeface.BOLD)
        fun label(value: String, size: Float, color: Int, strong: Boolean = false) = TextView(this).apply {
            text = value; textSize = size
            setTextColor(color)
            if (strong) typeface = bold
        }
        val muted = Ui.alpha(p.text, 135)
        val line = Ui.alpha(p.text, 24)
        fun rule(parent: LinearLayout) = parent.addView(
            View(this).apply { setBackgroundColor(line) }, LinearLayout.LayoutParams(-1, dp(1))
        )

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = Ui.rect(p.bgDeep, dp(20).toFloat(), Ui.alpha(p.accent, 80), dp(1))
        }

        // Kepala tetap di atas, tidak ikut tergulung.
        val head = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18), dp(16), dp(10), dp(16))
        }
        val who = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        who.addView(label("Farhan Kautsar", 18f, p.text, true))
        who.addView(label("Developer  •  Decodex", 11f, p.accent))
        head.addView(who, LinearLayout.LayoutParams(0, -2, 1f))
        head.addView(label("✕", 16f, muted).apply {
            gravity = Gravity.CENTER
            setOnClickListener { dialog.dismiss() }
        }, LinearLayout.LayoutParams(dp(40), dp(40)))
        root.addView(head)
        rule(root)

        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(16), dp(18), dp(18))
        }
        body.addView(label("Project ini dibuat oleh Farhan Kautsar.", 12.5f, Ui.alpha(p.text, 200)))

        fun section(title: String): LinearLayout {
            body.addView(label(title, 10f, p.accent, true).apply { letterSpacing = 0.18f },
                LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(18); it.bottomMargin = dp(8) })
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), 0, dp(14), 0)
                background = Ui.rect(Ui.alpha(p.text, 9), dp(12).toFloat(), line, dp(1))
            }
            body.addView(card, LinearLayout.LayoutParams(-1, -2))
            return card
        }
        fun tableRow(card: LinearLayout, key: String, value: String, onClick: (() -> Unit)? = null) {
            if (card.childCount > 0) rule(card)
            val row = LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(11), 0, dp(11))
                if (onClick != null) setOnClickListener { onClick() }
            }
            row.addView(label(key, 11.5f, muted), LinearLayout.LayoutParams(dp(92), -2))
            row.addView(label(value, 12.5f, p.text, true), LinearLayout.LayoutParams(0, -2, 1f))
            if (onClick != null) row.addView(label("↗", 13f, p.accent))
            card.addView(row)
        }

        val team = section("TEAM NON HPL")
        tableRow(team, "Leader", "Jayadi")
        tableRow(team, "Operator CC", "Farhan, Tesar")
        tableRow(team, "Isi Ulang", "Andi, Raka")
        tableRow(team, "Operator Alat", "Rudini, Dimas")

        val contacts = section("CONTACT DEVELOPER")
        // Kalau file logo resmi ditaruh di res/drawable-nodpi, itu yang dipakai.
        fun contactRow(file: String, glyph: String, name: String, value: String, link: String) {
            if (contacts.childCount > 0) rule(contacts)
            val row = LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(10), 0, dp(10))
                setOnClickListener { UpdateGate.openLink(this@MainActivity, link) }
            }
            val id = resources.getIdentifier(file, "drawable", packageName)
            val icon: View =
                if (id != 0) android.widget.ImageView(this).apply { setImageResource(id) }
                else label(glyph, 15f, p.accent, true).apply { gravity = Gravity.CENTER }
            row.addView(icon, LinearLayout.LayoutParams(dp(26), dp(26)))
            val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            texts.addView(label(name, 10f, muted))
            texts.addView(label(value, 12.5f, p.text, true).apply { maxLines = 1 })
            row.addView(texts, LinearLayout.LayoutParams(0, -2, 1f).also { it.marginStart = dp(12) })
            row.addView(label("↗", 13f, p.accent))
            contacts.addView(row)
        }
        contactRow("logo_gmail", "✉", "Gmail", "farhankautsar89@gmail.com", "mailto:farhankautsar89@gmail.com")
        contactRow("logo_instagram", "@", "Instagram", "FarhanKautsarr", "https://instagram.com/FarhanKautsarr")
        contactRow("logo_github", "</>", "GitHub", "Xhanzcodex", "https://github.com/Xhanzcodex")
        body.addView(label("Jika ada kendala, contact developer.", 11f, muted).apply { gravity = Gravity.CENTER },
            LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(10) })

        body.addView(label("Thanks To Team", 13f, p.text, true).apply { gravity = Gravity.CENTER },
            LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(20) })
        body.addView(label("Thanks to Risca Nofembri, support me always.", 11.5f, p.accent).apply {
            gravity = Gravity.CENTER
        }, LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(4) })

        val maxH = (resources.displayMetrics.heightPixels * 0.72).toInt()
        val scroll = object : android.widget.ScrollView(this) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                super.onMeasure(widthMeasureSpec,
                    View.MeasureSpec.makeMeasureSpec(maxH, View.MeasureSpec.AT_MOST))
            }
        }
        scroll.addView(body)
        root.addView(scroll)

        dialog.setContentView(root)
        dialog.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
        dialog.show()
        dialog.window?.setLayout((resources.displayMetrics.widthPixels * 0.9).toInt(), -2)
    }

    // ── Kunci maintenance / update ────────────────────────────────────
    private var gateDialog: android.app.Dialog? = null
    private var gateBlock: UpdateGate.Block? = null

    /** Selama layar kunci tampil, status dicek sendiri tiap menit supaya terbuka tanpa diketuk. */
    private val gatePoll = object : Runnable {
        override fun run() {
            if (gateDialog?.isShowing != true) return
            UpdateGate.refresh(this@MainActivity) {
                renderGate()
                if (gateDialog?.isShowing == true) {
                    handler.removeCallbacks(this)
                    handler.postDelayed(this, 60_000)
                }
            }
        }
    }

    /** Tiga kontak developer dengan logonya, dipakai di layar maintenance. */
    private fun buildContacts(): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(4), dp(14), dp(4))
            background = Ui.rect(Ui.alpha(p.text, 10), dp(14).toFloat(), Ui.alpha(p.text, 26), dp(1))
        }
        listOf(
            Triple("logo_gmail", "farhankautsar89@gmail.com", "mailto:farhankautsar89@gmail.com"),
            Triple("logo_instagram", "FarhanKautsarr", "https://instagram.com/FarhanKautsarr"),
            Triple("logo_github", "Xhanzcodex", "https://github.com/Xhanzcodex")
        ).forEach { (logo, value, link) ->
            val row = LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(9), 0, dp(9))
                setOnClickListener { UpdateGate.openLink(this@MainActivity, link) }
            }
            val id = resources.getIdentifier(logo, "drawable", packageName)
            row.addView(android.widget.ImageView(this).apply { if (id != 0) setImageResource(id) },
                LinearLayout.LayoutParams(dp(22), dp(22)))
            row.addView(TextView(this).apply {
                text = value; textSize = 12f; maxLines = 1
                setTextColor(p.text)
            }, LinearLayout.LayoutParams(0, -2, 1f).also { it.marginStart = dp(12) })
            row.addView(TextView(this).apply { text = "↗"; setTextColor(p.accent) })
            card.addView(row)
        }
        return card
    }

    private fun renderGate() {
        if (isFinishing || isDestroyed) return
        val block = UpdateGate.current(this)
        if (block == gateBlock && gateDialog?.isShowing == true) return
        gateDialog?.dismiss()
        gateDialog = null
        gateBlock = block
        if (block == null) return

        val done = block.canUpdate
        val bold = Typeface.create("sans-serif-medium", Typeface.BOLD)
        val dialog = android.app.Dialog(this, android.R.style.Theme_Translucent_NoTitleBar)
        dialog.setCancelable(false)
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(26), dp(24), dp(26), dp(20))
            background = android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Ui.mix(p.bgDeep, p.accent, 0.10f), p.bgDeep, p.bgDeep)
            )
            isClickable = true
        }
        fun text(value: String, size: Float, color: Int, top: Int, strong: Boolean = false) =
            TextView(this).apply {
                text = value; textSize = size; gravity = Gravity.CENTER
                setTextColor(color)
                if (strong) typeface = bold
                setLineSpacing(dp(3).toFloat(), 1f)
                page.addView(this, LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(top) })
            }
        fun space() = page.addView(View(this), LinearLayout.LayoutParams(1, 0, 1f))

        space()
        // Lambang: cincin berlapis; berputar selama maintenance, diam kalau sudah selesai.
        val badge = android.widget.FrameLayout(this).apply {
            background = Ui.rect(Ui.alpha(p.accent, 16), dp(56).toFloat(), Ui.alpha(p.accent, 45), dp(1))
        }
        val inner = android.widget.FrameLayout(this).apply {
            background = Ui.rect(Ui.alpha(p.accent, 34), dp(48).toFloat(), Ui.alpha(p.accent, 130), dp(1))
        }
        val icon = IconView(this, if (done) IconView.Icon.CHECK else IconView.Icon.RESET, p.accent, 2.4f)
        inner.addView(icon, android.widget.FrameLayout.LayoutParams(dp(44), dp(44), Gravity.CENTER))
        badge.addView(inner, android.widget.FrameLayout.LayoutParams(dp(78), dp(78), Gravity.CENTER))
        page.addView(badge, LinearLayout.LayoutParams(dp(112), dp(112)))
        if (!done) {
            val spin = android.animation.ObjectAnimator.ofFloat(icon, View.ROTATION, 0f, 360f).apply {
                duration = 2400
                repeatCount = android.animation.ValueAnimator.INFINITE
                interpolator = android.view.animation.LinearInterpolator()
                start()
            }
            dialog.setOnDismissListener { spin.cancel() }
        }

        text(if (done) "PEMBARUAN TERSEDIA" else "SEDANG DALAM PERBAIKAN", 10.5f, p.accent, 26, true)
            .letterSpacing = 0.2f
        text(block.title, 23f, p.text, 10, true)
        text(block.message, 13.5f, Ui.alpha(p.text, 175), 12)

        val info = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(4), dp(16), dp(4))
            background = Ui.rect(Ui.alpha(p.text, 10), dp(14).toFloat(), Ui.alpha(p.text, 26), dp(1))
        }
        fun infoRow(key: String, value: String) {
            val row = LinearLayout(this).apply { setPadding(0, dp(10), 0, dp(10)) }
            row.addView(TextView(this).apply {
                text = key; textSize = 12f
                setTextColor(Ui.alpha(p.text, 140))
            }, LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(TextView(this).apply {
                text = value; textSize = 12f; typeface = bold
                setTextColor(p.text)
            })
            info.addView(row)
        }
        infoRow("Versi terpasang", UpdateGate.installedVersion(this).toString())
        if (done) infoRow("Versi terbaru", UpdateGate.latestVersion(this).toString())
        else infoRow("Status", "Dalam pengerjaan")
        page.addView(info, LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(18) })
        text("CONTACT DEVELOPER", 10f, p.accent, 18, true).letterSpacing = 0.18f
        page.addView(buildContacts(), LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(8) })
        space()

        val button = text(if (done) "Update Aplikasi" else "Cek Status", 14.5f, p.onAccent, 0, true)
        button.setPadding(0, dp(15), 0, dp(15))
        button.background = Ui.rect(p.accent, dp(16).toFloat())
        button.setOnClickListener {
            if (done) UpdateGate.openLink(this, block.link)
            else {
                button.text = "Memeriksa…"
                button.isEnabled = false
                UpdateGate.refresh(this, manual = true) {
                    button.text = "Cek Status"
                    button.isEnabled = true
                    renderGate()
                    val block = UpdateGate.current(this)
                    val answer = UpdateGate.lastError
                        ?: if (block != null && !block.canUpdate) "Masih maintenance. Coba lagi sebentar." else null
                    if (answer != null) android.widget.Toast.makeText(this, answer, android.widget.Toast.LENGTH_LONG).show()
                }
            }
        }
        text("Keluar", 13f, Ui.alpha(p.text, 150), 6).apply {
            setPadding(0, dp(12), 0, dp(4))
            setOnClickListener { finishAffinity() }
        }

        val scroller = android.widget.ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(p.bgDeep)
            addView(page)
        }
        dialog.setContentView(scroller)
        dialog.show()
        dialog.window?.setLayout(-1, -1)
        gateDialog = dialog
        handler.removeCallbacks(gatePoll)
        handler.postDelayed(gatePoll, 60_000)
    }

    // ── Util ──────────────────────────────────────────────────────────
    private fun sectionLabel(text: String): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        row.addView(View(this).apply {
            background = Ui.grad(
                intArrayOf(p.accent, p.accent2), GradientDrawable.Orientation.TOP_BOTTOM, dp(2).toFloat()
            )
        }, LinearLayout.LayoutParams(dp(3), dp(14)).also { it.marginEnd = dp(10) })
        row.addView(TextView(this).apply {
            this.text = text; textSize = 10f
            setTextColor(Ui.alpha(p.text, 140))
            letterSpacing = 0.24f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        })
        return row
    }

    private fun glowBlob(cx: Float, cy: Float, radiusDp: Float, c1: Int, c2: Int): View = View(this).apply {
        background = GradientDrawable().apply {
            gradientType = GradientDrawable.RADIAL_GRADIENT
            gradientRadius = radiusDp * resources.displayMetrics.density
            setGradientCenter(cx, cy)
            colors = intArrayOf(c1, c2, Color.TRANSPARENT)
        }
    }

    // ── Login database ────────────────────────────────────────────────
    private fun buildDbLogin(): View {
        DbAuth.init(this)
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(14))
            isClickable = true; isFocusable = true
            background = Ui.ripple(Ui.alpha(p.accent, 60), glass(18), dp(18).toFloat())
            pressable(0.97f)
        }
        val iconBox = FrameLayout(this).apply {
            background = Ui.rect(Ui.alpha(p.accent, 26), dp(14).toFloat(), Ui.alpha(p.accent, 70), dp(1))
        }
        iconBox.addView(IconView(this, IconView.Icon.LAYERS, p.accent), FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER))
        row.addView(iconBox, LinearLayout.LayoutParams(dp(46), dp(46)))
        val title = TextView(this).apply {
            text = "Database Motif"; textSize = 14.5f
            setTextColor(p.text)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        }
        val sub = TextView(this).apply {
            textSize = 11.5f; maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
            setTextColor(Ui.alpha(p.text, 140))
            setPadding(0, dp(3), 0, 0)
        }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(title)
        col.addView(sub)
        row.addView(col, LinearLayout.LayoutParams(0, -2, 1f).also { it.marginStart = dp(14); it.marginEnd = dp(8) })
        val pill = TextView(this).apply {
            textSize = 11f; letterSpacing = 0.1f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setPadding(dp(14), dp(8), dp(14), dp(8))
        }
        row.addView(pill)

        fun refresh() {
            val logged = DbAuth.email.isNotEmpty()
            sub.text = if (logged) "Admin  ·  ${DbAuth.email}" else "Login untuk mengelola motif"
            pill.text = if (logged) "KELUAR" else "MASUK"
            pill.setTextColor(if (logged) p.accent else p.onAccent)
            pill.background = if (logged) Ui.rect(Ui.alpha(p.accent, 24), dp(20).toFloat(), Ui.alpha(p.accent, 130), dp(1))
                else Ui.rect(p.accent, dp(20).toFloat())
        }
        refresh()
        row.setOnClickListener {
            it.haptic()
            showDbDialog { refresh() }
        }
        return row
    }

    /** Dialog login / keluar dengan warna tema. */
    private fun showDbDialog(done: () -> Unit) {
        val logged = DbAuth.email.isNotEmpty()
        val dialog = android.app.Dialog(this)
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(22), dp(22), dp(18))
            background = Ui.rect(p.surface, dp(22).toFloat(), Ui.alpha(p.accent, 110), dp(1))
        }
        fun label(value: String, size: Float, color: Int) = TextView(this).apply {
            text = value; textSize = size; setTextColor(color)
        }
        box.addView(label(if (logged) "Keluar dari akun?" else "Login Database", 18f, p.text).apply {
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        })
        box.addView(label(
            if (logged) DbAuth.email else "Khusus admin untuk tambah, ubah, dan hapus motif.",
            12f, Ui.alpha(p.text, 150)
        ).apply { setPadding(0, dp(6), 0, dp(8)) })

        fun field(tip: String, type: Int) = android.widget.EditText(this).apply {
            hint = tip; textSize = 14f; setSingleLine()
            inputType = android.text.InputType.TYPE_CLASS_TEXT or type
            setTextColor(p.text); setHintTextColor(Ui.alpha(p.text, 100))
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = Ui.rect(p.surfaceHi, dp(12).toFloat(), Ui.alpha(p.accent, 60), dp(1))
            box.addView(this, LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(10) })
        }
        val mail = if (logged) null else field("Email", android.text.InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS)
        val pass = if (logged) null else field("Password", android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD)

        fun button(value: String, filled: Boolean) = label(value, 13f, if (filled) p.onAccent else Ui.alpha(p.text, 190)).apply {
            gravity = Gravity.CENTER
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            isClickable = true
            background = if (filled) Ui.rect(p.accent, dp(14).toFloat())
                else Ui.rect(p.surfaceHi, dp(14).toFloat(), Ui.alpha(p.text, 30), dp(1))
        }
        val cancel = button("Batal", false)
        val ok = button(if (logged) "Keluar" else "Masuk", true)
        val actions = LinearLayout(this)
        actions.addView(cancel, LinearLayout.LayoutParams(0, dp(46), 1f))
        actions.addView(ok, LinearLayout.LayoutParams(0, dp(46), 1f).also { it.marginStart = dp(10) })
        box.addView(actions, LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(18) })

        cancel.setOnClickListener { dialog.dismiss() }
        ok.setOnClickListener {
            if (logged) {
                DbAuth.logout()
                done()
                dialog.dismiss()
            } else {
                val m = mail?.text.toString().trim()
                val pw = pass?.text.toString()
                if (m.isNotEmpty() && pw.isNotEmpty()) {
                    ok.isEnabled = false
                    ok.text = "Memproses..."
                    Thread {
                        val error = DbAuth.login(m, pw)
                        runOnUiThread {
                            if (isDestroyed) return@runOnUiThread
                            android.widget.Toast.makeText(this, error ?: "Login berhasil", android.widget.Toast.LENGTH_LONG).show()
                            if (error == null) {
                                done()
                                dialog.dismiss()
                            } else {
                                ok.isEnabled = true
                                ok.text = "Masuk"
                            }
                        }
                    }.start()
                }
            }
        }
        dialog.setContentView(box)
        dialog.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(0))
        dialog.show()
        dialog.window?.setLayout((resources.displayMetrics.widthPixels * 0.88f).toInt(), -2)
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    companion object {
        /**
         * Android 14+ mengizinkan pengguna memilih "satu aplikasi" saja; capture
         * lalu otomatis berhenti begitu aplikasi itu ditutup/ditinggalkan.
         * Paksa mode layar penuh agar capture tidak berhenti sendiri.
         */
        fun captureIntent(mgr: MediaProjectionManager): Intent =
            if (Build.VERSION.SDK_INT >= 34)
                mgr.createScreenCaptureIntent(android.media.projection.MediaProjectionConfig.createConfigForDefaultDisplay())
            else mgr.createScreenCaptureIntent()
    }

    @Deprecated("Compatibility callback")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == this.requestCode && resultCode == RESULT_OK && data != null) {
            val svc = Intent(this, ScannerService::class.java).apply {
                putExtra("resultCode", resultCode)
                putExtra("projectionData", data)
            }
            startForegroundService(svc)
            info.typeText("Buka CloudSuite, lalu ketuk bubble AI.")
            // Service butuh sesaat untuk benar-benar memulai capture.
            handler.postDelayed({ refreshStates() }, 700L)
            handler.postDelayed({ refreshStates() }, 1800L)
        }
    }
}
