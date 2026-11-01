package com.dar_hav_projects.messenger.session

import org.junit.Assert.*
import org.junit.Test
import javax.crypto.BadPaddingException

class NoiseSessionTest {
    private fun descriptor(id: String = "session") = SessionDescriptor(
        "chat", id, "alice", "bob", 1_000, 901_000, "negotiating")

    private fun pair(): Pair<NoiseSession, NoiseSession> {
        val a = NoiseSession(descriptor(), true)
        val b = NoiseSession(descriptor(), false)
        b.readHandshake(a.writeHandshake())
        a.readHandshake(b.writeHandshake())
        b.readHandshake(a.writeHandshake())
        return a to b
    }

    @Test fun handshakeAgreesAndTransportWorksInBothDirections() {
        val (a, b) = pair()
        try {
            assertTrue(a.complete && b.complete)
            assertEquals(a.safetyCode, b.safetyCode)
            assertEquals(64, a.safetyCode.replace(" ", "").length)
            val message = "Приватне повідомлення 👋".toByteArray()
            assertArrayEquals(message, b.decrypt("alice", 2, a.encrypt("alice", 2, message)))
            assertArrayEquals(message, a.decrypt("bob", 1, b.encrypt("bob", 1, message)))
        } finally { a.close(); b.close() }
    }

    @Test fun modifiedCiphertextIsRejectedWithoutAdvancingReceiveNonce() {
        val (a, b) = pair()
        try {
            val ciphertext = a.encrypt("alice", 2, byteArrayOf(1, 2, 3))
            val modified = ciphertext.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }
            assertThrows(BadPaddingException::class.java) { b.decrypt("alice", 2, modified) }
            assertArrayEquals(byteArrayOf(1, 2, 3), b.decrypt("alice", 2, ciphertext))
            assertThrows(BadPaddingException::class.java) { b.decrypt("alice", 2, ciphertext) }
        } finally { a.close(); b.close() }
    }

    @Test fun senderAndSequenceAreAuthenticated() {
        val (a, b) = pair()
        try {
            val ciphertext = a.encrypt("alice", 2, byteArrayOf(2))
            assertThrows(BadPaddingException::class.java) { b.decrypt("bob", 2, ciphertext) }
            assertThrows(BadPaddingException::class.java) { b.decrypt("alice", 3, ciphertext) }
            assertArrayEquals(byteArrayOf(2), b.decrypt("alice", 2, ciphertext))
        } finally { a.close(); b.close() }
    }

    @Test fun differentSessionContextCannotCompleteHandshake() {
        val a = NoiseSession(descriptor("one"), true)
        val b = NoiseSession(descriptor("two"), false)
        try {
            b.readHandshake(a.writeHandshake())
            assertThrows(BadPaddingException::class.java) { a.readHandshake(b.writeHandshake()) }
        } finally { a.close(); b.close() }
    }

    @Test fun freshSessionsHaveDifferentCodesAndCannotReplayTransport() {
        val (a, b) = pair()
        val (c, d) = pair()
        try {
            assertNotEquals(a.safetyCode, c.safetyCode)
            val ciphertext = a.encrypt("alice", 2, byteArrayOf(2))
            assertThrows(BadPaddingException::class.java) { d.decrypt("alice", 2, ciphertext) }
        } finally { a.close(); b.close(); c.close(); d.close() }
    }

    @Test fun maximumMessageSizeWorksAndClosedKeysCannotBeUsed() {
        val (a, b) = pair()
        val bytes = ByteArray(SessionPolicy.MAX_TEXT_BYTES + 1) { 42 }
        assertArrayEquals(bytes, b.decrypt("alice", 2, a.encrypt("alice", 2, bytes)))
        a.close(); b.close()
        assertFalse(a.complete)
        assertEquals("", a.safetyCode)
        assertThrows(IllegalStateException::class.java) { a.encrypt("alice", 3, byteArrayOf(1)) }
    }
}
