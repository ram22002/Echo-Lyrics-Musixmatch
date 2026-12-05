package dev.brahmkshatriya.echo.extension

import dev.brahmkshatriya.echo.common.models.Lyrics
import dev.brahmkshatriya.echo.common.models.Track
import dev.brahmkshatriya.echo.common.settings.Setting
import dev.brahmkshatriya.echo.common.settings.SettingTextInput
import dev.brahmkshatriya.echo.common.settings.Settings
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

/**
 * Musixmatch through the mobile/desktop web API.
 *
 * Uses a user-provided `usertoken` if configured, or automatically fetches and caches an
 * anonymous token via `token.get` (retrying once on 401 / `hint=renew`). Rejects known
 * honeypot/decoy payloads so fake lyrics are never returned.
 */
internal class MusixmatchSource : LyricsSource {

    private val throttle = Throttle(500)
    private val tokenLock = Mutex()
    private var cachedToken: String? = null
    private var cachedExpiresAt = 0L

    override suspend fun search(track: Track, settings: Settings?): List<Lyrics> {
        val query = track.query()
        if (query.title.isBlank() || query.artist.isBlank()) return emptyList()
        val root = requestWithRetry(settings) { token ->
            "$BASE" + "track.search?q_track=" + Http.encode(track.title) +
                "&q_artist=" + Http.encode(query.artist) +
                "&page_size=10&s_track_rating=desc&app_id=" + APP_ID + "&format=json" +
                "&usertoken=" + Http.encode(token)
        } ?: return emptyList()
        val tracks = root.obj("message")?.obj("body")?.arr("track_list").objects()

        return tracks.mapNotNull { entry ->
            val item = entry.obj("track") ?: return@mapNotNull null
            val id = item.long("track_id") ?: return@mapNotNull null
            val title = item.str("track_name") ?: return@mapNotNull null
            val artist = item.str("artist_name").orEmpty()
            val album = item.str("album_name").orEmpty()
            val duration = item.long("track_length") ?: 0L
            Triple(id, Candidate(title, artist, album, duration), item)
        }.filter { Match.accept(query, it.second) }
            .sortedByDescending { Match.score(query, it.second) }
            .take(6)
            .map { (id, candidate, _) ->
                Lyrics(
                    id = "musixmatch:$id",
                    title = candidate.title,
                    subtitle = candidate.artist + " • Musixmatch",
                    lyrics = null,
                    extras = mapOf("id" to id.toString()),
                )
            }
    }

    override suspend fun load(lyrics: Lyrics, settings: Settings?): Lyrics {
        val id = lyrics.extras["id"] ?: throw LyricsException("Musixmatch candidate is missing its track id")
        val root = requestWithRetry(settings) { token ->
            "$BASE" + "macro.subtitles.get?format=json&namespace=lyrics_synched" +
                "&track_id=" + Http.encode(id) + "&f_subtitle_length=0" +
                "&app_id=" + APP_ID + "&usertoken=" + Http.encode(token)
        } ?: throw LyricsException("Empty Musixmatch response")
        val macro = root.obj("message")?.obj("body")?.obj("macro_calls")
            ?: throw LyricsException("Unexpected Musixmatch payload")

        val subtitle = macro.obj("track.subtitles.get")
            ?.obj("message")?.obj("body")?.arr("subtitle_list").objects()
            ?.firstOrNull()?.obj("subtitle")?.str("subtitle_body")
        if (!subtitle.isNullOrBlank() && !isHoneypot(subtitle)) {
            val lines = Lrc.parse(subtitle)
            if (lines.isNotEmpty()) return lyrics.copy(lyrics = timed(lines, false))
        }

        val plainBody = macro.obj("track.lyrics.get")
            ?.obj("message")?.obj("body")?.obj("lyrics")?.str("lyrics_body")
        if (!plainBody.isNullOrBlank() && !isHoneypot(plainBody)) {
            val lines = Lrc.parsePlain(plainBody)
            if (lines.isNotEmpty()) return lyrics.copy(lyrics = plain(lines.joinToString("\n")))
        }
        throw LyricsException("Musixmatch has no lyrics for this track")
    }

    private suspend fun requestWithRetry(
        settings: Settings?,
        buildUrl: (String) -> String,
    ): kotlinx.serialization.json.JsonObject? {
        repeat(2) { attempt ->
            val token = resolveToken(settings)
            throttle.await()
            val body = runCatching { Http.get(buildUrl(token), HEADERS) }.getOrNull() ?: return null
            val root = runCatching { Http.json(body).obj() }.getOrNull() ?: return null
            val header = root.obj("message")?.obj("header")
            val code = header?.long("status_code")
            val hint = header?.str("hint")
            if (attempt == 0 && (code == 401L || hint == "renew")) {
                tokenLock.withLock {
                    cachedToken = null
                    cachedExpiresAt = 0L
                }
                return@repeat
            }
            return root
        }
        return null
    }

    private suspend fun resolveToken(settings: Settings?): String {
        val custom = settings?.getString(KEY_TOKEN)?.trim().orEmpty()
        if (isValidToken(custom)) return custom

        return tokenLock.withLock {
            val now = System.currentTimeMillis()
            val current = cachedToken
            if (current != null && now < cachedExpiresAt) return@withLock current

            val fetched = fetchAnonymousToken()
                ?: throw LyricsException("Failed to obtain a Musixmatch token. Set one in the extension settings.")
            cachedToken = fetched
            cachedExpiresAt = now + TOKEN_TTL_MS
            fetched
        }
    }

    private suspend fun fetchAnonymousToken(): String? {
        val t = System.currentTimeMillis()
        val guid = UUID.randomUUID().toString()
        val headers = HEADERS + ("Cookie" to "AWSELBCORS=0; AWSELB=0; x-mxm-token-guid=$guid")
        val urls = listOf(
            "$BASE" + "token.get?app_id=$APP_ID&format=json&t=$t",
            "$BASE_DESKTOP" + "token.get?app_id=$APP_ID_DESKTOP&format=json&t=$t",
        )
        for (url in urls) {
            val body = runCatching { Http.get(url, headers) }.getOrNull() ?: continue
            val token = runCatching {
                Http.json(body).obj()?.obj("message")?.obj("body")?.str("user_token")?.trim()
            }.getOrNull()
            if (isValidToken(token)) return token
        }
        return null
    }

    private fun isValidToken(token: String?): Boolean =
        !token.isNullOrBlank() && token.length >= 10 && !token.all { it == '0' }

    private fun isHoneypot(text: String): Boolean =
        text.contains("Wob gopini den", ignoreCase = true) ||
            text.contains("Tefe woxica fero", ignoreCase = true)

    companion object {
        const val KEY_TOKEN = "usertoken"
        private const val APP_ID = "mac-ios-v2.0"
        private const val APP_ID_DESKTOP = "web-desktop-app-v1.0"
        private const val BASE = "https://apic.musixmatch.com/ws/1.1/"
        private const val BASE_DESKTOP = "https://apic-desktop.musixmatch.com/ws/1.1/"
        private const val TOKEN_TTL_MS = 14L * 24 * 60 * 60 * 1000
        private val HEADERS = mapOf(
            "User-Agent" to "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36",
            "Cookie" to "AWSELBCORS=0; AWSELB=0",
        )

        fun settings(): List<Setting> = listOf(
            SettingTextInput(
                title = "Musixmatch user token",
                key = KEY_TOKEN,
                summary = "Optional. Leave blank to fetch an anonymous token automatically.",
                defaultValue = "",
            ),
        )
    }
}
