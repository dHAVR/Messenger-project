package com.dar_hav_projects.messenger.session

import android.os.SystemClock
import com.google.crypto.tink.subtle.Base64
import androidx.annotation.MainThread
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID

@MainThread
class SessionController(
    private val transport: SessionTransport,
    private val deviceSignalSource: AndroidSessionSignalSource? = null,
    private val integrityAttestor: SessionIntegrityAttestor? = null,
    private val clock: () -> Long = SystemClock::elapsedRealtime,
) {
    private val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _state = MutableStateFlow(SessionUiState())
    val state = _state.asStateFlow()
    private var current: Runtime? = null
    private val random = SecureRandom()
    private val retainedSignals = mutableMapOf<SessionSignalSource, SessionSignal>()

    private inner class Runtime(val chatId: String, val scope: CoroutineScope, val uid: String, time: Long) {
        val token = UUID.randomUUID().toString()
        val commands = Channel<suspend () -> Unit>(32)
        val memory = SessionMemory()
        val safety = SessionSafetyMonitor(clock)
        var descriptor: SessionDescriptor? = null
        var crypto: NoiseSession? = null
        var started = time
        var expires = started + SessionPolicy.LIFETIME_MS
        var interaction = started
        var idleWarning = false
        var lastActivitySignalAt = time
        var lastPong: Long? = null
        val challenges = mutableMapOf<String, Long>()
        var localVerified = false
        var peerVerified = false
        var peerPaused = false
        var outgoing = 0L
        var incoming = 0L
        var pendingSequenceGap: Pair<Long, Long>? = null
        var sequenceGapJob: Job? = null
        var accepting = false
        var verifying = false
        var receiving = false
        var sending = false
        var terminal = false
        var lastAttestationAt: Long? = null
        var attestationJob: Job? = null
        var attestationPending = false
        var admissionReady = integrityAttestor?.requiresAdmission != true
        val integrityRecoverySources = mutableSetOf<SessionSignalSource>()
    }

    fun open(chatId: String): String? {
        end("The previous session was closed.")
        val uid = try { transport.uid } catch (_: Exception) {
            _state.value = SessionUiState(notice = "Sign in with a verified account first.")
            return null
        }
        val scope = CoroutineScope(SupervisorJob(applicationScope.coroutineContext[Job]) + Dispatchers.Main.immediate)
        val runtime = Runtime(chatId, scope, uid, now())
        current = runtime
        _state.value = SessionUiState(
            phase = SessionPhase.PREPARING,
            chatId = chatId,
            signalStates = runtime.safety.snapshot(),
            notice = "Opening a temporary session…",
        )
        processSignal(runtime, SessionSignal(SessionSignalSource.ACTIVITY, SessionSignalLevel.NORMAL, now(), 1f))
        retainedSignals.values.toList().forEach { processSignal(runtime, it) }

        scope.launch {
            try {
                for (command in runtime.commands) {
                    if (current !== runtime || runtime.terminal) break
                    command()
                }
            } catch (_: TimeoutCancellationException) {
                if (current === runtime) end("The network operation timed out. Start a new session.")
            } catch (exception: CancellationException) { throw exception }
            catch (_: Exception) {
                if (current === runtime) end("The session could not continue. Check your connection and start a new session.")
            }
        }
        submit(runtime) {
            val descriptor = network { transport.acquire(chatId) }
            runtime.descriptor = descriptor
            check(descriptor.peer(uid) != uid)
            val remaining = (descriptor.expiresAt - System.currentTimeMillis())
                .coerceIn(0, SessionPolicy.LIFETIME_MS)
            check(remaining > 0)
            runtime.expires = now() + remaining
            runtime.crypto = NoiseSession(descriptor, descriptor.initiatorId == uid)
            if (integrityAttestor?.requiresAdmission == true) {
                val signals = withTimeout(45_000) { integrityAttestor.attest(descriptor) }
                signals.forEach { processSignal(runtime, it) }
                if (current !== runtime) return@submit
                if (signals.none { it.source == SessionSignalSource.PLAY_APP_INTEGRITY &&
                        it.level == SessionSignalLevel.NORMAL }) {
                    end("App verification is required. Use the recognized release from Google Play and try again.")
                    return@submit
                }
                runtime.lastAttestationAt = now()
                runtime.admissionReady = true
            }
            _state.value = _state.value.copy(
                phase = if (descriptor.initiatorId == uid) SessionPhase.WAITING else SessionPhase.INVITED,
                notice = if (descriptor.initiatorId == uid) "Waiting for the other participant to accept."
                    else "Accept this invitation to open a temporary session.",
            )
            observe(runtime, descriptor)
            val attestor = integrityAttestor
            if (attestor == null) {
                val observedAt = now()
                processSignal(runtime, SessionSignal(
                    SessionSignalSource.PLAY_APP_INTEGRITY, SessionSignalLevel.UNKNOWN, observedAt, 0f,
                ))
                processSignal(runtime, SessionSignal(
                    SessionSignalSource.PLAY_DEVICE_INTEGRITY, SessionSignalLevel.UNKNOWN, observedAt, 0f,
                ))
                processSignal(runtime, SessionSignal(
                    SessionSignalSource.PLAY_CAPTURE_RISK, SessionSignalLevel.UNKNOWN, observedAt, 0f,
                ))
                processSignal(runtime, SessionSignal(
                    SessionSignalSource.PLAY_OVERLAY_RISK, SessionSignalLevel.UNKNOWN, observedAt, 0f,
                ))
            } else if (!attestor.requiresAdmission) {
                requestAttestation(runtime, descriptor, attestor)
            }
        }
        scope.launch {
            while (current === runtime) {
                delay(1_000)
                val time = now()
                val attestor = integrityAttestor
                val descriptor = runtime.descriptor
                val sinceAttestation = time - (runtime.lastAttestationAt ?: time)
                if (attestor != null && descriptor != null && runtime.lastAttestationAt != null &&
                    (sinceAttestation >= 60_000 ||
                        ((runtime.attestationPending || runtime.integrityRecoverySources.isNotEmpty()) &&
                            sinceAttestation >= SessionPolicy.INTEGRITY_RECHECK_COOLDOWN_MS))) {
                    requestAttestation(runtime, descriptor, attestor)
                }
                if (time >= runtime.expires) { end("The session expired."); break }
                if (!runtime.localVerified && time - runtime.started > SessionPolicy.PREPARATION_MS) {
                    end("Session confirmation timed out."); break
                }
                if (time - runtime.interaction >= SessionPolicy.IDLE_MS) {
                    end("The session ended because of inactivity."); break
                }
                val idleNow = time - runtime.interaction >= SessionPolicy.IDLE_WARNING_MS
                if (idleNow != runtime.idleWarning ||
                    (idleNow && time - runtime.lastActivitySignalAt >= SessionPolicy.SIGNAL_SAMPLE_MS)) {
                    runtime.idleWarning = idleNow
                    runtime.lastActivitySignalAt = time
                    reportSignal(SessionSignal(
                        SessionSignalSource.ACTIVITY,
                        if (idleNow) SessionSignalLevel.SUSPICIOUS else SessionSignalLevel.NORMAL,
                        time,
                        1f,
                    ))
                }
                val lastPong = runtime.lastPong
                if (runtime.localVerified && runtime.peerVerified &&
                    time - (lastPong ?: runtime.started) >= SessionPolicy.DISCONNECT_MS) {
                    end("The other participant is no longer reachable."); break
                }
                refreshPhase(runtime)
                if (runtime.localVerified && runtime.crypto?.complete == true) {
                    runtime.commands.trySend {
                        val oldest = now() - SessionPolicy.PAUSE_MS
                        runtime.challenges.entries.removeAll { it.value < oldest }
                        val latest = runtime.challenges.values.maxOrNull() ?: 0L
                        if (now() - latest >= SessionPolicy.PING_MS) ping(runtime)
                    }
                }
            }
        }
        deviceSignalSource?.let { source ->
            scope.launch {
                while (current === runtime) {
                    val signals = runCatching { withContext(Dispatchers.IO) { source.sample() } }
                        .getOrElse {
                            val observedAt = now()
                            listOf(
                                SessionSignal(SessionSignalSource.APP_SIGNATURE, SessionSignalLevel.UNKNOWN, observedAt, 0f),
                                SessionSignal(SessionSignalSource.APP_INSTALL_SOURCE, SessionSignalLevel.UNKNOWN, observedAt, 0f),
                                SessionSignal(SessionSignalSource.APP_DEBUGGABLE, SessionSignalLevel.UNKNOWN, observedAt, 0f),
                                SessionSignal(SessionSignalSource.DEBUGGER, SessionSignalLevel.UNKNOWN, observedAt, 0f),
                                SessionSignal(SessionSignalSource.TRACER_PID, SessionSignalLevel.UNKNOWN, observedAt, 0f),
                                SessionSignal(SessionSignalSource.HOOK_LIBRARY, SessionSignalLevel.UNKNOWN, observedAt, 0f),
                                SessionSignal(SessionSignalSource.HOOK_FRAMEWORK_MARKER, SessionSignalLevel.UNKNOWN, observedAt, 0f),
                                SessionSignal(SessionSignalSource.ROOT_MARKER, SessionSignalLevel.UNKNOWN, observedAt, 0f),
                                SessionSignal(SessionSignalSource.TEST_BUILD_KEYS, SessionSignalLevel.UNKNOWN, observedAt, 0f),
                            )
                        }
                    signals.forEach { reportSignal(it) }
                    delay(SessionPolicy.SIGNAL_SAMPLE_MS)
                }
            }
        }
        return runtime.token
    }

    private fun observe(runtime: Runtime, descriptor: SessionDescriptor) {
        runtime.scope.launch {
            try {
                transport.observe(descriptor).conflate().collect { observed ->
                    if (observed == null || observed.sessionId != descriptor.sessionId || observed.status == "closed") {
                        if (current === runtime) end("The session was closed.")
                    } else {
                        if (observed.copy(status = descriptor.status) != descriptor) {
                            processSignal(runtime, SessionSignal(
                                SessionSignalSource.PEER_METADATA, SessionSignalLevel.CRITICAL, now(), 1f,
                            ))
                            return@collect
                        }
                        processSignal(runtime, SessionSignal(
                            SessionSignalSource.PEER_METADATA, SessionSignalLevel.NORMAL, now(), 1f,
                        ))
                        if (observed.status == "negotiating") submit(runtime) {
                            if (!runtime.receiving) {
                                runtime.receiving = true
                                observePackets(runtime, descriptor)
                            }
                            advanceHandshake(runtime)
                        }
                    }
                }
            } catch (exception: CancellationException) { throw exception }
            catch (_: Exception) { if (current === runtime) end("Session monitoring was interrupted.") }
        }
    }

    private fun observePackets(runtime: Runtime, descriptor: SessionDescriptor) {
        runtime.scope.launch {
            try {
                transport.packets(descriptor).conflate().collect { packets ->
                    submit(runtime) { receive(runtime, packets) }
                }
            } catch (exception: CancellationException) { throw exception }
            catch (_: Exception) { if (current === runtime) end("Message delivery was interrupted.") }
        }
    }

    fun accept() {
        val runtime = current ?: return
        if (_state.value.phase != SessionPhase.INVITED || runtime.accepting ||
            runtime.safety.evaluate() == SessionRiskState.SUSPICIOUS ||
            runtime.integrityRecoverySources.isNotEmpty()) return
        runtime.accepting = true
        submit(runtime) {
            network { transport.accept(checkNotNull(runtime.descriptor)) }
            _state.value = _state.value.copy(phase = SessionPhase.PREPARING, notice = "Establishing encrypted communication…")
        }
    }

    fun verifySafetyCode(peerCode: String) {
        val runtime = current ?: return
        if (runtime.safety.evaluate() == SessionRiskState.SUSPICIOUS ||
            runtime.integrityRecoverySources.isNotEmpty()) return
        val expected = runtime.crypto?.safetyCode.orEmpty().replace(" ", "")
        val supplied = peerCode.filterNot(Char::isWhitespace).lowercase()
        if (expected.length != 64 || !MessageDigest.isEqual(expected.toByteArray(), supplied.toByteArray())) {
            reportSignal(SessionSignal(SessionSignalSource.QR_MISMATCH, SessionSignalLevel.SUSPICIOUS, now(), 0.9f))
            _state.value = _state.value.copy(notice = "The full session codes must match. Do not continue if they differ.")
            return
        }
        if (runtime.localVerified || runtime.verifying) return
        runtime.verifying = true
        submit(runtime) {
            runtime.localVerified = true
            runtime.interaction = now()
            runtime.started = now()
            processSignal(runtime, SessionSignal(SessionSignalSource.QR_MISMATCH, SessionSignalLevel.NORMAL, now(), 1f))
            sendFrame(runtime, READY, ByteArray(0))
            ping(runtime)
            refreshPhase(runtime)
        }
    }

    fun verifySafetyQr(payload: String): Boolean {
        val runtime = current ?: return false
        if (runtime.safety.evaluate() == SessionRiskState.SUSPICIOUS ||
            runtime.integrityRecoverySources.isNotEmpty()) return false
        val descriptor = runtime.descriptor ?: return false
        val decoded = SessionVerificationQr.decode(payload) ?: run {
            reportSignal(SessionSignal(SessionSignalSource.QR_MISMATCH, SessionSignalLevel.SUSPICIOUS, now(), .9f))
            return false
        }
        if (decoded.first != descriptor.sessionId) {
            reportSignal(SessionSignal(SessionSignalSource.QR_MISMATCH, SessionSignalLevel.SUSPICIOUS, now(), .9f))
            return false
        }
        val expected = runtime.crypto?.safetyCode.orEmpty().filterNot(Char::isWhitespace).lowercase()
        if (expected.length != 64 || !MessageDigest.isEqual(expected.toByteArray(), decoded.second.toByteArray())) {
            reportSignal(SessionSignal(SessionSignalSource.QR_MISMATCH, SessionSignalLevel.SUSPICIOUS, now(), 0.9f))
            return false
        }
        verifySafetyCode(decoded.second)
        return true
    }

    fun interact() {
        val runtime = current ?: return
        runtime.interaction = now()
        if (runtime.idleWarning) {
            runtime.idleWarning = false
            reportSignal(SessionSignal(SessionSignalSource.ACTIVITY, SessionSignalLevel.NORMAL, now(), 1f))
        }
    }

    @MainThread
    fun reportSignal(signal: SessionSignal) {
        if (signal.source.retainedOutsideSession) retainedSignals[signal.source] = signal
        val runtime = current ?: return
        processSignal(runtime, signal)
        if (runtime.admissionReady && signal.level == SessionSignalLevel.SUSPICIOUS && signal.source.triggersAttestation) {
            val descriptor = runtime.descriptor ?: return
            val attestor = integrityAttestor ?: return
            val lastRequested = runtime.lastAttestationAt
            runtime.attestationPending = true
            if (lastRequested == null || now() - lastRequested >= SessionPolicy.INTEGRITY_RECHECK_COOLDOWN_MS) {
                requestAttestation(runtime, descriptor, attestor)
            }
        }
    }

    private fun requestAttestation(
        runtime: Runtime,
        descriptor: SessionDescriptor,
        attestor: SessionIntegrityAttestor,
    ) {
        if (current !== runtime || runtime.terminal || runtime.attestationJob?.isActive == true) return
        runtime.attestationPending = false
        runtime.lastAttestationAt = now()
        runtime.attestationJob = runtime.scope.launch {
            val signals = try {
                withTimeout(45_000) { attestor.attest(descriptor) }
            } catch (_: TimeoutCancellationException) {
                emptyList()
            } catch (exception: CancellationException) {
                throw exception
            } catch (_: Exception) {
                val observedAt = now()
                listOf(
                    SessionSignal(SessionSignalSource.PLAY_APP_INTEGRITY, SessionSignalLevel.UNKNOWN, observedAt, 0f),
                    SessionSignal(SessionSignalSource.PLAY_DEVICE_INTEGRITY, SessionSignalLevel.UNKNOWN, observedAt, 0f),
                    SessionSignal(SessionSignalSource.PLAY_CAPTURE_RISK, SessionSignalLevel.UNKNOWN, observedAt, 0f),
                    SessionSignal(SessionSignalSource.PLAY_OVERLAY_RISK, SessionSignalLevel.UNKNOWN, observedAt, 0f),
                )
            }
            if (current !== runtime || runtime.terminal) return@launch
            signals.forEach { processSignal(runtime, it) }
            if (attestor.requiresAdmission && signals.none {
                    it.source == SessionSignalSource.PLAY_APP_INTEGRITY && it.level == SessionSignalLevel.NORMAL }) {
                end("App verification could not be renewed. Start a new session.")
            }
        }
    }

    private fun processSignal(runtime: Runtime, signal: SessionSignal) {
        if (current !== runtime || runtime.terminal) return
        val previousRisk = _state.value.riskState
        val observedRisk = runtime.safety.update(signal)
        if (signal.level == SessionSignalLevel.NORMAL) {
            runtime.integrityRecoverySources.remove(signal.source)
        }
        if (observedRisk == SessionRiskState.SUSPICIOUS) {
            runtime.safety.warnings().values
                .filter { it.size >= 2 }
                .flatten()
                .filterTo(runtime.integrityRecoverySources) { it.isPlayIntegritySource() }
            if (signal.source == SessionSignalSource.PLAY_CAPTURE_RISK &&
                signal.level == SessionSignalLevel.SUSPICIOUS) {
                runtime.integrityRecoverySources += signal.source
            }
        }
        val risk = if (observedRisk == SessionRiskState.DANGEROUS) {
            observedRisk
        } else if (runtime.integrityRecoverySources.isNotEmpty()) {
            SessionRiskState.SUSPICIOUS
        } else {
            observedRisk
        }
        _state.value = _state.value.copy(
            riskState = risk,
            signalStates = runtime.safety.snapshot(),
            attackWarnings = runtime.safety.warnings().keys,
        )
        when (risk) {
            SessionRiskState.DANGEROUS -> {
                end("Session ended because a security check failed.")
                _state.value = _state.value.copy(riskState = SessionRiskState.DANGEROUS)
            }
            SessionRiskState.SUSPICIOUS -> {
                _state.value = _state.value.copy(
                    phase = if (_state.value.phase == SessionPhase.ACTIVE) SessionPhase.PAUSED else _state.value.phase,
                    riskState = risk,
                    notice = fusionNotice(runtime, "A security risk was detected. Message exchange is paused."),
                )
                if (previousRisk != SessionRiskState.SUSPICIOUS && canSignalPeer(runtime)) {
                    submit(runtime) { sendFrame(runtime, SAFETY_PAUSE, ByteArray(0)) }
                }
            }
            SessionRiskState.WARNING -> {
                _state.value = _state.value.copy(
                    riskState = risk,
                    notice = fusionNotice(runtime, "Security warning: one observation needs attention."),
                )
                if (previousRisk == SessionRiskState.SUSPICIOUS && canSignalPeer(runtime)) {
                    submit(runtime) { sendFrame(runtime, SAFETY_RESUME, ByteArray(0)) }
                    refreshPhase(runtime, publishPeerSignal = false)
                }
            }
            SessionRiskState.NORMAL -> {
                if (previousRisk == SessionRiskState.SUSPICIOUS && canSignalPeer(runtime)) {
                    submit(runtime) { sendFrame(runtime, SAFETY_RESUME, ByteArray(0)) }
                }
                if (previousRisk != SessionRiskState.NORMAL) refreshPhase(runtime, publishPeerSignal = false)
            }
        }
    }

    private fun fusionNotice(runtime: Runtime, fallback: String): String {
        val details = runtime.safety.warnings().entries.joinToString("; ") { (scenario, sources) ->
            "${scenario.displayName}: ${sources.joinToString { it.displayName }}"
        }
        val waitingForIntegrity = runtime.integrityRecoverySources.takeIf { it.isNotEmpty() }
            ?.joinToString { it.displayName }
            ?.let { " A fresh positive integrity verdict is required for: $it." }
            .orEmpty()
        return (if (details.isBlank()) fallback else "$fallback $details") + waitingForIntegrity
    }

    fun editDraft(text: String) {
        val runtime = current ?: return
        if (!canExchange(runtime) || runtime.sending) return
        runtime.interaction = now()
        runtime.memory.updateDraft(text)
        _state.value = _state.value.copy(draft = runtime.memory.draftText())
    }

    fun sendDraft() {
        val runtime = current ?: return
        if (!canExchange(runtime) || runtime.sending) return
        runtime.sending = true
        runtime.interaction = now()
        _state.value = _state.value.copy(sending = true)
        submit(runtime) {
            if (!canExchange(runtime)) {
                runtime.sending = false
                if (current === runtime) _state.value = _state.value.copy(sending = false)
                return@submit
            }
            val bytes = runtime.memory.draftBytes()
            try {
                if (bytes.isNotEmpty()) {
                    sendFrame(runtime, TEXT, bytes)
                    val messages = runtime.memory.append(true, bytes)
                    runtime.memory.clearDraft()
                    _state.value = _state.value.copy(messages = messages, draft = "")
                }
            } finally {
                bytes.fill(0)
                runtime.sending = false
                if (current === runtime) _state.value = _state.value.copy(sending = false)
            }
        }
    }

    private suspend fun advanceHandshake(runtime: Runtime) {
        val crypto = checkNotNull(runtime.crypto)
        if (crypto.mustWrite) {
            val bytes = crypto.writeHandshake()
            try { sendPacket(runtime, "handshake", bytes) } finally { bytes.fill(0) }
        }
        if (crypto.complete) {
            processSignal(runtime, SessionSignal(SessionSignalSource.HANDSHAKE_AUTH, SessionSignalLevel.NORMAL, now(), 1f))
        }
        if (crypto.complete && !runtime.localVerified) {
            _state.value = _state.value.copy(phase = SessionPhase.VERIFYING, safetyCode = crypto.safetyCode,
                verificationQrPayload = SessionVerificationQr.encode(
                    checkNotNull(runtime.descriptor).sessionId,
                    crypto.safetyCode,
                ),
                notice = "Compare the complete code with your partner through an independent trusted channel.")
        }
    }

    private suspend fun receive(runtime: Runtime, packets: List<SessionPacket>) {
        val descriptor = checkNotNull(runtime.descriptor)
        for (packet in packets.sortedBy { it.sequence }) {
            if (packet.sessionId != descriptor.sessionId || packet.senderId != descriptor.peer(runtime.uid)) {
                processSignal(runtime, SessionSignal(
                    SessionSignalSource.PEER_METADATA, SessionSignalLevel.CRITICAL, now(), 1f,
                ))
                return
            }
            if (packet.sequence !in 0 until SessionPolicy.MAX_PACKETS) {
                processSignal(runtime, SessionSignal(
                    SessionSignalSource.PACKET_SEQUENCE, SessionSignalLevel.SUSPICIOUS, now(), .9f,
                ))
                network { transport.acknowledge(descriptor, packet) }
                continue
            }
            if (packet.content.length > SessionPolicy.MAX_ENVELOPE_CHARS) {
                processSignal(runtime, SessionSignal(
                    SessionSignalSource.PACKET_CONTEXT, SessionSignalLevel.CRITICAL, now(), 1f,
                ))
                return
            }
            if (packet.sequence < runtime.incoming) {
                continue
            }
            if (packet.sequence != runtime.incoming) {
                trackSequenceGap(runtime, packet.sequence)
                break
            }
            clearSequenceGap(runtime)
            processSignal(runtime, SessionSignal(SessionSignalSource.PACKET_SEQUENCE, SessionSignalLevel.NORMAL, now(), 1f))
            val crypto = checkNotNull(runtime.crypto)
            val bytes = try { Base64.decode(packet.content, Base64.NO_WRAP) }
            catch (_: IllegalArgumentException) {
                processSignal(runtime, SessionSignal(
                    SessionSignalSource.PACKET_CONTEXT, SessionSignalLevel.CRITICAL, now(), 1f,
                ))
                return
            }
            try {
                if (!crypto.complete) {
                    if (packet.kind != "handshake") {
                        processSignal(runtime, SessionSignal(
                            SessionSignalSource.PACKET_CONTEXT, SessionSignalLevel.CRITICAL, now(), 1f,
                        ))
                        return
                    }
                    try { crypto.readHandshake(bytes) }
                    catch (_: Exception) {
                        processSignal(runtime, SessionSignal(SessionSignalSource.HANDSHAKE_AUTH, SessionSignalLevel.CRITICAL, now(), 1f))
                        return
                    }
                    processSignal(runtime, SessionSignal(SessionSignalSource.PACKET_CONTEXT, SessionSignalLevel.NORMAL, now(), 1f))
                    runtime.incoming++
                    advanceHandshake(runtime)
                } else {
                    if (packet.kind != "transport") {
                        processSignal(runtime, SessionSignal(
                            SessionSignalSource.PACKET_CONTEXT, SessionSignalLevel.CRITICAL, now(), 1f,
                        ))
                        return
                    }
                    val plain = try { crypto.decrypt(packet.senderId, packet.sequence, bytes) }
                    catch (_: javax.crypto.BadPaddingException) {
                        processSignal(runtime, SessionSignal(
                            SessionSignalSource.AEAD_AUTH, SessionSignalLevel.CRITICAL, now(), 1f,
                        ))
                        return
                    }
                    try {
                        processSignal(runtime, SessionSignal(SessionSignalSource.AEAD_AUTH, SessionSignalLevel.NORMAL, now(), 1f))
                        var invalidContext = false
                        val handled = try { handleFrame(runtime, plain) }
                        catch (_: IllegalStateException) {
                            invalidContext = true
                            processSignal(runtime, SessionSignal(
                                SessionSignalSource.PACKET_CONTEXT, SessionSignalLevel.SUSPICIOUS, now(), .9f,
                            ))
                            true
                        } catch (_: IllegalArgumentException) {
                            invalidContext = true
                            processSignal(runtime, SessionSignal(
                                SessionSignalSource.PACKET_CONTEXT, SessionSignalLevel.SUSPICIOUS, now(), .9f,
                            ))
                            true
                        }
                        if (!handled) return
                        if (!invalidContext) {
                            processSignal(runtime, SessionSignal(
                                SessionSignalSource.PACKET_CONTEXT, SessionSignalLevel.NORMAL, now(), 1f,
                            ))
                        }
                        runtime.incoming++
                    } finally { plain.fill(0) }
                }
                network { transport.acknowledge(descriptor, packet) }
            } finally { bytes.fill(0) }
        }
    }

    private fun trackSequenceGap(runtime: Runtime, receivedSequence: Long) {
        val gap = runtime.incoming to receivedSequence
        if (runtime.pendingSequenceGap == gap) return
        runtime.sequenceGapJob?.cancel()
        runtime.pendingSequenceGap = gap
        runtime.sequenceGapJob = runtime.scope.launch {
            delay(SessionPolicy.SEQUENCE_GAP_GRACE_MS)
            if (current === runtime && runtime.pendingSequenceGap == gap &&
                runtime.incoming == gap.first) {
                processSignal(runtime, SessionSignal(
                    SessionSignalSource.PACKET_SEQUENCE,
                    SessionSignalLevel.SUSPICIOUS,
                    now(),
                    .9f,
                ))
            }
        }
    }

    private fun clearSequenceGap(runtime: Runtime) {
        if (runtime.pendingSequenceGap == null) return
        runtime.pendingSequenceGap = null
        runtime.sequenceGapJob?.cancel()
        runtime.sequenceGapJob = null
        processSignal(runtime, SessionSignal(
            SessionSignalSource.PACKET_SEQUENCE,
            SessionSignalLevel.NORMAL,
            now(),
            1f,
        ))
    }

    private suspend fun handleFrame(runtime: Runtime, frame: ByteArray): Boolean {
        check(frame.isNotEmpty())
        val payload = frame.copyOfRange(1, frame.size)
        try {
            when (frame[0]) {
                READY -> {
                    check(payload.isEmpty())
                    runtime.peerVerified = true
                    refreshPhase(runtime)
                }
                TEXT -> {
                    check(runtime.localVerified && runtime.peerVerified)
                    require(payload.size in 1..SessionPolicy.MAX_TEXT_BYTES)

                    if (safetyAllowsExchange(runtime)) {
                        _state.value = _state.value.copy(messages = runtime.memory.append(false, payload))
                    }
                }
                PING -> {
                    check(payload.size == 16)
                    sendFrame(runtime, PONG, payload)
                }
                PONG -> {
                    check(payload.size == 16)
                    val key = Base64.encodeToString(payload, Base64.NO_WRAP)
                    val issued = runtime.challenges.remove(key)
                    if (issued != null && now() - issued <= SessionPolicy.PAUSE_MS) {
                        runtime.lastPong = now()
                        refreshPhase(runtime)
                    }
                }
                CLOSE -> {
                    check(payload.isEmpty())
                    end("The other participant ended the session.")
                    return false
                }
                SAFETY_PAUSE -> {
                    check(payload.isEmpty())
                    runtime.peerPaused = true
                    _state.value = _state.value.copy(
                        phase = SessionPhase.PAUSED,
                        notice = "Your partner paused the session because of a security signal.",
                    )
                }
                SAFETY_RESUME -> {
                    check(payload.isEmpty())
                    runtime.peerPaused = false
                    refreshPhase(runtime)
                }
                else -> error("Unknown session frame")
            }
        } finally { payload.fill(0) }
        return true
    }

    private suspend fun ping(runtime: Runtime) {
        val token = ByteArray(16).also(random::nextBytes)
        try {
            runtime.challenges[Base64.encodeToString(token, Base64.NO_WRAP)] = now()
            sendFrame(runtime, PING, token)
        } finally { token.fill(0) }
    }

    private suspend fun sendFrame(runtime: Runtime, type: Byte, payload: ByteArray) {
        val plain = ByteArray(payload.size + 1)
        plain[0] = type
        payload.copyInto(plain, 1)
        val encrypted = try { checkNotNull(runtime.crypto).encrypt(runtime.uid, runtime.outgoing, plain) }
            finally { plain.fill(0) }
        try { sendPacket(runtime, "transport", encrypted) } finally { encrypted.fill(0) }
    }

    private suspend fun sendPacket(runtime: Runtime, kind: String, bytes: ByteArray) {
        check(current === runtime && !runtime.terminal && now() < runtime.expires)
        check(runtime.outgoing < SessionPolicy.MAX_PACKETS)
        val descriptor = checkNotNull(runtime.descriptor)
        val sequence = runtime.outgoing++
        val packet = packet(descriptor, runtime.uid, sequence, kind, bytes)
        network { transport.send(descriptor, packet) }
    }

    private fun refreshPhase(runtime: Runtime, publishPeerSignal: Boolean = true) {
        if (current !== runtime || runtime.crypto?.complete != true) return
        val previousRisk = _state.value.riskState
        val fresh = runtime.lastPong?.let { now() - it < SessionPolicy.PAUSE_MS } == true
        if (publishPeerSignal) processSignal(runtime, SessionSignal(
            SessionSignalSource.PEER_LIVENESS,
            when {
                fresh -> SessionSignalLevel.NORMAL
                runtime.lastPong != null -> SessionSignalLevel.SUSPICIOUS
                else -> SessionSignalLevel.UNKNOWN
            },
            now(),
            if (runtime.lastPong != null) 0.95f else 0f,
        ))
        if (current !== runtime) return
        val safetyState = if (runtime.integrityRecoverySources.isNotEmpty()) {
            SessionRiskState.SUSPICIOUS
        } else {
            runtime.safety.evaluate()
        }
        if (previousRisk == SessionRiskState.SUSPICIOUS &&
            safetyState != SessionRiskState.SUSPICIOUS && canSignalPeer(runtime)) {
            submit(runtime) { sendFrame(runtime, SAFETY_RESUME, ByteArray(0)) }
        }
        if (safetyState == SessionRiskState.SUSPICIOUS) {
            _state.value = _state.value.copy(
                phase = SessionPhase.PAUSED,
                riskState = SessionRiskState.SUSPICIOUS,
                signalStates = runtime.safety.snapshot(),
                attackWarnings = runtime.safety.warnings().keys,
                notice = fusionNotice(runtime, "A security risk was detected. Message exchange is paused."),
            )
            return
        }
        if (runtime.peerPaused) {
            _state.value = _state.value.copy(
                phase = SessionPhase.PAUSED,
                riskState = safetyState,
                signalStates = runtime.safety.snapshot(),
                attackWarnings = runtime.safety.warnings().keys,
                notice = "Your partner paused the session because of a security signal.",
            )
            return
        }
        val phase = when {
            !runtime.localVerified -> SessionPhase.VERIFYING
            !runtime.peerVerified -> SessionPhase.WAITING
            fresh -> SessionPhase.ACTIVE
            else -> SessionPhase.PAUSED
        }
        _state.value = _state.value.copy(phase = phase, locallyVerified = runtime.localVerified,
            peerVerified = runtime.peerVerified, riskState = safetyState,
            signalStates = runtime.safety.snapshot(), attackWarnings = runtime.safety.warnings().keys,
            notice = if (safetyState == SessionRiskState.WARNING) {
                fusionNotice(runtime, "Security warning: one observation needs attention.")
            } else when (phase) {
                SessionPhase.ACTIVE -> "Temporary session active. Messages disappear when it ends."
                SessionPhase.VERIFYING -> "Verify the complete session code through an independent trusted channel."
                SessionPhase.WAITING -> "Waiting for your partner to verify the session code."
                else -> "Waiting for a fresh response from the other participant."
            })
    }

    private fun safetyAllowsExchange(runtime: Runtime): Boolean = current === runtime && !runtime.terminal &&
        runtime.integrityRecoverySources.isEmpty() &&
        runtime.safety.evaluate() in setOf(SessionRiskState.NORMAL, SessionRiskState.WARNING) &&
        !runtime.peerPaused

    private fun canExchange(runtime: Runtime): Boolean = safetyAllowsExchange(runtime) &&
        runtime.localVerified && runtime.peerVerified && now() < runtime.expires &&
        now() - runtime.interaction < SessionPolicy.IDLE_MS &&
        runtime.lastPong?.let { now() - it < SessionPolicy.PAUSE_MS } == true

    fun end(reason: String = "The session ended. Its messages and keys were cleared.", expectedToken: String? = null) {
        val runtime = current ?: return
        if (expectedToken != null && runtime.token != expectedToken) return
        current = null
        runtime.terminal = true
        val finalRisk = runtime.safety.evaluate()
        val finalSignals = runtime.safety.snapshot()
        val descriptor = runtime.descriptor
        val closingPacket = if (descriptor != null && runtime.crypto?.complete == true &&
            runtime.outgoing < SessionPolicy.MAX_PACKETS) {
            runCatching {
                val bytes = runtime.crypto!!.encrypt(runtime.uid, runtime.outgoing, byteArrayOf(CLOSE))
                try { packet(descriptor, runtime.uid, runtime.outgoing, "transport", bytes) }
                finally { bytes.fill(0) }
            }.getOrNull()
        } else null
        runtime.scope.cancel()
        runtime.commands.cancel()
        runtime.crypto?.close()
        runtime.crypto = null
        runtime.memory.clear()
        runtime.challenges.clear()
        runtime.safety.clear()
        _state.value = SessionUiState(
            riskState = finalRisk,
            signalStates = finalSignals,
            notice = reason,
        )
        if (descriptor != null) cleanup(descriptor, closingPacket)
    }

    private fun cleanup(descriptor: SessionDescriptor, closingPacket: SessionPacket?) {
        applicationScope.launch {
            if (closingPacket != null) runCatching {
                network { transport.send(descriptor, closingPacket) }
            }
            runCatching { network { transport.close(descriptor) } }
        }
    }

    private fun submit(runtime: Runtime, command: suspend () -> Unit) {
        if (current !== runtime || runtime.terminal) return
        if (runtime.commands.trySend(command).isFailure) end("Session processing could not keep up safely.")
    }

    private suspend fun <T> network(block: suspend () -> T): T = withTimeout(SessionPolicy.NETWORK_MS) { block() }
    private fun now(): Long = clock()

    private fun canSignalPeer(runtime: Runtime): Boolean =
        current === runtime && !runtime.terminal && runtime.crypto?.complete == true &&
            runtime.localVerified && runtime.peerVerified && now() < runtime.expires

    private fun packet(d: SessionDescriptor, uid: String, sequence: Long, kind: String, bytes: ByteArray) =
        SessionPacket("${d.sessionId}_${uid}_$sequence", d.sessionId, uid, sequence, kind,
            Base64.encodeToString(bytes, Base64.NO_WRAP))

    private fun SessionSignalSource.isPlayIntegritySource(): Boolean = when (this) {
        SessionSignalSource.PLAY_APP_INTEGRITY,
        SessionSignalSource.PLAY_DEVICE_INTEGRITY,
        SessionSignalSource.PLAY_CAPTURE_RISK,
        SessionSignalSource.PLAY_OVERLAY_RISK -> true
        else -> false
    }

    companion object {
        private const val READY: Byte = 1
        private const val TEXT: Byte = 2
        private const val PING: Byte = 3
        private const val PONG: Byte = 4
        private const val CLOSE: Byte = 5
        private const val SAFETY_PAUSE: Byte = 6
        private const val SAFETY_RESUME: Byte = 7
    }
}
