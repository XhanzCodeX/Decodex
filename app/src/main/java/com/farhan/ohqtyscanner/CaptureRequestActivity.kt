package com.farhan.ohqtyscanner

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle

/**
 * Activity transparan untuk meminta ulang izin Screen Capture langsung dari
 * floating bubble, tanpa harus membuka aplikasi utama.
 */
class CaptureRequestActivity : Activity() {
    private val reqCode = 4101

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) return
        try {
            val mgr = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            startActivityForResult(MainActivity.captureIntent(mgr), reqCode)
        } catch (_: Exception) {
            finish()
        }
    }

    @Deprecated("Compatibility callback")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == reqCode && resultCode == RESULT_OK && data != null) {
            startForegroundService(Intent(this, ScannerService::class.java).apply {
                putExtra("resultCode", resultCode)
                putExtra("projectionData", data)
            })
        }
        finish()
        overridePendingTransition(0, 0)
    }
}
