package com.chirasu.mimiai.network

import android.content.Context
import android.media.MediaPlayer
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resume

/**
 * Hybrid Gemini Cloud Voice Synthesizer
 * Uses Google Gemini TTS (gemini-3.8-flash-lite-tts / gemini-3.8-flash-tts) to synthesize
 * ultra-natural conversational voices (Aoede, Kore, Puck, Fenrir, Charon, Zephyr, Leda).
 * Supports full cancellation, non-blocking asynchronous playback, and clean on-device fallback.
 */
object GeminiVoiceClient {

    private val jsonType = "application/json; charset=utf-8".toMediaType()
    private val client = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    @Volatile
    private var activeCall: Call? = null

    @Volatile
    private var activePlayer: MediaPlayer? = null

    /**
     * Synthesizes text into standard 44-byte RIFF/WAV audio bytes.
     * Returns null if synthesis fails or is cancelled.
     */
    suspend fun synthesize(
        text: String,
        apiKey: String,
        voiceName: String = "Aoede",
    ): ByteArray? = withContext(Dispatchers.IO) {
        if (apiKey.isBlank() || text.isBlank()) return@withContext null

        val cleanKey = apiKey.trim()
        val payload = JSONObject().apply {
            put("contents", JSONArray().apply {
                put(JSONObject().apply {
                    put("parts", JSONArray().apply {
                        put(JSONObject().put("text", text))
                    })
                })
            })
            put("generationConfig", JSONObject().apply {
                put("responseModalities", JSONArray().apply { put("AUDIO") })
                put("speechConfig", JSONObject().apply {
                    put("voiceConfig", JSONObject().apply {
                        put("prebuiltVoiceConfig", JSONObject().apply {
                            put("voiceName", voiceName.ifBlank { "Aoede" })
                        })
                    })
                })
            })
        }

        // Prioritize ultra-low-latency real-time voice (gemini-3.8-flash-lite-tts), followed by studio quality
        val models = listOf(
            "gemini-3.8-flash-lite-tts",
            "gemini-3.8-flash-tts",
            "gemini-2.5-flash",
        )

        var audioBase64: String? = null

        for (modelName in models) {
            if (!coroutineContext.isActive) return@withContext null
            val url = "https://generativelanguage.googleapis.com/v1beta/models/$modelName:generateContent?key=$cleanKey"
            val httpReq = Request.Builder()
                .url(url)
                .addHeader("x-goog-api-key", cleanKey)
                .post(payload.toString().toRequestBody(jsonType))
                .build()

            val call = client.newCall(httpReq)
            synchronized(this@GeminiVoiceClient) {
                activeCall = call
            }

            try {
                val extracted = call.execute().use { resp ->
                    val bodyStr = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        return@use null
                    }
                    val root = JSONObject(bodyStr)
                    val candidates = root.optJSONArray("candidates") ?: return@use null
                    val content = candidates.optJSONObject(0)?.optJSONObject("content") ?: return@use null
                    val parts = content.optJSONArray("parts") ?: return@use null
                    val inlineData = parts.optJSONObject(0)?.optJSONObject("inlineData")
                        ?: parts.optJSONObject(0)?.optJSONObject("inline_data")
                    inlineData?.optString("data")
                }
                if (!extracted.isNullOrBlank()) {
                    audioBase64 = extracted
                    break
                }
            } catch (e: Exception) {
                if (!coroutineContext.isActive) return@withContext null
            } finally {
                synchronized(this@GeminiVoiceClient) {
                    if (activeCall == call) activeCall = null
                }
            }
        }

        if (audioBase64.isNullOrBlank()) return@withContext null

        val audioBytes = runCatching { Base64.decode(audioBase64, Base64.DEFAULT) }.getOrNull()
            ?: return@withContext null

        addWavHeader(audioBytes, sampleRate = 24000, channels = 1, bitDepth = 16)
    }

    /**
     * Plays the given WAV audio bytes asynchronously and suspends until playback finishes or is cancelled.
     */
    suspend fun playAudio(context: Context, wavBytes: ByteArray): Boolean = withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { cont ->
            stopPlayer()
            val tempFile = try {
                File.createTempFile("gemini_tts_", ".wav", context.cacheDir).apply { deleteOnExit() }
            } catch (e: Exception) {
                if (cont.isActive) cont.resume(false) {}
                return@suspendCancellableCoroutine
            }

            try {
                FileOutputStream(tempFile).use { it.write(wavBytes) }
            } catch (e: Exception) {
                runCatching { tempFile.delete() }
                if (cont.isActive) cont.resume(false) {}
                return@suspendCancellableCoroutine
            }

            val player = MediaPlayer()
            synchronized(this@GeminiVoiceClient) {
                activePlayer = player
            }

            cont.invokeOnCancellation {
                runCatching {
                    player.stop()
                    player.release()
                    tempFile.delete()
                }
                synchronized(this@GeminiVoiceClient) {
                    if (activePlayer == player) activePlayer = null
                }
            }

            player.setOnPreparedListener {
                if (cont.isActive) {
                    try {
                        player.start()
                    } catch (e: Exception) {
                        runCatching { player.release(); tempFile.delete() }
                        synchronized(this@GeminiVoiceClient) {
                            if (activePlayer == player) activePlayer = null
                        }
                        if (cont.isActive) cont.resume(false) {}
                    }
                } else {
                    runCatching { player.release(); tempFile.delete() }
                    synchronized(this@GeminiVoiceClient) {
                        if (activePlayer == player) activePlayer = null
                    }
                }
            }

            player.setOnCompletionListener {
                runCatching { it.release(); tempFile.delete() }
                synchronized(this@GeminiVoiceClient) {
                    if (activePlayer == it) activePlayer = null
                }
                if (cont.isActive) cont.resume(true) {}
            }

            player.setOnErrorListener { _, _, _ ->
                runCatching { player.release(); tempFile.delete() }
                synchronized(this@GeminiVoiceClient) {
                    if (activePlayer == player) activePlayer = null
                }
                if (cont.isActive) cont.resume(false) {}
                true
            }

            try {
                player.setDataSource(tempFile.absolutePath)
                player.prepareAsync()
            } catch (e: Exception) {
                runCatching { player.release(); tempFile.delete() }
                synchronized(this@GeminiVoiceClient) {
                    if (activePlayer == player) activePlayer = null
                }
                if (cont.isActive) cont.resume(false) {}
            }
        }
    }

    suspend fun testVoice(
        context: Context,
        apiKey: String,
        voiceName: String = "Aoede",
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        if (apiKey.isBlank()) return@withContext false to "API key is required."
        val testText = "Hello Senpai! This is the $voiceName neural voice on Gemini."
        val wavBytes = synthesize(testText, apiKey, voiceName)
            ?: return@withContext false to "Failed to generate audio from Gemini TTS."

        val played = playAudio(context, wavBytes)
        if (played) true to "✓ Voice preview played successfully!"
        else false to "Playback finished or cancelled."
    }

    fun stop() {
        synchronized(this) {
            runCatching { activeCall?.cancel() }
            activeCall = null
        }
        stopPlayer()
    }

    private fun stopPlayer() {
        synchronized(this) {
            runCatching {
                activePlayer?.stop()
                activePlayer?.release()
            }
            activePlayer = null
        }
    }

    fun isPlaying(): Boolean = synchronized(this) {
        runCatching { activePlayer?.isPlaying == true }.getOrDefault(false)
    }

    /**
     * Prepends a standard 44-byte RIFF/WAV header to raw linear PCM audio bytes (24kHz, 16-bit mono)
     * so that Android MediaPlayer can parse and play it seamlessly without codec errors.
     */
    private fun addWavHeader(
        pcmBytes: ByteArray,
        sampleRate: Int = 24000,
        channels: Int = 1,
        bitDepth: Int = 16,
    ): ByteArray {
        if (pcmBytes.size >= 12 &&
            pcmBytes[0] == 'R'.code.toByte() &&
            pcmBytes[1] == 'I'.code.toByte() &&
            pcmBytes[2] == 'F'.code.toByte() &&
            pcmBytes[3] == 'F'.code.toByte() &&
            pcmBytes[8] == 'W'.code.toByte() &&
            pcmBytes[9] == 'A'.code.toByte() &&
            pcmBytes[10] == 'V'.code.toByte() &&
            pcmBytes[11] == 'E'.code.toByte()
        ) {
            return pcmBytes
        }

        val totalAudioLen = pcmBytes.size
        val totalDataLen = totalAudioLen + 36
        val byteRate = sampleRate * channels * (bitDepth / 8)
        val blockAlign = channels * (bitDepth / 8)

        val header = ByteArray(44)
        // "RIFF"
        header[0] = 'R'.code.toByte()
        header[1] = 'I'.code.toByte()
        header[2] = 'F'.code.toByte()
        header[3] = 'F'.code.toByte()
        header[4] = (totalDataLen and 0xff).toByte()
        header[5] = ((totalDataLen shr 8) and 0xff).toByte()
        header[6] = ((totalDataLen shr 16) and 0xff).toByte()
        header[7] = ((totalDataLen shr 24) and 0xff).toByte()
        // "WAVE"
        header[8] = 'W'.code.toByte()
        header[9] = 'A'.code.toByte()
        header[10] = 'V'.code.toByte()
        header[11] = 'E'.code.toByte()
        // "fmt "
        header[12] = 'f'.code.toByte()
        header[13] = 'm'.code.toByte()
        header[14] = 't'.code.toByte()
        header[15] = ' '.code.toByte()
        // Subchunk1Size = 16
        header[16] = 16
        header[17] = 0
        header[18] = 0
        header[19] = 0
        // AudioFormat = 1 (PCM)
        header[20] = 1
        header[21] = 0
        // NumChannels
        header[22] = channels.toByte()
        header[23] = 0
        // SampleRate
        header[24] = (sampleRate and 0xff).toByte()
        header[25] = ((sampleRate shr 8) and 0xff).toByte()
        header[26] = ((sampleRate shr 16) and 0xff).toByte()
        header[27] = ((sampleRate shr 24) and 0xff).toByte()
        // ByteRate
        header[28] = (byteRate and 0xff).toByte()
        header[29] = ((byteRate shr 8) and 0xff).toByte()
        header[30] = ((byteRate shr 16) and 0xff).toByte()
        header[31] = ((byteRate shr 24) and 0xff).toByte()
        // BlockAlign
        header[32] = blockAlign.toByte()
        header[33] = 0
        // BitsPerSample
        header[34] = bitDepth.toByte()
        header[35] = 0
        // "data"
        header[36] = 'd'.code.toByte()
        header[37] = 'a'.code.toByte()
        header[38] = 't'.code.toByte()
        header[39] = 'a'.code.toByte()
        // Subchunk2Size
        header[40] = (totalAudioLen and 0xff).toByte()
        header[41] = ((totalAudioLen shr 8) and 0xff).toByte()
        header[42] = ((totalAudioLen shr 16) and 0xff).toByte()
        header[43] = ((totalAudioLen shr 24) and 0xff).toByte()

        val out = ByteArray(header.size + pcmBytes.size)
        System.arraycopy(header, 0, out, 0, header.size)
        System.arraycopy(pcmBytes, 0, out, header.size, pcmBytes.size)
        return out
    }
}
