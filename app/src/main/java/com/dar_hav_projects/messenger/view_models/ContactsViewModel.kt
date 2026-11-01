package com.dar_hav_projects.messenger.view_models

import android.os.Bundle
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.AbstractSavedStateViewModelFactory
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.savedstate.SavedStateRegistryOwner
import com.dar_hav_projects.messenger.di.AppComponent
import com.dar_hav_projects.messenger.domens.actions.I_NetworkActions
import com.dar_hav_projects.messenger.domens.models.Contact
import com.dar_hav_projects.messenger.domens.models.UserData
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Job
import javax.inject.Inject

class ContactsViewModel(
appComponent: AppComponent
) : ViewModel() {

    @Inject
    lateinit var networkActions: I_NetworkActions

    private var _contacts = MutableLiveData<List<Contact>>(emptyList())
    val contacts: LiveData<List<Contact>> = _contacts
    private var _contactsError = MutableLiveData<String?>()
    val contactsError: LiveData<String?> = _contactsError
    private var _isLoadingContacts = MutableLiveData(false)
    val isLoadingContacts: LiveData<Boolean> = _isLoadingContacts

    private var _searchContacts = MutableLiveData<List<UserData>>(emptyList())
    val searchContacts: LiveData<List<UserData>> = _searchContacts
    private var _searchError = MutableLiveData<String?>()
    val searchError: LiveData<String?> = _searchError
    private var searchJob: Job? = null


    var searchInput = mutableStateOf("")

    fun searchContacts(nickname: String){
        searchJob?.cancel()
        _searchContacts.value = emptyList()
        _searchError.value = null
        searchJob = viewModelScope.launch(Dispatchers.IO) {
            networkActions.searchContact(nickname).fold(
                onSuccess = { results ->
                    withContext(Dispatchers.Main) {
                        _searchContacts.value = results
                    }
                },
                onFailure = {
                    withContext(Dispatchers.Main) {
                        _searchContacts.value = emptyList()
                        _searchError.value = "Could not search users. Check your connection and try again."
                    }
                }
            )
        }
    }

    suspend fun addContact(item: UserData): Result<Boolean> {
       return networkActions.addContact(item)
    }

    suspend fun deleteContact(contactID: String): Result<Boolean> {
        return networkActions.deleteContact(contactID)
    }


    fun fetchContacts() {
        if (_isLoadingContacts.value == true) return
        _isLoadingContacts.value = true
        viewModelScope.launch(Dispatchers.IO) {
            try {
                networkActions.fetchContacts()
                    .onFailure {
                        withContext(Dispatchers.Main) {
                            _contacts.value = emptyList()
                            _contactsError.value = "Could not load contacts. Check your connection and try again."
                        }
                    }
                    .onSuccess { result ->
                        withContext(Dispatchers.Main) {
                            _contacts.value = result
                            _contactsError.value = null
                        }
                    }
            } catch (exception: kotlinx.coroutines.CancellationException) {
                throw exception
            } catch (exception: Exception) {
                withContext(Dispatchers.Main) {
                    _contacts.value = emptyList()
                    _contactsError.value = "Could not load contacts. Check your connection and try again."
                }
            } finally {
                withContext(Dispatchers.Main) { _isLoadingContacts.value = false }
            }
        }
    }



    init {
        appComponent.inject(this)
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
                    return ContactsViewModel(appComponent) as T
                }
            }
    }
}
