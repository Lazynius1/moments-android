package com.moments.android.views.sharing

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.google.firebase.auth.FirebaseAuth
import com.moments.android.R
import com.moments.android.models.MediaItemFeedCrop
import com.moments.android.notifications.services.InAppActionToast
import com.moments.android.notifications.services.InAppNotificationService
import com.moments.android.services.messaging.DirectMessageRoute
import com.moments.android.services.messaging.MessageRequestService
import com.moments.android.services.sharing.SharedInboxStore
import com.moments.android.utilities.HapticManager
import com.moments.android.views.creator.CreatorAspectRatio
import com.moments.android.views.creator.CreatorFlow
import com.moments.android.views.creator.CreatorMedia
import com.moments.android.views.creator.CreatorView
import com.moments.android.views.creator.StoryVideoMode
import com.moments.android.views.creator.StoryVideoProcessingService
import com.moments.android.views.creator.StoryVideoTrimEditorView
import com.moments.android.views.creator.creatoruikit.StoryLongVideoDecisionOverlay
import com.moments.android.views.creator.creatoruikit.storyMediaFromUri
import com.moments.android.views.feed.sharing.ShareRecipientsPickerSheet
import com.moments.android.views.messaging.core.MessageType
import com.moments.android.views.messaging.services.ChatService
import com.moments.android.views.shared.AIContentProvenance
import com.moments.android.views.feed.rememberAdaptiveColors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Date
import java.util.UUID
import kotlin.math.ceil

/**
 * Presenta lo que llega desde «Compartir en Moments» encima de la app ya autenticada
 * (≡ iOS `SharedInboxDestinationView`).
 */
@Composable
fun SharedInboxHost() {
    val request by SharedInboxStore.request.collectAsState()
    val current = request ?: return
    val context = LocalContext.current

    var momentMedia by remember(current.id) { mutableStateOf<List<CreatorMedia>?>(null) }
    var storyMedia by remember(current.id) { mutableStateOf<CreatorMedia?>(null) }

    LaunchedEffect(current.id) {
        when (current.target) {
            SharedInboxStore.Target.MOMENT ->
                momentMedia = withContext(Dispatchers.IO) { buildMomentMedia(context, current.items) }
            SharedInboxStore.Target.STORY ->
                storyMedia = withContext(Dispatchers.IO) {
                    current.items.firstOrNull()?.let { storyMediaFromUri(context, it.uri, detectAIMetadata = true) }
                }
            SharedInboxStore.Target.MESSAGE -> Unit
        }
    }

    Dialog(
        onDismissRequest = { SharedInboxStore.finish() },
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
            dismissOnBackPress = true,
            dismissOnClickOutside = false,
        ),
    ) {
        val surface = rememberAdaptiveColors().surfaceBackground
        Box(Modifier.fillMaxSize().background(surface)) {
            Box(
                Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(WindowInsets.statusBars.union(WindowInsets.navigationBars)),
            ) {
                when (current.target) {
                    SharedInboxStore.Target.MOMENT -> momentMedia?.let { media ->
                        val flow = when {
                            media.all { it.isVideo } -> CreatorFlow.VIDEO_EDITING
                            media.none { it.isVideo } -> CreatorFlow.MEDIA_EDITING
                            else -> CreatorFlow.CAPTION_AND_DETAILS
                        }
                        CreatorView(
                            showCreatorView = true,
                            onShowCreatorViewChange = { if (!it) SharedInboxStore.finish() },
                            isCreatingStory = false,
                            onIsCreatingStoryChange = {},
                            initialMedia = media,
                            initialMomentFlow = flow,
                            modifier = Modifier.fillMaxSize(),
                        )
                    } ?: Loading()
                    SharedInboxStore.Target.STORY -> storyMedia?.let { media ->
                        SharedStoryDestination(media, current.items.firstOrNull()?.thumbnail)
                    } ?: Loading()
                    SharedInboxStore.Target.MESSAGE -> SharedMessageComposer(current.items)
                }
            }
        }
    }
}

@Composable
private fun Loading() {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        CircularProgressIndicator()
    }
}

/** Igual que el selector del sistema del creador: encuadre completo, formato del feed. */
private fun buildMomentMedia(context: Context, items: List<SharedInboxStore.Item>): List<CreatorMedia> =
    items.mapNotNull { item ->
        val base = storyMediaFromUri(context, item.uri) ?: return@mapNotNull null
        val cardAspect = CreatorAspectRatio.fromFeedPostRatio(base.aspectRatio.ratio)
        CreatorMedia(
            uri = item.uri,
            isVideo = item.isVideo,
            durationSeconds = item.durationSeconds ?: base.durationSeconds,
            aspectRatio = cardAspect,
            recommendedAspectRatio = base.aspectRatio,
            feedCrop = MediaItemFeedCrop.fullBounds(cardAspect.displayName),
            isAIGenerated = AIContentProvenance.isAIGenerated(context, item.uri),
        )
    }

/** Historia: más de 60 s → trocear en partes o recortar, como en la galería de historias. */
@Composable
private fun SharedStoryDestination(media: CreatorMedia, thumbnail: Bitmap?) {
    val duration = media.durationSeconds ?: 0.0
    val needsDecision = media.isVideo && duration > StoryVideoProcessingService.maxStorySegmentDuration
    var ready by remember { mutableStateOf(if (needsDecision) null else media) }
    var trimming by remember { mutableStateOf(false) }

    val readyMedia = ready
    when {
        readyMedia != null -> CreatorView(
            showCreatorView = true,
            onShowCreatorViewChange = { if (!it) SharedInboxStore.finish() },
            isCreatingStory = true,
            onIsCreatingStoryChange = {},
            initialMedia = listOf(readyMedia),
            modifier = Modifier.fillMaxSize(),
        )
        trimming -> StoryVideoTrimEditorView(
            videoUri = media.uri,
            duration = duration,
            onCancel = { trimming = false },
            onComplete = { trimmed ->
                trimming = false
                ready = trimmed.copy(isAIGenerated = media.isAIGenerated)
            },
        )
        else -> Box(Modifier.fillMaxSize().background(Color.Black)) {
            thumbnail?.let {
                Image(
                    bitmap = it.asImageBitmap(),
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                    alpha = 0.35f,
                )
            }
            StoryLongVideoDecisionOverlay(
                duration = duration,
                partCount = ceil(duration / StoryVideoProcessingService.maxStorySegmentDuration).toInt().coerceAtLeast(2),
                canAutoSplit = duration <= StoryVideoProcessingService.maxAutoSplitDuration,
                thumbnail = thumbnail,
                onConfirmSplit = {
                    ready = media.copy(storyVideoMode = StoryVideoMode.AUTO_SPLIT, durationSeconds = duration)
                },
                onEdit = { trimming = true },
                onCancel = { SharedInboxStore.finish() },
            )
        }
    }
}

// MARK: - Enviar por mensaje

private val sendScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

@Composable
private fun SharedMessageComposer(items: List<SharedInboxStore.Item>) {
    val context = LocalContext.current
    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(top = 16.dp, bottom = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items.forEach { item ->
                Box(
                    Modifier
                        .size(width = 64.dp, height = 84.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color.Gray.copy(alpha = 0.2f)),
                ) {
                    item.thumbnail?.let {
                        Image(
                            bitmap = it.asImageBitmap(),
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                    if (item.isVideo) {
                        Icon(
                            Icons.Filled.PlayArrow,
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier
                                .align(Alignment.BottomStart)
                                .padding(5.dp)
                                .size(20.dp)
                                .clip(CircleShape)
                                .background(Color.Black.copy(alpha = 0.55f))
                                .padding(3.dp),
                        )
                    }
                }
            }
        }
        ShareRecipientsPickerSheet(
            title = stringResource(R.string.share_send_to),
            showsBackButton = false,
            flexibleListHeight = true,
            onDismiss = { SharedInboxStore.finish() },
            onSend = { selected, conversations ->
                val recipients = selected.filter { it.isNotBlank() }.sorted()
                if (recipients.isEmpty()) return@ShareRecipientsPickerSheet
                val singleName = if (recipients.size == 1) {
                    conversations.firstOrNull { it.otherParticipantId == recipients.first() }?.otherParticipantUsername
                } else {
                    null
                }
                // Se cierra al momento; el progreso y el resultado van en el aviso superior.
                sendShared(context.applicationContext, items, recipients, singleName)
                SharedInboxStore.finish()
            },
        )
    }
}

private fun sendShared(context: Context, items: List<SharedInboxStore.Item>, recipients: List<String>, singleName: String?) {
    val senderId = FirebaseAuth.getInstance().currentUser?.uid ?: return
    InAppNotificationService.showActionToast(
        InAppActionToast.create(
            prefix = context.getString(R.string.share_inbox_sending),
            holds = true,
            showsProgress = true,
        ),
    )
    sendScope.launch {
        val payloads = withContext(Dispatchers.IO) { items.mapNotNull { payloadFor(it) } }
        val coordinator = MessageRequestService()
        var failed = 0
        var requestOnly = 0
        for (userId in recipients) {
            runCatching {
                val conversationId = when (val route = coordinator.resolveRoute(userId)) {
                    is DirectMessageRoute.Conversation -> route.id
                    is DirectMessageRoute.ConversationDraft -> coordinator.activateConversationDraft(userId, route.threadId)
                    is DirectMessageRoute.IncomingRequest -> coordinator.acceptIncomingThread(route.threadId).conversationId
                    // Las solicitudes solo admiten texto: sin chat abierto no se mandan fotos.
                    is DirectMessageRoute.OutgoingRequest -> null
                }
                if (conversationId == null) {
                    requestOnly += 1
                    return@runCatching
                }
                val batchId = if (payloads.size > 1) UUID.randomUUID().toString() else null
                payloads.forEach { (type, data) ->
                    ChatService.sendMediaMessage(
                        conversationId = conversationId,
                        senderId = senderId,
                        type = type,
                        mediaData = data,
                        fileName = null,
                        messageId = UUID.randomUUID().toString(),
                        mediaBatchId = batchId,
                        isVanishModeMessage = false,
                        vanishExpiresAt = null as Date?,
                        replyTo = null,
                    ).getOrThrow()
                }
            }.onFailure { failed += 1 }
        }

        val sent = recipients.size - failed - requestOnly
        if (failed == 0 && requestOnly == 0) {
            HapticManager.shared.success()
            val toast = if (!singleName.isNullOrBlank()) {
                // «Enviado a %1$s»: el nombre va en negrita y en el orden de cada idioma.
                val parts = context.getString(R.string.share_inbox_sent_to, "\u0000").split("\u0000")
                InAppActionToast.create(
                    prefix = parts.first(),
                    emphasis = "@$singleName",
                    suffix = parts.getOrElse(1) { "" },
                )
            } else {
                InAppActionToast.create(
                    prefix = if (sent == 1) {
                        context.getString(R.string.share_send_success_title)
                    } else {
                        context.resources.getQuantityString(R.plurals.share_inbox_sent_to_count, sent, sent)
                    },
                )
            }
            InAppNotificationService.showActionToast(toast)
        } else {
            HapticManager.shared.error()
            val message = if (requestOnly > 0 && failed == 0) {
                context.getString(R.string.share_inbox_request_only)
            } else {
                context.getString(R.string.messaging_forward_partial_failure, failed + requestOnly, recipients.size)
            }
            InAppNotificationService.showActionToast(
                InAppActionToast.create(prefix = message, durationMs = 4_000L, isError = true),
            )
        }
    }
}

private fun payloadFor(item: SharedInboxStore.Item): Pair<MessageType, ByteArray>? {
    val file = item.uri.path?.let(::File) ?: return null
    return if (item.isVideo) {
        runCatching { MessageType.VIDEO to file.readBytes() }.getOrNull()
    } else {
        val bitmap = decodeThumbnail(file, 2160) ?: return null
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, 80, out)
        MessageType.IMAGE to out.toByteArray()
    }
}
