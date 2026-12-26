package com.chirasu.mimiai.ui.components

import android.content.Intent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Public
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import org.json.JSONObject

/**
 * Renders a `role = "search"` message: a compact "Searched … · N results" row that expands to the
 * sources. Lives outside the model's history, so it never reaches the prompt or gets read aloud.
 */
@Composable
fun SearchCard(payload: String) {
    val context = LocalContext.current
    var expanded by remember { mutableStateOf(false) }

    val parsed = remember(payload) { runCatching { JSONObject(payload) }.getOrNull() } ?: return
    val query = parsed.optString("query")
    val pending = parsed.optBoolean("pending", false)
    val error = parsed.optString("error").takeIf { it.isNotBlank() }
    val answer = parsed.optString("answer").takeIf { it.isNotBlank() }
    val results = parsed.optJSONArray("results")
    val count = results?.length() ?: 0

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(10.dp)) {
            Row(
                Modifier.fillMaxWidth().clickable { expanded = !expanded },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    Icons.Rounded.Public,
                    null,
                    tint = if (error != null) MaterialTheme.colorScheme.error
                    else MaterialTheme.colorScheme.primary,
                )
                Column(Modifier.weight(1f).padding(start = 8.dp)) {
                    Text(
                        when {
                            pending -> "Searching the web…"
                            error != null -> "Search failed"
                            count == 0 -> "Searched the web · nothing found"
                            else -> "Searched the web · $count results"
                        },
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        error ?: query,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    // Show the rewrite when the model reformulated, so the card never hides
                    // what was actually sent to the search engine.
                    parsed.optString("asked").takeIf { it.isNotBlank() }?.let {
                        Text(
                            "asked: $it",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                        )
                    }
                }
                if (error == null && count > 0) {
                    Icon(if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null)
                }
            }

            if (expanded && results != null) {
                answer?.let {
                    Text(
                        it,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
                for (i in 0 until results.length()) {
                    val r = results.optJSONObject(i) ?: continue
                    val url = r.optString("url")
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .padding(top = 8.dp)
                            .clickable {
                                runCatching {
                                    context.startActivity(
                                        Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url))
                                    )
                                }
                            }
                    ) {
                        Text(
                            "${i + 1}. ${r.optString("title")}",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                            textDecoration = TextDecoration.Underline,
                        )
                        Text(
                            url,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                        )
                        r.optString("snippet").takeIf { it.isNotBlank() }?.let {
                            Text(it, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }
    }
}
