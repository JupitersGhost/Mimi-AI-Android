package com.chirasu.mimiai.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import androidx.core.content.FileProvider
import java.io.File
import java.util.UUID

/**
 * Chat image attachments, stored app-private alongside avatars.
 *
 * Images are downscaled and re-encoded on import rather than at send time. A CPU-only vision
 * model on a small host will happily spend minutes on a 12-megapixel phone photo and produce no
 * better a description than it would from a 1024px one, so the shrink happens once, here, and
 * everything downstream deals in something small.
 */
object ImageStore {
    /** Long edge, in pixels, of what actually gets sent to the vision node. */
    const val MAX_DIM = 1024

    private const val JPEG_QUALITY = 85
    private const val DIR = "attachments"

    fun dir(context: Context): File = File(context.filesDir, DIR).apply { mkdirs() }

    /** Resolves an `img:` ref to a file, or null when the ref is absent or the file is gone. */
    fun file(context: Context, ref: String?): File? {
        if (ref.isNullOrBlank() || !ref.startsWith("img:")) return null
        return File(dir(context), ref.removePrefix("img:")).takeIf { it.isFile }
    }

    /**
     * Copies a picked image into app-private storage, downscaled to [MAX_DIM] on the long edge
     * and re-encoded as JPEG. Returns the `img:<name>` ref to store on the message row.
     */
    fun import(context: Context, uri: Uri): String {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri).use { input ->
            requireNotNull(input) { "Unable to open the selected image" }
            BitmapFactory.decodeStream(input, null, bounds)
        }
        val longEdge = maxOf(bounds.outWidth, bounds.outHeight)
        require(longEdge > 0) { "That file isn't a readable image" }

        // Cheap power-of-two decode first so a huge source never fully enters memory; the exact
        // scale happens afterwards on something already close to the target size.
        var sample = 1
        while (longEdge / sample > MAX_DIM * 2) sample *= 2

        val decoded = context.contentResolver.openInputStream(uri).use { input ->
            requireNotNull(input) { "Unable to open the selected image" }
            BitmapFactory.decodeStream(input, null, BitmapFactory.Options().apply { inSampleSize = sample })
        } ?: error("Unable to decode the selected image")

        val scaled = scale(decoded)
        val name = "${UUID.randomUUID()}.jpg"
        try {
            File(dir(context), name).outputStream().use { out ->
                scaled.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
            }
        } finally {
            if (scaled !== decoded) scaled.recycle()
            decoded.recycle()
        }
        return "img:$name"
    }

    private fun scale(source: Bitmap): Bitmap {
        val longEdge = maxOf(source.width, source.height)
        if (longEdge <= MAX_DIM) return source
        val ratio = MAX_DIM.toFloat() / longEdge
        return Bitmap.createScaledBitmap(
            source,
            (source.width * ratio).toInt().coerceAtLeast(1),
            (source.height * ratio).toInt().coerceAtLeast(1),
            true,
        )
    }

    /**
     * Base64 payload for Ollama's `images` array.
     * NO_WRAP matters: the default inserts newlines, which corrupt the JSON body.
     */
    fun base64(context: Context, ref: String?): String? {
        val f = file(context, ref) ?: return null
        return runCatching { Base64.encodeToString(f.readBytes(), Base64.NO_WRAP) }.getOrNull()
    }

    /**
     * A cache-dir file plus the FileProvider URI the camera app can write into.
     *
     * Capture lands in cacheDir rather than filesDir on purpose: if the user backs out of the
     * camera, the empty file is the OS's problem to clean up, not ours. Only successful shots
     * get imported into the private attachments directory.
     */
    fun newCameraTarget(context: Context): Pair<Uri, File> {
        val dir = File(context.cacheDir, "camera").apply { mkdirs() }
        val target = File(dir, "shot_${System.currentTimeMillis()}.jpg")
        val uri = FileProvider.getUriForFile(
            context,
            context.packageName + ".fileprovider",
            target,
        )
        return uri to target
    }

    fun delete(context: Context, ref: String?) {
        file(context, ref)?.let { runCatching { it.delete() } }
    }

    /** Removes attachments no longer referenced by any message. */
    fun pruneUnused(context: Context, referenced: Collection<String?>) {
        val keep = referenced.filterNotNull()
            .filter { it.startsWith("img:") }
            .map { it.removePrefix("img:") }
            .toSet()
        runCatching {
            dir(context).listFiles()?.filter { it.isFile && it.name !in keep }?.forEach { it.delete() }
        }
    }
}
