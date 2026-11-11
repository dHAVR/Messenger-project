package com.dar_hav_projects.messenger.session

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Debug
import com.dar_hav_projects.messenger.BuildConfig
import java.io.File
import java.security.MessageDigest

class AndroidSessionSignalSource(context: Context) {
    private val appContext = context.applicationContext

   
    fun sample(): List<SessionSignal> {
        val now = android.os.SystemClock.elapsedRealtime()
        return listOf(
            appSignature(now),
            installerSource(now),
            debuggableRelease(now),
            debugger(now),
            tracerPid(now),
            loadedHookLibrary(now),
            hookFrameworkMarker(now),
            rootMarker(now),
            testBuildKeys(now),
        )
    }

    private fun appSignature(now: Long): SessionSignal {
        val expected = BuildConfig.TRUSTED_SIGNER_SHA256.split(',')
            .map {
                it.trim().removePrefix("SHA256:").removePrefix("sha256:")
                    .filterNot { char -> char == ':' || char.isWhitespace() }.lowercase()
            }
            .filter(String::isNotEmpty)
        if (expected.isEmpty() || expected.any { !it.matches(Regex("[0-9a-f]{64}")) }) {
            return signal(SessionSignalSource.APP_SIGNATURE, SessionSignalLevel.UNKNOWN, now)
        }
        return runCatching {
            val packageInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                appContext.packageManager.getPackageInfo(
                    appContext.packageName,
                    PackageManager.GET_SIGNING_CERTIFICATES,
                )
            } else {
                @Suppress("DEPRECATION")
                appContext.packageManager.getPackageInfo(appContext.packageName, PackageManager.GET_SIGNATURES)
            }
            val currentSigners = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val signing = packageInfo.signingInfo ?: return@runCatching false
                signing.apkContentsSigners
            } else {
                @Suppress("DEPRECATION")
                packageInfo.signatures ?: emptyArray()
            }
            val actual = currentSigners.map { signature ->
                val digest = MessageDigest.getInstance("SHA-256").digest(signature.toByteArray())
                val fingerprint = digest.joinToString("") { "%02x".format(it) }
                digest.fill(0)
                fingerprint
            }.toSet()
            actual == expected.toSet()
        }.fold(
            onSuccess = { matches ->
                signal(
                    SessionSignalSource.APP_SIGNATURE,
                    if (matches) SessionSignalLevel.NORMAL else SessionSignalLevel.CRITICAL,
                    now,
                    1f,
                )
            },
            onFailure = { signal(SessionSignalSource.APP_SIGNATURE, SessionSignalLevel.UNKNOWN, now) },
        )
    }

    private fun installerSource(now: Long): SessionSignal {
        val expected = BuildConfig.TRUSTED_INSTALLER_PACKAGE.trim()
        if (expected.isEmpty()) return signal(SessionSignalSource.APP_INSTALL_SOURCE, SessionSignalLevel.UNKNOWN, now)
        return runCatching {
            val actual = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                appContext.packageManager.getInstallSourceInfo(appContext.packageName).installingPackageName
            } else {
                @Suppress("DEPRECATION")
                appContext.packageManager.getInstallerPackageName(appContext.packageName)
            }
            when {
                actual == expected -> SessionSignalLevel.NORMAL
                else -> SessionSignalLevel.SUSPICIOUS
            }
        }.getOrDefault(SessionSignalLevel.UNKNOWN).let {
            signal(SessionSignalSource.APP_INSTALL_SOURCE, it, now, if (it == SessionSignalLevel.SUSPICIOUS) .7f else 1f)
        }
    }

    private fun debuggableRelease(now: Long): SessionSignal {
        if (BuildConfig.DEBUG) {
            return signal(SessionSignalSource.APP_DEBUGGABLE, SessionSignalLevel.UNKNOWN, now)
        }
        val debuggable = runCatching {
            val info = appContext.packageManager.getApplicationInfo(appContext.packageName, 0)
            info.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0
        }.getOrNull() ?: return signal(SessionSignalSource.APP_DEBUGGABLE, SessionSignalLevel.UNKNOWN, now)
        
        return signal(
            SessionSignalSource.APP_DEBUGGABLE,
            if (debuggable) SessionSignalLevel.SUSPICIOUS else SessionSignalLevel.NORMAL,
            now,
            if (debuggable) .9f else 1f,
        )
    }

    private fun debugger(now: Long): SessionSignal {
        val attached = Debug.isDebuggerConnected() || Debug.waitingForDebugger()
        return signal(
            SessionSignalSource.DEBUGGER,
            if (attached && !BuildConfig.DEBUG) SessionSignalLevel.CRITICAL
            else if (attached) SessionSignalLevel.SUSPICIOUS else SessionSignalLevel.NORMAL,
            now,
            if (attached) .9f else 1f,
        )
    }

    private fun tracerPid(now: Long): SessionSignal {
        val tracer = runCatching {
            File("/proc/self/status").useLines { lines ->
                lines.firstOrNull { it.startsWith("TracerPid:") }
                    ?.substringAfter(':')?.trim()?.toIntOrNull()
            }
        }.getOrNull() ?: return signal(SessionSignalSource.TRACER_PID, SessionSignalLevel.UNKNOWN, now)
        val attached = tracer > 0
        return signal(
            SessionSignalSource.TRACER_PID,
            if (attached && !BuildConfig.DEBUG) SessionSignalLevel.CRITICAL
            else if (attached) SessionSignalLevel.SUSPICIOUS else SessionSignalLevel.NORMAL,
            now,
            if (attached) .95f else 1f,
        )
    }

    private fun loadedHookLibrary(now: Long): SessionSignal {
        val suspicious = runCatching {
            File("/proc/self/maps").useLines { lines ->
                lines.any { line -> HOOK_LIBRARY_MARKERS.any { marker -> line.contains(marker, ignoreCase = true) } }
            }
        }.getOrElse {
            return signal(SessionSignalSource.HOOK_LIBRARY, SessionSignalLevel.UNKNOWN, now)
        }
        return signal(
            SessionSignalSource.HOOK_LIBRARY,
            if (suspicious) SessionSignalLevel.SUSPICIOUS else SessionSignalLevel.NORMAL,
            now,
            if (suspicious) .9f else .65f,
        )
    }

    private fun hookFrameworkMarker(now: Long): SessionSignal {
        val checks = HOOK_FRAMEWORK_MARKERS.map { path -> runCatching { File(path).exists() } }
        if (checks.all { it.isFailure }) {
            return signal(SessionSignalSource.HOOK_FRAMEWORK_MARKER, SessionSignalLevel.UNKNOWN, now)
        }
        val present = checks.any { it.getOrDefault(false) }
        return signal(
            SessionSignalSource.HOOK_FRAMEWORK_MARKER,
            if (present) SessionSignalLevel.SUSPICIOUS else SessionSignalLevel.UNKNOWN,
            now,
            if (present) .7f else 0f,
        )
    }

    private fun rootMarker(now: Long): SessionSignal {
        val checks = ROOT_MARKERS.map { path -> runCatching { File(path).exists() } }
        if (checks.all { it.isFailure }) {
            return signal(SessionSignalSource.ROOT_MARKER, SessionSignalLevel.UNKNOWN, now)
        }
        val present = checks.any { it.getOrDefault(false) }
        return signal(
            SessionSignalSource.ROOT_MARKER,
            if (present) SessionSignalLevel.SUSPICIOUS else SessionSignalLevel.UNKNOWN,
            now,
            if (present) .65f else 0f,
        )
    }

    private fun testBuildKeys(now: Long): SessionSignal {
        val testKeys = Build.TAGS?.contains("test-keys", ignoreCase = true) == true
        return signal(
            SessionSignalSource.TEST_BUILD_KEYS,
            if (testKeys) SessionSignalLevel.SUSPICIOUS else SessionSignalLevel.NORMAL,
            now,
            if (testKeys) .65f else .55f,
        )
    }

    private fun signal(
        source: SessionSignalSource,
        level: SessionSignalLevel,
        now: Long,
        confidence: Float = 0f,
    ) = SessionSignal(source, level, now, confidence)

    companion object {
        private val ROOT_MARKERS = listOf(
            "/system/bin/su", "/system/xbin/su", "/sbin/su", "/system/app/Superuser.apk",
            "/system/bin/.ext/.su", "/system/usr/we-need-root/su", "/data/adb/magisk",
        )
        private val HOOK_LIBRARY_MARKERS = listOf("frida", "xposed", "lsposed", "substrate", "zygisk", "riru")
        private val HOOK_FRAMEWORK_MARKERS = listOf(
            "/data/adb/lspd", "/data/adb/modules/riru", "/system/framework/XposedBridge.jar",
            "/system/lib/libsubstrate.so", "/system/lib64/libsubstrate.so", "/data/local/tmp/frida-server",
        )
    }
}
