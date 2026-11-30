package com.moments.android.views.yearrecap

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.google.firebase.auth.FirebaseAuth
import com.moments.android.coordinators.AsyncProfileImageView

/** Márgenes seguros (en unidades de diseño del prototipo, 390 de ancho). */
internal data class RecapInsets(val top: Dp, val bottom: Dp)

internal val LocalRecapInsets = staticCompositionLocalOf { RecapInsets(24.dp, 0.dp) }

/** `.pad` del prototipo: 84px arriba (incluida la barra de estado), 26 a los lados, 34 abajo. */
@Composable
internal fun RecapPad(
    modifier: Modifier = Modifier,
    start: Dp = 26.dp,
    horizontalAlignment: Alignment.Horizontal = Alignment.Start,
    content: @Composable ColumnScope.() -> Unit,
) {
    val insets = LocalRecapInsets.current
    Column(
        modifier
            .fillMaxSize()
            .padding(start = start, end = 26.dp, top = insets.top + 76.dp, bottom = insets.bottom + 34.dp),
        horizontalAlignment = horizontalAlignment,
        content = content,
    )
}

@Composable
internal fun RecapKicker(text: String, color: Color, modifier: Modifier = Modifier, align: TextAlign = TextAlign.Start) {
    val locale = recapLocale()
    RText(
        text = text.uppercase(locale),
        style = recapStyle(14f, FontWeight.Bold, color, letterSpacingEm = 0.14f, align = align),
        modifier = modifier,
    )
}

/** Foto de perfil propia: URL del resumen o, si no hay, la del perfil por uid. */
@Composable
internal fun RecapOwnAvatar(url: String?, modifier: Modifier = Modifier, preloaded: ImageBitmap? = null) {
    Box(modifier.clip(CircleShape).background(RecapColors.Purple)) {
        when {
            preloaded != null -> Image(
                bitmap = preloaded,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
            !url.isNullOrBlank() -> AsyncImage(
                model = url,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
            else -> AsyncProfileImageView(
                userId = FirebaseAuth.getInstance().currentUser?.uid.orEmpty(),
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

// MARK: - Gota de colores (`.blob`)

private val BlobFrom = floatArrayOf(42f, 58f, 63f, 37f, 41f, 44f, 56f, 59f)
private val BlobTo = floatArrayOf(61f, 39f, 35f, 65f, 58f, 61f, 39f, 42f)

/** `border-radius: a b c d / e f g h` interpolado entre los dos keyframes de `@keyframes morph`. */
internal fun blobPath(size: Size, morph: Float): Path {
    val r = FloatArray(8) { (BlobFrom[it] + (BlobTo[it] - BlobFrom[it]) * morph) / 100f }
    val w = size.width
    val h = size.height
    return Path().apply {
        addRoundRect(
            RoundRect(
                left = 0f,
                top = 0f,
                right = w,
                bottom = h,
                topLeftCornerRadius = CornerRadius(r[0] * w, r[4] * h),
                topRightCornerRadius = CornerRadius(r[1] * w, r[5] * h),
                bottomRightCornerRadius = CornerRadius(r[2] * w, r[6] * h),
                bottomLeftCornerRadius = CornerRadius(r[3] * w, r[7] * h),
            ),
        )
    }
}

internal val RecapConicColors = listOf(
    RecapColors.Lime,
    RecapColors.Pink,
    RecapColors.Purple,
    RecapColors.Orange,
    RecapColors.Lime,
)

/** Morph de 6 s (ida y vuelta) + giro de 9 s. Con [clock] nulo se dibuja estático. */
@Composable
internal fun MorphingBlob(
    clock: RecapClock?,
    modifier: Modifier = Modifier,
    size: Dp = 210.dp,
    ringInset: Dp = 14.dp,
    borderWidth: Dp = 6.dp,
    avatar: @Composable (Modifier) -> Unit,
) {
    Box(modifier.size(size), contentAlignment = Alignment.Center) {
        Canvas(Modifier.requiredSize(size + ringInset * 2)) {
            val ms = clock?.ms ?: 1500L
            val t = (ms % 6000L) / 6000f
            val morph = if (t < 0.5f) InOutEasing.transform(t * 2f) else InOutEasing.transform((1f - t) * 2f)
            val angle = (ms % 9000L) / 9000f * 360f
            rotate(angle) {
                drawPath(
                    path = blobPath(this.size, morph),
                    brush = Brush.sweepGradient(RecapConicColors, center = center),
                )
            }
        }
        avatar(
            Modifier
                .size(size - 10.dp)
                .border(borderWidth, RecapColors.Ink, CircleShape),
        )
    }
}

// MARK: - Filas de texto gigante (`.marq`)

@Composable
internal fun MarqueeRow(
    text: String,
    clock: RecapClock?,
    modifier: Modifier = Modifier,
    reverse: Boolean = false,
    filled: Boolean = false,
    color: Color = Color.White.copy(alpha = 0.16f),
) {
    var spanWidth by remember { mutableIntStateOf(0) }
    val strokePx = with(LocalDensity.current) { 2.dp.toPx() }
    val style = recapStyle(170f, FontWeight.ExtraBold, color, letterSpacingEm = -0.06f, lineHeight = 0.86f)
        .let { if (filled) it else it.copy(drawStyle = Stroke(width = strokePx)) }
    Row(
        modifier
            .fillMaxWidth()
            .wrapContentWidth(Alignment.Start, unbounded = true)
            .graphicsLayer {
                val p = ((clock?.ms ?: 0L) % 14_000L) / 14_000f
                val f = if (reverse) 1f - p else p
                translationX = -f * spanWidth
            },
    ) {
        RText(
            text,
            style,
            Modifier
                .padding(end = 30.dp)
                .onSizeChanged { spanWidth = it.width },
            maxLines = 1,
            softWrap = false,
        )
        RText(text, style, Modifier.padding(end = 30.dp), maxLines = 1, softWrap = false)
    }
}

// MARK: - Polaroid

@Composable
internal fun RecapPolaroid(
    imageUrl: String?,
    caption: String,
    detail: String?,
    modifier: Modifier = Modifier,
    width: Dp = 170.dp,
    imageHeight: Dp = 150.dp,
    padding: Dp = 9.dp,
    captionSize: Float = 19f,
    radius: Dp = 6.dp,
    overlay: @Composable BoxScope.() -> Unit = {},
) {
    Box(modifier.width(width)) {
        Column(
            Modifier
                .shadow(20.dp, RoundedCornerShape(radius), ambientColor = Color.Black.copy(0.35f), spotColor = Color.Black.copy(0.35f))
                .background(Color.White, RoundedCornerShape(radius))
                .padding(start = padding, end = padding, top = padding, bottom = padding + 3.dp),
        ) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(imageHeight)
                    .clip(RoundedCornerShape(radius / 2))
                    .background(RecapColors.Ink.copy(alpha = 0.08f)),
            ) {
                if (!imageUrl.isNullOrBlank()) {
                    AsyncImage(
                        model = imageUrl,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
            RText(
                caption,
                recapStyle(captionSize, color = RecapColors.Ink, serif = true, lineHeight = 1.05f),
                Modifier.padding(top = 6.dp),
                maxLines = 1,
            )
            if (!detail.isNullOrBlank()) {
                RText(
                    detail,
                    recapStyle(11f, FontWeight.Bold, RecapColors.Ink.copy(alpha = 0.6f)),
                    maxLines = 1,
                )
            }
        }
        overlay()
    }
}

/** `.sticker` / `.badge`: círculo de color con texto centrado. */
@Composable
internal fun RecapStickerCircle(
    color: Color,
    size: Dp,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier
            .size(size)
            .background(color, CircleShape)
            .padding(10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = androidx.compose.foundation.layout.Arrangement.Center,
        content = content,
    )
}
