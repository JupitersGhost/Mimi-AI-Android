package com.chirasu.mimiai.ui.components

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChatBubble
import androidx.compose.material.icons.rounded.Groups
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Hub
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.sp
import androidx.navigation.NavHostController
import com.chirasu.mimiai.ui.Destinations

@Composable
fun MainBottomBar(nav: NavHostController, current: String, chatConversationId: String? = null) {
    fun goTab(route: String) {
        if (nav.currentDestination?.route == route) return
        nav.navigate(route) {
            // Keep the root Chat screen as the single anchor so switching between Fleet, Settings,
            // Characters, and Chats never piles up duplicate tabs on the back stack.
            popUpTo(Destinations.CHAT) { saveState = true }
            launchSingleTop = true
            restoreState = true
        }
    }

    fun goChat() {
        if (current == "chat") return
        val popped = nav.popBackStack(Destinations.CHAT, inclusive = false)
        if (!popped) {
            val target = chatConversationId?.let { Destinations.chat(it) } ?: Destinations.START
            nav.navigate(target) { launchSingleTop = true }
        }
    }

    NavigationBar {
        NavigationBarItem(
            selected = current == "chat",
            onClick = { goChat() },
            icon = { Icon(Icons.Rounded.ChatBubble, null) },
            label = { Text("Chat", fontSize = 10.sp, maxLines = 1, softWrap = false) },
        )
        NavigationBarItem(
            selected = current == "history",
            onClick = { goTab(Destinations.HISTORY) },
            icon = { Icon(Icons.Rounded.History, null) },
            label = { Text("Chats", fontSize = 10.sp, maxLines = 1, softWrap = false) },
        )
        NavigationBarItem(
            selected = current == "characters",
            onClick = { goTab(Destinations.CHARACTERS) },
            icon = { Icon(Icons.Rounded.Groups, null) },
            label = { Text("Crew", fontSize = 10.sp, maxLines = 1, softWrap = false) },
        )
        NavigationBarItem(
            selected = current == "constellation",
            onClick = { goTab(Destinations.CONSTELLATION) },
            icon = { Icon(Icons.Rounded.Hub, null) },
            label = { Text("Fleet", fontSize = 10.sp, maxLines = 1, softWrap = false) },
        )
        NavigationBarItem(
            selected = current == "settings",
            onClick = { goTab(Destinations.SETTINGS) },
            icon = { Icon(Icons.Rounded.Settings, null) },
            label = { Text("Settings", fontSize = 10.sp, maxLines = 1, softWrap = false) },
        )
    }
}
