package com.dar_hav_projects.messenger.view_models

import android.os.Bundle
import androidx.lifecycle.AbstractSavedStateViewModelFactory
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.savedstate.SavedStateRegistryOwner
import com.dar_hav_projects.messenger.MessengerApp
import com.dar_hav_projects.messenger.di.AppComponent
import com.dar_hav_projects.messenger.session.SessionController

class MessagesViewModel(private val sessions: SessionController) : ViewModel() {
    val state = sessions.state
    fun open(chatId: String) = sessions.open(chatId)
    fun accept() = sessions.accept()
    fun verify(code: String) = sessions.verifySafetyCode(code)
    fun verifyQr(payload: String) = sessions.verifySafetyQr(payload)
    fun editDraft(text: String) = sessions.editDraft(text)
    fun send() = sessions.sendDraft()
    fun end() = sessions.end()
    fun release(token: String?) { if (token != null) sessions.end(expectedToken = token) }
    override fun onCleared() { sessions.end(); super.onCleared() }

    companion object {
        fun provideFactory(
            appComponent: AppComponent,
            owner: SavedStateRegistryOwner,
            defaultArgs: Bundle? = null,
        ): AbstractSavedStateViewModelFactory =
            object : AbstractSavedStateViewModelFactory(owner, defaultArgs) {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(
                    key: String, modelClass: Class<T>, handle: SavedStateHandle,
                ): T = MessagesViewModel((appComponent.context().applicationContext as MessengerApp).sessions) as T
            }
    }
}
