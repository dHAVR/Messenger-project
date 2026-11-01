package com.dar_hav_projects.messenger

import android.os.Bundle
import android.os.Build
import android.os.SystemClock
import android.annotation.TargetApi
import android.app.Activity
import android.view.MotionEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.core.view.WindowCompat
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.dar_hav_projects.messenger.domens.actions.I_NetworkActions
import com.dar_hav_projects.messenger.domens.models.IsSignedEnum
import com.dar_hav_projects.messenger.session.SessionSignal
import com.dar_hav_projects.messenger.session.SessionSignalLevel
import com.dar_hav_projects.messenger.session.SessionSignalSource
import com.dar_hav_projects.messenger.session.SessionPolicy
import com.dar_hav_projects.messenger.ui.screens.OnBoardingScreen
import com.dar_hav_projects.messenger.ui.screens.Splash
import com.dar_hav_projects.messenger.ui.screens.AppLockScreen
import com.dar_hav_projects.messenger.ui.screens.home.MainScreen
import com.dar_hav_projects.messenger.ui.screens.signInUp.SignInScreen
import com.dar_hav_projects.messenger.ui.screens.signInUp.SignUpScreen
import com.dar_hav_projects.messenger.ui.screens.signInUp.UserInfoScreen
import com.dar_hav_projects.messenger.ui.screens.signInUp.VerifyEmailScreen
import com.dar_hav_projects.messenger.ui.theme.MessengerTheme
import com.dar_hav_projects.messenger.utils.Routes
import com.dar_hav_projects.messenger.utils.LocalAppPreferences
import com.dar_hav_projects.messenger.utils.appComponent
import kotlinx.coroutines.delay
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.inject.Inject
import java.util.concurrent.Executor
import java.util.function.Consumer

class MainActivity : ComponentActivity() {
    private lateinit var navController: NavHostController
    private var authRouteJob: Job? = null
    private var screenRecordingMonitor: Job? = null
    private var screenCaptureCallback: Any? = null
    private var screenRecordingCallback: Consumer<Int>? = null
    private var overlayProtectionActive = false
    private var screenRecordingVisible: Boolean? = null

    @Inject
    lateinit var networkActions: I_NetworkActions

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            overlayProtectionActive = runCatching {
                window.setHideOverlayWindows(true)
                true
            }.getOrDefault(false)
        }
        reportOverlayProtection()
        WindowCompat.setDecorFitsSystemWindows(window, false)
        this.appComponent().inject(this)
        enableEdgeToEdge()
        setContent {
            MessengerTheme {
                val localPreferences = remember { LocalAppPreferences(applicationContext) }
                var pinEnabled by remember { mutableStateOf(localPreferences.hasPin()) }
                var unlocked by remember { mutableStateOf(!pinEnabled) }
                val lifecycleOwner = LocalLifecycleOwner.current
                DisposableEffect(lifecycleOwner, pinEnabled) {
                    val observer = LifecycleEventObserver { _, event ->
                        if (event == Lifecycle.Event.ON_STOP && pinEnabled) unlocked = false
                    }
                    lifecycleOwner.lifecycle.addObserver(observer)
                    onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
                }
                val nextRoute = remember { mutableStateOf(Routes.Splash.name) }
                LaunchedEffect(Unit) {
                    delay(2000L)
                    val isSigned = networkActions.isSignedAsync()
                    nextRoute.value = when (isSigned) {
                        IsSignedEnum.IsSigned -> Routes.Main.name
                        IsSignedEnum.IsNotSigned -> Routes.OnBoarding.name
                        IsSignedEnum.DoNotHaveNickname -> Routes.UserInfo.name
                        IsSignedEnum.DoNotVerifyEmail -> Routes.VerifyEmail.name
                    }
                }
                navController = rememberNavController()
                Box(modifier = Modifier.fillMaxSize().systemBarsPadding()) {
                    NavHost(navController = navController, startDestination = nextRoute.value){
                            composable(Routes.SignIn.name) {
                                SignInScreen(){ route ->
                                    navigateToRoot(route)
                                }
                            }
                            composable(Routes.SignUp.name){
                                SignUpScreen(){ route ->
                                    navigateToRoot(route)
                                }
                            }
                            composable(Routes.Main.name) {
                                MainScreen(navController) { enabled ->
                                    pinEnabled = enabled
                                    unlocked = true
                                }
                            }

                            composable(Routes.OnBoarding.name){
                                OnBoardingScreen(){ route ->
                                    navigateToRoot(route)
                                }
                            }

                            composable(Routes.UserInfo.name){
                                UserInfoScreen(){ route ->
                                    navigateToRoot(route)
                                }
                            }

                            composable(Routes.VerifyEmail.name){
                                VerifyEmailScreen(){ route ->
                                    navigateToRoot(route)
                                }
                            }

                            composable(Routes.Splash.name){
                                Splash()
                            }

                    }
                    if (pinEnabled && !unlocked) {
                        AppLockScreen { pin, complete ->
                            lifecycleScope.launch(Dispatchers.IO) {
                                val verified = localPreferences.verifyPin(pin.toCharArray())
                                withContext(Dispatchers.Main) {
                                    if (verified) unlocked = true
                                    complete(verified)
                                }
                            }
                        }
                    }
                }

            }
        }
    }

    override fun onResume() {
        super.onResume()
        (application as MessengerApp).sessions.reportSignal(
            SessionSignal(SessionSignalSource.ACTIVITY, SessionSignalLevel.NORMAL, SystemClock.elapsedRealtime(), 1f),
        )
        reportOverlayProtection()
        if (this::navController.isInitialized) {
            authRouteJob?.cancel()
            authRouteJob = lifecycleScope.launch {
                val currentRoute = navController.currentBackStackEntry?.destination?.route
                val isSigned = networkActions.isSignedAsync()

                val nextRoute = when (isSigned) {
                    IsSignedEnum.IsSigned -> Routes.Main.name
                    IsSignedEnum.DoNotHaveNickname -> Routes.UserInfo.name
                    IsSignedEnum.DoNotVerifyEmail -> Routes.VerifyEmail.name
                    else -> Routes.SignIn.name
                }

                val currentAreaMatches = when (nextRoute) {
                    Routes.Main.name -> currentRoute in setOf(
                        Routes.Main.name,
                        Routes.ChatsList.name,
                        Routes.Account.name,
                        Routes.ContactsList.name,
                        Routes.SearchContact.name,
                        Routes.LocalSearch.name,
                        "${Routes.Chat.name}/{chatID}"
                    )
                    Routes.OnBoarding.name -> currentRoute in setOf(
                        Routes.OnBoarding.name,
                        Routes.SignIn.name,
                        Routes.SignUp.name
                    )
                    else -> currentRoute == nextRoute
                }

                if (!currentAreaMatches) {
                    navigateToRoot(nextRoute)
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        if (Build.VERSION.SDK_INT >= 34) registerScreenshotObserver()
        if (Build.VERSION.SDK_INT >= 35) registerScreenRecordingObserver()
        else reportObservation(SessionSignalSource.SCREEN_RECORDING, SessionSignalLevel.UNKNOWN, 0f)
    }

    override fun onStop() {
        screenRecordingMonitor?.cancel()
        screenRecordingMonitor = null
        unregisterScreenshotObserver()
        unregisterScreenRecordingObserver()
        (application as MessengerApp).sessions.reportSignal(
            SessionSignal(SessionSignalSource.ACTIVITY, SessionSignalLevel.SUSPICIOUS, SystemClock.elapsedRealtime(), 1f),
        )
        (application as MessengerApp).sessions.end("The session ended because the app left the foreground.")
        super.onStop()
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        val obscured = event.flags and (
            MotionEvent.FLAG_WINDOW_IS_OBSCURED or MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED
        ) != 0
        val startsTouch = event.actionMasked == MotionEvent.ACTION_DOWN ||
            event.actionMasked == MotionEvent.ACTION_POINTER_DOWN
        if (startsTouch) {
            val now = SystemClock.elapsedRealtime()
            (application as MessengerApp).sessions.reportSignal(
                SessionSignal(
                    SessionSignalSource.OBSCURED_TOUCH,
                    if (obscured) SessionSignalLevel.SUSPICIOUS else SessionSignalLevel.NORMAL,
                    now,
                    if (obscured) 0.8f else 1f,
                ),
            )
        }
        if (obscured) return false
        return super.dispatchTouchEvent(event)
    }

    @TargetApi(34)
    private fun registerScreenshotObserver() {
        val registered = runCatching {
            val callback = Activity.ScreenCaptureCallback {
                reportObservation(SessionSignalSource.SCREENSHOT_ATTEMPT, SessionSignalLevel.SUSPICIOUS, .98f)
            }
            registerScreenCaptureCallback(mainExecutor, callback)
            screenCaptureCallback = callback
        }.isSuccess
        if (!registered) reportObservation(SessionSignalSource.SCREENSHOT_ATTEMPT, SessionSignalLevel.UNKNOWN, 0f)
    }

    @TargetApi(34)
    private fun unregisterScreenshotObserver() {
        if (Build.VERSION.SDK_INT < 34) return
        val callback = screenCaptureCallback as? Activity.ScreenCaptureCallback ?: return
        runCatching { unregisterScreenCaptureCallback(callback) }
        screenCaptureCallback = null
    }

    @TargetApi(35)
    private fun registerScreenRecordingObserver() {
        val registered = runCatching {
            val manager = getSystemService(WINDOW_SERVICE) as WindowManager
            val callback = Consumer<Int> { state ->
                screenRecordingVisible = state == SCREEN_RECORDING_VISIBLE
                reportObservation(
                    SessionSignalSource.SCREEN_RECORDING,
                    if (state == SCREEN_RECORDING_VISIBLE) SessionSignalLevel.SUSPICIOUS else SessionSignalLevel.NORMAL,
                    if (state == SCREEN_RECORDING_VISIBLE) .99f else 1f,
                )
            }
            val method = manager.javaClass.getMethod(
                "addScreenRecordingCallback", Executor::class.java, Consumer::class.java,
            )
            val initialState = method.invoke(manager, mainExecutor, callback) as Int
            screenRecordingCallback = callback
            screenRecordingVisible = initialState == SCREEN_RECORDING_VISIBLE
            reportObservation(
                SessionSignalSource.SCREEN_RECORDING,
                if (initialState == SCREEN_RECORDING_VISIBLE) SessionSignalLevel.SUSPICIOUS else SessionSignalLevel.NORMAL,
                if (initialState == SCREEN_RECORDING_VISIBLE) .99f else 1f,
            )
        }.isSuccess
        if (!registered) reportObservation(SessionSignalSource.SCREEN_RECORDING, SessionSignalLevel.UNKNOWN, 0f)
        else {
            screenRecordingMonitor?.cancel()
            screenRecordingMonitor = lifecycleScope.launch {
                while (true) {
                    delay(SessionPolicy.SIGNAL_SAMPLE_MS)
                    reportCurrentScreenRecordingState()
                }
            }
        }
    }

    private fun unregisterScreenRecordingObserver() {
        val callback = screenRecordingCallback
        screenRecordingCallback = null
        screenRecordingVisible = null
        reportObservation(SessionSignalSource.SCREEN_RECORDING, SessionSignalLevel.UNKNOWN, 0f)
        if (callback != null) {
            runCatching {
                val manager = getSystemService(WINDOW_SERVICE) as WindowManager
                manager.javaClass.getMethod("removeScreenRecordingCallback", Consumer::class.java)
                    .invoke(manager, callback)
            }
        }
    }

    private fun reportObservation(source: SessionSignalSource, level: SessionSignalLevel, confidence: Float) {
        (application as MessengerApp).sessions.reportSignal(
            SessionSignal(source, level, SystemClock.elapsedRealtime(), confidence),
        )
    }

    private fun reportOverlayProtection() {
        val level = when {
            Build.VERSION.SDK_INT < Build.VERSION_CODES.S -> SessionSignalLevel.UNKNOWN
            overlayProtectionActive -> SessionSignalLevel.NORMAL
            else -> SessionSignalLevel.SUSPICIOUS
        }
        reportObservation(
            SessionSignalSource.OVERLAY_PROTECTION,
            level,
            if (level == SessionSignalLevel.UNKNOWN) 0f else 1f,
        )
    }

    private fun reportCurrentScreenRecordingState() {
        val visible = screenRecordingVisible ?: run {
            reportObservation(SessionSignalSource.SCREEN_RECORDING, SessionSignalLevel.UNKNOWN, 0f)
            return
        }
        reportObservation(
            SessionSignalSource.SCREEN_RECORDING,
            if (visible) SessionSignalLevel.SUSPICIOUS else SessionSignalLevel.NORMAL,
            if (visible) .99f else 1f,
        )
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        (application as MessengerApp).sessions.interact()
    }

    private fun navigateToRoot(route: String) {
        navController.navigate(route) {
            popUpTo(navController.graph.id) { inclusive = true }
            launchSingleTop = true
        }
    }


}

private const val SCREEN_RECORDING_VISIBLE = 1



