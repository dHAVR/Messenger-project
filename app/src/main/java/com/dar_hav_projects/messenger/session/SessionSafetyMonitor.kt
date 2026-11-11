package com.dar_hav_projects.messenger.session

class SessionSafetyMonitor(private val clock: () -> Long) {
    private val latest = mutableMapOf<SessionSignalSource, SessionSignal>()
    var state: SessionRiskState = SessionRiskState.NORMAL
        private set

    fun update(signal: SessionSignal): SessionRiskState {
        val now = clock()
        if (!signal.confidence.isFinite() || signal.confidence !in 0f..1f ||
            signal.observedAt < 0L || signal.observedAt > now + MAX_FUTURE_SKEW_MS) {
            return evaluate()
        }
        if (latest[signal.source]?.level == SessionSignalLevel.CRITICAL &&
            signal.level != SessionSignalLevel.CRITICAL) {
            return evaluate()
        }
        if (signal.level == SessionSignalLevel.UNKNOWN) {
            val existing = latest[signal.source]
            
            if (existing?.level != SessionSignalLevel.SUSPICIOUS ||
                now - existing.observedAt > SessionPolicy.SIGNAL_FRESH_MS) {
                latest[signal.source] = signal
            }
        } else latest[signal.source] = signal
        return evaluate()
    }

    fun evaluate(): SessionRiskState {
        val now = clock()
        latest.entries.removeAll { (_, signal) ->
            signal.level != SessionSignalLevel.CRITICAL &&
                now - signal.observedAt > SessionPolicy.SIGNAL_FRESH_MS
        }
        val byScenario = suspiciousSourcesByScenario()
        state = when {
            latest.values.any { it.level == SessionSignalLevel.CRITICAL } -> SessionRiskState.DANGEROUS
            latest.values.any { it.level == SessionSignalLevel.SUSPICIOUS &&
                it.source in setOf(SessionSignalSource.SCREEN_RECORDING,
                    SessionSignalSource.PLAY_CAPTURE_RISK, SessionSignalSource.OBSCURED_TOUCH) } -> SessionRiskState.SUSPICIOUS
            byScenario.values.any { it.size >= REQUIRED_SOURCES_PER_SCENARIO } -> SessionRiskState.SUSPICIOUS
            byScenario.isNotEmpty() -> SessionRiskState.WARNING
            else -> SessionRiskState.NORMAL
        }
        return state
    }

    
    fun warnings(): Map<SessionAttackScenario, Set<SessionSignalSource>> {
        evaluate()
        return suspiciousSourcesByScenario()
    }

    fun snapshot(): Map<SessionSignalSource, SessionSignalLevel> {
        evaluate()
        return SessionSignalSource.values().associateWith { source ->
            latest[source]?.level ?: SessionSignalLevel.UNKNOWN
        }
    }

    fun clear() {
        latest.clear()
        state = SessionRiskState.NORMAL
    }

    private fun suspiciousSourcesByScenario(): Map<SessionAttackScenario, Set<SessionSignalSource>> =
        latest.values.asSequence()
            .filter {
                it.level == SessionSignalLevel.SUSPICIOUS &&
                    it.confidence >= MIN_FUSION_CONFIDENCE &&
                    it.source.participatesInFusion &&
                    it.source.scenario.participatesInFusion
            }
            .groupBy { it.source.scenario }
            .mapValues { (_, signals) -> signals.mapTo(mutableSetOf()) { it.source } }

    private companion object {
        const val MIN_FUSION_CONFIDENCE = 0.55f
        const val REQUIRED_SOURCES_PER_SCENARIO = 2
        const val MAX_FUTURE_SKEW_MS = 1_000L
    }
}
