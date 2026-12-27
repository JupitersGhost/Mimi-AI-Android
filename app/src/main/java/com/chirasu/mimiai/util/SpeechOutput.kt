package com.chirasu.mimiai.util

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.coroutineContext

/** A selectable voice with a human-readable label; [name] is the opaque engine identifier. */
data class VoiceOption(
    val name: String,
    val label: String,
    val detail: String,
)

/**
 * TextToSpeech engine manager optimized for Pixel Tensor neural voices and low-latency chunked playback.
 *
 * Configures USAGE_ASSISTANT audio attributes to route through on-device voice DSP, activates hardware
 * echo cancellation, parses Google TTS neural/embedded voice options, and normalizes streamed LLM
 * text for spoken clarity.
 */
object SpeechOutput {
    private var tts: TextToSpeech? = null
    private var enginePackage: String? = null
    private val activeUtterances = ConcurrentHashMap.newKeySet<String>()

    private var audioManager: AudioManager? = null
    private var audioFocusRequest: AudioFocusRequest? = null

    private var appContext: Context? = null
    private val speechScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main)
    private var activeSpeechJob: Job? = null
    private var prefsSubscribed = false
    private var isGeminiVoiceEnabled = false
    private var cachedGeminiApiKey = ""
    private var cachedGeminiVoiceName = "Aoede"
    private var cachedOnboardVoiceName: String? = null
    private var isLanTtsEnabled = false
    private var cachedLanTtsUrl = ""
    private var cachedLanTtsModel = "kokoro"
    private var usePerCharacterVoices = true

    private val _ready = MutableStateFlow(false)
    val ready: StateFlow<Boolean> = _ready

    private val _speakingMessageId = MutableStateFlow<Long?>(null)
    val speakingMessageId: StateFlow<Long?> = _speakingMessageId

    /** label to package name */
    private val _engines = MutableStateFlow<List<Pair<String, String>>>(emptyList())
    val engines: StateFlow<List<Pair<String, String>>> = _engines

    private val _voices = MutableStateFlow<List<VoiceOption>>(emptyList())
    val voices: StateFlow<List<VoiceOption>> = _voices

    fun init(context: Context, engine: String?) {
        if (_ready.value && engine == enginePackage) return
        shutdown()
        enginePackage = engine
        val app = context.applicationContext
        appContext = app
        audioManager = app.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

        // Observe hybrid preferences reactively (subscribe once for process lifetime)
        if (!prefsSubscribed) {
            prefsSubscribed = true
            speechScope.launch {
                com.chirasu.mimiai.AppGraph.preferences.geminiVoiceEnabled.collect { isGeminiVoiceEnabled = it }
            }
            speechScope.launch {
                com.chirasu.mimiai.AppGraph.preferences.geminiApiKey.collect { cachedGeminiApiKey = it }
            }
            speechScope.launch {
                com.chirasu.mimiai.AppGraph.preferences.geminiVoiceName.collect { cachedGeminiVoiceName = it }
            }
            speechScope.launch {
                com.chirasu.mimiai.AppGraph.preferences.onboardVoiceName.collect { cachedOnboardVoiceName = it }
            }
            speechScope.launch {
                com.chirasu.mimiai.AppGraph.preferences.lanTtsEnabled.collect { isLanTtsEnabled = it }
            }
            speechScope.launch {
                com.chirasu.mimiai.AppGraph.preferences.lanTtsUrl.collect { cachedLanTtsUrl = it }
            }
            speechScope.launch {
                com.chirasu.mimiai.AppGraph.preferences.lanTtsModel.collect { cachedLanTtsModel = it }
            }
            speechScope.launch {
                com.chirasu.mimiai.AppGraph.preferences.perCharacterVoices.collect { usePerCharacterVoices = it }
            }
        }

        lateinit var instance: TextToSpeech
        instance = TextToSpeech(app, { status ->
            val ok = status == TextToSpeech.SUCCESS
            _ready.value = ok
            if (ok) {
                // Route through assistant voice pipeline on Tensor DSP for hardware AEC and ducking
                val audioAttributes = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
                runCatching { instance.setAudioAttributes(audioAttributes) }
                runCatching { instance.language = Locale.getDefault() }
                refreshCatalog(instance)
            }
        }, engine)

        instance.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                utteranceId?.substringBefore('#')?.toLongOrNull()?.let { _speakingMessageId.value = it }
            }

            override fun onDone(utteranceId: String?) {
                if (utteranceId != null) activeUtterances.remove(utteranceId)
                if (activeUtterances.isEmpty()) {
                    _speakingMessageId.value = null
                    abandonFocus()
                }
            }

            @Deprecated("Required by the abstract class", ReplaceWith(""))
            override fun onError(utteranceId: String?) {
                if (utteranceId != null) activeUtterances.remove(utteranceId)
                if (activeUtterances.isEmpty()) {
                    _speakingMessageId.value = null
                    abandonFocus()
                }
            }
        })
        tts = instance
    }

    private fun requestFocus() {
        val am = audioManager ?: return
        if (Build.VERSION.SDK_INT >= 26) {
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .build()
            audioFocusRequest = req
            runCatching { am.requestAudioFocus(req) }
        } else {
            @Suppress("DEPRECATION")
            runCatching {
                am.requestAudioFocus(null, AudioManager.STREAM_VOICE_CALL, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            }
        }
    }

    private fun abandonFocus() {
        val am = audioManager ?: return
        if (Build.VERSION.SDK_INT >= 26) {
            audioFocusRequest?.let { runCatching { am.abandonAudioFocusRequest(it) } }
            audioFocusRequest = null
        } else {
            @Suppress("DEPRECATION")
            runCatching { am.abandonAudioFocus(null) }
        }
    }

    private fun refreshCatalog(t: TextToSpeech) {
        _engines.value = runCatching {
            t.engines.orEmpty().map { (it.label ?: it.name) to it.name }.sortedBy { it.first }
        }.getOrDefault(emptyList())

        _voices.value = runCatching {
            t.voices.orEmpty()
                .filter { !it.features.orEmpty().contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) }
                .filter { it.locale.language == Locale.getDefault().language }
                .sortedWith(compareBy({ it.locale.toString() }, { -it.quality }, { it.name }))
                .let { list ->
                    val perLocale = mutableMapOf<String, Int>()
                    list.map { v ->
                        val loc = v.locale.toString()
                        val n = (perLocale[loc] ?: 0) + 1
                        perLocale[loc] = n

                        val nameLower = v.name.lowercase()
                        val features = v.features.orEmpty()
                        val gender = when {
                            features.any { it.contains("gender=female", ignoreCase = true) } || nameLower.contains("female") -> "Female"
                            features.any { it.contains("gender=male", ignoreCase = true) } || nameLower.contains("male") -> "Male"
                            else -> null
                        }

                        val isNeural = v.quality >= Voice.QUALITY_HIGH ||
                            nameLower.contains("neural") ||
                            nameLower.contains("journey") ||
                            nameLower.contains("natural")

                        val isLocal = !v.isNetworkConnectionRequired ||
                            features.contains(TextToSpeech.Engine.KEY_FEATURE_EMBEDDED_SYNTHESIS)

                        val label = buildString {
                            append(localeLabel(v.locale))
                            append(" · ")
                            if (gender != null) append("$gender ")
                            append("Voice $n")
                            if (isNeural) append(" (Neural)")
                        }

                        val detail = buildString {
                            append(qualityLabel(v.quality))
                            append(if (isLocal) " · on-device" else " · online")
                        }

                        VoiceOption(
                            name = v.name,
                            label = label,
                            detail = detail,
                        )
                    }
                }
        }.getOrDefault(emptyList())
    }

    private fun localeLabel(locale: Locale): String {
        val country = locale.getDisplayCountry(Locale.getDefault())
        val lang = locale.getDisplayLanguage(Locale.getDefault())
        return if (country.isBlank()) lang else "$lang ($country)"
    }

    private fun qualityLabel(quality: Int): String = when {
        quality >= Voice.QUALITY_VERY_HIGH -> "Very high quality"
        quality >= Voice.QUALITY_HIGH -> "High quality"
        quality >= Voice.QUALITY_NORMAL -> "Normal quality"
        else -> "Standard quality"
    }

    private fun isMaleVoice(v: Voice): Boolean {
        val lower = v.name.lowercase()
        val feats = v.features.orEmpty()
        if (feats.any { it.contains("gender=female", ignoreCase = true) } || lower.contains("female")) return false
        return feats.any { it.contains("gender=male", ignoreCase = true) } ||
            lower.contains("#male") || lower.contains("_male") || lower.contains("-male") ||
            lower.endsWith("m-local") || lower.contains("-iom-") || lower.contains("-iog-") || lower.contains("-tpd-")
    }

    private fun applyVoice(t: TextToSpeech, voiceName: String?, profile: CharacterVoiceProfile? = null) {
        val explicit = voiceName?.takeIf { it.isNotBlank() }
        if (!explicit.isNullOrBlank()) {
            val match = runCatching { t.voices?.firstOrNull { it.name == explicit } }.getOrNull()
            if (match != null) {
                runCatching { t.voice = match }
                return
            }
        }
        if (profile != null && usePerCharacterVoices) {
            val installed = runCatching {
                t.voices.orEmpty()
                    .filter { !it.features.orEmpty().contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) }
                    .filter { it.locale.language == Locale.getDefault().language }
                    .sortedWith(compareBy({ -it.quality }, { it.isNetworkConnectionRequired }, { it.name }))
            }.getOrDefault(emptyList())

            if (installed.isNotEmpty()) {
                val genderMatched = installed.filter { isMaleVoice(it) == profile.preferMale }
                    .ifEmpty { installed }
                val countryMatched = genderMatched.filter {
                    it.locale.country.equals(profile.preferredCountry, ignoreCase = true)
                }.ifEmpty { genderMatched }
                val chosen = countryMatched[profile.voicePoolSlot.mod(countryMatched.size)]
                runCatching { t.voice = chosen }
                return
            }
        }
        val fallbackTarget = cachedOnboardVoiceName
        if (!fallbackTarget.isNullOrBlank()) {
            val match = runCatching { t.voices?.firstOrNull { it.name == fallbackTarget } }.getOrNull()
            if (match != null) {
                runCatching { t.voice = match }
                return
            }
        }
        runCatching { t.defaultVoice?.let { t.voice = it } }
    }

    /**
     * Sanitizes markdown, math, citations, thinking tags, and URLs for clear, natural speech output.
     */
    fun speakable(raw: String): String {
        var s = raw
        // Strip completed or in-progress thinking blocks
        s = Regex("<think>[\\s\\S]*?</think>", RegexOption.IGNORE_CASE).replace(s, "")
        s = Regex("<think>[\\s\\S]*$", RegexOption.IGNORE_CASE).replace(s, "")
        s = s.replace("</think>", "", ignoreCase = true)
        s = s.replace("<think>", "", ignoreCase = true)

        // Code blocks
        s = Regex("```[\\s\\S]*?```").replace(s, " code block ")
        s = Regex("`([^`]*)`").replace(s, "$1")

        // Images and links
        s = Regex("!\\[[^\\]]*\\]\\([^)]+\\)").replace(s, "")
        s = Regex("\\[([^\\]]+)\\]\\([^)]+\\)").replace(s, "$1")

        // Citations like [1], [1, 2]
        s = Regex("\\[\\d+(?:,\\s*\\d+)*\\]").replace(s, "")

        // Markdown text styling
        s = Regex("\\*\\*([^*]*)\\*\\*").replace(s, "$1")
        s = Regex("\\*([^*]*)\\*").replace(s, "$1")
        s = Regex("__([^_]*)__").replace(s, "$1")
        s = Regex("_([^_]*)_").replace(s, "$1")

        // Headers, blockquotes, and lists
        s = Regex("^#+\\s*", RegexOption.MULTILINE).replace(s, "")
        s = Regex("^>\\s*", RegexOption.MULTILINE).replace(s, "")
        s = Regex("^[\\s]*[-*+]\\s+", RegexOption.MULTILINE).replace(s, "")
        s = Regex("^[\\s]*\\d+\\.\\s+", RegexOption.MULTILINE).replace(s, "")

        // Math / LaTeX blocks
        s = Regex("\\$\\$[\\s\\S]*?\\$\\$").replace(s, "")
        s = Regex("\\$([^$]+)\\$").replace(s, "$1")

        // Clean up redundant commas and punctuation spacing
        s = Regex(",(?:\\s*,)+").replace(s, ",")
        s = Regex("\\s+([,.:;?!])").replace(s, "$1")

        // Normalize whitespace
        s = Regex("\\s+").replace(s, " ")
        return s.trim()
    }

    /**
     * Speaks the given text chunk.
     * @param flush If true, flushes previously queued speech.
     * @param pitch Voice pitch (1.0 = normal).
     * @param speechRate Voice speech rate (1.0 = normal).
     * @return false when the engine isn't ready or rejected the request.
     */
    fun speak(
        text: String,
        voiceName: String?,
        messageId: Long,
        flush: Boolean,
        pitch: Float = 1.0f,
        speechRate: Float = 1.0f,
        characterId: String? = null,
    ): Boolean {
        val clean = text.trim()
        if (clean.isBlank()) return false

        val profile = if (usePerCharacterVoices && !characterId.isNullOrBlank()) {
            CharacterVoiceRegistry.profileFor(characterId)
        } else null
        val effPitch = if (pitch == 1.0f && profile != null) profile.pitch else pitch
        val effRate = if (speechRate == 1.0f && profile != null) profile.speechRate else speechRate

        val app = appContext
        val wantLanTts = app != null && isLanTtsEnabled && cachedLanTtsUrl.isNotBlank()
        val wantGeminiTts = app != null && isGeminiVoiceEnabled && cachedGeminiApiKey.isNotBlank()

        if (wantLanTts || wantGeminiTts) {
            if (flush) {
                activeSpeechJob?.cancel()
                activeSpeechJob = null
                com.chirasu.mimiai.network.LanNeuralTtsClient.stop()
                com.chirasu.mimiai.network.GeminiVoiceClient.stop()
                runCatching { tts?.stop() }
                activeUtterances.clear()
            }

            val prevJob = if (!flush) activeSpeechJob else null
            activeSpeechJob = speechScope.launch {
                try {
                    prevJob?.join()
                    if (!isActive) return@launch

                    requestFocus()
                    _speakingMessageId.value = messageId

                    var playedRemote = false

                    // Tier 1: Self-hosted Tailnet / LAN Neural TTS (Kokoro-82M / Piper / Speaches)
                    if (wantLanTts) {
                        val lanVoice = voiceName?.takeIf { it.isNotBlank() && !it.contains("-language") && !it.contains("-x-") }
                            ?: profile?.lanVoice
                            ?: "af_heart"
                        val blob = com.chirasu.mimiai.network.LanNeuralTtsClient.synthesize(
                            baseUrl = cachedLanTtsUrl,
                            text = clean,
                            voice = lanVoice,
                            model = cachedLanTtsModel,
                            speed = effRate,
                        )
                        if (isActive && blob != null) {
                            playedRemote = com.chirasu.mimiai.network.LanNeuralTtsClient.playAudio(app!!, blob)
                        }
                    }

                    // Tier 2: Optional Gemini Cloud Neural TTS (with per-character voice selection)
                    if (!playedRemote && wantGeminiTts && isActive) {
                        val gemVoice = profile?.geminiVoice ?: cachedGeminiVoiceName
                        val wavBytes = com.chirasu.mimiai.network.GeminiVoiceClient.synthesize(
                            text = clean,
                            apiKey = cachedGeminiApiKey,
                            voiceName = gemVoice,
                        )
                        if (isActive && wavBytes != null) {
                            playedRemote = com.chirasu.mimiai.network.GeminiVoiceClient.playAudio(app!!, wavBytes)
                        }
                    }

                    // Tier 3: Seamless offline fallback to On-Device Android Neural TTS
                    if (!playedRemote && isActive) {
                        speakOnDevice(clean, voiceName, messageId, flush = false, effPitch, effRate, profile)
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {
                    if (isActive) {
                        speakOnDevice(clean, voiceName, messageId, flush = false, effPitch, effRate, profile)
                    }
                } finally {
                    if (activeSpeechJob === coroutineContext[Job]) {
                        activeSpeechJob = null
                        if (!isPlaying()) {
                            _speakingMessageId.value = null
                            abandonFocus()
                        }
                    }
                }
            }
            return true
        }

        // On-device default TTS path
        activeSpeechJob?.cancel()
        activeSpeechJob = null
        return speakOnDevice(clean, voiceName, messageId, flush, effPitch, effRate, profile)
    }

    fun speakOnDevice(
        clean: String,
        voiceName: String?,
        messageId: Long,
        flush: Boolean,
        pitch: Float = 1.0f,
        speechRate: Float = 1.0f,
        profile: CharacterVoiceProfile? = null,
    ): Boolean {
        val t = tts ?: return false
        if (!_ready.value) return false

        applyVoice(t, voiceName, profile)
        runCatching { t.setPitch(pitch) }
        runCatching { t.setSpeechRate(speechRate) }

        if (flush) {
            activeUtterances.clear()
        }
        requestFocus()

        val utteranceId = "$messageId#${System.nanoTime()}"
        activeUtterances.add(utteranceId)

        val result = t.speak(
            clean,
            if (flush) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD,
            null,
            utteranceId,
        )
        if (result != TextToSpeech.SUCCESS) {
            activeUtterances.remove(utteranceId)
            if (activeUtterances.isEmpty()) {
                _speakingMessageId.value = null
                abandonFocus()
            }
            return false
        }
        return true
    }

    fun isPlaying(): Boolean =
        com.chirasu.mimiai.network.LanNeuralTtsClient.isPlaying() ||
        com.chirasu.mimiai.network.GeminiVoiceClient.isPlaying() ||
        runCatching { tts?.isSpeaking == true }.getOrDefault(false)

    fun stop() {
        activeSpeechJob?.cancel()
        activeSpeechJob = null
        com.chirasu.mimiai.network.LanNeuralTtsClient.stop()
        com.chirasu.mimiai.network.GeminiVoiceClient.stop()
        runCatching { tts?.stop() }
        activeUtterances.clear()
        _speakingMessageId.value = null
        abandonFocus()
    }

    fun shutdown() {
        stop()
        runCatching { tts?.shutdown() }
        tts = null
        _ready.value = false
    }
}
