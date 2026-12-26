package com.chirasu.mimiai.util

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import java.io.File

/**
 * Cross-platform hardware awareness layer for Mimi-AI.
 *
 * Dynamically adapts onboard NPU labels, route names, MoE badges, UI headers,
 * and RAM/UFS-aware context windows between the Samsung Galaxy S25 Ultra
 * (12 GB LPDDR5X • UFS 4.0 • Snapdragon 8 Elite • Hexagon NPU) and the
 * Google Pixel 11 Pro XL (16 GB LPDDR5X • UFS 4.0 • Google Tensor G6 • Tensor TPU)
 * while keeping all database route IDs (`route_onboard`, `route_local_gguf`) identical.
 */
object DevicePlatform {

    enum class ThermalLevel(val label: String) {
        NOMINAL("Cool / Nominal"),
        LIGHT("Warm (Light)"),
        MODERATE("Throttling (Moderate)"),
        SEVERE("Hot (Severe)"),
        CRITICAL("Critical Thermal"),
    }

    /**
     * Reads Android's live thermal status (API 29+) so local GGUF inference and Smart Auto
     * routing can dynamically back off threads or offload to Tailnet GPUs before skin temp spikes.
     */
    fun currentThermalLevel(context: Context): ThermalLevel {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return ThermalLevel.NOMINAL
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return ThermalLevel.NOMINAL
        return when (pm.currentThermalStatus) {
            PowerManager.THERMAL_STATUS_NONE -> ThermalLevel.NOMINAL
            PowerManager.THERMAL_STATUS_LIGHT -> ThermalLevel.LIGHT
            PowerManager.THERMAL_STATUS_MODERATE -> ThermalLevel.MODERATE
            PowerManager.THERMAL_STATUS_SEVERE -> ThermalLevel.SEVERE
            PowerManager.THERMAL_STATUS_CRITICAL,
            PowerManager.THERMAL_STATUS_EMERGENCY,
            PowerManager.THERMAL_STATUS_SHUTDOWN -> ThermalLevel.CRITICAL
            else -> ThermalLevel.NOMINAL
        }
    }

    /** True when Android reports MODERATE+ thermal pressure on this handset. */
    fun isThermalThrottled(context: Context): Boolean =
        currentThermalLevel(context).ordinal >= ThermalLevel.MODERATE.ordinal

    /** True when Mimi-AI is exempted from Doze / Samsung Deep Sleep background throttling. */
    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return true
        return runCatching { pm.isIgnoringBatteryOptimizations(context.packageName) }.getOrDefault(false)
    }

    /** Intent to request Unrestricted battery mode for Mimi-AI (crucial on Samsung One UI & Pixel Doze). */
    fun requestBatteryUnrestrictedIntent(context: Context): Intent =
        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:${context.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

    /** Intent to open App Details / Battery settings for any package (e.g. Tailscale `com.tailscale.ipn`). */
    fun appDetailsSettingsIntent(packageName: String): Intent =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:$packageName")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

    /** True when `libggml-vulkan.so` is bundled in the APK's native lib dir (enables GPU offload on Pixel Tensor). */
    fun hasBundledVulkanBackend(context: Context): Boolean = runCatching {
        File(context.applicationInfo.nativeLibraryDir, "libggml-vulkan.so").exists()
    }.getOrDefault(false)

    /** Effective physical RAM tier (GB) using live ActivityManager probe with nominal fallback. */
    fun effectiveRamGb(context: Context?): Int =
        if (context != null) runCatching { inspectHostMemory(context).totalPhysicalGb }.getOrDefault(nominalRamGb)
        else nominalRamGb

    data class HostMemorySnapshot(
        val totalPhysicalGb: Int,
        val kernelVisibleMb: Long,
        val availHostMb: Long,
        val osThresholdMb: Long,
        val lowMemory: Boolean,
    )

    /**
     * Nominal physical LPDDR5X tier for UI badges and fallback calculations when no Context is handy.
     * S25 Ultra ships with 12 GB LPDDR5X; Pixel 11 Pro XL ships with 16 GB LPDDR5X.
     */
    val nominalRamGb: Int
        get() = when (kind) {
            Kind.GOOGLE_PIXEL_11_PRO_XL, Kind.GOOGLE_PIXEL -> 16
            Kind.S25_ULTRA, Kind.SAMSUNG_GALAXY -> 12
            Kind.GENERIC_ANDROID -> 12
        }

    /**
     * Default recommended context window for local GGUF inference on this hardware tier
     * before live host memory clamping.
     */
    val defaultLocalContextTokens: Int
        get() = if (nominalRamGb >= 16) 16384 else 8192

    /**
     * Reads live Android host memory state via [ActivityManager.MemoryInfo].
     * Accounts for hardware carveouts (modem/GPU/NPU) so 11.1–12.5 GB maps to the 12 GB tier
     * and >=13.5 GB maps to the 16 GB tier.
     */
    fun inspectHostMemory(context: Context): HostMemorySnapshot {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val info = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(info)
        val kernelMb = (info.totalMem / (1024L * 1024L)).coerceAtLeast(4096L)
        val availMb = (info.availMem / (1024L * 1024L)).coerceAtLeast(512L)
        val thresholdMb = (info.threshold / (1024L * 1024L)).coerceAtLeast(256L)
        val tierGb = when {
            kernelMb >= 13_500L -> 16
            kernelMb >= 9_500L -> 12
            else -> 8
        }
        return HostMemorySnapshot(
            totalPhysicalGb = tierGb,
            kernelVisibleMb = kernelMb,
            availHostMb = availMb,
            osThresholdMb = thresholdMb,
            lowMemory = info.lowMemory,
        )
    }

    enum class Kind {
        S25_ULTRA,
        SAMSUNG_GALAXY,
        GOOGLE_PIXEL_11_PRO_XL,
        GOOGLE_PIXEL,
        GENERIC_ANDROID,
    }

    val kind: Kind by lazy {
        val manufacturer = Build.MANUFACTURER.orEmpty().lowercase()
        val brand = Build.BRAND.orEmpty().lowercase()
        val model = Build.MODEL.orEmpty().uppercase()
        val device = Build.DEVICE.orEmpty().lowercase()

        when {
            // Samsung Galaxy S25 Ultra model numbers (SM-S938U, SM-S938U1, SM-S938B, SM-S938N, SM-S938W, SM-S9380, or device pa3q)
            model.startsWith("SM-S938") || model.contains("S25 ULTRA") || model.contains("S25") || device.contains("pa3q") -> {
                Kind.S25_ULTRA
            }
            manufacturer.contains("samsung") || brand.contains("samsung") || model.startsWith("SM-") -> {
                Kind.SAMSUNG_GALAXY
            }
            (manufacturer.contains("google") || brand.contains("google") || model.contains("PIXEL")) &&
                (model.contains("PIXEL 11") || model.contains("PIXEL_11") || device.contains("kodiak") || device.contains("11proxl")) -> {
                Kind.GOOGLE_PIXEL_11_PRO_XL
            }
            manufacturer.contains("google") || brand.contains("google") || model.contains("PIXEL") -> {
                Kind.GOOGLE_PIXEL
            }
            else -> Kind.GENERIC_ANDROID
        }
    }

    val isSamsung: Boolean
        get() = kind == Kind.S25_ULTRA || kind == Kind.SAMSUNG_GALAXY

    val isPixel: Boolean
        get() = kind == Kind.GOOGLE_PIXEL_11_PRO_XL || kind == Kind.GOOGLE_PIXEL

    /** Short friendly device name used in status strings and voice previews. */
    val deviceShortName: String
        get() = when (kind) {
            Kind.S25_ULTRA -> "S25 Ultra"
            Kind.SAMSUNG_GALAXY -> "Galaxy"
            Kind.GOOGLE_PIXEL_11_PRO_XL -> "Pixel 11 Pro XL"
            Kind.GOOGLE_PIXEL -> Build.MODEL.orEmpty().removePrefix("Google ").trim().ifBlank { "Pixel 11 Pro XL" }
            Kind.GENERIC_ANDROID -> Build.MODEL.ifBlank { "Android" }
        }

    /** Full NPU / accelerator description for hardware headers. */
    val npuFullName: String
        get() = when (kind) {
            Kind.S25_ULTRA -> "Snapdragon 8 Elite • Hexagon NPU"
            Kind.SAMSUNG_GALAXY -> "Qualcomm Hexagon NPU"
            Kind.GOOGLE_PIXEL_11_PRO_XL -> "Google Tensor G6 • Tensor TPU"
            Kind.GOOGLE_PIXEL -> "Google Tensor TPU"
            Kind.GENERIC_ANDROID -> "On-Device Neural NPU"
        }

    /** Compact NPU label for subtitles, badges, and MoE chips. */
    val npuShortName: String
        get() = when (kind) {
            Kind.S25_ULTRA, Kind.SAMSUNG_GALAXY -> "Hexagon NPU"
            Kind.GOOGLE_PIXEL_11_PRO_XL, Kind.GOOGLE_PIXEL -> "Tensor TPU"
            Kind.GENERIC_ANDROID -> "Onboard NPU"
        }

    /** Compact AICore backend tag shown in RoutesScreen. */
    val aicoreBackendLabel: String
        get() = when (kind) {
            Kind.S25_ULTRA, Kind.SAMSUNG_GALAXY -> "AICore Hexagon NPU"
            Kind.GOOGLE_PIXEL_11_PRO_XL, Kind.GOOGLE_PIXEL -> "AICore Tensor TPU"
            Kind.GENERIC_ANDROID -> "AICore NPU"
        }

    /** Display name for the built-in `route_onboard` route on the current phone. */
    val onboardRouteDisplayName: String
        get() = when (kind) {
            Kind.S25_ULTRA -> "S25 Ultra Onboard (Gemini Nano)"
            Kind.SAMSUNG_GALAXY -> "Galaxy Onboard (Gemini Nano)"
            Kind.GOOGLE_PIXEL_11_PRO_XL -> "Pixel 11 Pro XL Onboard (Gemini Nano)"
            Kind.GOOGLE_PIXEL -> "Pixel Onboard (Gemini Nano)"
            Kind.GENERIC_ANDROID -> "Onboard NPU (Gemini Nano)"
        }

    /** Display name for the built-in `route_local_gguf` route on the current phone. */
    val localGgufRouteDisplayName: String
        get() = when (kind) {
            Kind.S25_ULTRA -> "S25 Ultra Local LLM (Qwen3-4B GGUF)"
            Kind.SAMSUNG_GALAXY -> "Galaxy Local LLM (Qwen3-4B GGUF)"
            Kind.GOOGLE_PIXEL_11_PRO_XL -> "Pixel 11 Pro XL Local LLM (Qwen3-4B GGUF)"
            Kind.GOOGLE_PIXEL -> "Pixel Local LLM (Qwen3-4B GGUF)"
            Kind.GENERIC_ANDROID -> "On-Device Local LLM (Qwen3-4B GGUF)"
        }

    /** CPU / SIMD / GPU architecture label for the embedded local GGUF engine. */
    val localGgufArchLabel: String
        get() = when (kind) {
            Kind.S25_ULTRA -> "Snapdragon 8 Elite • Adreno 830 GPU + Oryon CPU"
            Kind.SAMSUNG_GALAXY -> "Qualcomm Snapdragon • OpenCL GPU + CPU"
            Kind.GOOGLE_PIXEL_11_PRO_XL -> "Google Tensor G6 • ARMv9.2 CPU"
            Kind.GOOGLE_PIXEL -> "Google Tensor • ARMv9 CPU"
            Kind.GENERIC_ANDROID -> "ARM64 Native SIMD"
        }

    /** Compact backend label shown in RoutesScreen for LOCAL_GGUF. */
    val localGgufBackendLabel: String
        get() = when (kind) {
            Kind.S25_ULTRA -> "On-Device GGUF (Adreno 830 GPU)"
            Kind.SAMSUNG_GALAXY -> "On-Device GGUF (OpenCL GPU)"
            Kind.GOOGLE_PIXEL_11_PRO_XL -> "On-Device GGUF (Tensor G6 CPU)"
            Kind.GOOGLE_PIXEL -> "On-Device GGUF (Tensor CPU)"
            Kind.GENERIC_ANDROID -> "On-Device GGUF (llama.cpp)"
        }

    /** MoE chip label for the local GGUF expert node. */
    val moeLocalGgufChipLabel: String
        get() = "🔥 $deviceShortName GGUF"

    /** Model attribution string returned by OnboardAdapter after generation. */
    val onboardModelAttribution: String
        get() = "Gemini Nano ($npuShortName)"

    /** MoE chip label for the onboard expert node. */
    val moeOnboardChipLabel: String
        get() = "✦ $npuShortName"

    /** Settings TopAppBar title. */
    val settingsTopBarTitle: String
        get() = when (kind) {
            Kind.S25_ULTRA -> "Mimi AI S25 Ultra Edition (◕‿◕)✨ // Settings"
            Kind.SAMSUNG_GALAXY -> "Mimi AI Galaxy Edition (◕‿◕)✨ // Settings"
            Kind.GOOGLE_PIXEL_11_PRO_XL -> "Mimi AI Pixel 11 Pro XL Edition (◕‿◕)✨ // Settings"
            Kind.GOOGLE_PIXEL -> "Mimi AI Pixel Edition (◕‿◕)✨ // Settings"
            Kind.GENERIC_ANDROID -> "Mimi AI Mobile Edition (◕‿◕)✨ // Settings"
        }

    /** CyberHeader banner title in SettingsScreen. */
    val cyberHeaderTitle: String
        get() = when (kind) {
            Kind.S25_ULTRA -> "MIMI AI // S25 ULTRA EDITION (◕‿◕)✨"
            Kind.SAMSUNG_GALAXY -> "MIMI AI // GALAXY EDITION (◕‿◕)✨"
            Kind.GOOGLE_PIXEL_11_PRO_XL -> "MIMI AI // PIXEL 11 PRO XL EDITION (◕‿◕)✨"
            Kind.GOOGLE_PIXEL -> "MIMI AI // PIXEL EDITION (◕‿◕)✨"
            Kind.GENERIC_ANDROID -> "MIMI AI // MOBILE EDITION (◕‿◕)✨"
        }

    /** Foreground notification subtitle for ChatGenerationService. */
    val notificationEditionTitle: String
        get() = when (kind) {
            Kind.S25_ULTRA -> "Mimi AI S25 Ultra Edition"
            Kind.SAMSUNG_GALAXY -> "Mimi AI Galaxy Edition"
            Kind.GOOGLE_PIXEL_11_PRO_XL -> "Mimi AI Pixel 11 Pro XL Edition"
            Kind.GOOGLE_PIXEL -> "Mimi AI Pixel Edition"
            Kind.GENERIC_ANDROID -> "Mimi AI Mobile Edition"
        }
}
