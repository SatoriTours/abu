package local.abu.ui.components

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.util.Locale

internal class ChatVoice {
    var listening by mutableStateOf(false)
    var speaking by mutableStateOf(false)
    private var recognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    var alive = true
    private var generation = 0

    fun stop() {
        generation++
        recognizer?.cancel()
        recognizer?.destroy()
        recognizer = null
        tts?.stop()
        tts?.shutdown()
        tts = null
        listening = false
        speaking = false
    }

    fun listen(context: android.content.Context, result: (String) -> Unit, notice: (String) -> Unit) {
        if (!alive || Build.VERSION.SDK_INT < 31 || !SpeechRecognizer.isOnDeviceRecognitionAvailable(context)) {
            notice("此设备没有可用的本地语音识别。请使用文字，或在系统中安装离线识别服务和语言包。")
            return
        }
        stop()
        val run = generation
        try {
            recognizer = SpeechRecognizer.createOnDeviceSpeechRecognizer(context).also { engine ->
                engine.setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {}
                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() {}
                    override fun onPartialResults(partialResults: Bundle?) {}
                    override fun onEvent(eventType: Int, params: Bundle?) {}
                    override fun onError(error: Int) {
                        if (!alive || run != generation) return
                        stop()
                        notice(when (error) {
                            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "麦克风权限不足，请在系统设置中授权。"
                            SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE, SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED -> "未安装当前语言的离线识别包。"
                            else -> "本地识别未完成，请重试或输入文字。"
                        })
                    }
                    override fun onResults(results: Bundle?) {
                        if (!alive || run != generation) return
                        val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                        stop()
                        if (text.isNotBlank()) result(text) else notice("没有识别到可用文字。")
                    }
                })
            }
            listening = true
            recognizer?.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
            })
        } catch (_: RuntimeException) {
            stop()
            notice("无法启动本地语音识别，请检查系统离线识别服务。")
        }
    }

    fun read(context: android.content.Context, text: String, notice: (String) -> Unit) {
        if (!alive || text.isBlank()) return
        stop()
        val run = generation
        speaking = true
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        try {
            tts = TextToSpeech(context) { status ->
                handler.post {
                    if (!alive || run != generation) return@post
                    val engine = tts ?: return@post
                    val voice = if (status == TextToSpeech.SUCCESS) engine.voices?.firstOrNull {
                        !it.isNetworkConnectionRequired && it.locale.language == Locale.getDefault().language
                    } else null
                    if (voice == null || engine.setVoice(voice) != TextToSpeech.SUCCESS) {
                        stop()
                        notice("系统没有当前语言的离线朗读语音。请在系统朗读设置中安装。")
                        return@post
                    }
                    engine.setOnUtteranceProgressListener(object : android.speech.tts.UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) {}
                        override fun onDone(utteranceId: String?) {
                            handler.post { if (run == generation && utteranceId == "abu-answer-last") stop() }
                        }
                        @Deprecated("Android callback")
                        override fun onError(utteranceId: String?) {
                            handler.post { if (run == generation) { stop(); notice("本地朗读未完成。") } }
                        }
                    })
                    val points = text.codePointCount(0, text.length)
                    val chunk = text.substring(0, text.offsetByCodePoints(0, minOf(points, 1800)))
                    if (engine.speak(chunk, TextToSpeech.QUEUE_FLUSH, null, if (chunk.length == text.length) "abu-answer-last" else "abu-answer-part") != TextToSpeech.SUCCESS) {
                        stop()
                        notice("本地朗读未能启动。")
                    } else if (points > 1800) {
                        // Each request stays under the system engine's input bound.
                        var offset = chunk.length
                        while (offset < text.length) {
                            val end = text.offsetByCodePoints(offset, minOf(1800, text.codePointCount(offset, text.length)))
                            val id = if (end == text.length) "abu-answer-last" else "abu-answer-part"
                            if (engine.speak(text.substring(offset,end), TextToSpeech.QUEUE_ADD,null,id) != TextToSpeech.SUCCESS) {
                                stop()
                                notice("本地朗读提前停止。")
                                return@post
                            }
                            offset = end
                        }
                    }
                }
            }
        } catch (_: RuntimeException) {
            stop()
            notice("无法启动系统的离线朗读。")
        }
    }
}

@Composable
internal fun useChatVoice(owner: Any, token: String, draft: (String) -> Unit, notice: (String) -> Unit): Pair<ChatVoice, () -> Unit> {
    val context = LocalContext.current.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val voice = remember(owner, token, lifecycle) { ChatVoice() }
    val currentDraft by rememberUpdatedState(draft)
    val currentNotice by rememberUpdatedState(notice)
    val permission = remember { ChatVoicePermission() }
    fun hasMicrophonePermission() = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
        PackageManager.PERMISSION_GRANTED
    fun deliverPermission() {
        if (!voice.alive) return
        val result = permission.take(voice, lifecycle.currentState == Lifecycle.State.RESUMED) ?: return
        when {
            result == ChatVoicePermission.Result.Stopped -> currentNotice("本地语音输入已中止。可再次启动，或继续输入文字。")
            result == ChatVoicePermission.Result.Granted && hasMicrophonePermission() ->
                voice.listen(context, currentDraft, currentNotice)
            else -> currentNotice("麦克风权限未授予。可以继续输入文字，或在系统设置中授权。")
        }
    }
    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        permission.complete(granted)
        deliverPermission()
    }
    DisposableEffect(voice, lifecycle) {
        val watcher = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> deliverPermission()
                Lifecycle.Event.ON_STOP -> {
                    permission.stopCapture(voice)
                    voice.stop()
                }
                else -> Unit
            }
        }
        lifecycle.addObserver(watcher)
        onDispose {
            lifecycle.removeObserver(watcher)
            permission.invalidate(voice)
            voice.alive = false
            voice.stop()
        }
    }
    return voice to {
        if (voice.listening) voice.stop()
        else if (lifecycle.currentState != Lifecycle.State.RESUMED) Unit
        else if (Build.VERSION.SDK_INT < 31 || !SpeechRecognizer.isOnDeviceRecognitionAvailable(context)) {
            currentNotice("此设备没有可用的本地语音识别，请使用文字或安装系统离线识别服务。")
        } else if (hasMicrophonePermission()) {
            voice.listen(context, currentDraft, currentNotice)
        } else if (permission.request(voice)) {
            try {
                permissions.launch(Manifest.permission.RECORD_AUDIO)
            } catch (_: IllegalStateException) {
                permission.complete(false)
                deliverPermission()
            }
        }
    }
}
