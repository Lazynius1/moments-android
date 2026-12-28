package com.moments.android.views.shared

import com.moments.android.BuildConfig
import android.view.View
import android.view.Window
import android.view.WindowManager
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.window.DialogWindowProvider
import com.moments.android.ad.findActivity
import java.util.WeakHashMap

/**
 * Cómo proteger el contenido (paridad con iOS `ScreenshotProtectedView`).
 *
 * - [ContentSurface]: `SurfaceView.setSecure` — imágenes (feed/momentos). Con vídeo
 *   (`containsHardwareVideo`) cae a [WindowFlag] automáticamente.
 * - [WindowFlag]: `FLAG_SECURE` en la Activity y en el diálogo que lo contenga — historias, chat/view-once (sí protege vídeo).
 */
enum class ScreenshotProtectionMode {
    ContentSurface,
    WindowFlag,
}

/**
 * Port de `ScreenshotProtectedView.swift`.
 *
 * Condición típica: `(audience?.lowercased() ?? "") != "everyone"`.
 *
 * @param containsHardwareVideo Con [ContentSurface] + vídeo ExoPlayer no se usa el host
 *   (parpadeos) y se pasa a `FLAG_SECURE` en la ventana, que sí tapa el vídeo. Lo usan los
 *   momentos de vídeo; chat/historias ya piden [WindowFlag] directamente.
 */
@Composable
fun ScreenshotProtectedView(
    isProtected: Boolean,
    fillsContainer: Boolean = false,
    cornerRadius: Dp? = null,
    updateToken: Any? = null,
    mode: ScreenshotProtectionMode = ScreenshotProtectionMode.ContentSurface,
    containsHardwareVideo: Boolean = false,
    content: @Composable () -> Unit,
) {
    val body: @Composable () -> Unit = {
        if (updateToken != null) {
            key(updateToken) { content() }
        } else {
            content()
        }
    }

    val clipped: @Composable () -> Unit = {
        if (cornerRadius != null) {
            Box(Modifier.clip(RoundedCornerShape(cornerRadius))) { body() }
        } else {
            body()
        }
    }

    val wrapped: @Composable () -> Unit = {
        if (fillsContainer) {
            Box(Modifier.fillMaxSize()) { clipped() }
        } else {
            clipped()
        }
    }

    if (!isProtected) {
        wrapped()
        return
    }

    when (mode) {
        ScreenshotProtectionMode.WindowFlag -> {
            WindowFlagSecureEffect()
            wrapped()
        }
        ScreenshotProtectionMode.ContentSurface -> {
            if (containsHardwareVideo) {
                // El host seguro copia el dibujo de Compose a un SurfaceView seguro, pero el
                // fotograma del reproductor (TextureView/SurfaceView de ExoPlayer) no pasa por
                // esa copia y parpadea. Para el vídeo se usa FLAG_SECURE en la ventana mientras
                // el post protegido esté compuesto: la captura sale negra (Blackout ≡ iOS).
                WindowFlagSecureEffect()
                wrapped()
            } else {
                val hostModifier = if (fillsContainer) Modifier.fillMaxSize() else Modifier
                SecureComposeSurfaceHost(modifier = hostModifier) {
                    wrapped()
                }
            }
        }
    }
}

@Composable
private fun WindowFlagSecureEffect() {
    val context = LocalContext.current
    val view = LocalView.current
    val activity = context.findActivity() ?: view.context.findActivity()

    DisposableEffect(activity, view) {
        // Un visor abierto como diálogo vive en su propia ventana: la marca de la actividad no lo cubre.
        val windows = listOfNotNull(activity?.window, view.findDialogWindow()).distinct()
        windows.forEach(SecureFlagRegistry::acquire)
        onDispose { windows.forEach(SecureFlagRegistry::release) }
    }

    SideEffect {
        activity?.window?.let(SecureFlagRegistry::ensureSecure)
        view.findDialogWindow()?.let(SecureFlagRegistry::ensureSecure)
    }
}

private fun View.findDialogWindow(): Window? =
    generateSequence(parent) { it.parent }
        .filterIsInstance<DialogWindowProvider>()
        .firstOrNull()
        ?.window

@Composable
fun ScreenshotProtected(
    isProtected: Boolean = true,
    fillsContainer: Boolean = false,
    cornerRadius: Dp? = null,
    updateToken: Any? = null,
    mode: ScreenshotProtectionMode = ScreenshotProtectionMode.ContentSurface,
    containsHardwareVideo: Boolean = false,
    content: @Composable () -> Unit,
) {
    ScreenshotProtectedView(
        isProtected = isProtected,
        fillsContainer = fillsContainer,
        cornerRadius = cornerRadius,
        updateToken = updateToken,
        mode = mode,
        containsHardwareVideo = containsHardwareVideo,
        content = content,
    )
}

private object SecureFlagRegistry {
    private val counts = WeakHashMap<Window, Int>()

    fun acquire(window: Window) {
        synchronized(counts) {
            val next = (counts[window] ?: 0) + 1
            counts[window] = next
            applySecure(window)
        }
    }

    fun release(window: Window) {
        synchronized(counts) {
            val next = (counts[window] ?: 0) - 1
            if (next <= 0) {
                counts.remove(window)
                window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            } else {
                counts[window] = next
                applySecure(window)
            }
        }
    }

    fun ensureSecure(window: Window) {
        synchronized(counts) {
            if ((counts[window] ?: 0) > 0) applySecure(window)
        }
    }

    private fun applySecure(window: Window) {
        // Modo capturas (solo debug): contenido de demo, se deja capturar para las tiendas.
        if (BuildConfig.DEBUG && com.moments.android.debugscreenshots.ScreenshotMode.isActive) return
        window.setFlags(
            WindowManager.LayoutParams.FLAG_SECURE,
            WindowManager.LayoutParams.FLAG_SECURE,
        )
    }
}
