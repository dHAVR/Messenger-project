package com.dar_hav_projects.messenger.session

import com.southernstorm.noise.protocol.CipherStatePair
import com.southernstorm.noise.protocol.HandshakeState
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream

class NoiseSession(private val descriptor: SessionDescriptor, initiator: Boolean) : AutoCloseable {
    private var handshake: HandshakeState? = HandshakeState(
        PROTOCOL,
        if (initiator) HandshakeState.INITIATOR else HandshakeState.RESPONDER,
    )
    private var ciphers: CipherStatePair? = null
    private val context = encodeContext(descriptor)
    var safetyCode: String = ""
        private set
    val complete: Boolean get() = ciphers != null
    val mustWrite: Boolean get() = handshake?.action == HandshakeState.WRITE_MESSAGE

    init {
        handshake!!.apply {
            localKeyPair.generateKeyPair()
            setPrologue(context, 0, context.size)
            start()
        }
    }

    fun writeHandshake(): ByteArray {
        val state = checkNotNull(handshake)
        check(state.action == HandshakeState.WRITE_MESSAGE)
        val output = ByteArray(256)
        return try {
            val length = state.writeMessage(output, 0, ByteArray(0), 0, 0)
            finishHandshake()
            output.copyOf(length)
        } finally { output.fill(0) }
    }

    fun readHandshake(input: ByteArray) {
        require(input.size <= 256)
        val state = checkNotNull(handshake)
        check(state.action == HandshakeState.READ_MESSAGE)
        val payload = ByteArray(256)
        try {
            require(state.readMessage(input, 0, input.size, payload, 0) == 0)
            finishHandshake()
        } finally { payload.fill(0) }
    }

    private fun finishHandshake() {
        val state = handshake ?: return
        if (state.action != HandshakeState.SPLIT) return
        safetyCode = state.handshakeHash.joinToString("") { "%02x".format(it.toInt() and 255) }
            .chunked(4).joinToString(" ")
        ciphers = state.split()
        state.destroy()
        handshake = null
    }

    fun encrypt(senderId: String, sequence: Long, plaintext: ByteArray): ByteArray {
        val sender = checkNotNull(ciphers).sender
        val output = ByteArray(plaintext.size + 16)
        return try {
            val size = sender.encryptWithAd(aad(senderId, sequence), plaintext, 0, output, 0, plaintext.size)
            output.copyOf(size)
        } finally { output.fill(0) }
    }

    fun decrypt(senderId: String, sequence: Long, ciphertext: ByteArray): ByteArray {
        require(ciphertext.size in 17..SessionPolicy.MAX_TEXT_BYTES + 17)
        val receiver = checkNotNull(ciphers).receiver
        val output = ByteArray(ciphertext.size)
        return try {
            val size = receiver.decryptWithAd(aad(senderId, sequence), ciphertext, 0, output, 0, ciphertext.size)
            output.copyOf(size)
        } finally { output.fill(0) }
    }

    private fun aad(sender: String, sequence: Long): ByteArray = encoded {
        write(context)
        writeUTF(sender)
        writeLong(sequence)
        writeUTF("transport")
    }

    override fun close() {
        handshake?.destroy()
        handshake = null
        ciphers?.destroy()
        ciphers = null
        context.fill(0)
        safetyCode = ""
    }

    companion object {
        const val PROTOCOL = "Noise_XX_25519_ChaChaPoly_SHA256"
        private fun encoded(block: DataOutputStream.() -> Unit): ByteArray =
            ByteArrayOutputStream().use { output ->
                DataOutputStream(output).use { it.block() }
                output.toByteArray()
            }

        private fun encodeContext(d: SessionDescriptor): ByteArray = encoded {
            writeUTF("Messenger live session")
            writeLong(SessionPolicy.VERSION)
            writeUTF(PROTOCOL)
            writeUTF(d.chatId)
            writeUTF(d.sessionId)
            writeUTF(d.initiatorId)
            writeUTF(d.responderId)
            writeLong(d.createdAt)
            writeLong(d.expiresAt)
            writeLong(SessionPolicy.IDLE_MS)
            writeLong(SessionPolicy.DISCONNECT_MS)
            writeLong(SessionPolicy.PREPARATION_MS)
        }
    }
}
