package com.moments.android.views.feed.moments

import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Paint
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.ui.draw.drawWithCache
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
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
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.min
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
                delay(8)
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

/** Miniatura de un texto oculto: el polvo llena el cuadro y no deja ver ni cuánto texto hay. */
@Composable
fun HiddenTextDust(text: String, color: TextMomentColor, modifier: Modifier = Modifier) {
    val ink = remember { HiddenTextInk() }
    val isAnimated = !MotionPolicy.reduceMotion
    var inkTime by remember { mutableLongStateOf(0L) }
    if (isAnimated) {
        LaunchedEffect(Unit) {
            while (true) {
                withFrameMillis { inkTime = it }
                delay(24)
            }
        }
    }
    Spacer(
        modifier
            .semantics { contentDescription = text }
            .drawWithCache {
                // Fondo difuminado con el color del texto.
                val reach = size.maxDimension
                val light = Brush.radialGradient(
                    listOf(Color.White.copy(alpha = 0.26f), Color.Transparent),
                    center = Offset(size.width * 0.25f, size.height * 0.3f),
                    radius = reach * 0.7f,
                )
                val shade = Brush.radialGradient(
                    listOf(Color.Black.copy(alpha = 0.38f), Color.Transparent),
                    center = Offset(size.width * 0.85f, size.height),
                    radius = reach * 0.9f,
                )
                onDrawBehind {
                    drawRect(color.backdrop)
                    drawRect(light)
                    drawRect(shade)
                    ink.draw(this, Rect(Offset.Zero, size), Color.White, inkTime, backing = 0f)
                }
            },
    )
}

/**
 * Polvo que ocupa el sitio del texto sin dejar leerlo: motas muy finas que saltan un instante,
 * cada una en su dirección, y enseguida renacen en otro sitio.
 */
private class HiddenTextInk {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.SQUARE
    }
    private val points = Array(OPACITY_LEVELS * SIZE_LEVELS) { FloatArray(256) }
    private val used = IntArray(OPACITY_LEVELS * SIZE_LEVELS)
    private var randomState = 0L
    private var maskSource: TextLayoutResult? = null
    private var mask: ImageBitmap? = null

    fun draw(scope: DrawScope, area: Rect, color: Color, millis: Long, backing: Float = 0.14f) = with(scope) {
        if (backing > 0f) drawRect(color.copy(alpha = color.alpha * backing), area.topLeft, area.size)
        val unit = density
        val width = area.width / unit
        val height = area.height / unit
        val time = millis / 1000.0
        val count = (width * height / 16).toInt().coerceIn(0, MAX_DOTS)
        used.fill(0)
        for (index in 0 until count) {
            randomState = index * GOLDEN
            val lifetime = 0.3 + 0.35 * random()
            val age = time / lifetime + random()
            val cycle = floor(age)
            val progress = age - cycle

            // Al apagarse vuelve a nacer en otro sitio y con otro rumbo.
            randomState = randomState xor (cycle.toLong() * CYCLE_SALT)
            val x = random() * width
            val y = random() * height
            val angle = random() * 2 * PI
            val distance = (12 + 5 * random()) * lifetime * (progress - 0.5)
            // La mayoría son diminutas; unas pocas, algo mayores y más vivas.
            val weight = random()
            val sizeLevel = (weight * weight * SIZE_LEVELS).toInt()
            val opacity = (0.4 + 0.6 * random()) * min(1.0, (1 - progress) / 0.25)
            val opacityLevel = (opacity * OPACITY_LEVELS).toInt().coerceAtMost(OPACITY_LEVELS - 1)

            val bucket = opacityLevel * SIZE_LEVELS + sizeLevel
            val at = used[bucket]
            if (at == points[bucket].size) points[bucket] = points[bucket].copyOf(at * 2)
            points[bucket][at] = area.left + ((x + cos(angle) * distance) * unit).toFloat()
            points[bucket][at + 1] = area.top + ((y + sin(angle) * distance) * unit).toFloat()
            used[bucket] = at + 2
        }
        drawIntoCanvas { canvas ->
            for (bucket in points.indices) {
                if (used[bucket] == 0) continue
                val opacity = (bucket / SIZE_LEVELS + 0.6f) / OPACITY_LEVELS
                val diameter = 0.45f + 0.75f * (bucket % SIZE_LEVELS + 0.5f) / SIZE_LEVELS
                paint.color = color.copy(alpha = color.alpha * opacity).toArgb()
                paint.strokeWidth = diameter * unit
                canvas.nativeCanvas.drawPoints(points[bucket], 0, used[bucket], paint)
            }
        }
    }

    private fun random(): Double {
        randomState += GOLDEN
        var z = randomState
        z = (z xor (z ushr 30)) * -0x40a7b892e31b1a47L
        z = (z xor (z ushr 27)) * -0x6b2fb644ecceee15L
        return ((z xor (z ushr 31)) ushr 11) / 9_007_199_254_740_992.0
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
        val blurredCanvas = android.graphics.Canvas(blurred)
        val black = Paint().apply { this.color = android.graphics.Color.BLACK }
        // Se superpone para que el polvo brille y no se noten los huecos entre palabras.
        repeat(3) { blurredCanvas.drawBitmap(alpha, offset[0].toFloat(), offset[1].toFloat(), black) }
        alpha.recycle()
        sharp.recycle()
        return blurred.asImageBitmap().also {
            mask = it
            maskSource = layout
        }
    }

    private companion object {
        const val MAX_DOTS = 4_000
        const val OPACITY_LEVELS = 4
        const val SIZE_LEVELS = 3
        const val GOLDEN = -0x61c8864680b583ebL
        const val CYCLE_SALT = -0x2e4ab5cd2e6d12fdL
        const val MASK_SCALE = 4f
    }
}
