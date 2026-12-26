package com.chirasu.mimiai.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.chirasu.mimiai.AppGraph
import com.chirasu.mimiai.MainActivity
import com.chirasu.mimiai.MimiAiApp
import com.chirasu.mimiai.crypto.BiometricGate
import com.chirasu.mimiai.data.BuiltIns
import com.chirasu.mimiai.data.ChatRepository
import com.chirasu.mimiai.ui.screens.CharacterEditorScreen
import com.chirasu.mimiai.ui.screens.CharactersScreen
import com.chirasu.mimiai.ui.screens.ChatScreen
import com.chirasu.mimiai.ui.screens.ConstellationScreen
import com.chirasu.mimiai.ui.screens.HistoryScreen
import com.chirasu.mimiai.ui.screens.KnowledgeVaultScreen
import com.chirasu.mimiai.ui.screens.MemoriesScreen
import com.chirasu.mimiai.ui.screens.PqcSecurityScreen
import com.chirasu.mimiai.ui.screens.RouteEditorScreen
import com.chirasu.mimiai.ui.screens.RoutesScreen
import com.chirasu.mimiai.ui.screens.SettingsScreen

object Destinations {
    const val START = "start"
    const val CHAT = "chat/{conversationId}"
    const val HISTORY = "history"
    const val CHARACTERS = "characters"
    const val CONSTELLATION = "constellation"
    const val SETTINGS = "settings"
    const val PQC_SECURITY = "pqc_security"
    const val KNOWLEDGE_VAULT = "knowledge_vault"
    const val ROUTES = "routes"
    const val ROUTE_EDITOR = "route/{routeId}"
    const val CHARACTER_EDITOR = "character/{characterId}"
    const val MEMORIES = "memories/{characterId}"

    fun chat(id: String) = "chat/$id"
    fun route(id: String) = "route/$id"
    fun character(id: String) = "character/$id"
    fun memories(id: String) = "memories/$id"
}

@Composable
fun MimiAiRoot(
    app: MimiAiApp,
    requestedConversation: String?,
    onConversationHandled: () -> Unit,
    requestedTab: String? = null,
    onTabHandled: () -> Unit = {},
    requestedInvestigateNode: String? = null,
    onInvestigateHandled: () -> Unit = {},
) {
    val nav = rememberNavController()
    val context = LocalContext.current
    val appVm: AppViewModel = viewModel(factory = remember {
        object : androidx.lifecycle.ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T = AppViewModel(app) as T
        }
    })

    // Biometric App Lock state (respects configured grace timer)
    val biometricLockEnabled by AppGraph.preferences.biometricLockEnabled.collectAsState(initial = false)
    val biometricGraceSec by AppGraph.preferences.biometricGraceSec.collectAsState(initial = 60)
    var isLocked by remember { mutableStateOf(false) }
    var unlockedOnce by remember { mutableStateOf(false) }
    var lockError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(biometricLockEnabled) {
        if (!biometricLockEnabled) {
            isLocked = false
            unlockedOnce = false
        } else if (!unlockedOnce && BiometricGate.isAvailable(context)) {
            isLocked = true
        }
    }

    DisposableEffect(biometricLockEnabled, biometricGraceSec) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_START && biometricLockEnabled && BiometricGate.isAvailable(context)) {
                val bgAt = MimiAiApp.lastBackgroundedAtMs
                val elapsedMs = if (bgAt > 0L) System.currentTimeMillis() - bgAt else Long.MAX_VALUE
                if (bgAt > 0L && elapsedMs >= biometricGraceSec * 1000L) {
                    isLocked = true
                }
            }
        }
        val lifecycle = ProcessLifecycleOwner.get().lifecycle
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(isLocked) {
        if (isLocked) {
            lockError = null
            BiometricGate.authenticate(
                context = context,
                title = "Unlock Mimi-AI",
                subtitle = "Verify identity to access encrypted chats, memories & Fleet Control Plane",
                onSuccess = {
                    isLocked = false
                    unlockedOnce = true
                    lockError = null
                },
                onError = { err -> lockError = err },
            )
        }
    }

    LaunchedEffect(requestedConversation) {
        if (!requestedConversation.isNullOrBlank()) {
            nav.navigate(Destinations.chat(requestedConversation)) {
                launchSingleTop = true
            }
            onConversationHandled()
        }
    }

    LaunchedEffect(requestedInvestigateNode) {
        val host = requestedInvestigateNode?.trim()
        if (!host.isNullOrBlank()) {
            val repo = ChatRepository(app, AppGraph.db, AppGraph.preferences)
            AppGraph.preferences.setSelectedCharacter(BuiltIns.CHARACTER_MIMI)
            val conv = repo.latestOrCreate(BuiltIns.CHARACTER_MIMI)
            nav.navigate(Destinations.chat(conv.id)) {
                launchSingleTop = true
            }
            repo.send(conv.id, "Investigate $host — watchdog reported a status change.")
            onInvestigateHandled()
        }
    }

    LaunchedEffect(requestedTab) {
        when (requestedTab) {
            MainActivity.TARGET_VAULT -> {
                nav.navigate(Destinations.KNOWLEDGE_VAULT) { launchSingleTop = true }
                onTabHandled()
            }
            MainActivity.TARGET_FLEET -> {
                nav.navigate(Destinations.CONSTELLATION) { launchSingleTop = true }
                onTabHandled()
            }
            MainActivity.TARGET_CHAT -> {
                onTabHandled()
            }
        }
    }

    CyberTheme {
        Box(Modifier.fillMaxSize()) {
            NavHost(navController = nav, startDestination = Destinations.START) {
                composable(Destinations.START) {
                    LaunchedEffect(Unit) {
                        val id = appVm.initialConversation(requestedConversation)
                        nav.navigate(Destinations.chat(id)) {
                            popUpTo(Destinations.START) { inclusive = true }
                        }
                        when (requestedTab) {
                            MainActivity.TARGET_VAULT -> {
                                nav.navigate(Destinations.KNOWLEDGE_VAULT) { launchSingleTop = true }
                                onTabHandled()
                            }
                            MainActivity.TARGET_FLEET -> {
                                nav.navigate(Destinations.CONSTELLATION) { launchSingleTop = true }
                                onTabHandled()
                            }
                        }
                    }
                }
                composable(
                    Destinations.CHAT,
                    arguments = listOf(navArgument("conversationId") { type = NavType.StringType }),
                ) { backStack ->
                    val id = backStack.arguments?.getString("conversationId") ?: return@composable
                    ChatScreen(app, id, nav)
                }
                composable(Destinations.HISTORY) { HistoryScreen(nav) }
                composable(Destinations.CHARACTERS) { CharactersScreen(nav) }
                composable(Destinations.CONSTELLATION) { ConstellationScreen(nav) }
                composable(Destinations.SETTINGS) { SettingsScreen(nav) }
                composable(Destinations.PQC_SECURITY) { PqcSecurityScreen(nav) }
                composable(Destinations.KNOWLEDGE_VAULT) { KnowledgeVaultScreen(nav) }
                composable(Destinations.ROUTES) { RoutesScreen(nav) }
                composable(
                    Destinations.ROUTE_EDITOR,
                    arguments = listOf(navArgument("routeId") { type = NavType.StringType }),
                ) { RouteEditorScreen(nav, it.arguments?.getString("routeId") ?: "new") }
                composable(
                    Destinations.CHARACTER_EDITOR,
                    arguments = listOf(navArgument("characterId") { type = NavType.StringType }),
                ) { CharacterEditorScreen(nav, it.arguments?.getString("characterId") ?: "new") }
                composable(
                    Destinations.MEMORIES,
                    arguments = listOf(navArgument("characterId") { type = NavType.StringType }),
                ) { MemoriesScreen(nav, it.arguments?.getString("characterId") ?: return@composable) }
            }

            if (isLocked) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(MaterialTheme.colorScheme.background),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier.padding(32.dp),
                    ) {
                        Icon(
                            Icons.Filled.Lock,
                            contentDescription = "App Locked",
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(52.dp),
                        )
                        Text(
                            "Mimi-AI Vault Locked",
                            style = MaterialTheme.typography.headlineSmall,
                            color = MaterialTheme.colorScheme.onBackground,
                        )
                        Text(
                            "Hardware biometric verification required",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (!lockError.isNullOrBlank()) {
                            Text(
                                lockError!!,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                        Spacer(Modifier.height(6.dp))
                        Button(
                            onClick = {
                                lockError = null
                                BiometricGate.authenticate(
                                    context = context,
                                    title = "Unlock Mimi-AI",
                                    subtitle = "Verify identity to unlock Mimi-AI",
                                    onSuccess = {
                                        isLocked = false
                                        unlockedOnce = true
                                        lockError = null
                                    },
                                    onError = { err -> lockError = err },
                                )
                            }
                        ) {
                            Text("Unlock")
                        }
                    }
                }
            }
        }
    }
}
