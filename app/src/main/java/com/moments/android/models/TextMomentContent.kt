package com.moments.android.models

import org.json.JSONObject

/** Lo que se guarda de un momento de texto (campo `textMoment`). */
data class TextMomentContent(
    val text: String,
    val font: String,
    val color: String,
    val isHidden: Boolean,
) {
    fun toMap(): Map<String, Any> =
        mapOf("text" to text, "font" to font, "color" to color, "hidden" to isHidden)

    fun toJson(): JSONObject = JSONObject(toMap())

    companion object {
        fun characterLimit(isHidden: Boolean): Int = if (isHidden) 200 else 500

        fun from(value: Any?): TextMomentContent? {
            val data = value as? Map<*, *> ?: return null
            val text = (data["text"] as? String)?.takeIf { it.isNotBlank() } ?: return null
            return TextMomentContent(
                text = text,
                font = data["font"] as? String ?: "normal",
                color = data["color"] as? String ?: "automatic",
                isHidden = data["hidden"] as? Boolean ?: false,
            )
        }

        fun fromJson(json: JSONObject?): TextMomentContent? =
            json?.let { from(it.keys().asSequence().associateWith { key -> json.opt(key) }) }
    }
}
