package com.dar_hav_projects.messenger.domens.actions

import android.content.Context
import android.net.Uri
import com.dar_hav_projects.messenger.domens.models.Chat
import com.dar_hav_projects.messenger.domens.models.Contact
import com.dar_hav_projects.messenger.domens.models.IsSignedEnum
import com.dar_hav_projects.messenger.domens.models.Message
import com.dar_hav_projects.messenger.domens.models.UserData
import com.google.firebase.Firebase
import com.google.firebase.auth.FirebaseAuthInvalidUserException
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.auth.auth
import com.google.firebase.auth.userProfileChangeRequest
import com.google.firebase.firestore.firestore
import com.google.firebase.firestore.toObjects
import com.google.firebase.storage.FirebaseStorage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import javax.inject.Inject


class FirebaseRepository @Inject constructor(
    private val context: Context
) : I_NetworkActions {

    private val auth = Firebase.auth
    private val firestore = Firebase.firestore


    override suspend fun signUp(email: String, pass: String): Result<Boolean> = try {
        auth.createUserWithEmailAndPassword(email, pass).await()
        Result.success(true)
    } catch (ex: Exception) {
        failureUnlessCancelled(ex)
    }

    override suspend fun verifyEmail(): Result<Boolean> {
        return try {
            val user = auth.currentUser
                ?: return Result.failure(IllegalStateException("User is not signed in"))
            user.sendEmailVerification().await()
            Result.success(true)
        } catch (ex: Exception) {
            failureUnlessCancelled(ex)
        }
    }


    override suspend fun signIn(email: String, pass: String): Result<IsSignedEnum> {
        return try {
            auth.signInWithEmailAndPassword(email, pass).await()
            val user = auth.currentUser
                ?: return Result.success(IsSignedEnum.IsNotSigned)
            Result.success(user.toSignedState())
        } catch (ex: Exception) {
            failureUnlessCancelled(ex)
        }
    }


    override suspend fun isSignedAsync(): IsSignedEnum = withContext(Dispatchers.IO) {
        val user = auth.currentUser
        if (user == null) return@withContext IsSignedEnum.IsNotSigned
        try {
            user.reload().await()
        } catch (e: FirebaseAuthInvalidUserException) {
            auth.signOut()
            return@withContext IsSignedEnum.IsNotSigned
        } catch (e: Exception) {
            if (e is CancellationException) throw e
          // i need to finish
        }
        user.toSignedState()
    }

    override suspend fun saveUserData(
        nickname: String,
        name: String,
        surname: String,
        imageUri: Uri?
    ): Result<Any> {
        return try {
            val user = auth.currentUser
                ?: return Result.failure(IllegalStateException("User is not authenticated"))
            val profileImageRef = FirebaseStorage.getInstance().reference
                .child("profileImages/${user.uid}.jpg")
            val imageUrl = if (imageUri != null) {
                profileImageRef.putFile(imageUri).await()
                profileImageRef.downloadUrl.await().toString()
            } else {
                ""
            }
            val profileRef = firestore.collection(COLLECTION_USERDATA).document(user.uid)
            val previousProfile = profileRef.get().await()
            val updatedProfile = hashMapOf(
                COLLECTION_USERDATA_USER_UID to user.uid,
                COLLECTION_USERDATA_NICKNAME to nickname,
                COLLECTION_USERDATA_NAME to name,
                COLLECTION_USERDATA_SURNAME to surname,
                COLLECTION_USERDATA_URL to imageUrl
            )
            profileRef.set(updatedProfile).await()
            try {
                user.updateProfile(userProfileChangeRequest { displayName = nickname }).await()
            } catch (profileUpdateError: Exception) {
                try {
                    if (previousProfile.exists()) {
                        profileRef.set(previousProfile.data ?: emptyMap<String, Any>()).await()
                    } else {
                        profileRef.delete().await()
                    }
                } catch (rollbackError: Exception) {
                    profileUpdateError.addSuppressed(rollbackError)
                }
                throw profileUpdateError
            }
            Result.success(true)
        } catch (ex: Exception) {
            failureUnlessCancelled(ex)
        }
    }

    override suspend fun fetchUserData(): Result<UserData?> {
        val userId = auth.currentUser?.uid
        return try {
            val document = userId?.let {
                firestore.collection(COLLECTION_USERDATA)
                    .document(it)
                    .get()
                    .await()
            }

            val userData = document?.toObject(UserData::class.java)
            Result.success(userData)
        } catch (ex: Exception) {
            failureUnlessCancelled(ex)
        }
    }


    override suspend fun fetchUserDataByID(userId: String): Result<UserData?> {
        return try {
            val document = userId?.let {
                firestore.collection(COLLECTION_USERDATA)
                    .document(it)
                    .get()
                    .await()
            }

            val userData = document?.toObject(UserData::class.java)
            Result.success(userData)
        } catch (ex: Exception) {
            failureUnlessCancelled(ex)
        }
    }

    override suspend fun fetchAccountData(): Result<UserData?> {
        val userId = auth.currentUser?.uid
        return try {
            val document = userId?.let {
                firestore.collection(COLLECTION_USERDATA)
                    .document(it)
                    .get()
                    .await()
            }

            val userData = document?.toObject(UserData::class.java)
            Result.success(userData)
        } catch (ex: Exception) {
            failureUnlessCancelled(ex)
        }
    }





    override suspend fun fetchChats(): Result<List<Chat>> {
        return try {
            val userUid = auth.currentUser?.uid
                ?: return Result.failure(IllegalStateException("User is not signed in"))
            val chatsCollection = firestore.collection(COLLECTION_CHATS)
            val asMember1 = chatsCollection.whereEqualTo(COLLECTION_CHATS_MEMBER1, userUid).get().await()
            val asMember2 = chatsCollection.whereEqualTo(COLLECTION_CHATS_MEMBER2, userUid).get().await()
            val legacyDocuments = (asMember1.documents + asMember2.documents)
                .distinctBy { it.id }
            val chats = legacyDocuments.mapNotNull { it.toObject(Chat::class.java) }
            legacyDocuments.forEach { document ->
                val chat = document.toObject(Chat::class.java) ?: return@forEach
                if (chat.chatId.isNotBlank() && document.id != chat.chatId) {
                    val canonicalDocument = chatsCollection.document(chat.chatId)
                    val firstMember = minOf(chat.member1UId, chat.member2UId)
                    val secondMember = maxOf(chat.member1UId, chat.member2UId)
                    canonicalDocument.set(
                        hashMapOf(
                            COLLECTION_CHAT_ID to chat.chatId,
                            COLLECTION_CHATS_MEMBER1 to firstMember,
                            COLLECTION_CHATS_MEMBER2 to secondMember,
                            COLLECTION_CHATS_LAST_MESSAGE to "No messages",
                            COLLECTION_CHATS_LAST_MESSAGE_TIMESTAMP to 0
                        )
                    ).await()
                    document.reference.delete().await()
                }
            }
            Result.success(chats.distinctBy { it.chatId })
        } catch (ex: Exception) {
            failureUnlessCancelled(ex)
        }
    }

    override suspend fun createChat(member2: String): Result<Boolean> {
        return try {
            val userId = auth.currentUser?.uid
                ?: return Result.failure(IllegalStateException("User is not signed in"))
            if (member2.isBlank() || member2 == userId) {
                return Result.failure(IllegalArgumentException("A chat requires another user"))
            }

            val chatsCollection = firestore.collection(COLLECTION_CHATS)
            val currentUserChats = chatsCollection.whereEqualTo(COLLECTION_CHATS_MEMBER1, userId).get().await()
            val chatsAsMember1 = currentUserChats.toObjects(Chat::class.java)
            val chatsAsMember2 = chatsCollection.whereEqualTo(COLLECTION_CHATS_MEMBER2, userId)
                .get().await().toObjects(Chat::class.java)
            val existingChat = (chatsAsMember1 + chatsAsMember2).firstOrNull {
                (it.member1UId == userId && it.member2UId == member2) ||
                    (it.member1UId == member2 && it.member2UId == userId)
            }
            if (existingChat != null) return Result.success(true)

            val firstMember = minOf(userId, member2)
            val secondMember = maxOf(userId, member2)
            val chatId = "${firstMember}_$secondMember"
            val chatData = hashMapOf(
                COLLECTION_CHAT_ID to chatId,
                COLLECTION_CHATS_MEMBER1 to firstMember,
                COLLECTION_CHATS_MEMBER2 to secondMember,
                COLLECTION_CHATS_LAST_MESSAGE to "No messages",
                COLLECTION_CHATS_LAST_MESSAGE_TIMESTAMP to 0
            )
            chatsCollection.document(chatId).set(chatData).await()
            Result.success(true)
        } catch (ex: Exception) {
            failureUnlessCancelled(ex)
        }
    }

    override suspend fun getChatName(item: Chat): Result<String> {
        return try {
            val userId = auth.currentUser?.uid
                ?: return Result.failure(IllegalStateException("User is not signed in"))
            val otherMemberId = when (userId) {
                item.member1UId -> item.member2UId
                item.member2UId -> item.member1UId
                else -> return Result.failure(IllegalAccessException("User is not a member of this chat"))
            }
            val user = fetchUserDataByID(otherMemberId).getOrThrow()
                ?: return Result.failure(NoSuchElementException("User profile not found"))
            Result.success(user.name)
        } catch (ex: Exception) {
            failureUnlessCancelled(ex)
        }
    }

    override suspend fun deleteChat(chatId: String): Result<Boolean> {
        return try {
            val userId = auth.currentUser?.uid
                ?: return Result.failure(IllegalStateException("User is not signed in"))
            val chatDocument = firestore.collection(COLLECTION_CHATS)
                .document(chatId).get().await()
            if (!chatDocument.exists()) {
                return Result.failure(NoSuchElementException("Chat not found"))
            }
            val isMember = chatDocument.getString(COLLECTION_CHATS_MEMBER1) == userId ||
                chatDocument.getString(COLLECTION_CHATS_MEMBER2) == userId
            if (!isMember) {
                return Result.failure(IllegalAccessException("User is not a member of this chat"))
            }

            val messagesCollection = firestore.collection(COLLECTION_MESSAGES)
            while (true) {
                val messages = messagesCollection
                    .whereEqualTo(COLLECTION_MESSAGES_CHAT_ID, chatId)
                    .limit(FIRESTORE_BATCH_LIMIT.toLong())
                    .get().await()
                if (messages.isEmpty) break
                val batch = firestore.batch()
                messages.documents.forEach { batch.delete(it.reference) }
                batch.commit().await()
            }

            chatDocument.reference.delete().await()
            Result.success(true)
        } catch (ex: Exception) {
            failureUnlessCancelled(ex)
        }
    }


    override suspend fun fetchContacts(): Result<List<Contact>> {
        return try {
            val userUid = auth.currentUser?.uid
                ?: return Result.failure(IllegalStateException("User is not signed in"))
            val contacts = firestore.collection(COLLECTION_CONTACTS)
                .whereEqualTo(COLLECTION_CONTACTS_CONTACT_WITH, userUid)
                .get().await().toObjects<Contact>()
            Result.success(contacts)
        } catch (ex: Exception) {
            failureUnlessCancelled(ex)
        }
    }

    override suspend fun addContact(item: UserData): Result<Boolean> {
        return try {
            val userId = auth.currentUser?.uid
                ?: return Result.failure(IllegalStateException("User is not signed in"))
            if (item.userUID.isBlank() || item.userUID == userId) {
                return Result.failure(IllegalArgumentException("Invalid contact"))
            }
            val contacts = firestore.collection(COLLECTION_CONTACTS)
            contacts.document(contactDocumentId(userId, item.userUID))
                .set(contactData(userId, item)).await()
            Result.success(true)
        } catch (ex: Exception) {
            failureUnlessCancelled(ex)
        }
    }

    override suspend fun searchContact(nickname: String): Result<List<UserData>> {
        return try {
            val userId = auth.currentUser?.uid
                ?: return Result.failure(IllegalStateException("User is not signed in"))
            if (nickname.isBlank()) return Result.success(emptyList())
            val users = firestore.collection(COLLECTION_USERDATA)
                .whereEqualTo(COLLECTION_USERDATA_NICKNAME, nickname.trim())
                .get().await().toObjects<UserData>()
                .filter { it.userUID != userId }
            Result.success(users)
        } catch (ex: Exception) {
            failureUnlessCancelled(ex)
        }
    }

    override suspend fun deleteContact(contactId: String): Result<Boolean> {
        return try {
            val userId = auth.currentUser?.uid
                ?: return Result.failure(IllegalStateException("User is not signed in"))

            val snapshot = firestore.collection(COLLECTION_CONTACTS)
                .whereEqualTo(COLLECTION_CONTACTS_CONTACT_WITH, userId)
                .get()
                .await()
            val targetDocuments = snapshot.documents.filter {
                it.getString(COLLECTION_CONTACTS_PROFILE_UID) == contactId
            }

            if (targetDocuments.isEmpty()) {
                return Result.failure(NoSuchElementException("Contact not found"))
            }

            firestore.batch().also { batch ->
                targetDocuments.forEach { batch.delete(it.reference) }
            }.commit().await()
            Result.success(true)
        } catch (ex: Exception) {
            failureUnlessCancelled(ex)
        }
    }


    companion object{

        private const val FIRESTORE_BATCH_LIMIT = 500

        private const val COLLECTION_USERDATA = "UserData"
        private const val COLLECTION_USERDATA_USER_UID = "userUID"
        private const val COLLECTION_USERDATA_NICKNAME = "nickname"
        private const val COLLECTION_USERDATA_NAME = "name"
        private const val COLLECTION_USERDATA_SURNAME = "surname"
        private const val COLLECTION_USERDATA_URL = "url"

        private const val COLLECTION_CHATS = "Chats"
        private const val COLLECTION_CHAT_NAME = "chatName"
        private const val COLLECTION_CHAT_ID = "chatId"
        private const val COLLECTION_CHATS_LAST_MESSAGE = "lastMessage"
        private const val COLLECTION_CHATS_LAST_MESSAGE_TIMESTAMP = "lastMessageTimestamp"
        private const val COLLECTION_CHATS_MEMBER1 = "member1UId"
        private const val COLLECTION_CHATS_MEMBER2 = "member2UId"

        private const val COLLECTION_CONTACTS = "Contacts"
        private const val COLLECTION_CONTACTS_CONTACT_WITH = "contactWith"
        private const val COLLECTION_CONTACTS_NAME = "name"
        private const val COLLECTION_CONTACTS_SURNAME = "surname"
        private const val COLLECTION_CONTACTS_NICKNAME = "nickname"
        private const val COLLECTION_CONTACTS_PROFILE_PHOTO_URL = "profileImageUrl"
        private const val COLLECTION_CONTACTS_PROFILE_UID = "userId"

        private const val COLLECTION_MESSAGES = "Messages"
        private const val COLLECTION_MESSAGE_ID = "messageId"
        private const val COLLECTION_MESSAGES_CHAT_ID = "chatId"
        private const val COLLECTION_MESSAGES_SENDER_ID = "senderId"
        private const val COLLECTION_MESSAGES_TIMESTAMP = "timestamp"
        private const val COLLECTION_MESSAGES_CONTENT = "content"
        private const val COLLECTION_MESSAGES_IS_READ = "isRead"
    }

    private fun contactDocumentId(ownerUid: String, contactUid: String): String =
        "${ownerUid}_$contactUid"

    private fun contactData(ownerUid: String, profile: UserData) = hashMapOf(
        COLLECTION_CONTACTS_CONTACT_WITH to ownerUid,
        COLLECTION_CONTACTS_NAME to profile.name,
        COLLECTION_CONTACTS_SURNAME to profile.surname,
        COLLECTION_CONTACTS_NICKNAME to profile.nickname,
        COLLECTION_CONTACTS_PROFILE_PHOTO_URL to profile.url,
        COLLECTION_CONTACTS_PROFILE_UID to profile.userUID
    )

    private fun FirebaseUser.toSignedState(): IsSignedEnum = when {
        !isEmailVerified -> IsSignedEnum.DoNotVerifyEmail
        displayName.isNullOrEmpty() -> IsSignedEnum.DoNotHaveNickname
        else -> IsSignedEnum.IsSigned
    }

    private fun <T> failureUnlessCancelled(exception: Exception): Result<T> {
        if (exception is CancellationException) throw exception
        return Result.failure(exception)
    }

}
