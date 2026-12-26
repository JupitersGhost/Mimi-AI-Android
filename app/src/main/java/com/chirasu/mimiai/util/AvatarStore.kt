package com.chirasu.mimiai.util

import android.content.Context
import android.net.Uri
import com.chirasu.mimiai.R
import java.io.File
import java.util.UUID

object AvatarStore {
    @Volatile
    private var cachedRosterAssets: Set<String>? = null

    /** Checks once whether `assets/roster_portraits/<id>.webp` is bundled in this APK. */
    fun hasRosterPortrait(context: Context, id: String): Boolean {
        val clean = id.trim().lowercase()
        if (clean.isBlank()) return false
        val set = cachedRosterAssets ?: runCatching {
            context.assets.list("roster_portraits")
                ?.map { it.removeSuffix(".webp").lowercase() }
                ?.toSet()
                .orEmpty()
        }.getOrDefault(emptySet()).also { cachedRosterAssets = it }
        return clean in set
    }

    fun model(context: Context, ref: String?): Any? = when {
        ref.isNullOrBlank() -> null
        ref == "res:mimi_avatar" -> R.drawable.mimi_avatar
        ref == "res:tessa_avatar" -> R.drawable.tessa_avatar
        ref == "res:yui_casual" -> R.drawable.yui_casual
        ref == "res:yui_secretary" -> R.drawable.yui_secretary
        ref == "res:aoi_avatar" -> R.drawable.aoi_avatar
        ref == "res:aoi_veil" -> R.drawable.aoi_veil
        ref.startsWith("roster:") -> {
            val id = ref.removePrefix("roster:").trim().lowercase()
            if (hasRosterPortrait(context, id)) Uri.parse("file:///android_asset/roster_portraits/$id.webp")
            else null
        }
        ref.startsWith("resident:") -> {
            val id = ref.removePrefix("resident:").trim().lowercase()
            if (hasRosterPortrait(context, id)) Uri.parse("file:///android_asset/roster_portraits/$id.webp")
            else null
        }
        ref.startsWith("file:") -> File(context.filesDir, "avatars/${ref.removePrefix("file:")}")
        else -> ref
    }

    /**
     * Deletes an imported avatar file. Replacing or deleting a character used to orphan the old
     * file forever, and every backup zipped the accumulated junk.
     */
    fun delete(context: Context, ref: String?) {
        if (ref.isNullOrBlank() || !ref.startsWith("file:")) return
        runCatching { File(context.filesDir, "avatars/${ref.removePrefix("file:")}").delete() }
    }

    /** Removes imported avatars no longer referenced by any character or mode. */
    fun pruneUnused(context: Context, referenced: Collection<String?>) {
        val keep = referenced.filterNotNull()
            .filter { it.startsWith("file:") }
            .map { it.removePrefix("file:") }
            .toSet()
        runCatching {
            File(context.filesDir, "avatars").listFiles()
                ?.filter { it.isFile && it.name !in keep }
                ?.forEach { it.delete() }
        }
    }

    fun import(context: Context, uri: Uri): String {
        val dir = File(context.filesDir, "avatars").apply { mkdirs() }
        val ext = context.contentResolver.getType(uri)?.let {
            when (it) {
                "image/png" -> "png"
                "image/webp" -> "webp"
                else -> "jpg"
            }
        } ?: "jpg"
        val name = "${UUID.randomUUID()}.$ext"
        val target = File(dir, name)
        context.contentResolver.openInputStream(uri).use { input ->
            requireNotNull(input) { "Unable to open selected image" }
            target.outputStream().use { output -> input.copyTo(output) }
        }
        return "file:$name"
    }
}
