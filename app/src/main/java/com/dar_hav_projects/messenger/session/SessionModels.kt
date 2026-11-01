package com.dar_hav_projects.messenger.session

object SessionPolicy {
    const val VERSION = 1L
    const val LIFETIME_MS = 15 * 60_000L
    const val PREPARATION_MS = 120_000L
    const val IDLE_MS = 90_000L
    const val PING_MS = 5_000L
    const val PAUSE_MS = 15_000L
    const val DISCONNECT_MS = 30_000L
    const val NETWORK_MS = 10_000L
    const val MAX_TEXT_BYTES = 8_192
    const val MAX_MESSAGES = 200
    const val MAX_MEMORY_BYTES = 512 * 1_024
    const val MAX_PACKETS = 4_096L
    const val MAX_ENVELOPE_CHARS = 12_000
    const val SIGNAL_SAMPLE_MS = 5_000L
    const val SIGNAL_FRESH_MS = 20_000L
    const val SEQUENCE_GAP_GRACE_MS = 10_000L
    const val INTEGRITY_RECHECK_COOLDOWN_MS = 15_000L
    const val IDLE_WARNING_MS = 60_000L
}

object SessionVerificationQr {
    private const val PREFIX = "PAIRMSG1"

    fun encode(sessionId: String, safetyCode: String): String =
        "$PREFIX:$sessionId:${safetyCode.filterNot(Char::isWhitespace).lowercase()}"

    fun decode(value: String): Pair<String, String>? {
        if (value.length > 256) return null
        val fields = value.split(':', limit = 3)
        if (fields.size != 3 || fields[0] != PREFIX) return null
        val sessionId = fields[1]
        val fingerprint = fields[2]
        if (!sessionId.matches(Regex("[A-Fa-f0-9-]{36}"))) return null
        if (!fingerprint.matches(Regex("[a-f0-9]{64}"))) return null
        return sessionId to fingerprint
    }
}

enum class SessionAttackScenario(val displayName: String, val participatesInFusion: Boolean = true) {
    APP_TAMPERING("App tampering"),
    RUNTIME_INSTRUMENTATION("Runtime instrumentation"),
    DEVICE_COMPROMISE("Device compromise"),
    SCREEN_CAPTURE("Screen capture"),
    TAPJACKING("Overlay / tapjacking"),
    PEER_IMPERSONATION("Peer impersonation"),
    PACKET_MANIPULATION("Packet manipulation"),
    SESSION_HEALTH("Session health", participatesInFusion = false),
}

enum class SessionSignalSource(
    val scenario: SessionAttackScenario,
    val displayName: String,
    val participatesInFusion: Boolean = true,
    val retainedOutsideSession: Boolean = false,
    val triggersAttestation: Boolean = false,
) {
    APP_SIGNATURE(SessionAttackScenario.APP_TAMPERING, "Signing certificate"),
    APP_INSTALL_SOURCE(
        SessionAttackScenario.APP_TAMPERING,
        "Installer source (context only)",
        participatesInFusion = false,
        triggersAttestation = true,
    ),
    APP_DEBUGGABLE(SessionAttackScenario.APP_TAMPERING, "Release debuggable flag", triggersAttestation = true),
    PLAY_APP_INTEGRITY(SessionAttackScenario.APP_TAMPERING, "Play app integrity"),

    DEBUGGER(SessionAttackScenario.RUNTIME_INSTRUMENTATION, "Debugger"),
    TRACER_PID(SessionAttackScenario.RUNTIME_INSTRUMENTATION, "Kernel tracer status"),
    HOOK_LIBRARY(SessionAttackScenario.RUNTIME_INSTRUMENTATION, "Known hook library in process map"),
    HOOK_FRAMEWORK_MARKER(
        SessionAttackScenario.RUNTIME_INSTRUMENTATION,
        "Installed hook framework (context only)",
        participatesInFusion = false,
    ),

    ROOT_MARKER(
        SessionAttackScenario.DEVICE_COMPROMISE,
        "Known root artifact path",
        triggersAttestation = true,
    ),
    TEST_BUILD_KEYS(
        SessionAttackScenario.DEVICE_COMPROMISE,
        "Test build keys",
        triggersAttestation = true,
    ),
    PLAY_DEVICE_INTEGRITY(SessionAttackScenario.DEVICE_COMPROMISE, "Play device integrity"),

    SCREENSHOT_ATTEMPT(
        SessionAttackScenario.SCREEN_CAPTURE,
        "Android screenshot callback",
        triggersAttestation = true,
    ),
    SCREEN_RECORDING(
        SessionAttackScenario.SCREEN_CAPTURE,
        "Android screen recording callback",
        retainedOutsideSession = true,
        triggersAttestation = true,
    ),
    PLAY_CAPTURE_RISK(SessionAttackScenario.SCREEN_CAPTURE, "Play Integrity capture/control risk"),
    OBSCURED_TOUCH(SessionAttackScenario.TAPJACKING, "Obscured touch event", triggersAttestation = true),
    PLAY_OVERLAY_RISK(SessionAttackScenario.TAPJACKING, "Play Integrity overlay risk"),
    OVERLAY_PROTECTION(
        SessionAttackScenario.TAPJACKING,
        "Overlay blocking state (context only)",
        participatesInFusion = false,
        retainedOutsideSession = true,
        triggersAttestation = true,
    ),

    QR_MISMATCH(SessionAttackScenario.PEER_IMPERSONATION, "QR fingerprint mismatch"),
    PEER_METADATA(SessionAttackScenario.PEER_IMPERSONATION, "Peer/session metadata"),
    HANDSHAKE_AUTH(SessionAttackScenario.PEER_IMPERSONATION, "Noise handshake"),

    PACKET_SEQUENCE(SessionAttackScenario.PACKET_MANIPULATION, "Packet sequence"),
    PACKET_CONTEXT(SessionAttackScenario.PACKET_MANIPULATION, "Packet context"),
    AEAD_AUTH(SessionAttackScenario.PACKET_MANIPULATION, "Ciphertext authentication"),

    ACTIVITY(SessionAttackScenario.SESSION_HEALTH, "Activity"),
    PEER_LIVENESS(SessionAttackScenario.SESSION_HEALTH, "Peer liveness"),
}

enum class SessionSignalLevel { NORMAL, SUSPICIOUS, CRITICAL, UNKNOWN }
enum class SessionRiskState { NORMAL, WARNING, SUSPICIOUS, DANGEROUS }

data class SessionSignal(
    val source: SessionSignalSource,
    val level: SessionSignalLevel,
    val observedAt: Long,
    val confidence: Float,
)

enum class SessionPhase { CLOSED, PREPARING, INVITED, VERIFYING, WAITING, ACTIVE, PAUSED }

data class SessionDescriptor(
    val chatId: String,
    val sessionId: String,
    val initiatorId: String,
    val responderId: String,
    val createdAt: Long,
    val expiresAt: Long,
    val status: String,
) {
    fun peer(uid: String): String = when (uid) {
        initiatorId -> responderId
        responderId -> initiatorId
        else -> error("Not a session participant")
    }
}

data class SessionPacket(
    val id: String,
    val sessionId: String,
    val senderId: String,
    val sequence: Long,
    val kind: String,
    val content: String,
)


class EphemeralMessage(
    val id: Long,
    val outgoing: Boolean,
    private val bytes: ByteArray,
) {
    val text: String get() = bytes.toString(Charsets.UTF_8)
    internal val size: Int get() = bytes.size
    internal fun wipe() = bytes.fill(0)
    override fun toString(): String = "EphemeralMessage(redacted)"
}

class SessionMemory {
    private val items = ArrayDeque<EphemeralMessage>()
    private var totalBytes = 0
    private var nextId = 0L
    private var draft = ByteArray(0)

    fun append(outgoing: Boolean, bytes: ByteArray): List<EphemeralMessage> {
        require(bytes.size <= SessionPolicy.MAX_TEXT_BYTES)
        val message = EphemeralMessage(nextId++, outgoing, bytes.copyOf())
        items.addLast(message)
        totalBytes += message.size
        while (items.size > SessionPolicy.MAX_MESSAGES || totalBytes > SessionPolicy.MAX_MEMORY_BYTES) {
            val oldest = items.removeFirst()
            totalBytes -= oldest.size
            oldest.wipe()
        }
        return items.toList()
    }

    fun updateDraft(text: String) {
        val replacement = text.toByteArray(Charsets.UTF_8)
        if (replacement.size > SessionPolicy.MAX_TEXT_BYTES) {
            replacement.fill(0)
            return
        }
        draft.fill(0)
        draft = replacement
    }

    fun draftText(): String = draft.toString(Charsets.UTF_8)
    fun draftBytes(): ByteArray = draft.copyOf()
    fun clearDraft() { draft.fill(0); draft = ByteArray(0) }
    fun clear() {
        items.forEach(EphemeralMessage::wipe)
        items.clear()
        totalBytes = 0
        clearDraft()
    }
}

data class SessionUiState(
    val phase: SessionPhase = SessionPhase.CLOSED,
    val chatId: String? = null,
    val safetyCode: String = "",
    val verificationQrPayload: String = "",
    val locallyVerified: Boolean = false,
    val peerVerified: Boolean = false,
    val messages: List<EphemeralMessage> = emptyList(),
    val draft: String = "",
    val sending: Boolean = false,
    val riskState: SessionRiskState = SessionRiskState.NORMAL,
    val signalStates: Map<SessionSignalSource, SessionSignalLevel> =
        SessionSignalSource.values().associateWith { SessionSignalLevel.UNKNOWN },
    val attackWarnings: Set<SessionAttackScenario> = emptySet(),
    val notice: String = "Open a chat to start a temporary session.",
)
