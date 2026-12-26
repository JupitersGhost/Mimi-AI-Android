package com.chirasu.mimiai.util

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.ModelDownloadListener
import android.speech.RecognitionListener
import android.speech.RecognitionSupport
import android.speech.RecognitionSupportCallback
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.content.ContextCompat
import java.util.Locale

/**
 * High-performance wrapper over Android SpeechRecognizer, optimized for on-device Tensor processing.
 *
 * Keeps a persistent recognizer instance across conversation turns to eliminate IPC service setup/teardown
 * overhead, avoid ERROR_SERVER_DISCONNECTED, and ensure near-instant microphone start.
 * Leverages on-device hardware formatting (automatic punctuation and capitalization) and API 33+
 * recognition support/model download triggers.
 *
 * Must be driven from the main thread — SpeechRecognizer requires it.
 */
class SpeechInput(private val context: Context) {

    private var recognizer: SpeechRecognizer? = null
    private var currentOnDevice: Boolean? = null
    private val handler = Handler(Looper.getMainLooper())

    var isListening: Boolean = false
        private set

    companion object {
        const val ERROR_SERVER_DISCONNECTED = 11
        const val ERROR_LANGUAGE_NOT_SUPPORTED = 12
        const val ERROR_LANGUAGE_UNAVAILABLE = 13

        // Extra for on-device punctuation & capitalization on Pixel Tensor NPU
        const val EXTRA_ENABLE_FORMATTING = "android.speech.extra.ENABLE_FORMATTING"
        const val FORMATTING_OPTIMIZE_QUALITY = "android.speech.formatting.optimize_quality"

        // Check if on-device model is installed or supported for the default locale
        fun checkOnDeviceModelSupport(
            context: Context,
            onResult: (installed: Boolean, supported: Boolean) -> Unit
        ) {
            if (Build.VERSION.SDK_INT < 33 || !SpeechRecognizer.isOnDeviceRecognitionAvailable(context)) {
                onResult(false, false)
                return
            }
            runCatching {
                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
                }
                val rec = SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
                val executor = ContextCompat.getMainExecutor(context)
                rec.checkRecognitionSupport(intent, executor, object : RecognitionSupportCallback {
                    override fun onSupportResult(recognitionSupport: RecognitionSupport) {
                        val currentTag = Locale.getDefault().toLanguageTag()
                        val currentLang = Locale.getDefault().language
                        val installed = recognitionSupport.installedOnDeviceLanguages.any {
                            it.equals(currentTag, ignoreCase = true) || it.startsWith(currentLang, ignoreCase = true)
                        }
                        val supported = recognitionSupport.supportedOnDeviceLanguages.any {
                            it.equals(currentTag, ignoreCase = true) || it.startsWith(currentLang, ignoreCase = true)
                        }
                        onResult(installed, supported)
                        rec.destroy()
                    }

                    override fun onError(errorCode: Int) {
                        onResult(false, false)
                        rec.destroy()
                    }
                })
            }.onFailure {
                onResult(false, false)
            }
        }

        // Trigger on-device speech model download if missing
        fun triggerModelDownload(
            context: Context,
            onStatus: (String) -> Unit
        ) {
            if (Build.VERSION.SDK_INT < 33 || !SpeechRecognizer.isOnDeviceRecognitionAvailable(context)) {
                onStatus("On-device speech is not available on this device")
                return
            }
            runCatching {
                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
                }
                val rec = SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
                val executor = ContextCompat.getMainExecutor(context)
                rec.triggerModelDownload(intent, executor, object : ModelDownloadListener {
                    override fun onProgress(completedPercent: Int) {
                        onStatus("Downloading language model: $completedPercent%")
                    }

                    override fun onSuccess() {
                        onStatus("Model downloaded and ready")
                        rec.destroy()
                    }

                    override fun onScheduled() {
                        onStatus("Download scheduled by system")
                        rec.destroy()
                    }

                    override fun onError(error: Int) {
                        onStatus("Model download failed ($error)")
                        rec.destroy()
                    }
                })
            }.onFailure {
                onStatus("Could not trigger model download: ${it.message}")
            }
        }
    }

    fun available(preferOnDevice: Boolean): Boolean =
        if (preferOnDevice && Build.VERSION.SDK_INT >= 33) {
            SpeechRecognizer.isOnDeviceRecognitionAvailable(context) ||
                SpeechRecognizer.isRecognitionAvailable(context)
        } else {
            SpeechRecognizer.isRecognitionAvailable(context)
        }

    fun start(
        preferOnDevice: Boolean,
        silenceMillis: Long = 2_000L,
        onPartial: (String) -> Unit,
        onFinal: (String) -> Unit,
        onError: (String) -> Unit,
    ) {
        ensureRecognizer(preferOnDevice, onError)
        val rec = recognizer ?: return

        rec.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onEvent(eventType: Int, params: Bundle?) {}

            override fun onPartialResults(partialResults: Bundle?) {
                partialResults
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.takeIf { it.isNotBlank() }
                    ?.let(onPartial)
            }

            override fun onResults(results: Bundle?) {
                isListening = false
                val text = results
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    .orEmpty()
                onFinal(text)
            }

            override fun onError(error: Int) {
                isListening = false
                // Normal timeouts or pauses with nothing said finish cleanly
                if (error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT || error == SpeechRecognizer.ERROR_NO_MATCH) {
                    onFinal("")
                    return
                }

                // If the underlying IPC disconnected or broke, null it out so next turn gets a clean instance
                if (error == ERROR_SERVER_DISCONNECTED || error == SpeechRecognizer.ERROR_CLIENT) {
                    runCatching { recognizer?.destroy() }
                    recognizer = null
                    currentOnDevice = null
                }

                onError(
                    when (error) {
                        SpeechRecognizer.ERROR_AUDIO -> "Microphone error"
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission denied"
                        SpeechRecognizer.ERROR_NETWORK,
                        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Recognizer needs a network (try on-device)"
                        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Recognizer busy — try again"
                        ERROR_SERVER_DISCONNECTED -> "Speech service disconnected — try again"
                        ERROR_LANGUAGE_NOT_SUPPORTED,
                        ERROR_LANGUAGE_UNAVAILABLE -> "On-device language model unavailable (check Voice settings)"
                        else -> "Speech recognition failed ($error)"
                    }
                )
            }
        })

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, silenceMillis)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, silenceMillis)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 500L)
            // Pixel Tensor on-device formatting (punctuation, capitalization)
            putExtra(EXTRA_ENABLE_FORMATTING, FORMATTING_OPTIMIZE_QUALITY)
            // Keep full speech intent without profanity masking
            putExtra(RecognizerIntent.EXTRA_MASK_OFFENSIVE_WORDS, false)
        }

        isListening = true
        runCatching {
            rec.startListening(intent)
        }.onFailure {
            isListening = false
            // If failed to start, tear down and notify
            runCatching { recognizer?.destroy() }
            recognizer = null
            currentOnDevice = null
            onError(it.message ?: "Could not start listening")
        }
    }

    private fun ensureRecognizer(preferOnDevice: Boolean, onError: (String) -> Unit) {
        if (recognizer != null && currentOnDevice == preferOnDevice) {
            // Cancel any in-flight session before reusing
            runCatching { recognizer?.cancel() }
            return
        }

        // Clean up previous instance if mode changed
        runCatching { recognizer?.cancel() }
        runCatching { recognizer?.destroy() }
        recognizer = null
        isListening = false

        val rec = runCatching {
            if (preferOnDevice && Build.VERSION.SDK_INT >= 33 &&
                SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
            ) {
                SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
            } else {
                SpeechRecognizer.createSpeechRecognizer(context)
            }
        }.getOrNull()

        if (rec == null) {
            onError("Speech recognition is unavailable on this device")
            return
        }

        recognizer = rec
        currentOnDevice = preferOnDevice
    }

    /** Stop listening and finalize results from speech captured so far. */
    fun stop() {
        if (isListening) {
            isListening = false
            runCatching { recognizer?.stopListening() }
        }
    }

    /** Cancel listening immediately without returning partial speech. */
    fun cancel() {
        isListening = false
        runCatching { recognizer?.cancel() }
    }

    /** Full teardown — used when leaving the screen or activity. */
    fun release() {
        handler.removeCallbacksAndMessages(null)
        isListening = false
        runCatching { recognizer?.cancel() }
        runCatching { recognizer?.destroy() }
        recognizer = null
        currentOnDevice = null
    }
}
