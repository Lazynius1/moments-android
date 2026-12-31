package com.moments.android.views.creator.creatorscreens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.outlined.TouchApp
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.firebase.auth.FirebaseAuth
import com.moments.android.R
import com.moments.android.coordinators.CoordinatorNavigationEvent
import com.moments.android.coordinators.NavigationEventBus
import com.moments.android.extensions.MomentsChromeGlass
import com.moments.android.extensions.momentsChromeGlass
import com.moments.android.views.creator.audienceselector.ContentAudience
import com.moments.android.services.firestore.FirestoreService
import com.moments.android.services.firestore.createMomentWithVisibility
import com.moments.android.services.network.NetworkMonitor
import com.moments.android.utilities.HapticManager
import com.moments.android.views.components.AudienceIconView
import com.moments.android.views.creator.audienceselector.AudienceSelectionView
import com.moments.android.views.creator.audienceselector.contentAudienceTitle
import com.moments.android.views.creator.components.TextMomentColor
import com.moments.android.views.creator.components.TextMomentDraft
import com.moments.android.views.creator.components.TextMomentFont
import com.moments.android.views.feed.moments.HiddenTextView
import com.moments.android.views.shared.MomentsModalSheet
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private val EditorFontSize = 28.dp

/** Pantalla para escribir un momento de texto: fuente, color y si va oculto. */
@Composable
fun TextMomentComposerView(
    draft: TextMomentDraft,
    onDraftChange: (TextMomentDraft) -> Unit,
    isModeBarHidden: Boolean,
    onModeBarHiddenChange: (Boolean) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val isDark = isSystemInDarkTheme()
    val canvas = if (isDark) Color(0xFF0B1215) else Color(0xFFFAF9F6)
    val content = MomentsChromeGlass.contentColor(isDark)
    val secondary = content.copy(alpha = 0.6f)
    val scope = rememberCoroutineScope()
    val focusManager = LocalFocusManager.current
    val focusRequester = remember { FocusRequester() }

    var isEditing by remember { mutableStateOf(!draft.isHidden || draft.trimmedText.isEmpty()) }
    var isFocused by remember { mutableStateOf(false) }
    var wantsFocus by remember { mutableStateOf(false) }
    var audience by remember { mutableStateOf(ContentAudience.EVERYONE) }
    var selectedListId by remember { mutableStateOf<String?>(null) }
    var selectedListName by remember { mutableStateOf<String?>(null) }
    var customSelectedUsers by remember { mutableStateOf<List<String>>(emptyList()) }
    var showsAudience by remember { mutableStateOf(false) }
    var isPublishing by remember { mutableStateOf(false) }
    var publishFailed by remember { mutableStateOf(false) }

    val showsInk = draft.isHidden && !isEditing && draft.trimmedText.isNotEmpty()
    val remaining = draft.characterLimit - draft.text.length

    LaunchedEffect(Unit) {
        loadDefaultPostAudience(
            onAudience = { audience = it },
            onListId = { selectedListId = it },
            onListName = { selectedListName = it },
            onCustomUsers = { customSelectedUsers = it },
        )
    }
    DisposableEffect(Unit) { onDispose { onModeBarHiddenChange(false) } }

    // Cerrar el teclado con «atrás» no quita el foco: aquí es lo mismo que terminar de escribir.
    val isKeyboardVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    var hadKeyboard by remember { mutableStateOf(false) }
    LaunchedEffect(isKeyboardVisible) {
        if (hadKeyboard && !isKeyboardVisible) focusManager.clearFocus()
        hadKeyboard = isKeyboardVisible
    }
    LaunchedEffect(wantsFocus, showsInk) {
        if (wantsFocus && !showsInk) {
            focusRequester.requestFocus()
            wantsFocus = false
        }
    }

    fun setHidden(hidden: Boolean) {
        HapticManager.shared.selection()
        onDraftChange(draft.copy(isHidden = hidden))
        isEditing = !(hidden && draft.trimmedText.isNotEmpty())
        if (!isEditing) focusManager.clearFocus()
    }

    fun publish() {
        val userId = FirebaseAuth.getInstance().currentUser?.uid ?: return
        if (!draft.canPublish || isPublishing) return
        focusManager.clearFocus()
        // Sin conexión la escritura se quedaría esperando sin avisar.
        if (!NetworkMonitor.isConnected) {
            HapticManager.shared.warning()
            publishFailed = true
            return
        }
        isPublishing = true
        scope.launch {
            try {
                FirestoreService.shared.createMomentWithVisibility(
                    userId = userId,
                    content = "",
                    mediaItems = emptyList(),
                    audience = audience,
                    customViewers = customSelectedUsers.takeIf { audience == ContentAudience.CUSTOM },
                    selectedListId = selectedListId.takeIf { audience == ContentAudience.CUSTOM_LIST },
                    aspectRatio = "1:1",
                    textMoment = draft.content,
                )
                HapticManager.shared.success()
                onDraftChange(TextMomentDraft())
                onDismiss()
                NavigationEventBus.emit(CoordinatorNavigationEvent.ReturnToFeedAfterMomentPublish)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                HapticManager.shared.warning()
                publishFailed = true
            } finally {
                isPublishing = false
            }
        }
    }

    Column(modifier.fillMaxSize().background(canvas).imePadding()) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(top = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Box(
                Modifier.size(40.dp).momentsChromeGlass(CircleShape, interactive = true).clickable(onClick = onDismiss),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Filled.Close,
                    contentDescription = stringResource(R.string.common_close),
                    tint = content,
                    modifier = Modifier.size(18.dp),
                )
            }

            Row(
                Modifier
                    .weight(1f)
                    .heightIn(min = 40.dp)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        enabled = !isPublishing,
                    ) {
                        focusManager.clearFocus()
                        showsAudience = true
                    }
                    .padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
            ) {
                AudienceIconView(audience = audience, size = 16.dp)
                Text(
                    selectedListName?.takeIf { audience == ContentAudience.CUSTOM_LIST } ?: contentAudienceTitle(audience),
                    color = secondary,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                Icon(Icons.Filled.KeyboardArrowDown, null, tint = secondary, modifier = Modifier.size(16.dp))
            }

            Box(
                Modifier
                    .alpha(if (draft.canPublish) 1f else 0.45f)
                    .momentsChromeGlass(CircleShape, interactive = true)
                    .clickable(enabled = draft.canPublish && !isPublishing) { publish() }
                    .defaultMinSize(minWidth = 40.dp, minHeight = 40.dp)
                    .padding(horizontal = 16.dp),
                contentAlignment = Alignment.Center,
            ) {
                if (isPublishing) {
                    CircularProgressIndicator(Modifier.size(18.dp), color = content, strokeWidth = 2.dp)
                } else {
                    Text(
                        stringResource(R.string.creator_publish),
                        color = content,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                    )
                }
            }
        }

        Column(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 28.dp),
        ) {
            if (showsInk) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            enabled = !isPublishing,
                        ) {
                            isEditing = true
                            wantsFocus = true
                        },
                    verticalArrangement = Arrangement.spacedBy(26.dp),
                ) {
                    HiddenTextView(
                        text = draft.trimmedText,
                        fontSize = EditorFontSize,
                        font = draft.font,
                        color = draft.color,
                    )
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(Icons.Outlined.TouchApp, null, tint = secondary, modifier = Modifier.size(18.dp))
                        Text(
                            stringResource(R.string.text_moment_try_hint),
                            color = secondary,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                }
            } else {
                val tint = draft.color.color()
                val style = draft.font.textStyle(EditorFontSize, tint, lineSpacing = 0.25f)
                BasicTextField(
                    value = draft.text,
                    onValueChange = { onDraftChange(draft.copy(text = it)) },
                    enabled = !isPublishing,
                    textStyle = style,
                    cursorBrush = SolidColor(tint),
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusRequester(focusRequester)
                        .onFocusChanged { state ->
                            if (state.isFocused == isFocused) return@onFocusChanged
                            isFocused = state.isFocused
                            onModeBarHiddenChange(isFocused)
                            if (!isFocused && draft.isHidden) isEditing = false
                        },
                    decorationBox = { field ->
                        if (draft.text.isEmpty()) {
                            Text(
                                stringResource(R.string.text_moment_placeholder),
                                style = style.copy(color = content.copy(alpha = 0.3f)),
                            )
                        }
                        field()
                    },
                )
            }
        }

        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                // Hueco para la barra de modos, que se esconde al escribir.
                .padding(top = 12.dp, bottom = if (isModeBarHidden) 12.dp else 70.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (remaining < 60) {
                Text(
                    "$remaining",
                    color = if (remaining < 0) Color.Red else secondary,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.align(Alignment.End),
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                TextMomentFont.entries.forEach { option ->
                    val name = stringResource(option.accessibilityName)
                    Box(
                        Modifier
                            .weight(1f)
                            .height(44.dp)
                            .background(content.copy(alpha = if (option == draft.font) 0.12f else 0f), CircleShape)
                            .selectable(
                                selected = option == draft.font,
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                role = Role.RadioButton,
                            ) {
                                HapticManager.shared.selection()
                                onDraftChange(draft.copy(font = option))
                            }
                            .semantics { contentDescription = name },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("Aa", style = option.textStyle(20.dp, content), maxLines = 1)
                    }
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                TextMomentColor.entries.forEach { option ->
                    val name = stringResource(option.accessibilityName)
                    Box(
                        Modifier
                            .weight(1f)
                            .height(44.dp)
                            .selectable(
                                selected = option == draft.color,
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                role = Role.RadioButton,
                            ) {
                                HapticManager.shared.selection()
                                onDraftChange(draft.copy(color = option))
                            }
                            .semantics { contentDescription = name },
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            Modifier
                                .size(36.dp)
                                .border(2.dp, content.copy(alpha = if (option == draft.color) 0.85f else 0f), CircleShape)
                                .padding(5.dp)
                                .background(option.color(), CircleShape),
                        )
                    }
                }
            }

            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 44.dp)
                    .toggleable(
                        value = draft.isHidden,
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        role = Role.Switch,
                        onValueChange = ::setHidden,
                    )
                    .padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(Icons.Outlined.VisibilityOff, null, tint = content, modifier = Modifier.size(20.dp))
                Text(
                    stringResource(R.string.text_moment_hide),
                    color = content,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                Switch(
                    checked = draft.isHidden,
                    onCheckedChange = null,
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = Color.White,
                        checkedTrackColor = Color(0xFF7C3AED),
                        checkedBorderColor = Color.Transparent,
                    ),
                )
            }
        }
    }

    if (showsAudience) {
        MomentsModalSheet(onDismissRequest = { showsAudience = false }) {
            AudienceSelectionView(
                selectedAudience = audience,
                selectedListId = selectedListId,
                selectedListName = selectedListName,
                customSelectedUsers = customSelectedUsers,
                onSelectedAudienceChange = { audience = it },
                onSelectedListIdChange = { selectedListId = it },
                onSelectedListNameChange = { selectedListName = it },
                onCustomSelectedUsersChange = { customSelectedUsers = it },
                onDismiss = { showsAudience = false },
                modifier = Modifier.fillMaxWidth().weight(1f),
            )
        }
    }

    if (publishFailed) {
        AlertDialog(
            onDismissRequest = { publishFailed = false },
            title = { Text(stringResource(R.string.common_error)) },
            text = { Text(stringResource(R.string.auth_error_network)) },
            confirmButton = {
                TextButton(onClick = { publishFailed = false }) { Text(stringResource(R.string.common_ok)) }
            },
        )
    }
}
