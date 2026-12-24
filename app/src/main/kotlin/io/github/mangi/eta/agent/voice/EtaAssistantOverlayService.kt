package io.github.mangi.eta.agent.voice

import io.github.mangi.eta.data.model.TtsProvider
import io.github.mangi.eta.data.model.SpeechSettings
import io.github.mangi.eta.data.repository.SpeechSettingsRepository
import io.github.mangi.eta.ui.components.openSpeechSettings
import io.github.mangi.eta.ui.components.SpeechPlaybackErrors
import io.github.mangi.eta.ui.components.LocalSpeechPlayback
import io.github.mangi.eta.ui.components.LocalSpeechPlaybackEnabled
import android.os.PowerManager
import android.Manifest
import android.app.ActivityOptions
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.PixelFormat
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.overlay.AgentOverlayVisibilityPolicy
import io.github.mangi.eta.agent.runtime.ipc.AgentEvent
import io.github.mangi.eta.agent.runtime.archive.AgentExternalArchivePayload
import io.github.mangi.eta.agent.runtime.ipc.AgentRuntimeClient
import io.github.mangi.eta.agent.runtime.ipc.AgentRuntimeWire
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.data.model.AppearanceSettings
import io.github.mangi.eta.data.repository.AppearanceSettingsRepository
import io.github.mangi.eta.ui.MainActivity
import io.github.mangi.eta.ui.conversationHandoffStartMode
import io.github.mangi.eta.ui.app.AgentAppTheme
import io.github.mangi.eta.ui.state.AgentRunEventCoalescer
import io.github.mangi.eta.ui.state.AgentRunMessageProjector
import io.github.mangi.eta.ui.model.AgentChatMessageUi
import io.github.mangi.eta.ui.model.AgentMessageUi
import io.github.mangi.eta.ui.model.SystemNoticeCode
import io.github.mangi.eta.ui.model.UserMessageUi
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlin.math.roundToInt
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.squircle.LocalSquircleEnabled
import io.github.mangi.eta.agent.voice.ui.EtaSpeechPhase
import io.github.mangi.eta.agent.voice.ui.EtaSpeechState
import io.github.mangi.eta.agent.voice.ui.EtaVoicePanel
import io.github.mangi.eta.agent.voice.ui.EtaVoicePhase
import io.github.mangi.eta.agent.voice.ui.EtaVoiceUiState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import io.github.mangi.eta.agent.voice.asr.SpeechInputController
import io.github.mangi.eta.agent.voice.asr.SpeechInputState
import io.github.mangi.eta.agent.voice.tts.SpeechPlaybackController
import io.github.mangi.eta.agent.voice.tts.SpeechText
import io.github.mangi.eta.agent.voice.audio.SpeechErrorCode
import io.github.mangi.eta.agent.voice.audio.SpeechFailure
import io.github.mangi.eta.agent.voice.conversation.DebugVoiceInput
import io.github.mangi.eta.agent.voice.audio.SpeechRecorder
import io.github.mangi.eta.agent.voice.conversation.SystemSpeechFallback
import io.github.mangi.eta.agent.voice.conversation.VoiceConversationState
import io.github.mangi.eta.agent.voice.conversation.VoiceEarcons
import io.github.mangi.eta.agent.voice.conversation.VoiceStage
import io.github.mangi.eta.agent.voice.conversation.VoiceStopPhrases
import io.github.mangi.eta.agent.voice.conversation.ModelAudioInputPrefs
import io.github.mangi.eta.agent.voice.conversation.SentenceSplitter
import io.github.mangi.eta.agent.voice.conversation.StreamingSentenceSpeaker
import io.github.mangi.eta.agent.voice.conversation.VoiceHistory
import io.github.mangi.eta.agent.voice.conversation.VoiceTurnAudio
import io.github.mangi.eta.agent.voice.cursor.EtaFloatingCursor
import io.github.mangi.eta.agent.accessibility.AgentAccessibilityService
import io.github.mangi.eta.agent.media.AgentImageCodec
import io.github.mangi.eta.agent.overlay.toolDisplayName
import io.github.mangi.eta.agent.screen.ScreenFrameHub
import io.github.mangi.eta.agent.screen.ScreenFrameMath
import io.github.mangi.eta.agent.screen.ScreenStreamService
import android.content.BroadcastReceiver
import android.content.IntentFilter

/**
 * Eta 数字助理的用户界面窗口。
 *
 * 系统助理会话承接电源键入口并采集上下文；这里固定使用全屏 TYPE_APPLICATION_OVERLAY，
 * 让输入法、动画和厂商助手式浮窗拥有同一个窗口生命周期。
 */
internal class EtaAssistantOverlayService : Service(), LifecycleOwner, SavedStateRegistryOwner {
    private val lifecycleRegistry = LifecycleRegistry(this)
    private val savedStateRegistryController = SavedStateRegistryController.create(this)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val cancellationExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "EtaAssistantRuntimeCancel")
    }
    private val runtimeClient = AgentRuntimeClient(this, AndroidAgentLogger)
    private val runMessageProjector = AgentRunMessageProjector()
    private val eventCoalescer = AgentRunEventCoalescer()
    private var deltaFlushJob: Job? = null
    private var speechLevel by mutableFloatStateOf(0f)
    private var speechState by mutableStateOf(EtaSpeechState())
    private var speechSettings by mutableStateOf<SpeechSettings?>(null)
    private var speechHeld = false
    private val speechForeground by lazy { AssistantSpeechForeground(this) }
    private val playback by lazy {
        SpeechPlaybackController(this, scope, beforePlayback = speechForeground::playback, afterPlayback = speechForeground::stop)
    }
    private val speechInput by lazy {
        SpeechInputController(
            context = this,
            scope = scope,
            automaticEndpoint = true,
            beforeCapture = speechForeground::recording,
            afterCapture = speechForeground::stop,
            conversation = { conversationActive && !conversationPanelOpen },
            conversationAudioDirect = {
                val config = withContext(Dispatchers.IO) { AgentModelClient.loadConfig() }
                ModelAudioInputPrefs.sendsAudio(this, config)
            },
            onAudio = { wav ->
                speechState = EtaSpeechState()
                if (conversationActive && !conversationPanelOpen) onConversationAudio(wav)
            },
            createRecorder = { DebugVoiceInput.recorderOrNull(this) ?: SpeechRecorder() },
            onResult = { text ->
                speechState = EtaSpeechState()
                if (conversationActive && !conversationPanelOpen) {
                    onConversationUtterance(text)
                } else {
                    submitPromptInternal(text, fromSpeech = true)
                }
            },
        )
    }

    // ── Continuous voice conversation (power-button entry with the floating cursor) ──
    private var conversationActive = false
    private var conversationPanelOpen = false
    private var conversationStage = VoiceStage.IDLE
    private var expectingSpeech = false
    private var consecutiveSpeechFailures = 0
    private var silentRestarts = 0
    private var useWakeSnapshot = false
    private var conversationSnapshot: EtaAssistantScreenContext.Snapshot? = null
    private var startedScreenStream = false
    private var listenJob: Job? = null
    private var listenStartedAt = 0L
    private var interruptionJob: Job? = null
    private var screenOffReceiver: BroadcastReceiver? = null
    /** Screen went off while a run was working: end the conversation once that run finishes. */
    private var endConversationAfterRun = false
    /** Live frame captured at the end of speech, prepared while the speech is transcribed. */
    private var pendingScreen: Deferred<EtaAssistantScreenContext.Snapshot>? = null
    private var streamStatusJob: Job? = null
    private val cursor by lazy {
        EtaFloatingCursor(this, onTap = ::onCursorTap, onLongPress = ::openConversationPanel)
    }
    private val earcons by lazy { VoiceEarcons() }
    private val systemSpeech by lazy { SystemSpeechFallback(this) }
    /** Speaks the reply sentence by sentence while it streams (voice conversation). */
    private val streamSpeaker by lazy { StreamingSentenceSpeaker(this) }
    private val streamSplitter = SentenceSplitter()
    /** Run whose reply is being spoken while it streams; null when streaming speech is off. */
    private var streamSpeechRunId: String? = null
    private val conversationKey = "eta_assistant_${UUID.randomUUID()}"
    private var conversationHistory = emptyList<AgentModelClient.ConversationMessage>()

    private var windowManager: WindowManager? = null
    private var windowView: ComposeView? = null
    private var windowParams: WindowManager.LayoutParams? = null
    private var detachingWindowView: View? = null
    private val windowDetachCallbacks = mutableListOf<(Boolean) -> Unit>()
    private var backInvokedDispatcher: OnBackInvokedDispatcher? = null
    private var backInvokedCallback: OnBackInvokedCallback? = null
    private var runJob: Job? = null
    private var dismissalJob: Job? = null
    private var activeRunId: String? = null
    private var entryGeneration = 0L
    private var presentedEntryGeneration = -1L
    @Volatile
    private var entryShownUptimeMs = 0L
    private var entryInputPending = false
    private var entryEntranceComplete by mutableStateOf(false)
    private var entryContentReady = false
    private var entryScreenContext: EtaAssistantScreenContext? = null
    private var hiddenForForegroundOperation = false
    private var handoffInProgress by mutableStateOf(false)
    private var handoffExitRequested by mutableStateOf(false)
    private val inputText = TextFieldState()
    private var inputFocusRequestKey by mutableIntStateOf(-1)
    private var uiState by mutableStateOf(EtaVoiceUiState())

    override val lifecycle: Lifecycle get() = lifecycleRegistry
    override val savedStateRegistry: SavedStateRegistry
        get() = savedStateRegistryController.savedStateRegistry

    override fun onCreate() {
        super.onCreate()
        activeService = this
        savedStateRegistryController.performRestore(null)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        scope.launch(Dispatchers.Main.immediate) {
            SpeechSettingsRepository.settingsFlow().collect { settings ->
                val wasEnabled = speechSettings?.recognitionEnabled == true
                speechSettings = settings
                if (wasEnabled && !settings.recognitionEnabled) {
                    cancelSpeech()
                    if (windowView != null && activeRunId == null) entryInputPending = true
                }
                presentEntryInput()
            }
        }
        scope.launch(Dispatchers.Main.immediate) {
            speechInput.state.collect { state ->
                speechLevel = state.level
                if (conversationActive && !conversationPanelOpen) onConversationSpeechState(state)
                if (state.preview.isNotBlank() && state.preview != inputText.text.toString()) {
                    inputText.setTextAndPlaceCursorAtEnd(state.preview)
                }
                speechState = EtaSpeechState(
                    phase = state.phase,
                    // 连接、聆听、识别中的阶段播报由语音条目与波形承担，反馈条只保留错误提示，
                    // 避免与语音界面重复叙事。
                    message = state.error,
                    configureAvailable = state.configureAvailable,
                    feedbackIsError = state.error != null,
                    holdToTalk = speechHeld && state.active,
                )
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            AssistantSpeechForeground.ACTION_STOP -> {
                if (conversationActive) endConversation() else { speechInput.cancel(); playback.stop() }
            }
            ACTION_SHOW -> showEntry(intent.getStringExtra(EXTRA_SCREEN_CONTEXT_ID))
            ACTION_HANDOFF_READY -> finishHandoff()
            else -> Unit
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        if (conversationActive) teardownConversation(playEarcon = false)
        earcons.release()
        entryGeneration++
        entryShownUptimeMs = 0L
        EtaAssistantScreenContexts.release(entryScreenContext?.id)
        entryScreenContext = null
        cancelCurrentRun()
        removeWindow()
        scope.cancel()
        cancellationExecutor.shutdown()
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        if (activeService === this) activeService = null
        super.onDestroy()
    }

    private fun showEntry(screenContextId: String?) {
        if (conversationActive) {
            rewakeConversation(screenContextId)
            return
        }
        val settings = speechSettings
        if (settings == null) {
            scope.launch(Dispatchers.Main.immediate) {
                val loaded = runCatching { SpeechSettingsRepository.settings() }.getOrNull()
                if (speechSettings == null) speechSettings = loaded
                if (conversationActive) rewakeConversation(screenContextId)
                else if (!startConversationIfEnabled(screenContextId, speechSettings)) showClassicEntry(screenContextId)
            }
            return
        }
        if (!startConversationIfEnabled(screenContextId, settings)) showClassicEntry(screenContextId)
    }

    private fun showClassicEntry(screenContextId: String?) {
        if (!Settings.canDrawOverlays(this)) {
            EtaAssistantScreenContexts.release(screenContextId)
            AndroidAgentLogger.warnThrottled("eta_assistant_overlay_permission_missing") {
                "Eta assistant overlay permission is missing"
            }
            stopSelf()
            return
        }
        // 长按电源键的按下/松开或双路派发可能跨越 1s 去重窗后再次到达，
        // 浮窗仍处于刚唤起的初始空闲态时直接合并，避免重建窗口重播入场光效。
        if (isFreshVisibleEntry()) {
            if (entryScreenContext == null && screenContextId != null) {
                entryScreenContext = EtaAssistantScreenContexts.find(screenContextId)
            } else if (entryScreenContext?.id != screenContextId) {
                EtaAssistantScreenContexts.release(screenContextId)
            }
            return
        }
        dismissalJob?.cancel()
        dismissalJob = null
        cancelCurrentRun()
        if (entryScreenContext?.id != screenContextId) {
            EtaAssistantScreenContexts.release(entryScreenContext?.id)
            entryScreenContext = EtaAssistantScreenContexts.find(screenContextId)
        }
        removeWindow()
        val generation = ++entryGeneration
        presentedEntryGeneration = -1L
        entryInputPending = true
        entryEntranceComplete = false
        entryContentReady = false
        inputFocusRequestKey = -1
        inputText.clearText()
        uiState = EtaVoiceUiState()
        hiddenForForegroundOperation = false
        handoffInProgress = false
        handoffExitRequested = false
        presentEntry(generation)
    }

    private fun presentEntry(generation: Long) {
        if (generation != entryGeneration || presentedEntryGeneration == generation) return
        presentedEntryGeneration = generation
        showWindow()
        if (windowView == null) {
            entryShownUptimeMs = 0L
            stopSelf()
            return
        }
        entryShownUptimeMs = SystemClock.uptimeMillis()
        presentEntryInput()
    }

    private fun isFreshVisibleEntry(nowUptimeMs: Long = SystemClock.uptimeMillis()): Boolean =
        shouldCoalesceFreshEntry(
            hasWindow = windowView != null,
            isDetaching = detachingWindowView != null,
            isDismissing = dismissalJob != null,
            hiddenForForegroundOperation = hiddenForForegroundOperation,
            handoffInProgress = handoffInProgress,
            handoffExitRequested = handoffExitRequested,
            hasActiveRun = activeRunId != null,
            hasMessages = uiState.messages.isNotEmpty(),
            entryShownUptimeMs = entryShownUptimeMs,
            nowUptimeMs = nowUptimeMs,
        )

    private fun presentEntryInput() {
        if (!entryInputPending || windowView == null || activeRunId != null) return
        val settings = speechSettings ?: return
        val canRecord = settings.recognitionEnabled &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        // 文字模式先完成唤醒光效和输入栏显现，最后才交接焦点并请求键盘。
        if (!canRecord && (!entryEntranceComplete || !entryContentReady)) return
        entryInputPending = false
        if (canRecord) {
            startSpeech()
        } else {
            if (settings.recognitionEnabled) {
                speechState = EtaSpeechState(errorRes = R.string.voice_audio_permission)
            }
            showKeyboard()
        }
    }

    private fun startSpeech(holdToTalk: Boolean = false) {
        if (activeRunId != null || speechSettings?.recognitionEnabled != true) return
        entryInputPending = false
        playback.stop()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            try {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                dismissAndStop()
            } catch (_: RuntimeException) {
                speechState = EtaSpeechState(errorRes = R.string.voice_audio_permission)
            }
            return
        }
        inputFocusRequestKey = -1
        inputText.clearText()
        updateSoftInput(visible = false)
        windowView?.let { view ->
            (getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager)
                ?.hideSoftInputFromWindow(view.windowToken, 0)
            view.clearFocus()
        }
        speechLevel = 0f
        speechHeld = holdToTalk
        speechState = EtaSpeechState(phase = EtaSpeechPhase.STARTING, holdToTalk = holdToTalk)
        speechInput.start(holdToTalk = holdToTalk)
    }

    private fun cancelSpeech() {
        speechInput.cancel()
        speechHeld = false
        speechState = EtaSpeechState()
    }

    private fun switchToKeyboard() {
        speechInput.cancel()
        speechState = EtaSpeechState()
        showKeyboard()
    }

    // ───────────────────────── Continuous voice conversation ─────────────────────────

    private fun canStartConversation(settings: SpeechSettings): Boolean =
        settings.voiceConversationMode &&
            settings.recognitionEnabled &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED &&
            (AgentAccessibilityService.current() != null || Settings.canDrawOverlays(this))

    /** Starts the hands-free conversation instead of the bottom panel; false keeps the classic entry. */
    private fun startConversationIfEnabled(screenContextId: String?, settings: SpeechSettings?): Boolean {
        if (settings == null || !canStartConversation(settings)) return false
        dismissalJob?.cancel()
        dismissalJob = null
        cancelCurrentRun()
        removeWindow()
        if (entryScreenContext?.id != screenContextId) {
            EtaAssistantScreenContexts.release(entryScreenContext?.id)
            entryScreenContext = EtaAssistantScreenContexts.find(screenContextId)
        }
        entryGeneration++
        presentedEntryGeneration = entryGeneration
        entryInputPending = false
        inputFocusRequestKey = -1
        inputText.clearText()
        uiState = EtaVoiceUiState()
        conversationHistory = emptyList()
        hiddenForForegroundOperation = false
        handoffInProgress = false
        handoffExitRequested = false
        try {
            speechForeground.conversation()
        } catch (failure: SpeechFailure) {
            AndroidAgentLogger.warn("Eta voice conversation foreground refused: code=${failure.code}")
            return false
        }
        if (!cursor.show()) {
            speechForeground.endConversation()
            return false
        }
        conversationActive = true
        conversationPanelOpen = false
        consecutiveSpeechFailures = 0
        silentRestarts = 0
        VoiceConversationState.begin()
        registerScreenOffReceiver()
        AndroidAgentLogger.info(
            "Eta voice conversation started asr=${settings.asr} tts=${settings.tts} " +
                "stream=${settings.voiceScreenStream} a11y=${AgentAccessibilityService.current() != null}",
        )
        captureWakeSnapshot(entryScreenContext)
        endConversationAfterRun = false
        if (settings.voiceScreenStream) {
            startedScreenStream = !ScreenFrameHub.running
            ScreenStreamService.ensureRunning(this)
            reportScreenStreamStatus()
        }
        startConversationListening(quiet = false)
        return true
    }

    /** Keeps the wake screenshot/context for the next turn, then lets the system session go. */
    private fun captureWakeSnapshot(context: EtaAssistantScreenContext?) {
        useWakeSnapshot = context != null
        scope.launch(Dispatchers.Main.immediate) {
            val snapshot = context?.snapshot()
            if (snapshot != null && conversationActive) conversationSnapshot = snapshot
            if (conversationActive) EtaVoiceInteractionSession.requestHideForForegroundOperation(this@EtaAssistantOverlayService)
        }
    }

    /** Power button pressed again during a conversation: barge in and listen right away. */
    private fun rewakeConversation(screenContextId: String?) {
        if (speechSettings?.voiceScreenStream == true && !ScreenFrameHub.running) {
            // The live screen did not start (consent dismissed): a new press asks again.
            startedScreenStream = true
            ScreenStreamService.ensureRunning(this)
            reportScreenStreamStatus()
        }
        if (activeRunId != null) {
            // Only an explicit stop (tap on the cursor) cancels a working run. A second or duplicate
            // power-key event must not throw away the answer the user is waiting for.
            EtaAssistantScreenContexts.release(screenContextId)
            AndroidAgentLogger.info("Eta voice conversation rewake ignored: run still working")
            cursor.caption(getString(R.string.voice_conversation_still_working), 3_000L)
            return
        }
        if (entryScreenContext?.id != screenContextId) {
            EtaAssistantScreenContexts.release(entryScreenContext?.id)
            entryScreenContext = EtaAssistantScreenContexts.find(screenContextId)
        }
        captureWakeSnapshot(entryScreenContext)
        if (conversationPanelOpen) {
            conversationPanelOpen = false
            removeWindow()
        }
        stopRunForConversation()
        playback.cancelSilently()
        systemSpeech.stop()
        stopStreamingSpeech()
        speechInput.cancel()
        consecutiveSpeechFailures = 0
        AndroidAgentLogger.info("Eta voice conversation rewake")
        startConversationListening(quiet = false)
    }

    private fun setConversationStage(stage: VoiceStage) {
        conversationStage = stage
        VoiceConversationState.update(stage)
        cursor.setStage(stage)
    }

    private fun startConversationListening(quiet: Boolean) {
        listenJob?.cancel()
        interruptionJob?.cancel()
        if (!conversationActive || conversationPanelOpen) return
        if (activeRunId != null) return
        playback.cancelSilently()
        systemSpeech.stop()
        stopStreamingSpeech()
        expectingSpeech = true
        setConversationStage(VoiceStage.LISTENING)
        val earcon = !quiet && speechSettings?.voiceEarcons != false
        if (earcon) earcons.listening()
        listenJob = scope.launch(Dispatchers.Main.immediate) {
            // Let the start tone finish so it is not part of the recording.
            if (earcon) delay(EARCON_GAP_MS)
            if (!conversationActive || conversationPanelOpen || activeRunId != null || !expectingSpeech) return@launch
            speechLevel = 0f
            speechHeld = false
            listenStartedAt = SystemClock.uptimeMillis()
            rememberListenFrame()
            speechInput.start(holdToTalk = false)
        }
    }

    private fun onConversationSpeechState(state: SpeechInputState) {
        cursor.setLevel(state.level)
        when (state.phase) {
            EtaSpeechPhase.STARTING, EtaSpeechPhase.LISTENING ->
                if (conversationStage == VoiceStage.RECOGNIZING || conversationStage == VoiceStage.LISTENING) {
                    if (conversationStage != VoiceStage.LISTENING) setConversationStage(VoiceStage.LISTENING)
                }
            EtaSpeechPhase.RECOGNIZING -> if (conversationStage == VoiceStage.LISTENING) {
                setConversationStage(VoiceStage.RECOGNIZING)
                // End of speech: grab the freshest cursor-free frame now, while the speech is
                // being transcribed, so the turn starts with the screen as it was when the user spoke.
                pendingScreen?.cancel()
                pendingScreen = scope.async(Dispatchers.IO) { liveScreenSnapshot() }
            }
            EtaSpeechPhase.IDLE -> {
                if (!expectingSpeech) return
                val error = state.error
                if (error != null) {
                    onConversationSpeechError(state.errorCode, error)
                } else if (listenJob?.isActive != true) {
                    // Capture ended without a result or error (audio focus lost, mic taken):
                    // re-check shortly and listen again instead of leaving the conversation.
                    interruptionJob?.cancel()
                    interruptionJob = scope.launch(Dispatchers.Main.immediate) {
                        delay(INTERRUPTION_RECHECK_MS)
                        if (!conversationActive || !expectingSpeech || speechInput.state.value.active) return@launch
                        silentRestarts++
                        if (silentRestarts > MAX_SILENT_RESTARTS) {
                            pauseConversation(getString(R.string.voice_conversation_paused))
                        } else {
                            startConversationListening(quiet = true)
                        }
                    }
                }
            }
        }
    }

    private fun onConversationSpeechError(code: SpeechErrorCode?, message: String) {
        expectingSpeech = false
        when (code) {
            // Silence is normal in a conversation: keep listening, never exit on a pause.
            SpeechErrorCode.NO_SPEECH -> {
                AndroidAgentLogger.info("Eta voice conversation no speech; listening again")
                val quick = SystemClock.uptimeMillis() - listenStartedAt < QUICK_NO_SPEECH_MS
                listenJob?.cancel()
                listenJob = scope.launch(Dispatchers.Main.immediate) {
                    // A provider that returns "no speech" instantly must not spin the microphone.
                    if (quick) delay(QUICK_NO_SPEECH_BACKOFF_MS)
                    startConversationListening(quiet = true)
                }
            }
            SpeechErrorCode.CONFIGURATION, SpeechErrorCode.CREDENTIALS,
            SpeechErrorCode.AUTHENTICATION, SpeechErrorCode.PERMISSION -> {
                AndroidAgentLogger.warn("Eta voice conversation speech setup error: code=$code")
                if (speechSettings?.voiceEarcons != false) earcons.error()
                pauseConversation(message)
            }
            else -> {
                consecutiveSpeechFailures++
                AndroidAgentLogger.warn("Eta voice conversation speech error: code=$code count=$consecutiveSpeechFailures")
                if (consecutiveSpeechFailures >= MAX_SPEECH_FAILURES) {
                    if (speechSettings?.voiceEarcons != false) earcons.error()
                    pauseConversation(message)
                } else {
                    setConversationStage(VoiceStage.ERROR)
                    cursor.caption(message, 2_500L)
                    listenJob?.cancel()
                    listenJob = scope.launch(Dispatchers.Main.immediate) {
                        delay(SPEECH_RETRY_DELAY_MS)
                        startConversationListening(quiet = true)
                    }
                }
            }
        }
    }

    /** Waits for the user: tap the cursor to end, long-press for the panel, power button to listen again. */
    private fun pauseConversation(message: String?) {
        expectingSpeech = false
        listenJob?.cancel()
        speechInput.cancel()
        setConversationStage(VoiceStage.PAUSED)
        cursor.caption(
            listOfNotNull(message, getString(R.string.voice_conversation_paused_hint)).joinToString("\n"),
            8_000L,
        )
    }

    private fun onConversationUtterance(text: String) {
        AndroidAgentLogger.info("Eta voice conversation transcript received chars=${text.length}")
        expectingSpeech = false
        consecutiveSpeechFailures = 0
        silentRestarts = 0
        val settings = speechSettings
        if (settings?.voiceStopPhrases != false && VoiceStopPhrases.matches(text)) {
            AndroidAgentLogger.info("Eta voice conversation ended by stop phrase")
            endConversation()
            return
        }
        if (settings?.voiceEarcons != false) earcons.accepted()
        cursor.caption(text, 3_500L)
        setConversationStage(VoiceStage.THINKING)
        submitPromptInternal(text, fromSpeech = true)
        if (activeRunId == null) startConversationListening(quiet = true)
    }

    private fun onConversationRunFinished(messageId: String, result: AgentRuntimeWire.RunResult) {
        if (endConversationAfterRun) {
            AndroidAgentLogger.info("Eta voice conversation ended after run: screen off")
            endConversation()
            return
        }
        val content = result.content.trim()
        if (result.ok && finishStreamingSpeech(content)) return
        if (result.ok && content.isNotEmpty()) {
            speakConversationReply(messageId, content)
            return
        }
        val message = if (result.ok) getString(R.string.voice_conversation_no_reply)
        else getString(R.string.voice_conversation_run_failed)
        setConversationStage(VoiceStage.ERROR)
        cursor.caption(message, 3_000L)
        if (speechSettings?.voiceEarcons != false) earcons.error()
        listenJob?.cancel()
        listenJob = scope.launch(Dispatchers.Main.immediate) {
            delay(SPEECH_RETRY_DELAY_MS)
            startConversationListening(quiet = false)
        }
    }

    private fun speakConversationReply(messageId: String, text: String) {
        val settings = speechSettings
        setConversationStage(VoiceStage.SPEAKING)
        val readable = SpeechText.readable(text)
        cursor.caption(readable.take(180), 6_000L)
        val done: (Boolean) -> Unit = { _ ->
            if (conversationActive && !conversationPanelOpen && conversationStage == VoiceStage.SPEAKING) {
                startConversationListening(quiet = false)
            }
        }
        val fallback = settings?.voiceSystemTtsFallback != false
        val interactive = getSystemService(PowerManager::class.java).isInteractive
        if (!interactive || readable.isBlank()) {
            done(true)
        } else if (settings != null && settings.tts != TtsProvider.NONE) {
            playback.speak(messageId, text, settings = settings, onFinished = { completed ->
                scope.launch(Dispatchers.Main.immediate) {
                    // The error state is published right after the callback; read it on the next turn.
                    val failed = !completed && playback.state.value.error != null
                    if (failed && fallback && conversationActive && conversationStage == VoiceStage.SPEAKING) {
                        AndroidAgentLogger.warn("Eta voice conversation TTS failed; using system TTS")
                        systemSpeech.speak(readable, done)
                    } else {
                        done(completed)
                    }
                }
            })
        } else if (fallback) {
            systemSpeech.speak(readable, done)
        } else {
            done(true)
        }
    }

    /** Barge-in for the streaming speech: silences it and forgets the rest of the reply. */
    private fun stopStreamingSpeech() {
        streamSpeechRunId = null
        streamSplitter.reset()
        if (streamSpeakerCreated) streamSpeaker.stop()
    }

    private var streamSpeakerCreated = false

    /** Starts streaming speech for a conversation run when it is on and the screen is on. */
    private fun beginStreamingSpeech(runId: String) {
        val settings = speechSettings
        val interactive = getSystemService(PowerManager::class.java).isInteractive
        if (settings?.voiceStreamingSpeech == false || !interactive) {
            streamSpeechRunId = null
            return
        }
        streamSpeakerCreated = true
        if (streamSpeaker.unavailable) {
            streamSpeechRunId = null
            return
        }
        streamSplitter.reset()
        streamSpeaker.begin()
        streamSpeechRunId = runId
    }

    /** Streamed reply text: queue every completed sentence (QUEUE_ADD) right away. */
    private fun onStreamedReplyText(runId: String, delta: String) {
        if (streamSpeechRunId != runId || delta.isEmpty()) return
        streamSplitter.append(delta).forEach(::enqueueSpokenSentence)
    }

    /** Text before a tool call or a new block is a finished thought: speak what is left of it. */
    private fun flushStreamedSentence(runId: String) {
        if (streamSpeechRunId != runId) return
        streamSplitter.flush()?.let(::enqueueSpokenSentence)
    }

    private fun enqueueSpokenSentence(sentence: String) {
        val readable = SpeechText.readable(sentence).trim()
        if (readable.isNotEmpty()) streamSpeaker.enqueue(readable)
    }

    /**
     * End of a run whose reply was spoken while streaming: speak the rest, then listen again once the
     * queue is empty. False when streaming speech did not run (the full-reply path speaks instead).
     */
    private fun finishStreamingSpeech(content: String): Boolean {
        val runId = streamSpeechRunId ?: return false
        if (streamSpeaker.unavailable) {
            stopStreamingSpeech()
            return false
        }
        flushStreamedSentence(runId)
        if (!streamSpeaker.startedSpeaking) {
            // Nothing streamed (for example a provider that returns the reply at once).
            if (content.isBlank()) {
                stopStreamingSpeech()
                return false
            }
            val splitter = SentenceSplitter()
            splitter.append(content).forEach(::enqueueSpokenSentence)
            splitter.flush()?.let(::enqueueSpokenSentence)
        }
        streamSpeechRunId = null
        setConversationStage(VoiceStage.SPEAKING)
        cursor.caption(SpeechText.readable(content).take(180), 6_000L)
        streamSpeaker.whenIdle { _ ->
            if (conversationActive && !conversationPanelOpen && conversationStage == VoiceStage.SPEAKING) {
                startConversationListening(quiet = false)
            }
        }
        return true
    }

    /** "Send audio directly to model": the recorded turn goes with the live frame in one request. */
    private fun onConversationAudio(wav: ByteArray) {
        AndroidAgentLogger.info("Eta voice conversation audio turn bytes=${wav.size}")
        expectingSpeech = false
        consecutiveSpeechFailures = 0
        silentRestarts = 0
        val path = runCatching { VoiceTurnAudio.write(this, wav) }.getOrElse { failure ->
            AndroidAgentLogger.warn("Eta voice conversation audio turn could not be stored: ${failure.javaClass.simpleName}")
            startConversationListening(quiet = true)
            return
        }
        if (speechSettings?.voiceEarcons != false) earcons.accepted()
        cursor.caption("\uD83C\uDF99", 1_500L)
        setConversationStage(VoiceStage.THINKING)
        submitPromptInternal(VOICE_AUDIO_PROMPT, fromSpeech = true, inputAudioPath = path)
        if (activeRunId == null) {
            VoiceTurnAudio.delete(path)
            startConversationListening(quiet = true)
        }
    }

    private fun onCursorTap() {
        if (!conversationActive) return
        if (conversationPanelOpen) {
            closeConversationPanel()
            return
        }
        when (conversationStage) {
            VoiceStage.SPEAKING -> {
                AndroidAgentLogger.info("Eta voice conversation: tap interrupted speech")
                playback.cancelSilently()
                systemSpeech.stop()
                stopStreamingSpeech()
                startConversationListening(quiet = false)
            }
            VoiceStage.THINKING -> {
                AndroidAgentLogger.info("Eta voice conversation: tap stopped the run")
                stopRunForConversation()
                startConversationListening(quiet = false)
            }
            else -> {
                AndroidAgentLogger.info("Eta voice conversation ended by cursor tap")
                endConversation()
            }
        }
    }

    private fun stopRunForConversation() {
        stopStreamingSpeech()
        val runId = activeRunId ?: return
        flushPendingDelta(runId)
        activeRunId = null
        requestRuntimeCancellation(runId)
        runJob?.cancel()
        runJob = null
        uiState = uiState.copy(
            phase = EtaVoicePhase.READY,
            messages = runMessageProjector.failRunningTools(
                SYNTHETIC_STOPPED,
                runMessageProjector.finalizeText(runId, runMessageProjector.finalizeThinking(runId, uiState.messages)),
            ),
        )
        runMessageProjector.clearRun(runId)
    }

    /** Long press on the cursor: the full text panel, with the conversation paused underneath. */
    private fun openConversationPanel() {
        if (!conversationActive || conversationPanelOpen) return
        expectingSpeech = false
        listenJob?.cancel()
        interruptionJob?.cancel()
        speechInput.cancel()
        playback.cancelSilently()
        systemSpeech.stop()
        stopStreamingSpeech()
        conversationPanelOpen = true
        setConversationStage(VoiceStage.PAUSED)
        cursor.caption(null)
        entryEntranceComplete = false
        entryContentReady = false
        showWindow()
        if (windowView == null) {
            conversationPanelOpen = false
            startConversationListening(quiet = true)
            return
        }
        showKeyboard()
    }

    private fun closeConversationPanel() {
        if (!conversationPanelOpen) return
        conversationPanelOpen = false
        removeWindow()
        if (activeRunId == null) startConversationListening(quiet = false) else setConversationStage(VoiceStage.THINKING)
    }

    private fun closePanelOrDismiss() {
        if (conversationActive) closeConversationPanel() else dismissAndStop()
    }

    private fun endConversation() {
        if (!conversationActive) return
        dismissAndStop()
    }

    private fun teardownConversation(playEarcon: Boolean) {
        if (!conversationActive) return
        conversationActive = false
        conversationPanelOpen = false
        expectingSpeech = false
        listenJob?.cancel()
        interruptionJob?.cancel()
        speechInput.cancel()
        playback.cancelSilently()
        systemSpeech.release()
        stopStreamingSpeech()
        if (streamSpeakerCreated) streamSpeaker.release()
        VoiceTurnAudio.clear(this)
        if (playEarcon && speechSettings?.voiceEarcons != false) earcons.ended()
        conversationStage = VoiceStage.IDLE
        VoiceConversationState.end()
        cursor.hide()
        speechForeground.endConversation()
        unregisterScreenOffReceiver()
        if (startedScreenStream) ScreenStreamService.stop(this)
        startedScreenStream = false
        conversationSnapshot = null
        pendingScreen?.cancel()
        pendingScreen = null
        listenFrame?.second?.recycle()
        listenFrame = null
        streamStatusJob?.cancel()
        streamStatusJob = null
        endConversationAfterRun = false
        AndroidAgentLogger.info("Eta voice conversation ended")
    }

    private fun registerScreenOffReceiver() {
        if (screenOffReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == Intent.ACTION_SCREEN_OFF && conversationActive) {
                    if (activeRunId != null) {
                        // Do not cancel the working run; stop listening and end once it finishes.
                        AndroidAgentLogger.info("Eta voice conversation: screen off, finishing the running task first")
                        endConversationAfterRun = true
                        expectingSpeech = false
                        listenJob?.cancel()
                        interruptionJob?.cancel()
                        speechInput.cancel()
                    } else {
                        AndroidAgentLogger.info("Eta voice conversation ended: screen off")
                        endConversation()
                    }
                }
            }
        }
        registerReceiver(receiver, IntentFilter(Intent.ACTION_SCREEN_OFF), Context.RECEIVER_NOT_EXPORTED)
        screenOffReceiver = receiver
    }

    private fun unregisterScreenOffReceiver() {
        screenOffReceiver?.let { runCatching { unregisterReceiver(it) } }
        screenOffReceiver = null
    }

    /**
     * What the model sees of the screen for a conversation turn: the wake snapshot for the first
     * turn after a power-button press, otherwise a fresh cursor-free frame from the live stream
     * (or Eta's accessibility screenshot, which also excludes Eta's own overlays).
     */
    private suspend fun conversationScreen(
        prefetched: Deferred<EtaAssistantScreenContext.Snapshot>?,
    ): EtaAssistantScreenContext.Snapshot {
        var wake: EtaAssistantScreenContext.Snapshot? = null
        if (useWakeSnapshot) {
            useWakeSnapshot = false
            wake = conversationSnapshot ?: entryScreenContext?.snapshot()
            conversationSnapshot = null
        }
        // The frame taken at the end of speech is the freshest view of what the user means.
        val live = prefetched?.let { runCatching { it.await() }.getOrNull() }
            ?: withContext(Dispatchers.IO) { liveScreenSnapshot() }
        if (live.image != null) return live
        if (wake != null && (wake.image != null || wake.text.isNotBlank())) {
            return EtaAssistantScreenContext.Snapshot(
                text = wake.text.trimEnd() + "\n" + VOICE_TURN_SCREEN_RULE,
                image = wake.image,
            )
        }
        return live
    }

    /** Shows on the cursor whether the live screen stream runs, so a declined consent is visible. */
    private fun reportScreenStreamStatus() {
        streamStatusJob?.cancel()
        streamStatusJob = scope.launch(Dispatchers.Main.immediate) {
            val started = withTimeoutOrNull(STREAM_STATUS_WAIT_MS) {
                while (!(ScreenFrameHub.running && ScreenFrameHub.latestFrame != null)) delay(100)
                true
            } == true
            if (!conversationActive) return@launch
            if (started) {
                delay(1_000)
                val stats = ScreenFrameHub.stats.value
                val fps = stats.fps.roundToInt()
                AndroidAgentLogger.info(
                    "Eta voice conversation live screen on fps=$fps content_fps=${stats.contentFps} size=${stats.width}x${stats.height}",
                )
                if (conversationStage == VoiceStage.LISTENING) {
                    cursor.caption(getString(R.string.voice_live_screen_on, fps, stats.width, stats.height), 3_000L)
                }
            } else {
                val reason = ScreenFrameHub.stats.value.error ?: "not_started"
                AndroidAgentLogger.warn("Eta voice conversation live screen off reason=$reason")
                cursor.caption(getString(R.string.voice_live_screen_off), 5_000L)
            }
        }
    }

    /** Screen when listening began (Skytaps-style burst: an earlier keyframe if the screen moved). */
    @Volatile private var listenFrame: Pair<IntArray, android.graphics.Bitmap>? = null

    private fun rememberListenFrame() {
        val frame = ScreenFrameHub.latestFrame
        if (frame == null || !ScreenFrameHub.running) return
        val previous = listenFrame
        if (previous != null && !ScreenFrameMath.changed(previous.first, frame.signature)) return
        val bitmap = frame.toBitmap() ?: return
        listenFrame = frame.signature to bitmap
        previous?.second?.recycle()
    }

    private suspend fun liveScreenSnapshot(): EtaAssistantScreenContext.Snapshot {
        val started = SystemClock.uptimeMillis()
        var source = "none"
        var bitmap: android.graphics.Bitmap? = null
        var frameStamp: String? = null
        if (ScreenFrameHub.running) {
            val clean = ScreenFrameHub.cleanBitmap(LIVE_FRAME_TIMEOUT_MS)
            bitmap = clean?.second
            if (clean != null) {
                source = "live_stream"
                val stats = ScreenFrameHub.stats.value
                frameStamp = "frame_id=${clean.first.sequence}, ${clean.first.width}x${clean.first.height}, " +
                    "age ${SystemClock.uptimeMillis() - clean.first.uptimeMs} ms, stream ${stats.fps.roundToInt()} fps"
                // Only the newest frame is sent; the frame from when the user started speaking is not.
            }
        }
        val service = AgentAccessibilityService.current()
        if (bitmap == null && service != null) {
            bitmap = runCatching { service.captureScreenshotExcludingOverlays().bitmap }.getOrNull()
            if (bitmap != null) source = "accessibility"
        }
        val image = bitmap?.let { frame ->
            runCatching { AgentImageCodec.fromLiveScreenBitmap(frame, source = "assistant_live_screen") }
                .getOrNull()
                .also { if (!frame.isRecycled) frame.recycle() }
        }
        val foreground = runCatching { service?.currentPackageName() }.getOrNull()
        AndroidAgentLogger.info(
            "Eta voice conversation screen frame source=$source ok=${image != null} " +
                "elapsedMs=${SystemClock.uptimeMillis() - started}",
        )
        val text = buildString {
            appendLine("Current screen captured at Unix ms ${System.currentTimeMillis()} during a hands-free voice conversation (Eta's own cursor is not in the image).")
            if (!foreground.isNullOrBlank()) appendLine("Foreground app: $foreground")
            appendLine(if (image != null) "A screenshot of the current screen is attached." else "No screenshot was available.")
            if (frameStamp != null) appendLine("Live frame: $frameStamp.")
            appendLine(VOICE_TURN_SCREEN_RULE)
            append("The user is speaking; keep spoken replies short and natural.")
        }
        return EtaAssistantScreenContext.Snapshot(text, image)
    }

    private fun showWindow() {
        if (windowView != null) return
        val generation = entryGeneration
        val wm = getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        val view = createComposeView {
            val appearance by AppearanceSettingsRepository.settingsFlow()
                .collectAsStateWithLifecycle(initialValue = AppearanceSettings())
            AgentAppTheme(
                appearance = appearance,
                applyDensityScale = false,
            ) {
                // ColorOS 在 Overlay 窗口切换期间可能短暂使用软件画布；RuntimeShader
                // 无法在该画布绘制，因此浮窗统一使用 Miuix 的圆角回退路径。
                CompositionLocalProvider(LocalSquircleEnabled provides false,
                    LocalSpeechPlayback provides playback,
                    LocalSpeechPlaybackEnabled provides (speechSettings?.let { it.tts != TtsProvider.NONE } == true)) {
                    SpeechPlaybackErrors(playback)
                    EtaVoicePanel(
                        state = uiState,
                        speech = speechState,
                        recognitionEnabled = speechSettings?.recognitionEnabled,
                        entranceComplete = entryEntranceComplete,
                        onEntranceFinished = {
                            if (generation == entryGeneration) {
                                entryEntranceComplete = true
                                presentEntryInput()
                            }
                        },
                        onContentReady = {
                            if (generation == entryGeneration) {
                                entryContentReady = true
                                presentEntryInput()
                            }
                        },
                        onInputFocus = {
                            entryInputPending = false
                            if (!speechState.active && speechState.hasFeedback) {
                                speechState = EtaSpeechState()
                            }
                        },
                        speechLevel = { speechLevel },
                        onMicrophone = ::startSpeech,
                        onCancelSpeech = ::cancelSpeech,
                        onFinishSpeech = { speechInput.finish() },
                        onOpenSpeechSettings = {
                            openSpeechSettings(this)
                            dismissAndStop()
                        },
                        onKeyboard = ::switchToKeyboard,
                        input = inputText,
                        inputFocusRequestKey = inputFocusRequestKey,
                        onInputEdited = {
                            if (!speechState.active && speechState.hasFeedback) {
                                speechState = EtaSpeechState()
                            }
                        },
                        onSuggestionClick = ::submitPrompt,
                        onSubmit = ::submitInput,
                        onStop = ::stopCurrentRun,
                        onClose = ::closePanelOrDismiss,
                        canOpenConversation = activeRunId == null &&
                            uiState.messages.any { message ->
                                message is AgentMessageUi && message.content.isNotBlank()
                            },
                        handoffRunning = handoffInProgress,
                        exitRequested = handoffExitRequested,
                        onOpenConversation = ::openConversation,
                    )
                }
            }
        }
        // 窗口由 Service 通过 WindowManager 挂载，Activity.setShowWhenLocked 无法作用于该窗口。
        @Suppress("DEPRECATION")
        val showWhenLocked = WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                showWhenLocked or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.START
            dimAmount = 0f
            setFitInsetsTypes(0)
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING or
                WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
            title = "EtaAssistantOverlay"
        }
        runCatching { wm.addView(view, params) }.onFailure { throwable ->
            AndroidAgentLogger.warnThrottled("eta_assistant_overlay_add_failed") {
                "Eta assistant overlay addView failed: type=${throwable.javaClass.simpleName}"
            }
            return
        }
        windowManager = wm
        windowView = view
        windowParams = params
        registerSystemBackCallback(view)
        view.requestFocus()
    }

    private fun createComposeView(content: @Composable () -> Unit): ComposeView =
        ComposeView(this).apply {
            setLayerType(View.LAYER_TYPE_HARDWARE, null)
            isFocusableInTouchMode = true
            setViewTreeLifecycleOwner(this@EtaAssistantOverlayService)
            setViewTreeSavedStateRegistryOwner(this@EtaAssistantOverlayService)
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent(content)
        }

    private fun registerSystemBackCallback(view: View) {
        unregisterSystemBackCallback()
        val dispatcher = view.findOnBackInvokedDispatcher()
        if (dispatcher == null) {
            AndroidAgentLogger.warn("Eta assistant overlay back dispatcher unavailable")
            return
        }
        val callback = OnBackInvokedCallback(::closePanelOrDismiss)
        dispatcher.registerOnBackInvokedCallback(
            OnBackInvokedDispatcher.PRIORITY_OVERLAY,
            callback,
        )
        backInvokedDispatcher = dispatcher
        backInvokedCallback = callback
    }

    private fun unregisterSystemBackCallback() {
        val dispatcher = backInvokedDispatcher
        val callback = backInvokedCallback
        backInvokedDispatcher = null
        backInvokedCallback = null
        if (dispatcher != null && callback != null) {
            dispatcher.unregisterOnBackInvokedCallback(callback)
        }
    }

    private fun showKeyboard() {
        entryInputPending = false
        uiState = uiState.copy(phase = EtaVoicePhase.READY)
        updateSoftInput(visible = true)
        inputFocusRequestKey++
    }

    private fun submitInput() {
        val prompt = inputText.text.toString().trim()
        if (prompt.isBlank() || activeRunId != null) return
        submitPrompt(prompt)
    }

    private fun submitPrompt(prompt: String) = submitPromptInternal(prompt, fromSpeech = false)

    private fun submitPromptInternal(prompt: String, fromSpeech: Boolean, inputAudioPath: String? = null) {
        val normalized = prompt.trim()
        if (normalized.isBlank() || activeRunId != null) return
        entryInputPending = false
        inputFocusRequestKey = -1
        speechInput.cancel()
        speechState = EtaSpeechState()
        playback.stop()
        val capture = entryScreenContext
        val conversationTurn = conversationActive
        val prefetchedScreen = if (conversationTurn) pendingScreen else null
        pendingScreen = null
        firstTextLogged = false
        inputText.clearText()
        activeRunId = UUID.randomUUID().toString()
        val runId = activeRunId ?: return
        if (conversationTurn) beginStreamingSpeech(runId)
        uiState = uiState.copy(
            phase = EtaVoicePhase.PROCESSING,
            messages = uiState.messages + UserMessageUi(
                id = "user-$runId",
                content = normalized,
            ),
        )
        updateSoftInput(visible = false)
        runJob = scope.launch {
            val speechConfig = if (fromSpeech) SpeechSettingsRepository.settings() else null
            val screen = if (conversationTurn) {
                conversationScreen(prefetchedScreen)
            } else {
                capture?.snapshot() ?: EtaAssistantScreenContext.Snapshot()
            }
            // Only the newest compressed frame goes with a voice turn; older ones stay out.
            val runImages = if (conversationTurn) listOfNotNull(screen.image) else screen.extraImages + listOfNotNull(screen.image)
            val config = AgentModelClient.loadConfig()
            val payload = AgentExternalArchivePayload(
                userText = normalized,
                conversationKey = conversationKey,
                title = normalized.take(40),
            )
            val outcome = runtimeClient.run(
                request = AgentRuntimeWire.RunRequest(
                    runId = runId,
                    prompt = normalized,
                    assistantScreenContext = screen.text,
                    config = config,
                    images = runImages,
                    history = if (conversationTurn) VoiceHistory.textOnly(conversationHistory) else conversationHistory,
                    inputAudioPath = inputAudioPath.orEmpty(),
                    modelSessionId = conversationKey,
                    handoff = AgentRuntimeWire.EntryHandoff(
                        id = "$conversationKey:$runId",
                        source = AgentRuntimeWire.ETA_VOICE_HANDOFF_SOURCE,
                        payload = payload.toJson(),
                        dismissEntrySurfaceOnForegroundOperation = true,
                    ),
                ),
                onEvent = { event -> handleRuntimeEvent(runId, event) },
            )
            VoiceTurnAudio.delete(inputAudioPath)
            val result = (outcome as? AgentRuntimeClient.RunOutcome.Completed)?.result
                ?: return@launch
            val shouldStopAfterResult = withContext(Dispatchers.Main.immediate) {
                if (activeRunId != runId) return@withContext false
                flushPendingDelta(runId)
                activeRunId = null
                runJob = null
                if (result.contextSnapshot != null) {
                    conversationHistory = result.contextSnapshot.messages
                } else if (result.ok) {
                    conversationHistory = conversationHistory +
                        AgentModelClient.buildUserHistoryMessage(normalized, runImages) + result.transcript
                }
                // Earlier voice turns keep their text only: no screenshot is ever sent twice.
                if (conversationTurn) conversationHistory = VoiceHistory.textOnly(conversationHistory)
                if (result.ok) {
                    uiState = uiState.copy(
                        phase = EtaVoicePhase.READY,
                        messages = finishRunMessages(runId, result),
                    )
                } else {
                    uiState = uiState.copy(
                        phase = EtaVoicePhase.ERROR,
                        messages = finishRunMessages(runId, result),
                    )
                }
                if (conversationActive && !conversationPanelOpen) {
                    val messageId = uiState.messages.filterIsInstance<AgentMessageUi>().lastOrNull()?.id ?: runId
                    onConversationRunFinished(messageId, result)
                    return@withContext false
                }
                if (!hiddenForForegroundOperation && windowView?.isShown == true && result.ok &&
                    getSystemService(PowerManager::class.java).isInteractive &&
                    speechConfig?.autoSpeak == true && speechConfig.tts != TtsProvider.NONE) {
                    val messageId = uiState.messages.filterIsInstance<AgentMessageUi>().lastOrNull()?.id ?: runId
                    playback.speak(messageId, result.content, settings = speechConfig)
                }
                if (!hiddenForForegroundOperation) {
                    updateSoftInput(visible = false)
                }
                hiddenForForegroundOperation
            }
            runtimeClient.ackResult(runId)
            if (shouldStopAfterResult) {
                withContext(Dispatchers.Main.immediate) {
                    if (activeRunId == null) {
                        removeWindow()
                        stopSelf()
                    }
                }
            }
        }
    }

    private fun handleRuntimeEvent(runId: String, event: AgentEvent) {
        scope.launch(Dispatchers.Main.immediate) {
            if (activeRunId != runId) return@launch
            if (AgentOverlayVisibilityPolicy.shouldDismissEntrySurfaceFor(event)) {
                hideForForegroundOperation()
            }
            if (conversationActive && !conversationPanelOpen && event is AgentEvent.ToolStarted) {
                cursor.caption(toolDisplayName(resources, event.name), 2_500L)
            }
            if (conversationActive && !conversationPanelOpen) {
                when {
                    event is AgentEvent.AssistantBlockDelta && event.kind == AgentEvent.AssistantBlockKind.TEXT ->
                        onStreamedReplyText(runId, event.delta)
                    event is AgentEvent.ToolStarted -> flushStreamedSentence(runId)
                    event is AgentEvent.AssistantBlockStart && event.kind == AgentEvent.AssistantBlockKind.TEXT ->
                        flushStreamedSentence(runId)
                    else -> Unit
                }
            }
            if (event is AgentEvent.AssistantBlockDelta) {
                if (event.kind == AgentEvent.AssistantBlockKind.TOOL_CALL || event.delta.isEmpty()) return@launch
                eventCoalescer.append(runId, event)?.let { ready ->
                    uiState = projectRuntimeEvent(runId, ready, uiState)
                }
                if (deltaFlushJob?.isActive != true) {
                    deltaFlushJob = scope.launch(Dispatchers.Main.immediate) {
                        delay(50)
                        deltaFlushJob = null
                        if (activeRunId == runId) flushPendingDelta(runId)
                    }
                }
            } else {
                flushPendingDelta(runId)
                uiState = projectRuntimeEvent(runId, event, uiState)
            }
            if (conversationActive && !conversationPanelOpen && event is AgentEvent.AssistantBlockDelta &&
                event.kind == AgentEvent.AssistantBlockKind.TEXT
            ) {
                // Streaming output: show the reply on the cursor bubble as it arrives.
                val text = uiState.messages.filterIsInstance<AgentMessageUi>().lastOrNull()?.content.orEmpty()
                if (text.isNotBlank()) {
                    if (!firstTextLogged) {
                        firstTextLogged = true
                        AndroidAgentLogger.info("Eta voice conversation first reply text shown")
                    }
                    cursor.caption(SpeechText.readable(text).takeLast(180), 6_000L)
                }
            }
        }
    }

    private var firstTextLogged = false

    private fun flushPendingDelta(runId: String) {
        deltaFlushJob?.cancel()
        deltaFlushJob = null
        eventCoalescer.flush(runId)?.let { event ->
            uiState = projectRuntimeEvent(runId, event, uiState)
        }
    }

    private fun projectRuntimeEvent(
        runId: String,
        event: AgentEvent,
        state: EtaVoiceUiState,
    ): EtaVoiceUiState {
        var messages = runMessageProjector.applyEvent(runId, event, state.messages)
        var phase = state.phase
        when (event) {
            is AgentEvent.UserSupplementReceived -> {
                val id = "user-$runId-supplement-${event.index}"
                if (messages.none { it.id == id }) {
                    messages = messages + UserMessageUi(id = id, content = event.text)
                }
            }
            is AgentEvent.RunFailed -> phase = EtaVoicePhase.ERROR
            else -> Unit
        }
        return state.copy(messages = messages, phase = phase)
    }

    private fun finishRunMessages(
        runId: String,
        result: AgentRuntimeWire.RunResult,
    ): List<AgentChatMessageUi> {
        var messages = runMessageProjector.finalizeText(
            runId,
            runMessageProjector.finalizeThinking(runId, uiState.messages),
        )
        if (!result.ok) {
            messages = runMessageProjector.failRunningTools(
                result.error ?: SYNTHETIC_RUNTIME_FAILED,
                messages,
            )
        }
        val notice = when {
            result.ok && result.content.isBlank() -> SystemNoticeCode.EmptyResult
            !result.ok && (
                result.error == LEGACY_STOPPED_ERROR ||
                    result.error == SYNTHETIC_STOPPED ||
                    result.error == "Stopped" ||
                    result.error == getString(R.string.runtime_err_stopped)
                ) -> SystemNoticeCode.Stopped
            !result.ok -> SystemNoticeCode.RuntimeFailed
            else -> null
        }
        messages = AgentRunMessageProjector.applyResult(
            runId, messages, result.content, notice,
            detail = result.error.takeIf { notice == SystemNoticeCode.RuntimeFailed },
        )
        runMessageProjector.clearRun(runId)
        return messages
    }

    private fun stopCurrentRun() {
        val runId = activeRunId
        if (runId != null) {
            flushPendingDelta(runId)
            activeRunId = null
            requestRuntimeCancellation(runId)
            runJob?.cancel()
            runJob = null
            uiState = uiState.copy(
                phase = EtaVoicePhase.READY,
                messages = runMessageProjector.failRunningTools(
                    SYNTHETIC_STOPPED,
                    runMessageProjector.finalizeText(
                        runId,
                        runMessageProjector.finalizeThinking(runId, uiState.messages),
                    ),
                ),
            )
            runMessageProjector.clearRun(runId)
            updateSoftInput(visible = true)
            inputFocusRequestKey++
        } else {
            dismissAndStop()
        }
    }

    private fun cancelCurrentRun() {
        playback.stop()
        speechInput.cancel()
        speechState = EtaSpeechState()
        val runId = activeRunId ?: return
        flushPendingDelta(runId)
        activeRunId = null
        requestRuntimeCancellation(runId)
        runJob?.cancel()
        runJob = null
    }

    private fun requestRuntimeCancellation(runId: String) {
        runCatching {
            cancellationExecutor.execute { runtimeClient.cancelRun(runId) }
        }
    }

    private fun updateSoftInput(visible: Boolean) {
        val wm = windowManager ?: return
        val view = windowView ?: return
        val params = windowParams ?: return
        params.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING or
            if (visible) {
                WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE
            } else {
                WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
            }
        runCatching { wm.updateViewLayout(view, params) }
    }

    private fun hideForForegroundOperation(onComplete: ((Boolean) -> Unit)? = null) {
        if (conversationActive) {
            // The cursor stays (it never takes touches and is excluded from screenshots);
            // only the optional text panel steps away from the app the agent operates.
            EtaVoiceInteractionSession.requestHideForForegroundOperation(this)
            if (conversationPanelOpen) {
                conversationPanelOpen = false
                removeWindow(onComplete)
            } else {
                onComplete?.invoke(true)
            }
            return
        }
        hiddenForForegroundOperation = true
        EtaVoiceInteractionSession.requestHideForForegroundOperation(this)
        removeWindow(onComplete)
    }

    private fun removeWindow(onComplete: ((Boolean) -> Unit)? = null) {
        entryShownUptimeMs = 0L
        entryInputPending = false
        playback.stop()
        speechInput.cancel()
        speechState = EtaSpeechState()
        unregisterSystemBackCallback()
        detachingWindowView?.let { detachingView ->
            onComplete?.let(windowDetachCallbacks::add)
            if (!detachingView.isAttachedToWindow) {
                finishWindowDetach(success = true)
            }
            return
        }

        val view = windowView
        val wm = windowManager
        if (view == null || wm == null || !view.isAttachedToWindow) {
            windowView = null
            windowParams = null
            windowManager = null
            onComplete?.invoke(true)
            return
        }

        onComplete?.let(windowDetachCallbacks::add)
        val attachListener = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) = Unit

            override fun onViewDetachedFromWindow(view: View) {
                view.removeOnAttachStateChangeListener(this)
                finishWindowDetach(success = true)
            }
        }
        detachingWindowView = view
        view.addOnAttachStateChangeListener(attachListener)

        val removed = runCatching {
            (getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager)
                ?.hideSoftInputFromWindow(view.windowToken, 0)
            wm.removeView(view)
            view.disposeComposition()
            true
        }.getOrElse { throwable ->
            view.removeOnAttachStateChangeListener(attachListener)
            AndroidAgentLogger.warnThrottled("eta_assistant_overlay_remove_failed") {
                "Eta assistant overlay removeView failed: type=${throwable.javaClass.simpleName}"
            }
            false
        }
        if (!removed) {
            finishWindowDetach(success = false)
            return
        }

        windowView = null
        windowParams = null
        windowManager = null
        if (!view.isAttachedToWindow) {
            view.removeOnAttachStateChangeListener(attachListener)
            finishWindowDetach(success = true)
        }
    }

    private fun finishWindowDetach(success: Boolean) {
        detachingWindowView = null
        val callbacks = windowDetachCallbacks.toList()
        windowDetachCallbacks.clear()
        callbacks.forEach { callback -> callback(success) }
    }

    private fun dismissAndStop() {
        if (conversationActive) teardownConversation(playEarcon = true)
        if (dismissalJob?.isActive == true) return
        entryGeneration++
        EtaAssistantScreenContexts.release(entryScreenContext?.id)
        entryScreenContext = null
        cancelCurrentRun()
        handoffExitRequested = true
        dismissalJob = scope.launch(Dispatchers.Main.immediate) {
            delay(HANDOFF_EXIT_DURATION_MS)
            removeWindow()
            stopSelf()
        }
    }

    private fun openConversation() {
        if (handoffInProgress || activeRunId != null || uiState.messages.isEmpty()) return
        handoffInProgress = true
        AndroidAgentLogger.info("Eta assistant handoff requested")
        updateSoftInput(visible = false)
        val intent = Intent(this, MainActivity::class.java)
            .setAction(ACTION_OPEN_CONVERSATION)
            .putExtra(EXTRA_CONVERSATION_KEY, conversationKey)
            .addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_NO_ANIMATION,
            )
        val creatorOptions = ActivityOptions.makeBasic().apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                pendingIntentCreatorBackgroundActivityStartMode = conversationHandoffStartMode()
            }
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            HANDOFF_REQUEST_CODE,
            intent,
            PendingIntent.FLAG_CANCEL_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            creatorOptions.toBundle(),
        )
        val senderOptions = ActivityOptions.makeBasic().apply {
            pendingIntentBackgroundActivityStartMode = conversationHandoffStartMode()
        }
        runCatching { pendingIntent.send(this, 0, null, null, null, null, senderOptions.toBundle()) }
            .onFailure {
                handoffInProgress = false
                AndroidAgentLogger.warn("Eta assistant handoff activity launch failed")
                return
            }
        scope.launch(Dispatchers.Main.immediate) {
            delay(HANDOFF_TIMEOUT_MS)
            if (handoffInProgress) {
                AndroidAgentLogger.warn("Eta assistant handoff timed out waiting for chat")
                handoffInProgress = false
            }
        }
    }

    private fun finishHandoff() {
        if (!handoffInProgress) return
        if (handoffExitRequested) return
        AndroidAgentLogger.info("Eta assistant handoff chat ready")
        if (conversationActive) teardownConversation(playEarcon = false)
        handoffExitRequested = true
        scope.launch(Dispatchers.Main.immediate) {
            delay(HANDOFF_EXIT_DURATION_MS)
            handoffInProgress = false
            removeWindow()
            stopSelf()
        }
    }

    internal companion object {
        const val ACTION_SHOW = "io.github.mangi.eta.agent.voice.SHOW"
        const val ACTION_OPEN_CONVERSATION = "io.github.mangi.eta.agent.voice.OPEN_CONVERSATION"
        const val EXTRA_CONVERSATION_KEY = "io.github.mangi.eta.agent.voice.extra.CONVERSATION_KEY"
        private const val EXTRA_SCREEN_CONTEXT_ID = "assistant_screen_context_id"
        private const val ACTION_HANDOFF_READY = "io.github.mangi.eta.agent.voice.HANDOFF_READY"
        private const val HANDOFF_TIMEOUT_MS = 5_000L
        private const val HANDOFF_EXIT_DURATION_MS = 220L
        private const val HANDOFF_REQUEST_CODE = 0x455441
        private const val LEGACY_STOPPED_ERROR = "已停止"
        private const val SYNTHETIC_STOPPED = "eta_status:stopped"
        private const val SYNTHETIC_RUNTIME_FAILED = "eta_status:runtime_failed"
        private const val FOREGROUND_DISMISS_TIMEOUT_MS = 2_000L
        private const val EARCON_GAP_MS = 180L
        private const val QUICK_NO_SPEECH_MS = 1_500L
        private const val QUICK_NO_SPEECH_BACKOFF_MS = 400L
        private const val INTERRUPTION_RECHECK_MS = 300L
        private const val MAX_SILENT_RESTARTS = 6
        private const val MAX_SPEECH_FAILURES = 3
        private const val SPEECH_RETRY_DELAY_MS = 300L
        /** Prompt text of a voice turn sent as audio; the audio part carries what the user said. */
        private const val VOICE_AUDIO_PROMPT =
            "[voice message] The user's spoken request is the attached audio. Understand it and act on it; " +
                "reply in the language the user spoke."
        private const val LIVE_FRAME_TIMEOUT_MS = 700L
        private const val STREAM_STATUS_WAIT_MS = 12_000L
        /** Voice-turn rule: the attached frame is the live screen; act on it instead of searching. */
        private const val VOICE_TURN_SCREEN_RULE =
            "The attached image is the user's live screen right now. Act on it directly. " +
                "For 'this/here/that' questions, answer from the image. " +
                "Don't search apps, memory, or location unless the user asks. " +
                "To tap something you see, use coordinate_space=normalized (0-999) on this image."
        internal const val FRESH_ENTRY_COALESCE_WINDOW_MS = 5_000L
        private val mainHandler = Handler(Looper.getMainLooper())

        @Volatile
        private var activeService: EtaAssistantOverlayService? = null

        /** True while the hands-free conversation runs; the system session must not end it. */
        fun isConversationActive(): Boolean = activeService?.conversationActive == true

        fun hasFreshVisibleEntry(nowUptimeMs: Long = SystemClock.uptimeMillis()): Boolean =
            activeService?.isFreshVisibleEntry(nowUptimeMs) == true

        internal fun shouldCoalesceFreshEntry(
            hasWindow: Boolean,
            isDetaching: Boolean,
            isDismissing: Boolean,
            hiddenForForegroundOperation: Boolean,
            handoffInProgress: Boolean,
            handoffExitRequested: Boolean,
            hasActiveRun: Boolean,
            hasMessages: Boolean,
            entryShownUptimeMs: Long,
            nowUptimeMs: Long,
            coalesceWindowMs: Long = FRESH_ENTRY_COALESCE_WINDOW_MS,
        ): Boolean {
            if (!hasWindow || isDetaching || isDismissing) return false
            if (hiddenForForegroundOperation || handoffInProgress || handoffExitRequested) return false
            if (hasActiveRun || hasMessages) return false
            if (entryShownUptimeMs <= 0L) return false
            return nowUptimeMs - entryShownUptimeMs in 0L..coalesceWindowMs
        }

        /**
         * Eta 自己拥有入口浮层，直接关闭并等待具体 View detach；不能按包名猜测，
         * 因为入口、Runtime 与结果浮层都属于同一个包。
         */
        fun dismissForForegroundOperation(context: Context): Boolean {
            val service = activeService
            if (service == null) {
                EtaVoiceInteractionSession.requestHideForForegroundOperation(context)
                return true
            }
            if (Looper.myLooper() == Looper.getMainLooper()) {
                service.hideForForegroundOperation()
                return service.windowView == null && service.detachingWindowView == null
            }

            val completed = CountDownLatch(1)
            val dismissed = AtomicBoolean(false)
            mainHandler.post {
                val current = activeService
                if (current == null) {
                    EtaVoiceInteractionSession.requestHideForForegroundOperation(context)
                    dismissed.set(true)
                    completed.countDown()
                } else if (current !== service) {
                    completed.countDown()
                } else {
                    current.hideForForegroundOperation { success ->
                        dismissed.set(success)
                        completed.countDown()
                    }
                }
            }
            return try {
                completed.await(FOREGROUND_DISMISS_TIMEOUT_MS, TimeUnit.MILLISECONDS) &&
                    dismissed.get()
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
        }

        fun show(context: Context, screenContextId: String?) {
            context.applicationContext.startService(
                Intent(context.applicationContext, EtaAssistantOverlayService::class.java)
                    .setAction(ACTION_SHOW)
                    .putExtra(EXTRA_SCREEN_CONTEXT_ID, screenContextId),
            )
        }

        fun dismiss(context: Context) {
            context.applicationContext.stopService(
                Intent(context.applicationContext, EtaAssistantOverlayService::class.java),
            )
        }

        fun notifyHandoffReady(context: Context) {
            context.applicationContext.startService(
                Intent(context.applicationContext, EtaAssistantOverlayService::class.java)
                    .setAction(ACTION_HANDOFF_READY),
            )
        }
    }
}
