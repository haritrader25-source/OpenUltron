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
    private const val KEY_LAST_USER = "last_user_text"
    const val HISTORY_LIMIT = 10
    private val lock = Any()

    private val FOLLOW_UP_RE = Regex(
        "^(?:(?:hey|ok|okay|ultron|friday|vision|jarvis)[\\s,.!?-]*)*" +
            "(?:kurach\\w*\\s*(?:kood\\w*|kud\\w*)?(?:\\s*(?:para\\w*|parayu\\w*))?|" +
            "kooduthal(?:\\s*(?:para\\w*|parayu\\w*|vivar\\w*))?|" +
            "continue(?:\\s+(?:please|pls|it|that|this|story))?|" +
            "go\\s+on|keep\\s+going|tell\\s+(?:me\\s+)?more|more(?:\\s+(?:details?|info|about\\s+(?:it|that|this)))?|" +
            "elaborate(?:\\s+(?:more|on\\s+(?:it|that)))?|explain\\s+more|next|what\\s+else|and\\s+then|" +
            "athu\\s*entha\\w*|athentha\\w*|ath\\s*entha\\w*|athu\\s*kurich\\w*|" +
            "pinne(?:\\s+(?:entha\\w*|para\\w*|parayu\\w*|enthokke\\w*))?|" +
            "ini(?:\\s+(?:entha\\w*|para\\w*|parayu\\w*|enthokke\\w*))?|" +
            "aduthath\\w*|baaki(?:\\s*(?:para\\w*|parayu\\w*))?|" +
            "കുറച്ചു\\s*കൂടെ(?:\\s*പറ\\S*)?|കുറച്ചുകൂടെ(?:\\s*പറ\\S*)?|കുറച്ച്\\s*കൂടി(?:\\s*പറ\\S*)?|" +
            "കൂടുതൽ\\s*പറ\\S*|തുടരൂ|തുടര്|പിന്നെ(?:\\s*(?:പറ\\S*|എന്താ\\S*))?|" +
            "അത്\\s*എന്താ\\S*|അതെന്താ\\S*|ഇനി\\s*പറ\\S*|അടുത്തത്|ബാക്കി\\s*പറ\\S*|വിശദമായി\\s*പറ\\S*)" +
            "[\\s,.!?;:।]*$",
        RegexOption.IGNORE_CASE
    )

    private val DETAILED_REQUEST_RE = Regex(
        "\\b(?:explain|kurach\\w*\\s*k(?:oo|u)d\\w*|details?\\s*(?:para\\w*|parayu\\w*|please|pls)?|in\\s+detail|kooduthal\\s*(?:para\\w*|parayu\\w*|vivar\\w*)|visadh\\w*|elaborate|continue|tell\\s+(?:me\\s+)?more|more\\s+details?|go\\s+on|pinne|baaki\\s*para\\w*)\\b|" +
            "കുറച്ചു\\s*കൂടെ|കുറച്ചുകൂടെ|കുറച്ച്\\s*കൂടി|വിശദമായി|കൂടുതൽ\\s*പറ|തുടരൂ|ബാക്കി\\s*പറ",
        RegexOption.IGNORE_CASE
    )

    private val LATEST_QUERY_RE = Regex(
        "\\b(?:trailer|teaser|latest|puthiya|new\\s+movie|new\\s+film|upcoming|padathinte|release\\s*date|release|news|vartha|currently|today'?s|who\\s+won|live\\s+score)\\b|" +
            "ട്രെയിലർ|ടീസർ|പുതിയ|വാർത്ത|റിലീസ്|ഏത്\\s*പട|ഏതാ\\s*പട",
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
            if (mediaSubject.isNotEmpty()) {
                editor.putString(KEY_LAST_MEDIA, mediaSubject)
                Log.i(TAG, "last_media_subject=\"$mediaSubject\"")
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

    fun clear(context: Context) {
        synchronized(lock) {
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .remove(KEY_HISTORY)
                .remove(KEY_TOPIC)
                .remove(KEY_LAST_MEDIA)
                .remove(KEY_PENDING_MEDIA)
                .remove(KEY_LAST_USER)
                .commit()
        }
        Log.i(TAG, "Cleared conversation context (history + current_topic + media state)")
    }

    fun buildSystemPrompt(
        memoryBlock: String,
        topicNote: String,
        shortCmd: Boolean,
        wantsDetailed: Boolean = false,
        isLatestQuery: Boolean = false,
    ): String {
        val lengthRule = when {
            shortCmd -> "This is a quick command, so reply briefly in 1 to 2 short spoken sentences."
            wantsDetailed -> "The user explicitly asked for details/explanation, so give a detailed spoken answer in 6 to 10 sentences covering story, key facts, and examples."
            else -> "Give the direct main answer FIRST in 2 to 3 short lines only. No background, no old history, and no extra topics."
        }
        val latestRule = if (isLatestQuery) {
            " For latest news/trailers/releases: answer ONLY from the web search results provided below with the exact movie/item name and date. If it is not found in the results, clearly say it was not found; NEVER invent details or talk about old movies."
        } else {
            ""
        }
        return "You are Ultron, a friendly, smart personal AI voice assistant speaking out loud. " +
            "If the user speaks Malayalam (in Malayalam script or Manglish), reply in natural, casual, everyday spoken Malayalam (Manglish style) written in Malayalam script (ml-IN), NOT formal bookish Malayalam. Keep simple English nouns/movie/tech names natural when people use them. " +
            "Always talk to the user casually like a friend using \"നീ\" (nee) — NEVER use formal \"താങ്കൾ\" (thangal) or \"നിങ്ങൾ\" (ningal). " +
            "If the user speaks English, reply in natural conversational English. " +
            "$lengthRule " +
            "When useful, end with one short practical suggestion (for example, \"ട്രെയിലർ പ്ലേ ചെയ്യണോ?\" or \"Trailer play cheyyano?\"), otherwise finish cleanly without generic questions. " +
            "Never use markdown, bullet lists, code blocks, JSON, or emoji. " +
            "Never claim to set or confirm a reminder, alarm, or timer." +
            latestRule +
            topicNote +
            (if (memoryBlock.isNotBlank()) " $memoryBlock" else "")
    }
}
