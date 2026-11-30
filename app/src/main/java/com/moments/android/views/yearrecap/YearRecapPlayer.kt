package com.moments.android.views.yearrecap

import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.VolumeOff
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.moments.android.R
import com.moments.android.services.video.GlobalVideoManager
import com.moments.android.views.creator.CreatorAspectRatio
import com.moments.android.views.creator.CreatorMedia
import com.moments.android.views.creator.CreatorView
import com.moments.android.views.feed.rememberAdaptiveColors
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.min

/**
 * «Tu 2026 en Moments» a pantalla completa (≡ `fullScreenCover`), borde a borde como el visor de historias.
 * Se monta desde la burbuja del feed y el banner del propio perfil.
 */
@Composable
fun YearRecapPlayerDialog(onDismiss: () -> Unit) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
            dismissOnBackPress = true,
            dismissOnClickOutside = false,
        ),
    ) {
        val view = LocalView.current
        DisposableEffect(view) {
            val window = (view.parent as? DialogWindowProvider)?.window
            if (window != null) {
                WindowCompat.setDecorFitsSystemWindows(window, false)
                @Suppress("DEPRECATION")
                window.statusBarColor = Color.Transparent.toArgb()
                @Suppress("DEPRECATION")
                window.navigationBarColor = Color.Transparent.toArgb()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    window.isNavigationBarContrastEnforced = false
                }
                WindowCompat.getInsetsController(window, view).apply {
                    isAppearanceLightStatusBars = false
                    isAppearanceLightNavigationBars = false
                    // Como el visor de historias: sin la barra de navegación; la de estado se queda.
                    systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                    hide(WindowInsetsCompat.Type.navigationBars())
                }
            }
            onDispose {
                if (window != null) {
                    WindowCompat.getInsetsController(window, view).show(WindowInsetsCompat.Type.navigationBars())
                }
            }
        }
        YearRecapPlayer(onDismiss)
    }
}

private sealed interface RecapUiState {
    data object Loading : RecapUiState
    data object Unavailable : RecapUiState
    data object Failed : RecapUiState
    data class Ready(val recap: YearRecap) : RecapUiState
}

@Composable
private fun YearRecapPlayer(onDismiss: () -> Unit) {
    var state by remember { mutableStateOf<RecapUiState>(RecapUiState.Loading) }
    var reloadKey by remember { mutableIntStateOf(0) }
    var creatorMedia by remember { mutableStateOf<CreatorMedia?>(null) }

    LaunchedEffect(reloadKey) {
        state = RecapUiState.Loading
        state = when (val result = YearRecapService.load(forceRefresh = reloadKey > 0)) {
            is YearRecapService.LoadResult.Ready -> RecapUiState.Ready(result.recap)
            YearRecapService.LoadResult.Unavailable -> RecapUiState.Unavailable
            is YearRecapService.LoadResult.Failed -> RecapUiState.Failed
        }
    }

    // Los vídeos del feed se pausan mientras el resumen está abierto.
    DisposableEffect(Unit) {
        GlobalVideoManager.beginPlaybackHold("year-recap")
        onDispose { GlobalVideoManager.endPlaybackHold("year-recap") }
    }

    RecapDesignSurface {
        Box(
            Modifier
                .fillMaxSize()
                .background(RecapColors.Ink),
        ) {
            when (val current = state) {
                RecapUiState.Loading -> RecapStatusView(
                    message = stringResource(R.string.year_recap_loading),
                    showSpinner = true,
                    onClose = onDismiss,
                )
                RecapUiState.Unavailable -> RecapStatusView(
                    message = stringResource(R.string.year_recap_unavailable),
                    onClose = onDismiss,
                )
                RecapUiState.Failed -> RecapStatusView(
                    message = stringResource(R.string.year_recap_error),
                    actionLabel = stringResource(R.string.year_recap_retry),
                    onAction = { reloadKey++ },
                    onClose = onDismiss,
                )
                is RecapUiState.Ready -> RecapStory(
                    recap = current.recap,
                    creatorOpen = creatorMedia != null,
                    onOpenCreator = { creatorMedia = it },
                    onDismiss = onDismiss,
                )
            }
        }
    }

    // Creador de historias propio con la imagen precargada. Fuera de la escala de diseño.
    creatorMedia?.let { media ->
        Dialog(
            onDismissRequest = { creatorMedia = null },
            properties = DialogProperties(
                usePlatformDefaultWidth = false,
                decorFitsSystemWindows = false,
                dismissOnBackPress = true,
                dismissOnClickOutside = false,
            ),
        ) {
            val creatorSurface = rememberAdaptiveColors().surfaceBackground
            Box(
                Modifier
                    .fillMaxSize()
                    .background(creatorSurface),
            ) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .windowInsetsPadding(WindowInsets.statusBars.union(WindowInsets.navigationBars)),
                ) {
                    CreatorView(
                        showCreatorView = true,
                        onShowCreatorViewChange = { visible -> if (!visible) creatorMedia = null },
                        isCreatingStory = true,
                        onIsCreatingStoryChange = {},
                        initialMedia = listOf(media),
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }
    }
}

/**
 * Escala el lienzo para que mida 390 unidades de ancho como el prototipo
 * (sin superar ~760 de alto en pantallas anchas). Los márgenes seguros se pasan en esas unidades.
 */
@Composable
private fun RecapDesignSurface(content: @Composable () -> Unit) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val real = LocalDensity.current
        val widthPx = constraints.maxWidth.toFloat()
        val heightPx = constraints.maxHeight.toFloat()
        val scale = min(widthPx / 390f, heightPx / 760f).coerceAtLeast(0.5f)
        val topPx = WindowInsets.statusBars.getTop(real).toFloat()
        val bottomPx = WindowInsets.navigationBars.getBottom(real).toFloat()
        val insets = RecapInsets(top = (topPx / scale).dp, bottom = (bottomPx / scale).dp)
        CompositionLocalProvider(
            LocalDensity provides Density(scale, 1f),
            LocalRecapInsets provides insets,
        ) {
            content()
        }
    }
}

private sealed interface GesturePhase {
    data class Tap(val x: Float) : GesturePhase
    data object Drag : GesturePhase
    data object Ignore : GesturePhase
}

@Composable
private fun RecapStory(
    recap: YearRecap,
    creatorOpen: Boolean,
    onOpenCreator: (CreatorMedia) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val locale = recapLocale()
    val insets = LocalRecapInsets.current
    val slides = remember(recap) { RecapSlide.build(recap) }
    var index by remember { mutableIntStateOf(0) }
    var restartKey by remember { mutableIntStateOf(0) }
    var holdPaused by remember { mutableStateOf(false) }
    var sharing by remember { mutableStateOf(false) }
    var backgrounded by remember { mutableStateOf(false) }
    var muted by remember { mutableStateOf(false) }
    var dragOffset by remember { mutableFloatStateOf(0f) }
    val progress = remember { mutableFloatStateOf(0f) }
    val capture = remember { RecapCaptureController() }

    val paused = holdPaused || sharing || creatorOpen || backgrounded || dragOffset > 0f
    val pausedState = rememberUpdatedState(paused)

    fun go(target: Int) {
        val clamped = target.coerceIn(0, slides.lastIndex)
        if (clamped == index) restartKey++ else index = clamped
    }

    // MARK: Progreso
    LaunchedEffect(index, restartKey) {
        progress.floatValue = 0f
        val duration = slides[index].durationMs.toFloat()
        var elapsed = 0f
        var last = withFrameMillis { it }
        while (true) {
            val now = withFrameMillis { it }
            if (!pausedState.value) elapsed += (now - last)
            last = now
            progress.floatValue = (elapsed / duration).coerceAtMost(1f)
            if (elapsed >= duration) {
                if (index < slides.lastIndex) index++
                break
            }
        }
    }

    // MARK: Música en bucle (original, sin derechos de terceros)
    val player = remember {
        runCatching { MediaPlayer.create(context, R.raw.year_recap_music) }.getOrNull()?.apply { isLooping = true }
    }
    DisposableEffect(player) {
        runCatching {
            player?.setVolume(0.8f, 0.8f)
            player?.start()
        }
        onDispose {
            runCatching { player?.stop() }
            runCatching { player?.release() }
        }
    }
    LaunchedEffect(muted) {
        val volume = if (muted) 0f else 0.8f
        runCatching { player?.setVolume(volume, volume) }
    }
    val musicShouldPlay = !creatorOpen && !backgrounded
    LaunchedEffect(musicShouldPlay) {
        runCatching {
            if (musicShouldPlay) {
                if (player?.isPlaying == false) player.start()
            } else {
                if (player?.isPlaying == true) player.pause()
            }
        }
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_STOP -> backgrounded = true
                Lifecycle.Event.ON_START -> backgrounded = false
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // MARK: Compartir
    val shareErrorText = stringResource(R.string.year_recap_share_error)
    fun share(kind: RecapShareKind, toStories: Boolean) {
        if (sharing) return
        sharing = true
        scope.launch {
            val avatar = if (kind == RecapShareKind.Summary) {
                runCatching { YearRecapShareFiles.loadAvatar(context, recap.profileImageURL) }.getOrNull()
            } else {
                null
            }
            val bitmap = capture.capture {
                when (kind) {
                    RecapShareKind.Summary -> RecapSummaryShareCanvas(recap, avatar, locale)
                    RecapShareKind.Personality -> RecapPersonalityShareCanvas(recap, locale)
                }
            }
            val file = bitmap?.let { YearRecapShareFiles.save(context, it, kind) }
            sharing = false
            if (file == null) {
                Toast.makeText(context, shareErrorText, Toast.LENGTH_SHORT).show()
                return@launch
            }
            if (toStories) {
                onOpenCreator(
                    CreatorMedia(
                        uri = Uri.fromFile(file),
                        isVideo = false,
                        aspectRatio = CreatorAspectRatio.NINE_BY_SIXTEEN,
                        recommendedAspectRatio = CreatorAspectRatio.NINE_BY_SIXTEEN,
                    ),
                )
            } else {
                runCatching { YearRecapShareFiles.shareSheet(context, file) }
            }
        }
    }

    val currentIndex by rememberUpdatedState(index)
    val onDismissState by rememberUpdatedState(onDismiss)
    val dismissThresholdPx = with(LocalDensity.current) { 150.dp.toPx() }

    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .background(RecapColors.Stage),
    ) {
        val heightPx = constraints.maxHeight.toFloat().coerceAtLeast(1f)
        Box(
            Modifier
                .fillMaxSize()
                .graphicsLayer {
                    translationY = dragOffset
                    val s = 1f - (dragOffset / heightPx) * 0.12f
                    scaleX = s
                    scaleY = s
                }
                .clip(RoundedCornerShape(if (dragOffset > 0f) 28.dp else 0.dp))
                .pointerInput(slides) {
                    val slop = viewConfiguration.touchSlop
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        val downConsumed = down.isConsumed
                        val start = down.position
                        // Fase 1 (250 ms): toque, arrastre hacia abajo o nada.
                        val phase = withTimeoutOrNull(250L) {
                            var result: GesturePhase = GesturePhase.Ignore
                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == down.id }
                                if (change == null) {
                                    result = GesturePhase.Ignore
                                    break
                                }
                                if (!change.pressed) {
                                    result = if (change.isConsumed || downConsumed) GesturePhase.Ignore else GesturePhase.Tap(change.position.x)
                                    break
                                }
                                val delta = change.position - start
                                if (delta.getDistance() > slop) {
                                    result = if (delta.y > 0 && abs(delta.y) > abs(delta.x)) GesturePhase.Drag else GesturePhase.Ignore
                                    break
                                }
                            }
                            result
                        }
                        when (phase) {
                            null -> {
                                // Mantener pulsado → pausa hasta soltar.
                                holdPaused = true
                                while (true) {
                                    val event = awaitPointerEvent()
                                    if (event.changes.none { it.pressed }) break
                                }
                                holdPaused = false
                            }
                            is GesturePhase.Tap -> {
                                if (phase.x < size.width * 0.35f) go(currentIndex - 1) else go(currentIndex + 1)
                            }
                            GesturePhase.Drag -> {
                                var offset = 0f
                                while (true) {
                                    val event = awaitPointerEvent()
                                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                    if (!change.pressed) break
                                    offset = (change.position.y - start.y).coerceAtLeast(0f)
                                    dragOffset = offset
                                    change.consume()
                                }
                                if (offset > dismissThresholdPx) {
                                    onDismissState()
                                } else {
                                    scope.launch {
                                        animate(dragOffset, 0f, animationSpec = tween(220)) { value, _ -> dragOffset = value }
                                    }
                                }
                            }
                            GesturePhase.Ignore -> {
                                while (true) {
                                    val event = awaitPointerEvent()
                                    if (event.changes.none { it.pressed }) break
                                }
                            }
                        }
                    }
                },
        ) {
            Crossfade(targetState = index, animationSpec = tween(350), label = "yearRecapSlide") { slideIndex ->
                RecapSlideContent(
                    slide = slides[slideIndex],
                    recap = recap,
                    onSharePersonality = { share(RecapShareKind.Personality, toStories = true) },
                    onShareFinal = { share(RecapShareKind.Summary, toStories = true) },
                    onShareMore = { share(RecapShareKind.Summary, toStories = false) },
                )
            }

            val light = slides[index].lightChrome
            val chromeColor = if (light) RecapColors.Ink else Color.White

            // `.bars`
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(top = insets.top + 6.dp, start = 14.dp, end = 14.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                slides.indices.forEach { i ->
                    Box(
                        Modifier
                            .weight(1f)
                            .height(3.dp)
                            .drawBehind {
                                val radius = CornerRadius(size.height / 2f)
                                drawRoundRect(
                                    color = if (light) RecapColors.Ink.copy(alpha = 0.18f) else Color.White.copy(alpha = 0.28f),
                                    cornerRadius = radius,
                                )
                                val fill = when {
                                    i < index -> 1f
                                    i == index -> progress.floatValue
                                    else -> 0f
                                }
                                if (fill > 0f) {
                                    drawRoundRect(
                                        color = chromeColor,
                                        size = Size(size.width * fill, size.height),
                                        cornerRadius = radius,
                                    )
                                }
                            },
                    )
                }
            }

            // `.chrome`
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(top = insets.top + 18.dp, start = 16.dp, end = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RecapOwnAvatar(
                    recap.profileImageURL,
                    Modifier
                        .size(28.dp)
                        .border(1.5.dp, chromeColor, CircleShape),
                )
                Spacer(Modifier.width(8.dp))
                RText(stringResource(R.string.year_recap_chrome_title, recap.year), recapStyle(13f, FontWeight.Bold, chromeColor))
                Spacer(Modifier.weight(1f))
                ChromeButton(
                    icon = if (muted) Icons.Filled.VolumeOff else Icons.Filled.VolumeUp,
                    description = stringResource(if (muted) R.string.year_recap_unmute else R.string.year_recap_mute),
                    light = light,
                    onClick = { muted = !muted },
                )
                Spacer(Modifier.width(8.dp))
                ChromeButton(
                    icon = Icons.Filled.Close,
                    description = stringResource(R.string.year_recap_close),
                    light = light,
                    onClick = onDismiss,
                )
            }

            if (sharing) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .background(Color.Black.copy(alpha = 0.35f)),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator(color = Color.White, strokeWidth = 3.dp, modifier = Modifier.size(34.dp))
                }
            }
        }
        RecapCaptureHost(capture)
    }
}

@Composable
private fun ChromeButton(icon: ImageVector, description: String, light: Boolean, onClick: () -> Unit) {
    Box(
        Modifier
            .size(32.dp)
            .clip(CircleShape)
            .background(if (light) RecapColors.Ink.copy(alpha = 0.12f) else Color.Black.copy(alpha = 0.25f))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = description,
            tint = if (light) RecapColors.Ink else Color.White,
            modifier = Modifier.size(17.dp),
        )
    }
}

/** Carga, error y «aún no disponible». */
@Composable
private fun RecapStatusView(
    message: String,
    onClose: () -> Unit,
    showSpinner: Boolean = false,
    actionLabel: String? = null,
    onAction: () -> Unit = {},
) {
    val clock = rememberRecapClock()
    val insets = LocalRecapInsets.current
    Box(
        Modifier
            .fillMaxSize()
            .background(RecapColors.Ink)
            .recapGrain(clock),
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .padding(horizontal = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(24.dp, Alignment.CenterVertically),
        ) {
            MorphingBlob(
                clock = if (showSpinner) clock else null,
                size = 150.dp,
                ringInset = 10.dp,
                borderWidth = 5.dp,
            ) { avatarModifier ->
                RecapOwnAvatar(null, avatarModifier)
            }
            RText(
                message,
                recapStyle(17f, FontWeight.Bold, Color.White.copy(alpha = 0.85f), lineHeight = 1.3f, align = TextAlign.Center),
            )
            if (actionLabel != null) {
                Box(
                    Modifier
                        .clip(RoundedCornerShape(99.dp))
                        .background(RecapColors.Lime)
                        .clickable(onClick = onAction)
                        .padding(horizontal = 26.dp, vertical = 14.dp),
                ) {
                    RText(actionLabel, recapStyle(16f, color = RecapColors.Ink))
                }
            }
        }
        Box(
            Modifier
                .align(Alignment.TopEnd)
                .padding(top = insets.top + 18.dp, end = 16.dp),
        ) {
            ChromeButton(
                icon = Icons.Filled.Close,
                description = stringResource(R.string.year_recap_close),
                light = false,
                onClick = onClose,
            )
        }
    }
}
