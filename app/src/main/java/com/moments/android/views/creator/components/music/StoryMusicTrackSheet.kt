package com.moments.android.views.creator.components.music

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.filled.BookmarkBorder
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.moments.android.R
import com.moments.android.models.StoryMusicTrack
import com.moments.android.models.StoryMusicSelection
import com.moments.android.views.shared.MomentsModalSheet
import com.moments.android.views.components.VerifiedBadgeView
import kotlinx.coroutines.*

@Composable
fun StoryMusicTrackSheet(
    track: StoryMusicTrack,
    originalAudio: StoryOriginalAudioSource? = null,
    onCreatorTap: ((String) -> Unit)? = null,
    // (kind, ownerId, id): kind es "story" o "moment".
    onItemTap: ((kind: String, ownerId: String, id: String) -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    val library = remember { StoryMusicLibrary() }
    val audio = rememberStoryMusicAudio()
    val scope = rememberCoroutineScope()
    var originalDetail by remember { mutableStateOf<StoryOriginalAudioDetail?>(null) }
    var originalBusy by remember { mutableStateOf(false) }
    val shownTrack = originalDetail?.track ?: track
    val isSaved = if (originalAudio == null) library.contains(track.id) else originalDetail?.saved == true
    var resolving by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    // null mientras carga: se muestran las celdas grises.
    var posts by remember { mutableStateOf<List<StoryAudioPost>?>(null) }
    LaunchedEffect(Unit) {
        if (originalAudio == null) library.load() else {
            try { originalDetail = StoryOriginalAudioCatalog.detail(originalAudio) }
            catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { failed = true; posts = emptyList() }
        }
    }
    // El audio original necesita su id (el del detalle) antes de pedir la cuadrícula.
    val postsAudioId = if (originalAudio == null) null else originalDetail?.track?.id
    LaunchedEffect(postsAudioId) {
        if (originalAudio != null && postsAudioId == null) return@LaunchedEffect
        posts = try {
            StoryAudioPostsCatalog.load(trackId = track.id.takeIf { originalAudio == null }, audioId = postsAudioId)
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { emptyList() }
    }
    MomentsModalSheet(onDismissRequest = onDismiss, largeOnly = false) {
        Column(Modifier.fillMaxWidth().heightIn(max = 720.dp).verticalScroll(rememberScrollState()).navigationBarsPadding(), verticalArrangement = Arrangement.spacedBy(24.dp)) {
            Row(Modifier.padding(horizontal = 24.dp).padding(top = 24.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                AsyncImage(shownTrack.artworkURL, null, Modifier.size(96.dp).clip(if (originalAudio == null) RoundedCornerShape(16.dp) else CircleShape), contentScale = ContentScale.Crop)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(if (originalAudio == null) track.title else stringResource(R.string.story_audio_original), style = MaterialTheme.typography.titleLarge)
                    val creatorId = originalDetail?.creatorId
                    if (creatorId != null && onCreatorTap != null) {
                        Row(
                            Modifier.heightIn(min = 48.dp).clickable(role = androidx.compose.ui.semantics.Role.Button) {
                                audio.pause()
                                onCreatorTap(creatorId)
                            },
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(shownTrack.artist, Modifier.weight(1f, fill = false), maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                            VerifiedBadgeView(userId = creatorId, size = 14.dp)
                        }
                    } else {
                        Text(shownTrack.artist, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Text(musicTime(shownTrack.duration), style = MaterialTheme.typography.bodySmall)
                }
            }
            Row(Modifier.padding(horizontal = 24.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Button(onClick = {
                    if (audio.playing) audio.pause() else scope.launch {
                        resolving = true; failed = false
                        try {
                            val resolved = if (originalAudio == null) StoryMusicCatalog.resolve(track.id)
                                else StoryOriginalAudioCatalog.detail(originalAudio).also { originalDetail = it }.track
                            audio.load(StoryMusicSelection(resolved, duration = resolved.duration), true)
                        } catch (cancel: CancellationException) { throw cancel }
                        catch (_: Exception) { failed = true }
                        finally { resolving = false }
                    }
                }, enabled = !resolving, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) {
                    Icon(if (audio.playing) Icons.Default.Pause else Icons.Default.PlayArrow, null)
                    Spacer(Modifier.width(8.dp)); Text(stringResource(R.string.story_music_preview))
                }
                FilledTonalIconButton(onClick = { scope.launch {
                    if (originalAudio == null) library.toggle(track) else originalDetail?.let { detail ->
                        originalBusy = true; failed = false
                        try {
                            StoryOriginalAudioCatalog.save(originalAudio, detail.track.id, !detail.saved)
                            originalDetail = detail.copy(saved = !detail.saved)
                            val context = com.google.firebase.FirebaseApp.getInstance().applicationContext
                            com.moments.android.notifications.services.InAppNotificationService.showActionToast(
                                com.moments.android.notifications.services.InAppActionToast.activityDone(context.getString(if (detail.saved) R.string.story_audio_unsaved_confirmation else R.string.story_audio_saved_confirmation)))
                        } catch (cancel: CancellationException) { throw cancel }
                        catch (_: Exception) { failed = true }
                        finally { originalBusy = false }
                    }
                } }, enabled = track.id !in library.busy && !originalBusy && (originalAudio == null || originalDetail?.canSave == true || isSaved), modifier = Modifier.size(48.dp)) {
                    Icon(if (isSaved) Icons.Default.Bookmark else Icons.Default.BookmarkBorder, stringResource(if (isSaved) R.string.story_music_unsave else R.string.story_music_save))
                }
            }
            originalDetail?.takeIf { !it.canSave }?.let {
                Text(stringResource(if (it.reason == "audience") R.string.story_audio_restricted_audience else R.string.story_audio_restricted_creator), Modifier.padding(horizontal = 24.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Text(stringResource(R.string.story_music_posts), Modifier.padding(horizontal = 24.dp), style = MaterialTheme.typography.titleMedium)
            // Rejilla sin lazy: la ficha ya hace scroll vertical y anidar uno lazy rompe.
            val loadedPosts = posts
            when {
                loadedPosts == null -> Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    repeat(2) {
                        Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                            repeat(3) { Box(Modifier.weight(1f).aspectRatio(3f / 4f).background(MaterialTheme.colorScheme.surfaceContainerHigh)) }
                        }
                    }
                }
                loadedPosts.isEmpty() -> Text(stringResource(R.string.story_music_posts_empty), Modifier.padding(horizontal = 24.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                else -> Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    loadedPosts.chunked(3).forEach { row ->
                        Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                            row.forEach { post ->
                                StoryAudioPostCell(post, Modifier.weight(1f), enabled = onItemTap != null) {
                                    audio.pause()
                                    onItemTap?.invoke(post.kind, post.ownerId, post.id)
                                }
                            }
                            repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
                        }
                    }
                }
            }
            if (failed || library.failed || audio.failed) Text(stringResource(R.string.story_music_unavailable_detail), style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun StoryAudioPostCell(post: StoryAudioPost, modifier: Modifier, enabled: Boolean, onClick: () -> Unit) {
    Box(
        modifier.aspectRatio(3f / 4f).background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .clickable(enabled = enabled, role = androidx.compose.ui.semantics.Role.Button, onClick = onClick),
    ) {
        AsyncImage(post.thumbnailURL, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        if (post.isVideo) {
            Icon(Icons.Default.PlayArrow, null, Modifier.align(Alignment.TopEnd).padding(6.dp).size(20.dp), tint = Color.White)
        }
        // Autor abajo a la izquierda sobre un degradado suave para que se lea en fotos claras.
        Row(
            Modifier.align(Alignment.BottomStart).fillMaxWidth()
                .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.55f))))
                .padding(start = 6.dp, end = 6.dp, top = 16.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            AsyncImage(post.profileImageURL, null, Modifier.size(16.dp).clip(CircleShape).background(Color.White.copy(alpha = 0.3f)), contentScale = ContentScale.Crop)
            Text(post.username, color = Color.White, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
        }
    }
}
