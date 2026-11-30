package com.moments.android.views.yearrecap

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.firebase.auth.FirebaseAuth
import com.moments.android.R
import com.moments.android.utilities.momentsPress
import com.moments.android.views.story.StoryRingLayout

/**
 * Primera burbuja del tray de historias: «Tu 2026» con aro de degradado cónico girando.
 * Abre el resumen a pantalla completa. Solo se monta si [YearRecapService.isAvailable].
 */
@Composable
fun YearRecapTrayBubble(modifier: Modifier = Modifier) {
    var presented by rememberSaveable { mutableStateOf(false) }
    val year = YearRecapService.year
    val clock = rememberRecapClock()
    val avatarSize = StoryRingLayout.feedHeaderAvatarSize
    val lineWidth = StoryRingLayout.feedHeaderLineWidth
    val outer = StoryRingLayout.outerFrameSize(avatarSize, lineWidth)
    val labelColor = if (isSystemInDarkTheme()) Color.White.copy(alpha = 0.76f) else Color.Black.copy(alpha = 0.76f)

    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(3.dp),
        modifier = modifier
            .width(64.dp)
            .momentsPress(scale = 0.94f)
            .clickable { presented = true },
    ) {
        Box(Modifier.size(outer), contentAlignment = Alignment.Center) {
            Canvas(Modifier.size(StoryRingLayout.ringStrokeDiameter(avatarSize, lineWidth) + lineWidth)) {
                val stroke = lineWidth.toPx()
                rotate((clock.ms % 9000L) / 9000f * 360f) {
                    drawCircle(
                        brush = Brush.sweepGradient(RecapConicColors, center = center),
                        radius = (size.minDimension - stroke) / 2f,
                        style = Stroke(width = stroke),
                    )
                }
            }
            Box(
                Modifier
                    .size(avatarSize)
                    .clip(CircleShape)
                    .background(RecapColors.Ink),
                contentAlignment = Alignment.Center,
            ) {
                // El año, en lima sobre tinta (como la intro del resumen).
                Text(
                    text = year.toString(),
                    style = recapStyle(15f, color = RecapColors.Lime, letterSpacingEm = -0.04f, align = TextAlign.Center),
                    maxLines = 1,
                )
            }
        }
        Text(
            stringResource(R.string.year_recap_bubble_label, year),
            color = labelColor,
            fontSize = 10.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
            modifier = Modifier.width(64.dp),
        )
    }

    if (presented) {
        YearRecapPlayerDialog(onDismiss = { presented = false })
    }
}

/**
 * Banner compacto (lima → rosa) encima de las pestañas del propio perfil.
 * No pinta nada si [profileUserId] no es el usuario actual o si el resumen no está disponible.
 */
@Composable
fun YearRecapProfileBanner(profileUserId: String, modifier: Modifier = Modifier) {
    val currentUid = FirebaseAuth.getInstance().currentUser?.uid
    if (currentUid == null || currentUid != profileUserId) return
    LaunchedEffect(currentUid) { YearRecapService.refreshAvailability() }
    if (!YearRecapService.isAvailable) return

    var presented by rememberSaveable { mutableStateOf(false) }
    val year = YearRecapService.year
    val gradient = remember { Brush.horizontalGradient(listOf(RecapColors.Lime, RecapColors.Pink)) }

    Row(
        modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp)
            .momentsPress(scale = 0.97f)
            .clip(RoundedCornerShape(22.dp))
            .background(gradient)
            .clickable { presented = true }
            .padding(start = 14.dp, end = 12.dp, top = 12.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            Modifier
                .size(40.dp)
                .clip(CircleShape)
                .background(RecapColors.Ink),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = "✨",
                fontSize = 18.sp,
            )
        }
        Column(Modifier.weight(1f)) {
            Text(
                text = stringResource(R.string.year_recap_banner_title, year),
                style = recapStyle(17f, color = RecapColors.Ink, letterSpacingEm = -0.02f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = stringResource(R.string.year_recap_banner_subtitle),
                style = recapStyle(12f, FontWeight.SemiBold, RecapColors.Ink.copy(alpha = 0.75f)),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Box(
            Modifier
                .clip(RoundedCornerShape(99.dp))
                .background(RecapColors.Ink)
                .padding(horizontal = 16.dp, vertical = 8.dp),
        ) {
            Text(
                text = stringResource(R.string.year_recap_banner_cta),
                style = recapStyle(13f, color = Color.White),
                maxLines = 1,
            )
        }
    }

    if (presented) {
        YearRecapPlayerDialog(onDismiss = { presented = false })
    }
}
