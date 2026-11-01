package com.dar_hav_projects.messenger.session

import org.junit.Assert.*
import org.junit.Test

class SessionMemoryTest {
    @Test fun terminationWipesMessagesHeldByOldSnapshotsAndDraft() {
        val memory = SessionMemory()
        val input = "secret".toByteArray()
        val snapshot = memory.append(true, input)
        input.fill(0)
        assertEquals("secret", snapshot.single().text)
        memory.updateDraft("unsent secret")
        memory.clear()
        assertTrue(snapshot.single().text.all { it == '\u0000' })
        assertEquals("", memory.draftText())
    }

    @Test fun evictionWipesOldBuffersAndEnforcesByteLimit() {
        val memory = SessionMemory()
        val old = memory.append(false, ByteArray(8_192) { 65 }).single()
        var snapshot = emptyList<EphemeralMessage>()
        repeat(200) { snapshot = memory.append(false, ByteArray(8_192) { 66 }) }
        assertTrue(snapshot.size <= SessionPolicy.MAX_MESSAGES)
        assertTrue(snapshot.sumOf { it.size } <= SessionPolicy.MAX_MEMORY_BYTES)
        assertTrue(old.text.all { it == '\u0000' })
        memory.clear()
    }
}
