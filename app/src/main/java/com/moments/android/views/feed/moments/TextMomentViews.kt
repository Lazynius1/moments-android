package com.moments.android.views.feed.moments

import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.coerceIn
import androidx.compose.ui.unit.dp
import com.moments.android.models.TextMomentContent
import com.moments.android.views.creator.components.TextMomentColor
import com.moments.android.views.creator.components.TextMomentFont

/** Texto de un momento, a su alto natural: feed y detalle. */
@Composable
fun TextMomentBody(
    content: TextMomentContent,
    modifier: Modifier = Modifier,
    fontSize: Dp = textMomentFontSize(content.text.length),
    isInteractive: Boolean = true,
) {
    val font = TextMomentFont.from(content.font)
    val color = TextMomentColor.from(content.color)
    if (content.isHidden) {
        HiddenTextView(content.text, fontSize, font, color, modifier.fillMaxWidth(), isInteractive = isInteractive)
    } else {
        Text(content.text, style = font.textStyle(fontSize, color.color()), modifier = modifier.fillMaxWidth())
    }
}

/** Los textos largos bajan de tamaño para no ocupar toda la pantalla. */
private fun textMomentFontSize(length: Int): Dp = when {
    length <= 120 -> 26.dp
    length <= 260 -> 22.dp
    else -> 19.dp
}

/** Momento de texto dentro de un marco fijo: cuadrículas y tarjetas que esperan una foto. */
@Composable
fun TextMomentTile(content: TextMomentContent, modifier: Modifier = Modifier) {
    val background = if (isSystemInDarkTheme()) Color(0xFF182126) else Color(0xFFEFEDE7)
    BoxWithConstraints(modifier.fillMaxSize().background(background).clipToBounds()) {
        if (content.isHidden) {
            HiddenTextDust(content.text, TextMomentColor.from(content.color), Modifier.fillMaxSize())
            return@BoxWithConstraints
        }
        val inset = (maxWidth * 0.08f).coerceAtLeast(10.dp.coerceAtMost(maxWidth * 0.14f))
        val fontSize = (maxWidth * if (content.text.length <= 60) 0.115f else 0.09f).coerceIn(9.dp, 24.dp)
        Layout(
            content = { TextMomentBody(content, fontSize = fontSize, isInteractive = false) },
            modifier = Modifier.fillMaxSize().padding(inset),
        ) { measurables, constraints ->
            val text = measurables.first().measure(
                constraints.copy(minHeight = 0, maxHeight = Constraints.Infinity),
            )
            layout(constraints.maxWidth, constraints.maxHeight) {
                // Centrado si cabe; si no, se ve desde el principio y se corta por abajo.
                text.place(0, ((constraints.maxHeight - text.height) / 2).coerceAtLeast(0))
            }
        }
    }
}
