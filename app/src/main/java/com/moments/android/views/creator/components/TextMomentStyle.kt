package com.moments.android.views.creator.components

import androidx.annotation.StringRes
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import com.moments.android.R
import com.moments.android.models.TextMomentContent

/** Fuentes de los momentos de texto. Pocas a propósito: el feed tiene que seguir siendo legible. */
enum class TextMomentFont(
    val raw: String,
    private val fileName: String?,
    /** Iguala el tamaño aparente: cada fuente ocupa distinto a los mismos puntos. */
    private val opticalScale: Float,
    @StringRes val accessibilityName: Int,
) {
    NORMAL("normal", null, 1f, R.string.text_moment_font_normal),
    ELEGANT("elegant", "PlayfairDisplay-Bold", 1f, R.string.text_moment_font_elegant),
    HANDWRITTEN("handwritten", "Caveat-Bold", 1.3f, R.string.text_moment_font_handwritten),
    BOLD("bold", "Anton-Regular", 1f, R.string.text_moment_font_bold),
    PIXEL("pixel", "Silkscreen-Regular", 0.8f, R.string.text_moment_font_pixel),
    ;

    /** Estilo a un tamaño fijo en dp, como en iOS. */
    @Composable
    fun textStyle(fontSize: Dp, color: Color, lineSpacing: Float = 0.3f): TextStyle {
        val context = LocalContext.current
        val density = LocalDensity.current
        val family = remember(this) {
            fileName?.let { FontFamily(StoryFontRegistry.typeface(context, it)) } ?: FontFamily.Default
        }
        return with(density) {
            TextStyle(
                color = color,
                fontSize = (fontSize * opticalScale).toSp(),
                lineHeight = (fontSize * (1.2f * opticalScale + lineSpacing)).toSp(),
                fontFamily = family,
                fontWeight = if (fileName == null) FontWeight.SemiBold else null,
            )
        }
    }

    companion object {
        /** Un estilo de una versión futura se ve con el normal, no rompe el momento. */
        fun from(raw: String): TextMomentFont = entries.firstOrNull { it.raw == raw } ?: NORMAL
    }
}

/** Colores de los momentos de texto: cada uno tiene su tono para fondo claro y para fondo oscuro. */
enum class TextMomentColor(
    val raw: String,
    private val light: Color,
    private val dark: Color,
    @StringRes val accessibilityName: Int,
) {
    AUTOMATIC("automatic", Color(0xFF0B1215), Color(0xFFFAF9F6), R.string.text_moment_color_automatic),
    PINK("pink", Color(0xFFCF2E67), Color(0xFFFF85B5), R.string.text_moment_color_pink),
    ORANGE("orange", Color(0xFFB8500C), Color(0xFFFFA766), R.string.text_moment_color_orange),
    GREEN("green", Color(0xFF1B7A43), Color(0xFF7BDDA0), R.string.text_moment_color_green),
    BLUE("blue", Color(0xFF2563EB), Color(0xFF86B4FF), R.string.text_moment_color_blue),
    PURPLE("purple", Color(0xFF7C3AED), Color(0xFFBCA2FF), R.string.text_moment_color_purple),
    ;

    @Composable
    fun color(): Color = if (isSystemInDarkTheme()) dark else light

    /** Fondo de las miniaturas ocultas: oscuro siempre, para que el polvo claro resalte. */
    val backdrop: Color get() = if (this == AUTOMATIC) Color(0xFF4B5257) else light

    companion object {
        fun from(raw: String): TextMomentColor = entries.firstOrNull { it.raw == raw } ?: AUTOMATIC
    }
}

/** Borrador de un momento de texto; vive en el creador para no perderse al cambiar de modo. */
data class TextMomentDraft(
    val text: String = "",
    val font: TextMomentFont = TextMomentFont.NORMAL,
    val color: TextMomentColor = TextMomentColor.AUTOMATIC,
    val isHidden: Boolean = false,
) {
    val characterLimit: Int get() = TextMomentContent.characterLimit(isHidden)
    val trimmedText: String get() = text.trim()
    val canPublish: Boolean get() = trimmedText.isNotEmpty() && trimmedText.length <= characterLimit
    val content: TextMomentContent
        get() = TextMomentContent(trimmedText, font.raw, color.raw, isHidden)
}
