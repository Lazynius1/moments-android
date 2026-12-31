package com.moments.android.views.feed.moments

import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Paint
import android.os.Build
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
                // Entre 45 y 60 por segundo, también en pantallas más rápidas: se mueve menos de un píxel cada vez.
                delay(12)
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
                // En píxeles enteros: la capa y la máscara acaban justo en el mismo sitio.
                val margin = ceil(fontSize.toPx() * 0.6f)
                val area = Rect(-margin, -margin, ceil(size.width) + margin, ceil(size.height) + margin)
                val mask = ink.mask(result, area, fontSize.toPx() * 0.36f)

                drawIntoCanvas { canvas ->
                    canvas.saveLayer(area, LayerPaint)
                    ink.draw(this, area, tint, if (animatesInk) inkTime else 0L)
                    drawImage(
                        mask,
                        dstOffset = IntOffset(area.left.roundToInt(), area.top.roundToInt()),
                        dstSize = IntSize(area.width.roundToInt(), area.height.roundToInt()),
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
    private val paint = Paint()
    private var randomState = 0L
    private var motesWidth = 0f
    private var motesHeight = 0f
    private var lifetimes = DoubleArray(0)
    private var phases = DoubleArray(0)
    private var cycles = LongArray(0)
    private var startX = FloatArray(0)
    private var startY = FloatArray(0)
    private var travelX = FloatArray(0)
    private var travelY = FloatArray(0)
    private var brightness = FloatArray(0)
    private var diameters = FloatArray(0)

    /** Un cuadradito por mota: cuatro esquinas con su color y dos triángulos. */
    private var corners = FloatArray(0)
    private var shades = IntArray(0)
    private var triangles = ShortArray(0)
    private var maskSource: TextLayoutResult? = null
    private var mask: ImageBitmap? = null

    fun draw(scope: DrawScope, area: Rect, color: Color, millis: Long, backing: Float = 0.14f) = with(scope) {
        if (backing > 0f) drawRect(color.copy(alpha = color.alpha * backing), area.topLeft, area.size)
        val unit = density
        val width = area.width / unit
        val height = area.height / unit
        val time = millis / 1000.0
        val count = (width * height / 16).toInt().coerceIn(0, MAX_DOTS)
        prepareMotes(count, width, height)
        val rgb = color.toArgb() and 0xFFFFFF
        val fullAlpha = color.alpha * 255
        for (index in 0 until count) {
            val age = time / lifetimes[index] + phases[index]
            val cycle = floor(age)
            val progress = (age - cycle).toFloat()
            // Al apagarse vuelve a nacer en otro sitio y con otro rumbo.
            if (cycles[index] != cycle.toLong()) spawn(index, cycle.toLong(), width, height)

            val x = area.left + (startX[index] + travelX[index] * progress) * unit
            val y = area.top + (startY[index] + travelY[index] * progress) * unit
            val half = diameters[index] * unit / 2
            val corner = index * 8
            corners[corner] = x - half
            corners[corner + 1] = y - half
            corners[corner + 2] = x + half
            corners[corner + 3] = y - half
            corners[corner + 4] = x + half
            corners[corner + 5] = y + half
            corners[corner + 6] = x - half
            corners[corner + 7] = y + half
            val opacity = brightness[index] * min(1f, (1f - progress) / 0.25f)
            val shade = ((fullAlpha * opacity).toInt() shl 24) or rgb
            shades[index * 4] = shade
            shades[index * 4 + 1] = shade
            shades[index * 4 + 2] = shade
            shades[index * 4 + 3] = shade
        }
        drawIntoCanvas { canvas -> drawMotes(canvas.nativeCanvas, count) }
    }

    private fun drawMotes(canvas: android.graphics.Canvas, count: Int) {
        // Todas en una sola tanda: de una en una gastan varias veces más.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            canvas.drawVertices(
                android.graphics.Canvas.VertexMode.TRIANGLES,
                count * 8, corners, 0,
                null, 0,
                shades, 0,
                triangles, 0, count * 6,
                paint,
            )
            return
        }
        for (index in 0 until count) {
            val corner = index * 8
            paint.color = shades[index * 4]
            canvas.drawRect(corners[corner], corners[corner + 1], corners[corner + 4], corners[corner + 5], paint)
        }
    }

    /** Lo que no cambia mientras el cuadro tenga el mismo tamaño. */
    private fun prepareMotes(count: Int, width: Float, height: Float) {
        if (lifetimes.size == count && motesWidth == width && motesHeight == height) return
        motesWidth = width
        motesHeight = height
        lifetimes = DoubleArray(count)
        phases = DoubleArray(count)
        cycles = LongArray(count) { Long.MIN_VALUE }
        startX = FloatArray(count)
        startY = FloatArray(count)
        travelX = FloatArray(count)
        travelY = FloatArray(count)
        brightness = FloatArray(count)
        diameters = FloatArray(count)
        corners = FloatArray(count * 8)
        shades = IntArray(count * 4)
        triangles = ShortArray(count * 6) { (it / 6 * 4 + QUAD[it % 6]).toShort() }
        for (index in 0 until count) {
            randomState = index * GOLDEN
            lifetimes[index] = 0.3 + 0.35 * random()
            phases[index] = random()
        }
    }

    /** Sitio, rumbo y brillo de una mota al nacer; después solo se mueve en línea recta. */
    private fun spawn(index: Int, cycle: Long, width: Float, height: Float) {
        cycles[index] = cycle
        randomState = (index * GOLDEN + 2 * GOLDEN) xor (cycle * CYCLE_SALT)
        val x = random() * width
        val y = random() * height
        val angle = random() * 2 * PI
        val distance = (12 + 5 * random()) * lifetimes[index]
        // La mayoría son diminutas; unas pocas, algo mayores y más vivas.
        val weight = random()
        travelX[index] = (cos(angle) * distance).toFloat()
        travelY[index] = (sin(angle) * distance).toFloat()
        startX[index] = x.toFloat() - travelX[index] / 2
        startY[index] = y.toFloat() - travelY[index] / 2
        diameters[index] = (0.45 + 0.75 * weight * weight).toFloat()
        brightness[index] = (0.4 + 0.6 * random()).toFloat()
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
        val QUAD = intArrayOf(0, 1, 2, 0, 2, 3)
        const val GOLDEN = -0x61c8864680b583ebL
        const val CYCLE_SALT = -0x2e4ab5cd2e6d12fdL
        const val MASK_SCALE = 4f
    }
}
