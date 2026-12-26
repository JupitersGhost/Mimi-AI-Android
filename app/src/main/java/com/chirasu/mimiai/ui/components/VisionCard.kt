package com.chirasu.mimiai.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import org.json.JSONObject

/**
 * Renders a `role = "vision"` message: what the vision node actually reported about an attached
 * image, collapsed to one line.
 *
 * The character never sees the image — she sees this text. Showing it means a bad description
 * reads as the vision model being wrong rather than as her hallucinating, which is the difference
 * between a fixable bug and a character who seems unreliable.
 */
@Composable
fun VisionCard(payload: String) {
    var expanded by remember { mutableStateOf(false) }

    val parsed = remember(payload) { runCatching { JSONObject(payload) }.getOrNull() } ?: return
    val pending = parsed.optBoolean("pending", false)
    val error = parsed.optString("error").takeIf { it.isNotBlank() }
    // Written as an array since multi-image; the singular key is still read so a row from the
    // first build renders the same way.
    val descriptions = parsed.optJSONArray("descriptions")?.let { arr ->
        (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } }
    } ?: listOfNotNull(parsed.optString("description").takeIf { it.isNotBlank() })
    val description = descriptions.firstOrNull()
    val model = parsed.optString("model").takeIf { it.isNotBlank() }
    val routeName = parsed.optString("route").takeIf { it.isNotBlank() }
    val elapsedMs = parsed.optLong("ms", 0L).takeIf { it > 0L }
    val attempts = parsed.optInt("attempts", 1)

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(10.dp)) {
            Row(
                Modifier.fillMaxWidth().clickable(enabled = description != null) { expanded = !expanded },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    Icons.Rounded.Visibility,
                    null,
                    tint = if (error != null) MaterialTheme.colorScheme.error
                    else MaterialTheme.colorScheme.primary,
                )
                Column(Modifier.weight(1f).padding(start = 8.dp)) {
                    Text(
                        when {
                            pending -> "Looking at the image…"
                            error != null -> "Couldn't see the image"
                            descriptions.size > 1 -> "Looked at ${descriptions.size} images"
                            description != null -> "Looked at the image"
                            else -> "No description"
                        },
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        error ?: buildString {
                            model?.let { append(it) }
                            routeName?.let {
                                if (isNotEmpty()) append(" · ")
                                append(it)
                            }
                            elapsedMs?.let {
                                if (isNotEmpty()) append(" · ")
                                append("%.1fs".format(it / 1000.0))
                            }
                            if (isEmpty()) append("vision")
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (description != null) {
                    Icon(if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null)
                }
            }

            if (expanded && description != null) {
                descriptions.forEachIndexed { index, text ->
                    Text(
                        if (descriptions.size > 1) "${index + 1}. $text" else text,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
                Text(
                    buildString {
                        append(
                            if (descriptions.size > 1) "This is the only thing she was told about the images."
                            else "This is the only thing she was told about the image."
                        )
                        // Surfaced because it means the model ignored the detailed prompt —
                        // a standing hint that this node wants a better vision model.
                        if (attempts > 1) {
                            append(" Took ").append(attempts)
                            append(" tries; the detailed prompt came back empty.")
                        }
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                    modifier = Modifier.padding(top = 6.dp),
                )
            }
        }
    }
}
