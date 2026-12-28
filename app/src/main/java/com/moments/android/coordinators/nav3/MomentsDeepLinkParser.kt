package com.moments.android.coordinators.nav3

import android.net.Uri

/**
 * Parsea `moments://` / `glowsy://` / universal links → [MomentsNavKey].
 *
 * Paridad con `DeepLinkHandler` en TabBarView; la resolución async de username
 * (profile/{username}) queda fuera — el handler sigue haciendo el fetch.
 *
 * Skill navigation-3 / recipe deeplinks-basic: Intent URI → NavKey.
 */
object MomentsDeepLinkParser {

    private val universalHosts = setOf(
        "moments.app",
        "www.moments.app",
        "momentsapp.app",
        "www.momentsapp.app",
    )

    /**
     * @return key síncrona, o null si no aplica / requiere resolución async (username).
     */
    fun parse(uri: Uri): MomentsNavKey? {
        return when (uri.scheme?.lowercase()) {
            "moments", "glowsy" -> parseCustomScheme(uri)
            "https" -> parseUniversalLink(uri)
            else -> null
        }
    }

    private fun parseCustomScheme(uri: Uri): MomentsNavKey? {
        val host = uri.host?.lowercase().orEmpty()
        val path = uri.path.orEmpty()
        val segments = uri.pathSegments

        return when {
            host == "moment" && segments.isNotEmpty() ->
                momentKey(segments[0], uri)
            host == "story" && path == "/create" ->
                MomentsNavKey.Creator
            host == "profile" && path == "/visits" ->
                MomentsNavKey.ShowProfileVisits
            host == "profile" && segments.isNotEmpty() ->
                // Username → requiere Firestore; TabBar DeepLinkHandler lo resuelve.
                null
            host == "messages" -> MomentsNavKey.ShowMessages
            host == "nova" -> MomentsNavKey.ShowNova
            host == "notifications" -> MomentsNavKey.ShowNotifications
            host == "stories" -> MomentsNavKey.ShowStories
            host == "echoes" || host == "echo" ->
                segments.getOrNull(0)?.takeIf(::isValidId)?.let { MomentsNavKey.Echo(it) }
            else -> null
        }
    }

    private fun parseUniversalLink(uri: Uri): MomentsNavKey? {
        val host = uri.host?.lowercase().orEmpty()
        if (host !in universalHosts) return null
        val segments = uri.pathSegments
        if (segments.size >= 2 && segments[0] == "moment") {
            return momentKey(segments[1], uri)
        }
        return null
    }

    /** Query `a` del share (`https://momentsapp.app/moment/{id}?a={authorId}`). */
    private fun shareAuthorId(uri: Uri): String =
        uri.getQueryParameter("a")?.trim()?.takeIf(::isValidId).orEmpty()

    private fun momentKey(momentId: String, uri: Uri): MomentsNavKey.Moment? =
        if (isValidId(momentId)) MomentsNavKey.Moment(id = momentId, authorId = shareAuthorId(uri)) else null

    /** Un id con `/` (o vacío) forma una ruta de Firestore inválida y lanza una excepción. */
    private fun isValidId(id: String): Boolean =
        id.isNotBlank() && '/' !in id && id != "." && id != ".."
}
