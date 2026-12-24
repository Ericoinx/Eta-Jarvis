package io.github.mangi.eta.ui.screens.voice

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.res.stringResource
import io.github.mangi.eta.R
import io.github.mangi.eta.data.model.TtsProvider
import io.github.mangi.eta.data.repository.SpeechSettingsRepository
import io.github.mangi.eta.ui.components.ScaffoldPage
import io.github.mangi.eta.ui.navigation.AppRoute
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import androidx.compose.runtime.getValue

@Composable
internal fun SpeechSettingsScreen(onBack: () -> Unit, onNavigate: (AppRoute) -> Unit) {
    val scope = rememberCoroutineScope()
    val settings by SpeechSettingsRepository.settingsFlow().collectAsStateWithLifecycle(initialValue = null)
    val current = settings

    ScaffoldPage(
        title = stringResource(R.string.speech_settings_title),
        onBack = onBack,
    ) {
        if (current == null) {
            item(key = "loading") { SpeechLoadingState(failure = null) }
            return@ScaffoldPage
        }
        item(key = "service") {
            SpeechGroupCard(title = stringResource(R.string.speech_group_service)) {
                ArrowPreference(
                    title = stringResource(R.string.speech_recognition_title),
                    summary = if (current.recognitionEnabled) current.asr.label()
                    else stringResource(R.string.speech_recognition_disabled),
                    onClick = { onNavigate(AppRoute.SpeechRecognition) },
                )
                ArrowPreference(
                    title = stringResource(R.string.speech_synthesis_title),
                    summary = current.tts.label(),
                    onClick = { onNavigate(AppRoute.SpeechSynthesis) },
                )
            }
        }
        item(key = "assistant") {
            Column {
                SpeechGroupCard(title = stringResource(R.string.speech_group_assistant)) {
                    SwitchPreference(
                        title = stringResource(R.string.speech_auto_speak),
                        summary = stringResource(R.string.speech_auto_speak_summary),
                        checked = current.autoSpeak,
                        enabled = current.tts != TtsProvider.NONE,
                        onCheckedChange = { enabled ->
                            scope.launch {
                                SpeechSettingsRepository.save(current.copy(autoSpeak = enabled))
                            }
                        },
                    )
                }
                SpeechNote(stringResource(R.string.speech_overview_note))
            }
        }
        item(key = "conversation") {
            Column {
                SpeechGroupCard(title = stringResource(R.string.speech_group_conversation)) {
                    fun save(next: io.github.mangi.eta.data.model.SpeechSettings) {
                        scope.launch { SpeechSettingsRepository.save(next) }
                    }
                    SwitchPreference(
                        title = stringResource(R.string.speech_conversation_mode),
                        summary = stringResource(R.string.speech_conversation_mode_summary),
                        checked = current.voiceConversationMode,
                        enabled = current.recognitionEnabled,
                        onCheckedChange = { save(current.copy(voiceConversationMode = it)) },
                    )
                    SwitchPreference(
                        title = stringResource(R.string.speech_conversation_earcons),
                        summary = stringResource(R.string.speech_conversation_earcons_summary),
                        checked = current.voiceEarcons,
                        enabled = current.voiceConversationMode,
                        onCheckedChange = { save(current.copy(voiceEarcons = it)) },
                    )
                    SwitchPreference(
                        title = stringResource(R.string.speech_conversation_stop_phrases),
                        summary = stringResource(R.string.speech_conversation_stop_phrases_summary),
                        checked = current.voiceStopPhrases,
                        enabled = current.voiceConversationMode,
                        onCheckedChange = { save(current.copy(voiceStopPhrases = it)) },
                    )
                    SwitchPreference(
                        title = stringResource(R.string.speech_conversation_system_tts),
                        summary = stringResource(R.string.speech_conversation_system_tts_summary),
                        checked = current.voiceSystemTtsFallback,
                        enabled = current.voiceConversationMode,
                        onCheckedChange = { save(current.copy(voiceSystemTtsFallback = it)) },
                    )
                    SwitchPreference(
                        title = stringResource(R.string.speech_conversation_screen_stream),
                        summary = stringResource(R.string.speech_conversation_screen_stream_summary),
                        checked = current.voiceScreenStream,
                        enabled = current.voiceConversationMode,
                        onCheckedChange = { save(current.copy(voiceScreenStream = it)) },
                    )
                    SwitchPreference(
                        title = stringResource(R.string.speech_conversation_streaming_speech),
                        summary = stringResource(R.string.speech_conversation_streaming_speech_summary),
                        checked = current.voiceStreamingSpeech,
                        enabled = current.voiceConversationMode,
                        onCheckedChange = { save(current.copy(voiceStreamingSpeech = it)) },
                    )
                }
                SpeechNote(stringResource(R.string.speech_conversation_note))
            }
        }
    }
}
