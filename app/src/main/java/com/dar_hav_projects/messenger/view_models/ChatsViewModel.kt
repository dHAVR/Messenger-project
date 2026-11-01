package com.dar_hav_projects.messenger.view_models

import android.os.Bundle
import androidx.lifecycle.AbstractSavedStateViewModelFactory
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.savedstate.SavedStateRegistryOwner
import com.dar_hav_projects.messenger.di.AppComponent
import com.dar_hav_projects.messenger.db.ChatLocalSettings
import com.dar_hav_projects.messenger.db.MessagesRepository
import com.dar_hav_projects.messenger.domens.actions.I_NetworkActions
import com.dar_hav_projects.messenger.domens.models.Chat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.Flow
import javax.inject.Inject

class ChatsViewModel (
    appComponent: AppComponent
) : ViewModel() {

    @Inject
    lateinit var networkActions: I_NetworkActions

    @Inject
    lateinit var messagesRepository: MessagesRepository


    init {
        appComponent.inject(this)
    }


    private var _chats = MutableLiveData<List<Chat>>(emptyList())
    val chats: LiveData<List<Chat>> = _chats
    private var _fetchError = MutableLiveData<String?>()
    val fetchError: LiveData<String?> = _fetchError
    private var _isLoading = MutableLiveData(false)
    val isLoading: LiveData<Boolean> = _isLoading

    fun localChatSettings(): Flow<List<ChatLocalSettings>> = messagesRepository.getAllChatSettings()

    suspend fun saveLocalChatSettings(settings: ChatLocalSettings) {
        messagesRepository.saveChatSettings(settings)
    }

    suspend fun createChat(member2: String): Result<Boolean> {
        return networkActions.createChat(member2)
    }

    suspend fun deleteChat(chatID: String): Result<Boolean> {
        return networkActions.deleteChat(chatID)
    }

    suspend fun getChatName(chat: Chat): String {
        return try {
            val result = networkActions.getChatName(chat)
            result.getOrThrow()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            "Unknown Chat Name"
        }
    }



    fun fetchChats() {
        if (_isLoading.value == true) return
        _isLoading.value = true
        viewModelScope.launch(Dispatchers.IO) {
            try {
                networkActions.fetchChats()
                    .onFailure {
                        withContext(Dispatchers.Main) {
                            _chats.value = emptyList()
                            _fetchError.value = "Could not load chats. Check your connection and try again."
                        }
                    }
                    .onSuccess { result ->
                        withContext(Dispatchers.Main) {
                            _chats.value = result
                            _fetchError.value = null
                        }
                    }
            } catch (exception: kotlinx.coroutines.CancellationException) {
                throw exception
            } catch (exception: Exception) {
                withContext(Dispatchers.Main) {
                    _chats.value = emptyList()
                    _fetchError.value = "Could not load chats. Check your connection and try again."
                }
            } finally {
                withContext(Dispatchers.Main) { _isLoading.value = false }
            }
        }
    }




    companion object {
        fun provideFactory(
            appComponent: AppComponent,
            owner: SavedStateRegistryOwner,
            defaultArgs: Bundle? = null,
        ): AbstractSavedStateViewModelFactory =
            object : AbstractSavedStateViewModelFactory(owner, defaultArgs) {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(
                    key: String,
                    modelClass: Class<T>,
                    handle: SavedStateHandle
                ): T {
                    return ChatsViewModel(appComponent) as T
                }
            }
    }
}
