package com.dar_hav_projects.messenger.ui.screens.home

import com.dar_hav_projects.messenger.ui.small_composables.SecureDialogWindow

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.size
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.lifecycle.Observer
import coil.compose.AsyncImage
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.Alignment
import com.dar_hav_projects.messenger.R
import com.dar_hav_projects.messenger.domens.models.UserData
import com.dar_hav_projects.messenger.ui.small_composables.TopAppBarWithTitle
import com.dar_hav_projects.messenger.ui.theme.body1
import com.dar_hav_projects.messenger.utils.LocalAppPreferences
import com.dar_hav_projects.messenger.view_models.AccountViewModel
import com.dar_hav_projects.messenger.view_models.MessagesViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun AccountScreen(
    viewModel: AccountViewModel,
    onPinEnabledChanged: (Boolean) -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val coroutineScope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val localPreferences = remember { LocalAppPreferences(context) }

    var accountData by remember { mutableStateOf<UserData?>(null) }
    var isLoading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var pinEnabled by remember { mutableStateOf(localPreferences.hasPin()) }
    var pinDialog by remember { mutableStateOf(false) }
    var disablePinDialog by remember { mutableStateOf(false) }
    var pin by remember { mutableStateOf("") }
    var confirmPin by remember { mutableStateOf("") }
    var currentPin by remember { mutableStateOf("") }

    viewModel.accountData.observe(lifecycleOwner, Observer { accountData = it })
    viewModel.isLoading.observe(lifecycleOwner, Observer { isLoading = it == true })
    viewModel.error.observe(lifecycleOwner, Observer { error = it })

    LaunchedEffect(Unit) { viewModel.fetchAccountData() }

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = { TopAppBarWithTitle("Account") {} }
    ) { paddingValues ->
        Column(
            modifier = Modifier.fillMaxSize().padding(paddingValues)
                .padding(vertical = 24.dp, horizontal = 24.dp).verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.Start
        ) {
            when {
                isLoading -> CircularProgressIndicator()
                error != null -> {
                    Text(error.orEmpty(), style = body1, color = MaterialTheme.colorScheme.error)
                    TextButton(onClick = viewModel::fetchAccountData) { Text("Retry") }
                }
                accountData != null -> accountData?.let { profile ->
                    AsyncImage(
                        model = profile.url,
                        contentDescription = "Avatar",
                        modifier = Modifier.size(90.dp).clip(CircleShape),
                        placeholder = painterResource(R.drawable.ic_contacts),
                        contentScale = ContentScale.Crop
                    )
                    Spacer(Modifier.height(12.dp))
                    Text("${profile.name} ${profile.surname}", style = body1)
                    Text("Nickname: ${profile.nickname}", style = body1)
                }
            }

            Spacer(Modifier.height(28.dp))
            Text("Local privacy and data", style = MaterialTheme.typography.titleLarge)
            Spacer(Modifier.height(8.dp))

            Text("Lock the app with a PIN. It locks when the app goes to the background.")
            if (pinEnabled) {
                Text("App lock is on.")
                TextButton(onClick = { currentPin = ""; disablePinDialog = true }) { Text("Turn off app lock") }
            } else {
                TextButton(onClick = { pin = ""; confirmPin = ""; pinDialog = true }) { Text("Set app PIN") }
            }

            Spacer(Modifier.height(12.dp))
            Text("Temporary chats are kept in memory only. Ending a session clears its messages, draft and keys. Export and persistent history are disabled.")
            TextButton(onClick = {
                coroutineScope.launch {
                    withContext(Dispatchers.IO) {
                        (context.applicationContext as com.dar_hav_projects.messenger.MessengerApp)
                            .messagesDao.clearLegacyHistory()
                    }
                    snackbar.showSnackbar("Local history from previous versions was deleted.")
                }
            }) { Text("Delete local history from previous versions") }
        }
    }

    if (pinDialog) {
        AlertDialog(
            onDismissRequest = { pinDialog = false },
            title = { SecureDialogWindow(); Text("Set app PIN") },
            text = {
                Column {
                    TextField(pin, { pin = it.filter(Char::isDigit).take(12) }, label = { Text("PIN (6–12 digits)") },
                        visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword))
                    TextField(confirmPin, { confirmPin = it.filter(Char::isDigit).take(12) }, label = { Text("Confirm PIN") },
                        visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword))
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    if (pin.length in 6..12 && pin == confirmPin) {
                        pinDialog = false
                        val pinToStore = pin.toCharArray()
                        coroutineScope.launch(Dispatchers.IO) {
                            localPreferences.setPin(pinToStore)
                            withContext(Dispatchers.Main) {
                                pinEnabled = true
                                onPinEnabledChanged(true)
                                pin = ""
                                confirmPin = ""
                            }
                        }
                    } else {
                        coroutineScope.launch { snackbar.showSnackbar("PINs must match and contain 6–12 digits.") }
                    }
                }) { Text("Enable") }
            },
            dismissButton = { TextButton(onClick = { pinDialog = false }) { Text("Cancel") } }
        )
    }

    if (disablePinDialog) {
        AlertDialog(
            onDismissRequest = { disablePinDialog = false },
            title = { SecureDialogWindow(); Text("Turn off app lock") },
            text = {
                TextField(currentPin, { currentPin = it.filter(Char::isDigit).take(12) }, label = { Text("Current PIN") },
                    visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword))
            },
            confirmButton = {
                TextButton(onClick = {
                    val pinToCheck = currentPin.toCharArray()
                    coroutineScope.launch(Dispatchers.IO) {
                        val verified = localPreferences.verifyPin(pinToCheck)
                        withContext(Dispatchers.Main) {
                            if (verified) {
                                localPreferences.removePin()
                                pinEnabled = false
                                onPinEnabledChanged(false)
                                disablePinDialog = false
                                currentPin = ""
                            } else {
                                snackbar.showSnackbar("Incorrect PIN.")
                            }
                        }
                    }
                }) { Text("Turn off") }
            },
            dismissButton = { TextButton(onClick = { disablePinDialog = false }) { Text("Cancel") } }
        )
    }

}
