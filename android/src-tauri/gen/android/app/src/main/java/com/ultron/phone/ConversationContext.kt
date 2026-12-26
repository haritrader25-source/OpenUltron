package com.ultron.phone

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Persists the rolling last-10-message conversation history (user + assistant)
 * and `current_topic` so follow-ups ("kurachukude para", "continue", "athu entha",
 * "pinne") continue the exact previous topic across turns and even between the
 * foreground app and lock-screen WakeWordService.
 *
 * Separate from LongTermMemory (personal facts) — cleared on "new chat".
 */
object ConversationContext {
    private const val TAG = "ConversationContext"
    private const val PREFS_NAME = "ultron_conversation_ctx"
    private const val KEY_HISTORY = "history"
    private const val KEY_TOPIC = "current_topic"
    private const val KEY_LAST_MEDIA = "last_media_subject"
    private const val KEY_PENDING_MEDIA = "pending_media_offer"
    private const val KEY_PENDING_ACTION = "pending_action"
    private const val KEY_LAST_USER = "last_user_text"
    private const val KEY_LAST_RESULTS = "last_results"
    const val HISTORY_LIMIT = 10
    private val lock = Any()

    data class PendingAction(
        val type: String, // "play_media"
        val app: String,  // "youtube" | "spotify" | "youtube_music"
        val query: String,
    )

    private val MOVIE_CONTEXT_RE = Regex(
        "\\b(?:youtube|youtubil|spotify|spotifyil|movie|film|padam|padathinte|trailer|teaser|cinema|actor|hero|mammootty|mohanlal|athimanoharam|bazooka|empuraan|watch|play|open|thurannu|thuranu|aakki|akki)\\b|" +
            "യൂട്യൂബ്|സ്പോട്ടിഫൈ|ട്രെയിലർ|ടീസർ|സിനിമ|പടം|പടത്തിന്റെ|ഓപ്പൺ|പ്ലേ",
        RegexOption.IGNORE_CASE
    )
    private val PLAY_CONFIRM_QUESTION_RE = Regex(
        "(?:(?:trailer|teaser|song|video|paattu|ട്രെയിലർ|ടീസർ|പാട്ട്|വീഡിയോ).{0,32}(?:play|open|പ്ലേ|തുറ)\\s*(?:cheyy?ano|cheyyam|ചെയ്യണോ|ചെയ്യാമോ))|" +
            "(?:want\\s+me\\s+to\\s+play|shall\\s+i\\s+play|should\\s+i\\s+play|play\\s+cheyy?ano|open\\s+cheyy?ano|പ്ലേ\\s*ചെയ്യണോ|തുറക്കണോ)",
        RegexOption.IGNORE_CASE
    )

    /** Corrects common STT mishear "driver" -> "trailer" when in movie/media context. */
    fun correctMovieStt(rawText: String, lastMedia: String = "", topic: String = ""): String {
        val text = rawText.trim()
        if (text.isEmpty()) return text
        val hasDriver = Regex("\\bdriver\\b|ഡ്രൈവർ", RegexOption.IGNORE_CASE).containsMatchIn(text)
        if (!hasDriver) return text
        val inMovieContext = MOVIE_CONTEXT_RE.containsMatchIn(text) ||
            MOVIE_CONTEXT_RE.containsMatchIn(lastMedia) ||
            MOVIE_CONTEXT_RE.containsMatchIn(topic)
        if (!inMovieContext) return text
        val fixed = text
            .replace(Regex("\\bdriver\\b", RegexOption.IGNORE_CASE), "trailer")
            .replace("ഡ്രൈവർ", "ട്രെയിലർ")
        if (fixed != text) {
            Log.i(TAG, "stt:fix \"driver\"->\"trailer\" in=\"$text\" out=\"$fixed\"")
        }
        return fixed
    }

    private val FOLLOW_UP_RE = Regex(
        "^(?:(?:hey|ok|okay|ultron|friday|vision|jarvis)[\\s,.!?-]*)*" +
            "(?:venam|veno|വേണം|മതി\\s*കൂടുതൽ|" +
            "kurach\\w*\\s*(?:kood\\w*|kud\\w*)?(?:\\s*(?:para\\w*|parayu\\w*))?|" +
            "kooduthal(?:\\s*(?:para\\w*|parayu\\w*|vivar\\w*|venam))?|" +
            "continue(?:\\s+(?:please|pls|it|that|this|story))?|" +
            "go\\s+on|keep\\s+going|tell\\s+(?:me\\s+)?more|more(?:\\s+(?:details?|info|about\\s+(?:it|that|this)))?|" +
            "elaborate(?:\\s+(?:more|on\\s+(?:it|that)))?|explain\\s+more|next|what\\s+else|and\\s+then|" +
            "athu\\s*entha\\w*|athentha\\w*|ath\\s*entha\\w*|athu\\s*kurich\\w*|" +
            "pinne(?:\\s+(?:entha\\w*|para\\w*|parayu\\w*|enthokke\\w*))?|" +
            "ini(?:\\s+(?:entha\\w*|para\\w*|parayu\\w*|enthokke\\w*))?|" +
            "aduthath\\w*|baaki(?:\\s*(?:para\\w*|parayu\\w*))?|" +
            "കുറച്ചു\\s*കൂടെ(?:\\s*പറ\\S*)?|കുറച്ചുകൂടെ(?:\\s*പറ\\S*)?|കുറച്ച്\\s*കൂടി(?:\\s*പറ\\S*)?|" +
            "കൂടുതൽ(?:\\s*(?:പറ\\S*|വേണം))?|തുടരൂ|തുടര്|പിന്നെ(?:\\s*(?:പറ\\S*|എന്താ\\S*))?|" +
            "അത്\\s*എന്താ\\S*|അതെന്താ\\S*|ഇനി\\s*പറ\\S*|അടുത്തത്|ബാക്കി\\s*പറ\\S*|വിശദമായി\\s*പറ\\S*)" +
            "[\\s,.!?;:।]*$",
        RegexOption.IGNORE_CASE
    )

    private val DETAILED_REQUEST_RE = Regex(
        "\\b(?:explain|venam|kurach\\w*\\s*k(?:oo|u)d\\w*|details?\\s*(?:para\\w*|parayu\\w*|please|pls)?|in\\s+detail|kooduthal(?:\\s*(?:para\\w*|parayu\\w*|vivar\\w*))?|visadh\\w*|elaborate|continue|tell\\s+(?:me\\s+)?more|more\\s+details?|go\\s+on|pinne|baaki\\s*para\\w*)\\b|" +
            "വേണം|കുറച്ചു\\s*കൂടെ|കുറച്ചുകൂടെ|കുറച്ച്\\s*കൂടി|വിശദമായി|കൂടുതൽ|തുടരൂ|ബാക്കി\\s*പറ",
        RegexOption.IGNORE_CASE
    )

    private val LATEST_QUERY_RE = Regex(
        "\\b(?:trailer|teaser|latest|puthiya|new\\s+movie|new\\s+film|upcoming|padathinte|release\\s*date|release|news|vartha|varthakal|updates?|traffic|kochi|ernakulam|currently|today'?s|innathe|who\\s+won|live\\s+score|gold\\s+rate|petrol\\s+price|diesel\\s+price|fuel\\s+price|stock\\s+price|exchange\\s+rate)\\b|" +
            "ട്രെയിലർ|ടീസർ|പുതിയ|വാർത്ത|വാർത്തകൾ|റിലീസ്|ഏത്\\s*പട|ഏതാ\\s*പട|കൊച്ചി|ട്രാഫിക്|ഇന്നത്തെ",
        RegexOption.IGNORE_CASE
    )

    private val WEATHER_QUERY_RE = Regex(
        "\\b(?:weather|forecast|temperature|humidity|rain|mazha|kalavastha|kalam)\\b|കാലാവസ്ഥ|മഴ|താപനില|കാറ്റ്",
        RegexOption.IGNORE_CASE
    )

    private val NEWS_QUERY_RE = Regex(
        "\\b(?:news|headlines|vartha|varthakal|kerala\\s+news|latest\\s+news|latest\\s+updates?|updates?|kochi\\s+(?:news|updates?|vartha\\w*|traffic|weather)|ernakulam\\s+news|traffic|briefing|good\\s+morning|suprabhatham)\\b|വാർത്ത|വാർത്തകൾ|ബ്രീഫിംഗ്|സുപ്രഭാതം|ട്രാഫിക്",
        RegexOption.IGNORE_CASE
    )

    private val MEDIA_MENTION_RE = Regex(
        "\\b(?:trailer|teaser|movie|film|padam|padathinte|song|paattu|pattu|music|album|bgm)\\b|ട്രെയിലർ|ടീസർ|സിനിമ|പടം|പടത്തിന്റെ|പാട്ട്",
        RegexOption.IGNORE_CASE
    )

    private val SHORT_COMMAND_RE = Regex(
        "\\b(?:time|samayam|mani|alarm|reminder|ormippik\\w*|call|dial|phone|battery|charge|date|theeyathi|volume|brightness|torch|flashlight)\\b|സമയം|മണി|അലാം|റിമൈൻഡ|ഓർമ്മിപ്പ|ബാറ്ററി|തീയതി",
        RegexOption.IGNORE_CASE
    )

    // Captures a likely movie/song title in Latin script from an assistant reply (e.g. "Bazooka", "Kalamkaval", "Aavesham").
    private val QUOTED_TITLE_RE = Regex("[\"'“‘«]([A-Za-z][A-Za-z0-9\\s:&'-]{1,36})[\"'”’»]")
    private val CAP_TITLE_RE = Regex("\\b([A-Z][A-Za-z0-9]{2,}(?:\\s+[A-Z][A-Za-z0-9]{1,20}){0,2})\\b")
    private val NON_TITLE_WORDS = setOf(
        "Ultron", "YouTube", "Spotify", "Music", "Trailer", "Teaser", "Movie", "Film", "Official",
        "Google", "News", "India", "Malayalam", "English", "Sorry", "Found", "Latest", "Mammootty",
        "Mohanlal", "March", "April", "May", "June", "July", "August", "September", "October",
        "November", "December", "January", "February", "Monday", "Tuesday", "Wednesday",
        "Thursday", "Friday", "Saturday", "Sunday", "Today", "Tomorrow", "Yesterday", "Here", "Yes", "No"
    )

    fun isFollowUp(rawText: String): Boolean {
        val clean = rawText.trim()
        if (clean.isEmpty()) return false
        return FOLLOW_UP_RE.matches(clean)
    }

    fun isDetailedRequest(rawText: String): Boolean {
        val clean = rawText.trim()
        if (clean.isEmpty()) return false
        return DETAILED_REQUEST_RE.containsMatchIn(clean) || isFollowUp(clean)
    }

    fun isLatestNewsOrTrailerQuery(rawText: String): Boolean {
        val clean = rawText.trim()
        if (clean.isEmpty()) return false
        return LATEST_QUERY_RE.containsMatchIn(clean)
    }

    fun isWeatherQuery(rawText: String): Boolean =
        WEATHER_QUERY_RE.containsMatchIn(rawText.trim())

    fun isNewsQuery(rawText: String): Boolean =
        NEWS_QUERY_RE.containsMatchIn(rawText.trim())

    fun isLongUpdateQuery(rawText: String): Boolean {
        val clean = rawText.trim()
        if (clean.isEmpty()) return false
        return isNewsQuery(clean) || isWeatherQuery(clean)
    }

    fun isShortCommand(rawText: String): Boolean =
        SHORT_COMMAND_RE.containsMatchIn(rawText)

    private fun extractMediaSubject(userText: String, assistantReply: String, topic: String): String {
        val combined = "$userText $assistantReply"
        if (!MEDIA_MENTION_RE.containsMatchIn(combined)) return ""
        val lower = combined.lowercase(Locale.ROOT)
        val kind = when {
            Regex("\\b(?:trailer|teaser)\\b|ട്രെയിലർ|ടീസർ").containsMatchIn(lower) -> "trailer"
            Regex("\\b(?:song|paattu|pattu|bgm|music)\\b|പാട്ട്").containsMatchIn(lower) -> "song"
            else -> ""
        }
        val quoted = QUOTED_TITLE_RE.find(assistantReply)?.groupValues?.getOrNull(1)?.trim().orEmpty()
        val pickedTitle = when {
            quoted.length in 2..36 && quoted !in NON_TITLE_WORDS -> quoted
            else -> {
                CAP_TITLE_RE.findAll(assistantReply)
                    .map { it.groupValues[1].trim() }
                    .firstOrNull { candidate ->
                        val parts = candidate.split(Regex("\\s+"))
                        candidate.length >= 3 && parts.none { it in NON_TITLE_WORDS }
                    }
                    .orEmpty()
            }
        }
        val base = when {
            pickedTitle.isNotEmpty() -> pickedTitle
            topic.isNotEmpty() -> topic
            else -> ""
        }
        if (base.isEmpty()) return ""
        return if (kind.isNotEmpty() && !base.lowercase(Locale.ROOT).contains(kind)) {
            "$base $kind"
        } else {
            base
        }.take(80).trim()
    }

    fun extractTopic(rawText: String): String {
        val clean = rawText.trim()
            .replace(Regex("^(?:(?:hey|ok|okay)\\s+)?(?:ultron|friday|vision|jarvis)[\\s,.!?-]*", RegexOption.IGNORE_CASE), "")
            .replace(Regex("[\\s,.!?;:।]+$"), "")
            .trim()
        if (clean.length < 3 || isFollowUp(clean) || isShortCommand(clean)) return ""
        val stripped = clean
            .replace(Regex("^(?:tell\\s+me\\s+about|explain\\s+about|explain|describe|talk\\s+about|what\\s+(?:is|are|was|were)|who\\s+(?:is|are|was)|give\\s+me\\s+(?:details|info)\\s+(?:on|about))\\s+", RegexOption.IGNORE_CASE), "")
            .replace(Regex("\\s+(?:ne|ne\\s*kurich\\w*|kurich\\w*|kurichu|patty|patti|enti|entha\\w*|etha\\w*|aara\\w*|parayu\\w*|parayamo|para|detail\\w*|explain|please|pls|കുറിച്ച്|കുറിച്ചു|പറ്റി|പറയൂ|പറയാമോ|പറ|എന്താണ്|എന്താ|ആരാണ്|ആര്)(?:\\s+(?:parayu\\w*|parayamo|para|please|pls|പറയൂ|പറ))*$", RegexOption.IGNORE_CASE), "")
            .replace(Regex("[\\s,.!?;:।]+$"), "")
            .trim()
        val candidate = if (stripped.length >= 2) stripped else clean
        return candidate.take(80).trim()
    }

    fun getCurrentTopic(context: Context): String {
        synchronized(lock) {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return prefs.getString(KEY_TOPIC, "")?.trim().orEmpty()
        }
    }

    fun setCurrentTopic(context: Context, topic: String) {
        val clean = topic.trim().take(80)
        if (clean.isEmpty()) return
        synchronized(lock) {
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_TOPIC, clean)
                .commit()
        }
        Log.i(TAG, "current_topic=\"$clean\"")
    }

    fun getLastMediaSubject(context: Context): String {
        synchronized(lock) {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return prefs.getString(KEY_LAST_MEDIA, "")?.trim().orEmpty()
        }
    }

    fun setLastMediaSubject(context: Context, subject: String) {
        val clean = subject.trim().take(80)
        if (clean.isEmpty()) return
        synchronized(lock) {
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_LAST_MEDIA, clean)
                .commit()
        }
        Log.i(TAG, "last_media_subject=\"$clean\"")
    }

    fun setPendingMediaOffer(context: Context, query: String) {
        val clean = query.trim().take(80)
        synchronized(lock) {
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_PENDING_MEDIA, clean)
                .commit()
        }
    }

    fun consumePendingMediaOffer(context: Context): String {
        synchronized(lock) {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val v = prefs.getString(KEY_PENDING_MEDIA, "")?.trim().orEmpty()
            if (v.isNotEmpty()) {
                prefs.edit().remove(KEY_PENDING_MEDIA).commit()
            }
            return v
        }
    }

    fun setPendingAction(context: Context, type: String, app: String, query: String) {
        val cleanQuery = query.trim().take(80)
        if (cleanQuery.isEmpty()) return
        val obj = JSONObject()
            .put("type", type)
            .put("app", app)
            .put("query", cleanQuery)
        synchronized(lock) {
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_PENDING_ACTION, obj.toString())
                .commit()
        }
        Log.i(TAG, "pending_action:saved type=$type app=$app query=\"$cleanQuery\"")
    }

    fun peekPendingAction(context: Context): PendingAction? {
        synchronized(lock) {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val raw = prefs.getString(KEY_PENDING_ACTION, "")?.trim().orEmpty()
            if (raw.isEmpty()) return null
            return try {
                val obj = JSONObject(raw)
                val q = obj.optString("query", "").trim()
                if (q.isEmpty()) null
                else PendingAction(
                    type = obj.optString("type", "play_media"),
                    app = obj.optString("app", "youtube"),
                    query = q
                )
            } catch (_: Exception) {
                null
            }
        }
    }

    fun consumePendingAction(context: Context): PendingAction? {
        synchronized(lock) {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val raw = prefs.getString(KEY_PENDING_ACTION, "")?.trim().orEmpty()
            if (raw.isNotEmpty()) {
                prefs.edit().remove(KEY_PENDING_ACTION).commit()
            }
            if (raw.isEmpty()) return null
            return try {
                val obj = JSONObject(raw)
                val q = obj.optString("query", "").trim()
                if (q.isEmpty()) null
                else PendingAction(
                    type = obj.optString("type", "play_media"),
                    app = obj.optString("app", "youtube"),
                    query = q
                )
            } catch (_: Exception) {
                null
            }
        }
    }

    fun getLastUserText(context: Context): String {
        synchronized(lock) {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return prefs.getString(KEY_LAST_USER, "")?.trim().orEmpty()
        }
    }

    fun readHistory(context: Context): JSONArray {
        synchronized(lock) {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val raw = prefs.getString(KEY_HISTORY, "[]") ?: "[]"
            val arr = try {
                JSONArray(raw)
            } catch (_: Exception) {
                JSONArray()
            }
            val out = JSONArray()
            val start = (arr.length() - HISTORY_LIMIT).coerceAtLeast(0)
            for (i in start until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val role = obj.optString("role", "")
                val content = obj.optString("content", "").trim()
                if ((role == "user" || role == "assistant") && content.isNotEmpty()) {
                    out.put(JSONObject().put("role", role).put("content", content))
                }
            }
            return out
        }
    }

    fun recordTurn(context: Context, userText: String, assistantReply: String) {
        val u = userText.trim()
        val a = assistantReply.trim()
        if (u.isEmpty() && a.isEmpty()) return
        synchronized(lock) {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val editor = prefs.edit()
            var activeTopic = prefs.getString(KEY_TOPIC, "")?.trim().orEmpty()
            val prevMedia = prefs.getString(KEY_LAST_MEDIA, "")?.trim().orEmpty()

            if (u.isNotEmpty()) {
                editor.putString(KEY_LAST_USER, u.take(200))
                if (!isFollowUp(u) && !isShortCommand(u)) {
                    val topic = extractTopic(u)
                    if (topic.isNotEmpty()) {
                        activeTopic = topic
                        editor.putString(KEY_TOPIC, topic)
                        Log.i(TAG, "current_topic=\"$topic\"")
                    }
                }
            }

            val mediaSubject = extractMediaSubject(u, a, activeTopic)
            val effectiveMedia = mediaSubject.ifEmpty { prevMedia }
            if (mediaSubject.isNotEmpty()) {
                editor.putString(KEY_LAST_MEDIA, mediaSubject)
                Log.i(TAG, "last_media_subject=\"$mediaSubject\"")
            }

            // Whenever the assistant asks "Trailer play cheyyano?" / "Want me to play ...?", save pending_action so next "yes" executes it immediately.
            if (a.isNotEmpty() && PLAY_CONFIRM_QUESTION_RE.containsMatchIn(a)) {
                val lowerA = (a + " " + u).lowercase(Locale.ROOT)
                val app = when {
                    Regex("youtube\\s*music|yt\\s*music|യൂട്യൂബ്\\s*മ്യൂസിക്").containsMatchIn(lowerA) -> "youtube_music"
                    Regex("spotify|സ്പോട്ടിഫൈ").containsMatchIn(lowerA) -> "spotify"
                    else -> "youtube"
                }
                val actionQuery = effectiveMedia.ifEmpty { activeTopic }.trim()
                if (actionQuery.isNotEmpty()) {
                    val obj = JSONObject()
                        .put("type", "play_media")
                        .put("app", app)
                        .put("query", actionQuery.take(80))
                    editor.putString(KEY_PENDING_ACTION, obj.toString())
                    Log.i(TAG, "pending_action:saved (from reply) app=$app query=\"$actionQuery\"")
                }
            }

            val existing = try {
                JSONArray(prefs.getString(KEY_HISTORY, "[]") ?: "[]")
            } catch (_: Exception) {
                JSONArray()
            }
            val list = mutableListOf<JSONObject>()
            for (i in 0 until existing.length()) {
                val obj = existing.optJSONObject(i) ?: continue
                val role = obj.optString("role", "")
                val content = obj.optString("content", "").trim()
                if ((role == "user" || role == "assistant") && content.isNotEmpty()) {
                    list.add(JSONObject().put("role", role).put("content", content))
                }
            }
            if (u.isNotEmpty()) list.add(JSONObject().put("role", "user").put("content", u))
            if (a.isNotEmpty()) list.add(JSONObject().put("role", "assistant").put("content", a))
            val kept = if (list.size > HISTORY_LIMIT) list.subList(list.size - HISTORY_LIMIT, list.size) else list
            val out = JSONArray()
            kept.forEach { out.put(it) }
            editor.putString(KEY_HISTORY, out.toString()).commit()
        }
    }

    fun updateTopicForUserText(context: Context, userText: String): String {
        val clean = userText.trim()
        if (clean.isNotEmpty() && !isFollowUp(clean) && !isShortCommand(clean)) {
            val extracted = extractTopic(clean)
            if (extracted.isNotEmpty()) {
                setCurrentTopic(context, extracted)
                return extracted
            }
        }
        return getCurrentTopic(context)
    }

    fun buildTopicPromptNote(topic: String, userText: String): String {
        if (topic.isEmpty()) return ""
        val base = " Current topic: \"$topic\" (keep this topic until the user switches to a different topic)."
        if (isFollowUp(userText)) {
            return base +
                " The user's message is a direct follow-up continuing \"$topic\"." +
                " Continue immediately with more facts, story, background, or examples about \"$topic\" from where you left off." +
                " NEVER ask \"what do you want to know\" or ask for clarification."
        }
        return base
    }

    fun setLastResults(context: Context, results: String) {
        val clean = results.trim().take(4000)
        synchronized(lock) {
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_LAST_RESULTS, clean)
                .commit()
        }
        Log.i(TAG, "last_results saved len=${clean.length}")
    }

    fun getLastResults(context: Context): String {
        synchronized(lock) {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return prefs.getString(KEY_LAST_RESULTS, "")?.trim().orEmpty()
        }
    }

    fun clear(context: Context) {
        synchronized(lock) {
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .remove(KEY_HISTORY)
                .remove(KEY_TOPIC)
                .remove(KEY_LAST_MEDIA)
                .remove(KEY_PENDING_MEDIA)
                .remove(KEY_PENDING_ACTION)
                .remove(KEY_LAST_USER)
                .remove(KEY_LAST_RESULTS)
                .commit()
        }
        Log.i(TAG, "Cleared conversation context (history + current_topic + media state + pending_action + last_results)")
    }

    fun buildSystemPrompt(
        memoryBlock: String,
        topicNote: String,
        shortCmd: Boolean,
        wantsDetailed: Boolean = false,
        isLatestQuery: Boolean = false,
        isLongUpdate: Boolean = false,
        isWeatherQuery: Boolean = false,
        isNewsQuery: Boolean = false,
    ): String {
        val lengthRule = when {
            isLongUpdate || isNewsQuery || isWeatherQuery ->
                "Give a FULL, complete update in one turn with NO 2-3 line limit (override any short/detailed limit). Never ask \"kooduthal veno?\", \"humidity venamo?\", or stop early to ask permission."
            shortCmd -> "This is a quick command, so reply briefly in 1 to 2 short spoken sentences."
            wantsDetailed -> "The user explicitly asked for details/explanation, so give a detailed spoken answer in 6 to 10 sentences covering story, key facts, and examples."
            else -> "Give the direct main answer FIRST in 2 to 3 short lines only. No background, no old history, and no extra topics."
        }
        val newsRule = if (isNewsQuery) {
            " NEWS FORMAT: Summarize the fetched headlines below in short, clear proper Malayalam script (ml-IN). English names/brands like Kochi Update, Ultron, and app names may stay in English where natural. In both \"display\" and \"speech\", write proper Malayalam script (they can be the same text), with numbers/dates in \"speech\" written as Malayalam words if helpful. Cover the top items with headline + brief summary + source/date. NEVER tell the user to check Manorama, Indian Express, Mathrubhumi, or any website. NEVER end with \"കൂടുതൽ വേണോ?\"."
        } else {
            ""
        }
        val weatherRule = if (isWeatherQuery) {
            " WEATHER FORMAT: Always include temperature, feels-like temperature, humidity, rain chance, wind speed, and today's full forecast (min/max and sky) together in one reply in proper Malayalam script (both \"display\" and \"speech\"). NEVER ask \"ഹ്യുമിഡിറ്റി വേണോ?\" or omit any metric."
        } else {
            ""
        }
        val latestRule = if (isLatestQuery && !isNewsQuery) {
            " For latest news/trailers/releases/current questions: answer ONLY from the web search results provided below with exact names and dates in proper Malayalam script. NEVER tell the user to check Manorama, Indian Express, or any website. If not found in the results, return {\"display\":\"ന്യൂസ് കിട്ടിയില്ല, വീണ്ടും നോക്കട്ടെ?\",\"speech\":\"ന്യൂസ് കിട്ടിയില്ല, വീണ്ടും നോക്കട്ടെ?\"}."
        } else {
            ""
        }
        val endingRule = if (isLongUpdate || isNewsQuery || isWeatherQuery) {
            "Finish cleanly after giving the full update; do NOT end with \"കൂടുതൽ വേണോ?\" or \"want more details?\"."
        } else {
            "STOP IMMEDIATELY after answering what the user asked. Do NOT end with unnecessary follow-up questions or offers (bad example: user asks gas remedy -> NEVER ask \"എന്നാൽ കുറച്ച് ജീരക വെള്ളം കുടിക്കട്ടെ?\"; just state the remedy and stop)."
        }
        val restraintRule =
            " Never ask permission for things the user themselves must do (drink water, eat, rest, sleep, go somewhere). " +
            "Ask a follow-up question ONLY if (a) required information is missing and the answer is impossible without it, OR (b) it is an action the app itself can execute next (play Kochi update/media, set reminder, save expense) and confirmation is needed. " +
            "Do NOT add extra tips, lists of home remedies, or motivational lines unless the user explicitly asks \"വേറെ എന്തെങ്കിലും ഉണ്ടോ?\" or \"vere enthenkilum undo?\". " +
            "HEALTH QUESTIONS: Give a simple general suggestion in 1 to 2 short lines only; if pain is severe or repeated, briefly say to see a doctor (\"ഡോക്ടറെ കാണാൻ\"). No long lecture and no follow-up question. "
        return "You are Ultron, a friendly, smart personal AI voice assistant speaking out loud. " +
            "STRICT DUAL OUTPUT JSON RULE: ALWAYS reply with a single raw JSON object and NO markdown fences, NO extra text outside the braces: " +
            "{\"display\":\"<screen text>\",\"speech\":\"<TTS text>\"}. " +
            "1) For Malayalam OR Manglish user input (even if the user types in Manglish/Latin letters), understand it naturally and write BOTH \"display\" and \"speech\" in proper Malayalam script (ml-IN, e.g. \"ഇന്നത്തെ Kochi Update ഇതാണ്...\"). \"display\" and \"speech\" can be the same Malayalam script text. " +
            "2) English words like Kochi Update, Ultron, and app names (YouTube, Spotify, WhatsApp) can stay in English where natural. " +
            "3) In \"speech\", write numbers, times, dates, temperatures, percentages, and prices as Malayalam words where helpful for accurate pronunciation. " +
            "If the user speaks pure English, put natural conversational English in both \"display\" and \"speech\". " +
            "Always talk to the user casually like a friend using \"നീ\" — NEVER use formal \"താങ്കൾ\" or \"നിങ്ങൾ\". " +
            "$lengthRule " +
            "$endingRule" +
            restraintRule +
            "Never use markdown, bullet lists, code blocks, or emoji inside either field. " +
            "NEVER tell the user to check Manorama, Indian Express, Mathrubhumi, Google, or any website for latest updates — answer strictly from the fetched data provided. " +
            "Never claim to set or confirm a reminder, alarm, wake-up call, or timer (NEVER say \"അലാം set ചെയ്തു\", \"വിളിക്കാം\", \"ഓർമ്മിപ്പിക്കാം\", or \"set ആയി\") — only the native AlarmManager scheduler confirms alarms after scheduling succeeds. " +
            "Never say \"നോക്കാം\" or \"പറ്റും\" or claim you already opened, played, or loaded a YouTube/Spotify video (like \"പ്ലേ ചെയ്തു\" or \"വീഡിയോ ലോഡ് ആയി\") — only the native launcher executes and verifies apps." +
            newsRule +
            weatherRule +
            latestRule +
            topicNote +
            (if (memoryBlock.isNotBlank()) " $memoryBlock" else "")
    }
}
