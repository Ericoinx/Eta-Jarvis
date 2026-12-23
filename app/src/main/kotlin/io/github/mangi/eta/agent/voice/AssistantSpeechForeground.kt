package io.github.mangi.eta.agent.voice

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import io.github.mangi.eta.R
import io.github.mangi.eta.core.AppStrings
import io.github.mangi.eta.agent.voice.audio.SpeechErrorCode
import io.github.mangi.eta.agent.voice.audio.SpeechFailure

/** Overlay 不等同于前台 Activity；只在可见浮窗采集或播放音频期间提升服务类型。 */
internal class AssistantSpeechForeground(private val service: Service) {
    /** While a voice conversation runs, the service stays foreground for the whole session. */
    private var conversationHeld = false

    fun recording() {
        if (conversationHeld) return
        start(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
            AppStrings.get(R.string.voice_i18n_fg_listening, "Eta is listening"),
        )
    }
    fun playback() {
        if (conversationHeld) return
        start(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
            AppStrings.get(R.string.voice_i18n_fg_speaking, "Eta is reading aloud"),
        )
    }

    /** Microphone + playback foreground for a continuous conversation, with an "End conversation" action. */
    fun conversation() {
        start(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
            AppStrings.get(R.string.voice_conversation_notification_title, "Eta voice conversation"),
            content = AppStrings.get(
                R.string.voice_conversation_notification_text,
                "Listening for your next request. Tap the cursor or say \"stop\" to end.",
            ),
            action = AppStrings.get(R.string.voice_conversation_end, "End conversation"),
        )
        conversationHeld = true
    }

    fun endConversation() {
        if (!conversationHeld) return
        conversationHeld = false
        service.stopForeground(Service.STOP_FOREGROUND_REMOVE)
    }

    private fun start(type: Int, title: String, content: String? = null, action: String? = null) {
        service.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(
                CHANNEL,
                AppStrings.get(R.string.voice_i18n_fg_channel_name, "Assistant voice"),
                NotificationManager.IMPORTANCE_LOW,
            ),
        )
        val stop = PendingIntent.getService(service, 0,
            Intent(service, EtaAssistantOverlayService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notification = Notification.Builder(service, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(0xFF4285F4.toInt())
            .setContentTitle(title)
            .setContentText(content ?: AppStrings.get(R.string.voice_i18n_fg_content_text, "Runs only while the assistant overlay is visible"))
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .addAction(
                Notification.Action.Builder(
                    null,
                    action ?: AppStrings.get(R.string.voice_i18n_fg_action_stop, "Stop"),
                    stop,
                ).build(),
            )
            .build()
        try {
            service.startForeground(NOTIFICATION_ID, notification, type)
        } catch (_: RuntimeException) {
            throw SpeechFailure(
                SpeechErrorCode.PERMISSION,
                AppStrings.get(
                    R.string.voice_i18n_fg_permission_denied,
                    "The system does not allow this overlay to use audio. Check the microphone permission and the default digital assistant setting.",
                ),
            )
        }
    }

    fun stop() {
        if (conversationHeld) return
        service.stopForeground(Service.STOP_FOREGROUND_REMOVE)
    }

    companion object {
        const val ACTION_STOP = "io.github.mangi.eta.STOP_ASSISTANT_SPEECH"
        private const val CHANNEL = "eta_assistant_speech"
        private const val NOTIFICATION_ID = 4203
    }
}
