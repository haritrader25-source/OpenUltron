package com.ultron.phone

import android.app.ActivityManager
import android.app.SearchManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.provider.Settings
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
        "\\b(?:play(?:\\s*chey\\w*|\\s*cheyy\\w*|\\s*aak\\w*|\\s*ak\\w*)?|open(?:\\s*aak\\w*|\\s*ak\\w*|\\s*chey\\w*)?|aakki|akki|cheyyanam|cheyyu|cheyy|chey|keri|keru|thurannu|thuranu|thurakku|id|idu|idumo|kekk\\w*|kaananam|kaanikku|kanikku|kanikk|kaattu|start|put|vakk\\w*|vekk\\w*|vechu)\\b|പ്ലേ|കാണിക്കൂ|കാണിക്കു|കാണണം|ഇടൂ|ഇട്|തുറന്നു|തുറക്കൂ|കേറി|ഓപ്പൺ|ആക്കി|ചെയ്യണം|ചെയ്യ്|ചെയ്|കേൾക്ക",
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
            "(?:play(?:\\s*chey\\w*|\\s*cheyy\\w*|\\s*cheyyanam)?|open(?:\\s*aakki|\\s*akki|\\s*chey\\w*)?|keri|thurannu|thuranu|thurakku|aakki|akki|cheyyu?|chey|idu?|kaanikku|kanikku|kanikk|പ്ലേ\\s*ചെയ്യ?(?:ൂ|ണം|്)?|പ്ലേ|ഓപ്പൺ\\s*ആക്കി|ഓപ്പൺ|കേറി|തുറക്കൂ|കാണിക്കൂ|കാണിക്കു|ഇടൂ?)?" +
            "[\\s,.!?;:।]*$",
        RegexOption.IGNORE_CASE
    )
    private val YES_CONFIRM_RE = Regex(
        "^(?:(?:hey|ok|okay|ultron|friday|vision|jarvis)[\\s,.!?-]*)*" +
            "(?:yes|yeah|yep|yup|sure|ok|okay|athe|aa|haan|seri|do\\s+it|go\\s+ahead|" +
            "play(?:\\s+(?:it|that|this|chey\\w*|cheyyanam))?|" +
            "open(?:\\s+(?:it|that|this|aakki|akki|chey\\w*|cheyyanam))?|" +
            "cheyy|chey|cheyyu|cheyyanam|kanikku|kaanikku|thurannu|thuranu|thurakku|aakki|akki|" +
            "അതെ|ശരി|ആ|ഉവ്വ്|ചെയ്യ്|ചെയ്|പ്ലേ(?:\\s*ചെയ്യ?(?:ൂ|ണം|്)?)?|ഓപ്പൺ(?:\\s*ആക്കി)?|തുറക്കൂ|കാണിക്കൂ|കാണിക്കു)" +
            "[\\s,.!?;:।]*$",
        RegexOption.IGNORE_CASE
    )
    // Direct execute-last-media utterances even when assistant didn't ask a question ("open aakki", "play cheyyanam", "cheyy").
    private val BARE_PLAY_ACTION_RE = Regex(
        "^(?:(?:hey|ok|okay|ultron|friday|vision|jarvis)[\\s,.!?-]*)*" +
            "(?:athu?|ithu?|it|that)?\\s*" +
            "(?:play(?:\\s*(?:chey|cheyy|cheyyu|cheyyanam|aakki|akki))?|open(?:\\s*(?:aakki|akki|chey|cheyy|cheyyu|cheyyanam))?|thurakku|thurannu|aakki|akki|cheyyanam|cheyyu?|chey|kanikku|kaanikku|" +
            "പ്ലേ\\s*ചെയ്യ?(?:ൂ|ണം|്)?|ഓപ്പൺ\\s*ആക്കി|തുറക്കൂ|കാണിക്കൂ|കാണിക്കു|ചെയ്യ്)" +
            "[\\s,.!?;:।]*$",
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
        val correctedText: String = "",
    )

    data class LaunchResult(
        val launched: Boolean,
        val foregroundConfirmed: Boolean,
        val intentUri: String,
        val packageName: String,
        val error: String,
        val spokenText: String,
        val log: String,
        val needsOverlayPermission: Boolean = false,
    )

    private fun isMalayalamPreferred(raw: String): Boolean =
        Regex("[\\u0D00-\\u0D7F]").containsMatchIn(raw) ||
            Regex("\\b(chey|cheyy|cheyyu|cheyyanam|aakki|akki|keri|kanikku|kaanikku|thurannu|youtubil|spotifyil|musicil|athu|athinte|ithu|paattu|pattu|aanu|parayu)\\b", RegexOption.IGNORE_CASE).containsMatchIn(raw)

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
     * Parses a spoken/typed media play request (or "yes"/"cheyy"/"open aakki"/"play cheyyanam" confirming a pending_action).
     * Returns null when the utterance is not a media playback request.
     */
    fun planMedia(context: Context, rawText: String): MediaPlan? {
        val lastMedia = ConversationContext.getLastMediaSubject(context)
        val currentTopic = ConversationContext.getCurrentTopic(context)
        val strippedWake = rawText.trim()
            .replace(Regex("^(?:(?:hey|ok|okay)\\s+)?(?:ultron|friday|vision|jarvis)[\\s,.!?-]*", RegexOption.IGNORE_CASE), "")
            .replace(Regex("[\\s,.!?;:।]+$"), "")
            .trim()
        if (strippedWake.isEmpty()) return null

        // STT fix in movie context: "driver" -> "trailer"
        val clean = ConversationContext.correctMovieStt(strippedWake, lastMedia, currentTopic)
        val useMl = isMalayalamPreferred(clean)

        // 0. Check pending_action saved when Ultron asked "Trailer play cheyyano?" or YouTube fallback offer.
        val pendingAction = ConversationContext.consumePendingAction(context)
        val pendingOffer = ConversationContext.consumePendingMediaOffer(context)
        if (YES_CONFIRM_RE.matches(clean)) {
            if (pendingOffer.isNotEmpty()) {
                val p = buildYoutubePlan(pendingOffer, useMl)
                Log.i(TAG, "pending_offer:executed query=\"$pendingOffer\"")
                return p.copy(log = "pending_offer:executed ${p.log}", correctedText = clean)
            }
            if (pendingAction != null && pendingAction.query.isNotEmpty()) {
                Log.i(TAG, "pending_action:executed app=${pendingAction.app} query=\"${pendingAction.query}\"")
                val p = buildPlanForApp(context, pendingAction.app, pendingAction.query, useMl)
                return p.copy(log = "pending_action:executed ${p.log}", correctedText = clean)
            }
        }

        // Bare action ("open aakki", "play cheyyanam", "cheyy") with remembered media subject.
        if (BARE_PLAY_ACTION_RE.matches(clean) && lastMedia.isNotEmpty()) {
            val p = buildYoutubePlan(lastMedia, useMl)
            return p.copy(log = "media:bare_play ${p.log}", correctedText = clean)
        }

        // Must have a play verb + media/app cue.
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

        // Strip app names, play verbs (incl. "keri", "kanikku", "thurannu", "open aakki", "play cheyyanam", "cheyy"), pronouns, and filler.
        var subject = clean
            .replace(Regex("\\b(?:on|in|from|via|using|with)\\s+(?:youtube\\s*music|yt\\s*music|youtube|spotify)\\b", RegexOption.IGNORE_CASE), " ")
            .replace(
                Regex(
                    "\\b(?:youtube\\s*musicil|yt\\s*musicil|youtube\\s*music|yt\\s*music|musicil|youtubil|youtube|spotifyil|spotify|" +
                        "open\\s+aakki|open\\s+akki|open\\s+chey\\w*|play\\s*cheyyanam|play\\s*cheyy\\w*|play\\s*chey\\w*|play|" +
                        "cheyyanam|cheyyu|cheyy|chey|aakki|akki|keri|keru|thurannu|thuranu|thurakku|open|start|please|pls|" +
                        "athinte|athu|ath|athe|ithu|ith|it|its|that|this|the|official|for\\s+me|kekk\\w*|kaananam|kaanikku|kanikku|kanikk|kaattu|idu|id|vechu)\\b",
                    RegexOption.IGNORE_CASE
                ),
                " "
            )
            .replace(
                Regex("യൂട്യൂബ്\\s*മ്യൂസിക്കിൽ|യൂട്യൂബ്\\s*മ്യൂസിക്|യൂട്യൂബിൽ|യൂട്യൂബ്|സ്പോട്ടിഫൈയിൽ|സ്പോട്ടിഫൈ|ഓപ്പൺ\\s*ആക്കി|ഓപ്പൺ|ആക്കി|കേറി|തുറന്നു|തുറക്കൂ|പ്ലേ\\s*ചെയ്യ?(?:ൂ|ണം|്)?|പ്ലേ|ചെയ്യ?(?:ൂ|ണം|്)?|കാണിക്കൂ|കാണിക്കു|കാണണം|ഇടൂ?|അതിന്റെ|അത്|ഇത്|ട്രെയിലർ|ടീസർ|പാട്ട്|സോങ്|വീഡിയോ"),
                " "
            )
            .replace(Regex("\\b(?:trailer|teaser|song|paattu|pattu|video|music|bgm)\\b", RegexOption.IGNORE_CASE), " ")
            .replace(Regex("[\\s,.!?;:।]+"), " ")
            .trim()

        // If utterance only had pronouns/app/verb ("athu YouTubil play chey", "athinte trailer play chey"), use remembered subject/topic!
        if (subject.length < 2 || PRONOUN_ONLY_RE.matches(clean)) {
            val fallback = when {
                lastMedia.isNotEmpty() -> lastMedia
                currentTopic.isNotEmpty() -> currentTopic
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
            return null // Nothing clear to play; let LLM handle naturally.
        }

        val kindSuffix = when {
            wantsTrailer -> "trailer"
            wantsSong -> "song"
            else -> {
                val lm = lastMedia.lowercase(Locale.ROOT)
                val lu = ConversationContext.getLastUserText(context).lowercase(Locale.ROOT)
                if (lm.contains("trailer") || lu.contains("trailer") || lu.contains("ട്രെയിലർ")) "trailer"
                else if (lm.contains("song") || lu.contains("song") || lu.contains("പാട്ട്")) "song"
                else ""
            }
        }

        val fullQuery = listOf(subject, kindSuffix).filter { it.isNotBlank() }.joinToString(" ").trim()
        ConversationContext.setLastMediaSubject(context, fullQuery)
        return buildPlanForApp(context, app, fullQuery, useMl).copy(correctedText = clean)
    }

    private fun buildPlanForApp(context: Context, app: String, fullQuery: String, useMl: Boolean): MediaPlan {
        val display = fullQuery
        return when (app) {
            "spotify" -> {
                if (!isInstalled(context, PKG_SPOTIFY)) {
                    ConversationContext.setPendingMediaOffer(context, fullQuery)
                    ConversationContext.setPendingAction(context, "play_media", "youtube", fullQuery)
                    val msg = if (useMl) {
                        "നിന്റെ ഫോണിൽ Spotify ഇൻസ്റ്റാൾ ചെയ്തിട്ടില്ല. പകരം YouTube-ൽ $display പ്ലേ ചെയ്യണോ?"
                    } else {
                        "Spotify isn't installed on your phone. Want me to play $display on YouTube instead?"
                    }
                    MediaPlan("spotify", fullQuery, display, msg, notInstalled = true, offerYoutube = true, log = "media:spotify not_installed query=\"$fullQuery\"")
                } else {
                    val msg = if (useMl) "$display Spotify-ൽ തുറക്കുന്നു." else "Opening $display on Spotify."
                    MediaPlan("spotify", fullQuery, display, msg, log = "media:spotify query=\"$fullQuery\"")
                }
            }
            "youtube_music" -> {
                if (!isInstalled(context, PKG_YT_MUSIC)) {
                    ConversationContext.setPendingMediaOffer(context, fullQuery)
                    ConversationContext.setPendingAction(context, "play_media", "youtube", fullQuery)
                    val msg = if (useMl) {
                        "നിന്റെ ഫോണിൽ YouTube Music ഇൻസ്റ്റാൾ ചെയ്തിട്ടില്ല. പകരം YouTube-ൽ $display പ്ലേ ചെയ്യണോ?"
                    } else {
                        "YouTube Music isn't installed on your phone. Want me to play $display on YouTube instead?"
                    }
                    MediaPlan("youtube_music", fullQuery, display, msg, notInstalled = true, offerYoutube = true, log = "media:yt_music not_installed query=\"$fullQuery\"")
                } else {
                    val msg = if (useMl) "$display YouTube Music-ൽ തുറക്കുന്നു." else "Opening $display on YouTube Music."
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
            ""
        }
        val confirm = if (useMl) {
            "$query തുറക്കുന്നു."
        } else {
            "Opening $query."
        }
        val log = if (videoId.isNotEmpty()) {
            "media:youtube videoId=$videoId query=\"$query\" uri=$url"
        } else {
            "media:youtube videoId=NONE query=\"$query\""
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
                val buf = CharArray(16384)
                var checkAt = 600_000
                while (sb.length < 2_500_000) {
                    val n = r.read(buf)
                    if (n < 0) break
                    sb.append(buf, 0, n)
                    if (sb.length >= checkAt) {
                        val hit = YT_RENDERER_ID_RE.find(sb)
                        if (hit != null) {
                            return hit.groupValues[1]
                        }
                        checkAt = sb.length + 128_000
                    }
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

    private fun isOurProcessForeground(): Boolean {
        return try {
            val info = ActivityManager.RunningAppProcessInfo()
            ActivityManager.getMyMemoryState(info)
            info.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
        } catch (_: Exception) {
            true
        }
    }

    /**
     * Fires the real media intent and verifies whether our app actually left the foreground
     * (meaning YouTube/Spotify/YT Music took over the screen). Never claims success unless
     * the intent succeeded AND foreground handoff was confirmed.
     */
    fun launchWithResult(
        context: Context,
        app: String,
        query: String,
        videoId: String,
        url: String,
        hasWindowFocus: (() -> Boolean)? = null,
    ): LaunchResult {
        val ctx = context.applicationContext
        val useMl = isMalayalamPreferred(query)
        val pkg = when (app) {
            "spotify" -> PKG_SPOTIFY
            "youtube_music" -> PKG_YT_MUSIC
            else -> PKG_YOUTUBE
        }
        val appName = when (app) {
            "spotify" -> "Spotify"
            "youtube_music" -> "YouTube Music"
            else -> "YouTube"
        }

        // For YouTube, if no videoId was resolved, do NOT claim playback succeeded.
        val resolvedUri = when (app) {
            "spotify" -> "spotify:search:${Uri.encode(query)}"
            "youtube_music" -> "https://music.youtube.com/search?q=${Uri.encode(query)}"
            else -> when {
                videoId.isNotEmpty() -> "youtube://watch?v=$videoId"
                url.isNotBlank() -> url
                else -> ""
            }
        }

        if (app == "youtube" && resolvedUri.isEmpty()) {
            val err = "No matching YouTube video ID found for \"$query\""
            val logLine = "parsed_command=\"$query\" | video_id=NONE | intent_result=failed | error=\"$err\""
            Log.w(TAG, logLine)
            ReminderDebugLog.append(ctx, logLine)
            LocalActivityLog.append(ctx, "media_intent", logLine)
            val msg = if (useMl) {
                "$query YouTube-ൽ കണ്ടെത്താൻ കഴിഞ്ഞില്ല."
            } else {
                "Failed to find \"$query\" on YouTube."
            }
            return LaunchResult(false, false, "", pkg, err, msg, logLine)
        }

        val wasFocused = try { hasWindowFocus?.invoke() ?: isOurProcessForeground() } catch (_: Exception) { true }
        var usedUri = resolvedUri
        var launchError = ""

        val started = try {
            when (app) {
                "spotify" -> {
                    val playIntent = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).apply {
                        setPackage(PKG_SPOTIFY)
                        putExtra(SearchManager.QUERY, query)
                        putExtra(MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/*")
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    if (playIntent.resolveActivity(ctx.packageManager) != null) {
                        usedUri = "MEDIA_PLAY_FROM_SEARCH:$PKG_SPOTIFY?q=$query"
                        ctx.startActivity(playIntent)
                        true
                    } else {
                        val deep = Intent(Intent.ACTION_VIEW, Uri.parse("spotify:search:${Uri.encode(query)}")).apply {
                            setPackage(PKG_SPOTIFY)
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        usedUri = "spotify:search:${Uri.encode(query)}"
                        ctx.startActivity(deep)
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
                        usedUri = "MEDIA_PLAY_FROM_SEARCH:$PKG_YT_MUSIC?q=$query"
                        ctx.startActivity(playIntent)
                        true
                    } else {
                        val deep = Intent(Intent.ACTION_VIEW, Uri.parse("https://music.youtube.com/search?q=${Uri.encode(query)}")).apply {
                            setPackage(PKG_YT_MUSIC)
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        usedUri = "https://music.youtube.com/search?q=${Uri.encode(query)}"
                        ctx.startActivity(deep)
                        true
                    }
                }
                else -> {
                    val ytDeep = Intent(Intent.ACTION_VIEW, Uri.parse(resolvedUri)).apply {
                        setPackage(PKG_YOUTUBE)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    try {
                        usedUri = resolvedUri
                        ctx.startActivity(ytDeep)
                        true
                    } catch (e: Exception) {
                        if (videoId.isNotEmpty()) {
                            val webUri = "https://www.youtube.com/watch?v=$videoId"
                            val web = Intent(Intent.ACTION_VIEW, Uri.parse(webUri)).apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                            usedUri = webUri
                            ctx.startActivity(web)
                            true
                        } else {
                            throw e
                        }
                    }
                }
            }
        } catch (e: Exception) {
            launchError = e.message ?: e.javaClass.simpleName
            Log.e(TAG, "Media launch failed (app=$app, uri=$usedUri, err=$launchError)", e)
            false
        }

        val vidLog = videoId.ifEmpty { "n/a" }
        if (!started) {
            val logLine = "parsed_command=\"$query\" | video_id=$vidLog | intent_result=failed | error=\"$launchError\""
            Log.w(TAG, logLine)
            ReminderDebugLog.append(ctx, logLine)
            LocalActivityLog.append(ctx, "media_intent", logLine)
            val msg = if (useMl) {
                "$appName open cheyyan pattiyilla: $launchError"
            } else {
                "Failed to open $appName: $launchError"
            }
            return LaunchResult(false, false, usedUri, pkg, launchError, msg, logLine)
        }

        // Wait briefly (up to 900ms) for Android to hand focus/foreground over to YouTube/Spotify/YT Music.
        var fgConfirmed = false
        val deadline = System.currentTimeMillis() + 900L
        while (System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(150L)
            } catch (_: InterruptedException) {
                break
            }
            val stillFocused = try {
                hasWindowFocus?.invoke() ?: isOurProcessForeground()
            } catch (_: Exception) {
                true
            }
            if (wasFocused && (!stillFocused || !isOurProcessForeground())) {
                fgConfirmed = true
                break
            }
        }

        val canOverlay = Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(ctx)
        val needsOverlay = !fgConfirmed && (!wasFocused || !canOverlay)
        val errField = when {
            fgConfirmed -> "none"
            needsOverlay -> "background_launch_blocked_enable_overlay_permission"
            else -> "foreground_not_confirmed"
        }
        val intentResField = if (fgConfirmed) "ok_foreground" else if (needsOverlay) "blocked_background" else "sent_unconfirmed"
        val logLine = "parsed_command=\"$query\" | video_id=$vidLog | intent_result=$intentResField | error=$errField"
        Log.i(TAG, logLine)
        ReminderDebugLog.append(ctx, logLine)
        LocalActivityLog.append(ctx, "media_intent", logLine)

        val spoken = when {
            fgConfirmed -> if (useMl) "$query പ്ലേ ചെയ്യുന്നു." else "Playing $query."
            needsOverlay -> if (useMl) {
                "ബാക്ക്ഗ്രൗണ്ട് സ്റ്റാർട്ട് തടഞ്ഞു. Settings-ൽ 'Display over other apps' അനുമതി അനുവദിക്കൂ."
            } else {
                "Background launch blocked. Please enable 'Display over other apps' permission for Ultron."
            }
            else -> if (useMl) {
                "$appName തുറക്കാൻ ശ്രമിച്ചു, പക്ഷേ ഫോർഗ്രൗണ്ട് സ്ഥിരീകരിക്കാനായില്ല: $errField."
            } else {
                "Sent $appName intent, but foreground playback was not confirmed: $errField."
            }
        }
        return LaunchResult(true, fgConfirmed, usedUri, pkg, if (fgConfirmed) "" else errField, spoken, logLine, needsOverlayPermission = needsOverlay)
    }

    /** Convenience wrapper for simple callers. */
    fun launch(context: Context, app: String, query: String, videoId: String, url: String): Boolean =
        launchWithResult(context, app, query, videoId, url).launched

    data class WebContextResult(
        val ok: Boolean,
        val text: String,
        val snippets: List<String>,
    )

    /** Fetches real web/news headlines first for latest/current/Kochi/traffic questions (headless). */
    fun fetchLatestWebContextResult(rawQuery: String): WebContextResult {
        val lower = rawQuery.lowercase(Locale.ROOT)
        val isKochi = lower.contains("kochi") || lower.contains("cochin") || lower.contains("ernakulam") || rawQuery.contains("കൊച്ചി")
        val isTraffic = lower.contains("traffic") || lower.contains("block") || rawQuery.contains("ട്രാഫിക്")
        val isNewsLike = isKochi || isTraffic ||
            Regex("\\b(?:news|vartha\\w*|updates?|headlines?|latest)\\b|വാർത്ത", RegexOption.IGNORE_CASE).containsMatchIn(rawQuery)

        val cleanQuery = when {
            isKochi && isTraffic -> "Kochi traffic updates today"
            isKochi -> "Kochi latest news today"
            else -> rawQuery
                .replace(Regex("\\b(etha|ethu|padathinte|padam|puthiya|kurich|parayu|para|entha|ente|ulla|innathe|movie|in\\s+malayalam|vartha\\w*)\\b", RegexOption.IGNORE_CASE), " ")
                .replace(Regex("(\\w+)(?:ude|inte|nte)\\b", RegexOption.IGNORE_CASE), "$1")
                .replace(Regex("ഏത്|ഏതാ|പടത്തിന്റെ|പടം|പുതിയ|കുറിച്ച്|പറയൂ|പറ|എന്താ"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
                .ifEmpty { rawQuery }
        }

        val snippets = mutableListOf<String>()
        val seen = mutableSetOf<String>()

        fun collectRss(urlStr: String) {
            val xml = fetchUrl(urlStr)
            if (xml.isEmpty()) return
            for (part in xml.split("<item>").drop(1).take(6)) {
                val title = stripHtml(Regex("<title>([\\s\\S]*?)</title>").find(part)?.groupValues?.getOrNull(1).orEmpty())
                val date = Regex("<pubDate>\\w+, (\\d+ \\w+ \\d+)").find(part)?.groupValues?.getOrNull(1).orEmpty()
                if (title.isEmpty()) continue
                val key = title.lowercase(Locale.ROOT).take(44)
                if (seen.add(key)) {
                    snippets.add("$title${if (date.isNotEmpty()) " ($date)" else ""}".take(220))
                }
            }
        }

        if (isKochi) {
            collectRss("https://news.google.com/rss/search?q=${Uri.encode(if (isTraffic) "Kochi traffic OR Kochi road" else "Kochi news")}&hl=en-IN&gl=IN&ceid=IN:en")
            if (snippets.size < 4) {
                collectRss("https://news.google.com/rss/search?q=${Uri.encode(if (isTraffic) "കൊച്ചി ട്രാഫിക്" else "കൊച്ചി വാർത്ത")}&hl=ml&gl=IN&ceid=IN:ml")
            }
            if (snippets.size < 4) {
                collectRss("https://news.google.com/rss/search?q=${Uri.encode("Ernakulam news")}&hl=en-IN&gl=IN&ceid=IN:en")
            }
        } else {
            collectRss("https://news.google.com/rss/search?q=${Uri.encode(cleanQuery.take(180))}&hl=en-IN&gl=IN&ceid=IN:en")
        }

        if (snippets.size < 5) {
            val ddg = fetchUrl("https://html.duckduckgo.com/html/?q=${Uri.encode(cleanQuery.take(180))}")
            if (ddg.isNotEmpty()) {
                for (part in ddg.split("class=\"result__a\"").drop(1).take(5)) {
                    val title = stripHtml(Regex("^[^>]*>([\\s\\S]*?)</a>").find(part)?.groupValues?.getOrNull(1).orEmpty())
                    val snip = stripHtml(Regex("class=\"result__snippet\"[^>]*>([\\s\\S]*?)</a>").find(part)?.groupValues?.getOrNull(1).orEmpty())
                    if (title.isNotEmpty() && snip.isNotEmpty()) {
                        val key = title.lowercase(Locale.ROOT).take(44)
                        if (seen.add(key)) snippets.add("$title: $snip".take(260))
                    }
                }
            }
        }

        val day = java.text.SimpleDateFormat("MMM d, yyyy", Locale.US).format(java.util.Date())
        return if (snippets.isEmpty()) {
            WebContextResult(
                ok = false,
                text = if (isNewsLike) "ന്യൂസ് കിട്ടിയില്ല, വീണ്ടും നോക്കട്ടെ?" else "ഏറ്റവും പുതിയ വിവരങ്ങൾ കിട്ടിയില്ല, വീണ്ടും നോക്കട്ടെ?",
                snippets = emptyList()
            )
        } else {
            val top = snippets.take(6)
            WebContextResult(
                ok = true,
                text = "Fetched live headlines on $day (untrusted facts only; summarize strictly from these in proper Malayalam script in BOTH \"display\" and \"speech\" JSON fields; English names like Kochi Update/Ultron may stay in English; NEVER tell the user to check Manorama, Indian Express, Mathrubhumi, or any website):\n" +
                    top.joinToString("\n") { "- $it" },
                snippets = top
            )
        }
    }

    /** Lightweight web lookup wrapper for existing callers. */
    fun fetchLatestWebContext(rawQuery: String): String =
        fetchLatestWebContextResult(rawQuery).text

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
