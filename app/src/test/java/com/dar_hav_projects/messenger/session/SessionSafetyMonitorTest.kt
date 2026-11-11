package com.dar_hav_projects.messenger.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionSafetyMonitorTest {
    private var time = 10_000L
    private val monitor = SessionSafetyMonitor { time }

    private fun signal(
        source: SessionSignalSource,
        level: SessionSignalLevel,
        confidence: Float = 1f,
        at: Long = time,
    ) = SessionSignal(source, level, at, confidence)

    @Test fun eachFusionAttackScenarioHasAtLeastTwoDistinctObservationSources() {
        SessionAttackScenario.values().filter { it.participatesInFusion }.forEach { scenario ->
            val sources = SessionSignalSource.values().count { it.scenario == scenario }
            assertTrue("$scenario has only $sources source(s)", sources >= 2)
        }
    }

    @Test fun oneSignalInAScenarioProducesWarningButDoesNotPause() {
        assertEquals(SessionRiskState.WARNING,
            monitor.update(signal(SessionSignalSource.DEBUGGER, SessionSignalLevel.SUSPICIOUS)))
        assertEquals(setOf(SessionAttackScenario.RUNTIME_INSTRUMENTATION), monitor.warnings().keys)
    }

    @Test fun twoDistinctSourcesInSameScenarioPause() {
        monitor.update(signal(SessionSignalSource.DEBUGGER, SessionSignalLevel.SUSPICIOUS))
        assertEquals(SessionRiskState.SUSPICIOUS,
            monitor.update(signal(SessionSignalSource.HOOK_LIBRARY, SessionSignalLevel.SUSPICIOUS)))
    }

    @Test fun warningsFromDifferentScenariosDoNotCombine() {
        monitor.update(signal(SessionSignalSource.DEBUGGER, SessionSignalLevel.SUSPICIOUS))
        assertEquals(SessionRiskState.WARNING,
            monitor.update(signal(SessionSignalSource.ROOT_MARKER, SessionSignalLevel.SUSPICIOUS)))
        assertEquals(2, monitor.warnings().size)
    }

    @Test fun repeatedObservationFromSameSourceCountsOnce() {
        monitor.update(signal(SessionSignalSource.DEBUGGER, SessionSignalLevel.SUSPICIOUS))
        assertEquals(SessionRiskState.WARNING,
            monitor.update(signal(SessionSignalSource.DEBUGGER, SessionSignalLevel.SUSPICIOUS)))
    }

    @Test fun healthSignalsDoNotCorroborateAnAttack() {
        monitor.update(signal(SessionSignalSource.DEBUGGER, SessionSignalLevel.SUSPICIOUS))
        assertEquals(SessionRiskState.WARNING,
            monitor.update(signal(SessionSignalSource.PEER_LIVENESS, SessionSignalLevel.SUSPICIOUS)))
        assertFalse(monitor.warnings().containsKey(SessionAttackScenario.SESSION_HEALTH))
    }

    @Test fun lowConfidenceAndUnknownSignalsDoNotCreateWarnings() {
        monitor.update(signal(SessionSignalSource.DEBUGGER, SessionSignalLevel.SUSPICIOUS, .54f))
        assertEquals(SessionRiskState.NORMAL,
            monitor.update(signal(SessionSignalSource.HOOK_LIBRARY, SessionSignalLevel.SUSPICIOUS, .54f)))
        assertEquals(SessionRiskState.NORMAL,
            monitor.update(signal(SessionSignalSource.DEBUGGER, SessionSignalLevel.UNKNOWN)))
    }

    @Test fun unknownSampleDoesNotImmediatelyEraseRecentSuspiciousObservation() {
        monitor.update(signal(SessionSignalSource.DEBUGGER, SessionSignalLevel.SUSPICIOUS))
        assertEquals(SessionRiskState.WARNING,
            monitor.update(signal(SessionSignalSource.DEBUGGER, SessionSignalLevel.UNKNOWN)))
    }

    @Test fun warningExpiresAndNormalSignalClearsItsSource() {
        monitor.update(signal(SessionSignalSource.DEBUGGER, SessionSignalLevel.SUSPICIOUS))
        monitor.update(signal(SessionSignalSource.HOOK_LIBRARY, SessionSignalLevel.SUSPICIOUS))
        assertEquals(SessionRiskState.SUSPICIOUS, monitor.state)
        time += SessionPolicy.SIGNAL_FRESH_MS + 1
        assertEquals(SessionRiskState.NORMAL, monitor.evaluate())

        monitor.update(signal(SessionSignalSource.DEBUGGER, SessionSignalLevel.SUSPICIOUS))
        monitor.update(signal(SessionSignalSource.HOOK_LIBRARY, SessionSignalLevel.SUSPICIOUS))
        assertEquals(SessionRiskState.WARNING,
            monitor.update(signal(SessionSignalSource.DEBUGGER, SessionSignalLevel.NORMAL)))
        assertEquals(SessionRiskState.NORMAL,
            monitor.update(signal(SessionSignalSource.HOOK_LIBRARY, SessionSignalLevel.NORMAL)))
    }

    @Test fun criticalSignalIsDangerousUntilExplicitlyCleared() {
        assertEquals(SessionRiskState.DANGEROUS,
            monitor.update(signal(SessionSignalSource.AEAD_AUTH, SessionSignalLevel.CRITICAL)))
        time += SessionPolicy.SIGNAL_FRESH_MS * 10
        assertEquals(SessionRiskState.DANGEROUS, monitor.evaluate())
        assertEquals(SessionRiskState.DANGEROUS,
            monitor.update(signal(SessionSignalSource.AEAD_AUTH, SessionSignalLevel.NORMAL)))
        monitor.clear()
        assertEquals(SessionRiskState.NORMAL, monitor.evaluate())
    }

    @Test fun recordingAndObscuredTouchPauseWithoutCorroboration() {
        for (source in listOf(SessionSignalSource.SCREEN_RECORDING,
            SessionSignalSource.PLAY_CAPTURE_RISK, SessionSignalSource.OBSCURED_TOUCH)) {
            monitor.clear()
            assertEquals(SessionRiskState.SUSPICIOUS,
                monitor.update(signal(source, SessionSignalLevel.SUSPICIOUS)))
        }
    }

    @Test fun criticalDebuggerEndsWithoutAnotherSource() {
        assertEquals(SessionRiskState.DANGEROUS,
            monitor.update(signal(SessionSignalSource.DEBUGGER, SessionSignalLevel.CRITICAL)))
    }

    @Test fun malformedAndFutureSignalsAreIgnored() {
        assertEquals(SessionRiskState.NORMAL, monitor.update(
            signal(SessionSignalSource.DEBUGGER, SessionSignalLevel.SUSPICIOUS, Float.NaN),
        ))
        assertEquals(SessionRiskState.NORMAL, monitor.update(
            signal(SessionSignalSource.DEBUGGER, SessionSignalLevel.SUSPICIOUS, at = time + 1_001),
        ))
    }
}
