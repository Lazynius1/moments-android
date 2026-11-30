package com.moments.android.views.yearrecap

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant

/**
 * Modelo de la respuesta de `getYearRecap` («Tu 2026 en Moments»).
 * Contrato: `Moments/docs/year-recap/README.md`. Todo el parseo tolera nulls y campos ausentes.
 */
data class YearRecap(
    val year: Int,
    val timeZone: String?,
    val username: String,
    val profileImageURL: String?,
    val moments: Moments,
    val stories: Stories,
    val activeDays: Int,
    val longestStreak: Int,
    val byMonth: List<Int>,
    val topMonth: Int?,
    val activeHour: Int?,
    val activeWeekday: Int?,
    val places: Places,
    val topPeople: List<Person>,
    val reactionsGiven: Int,
    val signatureReaction: String?,
    val echoes: Echoes,
    val newFollowers: Int?,
    val profileVisits: Int?,
    val personality: String,
    val isLight: Boolean,
) {
    data class MomentRef(
        val id: String,
        val thumbnailURL: String?,
        val date: Instant?,
        val reactions: Int,
        val location: String?,
    )

    data class Moments(
        val count: Int,
        val photos: Int,
        val videos: Int,
        val reels: Int,
        val carousels: Int,
        val first: MomentRef?,
        val top: MomentRef?,
        val reactionsReceived: Int,
        val commentsReceived: Int,
    )

    data class Song(val title: String, val artist: String?, val artworkURL: String?, val count: Int)

    data class Stories(val count: Int, val chains: Int, val topSong: Song?)

    data class Place(val name: String, val count: Int)

    data class Pin(val lat: Double, val lng: Double)

    data class Places(val distinct: Int, val top: List<Place>, val pins: List<Pin>)

    data class Person(val userId: String, val username: String, val profileImageURL: String?)

    data class Echoes(val count: Int, val places: List<String>)

    companion object {
        fun parse(json: JSONObject): YearRecap {
            val moments = json.optObj("moments")
            val stories = json.optObj("stories")
            val places = json.optObj("places")
            val echoes = json.optObj("echoes")
            val byMonth = json.optArr("byMonth")?.let { arr -> (0 until arr.length()).map { arr.optInt(it, 0) } }
                .orEmpty()
                .let { list -> List(12) { list.getOrElse(it) { 0 } } }
            return YearRecap(
                year = json.optIntOrNull("year") ?: java.time.LocalDate.now().year,
                timeZone = json.optStringOrNull("timeZone"),
                username = json.optStringOrNull("username").orEmpty(),
                profileImageURL = json.optStringOrNull("profileImageURL"),
                moments = Moments(
                    count = moments?.optIntOrNull("count") ?: 0,
                    photos = moments?.optIntOrNull("photos") ?: 0,
                    videos = moments?.optIntOrNull("videos") ?: 0,
                    reels = moments?.optIntOrNull("reels") ?: 0,
                    carousels = moments?.optIntOrNull("carousels") ?: 0,
                    first = moments?.optObj("first")?.let(::parseMomentRef),
                    top = moments?.optObj("top")?.let(::parseMomentRef),
                    reactionsReceived = moments?.optIntOrNull("reactionsReceived") ?: 0,
                    commentsReceived = moments?.optIntOrNull("commentsReceived") ?: 0,
                ),
                stories = Stories(
                    count = stories?.optIntOrNull("count") ?: 0,
                    chains = stories?.optIntOrNull("chains") ?: 0,
                    topSong = stories?.optObj("topSong")?.let { song ->
                        song.optStringOrNull("title")?.let { title ->
                            Song(
                                title = title,
                                artist = song.optStringOrNull("artist"),
                                artworkURL = song.optStringOrNull("artworkURL"),
                                count = song.optIntOrNull("count") ?: 0,
                            )
                        }
                    },
                ),
                activeDays = json.optIntOrNull("activeDays") ?: 0,
                longestStreak = json.optIntOrNull("longestStreak") ?: 0,
                byMonth = byMonth,
                topMonth = json.optIntOrNull("topMonth")?.takeIf { it in 0..11 },
                activeHour = json.optIntOrNull("activeHour")?.takeIf { it in 0..23 },
                activeWeekday = json.optIntOrNull("activeWeekday")?.takeIf { it in 0..6 },
                places = Places(
                    distinct = places?.optIntOrNull("distinct") ?: 0,
                    top = places?.optArr("top")?.objects()?.mapNotNull { item ->
                        item.optStringOrNull("name")?.let { Place(it, item.optIntOrNull("count") ?: 0) }
                    }.orEmpty(),
                    pins = places?.optArr("pins")?.objects()?.mapNotNull { item ->
                        val lat = item.optDoubleOrNull("lat")
                        val lng = item.optDoubleOrNull("lng")
                        if (lat != null && lng != null && lat in -90.0..90.0 && lng in -180.0..180.0) Pin(lat, lng) else null
                    }.orEmpty(),
                ),
                topPeople = json.optArr("topPeople")?.objects()?.mapNotNull { item ->
                    val id = item.optStringOrNull("userId") ?: return@mapNotNull null
                    Person(id, item.optStringOrNull("username").orEmpty(), item.optStringOrNull("profileImageURL"))
                }.orEmpty().take(5),
                // El contrato lo documenta en `moments.*` pero el servidor lo manda en la raíz: se aceptan ambos.
                reactionsGiven = json.optIntOrNull("reactionsGiven") ?: moments?.optIntOrNull("reactionsGiven") ?: 0,
                signatureReaction = json.optStringOrNull("signatureReaction") ?: moments?.optStringOrNull("signatureReaction"),
                echoes = Echoes(
                    count = echoes?.optIntOrNull("count") ?: 0,
                    places = echoes?.optArr("places")?.let { arr ->
                        (0 until arr.length()).mapNotNull { idx ->
                            arr.opt(idx)?.takeIf { it != JSONObject.NULL }?.toString()?.takeIf { it.isNotBlank() }
                        }
                    }.orEmpty(),
                ),
                newFollowers = json.optIntOrNull("newFollowers"),
                profileVisits = json.optIntOrNull("profileVisits"),
                personality = json.optStringOrNull("personality") ?: "original",
                isLight = json.optBoolean("isLight", false),
            )
        }

        private fun parseMomentRef(json: JSONObject): MomentRef? {
            val id = json.optStringOrNull("id") ?: return null
            return MomentRef(
                id = id,
                thumbnailURL = json.optStringOrNull("thumbnailURL"),
                date = json.optStringOrNull("date")?.let { runCatching { Instant.parse(it) }.getOrNull() },
                reactions = json.optIntOrNull("reactions") ?: 0,
                location = json.optStringOrNull("location"),
            )
        }
    }
}

// MARK: - Helpers JSON tolerantes

private fun JSONObject.optObj(key: String): JSONObject? = opt(key) as? JSONObject

private fun JSONObject.optArr(key: String): JSONArray? = opt(key) as? JSONArray

private fun JSONObject.optStringOrNull(key: String): String? = when (val v = opt(key)) {
    null, JSONObject.NULL -> null
    is String -> v.takeIf { it.isNotBlank() && it != "null" }
    else -> v.toString()
}

private fun JSONObject.optIntOrNull(key: String): Int? = when (val v = opt(key)) {
    is Number -> v.toInt()
    is String -> v.toDoubleOrNull()?.toInt()
    else -> null
}

private fun JSONObject.optDoubleOrNull(key: String): Double? = when (val v = opt(key)) {
    is Number -> v.toDouble()
    is String -> v.toDoubleOrNull()
    else -> null
}

private fun JSONArray.objects(): List<JSONObject> = (0 until length()).mapNotNull { opt(it) as? JSONObject }
