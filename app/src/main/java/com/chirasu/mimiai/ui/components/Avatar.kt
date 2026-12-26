package com.chirasu.mimiai.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.chirasu.mimiai.data.ResidentRegistry
import com.chirasu.mimiai.util.AvatarStore

@Composable
fun CharacterAvatar(ref: String?, size: Dp = 42.dp) {
    val context = LocalContext.current
    val resolvedModel = remember(ref) { AvatarStore.model(context, ref) }
    if (resolvedModel == null && ref != null && (ref.startsWith("resident:") || ref.startsWith("roster:") || ref.startsWith("card:"))) {
        val token = ref.substringAfter(':')
        val profile = remember(token) { ResidentRegistry.byNameOrAlias(token) }
        val accent = remember(profile) {
            if (profile != null) Color(profile.accentColorHex.toInt() or (0xFF shl 24))
            else Color(0xFF00E5FF)
        }
        val initials = remember(profile, token) {
            val label = profile?.name ?: token.ifBlank { "OP" }
            label.split(' ', '-', '_')
                .filter { it.isNotBlank() }
                .take(2)
                .joinToString("") { it.first().uppercase() }
                .ifBlank { label.take(2).uppercase() }
        }
        Box(
            modifier = Modifier
                .size(size)
                .clip(CircleShape)
                .background(
                    Brush.radialGradient(
                        colors = listOf(accent.copy(alpha = 0.28f), Color(0xFF101620)),
                    )
                )
                .border(1.5.dp, accent.copy(alpha = 0.85f), CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    text = initials,
                    color = Color.White,
                    fontWeight = FontWeight.ExtraBold,
                    fontFamily = FontFamily.Monospace,
                    fontSize = (size.value * 0.34f).coerceIn(10f, 20f).sp,
                )
                if (size >= 44.dp && profile != null) {
                    Text(
                        text = profile.designation,
                        color = accent,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 7.sp,
                    )
                }
            }
        }
        return
    }

    Box(
        modifier = Modifier.size(size).clip(CircleShape).background(Color(0xFF24232C)),
        contentAlignment = Alignment.Center,
    ) {
        AsyncImage(
            model = resolvedModel,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.matchParentSize(),
        )
    }
}
