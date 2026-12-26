package com.chirasu.mimiai.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.chirasu.mimiai.AppGraph
import com.chirasu.mimiai.data.BuiltIns
import com.chirasu.mimiai.data.ChatRepository
import com.chirasu.mimiai.MimiAiApp
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn

class AppViewModel(private val app: MimiAiApp) : ViewModel() {
    private val repo = ChatRepository(app, AppGraph.db, AppGraph.preferences)
    val characters = AppGraph.db.characterDao().observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    suspend fun initialConversation(preferredId: String? = null): String {
        // Seeding is idempotent. Await it here as well as at app startup so a first-launch
        // conversation can never race the built-in character/route foreign keys.
        AppGraph.seed()
        if (!preferredId.isNullOrBlank() && AppGraph.db.conversationDao().getById(preferredId) != null) return preferredId
        val stored = AppGraph.db.conversationDao().latestOverall()
        if (stored != null) return stored.id
        return repo.createConversation(BuiltIns.CHARACTER_MIMI).id
    }
}
