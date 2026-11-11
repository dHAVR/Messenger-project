package com.dar_hav_projects.messenger.session

import android.content.Context
import android.os.SystemClock
import com.dar_hav_projects.messenger.BuildConfig
import com.google.android.play.core.integrity.IntegrityManagerFactory
import com.google.android.play.core.integrity.StandardIntegrityManager
import com.google.firebase.functions.FirebaseFunctions
import com.google.firebase.functions.FirebaseFunctionsException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

interface SessionIntegrityAttestor {
    val requiresAdmission: Boolean get() = false
    suspend fun attest(session: SessionDescriptor): List<SessionSignal>
}


class FirebasePlayIntegrityAttestor(
    context: Context,
    private val functions: FirebaseFunctions,
    private val cloudProjectNumber: Long,
) : SessionIntegrityAttestor {
    override val requiresAdmission: Boolean = true
    private val appContext = context.applicationContext
    private val providerMutex = Mutex()
    private var tokenProvider: StandardIntegrityManager.StandardIntegrityTokenProvider? = null

    override suspend fun attest(session: SessionDescriptor): List<SessionSignal> {
        val now = SystemClock.elapsedRealtime()
        if (cloudProjectNumber <= 0L || BuildConfig.DEBUG) return unknownSignals(now)

        return try {
            val challengeResult = functions.getHttpsCallable("createSessionIntegrityChallenge")
                .call(mapOf("chatId" to session.chatId, "sessionId" to session.sessionId))
                .await().data.asStringMap()
            val challengeId = challengeResult["challengeId"] as? String ?: error("Missing integrity challenge ID")
            val challenge = challengeResult["challenge"] as? String ?: error("Missing integrity challenge")
            val requestHash = challengeResult["requestHash"] as? String ?: error("Missing integrity request hash")

            val token = requestIntegrityToken(requestHash)

            val verdict = functions.getHttpsCallable("verifySessionIntegrity")
                .call(
                    mapOf(
                        "chatId" to session.chatId,
                        "sessionId" to session.sessionId,
                        "challengeId" to challengeId,
                        "challenge" to challenge,
                        "integrityToken" to token,
                    ),
                ).await().data.asStringMap()

            listOf(
                statusSignal(SessionSignalSource.PLAY_APP_INTEGRITY, verdict["appStatus"], SystemClock.elapsedRealtime()),
                statusSignal(SessionSignalSource.PLAY_DEVICE_INTEGRITY, verdict["deviceStatus"], SystemClock.elapsedRealtime()),
                statusSignal(SessionSignalSource.PLAY_CAPTURE_RISK, verdict["captureStatus"], SystemClock.elapsedRealtime()),
                statusSignal(SessionSignalSource.PLAY_OVERLAY_RISK, verdict["overlayStatus"], SystemClock.elapsedRealtime()),
            )
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: FirebaseFunctionsException) {
            val wasRejected = (exception.details as? Map<*, *>)?.get("integrityRejected") == true
            if (wasRejected) {
                listOf(
                    SessionSignal(
                        SessionSignalSource.PLAY_APP_INTEGRITY,
                        SessionSignalLevel.CRITICAL,
                        SystemClock.elapsedRealtime(),
                        1f,
                    ),
                    SessionSignal(
                        SessionSignalSource.PLAY_DEVICE_INTEGRITY,
                        SessionSignalLevel.UNKNOWN,
                        SystemClock.elapsedRealtime(),
                        0f,
                    ),
                    SessionSignal(
                        SessionSignalSource.PLAY_CAPTURE_RISK,
                        SessionSignalLevel.UNKNOWN,
                        SystemClock.elapsedRealtime(),
                        0f,
                    ),
                    SessionSignal(
                        SessionSignalSource.PLAY_OVERLAY_RISK,
                        SessionSignalLevel.UNKNOWN,
                        SystemClock.elapsedRealtime(),
                        0f,
                    ),
                )
            } else {
                unknownSignals(SystemClock.elapsedRealtime())
            }
        } catch (_: Exception) {
          
            unknownSignals(SystemClock.elapsedRealtime())
        }
    }

    private fun statusSignal(source: SessionSignalSource, raw: Any?, observedAt: Long): SessionSignal {
        val level = when (raw as? String) {
            "pass" -> SessionSignalLevel.NORMAL
            "fail" -> SessionSignalLevel.SUSPICIOUS
            else -> SessionSignalLevel.UNKNOWN
        }
        return SessionSignal(source, level, observedAt, if (level == SessionSignalLevel.UNKNOWN) 0f else 1f)
    }

    private suspend fun requestIntegrityToken(requestHash: String): String = providerMutex.withLock {
        val manager = IntegrityManagerFactory.createStandard(appContext)
        val request = StandardIntegrityManager.StandardIntegrityTokenRequest.builder()
            .setRequestHash(requestHash)
            .build()
        val provider = tokenProvider ?: manager.prepareIntegrityToken(
            StandardIntegrityManager.PrepareIntegrityTokenRequest.builder()
                .setCloudProjectNumber(cloudProjectNumber)
                .build(),
        ).await().also { tokenProvider = it }
        try {
            provider.request(request).await().token()
        } catch (firstFailure: Exception) {
            if (firstFailure is CancellationException) throw firstFailure
            tokenProvider = null
            val refreshedProvider = manager.prepareIntegrityToken(
                StandardIntegrityManager.PrepareIntegrityTokenRequest.builder()
                    .setCloudProjectNumber(cloudProjectNumber)
                    .build(),
            ).await().also { tokenProvider = it }
            refreshedProvider.request(request).await().token()
        }
    }

    private fun unknownSignals(observedAt: Long) = listOf(
        SessionSignal(SessionSignalSource.PLAY_APP_INTEGRITY, SessionSignalLevel.UNKNOWN, observedAt, 0f),
        SessionSignal(SessionSignalSource.PLAY_DEVICE_INTEGRITY, SessionSignalLevel.UNKNOWN, observedAt, 0f),
        SessionSignal(SessionSignalSource.PLAY_CAPTURE_RISK, SessionSignalLevel.UNKNOWN, observedAt, 0f),
        SessionSignal(SessionSignalSource.PLAY_OVERLAY_RISK, SessionSignalLevel.UNKNOWN, observedAt, 0f),
    )

    private fun Any?.asStringMap(): Map<String, Any?> =
        (this as? Map<*, *>)?.entries?.mapNotNull { (key, value) ->
            (key as? String)?.let { it to value }
        }?.toMap() ?: error("Invalid integrity response")
}
