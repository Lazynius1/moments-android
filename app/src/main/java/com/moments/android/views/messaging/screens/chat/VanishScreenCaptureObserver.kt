package com.moments.android.views.messaging.screens.chat

import android.app.Activity
import android.os.Build
import android.util.Log
import android.view.WindowManager
import androidx.annotation.RequiresApi
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import com.moments.android.BuildConfig
import com.moments.android.ad.findActivity
import com.moments.android.debugscreenshots.ScreenshotMode
import java.util.function.Consumer

private const val TAG = "VanishCaptureObserver"

/**
 * Port de `installScreenshotObserverIfNeeded` / `removeScreenshotObserverIfNeeded`
 * (`GlassmorphicChatView+Voice.swift`): mientras el chat está en pantalla, avisa al
 * view model de capturas y grabaciones; él decide si hay modo efímero activo y envía
 * el aviso a la otra persona.
 *
 * Disponibilidad en Android:
 * - Capturas: Android 14+ (API 34) con `Activity.registerScreenCaptureCallback`
 *   (permiso `DETECT_SCREEN_CAPTURE`). Avisa también cuando la ventana tiene
 *   `FLAG_SECURE` (la captura sale negra, pero se intenta igualmente).
 * - Grabación: Android 15+ (API 35) con `WindowManager.addScreenRecordingCallback`
 *   (permiso `DETECT_SCREEN_RECORDING`). Como iOS con `capturedDidChange`, solo se
 *   avisa al pasar a «grabando», no si la grabación ya estaba en marcha al entrar.
 * - Android 13 o anterior: sin aviso. La única alternativa es vigilar la carpeta de
 *   capturas en MediaStore, que exige permiso de lectura de fotos y es poco fiable;
 *   no compensa. El contenido efímero sigue protegido con `FLAG_SECURE`.
 */
@Composable
fun VanishScreenCaptureObserver(
    onScreenshot: () -> Unit,
    onScreenRecordingStarted: () -> Unit,
) {
    // Modo capturas de tienda (solo debug): no se envían avisos.
    if (BuildConfig.DEBUG && ScreenshotMode.isActive) return
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return

    val context = LocalContext.current
    val view = LocalView.current
    val activity = context.findActivity() ?: view.context.findActivity() ?: return
    val latestScreenshot by rememberUpdatedState(onScreenshot)
    val latestRecording by rememberUpdatedState(onScreenRecordingStarted)

    DisposableEffect(activity) {
        val unregisterCapture = registerScreenshotCallback(activity) { latestScreenshot() }
        val unregisterRecording =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                registerRecordingCallback(activity) { latestRecording() }
            } else {
                null
            }
        onDispose {
            unregisterCapture?.invoke()
            unregisterRecording?.invoke()
        }
    }
}

@RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
private fun registerScreenshotCallback(
    activity: Activity,
    onScreenshot: () -> Unit,
): (() -> Unit)? {
    val callback = Activity.ScreenCaptureCallback { onScreenshot() }
    return runCatching {
        activity.registerScreenCaptureCallback(activity.mainExecutor, callback)
        val unregister: () -> Unit = {
            runCatching { activity.unregisterScreenCaptureCallback(callback) }
        }
        unregister
    }.onFailure { Log.w(TAG, "No se pudo registrar la detección de capturas", it) }
        .getOrNull()
}

@RequiresApi(Build.VERSION_CODES.VANILLA_ICE_CREAM)
private fun registerRecordingCallback(
    activity: Activity,
    onRecordingStarted: () -> Unit,
): (() -> Unit)? {
    val windowManager = activity.getSystemService(WindowManager::class.java) ?: return null
    var lastState = WindowManager.SCREEN_RECORDING_STATE_NOT_VISIBLE
    val listener = Consumer<Int> { state ->
        if (state == WindowManager.SCREEN_RECORDING_STATE_VISIBLE &&
            lastState != WindowManager.SCREEN_RECORDING_STATE_VISIBLE
        ) {
            onRecordingStarted()
        }
        lastState = state
    }
    return runCatching {
        // El estado inicial no se notifica (≡ iOS: solo cambios a «grabando»).
        lastState = windowManager.addScreenRecordingCallback(activity.mainExecutor, listener)
        val unregister: () -> Unit = {
            runCatching { windowManager.removeScreenRecordingCallback(listener) }
        }
        unregister
    }.onFailure { Log.w(TAG, "No se pudo registrar la detección de grabación", it) }
        .getOrNull()
}
