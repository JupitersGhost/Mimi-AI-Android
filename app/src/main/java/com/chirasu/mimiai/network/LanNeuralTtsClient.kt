package com.chirasu.mimiai.network

import android.content.Context
import android.media.MediaPlayer
import com.chirasu.mimiai.AppGraph
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resume

/**
 * Self-hosted Tailnet / LAN Neural TTS synthesizer (OpenAI `/v1/audio/speech` compatible).
 *
 * Works out-of-the-box with Kokoro-FastAPI (`kokoro`), Speaches, OpenedAI-Speech, Piper-HTTP,
 * or Qwen-TTS hosted on `tessa@demo-axios`, `kuroha@demo-mobile-02`, or `aoi@demo-pi5`.
 * Routes through [AppGraph.http] so Tailnet requests automatically benefit from Hybrid PQC SSH wrapping,
 * and falls back cleanly to on-device Android neural TTS whenever offline or unconfigured.
 */
object LanNeuralTtsClient {

    private val jsonType = "application/json; charset=utf-8".toMediaType()

    @Volatile
    private var activeCall: Call? = null

    @Volatile
    private var activePlayer: MediaPlayer? = null

    data class AudioBlob(
        val bytes: ByteArray,
        val extension: String,
    )

    /** Normalizes base URL (`http://100.64.99.26:8880` or full `/v1/audio/speech`) to the speech endpoint. */
    fun resolveEndpoint(rawBaseUrl: String): String? {
        val trimmed = rawBaseUrl.trim().trimEnd('/')
        if (trimmed.isBlank()) return null
        if (!trimmed.startsWith("http://", ignoreCase = true) && !trimmed.startsWith("https://", ignoreCase = true)) {
            return null
        }
        return when {
            trimmed.endsWith("/audio/speech", ignoreCase = true) -> trimmed
            trimmed.endsWith("/v1", ignoreCase = true) -> "$trimmed/audio/speech"
            else -> "$trimmed/v1/audio/speech"
        }
    }

    /** Detects WAV vs MP3/OGG container magic bytes so Android MediaPlayer opens the temp file reliably. */
    fun detectAudioExtension(bytes: ByteArray, contentType: String? = null): String {
        if (bytes.size >= 4) {
            val h0 = bytes[0].toInt() and 0xFF
            val h1 = bytes[1].toInt() and 0xFF
            val h2 = bytes[2].toInt() and 0xFF
            val h3 = bytes[3].toInt() and 0xFF
            if (h0 == 'R'.code && h1 == 'I'.code && h2 == 'F'.code && h3 == 'F'.code) return ".wav"
            if (h0 == 'O'.code && h1 == 'g'.code && h2 == 'g'.code && h3 == 'S'.code) return ".ogg"
            if ((h0 == 'I'.code && h1 == 'D'.code && h2 == '3'.code) || (h0 == 0xFF && (h1 and 0xE0) == 0xE0)) return ".mp3"
        }
        val ct = contentType?.lowercase().orEmpty()
        return when {
            "mpeg" in ct || "mp3" in ct -> ".mp3"
            "ogg" in ct || "opus" in ct -> ".ogg"
            else -> ".wav"
        }
    }

    suspend fun synthesize(
        baseUrl: String,
        text: String,
        voice: String,
        model: String = "kokoro",
        speed: Float = 1.0f,
    ): AudioBlob? = withContext(Dispatchers.IO) {
        val endpoint = resolveEndpoint(baseUrl) ?: return@withContext null
        if (text.isBlank()) return@withContext null

        val payload = JSONObject().apply {
            put("model", model.trim().ifBlank { "kokoro" })
            put("input", text)
            put("voice", voice.trim().ifBlank { "af_heart" })
            put("speed", speed.coerceIn(0.65f, 1.45f).toDouble())
            put("response_format", "wav")
        }

        val httpClient = runCatching {
            AppGraph.http.newBuilder()
                .connectTimeout(3, TimeUnit.SECONDS)
                .readTimeout(14, TimeUnit.SECONDS)
                .build()
        }.getOrNull() ?: return@withContext null

        val req = Request.Builder()
            .url(endpoint)
            .post(payload.toString().toRequestBody(jsonType))
            .build()

        val call = httpClient.newCall(req)
        synchronized(this@LanNeuralTtsClient) { activeCall = call }
        try {
            if (!coroutineContext.isActive) return@withContext null
            call.execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val bytes = resp.body?.bytes() ?: return@use null
                if (bytes.size < 64) return@use null
                val ext = detectAudioExtension(bytes, resp.header("Content-Type"))
                AudioBlob(bytes, ext)
            }
        } catch (_: Exception) {
            null
        } finally {
            synchronized(this@LanNeuralTtsClient) {
                if (activeCall === call) activeCall = null
            }
        }
    }

    suspend fun playAudio(context: Context, blob: AudioBlob): Boolean = withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { cont ->
            stopPlayer()
            val tempFile = try {
                File.createTempFile("lan_tts_", blob.extension, context.cacheDir).apply { deleteOnExit() }
            } catch (_: Exception) {
                if (cont.isActive) cont.resume(false)
                return@suspendCancellableCoroutine
            }

            try {
                FileOutputStream(tempFile).use { it.write(blob.bytes) }
            } catch (_: Exception) {
                runCatching { tempFile.delete() }
                if (cont.isActive) cont.resume(false)
                return@suspendCancellableCoroutine
            }

            val player = MediaPlayer()
            synchronized(this@LanNeuralTtsClient) { activePlayer = player }

            cont.invokeOnCancellation {
                synchronized(this@LanNeuralTtsClient) {
                    if (activePlayer === player) activePlayer = null
                }
                runCatching { player.stop() }
                runCatching { player.release() }
                runCatching { tempFile.delete() }
            }

            try {
                player.setDataSource(tempFile.absolutePath)
                player.setOnCompletionListener { mp ->
                    synchronized(this@LanNeuralTtsClient) {
                        if (activePlayer === mp) activePlayer = null
                    }
                    runCatching { mp.release() }
                    runCatching { tempFile.delete() }
                    if (cont.isActive) cont.resume(true)
                }
                player.setOnErrorListener { mp, _, _ ->
                    synchronized(this@LanNeuralTtsClient) {
                        if (activePlayer === mp) activePlayer = null
                    }
                    runCatching { mp.release() }
                    runCatching { tempFile.delete() }
                    if (cont.isActive) cont.resume(false)
                    true
                }
                player.prepare()
                player.start()
            } catch (_: Exception) {
                synchronized(this@LanNeuralTtsClient) {
                    if (activePlayer === player) activePlayer = null
                }
                runCatching { player.release() }
                runCatching { tempFile.delete() }
                if (cont.isActive) cont.resume(false)
            }
        }
    }

    fun isPlaying(): Boolean = synchronized(this) {
        runCatching { activePlayer?.isPlaying == true }.getOrDefault(false)
    }

    private fun stopPlayer() {
        val mp = synchronized(this) {
            val p = activePlayer
            activePlayer = null
            p
        }
        if (mp != null) {
            runCatching { if (mp.isPlaying) mp.stop() }
            runCatching { mp.release() }
        }
    }

    fun stop() {
        val c = synchronized(this) {
            val cur = activeCall
            activeCall = null
            cur
        }
        runCatching { c?.cancel() }
        stopPlayer()
    }
}
