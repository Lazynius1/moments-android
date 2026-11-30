package com.moments.android.views.yearrecap

import android.graphics.Bitmap
import android.text.format.DateFormat
import androidx.annotation.StringRes
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageShader
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import com.moments.android.R
import com.moments.android.views.feed.reactions.ReactionType
import java.text.NumberFormat
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalTime
import java.time.Month
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.time.format.TextStyle as JavaTextStyle
import java.util.Locale
import kotlin.random.Random

// MARK: - Paleta y tipografías (README: «Colores» / «Tipografías»)

internal object RecapColors {
    val Lime = Color(0xFFC8FF3D)
    val Pink = Color(0xFFFF3DA5)
    val Purple = Color(0xFF6B2BFF)
    val Ink = Color(0xFF0B1215)
    val Cream = Color(0xFFFAF9F6)
    val Orange = Color(0xFFFF7A2F)
    val Blue = Color(0xFF1F5BFF)
    val Teal = Color(0xFF00D1B2)
    val Stage = Color(0xFF050607)
}

/** Bricolage Grotesque con eje óptico grande (titulares y números). */
internal val RecapDisplay = FontFamily(
    Font(
        R.font.bricolage_grotesque,
        weight = FontWeight.ExtraBold,
        variationSettings = FontVariation.Settings(FontVariation.weight(800), FontVariation.Setting("opsz", 96f)),
    ),
    Font(
        R.font.bricolage_grotesque,
        weight = FontWeight.Bold,
        variationSettings = FontVariation.Settings(FontVariation.weight(700), FontVariation.Setting("opsz", 96f)),
    ),
)

/** Bricolage Grotesque para textos pequeños (etiquetas, chips, pies). */
internal val RecapText = FontFamily(
    Font(
        R.font.bricolage_grotesque,
        weight = FontWeight.ExtraBold,
        variationSettings = FontVariation.Settings(FontVariation.weight(800), FontVariation.Setting("opsz", 14f)),
    ),
    Font(
        R.font.bricolage_grotesque,
        weight = FontWeight.Bold,
        variationSettings = FontVariation.Settings(FontVariation.weight(700), FontVariation.Setting("opsz", 14f)),
    ),
    Font(
        R.font.bricolage_grotesque,
        weight = FontWeight.SemiBold,
        variationSettings = FontVariation.Settings(FontVariation.weight(600), FontVariation.Setting("opsz", 14f)),
    ),
)

/** Instrument Serif Italic (palabras de acento). */
internal val RecapSerif = FontFamily(
    Font(R.font.instrument_serif_italic, weight = FontWeight.Normal, style = FontStyle.Italic),
)

internal fun recapStyle(
    size: Float,
    weight: FontWeight = FontWeight.ExtraBold,
    color: Color = Color.White,
    letterSpacingEm: Float = 0f,
    lineHeight: Float? = null,
    align: TextAlign = TextAlign.Start,
    serif: Boolean = false,
): TextStyle = TextStyle(
    fontFamily = when {
        serif -> RecapSerif
        size >= 28f -> RecapDisplay
        else -> RecapText
    },
    fontWeight = if (serif) FontWeight.Normal else weight,
    fontStyle = if (serif) FontStyle.Italic else FontStyle.Normal,
    fontSize = size.sp,
    color = color,
    letterSpacing = letterSpacingEm.em,
    lineHeight = lineHeight?.let { (size * it).sp } ?: TextStyle.Default.lineHeight,
    lineHeightStyle = lineHeight?.let { LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.Both) },
    textAlign = align,
)

/** Texto del resumen (BasicText: sin heredar el tema Material). */
@Composable
internal fun RText(
    text: String,
    style: TextStyle,
    modifier: Modifier = Modifier,
    maxLines: Int = Int.MAX_VALUE,
    softWrap: Boolean = true,
) {
    BasicText(
        text = text,
        style = style,
        modifier = modifier,
        maxLines = maxLines,
        softWrap = softWrap,
        overflow = if (maxLines == Int.MAX_VALUE) TextOverflow.Clip else TextOverflow.Ellipsis,
    )
}

@Composable
internal fun RText(
    text: AnnotatedString,
    style: TextStyle,
    modifier: Modifier = Modifier,
    maxLines: Int = Int.MAX_VALUE,
) {
    BasicText(
        text = text,
        style = style,
        modifier = modifier,
        maxLines = maxLines,
        overflow = if (maxLines == Int.MAX_VALUE) TextOverflow.Clip else TextOverflow.Ellipsis,
    )
}

/**
 * Las traducciones marcan la palabra de acento con asteriscos: `Tu año\n*en Moments*`.
 * Lo marcado va en Instrument Serif Italic (o solo en color si [accentSerif] = false).
 */
internal fun accentText(
    raw: String,
    baseSize: Float,
    accentSize: Float = baseSize,
    accentColor: Color? = null,
    accentSerif: Boolean = true,
): AnnotatedString = buildAnnotatedString {
    val parts = raw.split('*')
    parts.forEachIndexed { index, part ->
        if (index % 2 == 1) {
            withStyle(
                SpanStyle(
                    fontFamily = if (accentSerif) RecapSerif else null,
                    fontStyle = if (accentSerif) FontStyle.Italic else null,
                    fontWeight = if (accentSerif) FontWeight.Normal else null,
                    fontSize = accentSize.sp,
                    color = accentColor ?: Color.Unspecified,
                    letterSpacing = if (accentSerif) (-0.01).em else androidx.compose.ui.unit.TextUnit.Unspecified,
                ),
            ) { append(part) }
        } else {
            append(part)
        }
    }
}

internal fun String.stripAccentMarks(): String = replace("*", "")

// MARK: - Reloj por pantalla + animaciones del prototipo

/**
 * Milisegundos desde que la pantalla aparece. Se lee dentro de `graphicsLayer {}` / draw,
 * así las animaciones solo invalidan la capa (sin recomponer).
 */
@Stable
internal class RecapClock {
    var ms by mutableLongStateOf(0L)

    fun progress(delayMs: Int, durationMs: Int): Float =
        ((ms - delayMs).toFloat() / durationMs).coerceIn(0f, 1f)
}

@Composable
internal fun rememberRecapClock(): RecapClock {
    val clock = remember { RecapClock() }
    LaunchedEffect(clock) {
        val start = withFrameMillis { it }
        while (true) {
            withFrameMillis { now -> clock.ms = now - start }
        }
    }
    return clock
}

/** `cubic-bezier(.2,.9,.2,1.15)` — .in */
internal val RiseEasing = CubicBezierEasing(0.2f, 0.9f, 0.2f, 1.15f)
/** `cubic-bezier(.3,1.6,.4,1)` — .pop / .wobble */
internal val PopEasing = CubicBezierEasing(0.3f, 1.6f, 0.4f, 1f)
/** `cubic-bezier(.2,.9,.2,1)` — .slideL */
internal val SlideEasing = CubicBezierEasing(0.2f, 0.9f, 0.2f, 1f)
/** `cubic-bezier(.2,1.3,.4,1)` — polaroids */
internal val DropEasing = CubicBezierEasing(0.2f, 1.3f, 0.4f, 1f)
internal val GrowEasing = CubicBezierEasing(0.3f, 1.5f, 0.4f, 1f)
internal val FlipEasing = CubicBezierEasing(0.4f, 1.4f, 0.5f, 1f)
internal val InOutEasing = CubicBezierEasing(0.42f, 0f, 0.58f, 1f)
internal val OutEasing = CubicBezierEasing(0f, 0f, 0.58f, 1f)

/** `@keyframes rise`: sube 40px y aparece. */
internal fun Modifier.rise(clock: RecapClock, delayMs: Int = 0): Modifier = graphicsLayer {
    val p = clock.progress(delayMs, 800)
    val e = RiseEasing.transform(p)
    alpha = e.coerceIn(0f, 1f)
    translationY = (1f - e) * 40.dp.toPx()
    val s = 0.96f + 0.04f * e
    scaleX = s
    scaleY = s
}

/** `@keyframes popin`: escala desde 0.2 con giro de -12°. */
internal fun Modifier.pop(clock: RecapClock, delayMs: Int = 0, baseRotation: Float = 0f): Modifier = graphicsLayer {
    val p = clock.progress(delayMs, 700)
    val e = PopEasing.transform(p)
    alpha = e.coerceIn(0f, 1f)
    val s = 0.2f + 0.8f * e
    scaleX = s
    scaleY = s
    rotationZ = baseRotation + (-12f) * (1f - e)
}

// MARK: - Grano de película

internal object RecapGrain {
    /** Tile de ruido generado una vez (píxeles aleatorios en gris). */
    val brush: ShaderBrush by lazy {
        val size = 160
        val random = Random(2026)
        val pixels = IntArray(size * size) {
            val v = random.nextInt(256)
            (140 shl 24) or (v shl 16) or (v shl 8) or v
        }
        val bitmap = Bitmap.createBitmap(pixels, size, size, Bitmap.Config.ARGB_8888)
        ShaderBrush(ImageShader(bitmap.asImageBitmap(), TileMode.Repeated, TileMode.Repeated))
    }

    /** `@keyframes grain` (steps(4) en 1 s). */
    private val jitter = listOf(Offset(0f, 0f), Offset(-0.03f, 0.02f), Offset(0.02f, -0.03f), Offset(-0.02f, -0.01f))

    fun offsetAt(ms: Long): Offset = jitter[((ms / 250) % 4).toInt()]
}

/** `.grain::after` — ruido en overlay con opacidad .16 y desplazamiento a saltos. */
internal fun Modifier.recapGrain(clock: RecapClock?, alpha: Float = 0.16f): Modifier = drawWithContent {
    drawContent()
    val jitter = RecapGrain.offsetAt(clock?.ms ?: 0L)
    val dx = jitter.x * size.width * 2f
    val dy = jitter.y * size.height * 2f
    // Grano a ~2 px de pantalla por celda, como el feTurbulence del prototipo.
    val cell = (density * 0.9f).coerceAtLeast(1f)
    val w = size.width
    val h = size.height
    clipRect(0f, 0f, w, h) {
        translate(dx, dy) {
            scale(cell, cell, pivot = Offset.Zero) {
                drawRect(
                    brush = RecapGrain.brush,
                    topLeft = Offset(-w / cell, -h / cell),
                    size = Size(w * 3f / cell, h * 3f / cell),
                    alpha = alpha,
                    blendMode = BlendMode.Overlay,
                )
            }
        }
    }
}

// MARK: - Formato localizado (java.time con el locale de la app)

@Composable
internal fun recapLocale(): Locale {
    val configuration = LocalConfiguration.current
    return remember(configuration) {
        configuration.locales.takeIf { !it.isEmpty }?.get(0) ?: Locale.getDefault()
    }
}

internal object RecapFormat {
    fun number(value: Int, locale: Locale): String = NumberFormat.getIntegerInstance(locale).format(value)

    fun monthName(month0: Int, locale: Locale): String {
        val month = Month.of(month0.coerceIn(0, 11) + 1)
        val standalone = month.getDisplayName(JavaTextStyle.FULL_STANDALONE, locale)
        val name = if (standalone.all { it.isDigit() }) month.getDisplayName(JavaTextStyle.FULL, locale) else standalone
        return name.replaceFirstChar { it.titlecase(locale) }
    }

    fun monthInitial(month0: Int, locale: Locale): String {
        val month = Month.of(month0.coerceIn(0, 11) + 1)
        val narrow = month.getDisplayName(JavaTextStyle.NARROW_STANDALONE, locale)
        val value = if (narrow.all { it.isDigit() }) month.getDisplayName(JavaTextStyle.NARROW, locale) else narrow
        return value.uppercase(locale)
    }

    /** `activeWeekday`: 0 = lunes. */
    fun weekdayName(weekday0: Int, locale: Locale): String {
        val day = DayOfWeek.of(weekday0.coerceIn(0, 6) + 1)
        val standalone = day.getDisplayName(JavaTextStyle.FULL_STANDALONE, locale)
        return if (standalone.all { it.isDigit() }) day.getDisplayName(JavaTextStyle.FULL, locale) else standalone
    }

    fun hour(hour: Int, locale: Locale): String =
        LocalTime.of(hour.coerceIn(0, 23), 0)
            .format(DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withLocale(locale))

    /** «8 ene» respetando el orden del idioma. */
    fun dayMonth(instant: Instant?, zone: String?, locale: Locale): String {
        if (instant == null) return ""
        val zoneId = runCatching { ZoneId.of(zone ?: "") }.getOrElse { ZoneId.systemDefault() }
        val pattern = DateFormat.getBestDateTimePattern(locale, "dMMM")
        return instant.atZone(zoneId).format(DateTimeFormatter.ofPattern(pattern, locale))
    }
}

/** `@{username}` sin duplicar la arroba. */
internal fun handle(username: String): String = if (username.isBlank()) "" else "@${username.removePrefix("@")}"

// MARK: - Personalidades

internal enum class RecapPersonality(
    val id: String,
    val emoji: String,
    @param:StringRes val nameRes: Int,
    @param:StringRes val descriptionRes: Int,
) {
    Storyteller("storyteller", "📖", R.string.year_recap_persona_storyteller_name, R.string.year_recap_persona_storyteller_desc),
    Explorer("explorer", "🧭", R.string.year_recap_persona_explorer_name, R.string.year_recap_persona_explorer_desc),
    NightOwl("nightOwl", "🦉", R.string.year_recap_persona_night_owl_name, R.string.year_recap_persona_night_owl_desc),
    EarlyBird("earlyBird", "🌅", R.string.year_recap_persona_early_bird_name, R.string.year_recap_persona_early_bird_desc),
    Inner("inner", "🫶", R.string.year_recap_persona_inner_name, R.string.year_recap_persona_inner_desc),
    Consistent("consistent", "🔁", R.string.year_recap_persona_consistent_name, R.string.year_recap_persona_consistent_desc),
    Heart("heart", "💞", R.string.year_recap_persona_heart_name, R.string.year_recap_persona_heart_desc),
    Original("original", "✨", R.string.year_recap_persona_original_name, R.string.year_recap_persona_original_desc),
    ;

    companion object {
        fun from(id: String?): RecapPersonality = entries.firstOrNull { it.id == id } ?: Original
    }
}

/** `signatureReaction` → emoji del enum de reacciones de la app. */
internal fun signatureEmoji(id: String?): String? = ReactionType.fromRaw(id)?.icon

@Composable
internal fun rememberCountUp(clock: RecapClock, target: Int, startDelayMs: Int = 250): Int {
    val value by remember(clock, target) {
        derivedStateOf {
            val p = clock.progress(startDelayMs, 1300)
            val k = 1f - (1f - p).let { it * it * it * it }
            (target * k).toInt().let { if (p >= 1f) target else it }
        }
    }
    return value
}
