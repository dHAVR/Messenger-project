package com.dar_hav_projects.messenger.session

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.*
import com.google.crypto.tink.subtle.Base64
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
class SessionControllerTest {
    private val scheduler = TestCoroutineScheduler()
    private val dispatcher = StandardTestDispatcher(scheduler)
    private val controllers = mutableListOf<SessionController>()

    @Before fun setUp() { Dispatchers.setMain(dispatcher) }
    @After fun tearDown() {
        controllers.forEach { it.end() }
        scheduler.runCurrent()
        Dispatchers.resetMain()
    }

    private class Hub {
        val descriptor = MutableStateFlow<SessionDescriptor?>(null)
        val packets = MutableStateFlow<List<SessionPacket>>(emptyList())
        var sends = 0
        var holdNextSend: CompletableDeferred<Unit>? = null
        var generation = 0
    }

    private class Transport(private val hub: Hub, override val uid: String) : SessionTransport {
        override suspend fun acquire(chatId: String): SessionDescriptor {
            val previous = hub.descriptor.value
            if (previous != null && previous.status != "closed") return previous
            return SessionDescriptor(chatId, UUID.randomUUID().toString(), "alice", "bob",
                System.currentTimeMillis(), System.currentTimeMillis() + SessionPolicy.LIFETIME_MS,
                "pending").also { hub.descriptor.value = it; hub.generation++ }
        }
        override suspend fun accept(session: SessionDescriptor) {
            hub.descriptor.value = session.copy(status = "negotiating")
        }
        override fun observe(session: SessionDescriptor) = hub.descriptor
        override fun packets(session: SessionDescriptor) = hub.packets.map { packets ->
            packets.filter { it.sessionId == session.sessionId && it.senderId != uid }
        }
        override suspend fun send(session: SessionDescriptor, packet: SessionPacket) {
            hub.holdNextSend?.let { pending -> hub.holdNextSend = null; pending.await() }
            hub.sends++
            hub.packets.value = hub.packets.value + packet
        }
        override suspend fun acknowledge(session: SessionDescriptor, packet: SessionPacket) {
            hub.packets.value = hub.packets.value.filterNot { it.id == packet.id }
        }
        override suspend fun close(session: SessionDescriptor) {
            if (hub.descriptor.value?.sessionId == session.sessionId) {
                hub.descriptor.value = hub.descriptor.value?.copy(status = "closed")
            }
        }
    }

    private inner class MutableAttestor(var verdicts: List<SessionSignal>) : SessionIntegrityAttestor {
        override suspend fun attest(session: SessionDescriptor) = verdicts.map {
            it.copy(observedAt = scheduler.currentTime)
        }
    }

    private fun controller(hub: Hub, uid: String, attestor: SessionIntegrityAttestor? = null) =
        SessionController(
            transport = Transport(hub, uid),
            integrityAttestor = attestor,
            clock = { scheduler.currentTime },
        ).also { controllers += it }

    private fun connected(attestor: SessionIntegrityAttestor? = null): Triple<Hub, SessionController, SessionController> {
        val hub = Hub()
        val a = controller(hub, "alice", attestor)
        val b = controller(hub, "bob")
        a.open("chat"); scheduler.runCurrent()
        b.open("chat"); scheduler.runCurrent()
        assertEquals(SessionPhase.INVITED, b.state.value.phase)
        b.accept(); scheduler.runCurrent()
        assertEquals(SessionPhase.VERIFYING, a.state.value.phase)
        assertEquals(SessionPhase.VERIFYING, b.state.value.phase)
        assertEquals(a.state.value.safetyCode, b.state.value.safetyCode)
        a.verifySafetyCode(b.state.value.safetyCode)
        b.verifySafetyCode(a.state.value.safetyCode)
        scheduler.runCurrent()
        assertEquals(SessionPhase.ACTIVE, a.state.value.phase)
        assertEquals(SessionPhase.ACTIVE, b.state.value.phase)
        return Triple(hub, a, b)
    }

    @Test fun messagesRequireBothConfirmationsAndStayInSessionMemory() {
        val hub = Hub()
        val a = controller(hub, "alice")
        val b = controller(hub, "bob")
        a.open("chat"); scheduler.runCurrent()
        b.open("chat"); scheduler.runCurrent()
        b.accept(); scheduler.runCurrent()
        a.verifySafetyCode("wrong")
        a.editDraft("must not send"); a.sendDraft(); scheduler.runCurrent()
        assertTrue(a.state.value.messages.isEmpty())
        assertEquals("", a.state.value.draft)
        a.verifySafetyCode(b.state.value.safetyCode); scheduler.runCurrent()
        assertNotEquals(SessionPhase.ACTIVE, a.state.value.phase)
        b.verifySafetyCode(a.state.value.safetyCode); scheduler.runCurrent()
        a.editDraft("private text"); a.sendDraft(); scheduler.runCurrent()
        assertEquals("private text", b.state.value.messages.single().text)
        assertEquals("private text", a.state.value.messages.single().text)
        assertEquals("", a.state.value.draft)
    }

    @Test fun closingWipesOldSnapshotsAndEndsBothParticipants() {
        val (hub, a, b) = connected()
        a.editDraft("secret"); a.sendDraft(); scheduler.runCurrent()
        val oldMessages = b.state.value.messages
        a.end()
        assertEquals(SessionPhase.CLOSED, a.state.value.phase)
        scheduler.runCurrent()
        assertEquals(SessionPhase.CLOSED, b.state.value.phase)
        assertTrue(oldMessages.single().text.all { it == '\u0000' })
        val count = hub.sends
        scheduler.advanceTimeBy(60_000); scheduler.runCurrent()
        assertEquals(count, hub.sends)
    }

    @Test fun endingCancelsAnInFlightSendWithoutRepopulatingMemory() {
        val (hub, a, b) = connected()
        val blocked = CompletableDeferred<Unit>()
        hub.holdNextSend = blocked
        a.editDraft("in flight"); a.sendDraft(); scheduler.runCurrent()
        assertTrue(a.state.value.sending)
        a.end(); scheduler.runCurrent()
        blocked.complete(Unit); scheduler.runCurrent()
        assertEquals(SessionPhase.CLOSED, a.state.value.phase)
        assertTrue(a.state.value.messages.isEmpty())
        assertTrue(b.state.value.messages.isEmpty())
    }

    @Test fun networkTimeoutClosesImmediatelyAndClearsDraft() {
        val (hub, a, _) = connected()
        hub.holdNextSend = CompletableDeferred()
        a.editDraft("timeout"); a.sendDraft(); scheduler.runCurrent()
        scheduler.advanceTimeBy(SessionPolicy.NETWORK_MS + 1); scheduler.runCurrent()
        assertEquals(SessionPhase.CLOSED, a.state.value.phase)
        assertEquals("", a.state.value.draft)
    }

    @Test fun automaticHeartbeatsDoNotPreventIdleTermination() {
        val (_, a, b) = connected()
        scheduler.advanceTimeBy(SessionPolicy.IDLE_MS + 1); scheduler.runCurrent()
        assertEquals(SessionPhase.CLOSED, a.state.value.phase)
        assertEquals(SessionPhase.CLOSED, b.state.value.phase)
    }

    @Test fun fusionPausesAndResumesSessionWhenIndependentSignalsChange() {
        val (_, a, b) = connected()
        a.reportSignal(SessionSignal(SessionSignalSource.DEBUGGER, SessionSignalLevel.SUSPICIOUS,
            scheduler.currentTime, .9f))
        assertEquals(SessionPhase.ACTIVE, a.state.value.phase)
        assertEquals(SessionRiskState.WARNING, a.state.value.riskState)
        a.editDraft("single warning does not pause sending")
        a.sendDraft()
        scheduler.runCurrent()
        assertEquals("single warning does not pause sending", b.state.value.messages.single().text)
        a.reportSignal(SessionSignal(SessionSignalSource.HOOK_LIBRARY, SessionSignalLevel.SUSPICIOUS,
            scheduler.currentTime, .8f))
        assertEquals(SessionRiskState.SUSPICIOUS, a.state.value.riskState)
        assertEquals(SessionPhase.PAUSED, a.state.value.phase)

        a.reportSignal(SessionSignal(SessionSignalSource.DEBUGGER, SessionSignalLevel.NORMAL,
            scheduler.currentTime, 1f))
        assertEquals(SessionRiskState.WARNING, a.state.value.riskState)
        assertEquals(SessionPhase.ACTIVE, a.state.value.phase)
        a.reportSignal(SessionSignal(SessionSignalSource.HOOK_LIBRARY, SessionSignalLevel.NORMAL,
            scheduler.currentTime, 1f))
        assertEquals(SessionRiskState.NORMAL, a.state.value.riskState)
        assertEquals(SessionPhase.ACTIVE, a.state.value.phase)
    }

    @Test fun incomingMessageIsNotDisplayedWhileLocalFusionIsSuspicious() {
        val (_, a, b) = connected()
        b.reportSignal(SessionSignal(SessionSignalSource.DEBUGGER, SessionSignalLevel.SUSPICIOUS,
            scheduler.currentTime, .9f))
        b.reportSignal(SessionSignal(SessionSignalSource.HOOK_LIBRARY, SessionSignalLevel.SUSPICIOUS,
            scheduler.currentTime, .8f))
        a.editDraft("must be dropped while receiver is paused")
        a.sendDraft()
        scheduler.runCurrent()
        assertTrue(b.state.value.messages.isEmpty())
    }

    @Test fun fusedWarningPausesBothPeersAndRecoveryResumesBoth() {
        val (_, a, b) = connected()
        a.reportSignal(SessionSignal(SessionSignalSource.DEBUGGER, SessionSignalLevel.SUSPICIOUS,
            scheduler.currentTime, .9f))
        a.reportSignal(SessionSignal(SessionSignalSource.HOOK_LIBRARY, SessionSignalLevel.SUSPICIOUS,
            scheduler.currentTime, .8f))
        scheduler.runCurrent()
        assertEquals(SessionPhase.PAUSED, a.state.value.phase)
        assertEquals(SessionPhase.PAUSED, b.state.value.phase)
        assertFalse(b.state.value.notice.contains("active", ignoreCase = true))

        a.reportSignal(SessionSignal(SessionSignalSource.DEBUGGER, SessionSignalLevel.NORMAL,
            scheduler.currentTime, 1f))
        scheduler.runCurrent()
        assertEquals(SessionRiskState.WARNING, a.state.value.riskState)
        assertEquals(SessionPhase.ACTIVE, a.state.value.phase)
        assertEquals(SessionPhase.ACTIVE, b.state.value.phase)
    }

    @Test fun criticalSignalEndsSessionAndKeepsSourceForReview() {
        val (_, a, _) = connected()
        a.reportSignal(SessionSignal(SessionSignalSource.AEAD_AUTH, SessionSignalLevel.CRITICAL,
            scheduler.currentTime, 1f))
        assertEquals(SessionPhase.CLOSED, a.state.value.phase)
        assertEquals(SessionRiskState.DANGEROUS, a.state.value.riskState)
        assertEquals(SessionSignalLevel.CRITICAL,
            a.state.value.signalStates[SessionSignalSource.AEAD_AUTH])
    }

    @Test fun malformedAuthenticatedFrameKeepsPacketContextWarning() {
        val (hub, a, b) = connected()
        val runtimeField = SessionController::class.java.getDeclaredField("current").apply { isAccessible = true }
        val runtime = runtimeField.get(b)
        val cryptoField = runtime.javaClass.getDeclaredField("crypto").apply { isAccessible = true }
        val outgoingField = runtime.javaClass.getDeclaredField("outgoing").apply { isAccessible = true }
        val crypto = cryptoField.get(runtime) as NoiseSession
        val sequence = outgoingField.getLong(runtime)
        val ciphertext = crypto.encrypt("bob", sequence, byteArrayOf(127))
        outgoingField.setLong(runtime, sequence + 1)
        val descriptor = hub.descriptor.value!!
        hub.packets.value = hub.packets.value + SessionPacket(
            "${descriptor.sessionId}_bob_$sequence", descriptor.sessionId, "bob", sequence,
            "transport", Base64.encodeToString(ciphertext, Base64.NO_WRAP),
        )
        scheduler.runCurrent()

        assertEquals(SessionSignalLevel.SUSPICIOUS,
            a.state.value.signalStates[SessionSignalSource.PACKET_CONTEXT])
        assertEquals(SessionRiskState.WARNING, a.state.value.riskState)
    }

    @Test fun queuedSendStaysPausedAndRetainsDraftWhenFusionTriggers() {
        val (_, a, _) = connected()
        a.editDraft("keep until resume")
        a.sendDraft()
        a.reportSignal(SessionSignal(SessionSignalSource.DEBUGGER, SessionSignalLevel.SUSPICIOUS,
            scheduler.currentTime, 1f))
        a.reportSignal(SessionSignal(SessionSignalSource.HOOK_LIBRARY, SessionSignalLevel.SUSPICIOUS,
            scheduler.currentTime, 1f))
        scheduler.runCurrent()

        assertEquals(SessionPhase.PAUSED, a.state.value.phase)
        assertEquals("keep until resume", a.state.value.draft)
        assertFalse(a.state.value.sending)
        assertNotEquals("Session processing was interrupted.", a.state.value.notice)
    }

    @Test fun staleNegativeIntegrityVerdictKeepsSessionPausedUntilPositiveVerdict() {
        val now = scheduler.currentTime
        val attestor = MutableAttestor(SessionSignalSource.values()
            .filter { it.name.startsWith("PLAY_") }
            .map { SessionSignal(it, SessionSignalLevel.NORMAL, now, 1f) })
        val (_, a, _) = connected(attestor)
        scheduler.advanceTimeBy(SessionPolicy.INTEGRITY_RECHECK_COOLDOWN_MS)
        attestor.verdicts = listOf(SessionSignal(
            SessionSignalSource.PLAY_DEVICE_INTEGRITY, SessionSignalLevel.SUSPICIOUS,
            scheduler.currentTime, 1f,
        ))
        a.reportSignal(SessionSignal(SessionSignalSource.ROOT_MARKER, SessionSignalLevel.SUSPICIOUS,
            scheduler.currentTime, 1f))
        scheduler.runCurrent()
        assertEquals(SessionPhase.PAUSED, a.state.value.phase)

        repeat(5) {
            scheduler.advanceTimeBy(5_000)
            a.reportSignal(SessionSignal(SessionSignalSource.ROOT_MARKER, SessionSignalLevel.SUSPICIOUS,
                scheduler.currentTime, 1f))
            scheduler.runCurrent()
        }
        assertEquals(SessionPhase.PAUSED, a.state.value.phase)
        assertTrue(a.state.value.notice.contains("fresh positive integrity verdict"))

        attestor.verdicts = listOf(SessionSignal(SessionSignalSource.PLAY_DEVICE_INTEGRITY,
            SessionSignalLevel.NORMAL, scheduler.currentTime + SessionPolicy.INTEGRITY_RECHECK_COOLDOWN_MS, 1f))
        scheduler.advanceTimeBy(SessionPolicy.INTEGRITY_RECHECK_COOLDOWN_MS)
        scheduler.runCurrent()
        assertEquals(SessionRiskState.WARNING, a.state.value.riskState)
        assertEquals(SessionPhase.ACTIVE, a.state.value.phase)
    }

    @Test fun releasingAnOldScreenCannotCloseANewerSession() {
        val hub = Hub()
        val a = controller(hub, "alice")
        val old = a.open("chat"); scheduler.runCurrent()
        a.open("chat"); scheduler.runCurrent()
        a.end(expectedToken = old)
        assertNotEquals(SessionPhase.CLOSED, a.state.value.phase)
    }

    @Test fun requiredAdmissionFailurePreventsHandshake() {
        val hub = Hub()
        val attestor = object : SessionIntegrityAttestor {
            override val requiresAdmission = true
            override suspend fun attest(session: SessionDescriptor) = emptyList<SessionSignal>()
        }
        val a = controller(hub, "alice", attestor)
        a.open("chat")
        scheduler.runCurrent()
        assertEquals(SessionPhase.CLOSED, a.state.value.phase)
        assertEquals(0, hub.sends)
        assertTrue(a.state.value.notice.contains("verification is required"))
    }

    @Test fun staleCaptureRiskStillRejectsIncomingTextUntilFreshPositiveVerdict() {
        val (hub, a, b) = connected()
        a.reportSignal(SessionSignal(SessionSignalSource.PLAY_CAPTURE_RISK,
            SessionSignalLevel.SUSPICIOUS, scheduler.currentTime, 1f))
        scheduler.advanceTimeBy(SessionPolicy.SIGNAL_FRESH_MS + 1)
        scheduler.runCurrent()
        assertEquals(SessionPhase.PAUSED, a.state.value.phase)
        val current = SessionController::class.java.getDeclaredField("current").apply { isAccessible = true }
        val runtime = current.get(b)
        val crypto = runtime.javaClass.getDeclaredField("crypto").apply { isAccessible = true }.get(runtime) as NoiseSession
        val outgoing = runtime.javaClass.getDeclaredField("outgoing").apply { isAccessible = true }
        val sequence = outgoing.getLong(runtime)
        val ciphertext = crypto.encrypt("bob", sequence, byteArrayOf(2) + "secret".toByteArray())
        outgoing.setLong(runtime, sequence + 1)
        val descriptor = hub.descriptor.value!!
        hub.packets.value = hub.packets.value + SessionPacket(
            "${descriptor.sessionId}_bob_$sequence", descriptor.sessionId, "bob", sequence,
            "transport", Base64.encodeToString(ciphertext, Base64.NO_WRAP),
        )
        scheduler.runCurrent()
        assertTrue(a.state.value.messages.isEmpty())
        a.reportSignal(SessionSignal(SessionSignalSource.PLAY_CAPTURE_RISK,
            SessionSignalLevel.NORMAL, scheduler.currentTime, 1f))
        scheduler.runCurrent()
        assertEquals(SessionPhase.ACTIVE, a.state.value.phase)
    }
}
