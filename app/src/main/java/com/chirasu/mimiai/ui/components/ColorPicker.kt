package com.chirasu.mimiai.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import com.chirasu.mimiai.ui.hexColor
import java.util.Locale

fun hsvColor(h: Float, s: Float, v: Float): Color =
    Color(android.graphics.Color.HSVToColor(floatArrayOf(h, s, v)))

fun Color.toHexRgb(): String =
    String.format(Locale.US, "#%06X", 0xFFFFFF and toArgb())

private fun Color.toHsv(): FloatArray {
    val hsv = FloatArray(3)
    android.graphics.Color.colorToHSV(toArgb(), hsv)
    return hsv
}

/**
 * HSV picker: saturation/value square plus a hue strip, with the hex field kept in sync both ways.
 * Typing a hex still works; the wheel is an addition, not a replacement.
 */
@Composable
fun ColorPickerDialog(
    title: String,
    initialHex: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    val startColor = hexColor(initialHex, Color(0xFFA87CFF))
    val startHsv = remember(initialHex) { startColor.toHsv() }
    var hue by remember(initialHex) { mutableStateOf(startHsv[0]) }
    var sat by remember(initialHex) { mutableStateOf(startHsv[1]) }
    var value by remember(initialHex) { mutableStateOf(startHsv[2]) }
    var hexText by remember(initialHex) { mutableStateOf(startColor.toHexRgb()) }

    val current = hsvColor(hue, sat, value)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier
                            .size(46.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(current)
                            .border(1.dp, MaterialTheme.colorScheme.onSurfaceVariant, RoundedCornerShape(10.dp))
                    )
                    OutlinedTextField(
                        value = hexText,
                        onValueChange = { typed ->
                            hexText = typed
                            val clean = typed.removePrefix("#").trim()
                            if (clean.length == 6 && clean.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) {
                                val hsv = hexColor("#$clean", current).toHsv()
                                hue = hsv[0]; sat = hsv[1]; value = hsv[2]
                            }
                        },
                        label = { Text("Hex") },
                        singleLine = true,
                        modifier = Modifier.padding(start = 12.dp),
                    )
                }

                // Saturation (x) / brightness (y)
                Canvas(
                    Modifier
                        .fillMaxWidth()
                        .height(150.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .pointerInput(hue) {
                            detectTapGestures { p ->
                                sat = (p.x / size.width.toFloat()).coerceIn(0f, 1f)
                                value = (1f - p.y / size.height.toFloat()).coerceIn(0f, 1f)
                                hexText = hsvColor(hue, sat, value).toHexRgb()
                            }
                        }
                        .pointerInput(hue) {
                            detectDragGestures { change, _ ->
                                sat = (change.position.x / size.width.toFloat()).coerceIn(0f, 1f)
                                value = (1f - change.position.y / size.height.toFloat()).coerceIn(0f, 1f)
                                hexText = hsvColor(hue, sat, value).toHexRgb()
                            }
                        }
                ) {
                    drawRect(Brush.horizontalGradient(listOf(Color.White, hsvColor(hue, 1f, 1f))))
                    drawRect(Brush.verticalGradient(listOf(Color.Transparent, Color.Black)))
                    drawCircle(
                        color = Color.White,
                        radius = 10f,
                        center = Offset(sat * size.width, (1f - value) * size.height),
                        style = Stroke(width = 4f),
                    )
                }

                // Hue strip
                Canvas(
                    Modifier
                        .fillMaxWidth()
                        .height(30.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .pointerInput(Unit) {
                            detectTapGestures { p ->
                                hue = (p.x / size.width.toFloat()).coerceIn(0f, 1f) * 360f
                                hexText = hsvColor(hue, sat, value).toHexRgb()
                            }
                        }
                        .pointerInput(Unit) {
                            detectDragGestures { change, _ ->
                                hue = (change.position.x / size.width.toFloat()).coerceIn(0f, 1f) * 360f
                                hexText = hsvColor(hue, sat, value).toHexRgb()
                            }
                        }
                ) {
                    drawRect(
                        Brush.horizontalGradient(
                            (0..6).map { hsvColor(it * 60f, 1f, 1f) }
                        )
                    )
                    val x = (hue / 360f) * size.width
                    drawCircle(Color.White, radius = 9f, center = Offset(x, size.height / 2f), style = Stroke(width = 4f))
                }
            }
        },
        confirmButton = {
            Button(onClick = { onConfirm(hsvColor(hue, sat, value).toHexRgb()) }) { Text("Use color") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
