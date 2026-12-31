package com.moments.android.views.feed.moments

import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Paint
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.moments.android.utilities.HapticManager
import com.moments.android.services.performance.MotionPolicy
import com.moments.android.views.creator.components.TextMomentColor
import com.moments.android.views.creator.components.TextMomentFont
import kotlinx.coroutines.delay
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sin

/** Ancho de la zona visible; el alto es proporcional. */
private val LensWidth = 150.dp

/** Lo que tarda en volver a taparse lo que deja atrás el dedo. */
private const val TRAIL_MILLIS = 850f

/** Texto tapado que solo se lee bajo el dedo, como con una linterna. Nunca se revela entero. */
@Composable
fun HiddenTextView(
    text: String,
    fontSize: Dp,
    font: TextMomentFont,
    color: TextMomentColor,
    modifier: Modifier = Modifier,
    /** En miniaturas la tinta va quieta y no se puede leer. */
    isInteractive: Boolean = true,
) {
    val tint = color.color()
    val view = LocalView.current
    val lens = remember { HiddenTextLens() }
    val ink = remember { HiddenTextInk() }
    val animatesInk = isInteractive && !MotionPolicy.reduceMotion
    var inkTime by remember { mutableLongStateOf(0L) }
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }

    if (animatesInk) {
        LaunchedEffect(Unit) {
            while (true) {
                withFrameMillis { inkTime = it }
                delay(45)
            }
        }
    }
    LaunchedEffect(lens.isRunning) {
        while (lens.isRunning) withFrameMillis { lens.tick() }
    }

    Text(
        text,
        style = font.textStyle(fontSize, tint),
        onTextLayout = { layout = it },
        modifier = modifier
            .then(
                if (!isInteractive) {
                    Modifier
                } else {
                    Modifier.pointerInput(Unit) {
                        // Pulsación breve: al encenderse gana al scroll; un deslizamiento rápido sigue moviendo el feed.
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            val slop = 8.dp.toPx()
                            val interrupted = withTimeoutOrNull(140) {
                                while (true) {
                                    val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                                    val moved = (change.position - down.position).getDistance() > slop
                                    if (change.changedToUpIgnoreConsumed() || change.isConsumed || moved) break
                                }
                                true
                            }
                            if (interrupted == true) return@awaitEachGesture

                            view.parent?.requestDisallowInterceptTouchEvent(true)
                            lens.begin(down.position)
                            HapticManager.shared.vanishPullStep(view)
                            try {
                                while (true) {
                                    val change = awaitPointerEvent(PointerEventPass.Initial)
                                        .changes.firstOrNull { it.id == down.id } ?: break
                                    change.consume()
                                    if (change.changedToUpIgnoreConsumed() || !change.pressed) break
                                    if (lens.move(change.position, density)) HapticManager.shared.vanishPullStep(view)
                                }
                            } finally {
                                lens.end()
                            }
                        }
                    }
                },
            )
            .drawWithContent {
                // Sin la tinta lista no se dibuja nada: el texto nunca asoma.
                val result = layout ?: return@drawWithContent
                // Aire alrededor del texto para que la tinta no se corte en los bordes.
                val margin = fontSize.toPx() * 0.6f
                val area = Rect(-margin, -margin, size.width + margin, size.height + margin)
                val mask = ink.mask(result, area, fontSize.toPx() * 0.36f)

                drawIntoCanvas { canvas ->
                    canvas.saveLayer(area, LayerPaint)
                    ink.draw(this, area, tint, if (animatesInk) inkTime else 0L)
                    drawImage(
                        mask,
                        dstOffset = IntOffset(area.left.roundToInt(), area.top.roundToInt()),
                        dstSize = IntSize(ceil(area.width).toInt(), ceil(area.height).toInt()),
                        blendMode = BlendMode.DstIn,
                    )
                    if (lens.isRunning) {
                        canvas.saveLayer(area, EraseLayerPaint)
                        lens.draw(this)
                        canvas.restore()
                    }
                    canvas.restore()

                    if (lens.isRunning) {
                        canvas.saveLayer(area, LayerPaint)
                        lens.draw(this)
                        canvas.saveLayer(area, RevealLayerPaint)
                        drawContent()
                        canvas.restore()
                        canvas.restore()
                    }
                }
            },
    )
}

private val LayerPaint = androidx.compose.ui.graphics.Paint()
private val EraseLayerPaint = androidx.compose.ui.graphics.Paint().apply { blendMode = BlendMode.DstOut }
private val RevealLayerPaint = androidx.compose.ui.graphics.Paint().apply { blendMode = BlendMode.SrcIn }

// MARK: - Linterna

private class HiddenTextLens {
    private class Sample(val point: Offset, val time: Long)

    var isRunning by mutableStateOf(false)
        private set
    private var now by mutableLongStateOf(0L)
    private val samples = ArrayDeque<Sample>()
    private var head: Offset? = null
    private var beganAt = 0L
    private var endedAt = 0L
    private var travelled = 0f

    private fun clock() = System.nanoTime() / 1_000_000

    fun begin(point: Offset) {
        samples.clear()
        travelled = 0f
        beganAt = clock()
        now = beganAt
        head = point
        isRunning = true
    }

    /** Devuelve true cada cierto recorrido, para marcarlo con una vibración. */
    fun move(point: Offset, density: Float): Boolean {
        val last = head ?: return false
        val distance = (point - last).getDistance()
        // Puntos intermedios: un gesto rápido no deja huecos en la estela.
        val steps = (distance / (14 * density)).toInt().coerceAtLeast(1)
        val time = clock()
        repeat(steps) { step -> samples.addLast(Sample(last + (point - last) * (step / steps.toFloat()), time)) }
        while (samples.size > 120) samples.removeFirst()
        head = point
        travelled += distance
        if (travelled <= 44 * density) return false
        travelled = 0f
        return true
    }

    fun end() {
        endedAt = clock()
        head?.let { samples.addLast(Sample(it, endedAt)) }
        head = null
    }

    fun tick() {
        now = clock()
        if (head == null && now - endedAt > TRAIL_MILLIS) {
            samples.clear()
            isRunning = false
        }
    }

    fun draw(scope: DrawScope) {
        val width = with(scope) { LensWidth.toPx() }
        for (sample in samples) {
            val age = ((now - sample.time) / TRAIL_MILLIS).coerceAtLeast(0f)
            if (age >= 1f) continue
            val strength = 1f - age
            scope.spot(sample.point, width * (0.55f + 0.45f * strength), strength * strength * 0.5f)
        }
        head?.let { scope.spot(it, width * ((now - beganAt) / 160f).coerceIn(0f, 1f), 1f) }
    }

    private fun DrawScope.spot(finger: Offset, width: Float, opacity: Float) {
        if (width <= 1f) return
        // Algo por encima del dedo, para que no tape lo que se está leyendo.
        translate(finger.x, finger.y - 34.dp.toPx()) {
            scale(1f, 0.3f, pivot = Offset.Zero) {
                val solid = Color.Black.copy(alpha = opacity)
                drawCircle(
                    Brush.radialGradient(
                        0f to solid,
                        0.62f to solid,
                        1f to Color.Transparent,
                        center = Offset.Zero,
                        radius = width / 2,
                    ),
                    radius = width / 2,
                    center = Offset.Zero,
                )
            }
        }
    }
}

// MARK: - Tinta

/** Partículas que ocupan el sitio del texto sin dejar leerlo. */
private class HiddenTextInk {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val points = Array(RADIUS_STEPS) { FloatArray(MAX_DOTS * 2) }
    private val used = IntArray(RADIUS_STEPS)
    private var maskSource: TextLayoutResult? = null
    private var mask: ImageBitmap? = null

    fun draw(scope: DrawScope, area: Rect, color: Color, millis: Long) = with(scope) {
        drawRect(color.copy(alpha = color.alpha * 0.28f), area.topLeft, area.size)
        val unit = density
        val width = area.width / unit
        val height = area.height / unit
        val time = millis / 1000.0
        val count = (width * height / 38).toInt().coerceIn(0, MAX_DOTS)
        used.fill(0)
        for (index in 0 until count) {
            val seed = index.toDouble()
            val x = fraction(sin(seed * 12.9898) * 43_758.5453)
            val y = fraction(sin(seed * 78.233) * 12_543.1234)
            val phase = time * (0.7 + x) + seed
            val step = ((0.5 + 0.5 * sin(phase * 2)) * RADIUS_STEPS).toInt().coerceAtMost(RADIUS_STEPS - 1)
            val at = used[step]
            points[step][at] = area.left + ((x * width + sin(phase) * 3) * unit).toFloat()
            points[step][at + 1] = area.top + ((y * height + cos(phase * 0.8) * 3) * unit).toFloat()
            used[step] = at + 2
        }
        paint.color = color.copy(alpha = color.alpha * 0.75f).toArgb()
        drawIntoCanvas { canvas ->
            for (step in 0 until RADIUS_STEPS) {
                val radius = 0.6f + 0.6f * (step + 0.5f) / RADIUS_STEPS
                paint.strokeWidth = radius * 2 * unit
                canvas.nativeCanvas.drawPoints(points[step], 0, used[step], paint)
            }
        }
    }

    /**
     * Texto desenfocado, calculado una vez y a menor tamaño. No se usa el desenfoque del sistema
     * porque antes de Android 12 no hace nada y dejaría el texto a la vista.
     */
    fun mask(layout: TextLayoutResult, area: Rect, blurRadius: Float): ImageBitmap {
        mask?.takeIf { maskSource === layout }?.let { return it }
        val width = ceil(area.width / MASK_SCALE).toInt().coerceAtLeast(1)
        val height = ceil(area.height / MASK_SCALE).toInt().coerceAtLeast(1)
        val sharp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(sharp.asImageBitmap())
        canvas.scale(1f / MASK_SCALE, 1f / MASK_SCALE)
        canvas.translate(-area.left, -area.top)
        layout.multiParagraph.paint(canvas, color = Color.Black)

        // El radio de BlurMaskFilter equivale a sigma / 0,577.
        val blur = Paint().apply {
            maskFilter = BlurMaskFilter((blurRadius / MASK_SCALE / 0.577f).coerceAtLeast(1f), BlurMaskFilter.Blur.NORMAL)
        }
        val offset = IntArray(2)
        val alpha = sharp.extractAlpha(blur, offset)
        val blurred = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        android.graphics.Canvas(blurred).drawBitmap(alpha, offset[0].toFloat(), offset[1].toFloat(), Paint().apply { this.color = android.graphics.Color.BLACK })
        alpha.recycle()
        sharp.recycle()
        return blurred.asImageBitmap().also {
            mask = it
            maskSource = layout
        }
    }

    private fun fraction(value: Double) = value - floor(value)

    private companion object {
        const val MAX_DOTS = 1_400
        const val RADIUS_STEPS = 4
        const val MASK_SCALE = 4f
    }
}
