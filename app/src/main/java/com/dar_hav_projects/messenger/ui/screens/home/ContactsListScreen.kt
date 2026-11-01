package com.dar_hav_projects.messenger.ui.screens.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.clickable
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.lifecycle.Observer
import com.dar_hav_projects.messenger.domens.models.Contact
import com.dar_hav_projects.messenger.ui.small_composables.ContactCard
import com.dar_hav_projects.messenger.utils.Routes
import com.dar_hav_projects.messenger.view_models.ChatsViewModel
import com.dar_hav_projects.messenger.view_models.ContactsViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch


@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ContactsListScreen(
    chatsViewModel: ChatsViewModel,
    viewModel: ContactsViewModel,
    onNavigate: (String) -> Unit
) {

    val lifecycleOwner = LocalLifecycleOwner.current
    val coroutineScope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }

    var contacts by remember {
        mutableStateOf(emptyList<Contact>())
    }
    var isLoading by remember { mutableStateOf(false) }
    var loadError by remember { mutableStateOf<String?>(null) }

    viewModel.contacts.observe(lifecycleOwner, Observer { data ->
            contacts = data.orEmpty()
    })
    viewModel.contactsError.observe(lifecycleOwner, Observer { error ->
        loadError = error
        if (error != null) {
            coroutineScope.launch { snackbarHostState.showSnackbar(error) }
        }
    })
    viewModel.isLoadingContacts.observe(lifecycleOwner, Observer { isLoading = it == true })

    LaunchedEffect(Unit) {
        viewModel.fetchContacts()
    }

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        topBar = {
            TopAppBar(
                title = { Text("Contacts") },
                actions = {
                    IconButton(onClick = {
                        onNavigate(Routes.SearchContact.name)
                    }) {
                        Icon(
                            imageVector = Icons.Default.Add,
                            tint = MaterialTheme.colorScheme.onBackground,
                            contentDescription = "Add Contact"
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                )
            )
        }

    ) { paddingValues ->

        Column(
            modifier = Modifier
                .padding(paddingValues)
                .fillMaxSize(),
            verticalArrangement = Arrangement.Top,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {

            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
            ) {
                if (contacts.isNotEmpty()) {
                    itemsIndexed(contacts) { _, item ->
                        ContactCard(item,
                            onDelete = { userUID ->
                            coroutineScope.launch(Dispatchers.Default) {
                                viewModel.deleteContact(userUID)
                                    .onSuccess {
                                        viewModel.fetchContacts()
                                    }
                                    .onFailure {
                                        snackbarHostState.showSnackbar(
                                            "Could not delete contact. Check your connection and try again."
                                        )
                                    }
                            }
                        }, onClick = { member2 ->
                            coroutineScope.launch(Dispatchers.Default) {
                                chatsViewModel.createChat(member2)
                                    .onSuccess { onNavigate(Routes.ChatsList.name) }
                                    .onFailure {
                                        snackbarHostState.showSnackbar(
                                            "Could not open chat. Check your connection and try again."
                                        )
                                    }
                            }
                        })
                    }
                } else {
                    item {
                        Box(
                            modifier = Modifier
                                .fillMaxSize(),
                            contentAlignment = Alignment.Center
                        ) {
                            when {
                                isLoading -> CircularProgressIndicator()
                                loadError != null -> Text(
                                    text = "Could not load contacts. Tap to retry.",
                                    modifier = Modifier.clickable { viewModel.fetchContacts() }
                                )
                                else -> Text(text = "You don't have contacts")
                            }
                        }
                    }
                }

            }
        }

    }
}
