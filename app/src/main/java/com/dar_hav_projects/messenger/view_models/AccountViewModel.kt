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
import com.dar_hav_projects.messenger.domens.actions.I_NetworkActions
import com.dar_hav_projects.messenger.domens.models.UserData
import kotlinx.coroutines.launch
import javax.inject.Inject

class AccountViewModel (
    appComponent: AppComponent
) : ViewModel() {

    @Inject
    lateinit var networkActions: I_NetworkActions


    private var _accountData = MutableLiveData<UserData?>(null)
    val accountData: LiveData<UserData?> = _accountData
    private var _isLoading = MutableLiveData(false)
    val isLoading: LiveData<Boolean> = _isLoading
    private var _error = MutableLiveData<String?>(null)
    val error: LiveData<String?> = _error


    init {
        appComponent.inject(this)
    }

    fun fetchAccountData() {
        if (_isLoading.value == true) return
        viewModelScope.launch {
            _isLoading.value = true
            _error.value = null
            try {
                networkActions.fetchAccountData()
                    .onSuccess { user ->
                        _accountData.value = user
                        if (user == null) _error.value = "Account profile was not found."
                    }
                    .onFailure {
                        _error.value = "Could not load your account. Check your connection and try again."
                    }
            } catch (exception: kotlinx.coroutines.CancellationException) {
                throw exception
            } catch (exception: Exception) {
                _error.value = "Could not load your account. Check your connection and try again."
            } finally {
                _isLoading.value = false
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
                    return AccountViewModel(appComponent) as T
                }
            }
    }
}
