package com.moments.android.views.creator.components

import androidx.annotation.StringRes
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.moments.android.BuildConfig
import com.moments.android.R
import com.moments.android.extensions.MomentsChromeGlass
import com.moments.android.extensions.momentsChromeGlass
import com.moments.android.services.performance.MotionPolicy
import com.moments.android.utilities.HapticManager
import com.moments.android.views.creator.CreatorFlow
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/** Lo que se puede crear, en el orden de la barra. */
enum class CreatorMode(@StringRes val title: Int, val flow: CreatorFlow) {
    TEXT(R.string.creator_text_title, CreatorFlow.TEXT_MOMENT),
    MOMENT(R.string.creator_moment_title, CreatorFlow.MEDIA_SELECTION),
    STORY(R.string.creator_story_title, CreatorFlow.STORY_CAMERA),
    ;

    companion object {
        val available: List<CreatorMode> = if (BuildConfig.DEBUG) entries else listOf(MOMENT, STORY)

        /** Modo de las pantallas iniciales; null una vez dentro de un editor. */
        fun from(flow: CreatorFlow): CreatorMode? = entries.firstOrNull { it.flow == flow }
    }
}

object CreatorModeDialMetrics {
    val barHeight = 44.dp
    val bottomPadding = 14.dp

    /** Del borde inferior al centro de la barra, para alinear otros botones con ella. */
    val centerFromBottom = bottomPadding + barHeight / 2
}

private val CellWidth = 80.dp
private val DialWidth = 240.dp

/** Barra fija para cambiar de modo: las palabras resbalan hasta dejar centrada la elegida. */
@Composable
fun CreatorModeDial(
    selection: CreatorMode,
    onSelectionChange: (CreatorMode) -> Unit,
    /** Fondo detrás de las palabras, para leerlas sobre las fotos. */
    showsGlass: Boolean,
    modifier: Modifier = Modifier,
) {
    val modes = CreatorMode.available
    val index = modes.indexOf(selection).coerceAtLeast(0)
    val scope = rememberCoroutineScope()
    val cellPx = with(LocalDensity.current) { CellWidth.toPx() }
    val position = remember { Animatable(index.toFloat()) }
    val content = MomentsChromeGlass.contentColor(isSystemInDarkTheme())

    suspend fun settle(target: Int) {
        if (MotionPolicy.reduceMotion) position.snapTo(target.toFloat())
        else position.animateTo(target.toFloat(), spring(dampingRatio = 1f, stiffness = 420f))
    }

    fun select(mode: CreatorMode) {
        if (mode == selection) return
        HapticManager.shared.selection()
        onSelectionChange(mode)
    }

    LaunchedEffect(index) { settle(index) }

    val drag = rememberDraggableState { delta ->
        val next = (position.value - delta / cellPx).coerceIn(-0.3f, modes.lastIndex + 0.3f)
        scope.launch { position.snapTo(next) }
    }

    Box(
        modifier
            .size(DialWidth, CreatorModeDialMetrics.barHeight)
            .then(if (showsGlass) Modifier.momentsChromeGlass(CircleShape, interactive = true) else Modifier)
            // Consume el arrastre horizontal: el gesto de cambiar de pestaña le cede el paso.
            .draggable(
                state = drag,
                orientation = Orientation.Horizontal,
                onDragStopped = { velocity ->
                    val target = (position.value - velocity / cellPx * 0.12f).roundToInt().coerceIn(0, modes.lastIndex)
                    select(modes[target])
                    scope.launch { settle(target) }
                },
            )
            .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
            .drawWithContent {
                drawContent()
                drawRect(
                    Brush.horizontalGradient(
                        0f to Color.Transparent,
                        0.14f to Color.Black,
                        0.86f to Color.Black,
                        1f to Color.Transparent,
                    ),
                    blendMode = BlendMode.DstIn,
                )
            },
    ) {
        Row(
            Modifier
                .wrapContentWidth(Alignment.Start, unbounded = true)
                .offset { IntOffset(((DialWidth - CellWidth).toPx() / 2 - position.value * cellPx).roundToInt(), 0) }
                .selectableGroup(),
        ) {
            modes.forEach { mode ->
                Box(
                    Modifier
                        .width(CellWidth)
                        .fillMaxHeight()
                        .selectable(
                            selected = mode == selection,
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            role = Role.Tab,
                            onClick = { select(mode) },
                        )
                        .padding(horizontal = 4.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    BasicText(
                        stringResource(mode.title),
                        style = TextStyle(
                            color = content.copy(alpha = if (mode == selection) 1f else 0.5f),
                            fontWeight = FontWeight.SemiBold,
                        ),
                        maxLines = 1,
                        softWrap = false,
                        autoSize = TextAutoSize.StepBased(minFontSize = 11.sp, maxFontSize = 15.sp),
                    )
                }
            }
        }
    }
}
