package com.moments.android.reportes

import android.os.Build
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.ChatBubbleOutline
import androidx.compose.material.icons.filled.Lightbulb
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.moments.android.BuildConfig
import com.moments.android.R
import com.moments.android.views.feed.rememberAdaptiveColors
import com.moments.android.views.shared.MomentsModalSheet
import java.util.Locale
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await

/** Tipos de comentario que el usuario puede enviar al equipo desde Ajustes. */
enum class FeedbackCategory(
    val raw: String,
    val icon: ImageVector,
    @StringRes val titleRes: Int,
    @StringRes val subtitleRes: Int,
) {
    BUG("bug", Icons.Filled.BugReport, R.string.feedback_type_bug_title, R.string.feedback_type_bug_subtitle),
    IDEA("idea", Icons.Filled.Lightbulb, R.string.feedback_type_idea_title, R.string.feedback_type_idea_subtitle),
    SAFETY("safety", Icons.Filled.Shield, R.string.feedback_type_safety_title, R.string.feedback_type_safety_subtitle),
    OTHER("other", Icons.Filled.ChatBubbleOutline, R.string.feedback_type_other_title, R.string.feedback_type_other_subtitle),
}

private const val FEEDBACK_MAX_LENGTH = 4000

/** Hoja de «Enviar comentarios»: se rellena y se envía sin salir de la app (colección `feedback`). */
@Composable
fun FeedbackSheet(onDismiss: () -> Unit) {
    MomentsModalSheet(onDismissRequest = onDismiss, largeOnly = true) { dismiss ->
        FeedbackContent(onDismiss = dismiss, modifier = Modifier.fillMaxWidth())
    }
}

@Composable
fun FeedbackContent(onDismiss: () -> Unit, modifier: Modifier = Modifier) {
    val scope = rememberCoroutineScope()
    val colors = rememberAdaptiveColors()
    val isDark = isSystemInDarkTheme()
    val primaryText = if (isDark) Color.White else Color.Black.copy(alpha = 0.9f)
    val secondaryText = if (isDark) Color.White.copy(alpha = 0.64f) else Color.Black.copy(alpha = 0.58f)

    var category by remember { mutableStateOf<FeedbackCategory?>(null) }
    var message by remember { mutableStateOf("") }
    var isSubmitting by remember { mutableStateOf(false) }
    var sent by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val canSend = category != null && message.isNotBlank()

    Column(modifier = modifier.fillMaxWidth()) {
        NativeReportSheetHeader(title = stringResource(R.string.feedback_title), onBack = onDismiss)

        if (sent) {
            ReportSuccessView(
                onDismiss = onDismiss,
                primaryText = primaryText,
                secondaryText = secondaryText,
                title = stringResource(R.string.feedback_success_title),
                message = stringResource(R.string.feedback_success_message),
                modifier = Modifier.weight(1f),
            )
            return@Column
        }

        val reportScroll = rememberScrollState()
        Box(modifier = Modifier.weight(1f).fillMaxWidth().reportKeyboardAware(reportScroll)) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(reportScroll)
                    .padding(top = 12.dp, bottom = if (canSend) 120.dp else 24.dp),
                verticalArrangement = Arrangement.spacedBy(24.dp),
            ) {
                Text(
                    stringResource(R.string.feedback_subtitle),
                    modifier = Modifier.padding(horizontal = 20.dp),
                    color = secondaryText,
                    fontSize = 15.sp,
                )
                NativeReportOptionsSection {
                    FeedbackCategory.entries.forEachIndexed { index, option ->
                        NativeReportOptionRow(
                            icon = option.icon,
                            title = stringResource(option.titleRes),
                            subtitle = stringResource(option.subtitleRes),
                            isSelected = category == option,
                            showsChevron = category != option,
                            onClick = { category = option },
                        )
                        if (index < FeedbackCategory.entries.lastIndex) NativeReportDivider()
                    }
                }
                AnimatedVisibility(
                    visible = category != null,
                    enter = slideInVertically { it / 4 } + fadeIn(),
                    exit = fadeOut(),
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        NativeReportDetailsSection(
                            title = stringResource(R.string.feedback_message_title),
                            placeholder = stringResource(R.string.feedback_message_placeholder),
                            text = message,
                            onTextChange = { message = it.take(FEEDBACK_MAX_LENGTH); failed = false },
                            modifier = Modifier.padding(horizontal = 20.dp),
                        )
                        if (failed) {
                            Text(
                                stringResource(R.string.feedback_error),
                                modifier = Modifier.padding(horizontal = 20.dp),
                                color = Color.Red,
                                fontSize = 13.sp,
                            )
                        }
                    }
                }
            }

            if (canSend) {
                NativeReportSubmitBar(
                    isSubmitting = isSubmitting,
                    title = stringResource(R.string.feedback_send),
                    containerColor = colors.surfaceBackground,
                    modifier = Modifier.align(Alignment.BottomCenter),
                    onClick = {
                        val selected = category ?: return@NativeReportSubmitBar
                        val uid = FirebaseAuth.getInstance().currentUser?.uid ?: return@NativeReportSubmitBar
                        isSubmitting = true
                        failed = false
                        scope.launch {
                            val ok = runCatching {
                                FirebaseFirestore.getInstance().collection("feedback").add(
                                    hashMapOf(
                                        "userId" to uid,
                                        "category" to selected.raw,
                                        "message" to message.trim(),
                                        "platform" to "android",
                                        "appVersion" to "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
                                        "osVersion" to "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
                                        "device" to "${Build.MANUFACTURER} ${Build.MODEL}",
                                        "locale" to Locale.getDefault().toLanguageTag(),
                                        "status" to "new",
                                        "priority" to if (selected == FeedbackCategory.SAFETY) "high" else "normal",
                                        "createdAt" to FieldValue.serverTimestamp(),
                                    ),
                                ).await()
                            }.isSuccess
                            isSubmitting = false
                            if (ok) sent = true else failed = true
                        }
                    },
                )
            }
        }
    }
}
