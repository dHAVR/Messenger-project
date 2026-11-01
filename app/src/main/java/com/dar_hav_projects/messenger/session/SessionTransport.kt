package com.dar_hav_projects.messenger.session

import kotlinx.coroutines.flow.Flow

interface SessionTransport {
    val uid: String
    suspend fun acquire(chatId: String): SessionDescriptor
    suspend fun accept(session: SessionDescriptor)
    fun observe(session: SessionDescriptor): Flow<SessionDescriptor?>
    fun packets(session: SessionDescriptor): Flow<List<SessionPacket>>
    suspend fun send(session: SessionDescriptor, packet: SessionPacket)
    suspend fun acknowledge(session: SessionDescriptor, packet: SessionPacket)
    suspend fun close(session: SessionDescriptor)
}
