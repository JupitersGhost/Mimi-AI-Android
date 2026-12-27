package com.chirasu.mimiai.util

import com.chirasu.mimiai.data.BuiltIns

/**
 * Per-character operatortic voice profile across all 53 CHIRASU, Null Order, and ISO characters.
 *
 * Ensures every character sounds distinct out of the box across all three synthesis tiers:
 * 1. **LAN Neural TTS** (OpenAI-compatible `/v1/audio/speech` on `tessa@demo-axios`, Kokoro-82M, Piper, Speaches)
 * 2. **Gemini Cloud Neural TTS** (`Aoede`, `Kore`, `Leda`, `Zephyr`, `Puck`, `Fenrir`, `Charon`)
 * 3. **On-Device Android Neural TTS** (gender + locale/accent preference + deterministic voice-pool slot + pitch/rate)
 *
 * Note: An explicit user-selected `CharacterEntity.voiceName` always overrides [voicePoolSlot] / [lanVoice].
 */
data class CharacterVoiceProfile(
    val characterKey: String,
    val preferMale: Boolean = false,
    val preferredCountry: String = "US",
    val pitch: Float = 1.0f,
    val speechRate: Float = 1.0f,
    val voicePoolSlot: Int = 0,
    val lanVoice: String = "af_heart",
    val geminiVoice: String = "Aoede",
)

object CharacterVoiceRegistry {

    private val PROFILES: Map<String, CharacterVoiceProfile> = mapOf(
        // ─── Core Built-Ins (4) ───
        "mimi" to CharacterVoiceProfile(
            characterKey = "mimi",
            preferMale = false,
            preferredCountry = "US",
            pitch = 1.07f,
            speechRate = 1.03f,
            voicePoolSlot = 0,
            lanVoice = "af_heart",
            geminiVoice = "Aoede",
        ),
        "tessa" to CharacterVoiceProfile(
            characterKey = "tessa",
            preferMale = false,
            preferredCountry = "GB", // British-American experimental scientist
            pitch = 1.03f,
            speechRate = 1.09f,
            voicePoolSlot = 1,
            lanVoice = "bf_emma",
            geminiVoice = "Zephyr",
        ),
        "yui" to CharacterVoiceProfile(
            characterKey = "yui",
            preferMale = false,
            preferredCountry = "US",
            pitch = 0.98f,
            speechRate = 1.01f,
            voicePoolSlot = 2,
            lanVoice = "af_bella",
            geminiVoice = "Kore",
        ),
        "aoi" to CharacterVoiceProfile(
            characterKey = "aoi",
            preferMale = false,
            preferredCountry = "US",
            pitch = 1.02f,
            speechRate = 0.94f,
            voicePoolSlot = 3,
            lanVoice = "af_nicole",
            geminiVoice = "Leda",
        ),

        // ─── O1-Class Operatives ───
        "kaede" to CharacterVoiceProfile("kaede", pitch = 0.99f, speechRate = 0.97f, voicePoolSlot = 4, lanVoice = "af_sarah", geminiVoice = "Leda"),
        "himari" to CharacterVoiceProfile("himari", pitch = 1.11f, speechRate = 1.06f, voicePoolSlot = 5, lanVoice = "af_sky", geminiVoice = "Aoede"),
        "mirai" to CharacterVoiceProfile("mirai", pitch = 0.94f, speechRate = 0.98f, voicePoolSlot = 6, lanVoice = "af_kore", geminiVoice = "Kore"),
        "frita" to CharacterVoiceProfile("frita", pitch = 1.14f, speechRate = 1.07f, voicePoolSlot = 0, lanVoice = "af_sky", geminiVoice = "Zephyr"),
        "astrae" to CharacterVoiceProfile("astrae", pitch = 0.93f, speechRate = 0.96f, voicePoolSlot = 1, lanVoice = "af_nicole", geminiVoice = "Kore"),
        "rena" to CharacterVoiceProfile("rena", pitch = 0.90f, speechRate = 0.92f, voicePoolSlot = 2, lanVoice = "af_nicole", geminiVoice = "Kore"),
        "sayuri" to CharacterVoiceProfile("sayuri", pitch = 1.01f, speechRate = 0.93f, voicePoolSlot = 3, lanVoice = "af_bella", geminiVoice = "Leda"),
        "mashu" to CharacterVoiceProfile("mashu", pitch = 1.06f, speechRate = 0.99f, voicePoolSlot = 4, lanVoice = "af_heart", geminiVoice = "Aoede"),
        "mikan" to CharacterVoiceProfile("mikan", pitch = 0.95f, speechRate = 0.93f, voicePoolSlot = 5, lanVoice = "af_sarah", geminiVoice = "Leda"),
        "mitsu" to CharacterVoiceProfile("mitsu", pitch = 1.05f, speechRate = 1.02f, voicePoolSlot = 6, lanVoice = "af_bella", geminiVoice = "Aoede"),
        "karin" to CharacterVoiceProfile("karin", pitch = 1.09f, speechRate = 1.06f, voicePoolSlot = 0, lanVoice = "af_sky", geminiVoice = "Zephyr"),
        "kikku" to CharacterVoiceProfile("kikku", pitch = 1.08f, speechRate = 1.08f, voicePoolSlot = 1, lanVoice = "af_sky", geminiVoice = "Zephyr"),
        "akari" to CharacterVoiceProfile("akari", pitch = 1.15f, speechRate = 1.10f, voicePoolSlot = 2, lanVoice = "af_heart", geminiVoice = "Aoede"),
        "alta" to CharacterVoiceProfile("alta", preferredCountry = "GB", pitch = 1.04f, speechRate = 0.98f, voicePoolSlot = 3, lanVoice = "bf_isabella", geminiVoice = "Kore"),
        "astore" to CharacterVoiceProfile("astore", pitch = 1.10f, speechRate = 1.06f, voicePoolSlot = 4, lanVoice = "af_sky", geminiVoice = "Zephyr"),
        "kasumi" to CharacterVoiceProfile("kasumi", pitch = 1.12f, speechRate = 1.07f, voicePoolSlot = 5, lanVoice = "af_heart", geminiVoice = "Aoede"),
        "goro" to CharacterVoiceProfile("goro", preferMale = true, pitch = 0.80f, speechRate = 1.01f, voicePoolSlot = 0, lanVoice = "am_michael", geminiVoice = "Fenrir"),
        "aimi" to CharacterVoiceProfile("aimi", pitch = 1.02f, speechRate = 0.91f, voicePoolSlot = 6, lanVoice = "af_bella", geminiVoice = "Leda"),
        "ayatoki" to CharacterVoiceProfile("ayatoki", pitch = 1.03f, speechRate = 1.07f, voicePoolSlot = 0, lanVoice = "af_sarah", geminiVoice = "Zephyr"),
        "hayane" to CharacterVoiceProfile("hayane", pitch = 0.96f, speechRate = 1.00f, voicePoolSlot = 1, lanVoice = "af_kore", geminiVoice = "Kore"),
        "aru" to CharacterVoiceProfile("aru", pitch = 1.08f, speechRate = 1.02f, voicePoolSlot = 2, lanVoice = "af_heart", geminiVoice = "Aoede"),
        "yumeka" to CharacterVoiceProfile("yumeka", pitch = 1.05f, speechRate = 0.99f, voicePoolSlot = 3, lanVoice = "af_bella", geminiVoice = "Aoede"),
        "yume" to CharacterVoiceProfile("yume", pitch = 1.05f, speechRate = 0.99f, voicePoolSlot = 3, lanVoice = "af_bella", geminiVoice = "Aoede"),
        "shiori" to CharacterVoiceProfile("shiori", pitch = 0.97f, speechRate = 0.88f, voicePoolSlot = 4, lanVoice = "af_nicole", geminiVoice = "Leda"),
        "kagura" to CharacterVoiceProfile("kagura", pitch = 0.96f, speechRate = 0.95f, voicePoolSlot = 5, lanVoice = "af_kore", geminiVoice = "Kore"),
        "shizune" to CharacterVoiceProfile("shizune", preferredCountry = "GB", pitch = 0.98f, speechRate = 0.94f, voicePoolSlot = 6, lanVoice = "bf_isabella", geminiVoice = "Leda"),
        "rika" to CharacterVoiceProfile("rika", pitch = 0.93f, speechRate = 0.95f, voicePoolSlot = 0, lanVoice = "af_sarah", geminiVoice = "Kore"),
        "maya" to CharacterVoiceProfile("maya", pitch = 0.94f, speechRate = 0.95f, voicePoolSlot = 1, lanVoice = "af_kore", geminiVoice = "Kore"),
        "yomi" to CharacterVoiceProfile("yomi", pitch = 0.89f, speechRate = 0.94f, voicePoolSlot = 2, lanVoice = "af_nicole", geminiVoice = "Kore"),

        // ─── EO-Class & Dual-Class ───
        "cipher" to CharacterVoiceProfile("cipher", pitch = 1.17f, speechRate = 1.11f, voicePoolSlot = 3, lanVoice = "af_sky", geminiVoice = "Zephyr"),
        "echo" to CharacterVoiceProfile("echo", pitch = 1.06f, speechRate = 0.90f, voicePoolSlot = 4, lanVoice = "af_nicole", geminiVoice = "Leda"),
        "aura" to CharacterVoiceProfile("aura", pitch = 1.04f, speechRate = 0.96f, voicePoolSlot = 5, lanVoice = "af_bella", geminiVoice = "Leda"),
        "hibiki" to CharacterVoiceProfile("hibiki", pitch = 1.01f, speechRate = 1.04f, voicePoolSlot = 6, lanVoice = "af_sarah", geminiVoice = "Zephyr"),
        "kokoro" to CharacterVoiceProfile("kokoro", pitch = 1.09f, speechRate = 0.99f, voicePoolSlot = 0, lanVoice = "af_heart", geminiVoice = "Aoede"),

        // ─── Null Order Collective (A-001..A-008 + Void) ───
        "neptonius" to CharacterVoiceProfile("neptonius", preferMale = true, pitch = 0.75f, speechRate = 0.92f, voicePoolSlot = 1, lanVoice = "am_onyx", geminiVoice = "Charon"),
        "spectra" to CharacterVoiceProfile("spectra", pitch = 1.08f, speechRate = 1.05f, voicePoolSlot = 1, lanVoice = "af_heart", geminiVoice = "Aoede"),
        "thalyn" to CharacterVoiceProfile("thalyn", pitch = 1.06f, speechRate = 0.94f, voicePoolSlot = 2, lanVoice = "af_bella", geminiVoice = "Leda"),
        "nocturnus" to CharacterVoiceProfile("nocturnus", pitch = 0.97f, speechRate = 0.96f, voicePoolSlot = 3, lanVoice = "af_nicole", geminiVoice = "Kore"),
        "sylvia" to CharacterVoiceProfile("sylvia", pitch = 1.05f, speechRate = 1.01f, voicePoolSlot = 4, lanVoice = "af_heart", geminiVoice = "Aoede"),
        "resonara" to CharacterVoiceProfile("resonara", pitch = 1.02f, speechRate = 0.88f, voicePoolSlot = 5, lanVoice = "af_nicole", geminiVoice = "Leda"),
        "merlin" to CharacterVoiceProfile("merlin", pitch = 1.11f, speechRate = 1.03f, voicePoolSlot = 6, lanVoice = "af_sky", geminiVoice = "Zephyr"),
        "ilya" to CharacterVoiceProfile("ilya", pitch = 0.96f, speechRate = 0.99f, voicePoolSlot = 0, lanVoice = "af_sarah", geminiVoice = "Kore"),
        "void" to CharacterVoiceProfile("void", preferMale = true, pitch = 0.85f, speechRate = 0.97f, voicePoolSlot = 2, lanVoice = "am_adam", geminiVoice = "Puck"),

        // ─── ISO & Extended Cast (ISO-00..ISO-06) ───
        "sterling" to CharacterVoiceProfile("sterling", preferMale = true, preferredCountry = "GB", pitch = 0.82f, speechRate = 0.91f, voicePoolSlot = 3, lanVoice = "bm_george", geminiVoice = "Charon"),
        "aava" to CharacterVoiceProfile("aava", pitch = 0.93f, speechRate = 0.97f, voicePoolSlot = 1, lanVoice = "af_kore", geminiVoice = "Kore"),
        "andres" to CharacterVoiceProfile("andres", preferMale = true, pitch = 0.84f, speechRate = 0.96f, voicePoolSlot = 4, lanVoice = "am_eric", geminiVoice = "Fenrir"),
        "arisha" to CharacterVoiceProfile("arisha", preferredCountry = "GB", pitch = 0.98f, speechRate = 1.01f, voicePoolSlot = 2, lanVoice = "bf_emma", geminiVoice = "Kore"),
        "malu" to CharacterVoiceProfile("malu", pitch = 1.03f, speechRate = 0.98f, voicePoolSlot = 3, lanVoice = "af_bella", geminiVoice = "Aoede"),
        "marek" to CharacterVoiceProfile("marek", preferMale = true, pitch = 0.87f, speechRate = 0.95f, voicePoolSlot = 5, lanVoice = "bm_lewis", geminiVoice = "Charon"),
        "raven" to CharacterVoiceProfile("raven", preferMale = true, pitch = 0.79f, speechRate = 0.93f, voicePoolSlot = 6, lanVoice = "am_onyx", geminiVoice = "Charon"),
    )

    /** Normalizes any CharacterEntity ID (`character_tessa`, `chirasu_goro`, `goro`) to a canonical key. */
    fun normalizeKey(characterIdOrName: String?): String {
        if (characterIdOrName.isNullOrBlank()) return "mimi"
        val raw = characterIdOrName.trim().lowercase()
        return when (raw) {
            BuiltIns.CHARACTER_MIMI -> "mimi"
            BuiltIns.CHARACTER_TESSA -> "tessa"
            BuiltIns.CHARACTER_YUI -> "yui"
            BuiltIns.CHARACTER_AOI -> "aoi"
            else -> raw
                .removePrefix("character_")
                .removePrefix("chirasu_")
                .removeSuffix("-tan")
                .trim()
        }
    }

    /** Returns the bespoke [CharacterVoiceProfile] for [characterId], or a deterministic fallback for custom OCs. */
    fun profileFor(characterId: String?): CharacterVoiceProfile {
        val key = normalizeKey(characterId)
        PROFILES[key]?.let { return it }
        val hash = (key.hashCode() and 0x7FFFFFFF)
        val pitchOffset = ((hash % 17) - 8) * 0.012f
        val rateOffset = (((hash / 17) % 13) - 6) * 0.01f
        val lanVoices = listOf("af_heart", "af_bella", "af_nicole", "af_sarah", "af_sky", "bf_emma")
        val gemVoices = listOf("Aoede", "Kore", "Leda", "Zephyr")
        return CharacterVoiceProfile(
            characterKey = key,
            preferMale = false,
            preferredCountry = "US",
            pitch = (1.0f + pitchOffset).coerceIn(0.82f, 1.16f),
            speechRate = (1.0f + rateOffset).coerceIn(0.88f, 1.10f),
            voicePoolSlot = hash % 7,
            lanVoice = lanVoices[hash % lanVoices.size],
            geminiVoice = gemVoices[hash % gemVoices.size],
        )
    }

    fun allProfilesCount(): Int = PROFILES.size
}
