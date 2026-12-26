package com.chirasu.mimiai

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.mutableStateOf
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import com.chirasu.mimiai.ui.MimiAiRoot

class MainActivity : FragmentActivity() {
    companion object {
        const val EXTRA_OPEN_CONVERSATION = "open_conversation"
        const val EXTRA_OPEN_TAB = "open_tab"
        const val EXTRA_INVESTIGATE_NODE = "investigate_node"
        const val TARGET_CHAT = "chat"
        const val TARGET_VAULT = "vault"
        const val TARGET_FLEET = "fleet"
    }

    private val requestedConversation = mutableStateOf<String?>(null)
    private val requestedTab = mutableStateOf<String?>(null)
    private val requestedInvestigateNode = mutableStateOf<String?>(null)

    private val notificationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Android 15+ forces edge-to-edge for targetSdk 35. Opt in explicitly so Compose
        // receives real system-bar and IME insets instead of a letterboxed window.
        // Mimi-AI is always dark, so pin light system-bar icons regardless of system theme.
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        requestedConversation.value = intent.getStringExtra(EXTRA_OPEN_CONVERSATION)
        requestedTab.value = intent.getStringExtra(EXTRA_OPEN_TAB)
        requestedInvestigateNode.value = intent.getStringExtra(EXTRA_INVESTIGATE_NODE)
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        setContent {
            MimiAiRoot(
                app = application as MimiAiApp,
                requestedConversation = requestedConversation.value,
                onConversationHandled = { requestedConversation.value = null },
                requestedTab = requestedTab.value,
                onTabHandled = { requestedTab.value = null },
                requestedInvestigateNode = requestedInvestigateNode.value,
                onInvestigateHandled = { requestedInvestigateNode.value = null },
            )
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        requestedConversation.value = intent.getStringExtra(EXTRA_OPEN_CONVERSATION)
        requestedTab.value = intent.getStringExtra(EXTRA_OPEN_TAB)
        requestedInvestigateNode.value = intent.getStringExtra(EXTRA_INVESTIGATE_NODE)
    }
}
