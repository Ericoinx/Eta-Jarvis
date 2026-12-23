package io.github.mangi.eta.agent.screen

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import io.github.mangi.eta.core.AndroidAgentLogger

/** Invisible bridge that asks Android for full-screen capture consent and hands it to the stream. */
class ScreenCaptureConsentActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) return
        val manager = getSystemService(MediaProjectionManager::class.java)
        // Whole display only: the agent acts across apps, so a single-app capture would be wrong.
        val intent = manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        runCatching { startActivityForResult(intent, REQUEST) }.onFailure {
            AndroidAgentLogger.warn("EtaScreenStream consent unavailable: type=${it.javaClass.simpleName}")
            ScreenFrameHub.onStopped("consent_unavailable")
            finish()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST) {
            if (resultCode == RESULT_OK && data != null) {
                ScreenStreamService.deliverConsent(this, resultCode, data)
            } else {
                AndroidAgentLogger.info("EtaScreenStream consent declined")
                ScreenFrameHub.onStopped("permission_denied")
            }
        }
        finish()
        overridePendingTransition(0, 0)
    }

    private companion object {
        const val REQUEST = 0x5354
    }
}
