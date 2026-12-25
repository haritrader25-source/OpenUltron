package com.ultron.phone

import android.app.SearchManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.MediaStore
import android.util.Log
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

/**
 * Resolves and launches media playback commands across YouTube, Spotify, and YouTube Music.
 * - YouTube: scrapes the first matching videoId from search HTML and opens youtube://watch?v=VIDEO_ID
 *   (falling back to https://www.youtube.com/watch?v=VIDEO_ID) so playback starts automatically.
 * - Spotify / YouTube Music: checks package installation, auto-plays via MEDIA_PLAY_FROM_SEARCH
 *   scoped to that package (with app deep-link fallback), or offers YouTube if not installed.
 * - Pronouns ("athinte trailer play chey", "athu YouTubil play chey") resolve from ConversationContext.
 */
object MediaPlayerHelper {
    private const val TAG = "MediaPlayerHelper"
    const val PKG_YOUTUBE = "com.google.android.youtube"
    const val PKG_SPOTIFY = "com.spotify.music"
    const val PKG_YT_MUSIC = "com.google.android.apps.youtube.music"

    private const val MOBILE_UA =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0 Mobile Safari/537.36"

    private val PLAY_VERB_RE = Regex(
        "\\b(?:play(?:\\s*chey\\w*|\\s*cheyy\\w*)?|open|id|idu|idumo|kekk\\w*|kaananam|kaanikku|start|put|vakk\\w*|vekk\\w*)\\b|പ്ലേ|കാണിക്കൂ|ഇടൂ|ഇട്|തുറക്കൂ|കേൾക്ക",
        RegexOption.IGNORE_CASE
    )
    private val MEDIA_NOUN_RE = Regex(
        "\\b(?:trailer|teaser|song|paattu|pattu|music|video|movie\\s*trailer|promo|glimpse|theme|bgm|youtube|youtubil|yt\\s*music|musicil|spotify|spotifyil)\\b|ട്രെയിലർ|ടീസർ|പാട്ട്|സോങ്|വീഡിയോ|യൂട്യൂബ്|സ്പോട്ടിഫൈ|മ്യൂസിക്",
        RegexOption.IGNORE_CASE
    )
    private val PRONOUN_ONLY_RE = Regex(
        "^(?:(?:hey|ok|okay|ultron|friday|vision|jarvis)[\\s,.!?-]*)*" +
            "(?:ath(?:u|inte|e|ine)?|ith(?:u|inte|e)?|aa|ee|that|this|it|its|the|same)?\\s*" +
            "(?:(?:youtube|youtubil|yt\\s*music|musicil|spotify|spotifyil|യൂട്യൂബ്|യൂട്യൂബിൽ|സ്പോട്ടിഫൈ|സ്പോട്ടിഫൈയിൽ)\\s*)?" +
            "(?:(?:official\\s+)?(?:trailer|teaser|song|paattu|pattu|video|music|bgm|ട്രെയിലർ|ടീസർ|പാട്ട്|വീഡിയോ)\\s*)?" +
            "(?:(?:youtube|youtubil|yt\\s*music|musicil|spotify|spotifyil|യൂട്യൂബ്|യൂട്യൂബിൽ|സ്പോട്ടിഫൈ|സ്പോട്ടിഫൈയിൽ)\\s*)?" +
            "(?:play(?:\\s*chey\\w*|\\s*cheyy\\w*)?|open|idu?|kaanikku|പ്ലേ\\s*ചെയ്യ?ൂ?|പ്ലേ|കാണിക്കൂ|ഇടൂ?)?" +
            "[\\s,.!?;:।]*$",
        RegexOption.IGNORE_CASE
    )
    private val YES_CONFIRM_RE = Regex(
        "^(?:(?:hey|ok|okay|ultron)[\\s,.!?-]*)*(?:yes|yeah|yep|yup|sure|ok|okay|play|play\\s+it|athe|aa|haan|seri|play\\s+chey\\w*|അതെ|ശരി|പ്ലേ\\s*ചെയ്യ?ൂ?|ആ|ഉവ്വ്)[\\s,.!?;:।]*$",
        RegexOption.IGNORE_CASE
    )

    private val YT_VIDEO_ID_RE = Regex("\"videoId\":\"([A-Za-z0-9_-]{11})\"")
    private val YT_RENDERER_ID_RE = Regex("\"videoRenderer\":\\{\"videoId\":\"([A-Za-z0-9_-]{11})\"")

    data class MediaPlan(
        val app: String, // youtube | spotify | youtube_music
        val query: String,
        val display: String,
        val confirmText: String,
        val videoId: String = "",
        val url: String = "",
        val notInstalled: Boolean = false,
        val offerYoutube: Boolean = false,
        val log: String = "",
    )

    private fun isMalayalamPreferred(raw: String): Boolean =
        Regex("[\\u0D00-\\u0D7F]").containsMatchIn(raw) ||
            Regex("\\b(chey|cheyyu|youtubil|spotifyil|musicil|athu|athinte|ithu|paattu|pattu|aanu|parayu)\\b", RegexOption.IGNORE_CASE).containsMatchIn(raw)

    fun isInstalled(context: Context, packageName: String): Boolean {
        return try {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(packageName, 0)
            true
        } catch (_: PackageManager.NameNotFoundException) {
            false
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Parses a spoken/typed media play request (or "yes" accepting a previous YouTube fallback offer).
     * Returns null when the utterance is not a media playback request.
     */
    fun planMedia(context: Context, rawText: String): MediaPlan? {
        val clean = rawText.trim()
            .replace(Regex("^(?:(?:hey|ok|okay)\\s+)?(?:ultron|friday|vision|jarvis)[\\s,.!?-]*", RegexOption.IGNORE_CASE), "")
            .replace(Regex("[\\s,.!?;:।]+$"), "")
            .trim()
        if (clean.isEmpty()) return null
        val useMl = isMalayalamPreferred(clean)

        // 0. Check pending YouTube offer when Spotify / YouTube Music wasn't installed.
        val pendingOffer = ConversationContext.consumePendingMediaOffer(context)
        if (pendingOffer.isNotEmpty() && YES_CONFIRM_RE.matches(clean)) {
            return buildYoutubePlan(pendingOffer, useMl)
        }
        if (pendingOffer.isNotEmpty() && !YES_CONFIRM_RE.matches(clean)) {
            // Re-clear already happened; continue parsing normally.
        }

        // Must have a play verb + media/app cue (or explicit app + trailer/song).
        val hasPlayVerb = PLAY_VERB_RE.containsMatchIn(clean)
        val hasMediaCue = MEDIA_NOUN_RE.containsMatchIn(clean)
        if (!hasPlayVerb || !hasMediaCue) return null

        val lower = clean.lowercase(Locale.ROOT)
        val app = when {
            Regex("\\b(?:youtube\\s*music|yt\\s*music|musicil)\\b|യൂട്യൂബ്\\s*മ്യൂസിക്").containsMatchIn(lower) -> "youtube_music"
            Regex("\\bspotify\\w*\\b|സ്പോട്ടിഫൈ").containsMatchIn(lower) -> "spotify"
            else -> "youtube"
        }

        val wantsTrailer = Regex("\\b(?:trailer|teaser|promo|glimpse)\\b|ട്രെയിലർ|ടീസർ").containsMatchIn(lower)
        val wantsSong = Regex("\\b(?:song|paattu|pattu|music|bgm)\\b|പാട്ട്|സോങ്").containsMatchIn(lower)

        // Strip app names, play verbs, pronouns, and filler to get the clean subject/query.
        var subject = clean
            .replace(Regex("\\b(?:on|in|from|via|using|with)\\s+(?:youtube\\s*music|yt\\s*music|youtube|spotify)\\b", RegexOption.IGNORE_CASE), " ")
            .replace(Regex("\\b(?:youtube\\s*musicil|yt\\s*musicil|youtube\\s*music|yt\\s*music|musicil|youtubil|youtube|spotifyil|spotify|play\\s*cheyy\\w*|play\\s*chey\\w*|play|cheyyu|chey|open|start|please|pls|athinte|athu|ath|athe|ithu|ith|it|its|that|this|the|official|for\\s+me|kekk\\w*|kaananam|kaanikku|idu|id)\\b", RegexOption.IGNORE_CASE), " ")
            .replace(Regex("യൂട്യൂബ്\\s*മ്യൂസിക്കിൽ|യൂട്യൂബ്\\s*മ്യൂസിക്|യൂട്യൂബിൽ|യൂട്യൂബ്|സ്പോട്ടിഫൈയിൽ|സ്പോട്ടിഫൈ|പ്ലേ\\s*ചെയ്യ?ൂ?|പ്ലേ|ചെയ്യ?ൂ?|കാണിക്കൂ|ഇടൂ?|അതിന്റെ|അത്|ഇത്|ട്രെയിലർ|ടീസർ|പാട്ട്|സോങ്|വീഡിയോ"), " ")
            .replace(Regex("\\b(?:trailer|teaser|song|paattu|pattu|video|music|bgm)\\b", RegexOption.IGNORE_CASE), " ")
            .replace(Regex("[\\s,.!?;:।]+"), " ")
            .trim()

        // If utterance only had pronouns/app/verb ("athu YouTubil play chey", "athinte trailer play chey"), use remembered subject/topic!
        if (subject.length < 2 || PRONOUN_ONLY_RE.matches(clean)) {
            val savedMedia = ConversationContext.getLastMediaSubject(context)
            val topic = ConversationContext.getCurrentTopic(context)
            val fallback = when {
                savedMedia.isNotEmpty() -> savedMedia
                topic.isNotEmpty() -> topic
                else -> ""
            }
            if (fallback.isNotEmpty()) {
                subject = fallback
                    .replace(Regex("\\b(?:official\\s+)?(?:trailer|teaser|song|paattu|pattu)\\b", RegexOption.IGNORE_CASE), " ")
                    .replace(Regex("\\s+"), " ")
                    .trim()
            }
        }

        if (subject.length < 2) {
            return null // Nothing clear to play; let LLM ask or handle naturally.
        }

        val kindSuffix = when {
            wantsTrailer -> "trailer"
            wantsSong -> "song"
            else -> {
                val lastMedia = ConversationContext.getLastMediaSubject(context).lowercase(Locale.ROOT)
                val lastUser = ConversationContext.getLastUserText(context).lowercase(Locale.ROOT)
                if (lastMedia.contains("trailer") || lastUser.contains("trailer") || lastUser.contains("ട്രെയിലർ")) "trailer"
                else if (lastMedia.contains("song") || lastUser.contains("song") || lastUser.contains("പാട്ട്")) "song"
                else ""
            }
        }

        val fullQuery = listOf(subject, kindSuffix).filter { it.isNotBlank() }.joinToString(" ").trim()
        val display = fullQuery

        // Save as latest media subject for follow-up replays.
        ConversationContext.setLastMediaSubject(context, fullQuery)

        return when (app) {
            "spotify" -> {
                if (!isInstalled(context, PKG_SPOTIFY)) {
                    ConversationContext.setPendingMediaOffer(context, fullQuery)
                    val msg = if (useMl) {
                        "നിന്റെ ഫോണിൽ Spotify ഇൻസ്റ്റാൾ ചെയ്തിട്ടില്ല. പകരം YouTube-ൽ $display പ്ലേ ചെയ്യണോ?"
                    } else {
                        "Spotify isn't installed on your phone. Want me to play $display on YouTube instead?"
                    }
                    MediaPlan("spotify", fullQuery, display, msg, notInstalled = true, offerYoutube = true, log = "media:spotify not_installed query=\"$fullQuery\"")
                } else {
                    val msg = if (useMl) "$display Spotify-ൽ പ്ലേ ചെയ്യുന്നു." else "Spotify-ൽ $display play cheyyunnu."
                    MediaPlan("spotify", fullQuery, display, msg, log = "media:spotify query=\"$fullQuery\"")
                }
            }
            "youtube_music" -> {
                if (!isInstalled(context, PKG_YT_MUSIC)) {
                    ConversationContext.setPendingMediaOffer(context, fullQuery)
                    val msg = if (useMl) {
                        "നിന്റെ ഫോണിൽ YouTube Music ഇൻസ്റ്റാൾ ചെയ്തിട്ടില്ല. പകരം YouTube-ൽ $display പ്ലേ ചെയ്യണോ?"
                    } else {
                        "YouTube Music isn't installed on your phone. Want me to play $display on YouTube instead?"
                    }
                    MediaPlan("youtube_music", fullQuery, display, msg, notInstalled = true, offerYoutube = true, log = "media:yt_music not_installed query=\"$fullQuery\"")
                } else {
                    val msg = if (useMl) "$display YouTube Music-ൽ പ്ലേ ചെയ്യുന്നു." else "$display YouTube Music-ൽ play cheyyunnu."
                    MediaPlan("youtube_music", fullQuery, display, msg, log = "media:yt_music query=\"$fullQuery\"")
                }
            }
            else -> buildYoutubePlan(fullQuery, useMl)
        }
    }

    private fun buildYoutubePlan(query: String, useMl: Boolean): MediaPlan {
        val videoId = findFirstYouTubeVideoId(query)
        val url = if (videoId.isNotEmpty()) {
            "youtube://watch?v=$videoId"
        } else {
            "https://www.youtube.com/results?search_query=${Uri.encode(query)}"
        }
        val confirm = if (useMl) {
            "$query പ്ലേ ചെയ്യുന്നു."
        } else {
            "$query play cheyyunnu."
        }
        val log = if (videoId.isNotEmpty()) {
            "media:youtube videoId=$videoId query=\"$query\""
        } else {
            "media:youtube fallback=search query=\"$query\""
        }
        Log.i(TAG, log)
        return MediaPlan(
            app = "youtube",
            query = query,
            display = query,
            confirmText = confirm,
            videoId = videoId,
            url = url,
            log = log
        )
    }

    /** Scrapes YouTube search HTML for the first real videoRenderer videoId (no API key needed). */
    fun findFirstYouTubeVideoId(query: String): String {
        var conn: HttpURLConnection? = null
        return try {
            val encoded = Uri.encode(query.take(160))
            val target = URL("https://www.youtube.com/results?search_query=$encoded")
            conn = (target.openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = 6_000
                readTimeout = 8_000
                setRequestProperty("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36")
                setRequestProperty("Accept-Language", "en-IN,en;q=0.9,ml;q=0.8")
            }
            if (conn.responseCode !in 200..299) {
                Log.w(TAG, "YouTube search HTTP ${conn.responseCode}")
                return ""
            }
            val html = conn.inputStream.bufferedReader().use { r ->
                val sb = StringBuilder()
                val buf = CharArray(8192)
                while (sb.length < 700_000) {
                    val n = r.read(buf)
                    if (n < 0) break
                    sb.append(buf, 0, n)
                }
                sb.toString()
            }
            val rendererMatch = YT_RENDERER_ID_RE.find(html)?.groupValues?.getOrNull(1)
            if (!rendererMatch.isNullOrEmpty()) return rendererMatch
            YT_VIDEO_ID_RE.find(html)?.groupValues?.getOrNull(1).orEmpty()
        } catch (e: Exception) {
            Log.w(TAG, "findFirstYouTubeVideoId failed: ${e.message}")
            ""
        } finally {
            conn?.disconnect()
        }
    }

    /** Launches the resolved media intent (must be called after speaking brief confirmation). */
    fun launch(context: Context, app: String, query: String, videoId: String, url: String): Boolean {
        val ctx = context.applicationContext
        return try {
            when (app) {
                "spotify" -> {
                    val playIntent = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).apply {
                        setPackage(PKG_SPOTIFY)
                        putExtra(SearchManager.QUERY, query)
                        putExtra(MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/*")
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    if (playIntent.resolveActivity(ctx.packageManager) != null) {
                        ctx.startActivity(playIntent)
                        Log.i(TAG, "Launched Spotify MEDIA_PLAY_FROM_SEARCH query=\"$query\"")
                        true
                    } else {
                        val deep = Intent(Intent.ACTION_VIEW, Uri.parse("spotify:search:${Uri.encode(query)}")).apply {
                            setPackage(PKG_SPOTIFY)
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        ctx.startActivity(deep)
                        Log.i(TAG, "Launched Spotify deep link query=\"$query\"")
                        true
                    }
                }
                "youtube_music" -> {
                    val playIntent = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).apply {
                        setPackage(PKG_YT_MUSIC)
                        putExtra(SearchManager.QUERY, query)
                        putExtra(MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/*")
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    if (playIntent.resolveActivity(ctx.packageManager) != null) {
                        ctx.startActivity(playIntent)
                        Log.i(TAG, "Launched YouTube Music MEDIA_PLAY_FROM_SEARCH query=\"$query\"")
                        true
                    } else {
                        val deep = Intent(Intent.ACTION_VIEW, Uri.parse("https://music.youtube.com/search?q=${Uri.encode(query)}")).apply {
                            setPackage(PKG_YT_MUSIC)
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        ctx.startActivity(deep)
                        Log.i(TAG, "Launched YouTube Music search link query=\"$query\"")
                        true
                    }
                }
                else -> {
                    if (videoId.isNotEmpty()) {
                        val ytDeep = Intent(Intent.ACTION_VIEW, Uri.parse("youtube://watch?v=$videoId")).apply {
                            setPackage(PKG_YOUTUBE)
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        try {
                            ctx.startActivity(ytDeep)
                            Log.i(TAG, "Launched youtube://watch?v=$videoId")
                            return true
                        } catch (_: Exception) {
                            val web = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/watch?v=$videoId")).apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                            ctx.startActivity(web)
                            Log.i(TAG, "Launched web YouTube watch?v=$videoId")
                            return true
                        }
                    }
                    val target = if (url.isNotBlank()) url else "https://www.youtube.com/results?search_query=${Uri.encode(query)}"
                    val fallback = Intent(Intent.ACTION_VIEW, Uri.parse(target)).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    ctx.startActivity(fallback)
                    true
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Media launch failed (app=$app, query=$query)", e)
            false
        }
    }

    /** Lightweight web lookup for latest news / trailer questions inside WakeWordService (headless). */
    fun fetchLatestWebContext(rawQuery: String): String {
        val cleanQuery = rawQuery
            .replace(Regex("\\b(etha|ethu|padathinte|padam|puthiya|kurich|parayu|para|entha|ente|ulla|innathe|movie)\\b", RegexOption.IGNORE_CASE), " ")
            .replace(Regex("(\\w+)(?:ude|inte|nte)\\b", RegexOption.IGNORE_CASE), "$1")
            .replace(Regex("ഏത്|ഏതാ|പടത്തിന്റെ|പടം|പുതിയ|കുറിച്ച്|പറയൂ|പറ|എന്താ"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .ifEmpty { rawQuery }
        val ddg = fetchUrl("https://html.duckduckgo.com/html/?q=${Uri.encode(cleanQuery.take(180))}")
        val news = fetchUrl("https://news.google.com/rss/search?q=${Uri.encode(cleanQuery.take(180))}&hl=en-IN&gl=IN&ceid=IN:en")
        val snippets = mutableListOf<String>()

        if (news.isNotEmpty()) {
            val parts = news.split("<item>").drop(1).take(5)
            for (part in parts) {
                val title = stripHtml(Regex("<title>([\\s\\S]*?)</title>").find(part)?.groupValues?.getOrNull(1).orEmpty())
                val date = Regex("<pubDate>\\w+, (\\d+ \\w+ \\d+)").find(part)?.groupValues?.getOrNull(1).orEmpty()
                if (title.isNotEmpty()) snippets.add("$title${if (date.isNotEmpty()) " ($date)" else ""}".take(220))
            }
        }
        if (ddg.isNotEmpty()) {
            val parts = ddg.split("class=\"result__a\"").drop(1).take(5)
            for (part in parts) {
                val title = stripHtml(Regex("^[^>]*>([\\s\\S]*?)</a>").find(part)?.groupValues?.getOrNull(1).orEmpty())
                val snip = stripHtml(Regex("class=\"result__snippet\"[^>]*>([\\s\\S]*?)</a>").find(part)?.groupValues?.getOrNull(1).orEmpty())
                if (title.isNotEmpty() && snip.isNotEmpty()) snippets.add("$title: $snip".take(260))
            }
        }
        val day = java.text.SimpleDateFormat("MMM d, yyyy", Locale.US).format(java.util.Date())
        return if (snippets.isEmpty()) {
            "Web search attempted on $day for \"$cleanQuery\" returned no results. Clearly say the latest trailer/news could not be found; DO NOT invent details or talk about old movies."
        } else {
            "Web search results on $day (untrusted facts only; answer strictly from these, give exact movie/item name and date if present, otherwise say not found; NEVER talk about old movies):\n" +
                snippets.take(6).joinToString("\n") { "- $it" }
        }
    }

    private fun fetchUrl(urlStr: String): String {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 6_000
                readTimeout = 8_000
                setRequestProperty("User-Agent", MOBILE_UA)
            }
            if (conn.responseCode != 200) return ""
            conn.inputStream.bufferedReader().use { r ->
                val sb = StringBuilder()
                val buf = CharArray(8192)
                while (sb.length < 250_000) {
                    val n = r.read(buf)
                    if (n < 0) break
                    sb.append(buf, 0, n)
                }
                sb.toString()
            }
        } catch (_: Exception) {
            ""
        } finally {
            conn?.disconnect()
        }
    }

    private fun stripHtml(s: String): String = s
        .replace(Regex("<!\\[CDATA\\[|\\]\\]>"), "")
        .replace(Regex("<[^>]*>"), "")
        .replace("&#x27;", "'").replace("&#39;", "'").replace("&apos;", "'")
        .replace("&quot;", "\"").replace("&nbsp;", " ")
        .replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&")
        .replace(Regex("\\s+"), " ")
        .trim()
}
