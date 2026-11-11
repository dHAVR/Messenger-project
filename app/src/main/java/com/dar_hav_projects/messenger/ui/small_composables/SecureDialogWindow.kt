package com.dar_hav_projects.messenger.ui.small_composables

import android.os.Build
import android.os.SystemClock
import android.view.MotionEvent
import android.view.Window
import android.view.WindowManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider
import com.dar_hav_projects.messenger.MessengerApp
import com.dar_hav_projects.messenger.session.SessionSignal
import com.dar_hav_projects.messenger.session.SessionSignalLevel
import com.dar_hav_projects.messenger.session.SessionSignalSource

@Composable
fun SecureDialogWindow() {
    val view = LocalView.current
    DisposableEffect(view) {
        val window = (view.parent as? DialogWindowProvider)?.window
        val original = window?.callback
        val guarded = if (window != null && original != null) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            if (Build.VERSION.SDK_INT >= 31) window.setHideOverlayWindows(true)
            object : Window.Callback by original {
                override fun dispatchTouchEvent(event: MotionEvent): Boolean {
                    if (event.flags and (MotionEvent.FLAG_WINDOW_IS_OBSCURED or
                            MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED) != 0) {
                        (view.context.applicationContext as MessengerApp).sessions.reportSignal(
                            SessionSignal(SessionSignalSource.OBSCURED_TOUCH,
                                SessionSignalLevel.SUSPICIOUS, SystemClock.elapsedRealtime(), 1f),
                        )
                        return false
                    }
                    return original.dispatchTouchEvent(event)
                }
            }.also { window.callback = it }
        } else null
        onDispose { if (window?.callback === guarded) window?.callback = original }
    }
}
