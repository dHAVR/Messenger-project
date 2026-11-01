package com.dar_hav_projects.messenger.session

import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.Source
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.tasks.await
import java.util.Date
import java.util.UUID

class FirebaseSessionTransport(
    private val auth: FirebaseAuth,
    private val store: FirebaseFirestore,
) : SessionTransport {
    override val uid: String get() = auth.currentUser?.takeIf { it.isEmailVerified }?.uid
        ?: error("Sign in with a verified account first")

    private fun reference(chatId: String) = store.collection("LiveSessions").document(chatId)

    override suspend fun acquire(chatId: String): SessionDescriptor {
        require(chatId.isNotBlank() && '/' !in chatId)
        val self = uid
        val chat = store.collection("Chats").document(chatId).get(Source.SERVER).await()
        val first = chat.getString("member1UId") ?: error("Chat not found")
        val second = chat.getString("member2UId") ?: error("Chat not found")
        check(self == first || self == second)
        val peer = if (self == first) second else first
        val ref = reference(chatId)
        val newId = UUID.randomUUID().toString()
        store.runTransaction { transaction ->
            val previous = transaction.get(ref)
            val existing = previous.descriptor()
            if (existing != null && existing.status != "closed" &&
                existing.expiresAt > System.currentTimeMillis()) {
                check(setOf(existing.initiatorId, existing.responderId) == setOf(self, peer))
                check(existing.responderId == self && existing.status == "pending") {
                    "A session is already open. End it on the other device or wait for expiry."
                }
            } else {
                transaction.set(ref, mapOf(
                    "sessionId" to newId,
                    "chatId" to chatId,
                    "initiatorId" to self,
                    "responderId" to peer,
                    "version" to SessionPolicy.VERSION,
                    "createdAt" to FieldValue.serverTimestamp(),
                    "expiresAt" to Date(System.currentTimeMillis() + SessionPolicy.LIFETIME_MS - 5_000),
                    "status" to "pending",
                ))
            }
        }.await()
        val result = ref.get(Source.SERVER).await().descriptor() ?: error("Session was closed")
        check(result.peer(self) == peer)
        return result
    }

    override suspend fun accept(session: SessionDescriptor) {
        val self = uid
        check(session.responderId == self)
        store.runTransaction { transaction ->
            val ref = reference(session.chatId)
            val current = transaction.get(ref).descriptor() ?: error("Session no longer exists")
            check(current.sessionId == session.sessionId && current.status == "pending")
            transaction.update(ref, "status", "negotiating")
        }.await()
    }

    override fun observe(session: SessionDescriptor): Flow<SessionDescriptor?> = callbackFlow {
        val listener = reference(session.chatId).addSnapshotListener { snapshot, error ->
            if (error != null) { close(error); return@addSnapshotListener }
            if (snapshot != null && !snapshot.metadata.isFromCache) {
                try { trySend(snapshot.descriptor()) }
                catch (exception: Exception) { close(exception) }
            }
        }
        awaitClose { listener.remove() }
    }

    override fun packets(session: SessionDescriptor): Flow<List<SessionPacket>> = callbackFlow {
        val peer = session.peer(uid)
        val listener = reference(session.chatId).collection("packets")
            .whereEqualTo("sessionId", session.sessionId)
            .whereEqualTo("senderId", peer)
            .orderBy("sequence")
            .limit(128)
            .addSnapshotListener { snapshot, error ->
                if (error != null) { close(error); return@addSnapshotListener }
                if (snapshot != null && !snapshot.metadata.isFromCache) {
                    try {
                        val packets = snapshot.documents.map { doc ->
                            SessionPacket(doc.id, doc.getString("sessionId") ?: error("Invalid packet"),
                                doc.getString("senderId") ?: error("Invalid packet"),
                                doc.getLong("sequence") ?: error("Invalid packet"),
                                doc.getString("kind") ?: error("Invalid packet"),
                                doc.getString("content") ?: error("Invalid packet"))
                        }
                        trySend(packets)
                    } catch (exception: Exception) { close(exception) }
                }
            }
        awaitClose { listener.remove() }
    }

    override suspend fun send(session: SessionDescriptor, packet: SessionPacket) {
        check(packet.senderId == uid && packet.sessionId == session.sessionId)
        reference(session.chatId).collection("packets").document(packet.id).set(mapOf(
            "sessionId" to session.sessionId,
            "senderId" to packet.senderId,
            "sequence" to packet.sequence,
            "kind" to packet.kind,
            "content" to packet.content,
            "expiresAt" to Date(session.expiresAt),
        )).await()
    }

    override suspend fun acknowledge(session: SessionDescriptor, packet: SessionPacket) {
        check(packet.sessionId == session.sessionId && packet.senderId == session.peer(uid))
        reference(session.chatId).collection("packets").document(packet.id).delete().await()
    }

    override suspend fun close(session: SessionDescriptor) {
        store.runTransaction { transaction ->
            val ref = reference(session.chatId)
            val current = transaction.get(ref).descriptor()
            if (current?.sessionId == session.sessionId && current.status != "closed") {
                transaction.update(ref, "status", "closed")
            }
        }.await()
    }

    private fun DocumentSnapshot.descriptor(): SessionDescriptor? {
        if (!exists()) return null
        check(getLong("version") == SessionPolicy.VERSION) { "Unsupported session version" }
        return SessionDescriptor(id, getString("sessionId") ?: error("Invalid session"),
            getString("initiatorId") ?: error("Invalid session"),
            getString("responderId") ?: error("Invalid session"),
            getTimestamp("createdAt")?.toDate()?.time ?: error("Session time unavailable"),
            getTimestamp("expiresAt")?.toDate()?.time ?: error("Session expiry unavailable"),
            getString("status") ?: error("Invalid session"))
    }
}
