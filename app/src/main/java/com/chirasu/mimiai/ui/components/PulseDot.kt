package com.chirasu.mimiai.ui.components

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.chirasu.mimiai.network.RouteMonitor

@Composable
fun PulseDot(status: RouteMonitor.Status?) {
    val transition = rememberInfiniteTransition(label = "routePulse")
    val pulse by transition.animateFloat(
        initialValue = 0.4f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(900), RepeatMode.Reverse),
        label = "pulseAlpha",
    )
    val color = when (status) {
        RouteMonitor.Status.ONLINE -> Color(0xFF42F58D)
        RouteMonitor.Status.OFFLINE -> Color(0xFFFF4D67)
        RouteMonitor.Status.CHECKING -> Color(0xFFFFCB55)
        RouteMonitor.Status.DISABLED -> Color(0xFF6F7A86)
        null -> Color(0xFF6F7A86)
    }
    Box(
        Modifier
            .size(11.dp)
            .alpha(if (status == RouteMonitor.Status.DISABLED) 0.6f else pulse)
            .background(color, CircleShape)
    )
}
