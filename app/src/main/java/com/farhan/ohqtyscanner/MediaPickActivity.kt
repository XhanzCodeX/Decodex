package com.farhan.ohqtyscanner

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import java.io.File

/**
 * Activity transparan untuk mengambil foto dari Kamera atau memilih dari Galeri,
 * lalu meneruskan hasilnya (URI gambar) ke ScannerService — dipakai oleh fitur
 * "Scan Motif" di menu utama (tanpa harus membuka aplikasi utama).
 */
class MediaPickActivity : Activity() {
    private val reqCameraPermission = 4301
    private val reqCamera = 4302
    private val reqGallery = 4303
    private val reqVoice = 4304

    private var cameraUri: Uri? = null
    private var purpose: String = "motif"
    private var mode: String = "gallery"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        purpose = intent.getStringExtra("purpose") ?: "motif"
        mode = intent.getStringExtra("mode") ?: "gallery"
        if (savedInstanceState != null) {
            // Dibuat ulang saat kamera/galeri masih terbuka: tunggu hasilnya, jangan buka lagi.
            cameraUri = savedInstanceState.getString("cameraUri")?.let { Uri.parse(it) }
            return
        }
        when (mode) {
            "camera" -> ensureCameraPermissionThenLaunch()
            "gallery" -> launchGallery()
            "voice" -> launchVoice()
            else -> finish()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (isFinishing) {
            ScannerService.pickerClosed?.invoke()
            ScannerService.pickerClosed = null
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        cameraUri?.let { outState.putString("cameraUri", it.toString()) }
    }

    private fun ensureCameraPermissionThenLaunch() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            == PackageManager.PERMISSION_GRANTED
        ) {
            launchCamera()
        } else {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), reqCameraPermission)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == reqCameraPermission) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                launchCamera()
            } else {
                finish()
            }
        }
    }

    private fun launchVoice() {
        try {
            val listen = Intent(android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE_MODEL, android.speech.RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE, "id-ID")
                putExtra(android.speech.RecognizerIntent.EXTRA_PROMPT, "Ngomong aja, bro")
            }
            startActivityForResult(listen, reqVoice)
        } catch (_: Exception) {
            android.widget.Toast.makeText(this, "HP ini tidak punya pengenal suara (aktifkan aplikasi Google).", android.widget.Toast.LENGTH_LONG).show()
            finish()
        }
    }

    private fun launchCamera() {
        try {
            val dir = File(cacheDir, "motif_photos").apply { mkdirs() }
            val file = File(dir, "motif_${System.currentTimeMillis()}.jpg")
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            cameraUri = uri
            val camIntent = Intent(MediaStore.ACTION_IMAGE_CAPTURE).apply {
                putExtra(MediaStore.EXTRA_OUTPUT, uri)
                addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            }
            startActivityForResult(camIntent, reqCamera)
        } catch (_: Exception) { finish() }
    }

    private fun launchGallery() {
        try {
            val pickIntent = Intent(Intent.ACTION_PICK, MediaStore.Images.Media.EXTERNAL_CONTENT_URI)
            startActivityForResult(pickIntent, reqGallery)
        } catch (_: Exception) {
            try {
                val getIntent = Intent(Intent.ACTION_GET_CONTENT).apply { type = "image/*" }
                startActivityForResult(getIntent, reqGallery)
            } catch (_: Exception) { finish() }
        }
    }

    @Deprecated("Compatibility callback")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == reqVoice) {
            val said = data?.getStringArrayListExtra(android.speech.RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
            if (resultCode == RESULT_OK && !said.isNullOrBlank()) ScannerService.voiceResult?.invoke(said)
            ScannerService.voiceResult = null
        }
        val resultUri: Uri? = when (requestCode) {
            reqCamera -> if (resultCode == RESULT_OK) cameraUri else null
            reqGallery -> if (resultCode == RESULT_OK) data?.data else null
            else -> null
        }
        if (resultUri != null) {
            startService(Intent(this, ScannerService::class.java).apply {
                action = ScannerService.ACTION_MEDIA_PICKED
                setData(resultUri) // izin baca foto ikut diteruskan ke service
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                putExtra("mediaUri", resultUri.toString())
                putExtra("purpose", purpose)
            })
        }
        finish()
        overridePendingTransition(0, 0)
    }
}
