package inc.`fun`.joyride.gemini

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.media.*
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.util.Base64
import android.util.Log
import inc.`fun`.joyride.tools.ToolContext
import inc.`fun`.joyride.tools.ToolRegistry
import kotlinx.coroutines.*
import okhttp3.*
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.sqrt

/**
 * Common interface for both real-time Gemini Live API WebSocket voice sessions
 * and the modular STT + Gemini + TTS fallback pipeline.
 */
interface VoiceSessionController : AutoCloseable {
    fun start()
    fun setMuted(muted: Boolean)
    fun speak(text: String)
    fun sendTextInstruction(text: String)
}

/**
 * Real-time bidirectional voice & vision session using Google's official Gemini Live API
 * WebSocket endpoint (BidiGenerateContent, e.g. gemini-live-1).
 *
 * Features:
 * - 16kHz PCM mono mic capture with RMS Voice Activity Detection (VAD).
 * - 24kHz PCM mono playback with barge-in / interruption flush.
 * - Live toolCall / toolResponse execution bridged directly to ToolRegistry.
 * - Graceful error callback so caller can fall back to ModularVoicePipeline if unsupported.
 */
class GeminiLiveVoiceClient(
    private val apiKey: String,
    private val model: String,
    private val tools: ToolRegistry,
    private val toolContextProvider: () -> ToolContext?,
    private val onStatus: (String) -> Unit,
    private val onTranscript: (String) -> Unit,
    private val onFallbackRequired: (String) -> Unit
) : VoiceSessionController {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val client = OkHttpClient.Builder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    @Volatile private var ws: WebSocket? = null
    @Volatile private var closed = false
    @Volatile private var muted = true
    @Volatile private var ready = false
    private var recorder: AudioRecord? = null
    private var player: AudioTrack? = null
    private var recordJob: Job? = null

    override fun start() {
        val url = "wss://generativelanguage.googleapis.com/ws/" +
            "google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent" +
            "?key=${apiKey.trim()}"
        val request = Request.Builder().url(url).build()
        ws = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                onStatus("Connected to Gemini Live")
                val setup = JSONObject().put(
                    "setup",
                    JSONObject()
                        .put("model", "models/${model.removePrefix("models/")}")
                        .put(
                            "generationConfig",
                            JSONObject().put("responseModalities", JSONArray().put("AUDIO"))
                        )
                        .put(
                            "systemInstruction",
                            JSONObject().put(
                                "parts",
                                JSONArray().put(
                                    JSONObject().put(
                                        "text",
                                        "You are Joy, a fast, helpful Android voice assistant. Use the provided tools to observe and control the phone."
                                    )
                                )
                            )
                        )
                        .put("tools", tools.toGeminiToolsArray())
                )
                webSocket.send(setup.toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handleServerMessage(text)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (closed) return
                Log.w("Joyride", "Live API error: ${t.javaClass.simpleName} HTTP ${response?.code}")
                if (!ready) {
                    onFallbackRequired("Gemini Live unavailable (${response?.code ?: t.javaClass.simpleName}); switching to voice pipeline.")
                } else {
                    onStatus("Live voice disconnected")
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (!closed && !ready) {
                    onFallbackRequired("Live API closed before setup ($code).")
                }
            }
        })
    }

    private fun handleServerMessage(raw: String) {
        val msg = runCatching { JSONObject(raw) }.getOrNull() ?: return
        if (msg.has("setupComplete")) {
            ready = true
            initAudio()
            onStatus(if (muted) "Microphone muted" else "Listening")
            return
        }
        msg.optJSONObject("serverContent")?.let { sc ->
            if (sc.optBoolean("interrupted", false)) {
                // Barge-in: flush queued playback audio immediately.
                player?.pause()
                player?.flush()
                player?.play()
            }
            sc.optJSONObject("modelTurn")?.optJSONArray("parts")?.let { parts ->
                for (i in 0 until parts.length()) {
                    val p = parts.optJSONObject(i) ?: continue
                    p.optString("text").takeIf { it.isNotBlank() }?.let(onTranscript)
                    p.optJSONObject("inlineData")?.let { inline ->
                        if (inline.optString("mimeType").startsWith("audio/pcm")) {
                            val pcm = runCatching { Base64.decode(inline.optString("data"), Base64.DEFAULT) }.getOrNull()
                            if (pcm != null && pcm.isNotEmpty()) {
                                player?.write(pcm, 0, pcm.size)
                            }
                        }
                    }
                }
            }
        }
        msg.optJSONObject("toolCall")?.optJSONArray("functionCalls")?.let { calls ->
            scope.launch {
                val ctx = toolContextProvider() ?: return@launch
                val responses = JSONArray()
                for (i in 0 until calls.length()) {
                    val fc = calls.optJSONObject(i) ?: continue
                    val id = fc.optString("id")
                    val name = fc.optString("name")
                    val args = fc.optJSONObject("args") ?: JSONObject()
                    val res = tools.execute(name, args, ctx)
                    responses.put(
                        JSONObject()
                            .put("id", id)
                            .put("name", name)
                            .put("response", res.toJson())
                    )
                }
                ws?.send(JSONObject().put("toolResponse", JSONObject().put("functionResponses", responses)).toString())
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun initAudio() {
        val sampleOut = 24000
        val minOut = AudioTrack.getMinBufferSize(
            sampleOut, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4096)
        player = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleOut)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(minOut)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build().apply { play() }

        val sampleIn = 16000
        val minIn = AudioRecord.getMinBufferSize(
            sampleIn, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(3200)
        val rec = runCatching {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                sampleIn,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minIn
            )
        }.getOrNull() ?: return
        recorder = rec
        rec.startRecording()

        recordJob = scope.launch {
            val buf = ByteArray(3200) // ~100ms at 16kHz 16-bit mono
            while (isActive && !closed) {
                val n = rec.read(buf, 0, buf.size)
                if (n > 0 && !muted && ready) {
                    val rms = computeRms(buf, n)
                    // Send audio when speech energy passes light VAD threshold (or keep stream warm)
                    if (rms > 180.0) {
                        val b64 = Base64.encodeToString(buf.copyOf(n), Base64.NO_WRAP)
                        val chunk = JSONObject().put(
                            "realtimeInput",
                            JSONObject().put(
                                "mediaChunks",
                                JSONArray().put(
                                    JSONObject()
                                        .put("mimeType", "audio/pcm;rate=16000")
                                        .put("data", b64)
                                )
                            )
                        )
                        ws?.send(chunk.toString())
                    }
                }
            }
        }
    }

    private fun computeRms(bytes: ByteArray, length: Int): Double {
        var sum = 0.0
        val samples = length / 2
        if (samples <= 0) return 0.0
        var i = 0
        while (i + 1 < length) {
            val s = ((bytes[i + 1].toInt() shl 8) or (bytes[i].toInt() and 0xFF)).toShort().toDouble()
            sum += s * s
            i += 2
        }
        return sqrt(sum / samples)
    }

    override fun setMuted(muted: Boolean) {
        this.muted = muted
        if (ready) onStatus(if (muted) "Microphone muted" else "Listening")
    }

    override fun speak(text: String) {
        sendTextInstruction("Speak this concisely to the user: $text")
    }

    override fun sendTextInstruction(text: String) {
        if (!ready || closed) return
        val msg = JSONObject().put(
            "clientContent",
            JSONObject()
                .put(
                    "turns",
                    JSONArray().put(
                        JSONObject()
                            .put("role", "user")
                            .put("parts", JSONArray().put(JSONObject().put("text", text)))
                    )
                )
                .put("turnComplete", true)
        )
        ws?.send(msg.toString())
    }

    override fun close() {
        closed = true
        ready = false
        recordJob?.cancel()
        runCatching { recorder?.stop() }
        runCatching { recorder?.release() }
        recorder = null
        runCatching { player?.stop() }
        runCatching { player?.release() }
        player = null
        runCatching { ws?.close(1000, "Session ended") }
        ws = null
        scope.cancel()
    }
}

/**
 * Modular voice pipeline fallback using Android SpeechRecognizer (STT)
 * + GeminiAgentCoordinator (reasoning, vision, tools) + Android TextToSpeech (TTS).
 * Works with ANY Gemini API key and ANY model even when Live API is unavailable.
 */
class ModularVoicePipeline(
    private val context: Context,
    private val onUtterance: (String) -> Unit,
    private val onStatus: (String) -> Unit
) : VoiceSessionController {

    private val main = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    @Volatile private var muted = true
    @Volatile private var closed = false
    @Volatile private var listening = false

    override fun start() {
        main.post {
            if (closed) return@post
            tts = TextToSpeech(context) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    tts?.language = Locale.getDefault()
                }
            }
            if (SpeechRecognizer.isRecognitionAvailable(context)) {
                recognizer = SpeechRecognizer.createSpeechRecognizer(context).apply {
                    setRecognitionListener(object : RecognitionListener {
                        override fun onReadyForSpeech(params: Bundle?) {
                            if (!muted && !closed) onStatus("Listening")
                        }
                        override fun onBeginningOfSpeech() {
                            // Barge-in: stop TTS when user starts talking.
                            tts?.stop()
                        }
                        override fun onRmsChanged(rmsdB: Float) {}
                        override fun onBufferReceived(buffer: ByteArray?) {}
                        override fun onEndOfSpeech() { listening = false }
                        override fun onError(error: Int) {
                            listening = false
                            if (!closed && !muted) scheduleRestart()
                        }
                        override fun onResults(results: Bundle?) {
                            listening = false
                            val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                                ?.firstOrNull()?.trim().orEmpty()
                            if (text.isNotEmpty() && !closed) onUtterance(text)
                            if (!closed && !muted) scheduleRestart()
                        }
                        override fun onPartialResults(partialResults: Bundle?) {}
                        override fun onEvent(eventType: Int, params: Bundle?) {}
                    })
                }
                if (!muted) startListeningInternal()
            } else {
                onStatus("Voice input unavailable on this device. Use typed task.")
            }
        }
    }

    private fun startListeningInternal() {
        if (closed || muted || listening) return
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
        }
        runCatching {
            listening = true
            recognizer?.startListening(intent)
        }.onFailure { listening = false }
    }

    private fun scheduleRestart() {
        main.postDelayed({ startListeningInternal() }, 450L)
    }

    override fun setMuted(muted: Boolean) {
        this.muted = muted
        main.post {
            if (muted) {
                listening = false
                runCatching { recognizer?.stopListening() }
                onStatus("Microphone muted")
            } else {
                startListeningInternal()
            }
        }
    }

    override fun speak(text: String) {
        if (closed || text.isBlank()) return
        main.post {
            tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "joy-${System.currentTimeMillis()}")
        }
    }

    override fun sendTextInstruction(text: String) {
        onUtterance(text)
    }

    override fun close() {
        closed = true
        main.post {
            runCatching { recognizer?.destroy() }
            recognizer = null
            runCatching { tts?.stop(); tts?.shutdown() }
            tts = null
        }
    }
}
