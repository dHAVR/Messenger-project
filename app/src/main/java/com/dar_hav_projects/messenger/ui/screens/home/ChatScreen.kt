package com.dar_hav_projects.messenger.ui.screens.home

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.dar_hav_projects.messenger.session.SessionPhase
import com.dar_hav_projects.messenger.session.SessionRiskState
import com.dar_hav_projects.messenger.session.SessionSignalLevel
import com.dar_hav_projects.messenger.session.SessionSignalSource
import com.dar_hav_projects.messenger.ui.small_composables.TopAppBarWithBackAction
import com.dar_hav_projects.messenger.view_models.MessagesViewModel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(chatID: String, messagesViewModel: MessagesViewModel, onBack: () -> Unit) {
    val state by messagesViewModel.state.collectAsState()
    val list = rememberLazyListState()
    var peerCode by remember(chatID) { mutableStateOf("") }
    var manualCodeEntry by remember(chatID) { mutableStateOf(false) }
    var scanQr by remember(chatID) { mutableStateOf(false) }
    var qrFeedback by remember(chatID) { mutableStateOf("") }
    val snackbarHostState = remember { SnackbarHostState() }
    val leave = { messagesViewModel.end(); peerCode = ""; onBack() }
    BackHandler(onBack = leave)
    DisposableEffect(chatID) {
        val token = messagesViewModel.open(chatID)
        onDispose { messagesViewModel.release(token) }
    }
    LaunchedEffect(state.phase) {
        if (state.phase != SessionPhase.VERIFYING) {
            peerCode = ""
            manualCodeEntry = false
        }
    }
    LaunchedEffect(state.messages.size) {
        if (state.messages.isNotEmpty()) list.scrollToItem(state.messages.lastIndex)
    }
    LaunchedEffect(state.riskState, state.notice) {
        if (state.riskState == SessionRiskState.WARNING ||
            state.riskState == SessionRiskState.SUSPICIOUS ||
            state.riskState == SessionRiskState.DANGEROUS) {
            snackbarHostState.showSnackbar(state.notice, withDismissAction = true)
        }
    }
    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = { TopAppBarWithBackAction("Temporary chat", leave) },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).padding(16.dp).imePadding()) {
            Text(
                state.notice,
                style = MaterialTheme.typography.bodyMedium,
                color = when (state.riskState) {
                    SessionRiskState.WARNING -> MaterialTheme.colorScheme.tertiary
                    SessionRiskState.SUSPICIOUS,
                    SessionRiskState.DANGEROUS -> MaterialTheme.colorScheme.error
                    SessionRiskState.NORMAL -> MaterialTheme.colorScheme.onSurface
                },
            )
            if (state.phase != SessionPhase.CLOSED ||
                state.signalStates.values.any { it != SessionSignalLevel.UNKNOWN }) {
                var showChecks by remember(chatID) { mutableStateOf(false) }
                TextButton(onClick = { showChecks = !showChecks }) {
                    Text(if (showChecks) "Hide security checks" else "Show security checks")
                }
                if (showChecks) {
                    Column(Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
                        SessionSignalSource.values().forEach { source ->
                            val level = state.signalStates[source] ?: SessionSignalLevel.UNKNOWN
                            Text("${source.displayName}: ${level.displayName()}",
                                style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            if (state.phase == SessionPhase.VERIFYING || state.phase == SessionPhase.WAITING) {
                Text("Session QR code", style = MaterialTheme.typography.titleMedium)
                if (state.verificationQrPayload.isNotEmpty()) {
                    SessionQrCode(
                        payload = state.verificationQrPayload,
                        modifier = Modifier.size(220.dp).align(Alignment.CenterHorizontally),
                    )
                }
                if (!state.locallyVerified) {
                    Text("Both of you should scan the code shown on the other phone.")
                    Button(
                        onClick = { qrFeedback = ""; scanQr = true },
                        enabled = state.riskState != SessionRiskState.SUSPICIOUS,
                    ) { Text("Scan partner's QR") }
                    if (qrFeedback.isNotEmpty()) Text(qrFeedback, color = MaterialTheme.colorScheme.error)
                    TextButton(onClick = { manualCodeEntry = !manualCodeEntry }) {
                        Text(if (manualCodeEntry) "Hide manual entry" else "Enter code manually")
                    }
                    if (manualCodeEntry) {
                        Text("Session code", style = MaterialTheme.typography.titleMedium)
                        Text(state.safetyCode, fontFamily = FontFamily.Monospace)
                        OutlinedTextField(
                            value = peerCode,
                            onValueChange = { value -> peerCode = value.filter { it.isDigit() || it.lowercaseChar() in 'a'..'f' || it.isWhitespace() }.take(100) },
                            label = { Text("Partner's complete code") },
                            modifier = Modifier.fillMaxWidth(),
                            keyboardOptions = KeyboardOptions(autoCorrect = false),
                        )
                        Button(onClick = { messagesViewModel.verify(peerCode) },
                            enabled = peerCode.filterNot(Char::isWhitespace).length == 64 &&
                                state.riskState != SessionRiskState.SUSPICIOUS) { Text("Verify manually") }
                    }
                } else {
                    Text("Your code is verified. Keep this QR visible for your partner to scan.")
                }
            }
            when (state.phase) {
                SessionPhase.INVITED -> Button(
                    onClick = messagesViewModel::accept,
                    enabled = state.riskState != SessionRiskState.SUSPICIOUS,
                ) { Text("Accept invitation") }
                SessionPhase.CLOSED -> Button(onClick = { messagesViewModel.open(chatID) }) { Text("Start a new session") }
                else -> Unit
            }
            if (state.phase == SessionPhase.ACTIVE) {
                LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = list) {
                    items(state.messages, key = { it.id }) { message ->
                        Row(Modifier.fillMaxWidth().padding(vertical = 4.dp),
                            horizontalArrangement = if (message.outgoing) Arrangement.End else Arrangement.Start) {
                            Card(Modifier.widthIn(max = 300.dp)) {
                                Text(message.text, Modifier.padding(12.dp))
                            }
                        }
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = state.draft,
                        onValueChange = messagesViewModel::editDraft,
                        enabled = !state.sending,
                        modifier = Modifier.weight(1f),
                        placeholder = { Text("Message") },
                        keyboardOptions = KeyboardOptions(autoCorrect = false, keyboardType = KeyboardType.Text),
                    )
                    TextButton(onClick = messagesViewModel::send,
                        enabled = state.draft.isNotBlank() && !state.sending) { Text("Send") }
                }
            } else Spacer(Modifier.weight(1f))
            if (state.phase != SessionPhase.CLOSED) {
                TextButton(onClick = messagesViewModel::end) { Text("End session and clear messages") }
            }
        }
    }
    if (scanQr) {
        SessionQrScanner(
            onResult = { value ->
                if (messagesViewModel.verifyQr(value)) {
                    qrFeedback = "QR matches this session. Waiting for your partner's verification."
                    scanQr = false
                } else {
                    qrFeedback = "This QR does not match the current session. Ask your partner to show the code from this chat."
                    scanQr = false
                }
            },
            onDismiss = { scanQr = false },
        )
    }
}

private fun SessionSignalLevel.displayName(): String = when (this) {
    SessionSignalLevel.NORMAL -> "Normal"
    SessionSignalLevel.SUSPICIOUS -> "Suspicious"
    SessionSignalLevel.CRITICAL -> "Critical"
    SessionSignalLevel.UNKNOWN -> "Unavailable / no recent signal"
}
