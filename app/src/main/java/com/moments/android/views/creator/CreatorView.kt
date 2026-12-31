package com.moments.android.views.creator

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.clearAndSetSemantics
import com.moments.android.coordinators.CoordinatorNavigationEvent
import com.moments.android.coordinators.NavigationEventBus
import com.moments.android.models.StickerData
import com.moments.android.views.creator.components.CreatorMode
import com.moments.android.views.creator.components.CreatorModeDial
import com.moments.android.views.creator.components.CreatorModeDialMetrics
import com.moments.android.views.creator.components.TextMomentDraft
import com.moments.android.views.creator.creatorscreens.CaptionAndDetailsView
import com.moments.android.views.creator.creatorscreens.MediaEditingView
import com.moments.android.views.creator.creatorscreens.MediaSelectionView
import com.moments.android.views.creator.creatorscreens.StoryCameraView
import com.moments.android.views.creator.creatorscreens.TextMomentComposerView

/**
 * Port de `CreatorView.swift` — orquestador de flujos (MARK Main Creator View).
 * Reveal sticker editor → [RevealStickerEditor.kt].
 * Modelos compartidos → [CreatorSharedModels].
 */
enum class CreatorFlow {
    TEXT_MOMENT,
    MEDIA_SELECTION,
    MEDIA_EDITING,
    VIDEO_EDITING,
    CAPTION_AND_DETAILS,
    STORY_CAMERA,
    STORY_EDITING,
}

@Composable
fun CreatorView(
    showCreatorView: Boolean,
    onShowCreatorViewChange: (Boolean) -> Unit,
    isCreatingStory: Boolean,
    onIsCreatingStoryChange: (Boolean) -> Unit,
    openInStoryMode: Boolean = false,
    /** iOS `StickerItem`; Android [StickerData] hasta paridad total de stickerview. */
    initialSticker: StickerData? = null,
    initialMedia: List<CreatorMedia>? = null,
    startInCameraWhenOnlySticker: Boolean = false,
    /** Medios que llegan para publicar como momento (p. ej. compartidos desde otra app). */
    initialMomentFlow: CreatorFlow? = null,
    modifier: Modifier = Modifier,
    /** Cámara de historias: desde ahí se puede volver deslizando. */
    onAtRootChange: ((Boolean) -> Unit)? = null,
) {
    if (!showCreatorView) return

    var currentFlow by remember {
        mutableStateOf(
            when {
                initialMedia != null && initialMomentFlow != null -> initialMomentFlow
                initialMedia != null -> CreatorFlow.STORY_EDITING
                initialSticker != null && startInCameraWhenOnlySticker -> CreatorFlow.STORY_CAMERA
                initialSticker != null -> CreatorFlow.STORY_EDITING
                openInStoryMode -> CreatorFlow.STORY_CAMERA
                else -> CreatorFlow.MEDIA_SELECTION
            },
        )
    }
    // La galería sigue montada al pasar a otro modo, para no perder lo seleccionado.
    var keepsGalleryMounted by remember { mutableStateOf(false) }
    // Mientras se graba o se escribe, la barra de modos no estorba.
    var isModeBarHidden by remember { mutableStateOf(false) }
    // Sin hueco bajo el visor, la barra va encima de la cámara y necesita fondo.
    var isModeBarOverCamera by remember { mutableStateOf(false) }
    var textDraft by remember { mutableStateOf(TextMomentDraft()) }
    var selectedMediaItems by remember { mutableStateOf(initialMedia.orEmpty()) }
    var storyStartsInTextMode by remember { mutableStateOf(false) }
    // ≡ responseSticker
    var responseSticker by remember { mutableStateOf(initialSticker) }
    // ≡ pendingChain*
    var pendingChainId by remember { mutableStateOf<String?>(null) }
    var pendingChainTitle by remember { mutableStateOf<String?>(null) }
    var pendingChainPosition by remember { mutableStateOf<Int?>(null) }

    fun applyFlow(flow: CreatorFlow) {
        currentFlow = flow
        onIsCreatingStoryChange(
            flow == CreatorFlow.STORY_CAMERA || flow == CreatorFlow.STORY_EDITING,
        )
    }

    fun cleanupVideoAndAudio() {
        selectedMediaItems = emptyList()
        NavigationEventBus.emit(CoordinatorNavigationEvent.CleanupVideoPlayer)
    }

    // ≡ onAppear setupResponseStickerListener + setupContinueChainListener
    LaunchedEffect(Unit) {
        if (openInStoryMode || initialSticker != null || (initialMedia != null && initialMomentFlow == null)) {
            onIsCreatingStoryChange(true)
        }
        if (initialSticker != null && responseSticker == null) {
            responseSticker = initialSticker
        }
        NavigationEventBus.events.collect { event ->
            when (event) {
                is CoordinatorNavigationEvent.AddResponseStickerToCreator -> {
                    responseSticker = event.sticker
                    applyFlow(CreatorFlow.STORY_EDITING)
                }
                is CoordinatorNavigationEvent.ContinueStoryChain -> {
                    applyFlow(CreatorFlow.STORY_CAMERA)
                    onIsCreatingStoryChange(true)
                    pendingChainId = event.chainId
                    pendingChainTitle = event.chainTitle
                    pendingChainPosition = event.chainPosition
                    NavigationEventBus.emit(
                        CoordinatorNavigationEvent.SetChainContext(
                            event.chainId,
                            event.chainTitle,
                            event.chainPosition,
                        ),
                    )
                }
                is CoordinatorNavigationEvent.SetContentType -> {
                    if (event.contentType == "story") {
                        applyFlow(CreatorFlow.STORY_CAMERA)
                        onIsCreatingStoryChange(true)
                    }
                }
                is CoordinatorNavigationEvent.SetChainContext -> {
                    pendingChainId = event.chainId
                    pendingChainTitle = event.chainTitle
                    pendingChainPosition = event.chainPosition
                }
                else -> Unit
            }
        }
    }

    LaunchedEffect(currentFlow) {
        onAtRootChange?.invoke(currentFlow == CreatorFlow.STORY_CAMERA)
    }

    val currentMode = CreatorMode.from(currentFlow)
    // Con un sticker, una cadena o medios ya elegidos, cambiar de modo perdería ese contexto.
    val showsModeBar = !isModeBarHidden && initialSticker == null && initialMedia == null &&
        responseSticker == null && pendingChainId == null

    // ≡ onDisappear cleanup
    DisposableEffect(Unit) {
        onDispose { cleanupVideoAndAudio() }
    }

    Box(
        modifier
            .fillMaxSize()
            .background(if (isSystemInDarkTheme()) Color(0xFF0B1215) else Color(0xFFFAF9F6)),
    ) {
        val showsGallery = currentFlow == CreatorFlow.MEDIA_SELECTION
        if (showsGallery || (currentMode != null && keepsGalleryMounted)) {
            LaunchedEffect(Unit) { keepsGalleryMounted = true }
            MediaSelectionView(
                selectedMediaItems = selectedMediaItems,
                onSelectedMediaItemsChange = { selectedMediaItems = it },
                onCurrentFlowChange = { currentFlow = it },
                onDismiss = { onShowCreatorViewChange(false) },
                modifier = if (showsGallery) Modifier else Modifier.alpha(0f).clearAndSetSemantics { },
            )
            // Oculta, la galería no debe recibir toques a través de la pantalla de encima.
            if (!showsGallery) Box(Modifier.fillMaxSize().pointerInput(Unit) { })
        }
        when (currentFlow) {
            CreatorFlow.TEXT_MOMENT -> TextMomentComposerView(
                draft = textDraft,
                onDraftChange = { textDraft = it },
                isModeBarHidden = isModeBarHidden,
                onModeBarHiddenChange = { isModeBarHidden = it },
                onDismiss = { onShowCreatorViewChange(false) },
            )
            CreatorFlow.MEDIA_SELECTION -> Unit
            CreatorFlow.MEDIA_EDITING -> MediaEditingView(
                selectedMediaItems = selectedMediaItems,
                onSelectedMediaItemsChange = { selectedMediaItems = it },
                onCurrentFlowChange = { currentFlow = it },
                onDismiss = { onShowCreatorViewChange(false) },
            )
            CreatorFlow.VIDEO_EDITING -> SocialVideoEditorView(
                selectedMediaItems = selectedMediaItems,
                onSelectedMediaItemsChange = { selectedMediaItems = it },
                onCurrentFlowChange = { currentFlow = it },
                onDismiss = { onShowCreatorViewChange(false) },
            )
            CreatorFlow.CAPTION_AND_DETAILS -> CaptionAndDetailsView(
                selectedMediaItems = selectedMediaItems,
                onSelectedMediaItemsChange = { selectedMediaItems = it },
                onCurrentFlowChange = { currentFlow = it },
                onDismiss = { onShowCreatorViewChange(false) },
            )
            CreatorFlow.STORY_CAMERA -> StoryCameraView(
                selectedMediaItems = selectedMediaItems,
                onSelectedMediaItemsChange = { selectedMediaItems = it },
                onCurrentFlowChange = { applyFlow(it) },
                onStoryStartsInTextModeChange = { storyStartsInTextMode = it },
                onModeBarHiddenChange = { isModeBarHidden = it },
                onModeBarOverCameraChange = { isModeBarOverCamera = it },
                onDismiss = { onShowCreatorViewChange(false) },
            )
            CreatorFlow.STORY_EDITING -> StoryEditingView(
                selectedMediaItems = selectedMediaItems,
                onSelectedMediaItemsChange = { selectedMediaItems = it },
                onCurrentFlowChange = { applyFlow(it) },
                startInTextMode = storyStartsInTextMode,
                onStartInTextModeChange = { storyStartsInTextMode = it },
                initialSticker = responseSticker,
                initialChainId = pendingChainId,
                initialChainTitle = pendingChainTitle,
                initialChainPosition = pendingChainPosition,
                onDismiss = { onShowCreatorViewChange(false) },
            )
        }
        if (currentMode != null && showsModeBar) {
            CreatorModeDial(
                selection = currentMode,
                onSelectionChange = { mode ->
                    isModeBarHidden = false
                    applyFlow(mode.flow)
                },
                showsGlass = showsGallery || (currentFlow == CreatorFlow.STORY_CAMERA && isModeBarOverCamera),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = CreatorModeDialMetrics.bottomPadding),
            )
        }
    }

    @Suppress("UNUSED_VARIABLE")
    val keepCreatingFlag = isCreatingStory
}

// Reveal sticker editor → `RevealStickerEditor.kt` (MARK en CreatorView.swift).
// ModernSelectionInterface / CornerBorders / RotationControl / ScaleControl:
// 0 call sites en iOS (código muerto en el mismo archivo) — no portados.
