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
        style = prefs.getInt("menu_style", 0).coerceIn(0, 3)
        p = Ui.palette(style)

        // Edge-to-edge: konten tampil di bawah status/navigation bar, padding disesuaikan lewat insets.
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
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
            info.typeText("Cari SCANER AI di daftar layanan, lalu aktifkan.")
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
        add(buildStopButton(), dp(22))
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
        val saved = prefs.getInt("menu_style", 0).coerceIn(0, 3)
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
            "Scanner aktif. Buka CloudSuite, tekan bubble AI, lalu pilih OTOMATIS atau MANUAL."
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
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val tile = FrameLayout(this).apply {
            background = Ui.grad(
                intArrayOf(Ui.alpha(p.accent, 78), Ui.alpha(p.accent2, 22)),
                GradientDrawable.Orientation.TL_BR, dp(18).toFloat(), Ui.alpha(p.accent, 130), dp(1)
            )
        }
        val hex = IconView(this, IconView.Icon.HEX, p.accent, 1.8f)
        tile.addView(hex, FrameLayout.LayoutParams(dp(30), dp(30), Gravity.CENTER))
        loops += hex.loopAnimator(9000L, reverse = false) { hex.rotation = it * 360f }
        loops += tile.loopAnimator(2400L) {
            val s = 1f + 0.035f * it
            tile.scaleX = s; tile.scaleY = s
        }
        row.addView(tile, LinearLayout.LayoutParams(dp(60), dp(60)))

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f).also { it.marginStart = dp(16) }
        }
        val title = GlitchTextView(this).apply {
            text = "SCANER AI"
            textSize = 27f
            setTextColor(p.text)
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            letterSpacing = 0.05f
            setSingleLine(true)
            doOnLayout { v ->
                (v as TextView).paint.shader = LinearGradient(
                    0f, 0f, v.width.toFloat(), 0f, p.text, p.accent, Shader.TileMode.CLAMP
                )
                v.invalidate()
            }
        }
        titleCol.addView(title)
        titleCol.addView(TextView(this).apply {
            text = "ITEM QTY SCANNER"
            textSize = 10f
            setTextColor(Ui.alpha(p.accent, 190))
            letterSpacing = 0.26f
            setPadding(0, dp(4), 0, 0)
        })
        row.addView(titleCol)
        col.addView(row)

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
            setPadding(dp(18), dp(16), dp(18), dp(18))
            background = glass(22, strong = true)
        }

        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        statusDot = PulseDot(this, p.accent)
        top.addView(statusDot, LinearLayout.LayoutParams(dp(16), dp(16)).also { it.marginEnd = dp(10) })
        statusChip = TextView(this).apply {
            textSize = 11.5f
            letterSpacing = 0.14f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }
        top.addView(statusChip)
        progressLabel = TextView(this).apply {
            textSize = 10f
            letterSpacing = 0.1f
            setTextColor(Ui.alpha(p.text, 130))
            typeface = Typeface.MONOSPACE
        }
        top.addView(progressLabel)
        card.addView(top)

        info = TypewriterTextView(this).apply {
            textSize = 13.5f
            setTextColor(Ui.alpha(p.text, 215))
            setLineSpacing(0f, 1.3f)
            minLines = 2
        }
        card.addView(info, LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(14) })

        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for (i in 0 until 3) {
            val seg = View(this)
            segments += seg
            bar.addView(seg, LinearLayout.LayoutParams(0, dp(4), 1f).also {
                if (i > 0) it.marginStart = dp(6)
            })
        }
        card.addView(bar, LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(16) })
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
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(14), dp(16), dp(14))
            background = Ui.rect(Ui.alpha(p.accent, 18), dp(18).toFloat(), Ui.alpha(p.accent, 70), dp(1))
            isClickable = true
            setOnClickListener { showDeveloperDialog() }
        }
        card.addView(TextView(this).apply {
            text = "FK"; textSize = 14f; gravity = Gravity.CENTER
            setTextColor(p.accent)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            background = Ui.rect(Ui.alpha(p.accent, 36), dp(23).toFloat(), Ui.alpha(p.accent, 140), dp(1))
        }, LinearLayout.LayoutParams(dp(46), dp(46)))
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(TextView(this).apply {
            text = "DEVELOPER"; textSize = 9f; letterSpacing = 0.24f
            setTextColor(Ui.alpha(p.text, 120))
        })
        col.addView(TextView(this).apply {
            text = "Farhan Kautsar"; textSize = 15f
            setTextColor(p.text)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        })
        col.addView(TextView(this).apply {
            text = "Ketuk untuk info project & tim"; textSize = 10.5f
            setTextColor(Ui.alpha(p.accent, 170))
        })
        card.addView(col, LinearLayout.LayoutParams(0, -2, 1f).also { it.marginStart = dp(12) })
        card.addView(TextView(this).apply {
            text = "›"; textSize = 24f
            setTextColor(p.accent)
        })
        return card
    }

    private fun showDeveloperDialog() {
        val dialog = android.app.Dialog(this)
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        val bold = Typeface.create("sans-serif-medium", Typeface.BOLD)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }

        fun label(value: String, size: Float, color: Int, strong: Boolean = false) = TextView(this).apply {
            text = value; textSize = size
            setTextColor(color)
            if (strong) typeface = bold
        }
        fun add(view: View, top: Int) =
            root.addView(view, LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(top) })
        fun card() = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(6), dp(14), dp(6))
            background = Ui.rect(Ui.alpha(p.text, 10), dp(16).toFloat(), Ui.alpha(p.accent, 45), dp(1))
        }
        fun badge(value: String, size: Int, filled: Boolean) =
            label(value, size / 3.1f, if (filled) p.onAccent else p.accent, true).apply {
                gravity = Gravity.CENTER
                background = Ui.rect(if (filled) p.accent else Ui.alpha(p.accent, 34), dp(size / 2).toFloat())
                layoutParams = LinearLayout.LayoutParams(dp(size), dp(size))
            }
        fun section(title: String) = add(label(title, 10f, Ui.alpha(p.text, 140), true).apply {
            letterSpacing = 0.22f
        }, 18)

        // Kepala: identitas developer
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(16), dp(20), dp(16), dp(18))
            background = Ui.rect(Ui.alpha(p.accent, 26), dp(18).toFloat(), Ui.alpha(p.accent, 110), dp(1))
        }
        head.addView(badge("FK", 62, true))
        head.addView(label("Farhan Kautsar", 20f, p.text, true).apply {
            gravity = Gravity.CENTER; setPadding(0, dp(10), 0, 0)
        })
        head.addView(label("Project ini dibuat oleh Farhan Kautsar", 11.5f, Ui.alpha(p.text, 150)).apply {
            gravity = Gravity.CENTER; setPadding(0, dp(4), 0, 0)
        })
        add(head, 0)

        section("TEAM NON HPL")
        val team = card()
        listOf(
            "Jayadi" to "Leader",
            "Farhan" to "Operator CC",
            "Tesar" to "Operator CC",
            "Andi" to "Operator Isi Ulang",
            "Raka" to "Operator Isi Ulang",
            "Rudini" to "Operator Alat",
            "Dimas" to "Operator Alat"
        ).forEach { (name, role) ->
            val leader = role == "Leader"
            val row = LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(7), 0, dp(7))
            }
            row.addView(badge(name.take(1), 34, leader))
            row.addView(label(name, 13.5f, p.text, true),
                LinearLayout.LayoutParams(0, -2, 1f).also { it.marginStart = dp(12) })
            row.addView(label(role, 10f, if (leader) p.onAccent else p.accent, true).apply {
                setPadding(dp(10), dp(4), dp(10), dp(4))
                background = Ui.rect(if (leader) p.accent else Ui.alpha(p.accent, 26), dp(10).toFloat())
            })
            team.addView(row)
        }
        add(team, 8)

        section("THANKS TO TEAM")
        val thanks = card()
        thanks.setPadding(dp(14), dp(12), dp(14), dp(12))
        thanks.addView(label("Jika ada kendala, contact developer.", 12.5f, Ui.alpha(p.text, 210)))
        thanks.addView(label("Thanks to Risca Nofembri, support me always.", 12.5f, p.accent).apply {
            setPadding(0, dp(8), 0, 0)
        })
        add(thanks, 8)

        section("CONTACT DEVELOPER")
        val contacts = card()
        listOf(
            Triple("Gmail", "farhankautsar89@gmail.com", "mailto:farhankautsar89@gmail.com"),
            Triple("Instagram", "Farhan_kautsarr", "https://instagram.com/Farhan_kautsarr"),
            Triple("GitHub", "Xhanzcodex", "https://github.com/Xhanzcodex")
        ).forEach { (name, value, link) ->
            val row = LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(9), 0, dp(9))
                isClickable = true
                setOnClickListener { UpdateGate.openLink(this@MainActivity, link) }
            }
            row.addView(badge(name.take(1), 34, false))
            val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            col.addView(label(name, 10f, Ui.alpha(p.text, 130)))
            col.addView(label(value, 13f, p.text, true))
            row.addView(col, LinearLayout.LayoutParams(0, -2, 1f).also { it.marginStart = dp(12) })
            row.addView(label("›", 20f, p.accent))
            contacts.addView(row)
        }
        add(contacts, 8)

        add(label("Tutup", 13.5f, p.onAccent, true).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(13), 0, dp(13))
            background = Ui.rect(p.accent, dp(14).toFloat())
            setOnClickListener { dialog.dismiss() }
        }, 18)

        val scroll = android.widget.ScrollView(this).apply {
            background = Ui.rect(p.bgDeep, dp(24).toFloat(), Ui.alpha(p.accent, 90), dp(1))
            clipToOutline = true
            isVerticalScrollBarEnabled = false
            addView(root)
        }
        dialog.setContentView(scroll)
        dialog.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
        dialog.show()
        dialog.window?.setLayout((resources.displayMetrics.widthPixels * 0.92).toInt(), -2)
    }

    // ── Kunci maintenance / update ────────────────────────────────────
    private var gateDialog: android.app.Dialog? = null

    private fun renderGate() {
        if (isFinishing || isDestroyed) return
        gateDialog?.dismiss()
        gateDialog = null
        val block = UpdateGate.current(this) ?: return
        val dialog = android.app.Dialog(this)
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        dialog.setCancelable(false)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(24), dp(22), dp(18))
            background = Ui.rect(p.bgDeep, dp(22).toFloat(), Ui.alpha(p.accent, 120), dp(1))
        }
        fun line(value: String, size: Float, color: Int, top: Int) = TextView(this).apply {
            text = value; textSize = size; gravity = Gravity.CENTER
            setTextColor(color)
            box.addView(this, LinearLayout.LayoutParams(-1, -2).also { it.topMargin = dp(top) })
        }
        line(block.title, 18f, p.accent, 0)
        line(block.message, 13f, Ui.alpha(p.text, 200), 10)
        line(if (block.canUpdate) "Update Sekarang" else "Cek Lagi", 14f, p.onAccent, 20).apply {
            setPadding(0, dp(13), 0, dp(13))
            background = Ui.rect(p.accent, dp(14).toFloat())
            setOnClickListener {
                if (block.canUpdate) UpdateGate.openLink(this@MainActivity, block.link)
                else UpdateGate.refresh(this@MainActivity) { renderGate() }
            }
        }
        line("Keluar", 12.5f, Ui.alpha(p.text, 160), 8).apply {
            setPadding(0, dp(10), 0, dp(6))
            setOnClickListener { finishAffinity() }
        }
        dialog.setContentView(box)
        dialog.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
        dialog.show()
        dialog.window?.setLayout((resources.displayMetrics.widthPixels * 0.86).toInt(), -2)
        gateDialog = dialog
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
            info.typeText("Scanner aktif. Buka CloudSuite, tekan bubble AI, lalu pilih OTOMATIS atau MANUAL.")
            // Service butuh sesaat untuk benar-benar memulai capture.
            handler.postDelayed({ refreshStates() }, 700L)
            handler.postDelayed({ refreshStates() }, 1800L)
        }
    }
}
