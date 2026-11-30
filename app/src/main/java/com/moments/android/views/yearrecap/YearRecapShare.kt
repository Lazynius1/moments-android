package com.moments.android.views.yearrecap

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.core.graphics.drawable.toBitmap
import coil.imageLoader
import coil.request.ImageRequest
import coil.request.SuccessResult
import com.moments.android.R
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileOutputStream
import java.util.Locale

/** Tamaño de las imágenes para compartir (historia 9:16). */
internal const val RECAP_SHARE_WIDTH = 1080
internal const val RECAP_SHARE_HEIGHT = 1920

/** Ancho de diseño del lienzo de compartir (= ancho del prototipo). */
private const val SHARE_DESIGN_WIDTH = 390f

internal enum class RecapShareKind { Summary, Personality }

/**
 * Renderiza composables fuera de pantalla a un bitmap 1080×1920 con `GraphicsLayer`:
 * el host compone el contenido a ese tamaño exacto, lo graba en la capa sin pintarlo
 * en pantalla y devuelve `toImageBitmap()`.
 */
@Stable
internal class RecapCaptureController {
    internal class Job(val content: @Composable () -> Unit) {
        val result = CompletableDeferred<Bitmap?>()
    }

    internal var job by mutableStateOf<Job?>(null)
        private set

    suspend fun capture(content: @Composable () -> Unit): Bitmap? {
        val pending = Job(content)
        job = pending
        return try {
            withTimeoutOrNull(6_000L) { pending.result.await() }
        } finally {
            if (job === pending) job = null
        }
    }
}

@Composable
internal fun RecapCaptureHost(controller: RecapCaptureController) {
    val job = controller.job ?: return
    key(job) {
        val layer = rememberGraphicsLayer()
        CompositionLocalProvider(
            androidx.compose.ui.platform.LocalDensity provides Density(RECAP_SHARE_WIDTH / SHARE_DESIGN_WIDTH, 1f),
        ) {
            Box(
                Modifier
                    // Ocupa 1×1 en el árbol; el contenido se mide a 1080×1920 exactos.
                    .layout { measurable, _ ->
                        val placeable = measurable.measure(Constraints.fixed(RECAP_SHARE_WIDTH, RECAP_SHARE_HEIGHT))
                        layout(1, 1) { placeable.place(0, 0) }
                    }
                    .drawWithContent {
                        // Se graba en la capa pero no se dibuja en pantalla.
                        layer.record { this@drawWithContent.drawContent() }
                    },
            ) {
                job.content()
            }
        }
        LaunchedEffect(job) {
            repeat(3) { withFrameNanos { } }
            val bitmap = runCatching {
                val captured = layer.toImageBitmap().asAndroidBitmap()
                // Copia en software: los bitmaps de hardware no se pueden comprimir en todas las versiones.
                captured.copy(Bitmap.Config.ARGB_8888, false)
            }.getOrNull()
            job.result.complete(bitmap)
        }
    }
}

// MARK: - Lienzos para compartir (solo datos propios)

/** Tarjeta final sobre la malla de color. Sin nombres ni fotos de otras personas. */
@Composable
internal fun RecapSummaryShareCanvas(recap: YearRecap, avatar: ImageBitmap?, locale: Locale) {
    val clock = remember { RecapClock().apply { ms = 2_600L } }
    Box(
        Modifier
            .fillMaxSize()
            .background(RecapColors.Ink),
    ) {
        RecapMesh(clock, Modifier.fillMaxSize())
        Column(
            Modifier
                .fillMaxSize()
                .padding(horizontal = 26.dp, vertical = 40.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            RecapKicker(
                stringResource(R.string.year_recap_final_kicker),
                Color.White,
                Modifier.fillMaxWidth(),
                TextAlign.Center,
            )
            RecapSummaryCard(recap, locale, avatar, Modifier.padding(top = 14.dp))
        }
    }
}

/** Carta de personalidad (cara delantera) sobre tinta con grano. */
@Composable
internal fun RecapPersonalityShareCanvas(recap: YearRecap, locale: Locale) {
    val clock = remember { RecapClock().apply { ms = 1_200L } }
    Box(
        Modifier
            .fillMaxSize()
            .background(RecapColors.Ink)
            .recapGrain(clock),
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .padding(horizontal = 26.dp, vertical = 48.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            androidx.compose.foundation.text.BasicText(
                accentText(
                    stringResource(R.string.year_recap_personality_share_kicker).uppercase(locale),
                    14f,
                    accentColor = RecapColors.Lime,
                    accentSerif = false,
                ),
                style = recapStyle(14f, FontWeight.Bold, letterSpacingEm = 0.14f, align = TextAlign.Center),
            )
            Spacer(Modifier.height(22.dp))
            PersonalityCardFront(recap, locale, clock, Modifier.size(320.dp, 500.dp))
            Spacer(Modifier.height(30.dp))
            Image(
                painter = painterResource(R.drawable.login_logo_wordmark),
                contentDescription = "Moments",
                colorFilter = ColorFilter.tint(Color.White),
                contentScale = ContentScale.FillHeight,
                modifier = Modifier.height(20.dp),
            )
            RText(
                "${handle(recap.username)} · ${recap.year}",
                recapStyle(13f, FontWeight.Bold, Color.White.copy(alpha = 0.7f), align = TextAlign.Center),
                Modifier.padding(top = 10.dp),
                maxLines = 1,
            )
        }
    }
}

// MARK: - Ficheros e intents

internal object YearRecapShareFiles {
    /** Mismo FileProvider de la app; `year_recap/` declarado en `notification_file_paths.xml`. */
    private const val FILE_PROVIDER_AUTHORITY_SUFFIX = ".notification.fileprovider"

    suspend fun save(context: Context, bitmap: Bitmap, kind: RecapShareKind): File? = withContext(Dispatchers.IO) {
        runCatching {
            val dir = File(context.cacheDir, "year_recap").apply { mkdirs() }
            dir.listFiles()?.forEach { it.delete() }
            val name = when (kind) {
                RecapShareKind.Summary -> "moments_recap_${System.currentTimeMillis()}.png"
                RecapShareKind.Personality -> "moments_personality_${System.currentTimeMillis()}.png"
            }
            val file = File(dir, name)
            FileOutputStream(file).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            file
        }.getOrNull()
    }

    fun shareSheet(context: Context, file: File) {
        val uri = FileProvider.getUriForFile(context, context.packageName + FILE_PROVIDER_AUTHORITY_SUFFIX, file)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "image/png"
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newRawUri(null, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(send, null).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
    }

    fun creatorUri(file: File): Uri = Uri.fromFile(file)

    /** Foto propia precargada en software para que salga en la captura. */
    suspend fun loadAvatar(context: Context, url: String?): ImageBitmap? {
        if (url.isNullOrBlank()) return null
        val request = ImageRequest.Builder(context)
            .data(url)
            .size(256)
            .allowHardware(false)
            .build()
        val result = context.imageLoader.execute(request)
        return (result as? SuccessResult)?.drawable?.toBitmap()?.asImageBitmap()
    }
}
