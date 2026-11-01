package com.dar_hav_projects.messenger.ui.screens.home

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.clickable
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Scaffold
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Search
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.lifecycle.Observer
import com.dar_hav_projects.messenger.domens.models.Chat
import com.dar_hav_projects.messenger.db.ChatLocalSettings
import com.dar_hav_projects.messenger.ui.small_composables.ChatCard
import com.dar_hav_projects.messenger.view_models.ChatsViewModel
import com.dar_hav_projects.messenger.view_models.MessagesViewModel
import kotlinx.coroutines.launch

@Composable
@OptIn(ExperimentalMaterial3Api::class)
fun ChatsListScreen(
    viewModel: ChatsViewModel,
    onNavigate: (String) -> Unit
) {

    val lifecycleOwner = LocalLifecycleOwner.current
    val coroutineScope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }

    var chats by remember {
        mutableStateOf(emptyList<Chat>())
    }
    var isLoading by remember { mutableStateOf(false) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var showArchived by remember { mutableStateOf(false) }
    val localSettings by viewModel.localChatSettings().collectAsState(initial = emptyList())
    val settingsByChatId = remember(localSettings) { localSettings.associateBy { it.chatId } }
    val visibleChats = remember(chats, settingsByChatId, showArchived) {
        chats.filter { (settingsByChatId[it.chatId]?.isArchived == true) == showArchived }
            .sortedWith(compareByDescending<Chat> { settingsByChatId[it.chatId]?.isPinned == true })
    }

    viewModel.chats.observe(lifecycleOwner, Observer { data ->
            chats = data.orEmpty()
    })
    viewModel.fetchError.observe(lifecycleOwner, Observer { error ->
        loadError = error
        if (error != null) {
            coroutineScope.launch { snackbarHostState.showSnackbar(error) }
        }
    })
    viewModel.isLoading.observe(lifecycleOwner, Observer { isLoading = it == true })

    LaunchedEffect(Unit) {
        viewModel.fetchChats()
    }


    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        topBar = {
            TopAppBar(
                title = { Text("Chats") },
            )
        }

    ){ paddingValues ->
        LazyColumn(
            modifier = Modifier
                .padding(paddingValues)
                .fillMaxSize()
        ) {
            item {
                androidx.compose.foundation.layout.Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = androidx.compose.foundation.layout.Arrangement.Center
                ) {
                    TextButton(onClick = { showArchived = false }) { Text(if (showArchived) "Chats" else "• Chats") }
                    TextButton(onClick = { showArchived = true }) { Text(if (showArchived) "• Archived" else "Archived") }
                }
            }
            if (visibleChats.isEmpty()) {
                item {
                    androidx.compose.foundation.layout.Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = androidx.compose.ui.Alignment.Center
                    ) {
                        when {
                            isLoading -> CircularProgressIndicator()
                            loadError != null -> Text("Could not load chats. Tap to retry.",
                                modifier = Modifier.clickable { viewModel.fetchChats() })
                            chats.isEmpty() && !showArchived -> Text("You don't have any chats yet.")
                            else -> Text(if (showArchived) "No archived chats." else "No chats here.")
                        }
                    }
                }
            }
            itemsIndexed(visibleChats, key = { _, item -> item.chatId }) { _, item ->
                ChatCard(item, viewModel, onNavigate = onNavigate, onDelete = { chatID ->
                    coroutineScope.launch {
                        viewModel.deleteChat(chatID)
                            .onSuccess {
                                viewModel.fetchChats()
                            }
                            .onFailure {
                                snackbarHostState.showSnackbar(
                                    "Could not delete chat. Please try again."
                                )
                            }
                    }
                },
                    isPinned = settingsByChatId[item.chatId]?.isPinned == true,
                    isArchived = settingsByChatId[item.chatId]?.isArchived == true,
                    onPin = {
                        coroutineScope.launch {
                            val old = settingsByChatId[item.chatId]
                            viewModel.saveLocalChatSettings(
                                ChatLocalSettings(item.chatId, !(old?.isPinned ?: false), old?.isArchived ?: false)
                            )
                        }
                    },
                    onArchive = {
                        coroutineScope.launch {
                            val old = settingsByChatId[item.chatId]
                            viewModel.saveLocalChatSettings(
                                ChatLocalSettings(item.chatId, old?.isPinned ?: false, !(old?.isArchived ?: false))
                            )
                        }
                    }
                )

            }
        }
    }
}
