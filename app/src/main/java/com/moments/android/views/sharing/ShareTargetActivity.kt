package com.moments.android.views.sharing

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color as AndroidColor
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.webkit.MimeTypeMap
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.AddCircleOutline
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.FilterNone
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import androidx.core.content.IntentCompat
import com.moments.android.MainActivity
import com.moments.android.R
import com.moments.android.services.sharing.SharedInboxStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import kotlin.math.abs
import kotlin.math.max

/**
 * Destino de «Compartir» del sistema (≡ iOS MomentsShareExtension): copia lo recibido a la
 * caché, deja elegir Momento, Historia o Mensaje y abre Moments en ese destino.
 */
class ShareTargetActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.auto(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.auto(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT),
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
        }
        val uris = sharedUris(intent)
        setContent {
            ShareTargetScreen(
                uris = uris,
                onCancel = { finish() },
                onChoose = { request ->
                    SharedInboxStore.submit(this, request)
                    startActivity(
                        Intent(this, MainActivity::class.java)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT),
                    )
                    finish()
                },
            )
        }
    }

    override fun finish() {
        super.finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, android.R.anim.fade_out)
    }

    private fun sharedUris(intent: Intent?): List<Uri> {
        if (intent == null) return emptyList()
        return when (intent.action) {
            Intent.ACTION_SEND ->
                listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
            Intent.ACTION_SEND_MULTIPLE ->
                IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
            else -> emptyList()
        }
    }
}

// MARK: - Carga

private enum class LoadPhase { LOADING, READY, FAILED }

private fun copyShared(activity: ComponentActivity, uri: Uri, index: Int, folder: File): SharedInboxStore.Item? {
    val resolver = activity.contentResolver
    val mime = resolver.getType(uri).orEmpty()
    val isVideo = mime.startsWith("video/")
    if (!isVideo && !mime.startsWith("image/")) return null
    val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime) ?: if (isVideo) "mp4" else "jpg"
    val target = File(folder, "$index.$ext")
    val copied = runCatching {
        resolver.openInputStream(uri)?.use { input ->
            FileOutputStream(target).use { output -> input.copyTo(output) }
        } != null
    }.getOrDefault(false)
    if (!copied || target.length() == 0L) return null

    return if (isVideo) {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(target.absolutePath)
            val duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toDoubleOrNull()?.div(1000.0)
            val frame = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                    retriever.getScaledFrameAtTime(100_000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 480, 480)
                } else {
                    retriever.getFrameAtTime(100_000)
                }
            }.getOrNull()
            SharedInboxStore.Item(Uri.fromFile(target), true, duration, frame)
        } catch (_: Exception) {
            SharedInboxStore.Item(Uri.fromFile(target), true, null, null)
        } finally {
            runCatching { retriever.release() }
        }
    } else {
        SharedInboxStore.Item(Uri.fromFile(target), false, null, decodeThumbnail(target, 480))
    }
}

/** Miniatura reducida y girada según EXIF (las fotos de cámara pueden ser enormes). */
internal fun decodeThumbnail(file: File, maxSide: Int): Bitmap? = runCatching {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.absolutePath, bounds)
    var sample = 1
    while (max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxSide) sample *= 2
    val bitmap = BitmapFactory.decodeFile(file.absolutePath, BitmapFactory.Options().apply { inSampleSize = sample })
        ?: return@runCatching null
    val degrees = when (
        android.media.ExifInterface(file.absolutePath).getAttributeInt(
            android.media.ExifInterface.TAG_ORIENTATION,
            android.media.ExifInterface.ORIENTATION_NORMAL,
        )
    ) {
        android.media.ExifInterface.ORIENTATION_ROTATE_90 -> 90f
        android.media.ExifInterface.ORIENTATION_ROTATE_180 -> 180f
        android.media.ExifInterface.ORIENTATION_ROTATE_270 -> 270f
        else -> 0f
    }
    if (degrees == 0f) {
        bitmap
    } else {
        val matrix = android.graphics.Matrix().apply { postRotate(degrees) }
        Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }
}.getOrNull()

// MARK: - Pantalla

private val Ink = Color(0xFF0B1215)
private val Cream = Color(0xFFFAF9F6)

@Composable
private fun ShareTargetScreen(
    uris: List<Uri>,
    onCancel: () -> Unit,
    onChoose: (SharedInboxStore.Request) -> Unit,
) {
    val activity = androidx.compose.ui.platform.LocalContext.current as ComponentActivity
    val isDark = isSystemInDarkTheme()
    val background = if (isDark) Ink else Cream
    val foreground = if (isDark) Cream else Ink
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()

    val packageId = remember { UUID.randomUUID().toString() }
    val items = remember { mutableStateListOf<SharedInboxStore.Item>() }
    var phase by remember { mutableStateOf(LoadPhase.LOADING) }
    var skipped by remember { mutableIntStateOf(0) }
    var visible by remember { mutableStateOf(false) }
    val lastTarget = remember { SharedInboxStore.lastTarget(activity) }

    LaunchedEffect(Unit) {
        visible = true
        SharedInboxStore.purge(activity)
        val folder = SharedInboxStore.folder(activity, packageId).apply { mkdirs() }
        skipped = max(0, uris.size - SharedInboxStore.MAX_ITEMS)
        uris.take(SharedInboxStore.MAX_ITEMS).forEachIndexed { index, uri ->
            withContext(Dispatchers.IO) { copyShared(activity, uri, index, folder) }?.let { items += it }
        }
        phase = if (items.isEmpty()) LoadPhase.FAILED else LoadPhase.READY
    }

    fun dismiss(then: () -> Unit) {
        visible = false
        scope.launch {
            delay(220)
            then()
        }
    }

    fun cancel() = dismiss {
        SharedInboxStore.folder(activity, packageId).deleteRecursively()
        onCancel()
    }

    BackHandler { cancel() }

    val storyReason = when {
        items.size > 1 -> stringResource(R.string.share_inbox_reason_story_single)
        items.firstOrNull()?.let { it.isVideo && (it.durationSeconds ?: 0.0) > SharedInboxStore.MAX_STORY_VIDEO_SECONDS } == true ->
            stringResource(R.string.share_inbox_reason_story_video_long)
        else -> null
    }
    val momentReason = if (items.any { it.isVideo && (it.durationSeconds ?: 0.0) > SharedInboxStore.MAX_MOMENT_VIDEO_SECONDS }) {
        stringResource(R.string.share_inbox_reason_moment_video_long)
    } else {
        null
    }

    val photoCount = items.count { !it.isVideo }
    val videoCount = items.count { it.isVideo }
    val summary = when (phase) {
        LoadPhase.LOADING -> stringResource(R.string.share_inbox_loading)
        LoadPhase.FAILED -> stringResource(R.string.share_inbox_error)
        LoadPhase.READY -> buildList {
            if (photoCount > 0) add(pluralStringResource(R.plurals.share_inbox_photos, photoCount, photoCount))
            if (videoCount > 0) add(pluralStringResource(R.plurals.share_inbox_videos, videoCount, videoCount))
            if (skipped > 0) add(stringResource(R.string.share_inbox_limit, SharedInboxStore.MAX_ITEMS))
        }.joinToString(" · ")
    }

    val scrimAlpha by animateFloatAsState(if (visible) 0.4f else 0f, tween(220), label = "scrim")
    Box(Modifier.fillMaxSize()) {
        Box(
            Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = scrimAlpha))
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { cancel() },
        )
        AnimatedVisibility(
            visible = visible,
            modifier = Modifier.align(Alignment.BottomCenter),
            enter = slideInVertically(spring(dampingRatio = 0.86f, stiffness = Spring.StiffnessMediumLow)) { it } + fadeIn(),
            exit = slideOutVertically(tween(220)) { it } + fadeOut(tween(220)),
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(topStart = 32.dp, topEnd = 32.dp))
                    .background(background)
                    .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}
                    .navigationBarsPadding()
                    .padding(bottom = 8.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Box(
                    Modifier
                        .padding(top = 10.dp)
                        .size(width = 38.dp, height = 5.dp)
                        .clip(CircleShape)
                        .background(foreground.copy(alpha = 0.18f)),
                )
                PreviewFan(items = items, isLoading = phase == LoadPhase.LOADING, modifier = Modifier.padding(top = 22.dp))
                Text(
                    stringResource(R.string.share_inbox_title),
                    color = foreground,
                    fontSize = 24.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(top = 18.dp),
                )
                Text(
                    summary,
                    color = foreground.copy(alpha = 0.55f),
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.padding(top = 4.dp),
                )
                Column(
                    Modifier
                        .padding(top = 22.dp)
                        .padding(horizontal = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    listOf(
                        SharedInboxStore.Target.MOMENT to momentReason,
                        SharedInboxStore.Target.STORY to storyReason,
                        SharedInboxStore.Target.MESSAGE to null,
                    ).forEach { (target, reason) ->
                        val enabled = phase == LoadPhase.READY && reason == null
                        DestinationRow(
                            target = target,
                            reason = if (phase == LoadPhase.READY) reason else null,
                            isLast = lastTarget == target && enabled,
                            enabled = enabled,
                            foreground = foreground,
                            background = background,
                            onClick = {
                                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                val request = SharedInboxStore.Request(packageId, target, items.toList())
                                dismiss { onChoose(request) }
                            },
                        )
                    }
                }
                Text(
                    stringResource(R.string.share_inbox_cancel),
                    color = foreground.copy(alpha = 0.7f),
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier
                        .padding(top = 8.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .clickable { cancel() }
                        .padding(horizontal = 32.dp, vertical = 14.dp),
                )
            }
        }
    }
}

@Composable
private fun DestinationRow(
    target: SharedInboxStore.Target,
    reason: String?,
    isLast: Boolean,
    enabled: Boolean,
    foreground: Color,
    background: Color,
    onClick: () -> Unit,
) {
    val icon: ImageVector = when (target) {
        SharedInboxStore.Target.MOMENT -> Icons.Outlined.FilterNone
        SharedInboxStore.Target.STORY -> Icons.Outlined.AddCircleOutline
        SharedInboxStore.Target.MESSAGE -> Icons.AutoMirrored.Outlined.Send
    }
    val title = stringResource(
        when (target) {
            SharedInboxStore.Target.MOMENT -> R.string.share_inbox_moment_title
            SharedInboxStore.Target.STORY -> R.string.share_inbox_story_title
            SharedInboxStore.Target.MESSAGE -> R.string.share_inbox_message_title
        },
    )
    val subtitle = reason ?: stringResource(
        when (target) {
            SharedInboxStore.Target.MOMENT -> R.string.share_inbox_moment_subtitle
            SharedInboxStore.Target.STORY -> R.string.share_inbox_story_subtitle
            SharedInboxStore.Target.MESSAGE -> R.string.share_inbox_message_subtitle
        },
    )
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) 0.97f else 1f, tween(150), label = "press")
    val shape = RoundedCornerShape(22.dp)

    Row(
        Modifier
            .fillMaxWidth()
            .scale(scale)
            .graphicsLayer { alpha = if (enabled) 1f else 0.45f }
            .clip(shape)
            .background(foreground.copy(alpha = 0.04f))
            .border(BorderStroke(1.dp, foreground.copy(alpha = if (isLast) 0.22f else 0.08f)), shape)
            .clickable(enabled = enabled, interactionSource = interaction, indication = null, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(46.dp)
                .clip(CircleShape)
                .background(if (isLast) foreground else foreground.copy(alpha = 0.08f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, contentDescription = null, tint = if (isLast) background else foreground, modifier = Modifier.size(22.dp))
        }
        Column(
            Modifier
                .weight(1f)
                .padding(start = 14.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(title, color = foreground, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                if (isLast) {
                    Text(
                        stringResource(R.string.share_inbox_last),
                        color = foreground.copy(alpha = 0.6f),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier
                            .padding(start = 8.dp)
                            .clip(CircleShape)
                            .background(foreground.copy(alpha = 0.08f))
                            .padding(horizontal = 7.dp, vertical = 2.dp),
                    )
                }
            }
            Text(
                subtitle,
                color = foreground.copy(alpha = if (reason == null) 0.55f else 0.75f),
                fontSize = 13.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Icon(
            Icons.Outlined.ChevronRight,
            contentDescription = null,
            tint = foreground.copy(alpha = 0.3f),
            modifier = Modifier.size(20.dp),
        )
    }
}

@Composable
private fun PreviewFan(items: List<SharedInboxStore.Item>, isLoading: Boolean, modifier: Modifier = Modifier) {
    val shown = items.take(3)
    Box(modifier.height(170.dp).fillMaxWidth(), contentAlignment = Alignment.Center) {
        if (shown.isEmpty()) {
            Box(
                Modifier
                    .size(width = 120.dp, height = 156.dp)
                    .clip(RoundedCornerShape(22.dp))
                    .background(Color.Gray.copy(alpha = 0.15f)),
                contentAlignment = Alignment.Center,
            ) {
                if (isLoading) CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 2.5.dp)
            }
        }
        shown.forEachIndexed { index, item ->
            val spread = index - (shown.size - 1) / 2f
            PreviewCard(
                item = item,
                modifier = Modifier
                    .zIndex(index.toFloat())
                    .graphicsLayer {
                        translationX = spread * 40.dp.toPx()
                        translationY = abs(spread) * 8.dp.toPx()
                    }
                    .rotate(spread * 8f),
            )
        }
        if (items.size > 3) {
            Text(
                "+${items.size - 3}",
                color = Color.White,
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier
                    .zIndex(10f)
                    .graphicsLayer {
                        translationX = 74.dp.toPx()
                        translationY = 64.dp.toPx()
                    }
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.7f))
                    .padding(horizontal = 9.dp, vertical = 4.dp),
            )
        }
    }
}

@Composable
private fun PreviewCard(item: SharedInboxStore.Item, modifier: Modifier = Modifier) {
    val shape = RoundedCornerShape(22.dp)
    Box(
        modifier
            .size(width = 120.dp, height = 156.dp)
            .shadow(12.dp, shape)
            .clip(shape)
            .background(Color.Gray.copy(alpha = 0.2f))
            .border(3.dp, Color.White.copy(alpha = 0.9f), shape),
    ) {
        item.thumbnail?.let { bitmap ->
            Image(
                bitmap = bitmap.asImageBitmap(),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }
        if (item.isVideo) {
            Row(
                Modifier
                    .align(Alignment.BottomStart)
                    .padding(9.dp)
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.55f))
                    .padding(horizontal = 7.dp, vertical = 3.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Filled.PlayArrow, contentDescription = null, tint = Color.White, modifier = Modifier.size(12.dp))
                item.durationSeconds?.let { seconds ->
                    val total = seconds.toInt()
                    Spacer(Modifier.width(3.dp))
                    Text(
                        "%d:%02d".format(total / 60, total % 60),
                        color = Color.White,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }
    }
}
