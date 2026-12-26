package com.chirasu.mimiai.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BookmarkAdd
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

internal data class MarkdownSegment(val text: String, val code: Boolean, val language: String = "")

internal fun splitFences(input: String): List<MarkdownSegment> {
    val out = mutableListOf<MarkdownSegment>()
    var cursor = 0
    while (cursor < input.length) {
        val start = input.indexOf("```", cursor)
        if (start < 0) {
            out += MarkdownSegment(input.substring(cursor), false)
            break
        }
        if (start > cursor) out += MarkdownSegment(input.substring(cursor, start), false)
        val lineEnd = input.indexOf('\n', start + 3)
        if (lineEnd < 0) {
            out += MarkdownSegment(input.substring(start), false)
            break
        }
        val lang = input.substring(start + 3, lineEnd).trim()
        val end = input.indexOf("```", lineEnd + 1)
        if (end < 0) {
            out += MarkdownSegment(input.substring(lineEnd + 1), true, lang)
            break
        }
        out += MarkdownSegment(input.substring(lineEnd + 1, end).trimEnd(), true, lang)
        cursor = end + 3
    }
    return out.ifEmpty { listOf(MarkdownSegment(input, false)) }
}

@Composable
fun MarkdownMessage(
    text: String,
    modifier: Modifier = Modifier,
    onSaveCodeToVault: ((code: String, language: String) -> Unit)? = null,
    onRunCodeOnFleet: ((code: String, language: String) -> Unit)? = null,
) {
    val clipboard = LocalClipboardManager.current
    Column(modifier = modifier) {
        splitFences(text).forEach { seg ->
            if (seg.code) {
                var copied by remember(seg.text) { mutableStateOf(false) }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 5.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(MaterialTheme.colorScheme.background.copy(alpha = 0.78f))
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f))
                            .padding(horizontal = 10.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = seg.language.ifBlank { "code" }.uppercase(),
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .clickable {
                                        clipboard.setText(AnnotatedString(seg.text))
                                        copied = true
                                    }
                                    .padding(horizontal = 4.dp, vertical = 2.dp),
                            ) {
                                Icon(
                                    Icons.Filled.ContentCopy,
                                    contentDescription = "Copy code",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(13.dp),
                                )
                                Spacer(Modifier.width(3.dp))
                                Text(
                                    if (copied) "Copied" else "Copy",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            if (onSaveCodeToVault != null) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(6.dp))
                                        .clickable { onSaveCodeToVault(seg.text, seg.language) }
                                        .padding(horizontal = 4.dp, vertical = 2.dp),
                                ) {
                                    Icon(
                                        Icons.Filled.BookmarkAdd,
                                        contentDescription = "Save to Vault",
                                        tint = MaterialTheme.colorScheme.secondary,
                                        modifier = Modifier.size(13.dp),
                                    )
                                    Spacer(Modifier.width(3.dp))
                                    Text(
                                        "Vault",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.secondary,
                                    )
                                }
                            }
                            if (onRunCodeOnFleet != null) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(6.dp))
                                        .clickable { onRunCodeOnFleet(seg.text, seg.language) }
                                        .padding(horizontal = 4.dp, vertical = 2.dp),
                                ) {
                                    Icon(
                                        Icons.Filled.PlayArrow,
                                        contentDescription = "Run on Fleet",
                                        tint = Color(0xFF69F0AE),
                                        modifier = Modifier.size(14.dp),
                                    )
                                    Spacer(Modifier.width(2.dp))
                                    Text(
                                        "Run",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = Color(0xFF69F0AE),
                                    )
                                }
                            }
                        }
                    }
                    Text(
                        text = highlightCode(seg.text, seg.language),
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(12.dp),
                    )
                }
            } else if (seg.text.isNotBlank()) {
                Text(
                    text = basicInlineMarkdown(seg.text.trim()),
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier.padding(vertical = 2.dp),
                )
            }
        }
    }
}

private fun basicInlineMarkdown(text: String) = buildAnnotatedString {
    var i = 0
    while (i < text.length) {
        when {
            text.startsWith("**", i) -> {
                val end = text.indexOf("**", i + 2)
                if (end > i) {
                    pushStyle(SpanStyle(fontWeight = FontWeight.Bold))
                    append(text.substring(i + 2, end))
                    pop()
                    i = end + 2
                } else { append(text[i]); i++ }
            }
            text[i] == '`' -> {
                val end = text.indexOf('`', i + 1)
                if (end > i) {
                    pushStyle(SpanStyle(fontFamily = FontFamily.Monospace, background = Color(0x33222222)))
                    append(text.substring(i + 1, end))
                    pop()
                    i = end + 1
                } else { append(text[i]); i++ }
            }
            else -> { append(text[i]); i++ }
        }
    }
}

private fun highlightCode(code: String, language: String) = buildAnnotatedString {
    append(code)
    val keywords = when (language.lowercase()) {
        "py", "python" -> listOf("def", "class", "return", "if", "else", "elif", "for", "while", "import", "from", "async", "await", "True", "False", "None")
        "kt", "kotlin" -> listOf("fun", "val", "var", "class", "object", "when", "if", "else", "for", "while", "return", "suspend", "data", "private", "public")
        "sh", "bash", "shell" -> listOf("sudo", "systemctl", "grep", "awk", "sed", "echo", "curl", "export", "if", "then", "fi")
        "json" -> emptyList()
        else -> listOf("TODO", "ERROR", "WARN")
    }
    keywords.forEach { word ->
        Regex("\\b${Regex.escape(word)}\\b").findAll(code).forEach { match ->
            addStyle(SpanStyle(color = Color(0xFF7BE7FF), fontWeight = FontWeight.SemiBold), match.range.first, match.range.last + 1)
        }
    }
}
