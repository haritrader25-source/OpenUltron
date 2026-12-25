package com.ultron.phone

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.text.Normalizer
import java.util.Locale

/**
 * Persistent key-value long-term memory separate from chat history.
 * Backed by SharedPreferences("ultron_long_term_memory") with synchronous commit()
 * so saved facts survive force stop, app updates, and chat clears.
 * Shared across BOTH foreground app (VoicePlugin) and locked/screen-off service (WakeWordService).
 */
object LongTermMemory {
    private const val TAG = "LongTermMemory"
    private const val PREFS_NAME = "ultron_long_term_memory"
    private const val KEY_FACTS = "facts"
    private const val MAX_FACTS = 100
    private val lock = Any()

    // Never persist credentials, payment details, or long digit sequences because facts go to LLM every turn.
    private val SECRET_RE = Regex(
        "\\b(?:passwords?|passcode|pin|otp|cvv|card\\s*number|atm\\s*pin|bank\\s*account)\\b|പാസ്‌?വേഡ്|പിൻ|ഒടിപി|(?:\\d[ -]?){12,}",
        RegexOption.IGNORE_CASE
    )

    data class FactEntry(
        val key: String,
        val label: String,
        val value: String,
        val raw: String,
        val updatedAt: Long,
    )

    data class SaveResult(
        val saved: Boolean,
        val blockedSecret: Boolean = false,
        val entry: FactEntry? = null,
        val count: Int = 0,
        val log: String = "",
    )

    data class DeleteResult(
        val deleted: Boolean,
        val removedEntries: List<FactEntry> = emptyList(),
        val ambiguous: Boolean = false,
        val count: Int = 0,
        val log: String = "",
    )

    fun isSecret(text: String): Boolean = SECRET_RE.containsMatchIn(text)

    private fun readMapLocked(context: Context): LinkedHashMap<String, FactEntry> {
        val out = LinkedHashMap<String, FactEntry>()
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val rawJson = prefs.getString(KEY_FACTS, "{}") ?: "{}"
        val obj = try {
            JSONObject(rawJson)
        } catch (_: Exception) {
            JSONObject()
        }
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val item = obj.optJSONObject(k) ?: continue
            val value = item.optString("value", "").trim()
            if (value.isEmpty()) continue
            val label = item.optString("label", k.replace('_', ' ')).trim().ifEmpty { k.replace('_', ' ') }
            val raw = item.optString("raw", "$label: $value").trim().ifEmpty { "$label: $value" }
            val updatedAt = item.optLong("updatedAt", 0L)
            out[k] = FactEntry(key = k, label = label, value = value, raw = raw, updatedAt = updatedAt)
        }
        return out
    }

    private fun writeMapLocked(context: Context, map: LinkedHashMap<String, FactEntry>) {
        // Cap size while keeping the most recently updated facts.
        val trimmed = if (map.size > MAX_FACTS) {
            map.values.sortedByDescending { it.updatedAt }.take(MAX_FACTS).sortedBy { it.updatedAt }
        } else {
            map.values.toList()
        }
        val obj = JSONObject()
        for (entry in trimmed) {
            obj.put(
                entry.key,
                JSONObject().apply {
                    put("key", entry.key)
                    put("label", entry.label)
                    put("value", entry.value)
                    put("raw", entry.raw)
                    put("updatedAt", entry.updatedAt)
                }
            )
        }
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_FACTS, obj.toString()).commit()
    }

    private fun normalizeKeyToken(token: String): String {
        val t = Normalizer.normalize(token, Normalizer.Form.NFC)
            .replace(Regex("[\\u200c\\u200d]"), "")
            .lowercase(Locale.ROOT)
            .trim()
        return when (t) {
            "color", "colors", "colours", "നിറം", "കളർ", "കളര്" -> "colour"
            "food", "dish", "ഭക്ഷണം", "ഫുഡ്" -> "food"
            "song", "music", "പാട്ട്", "ഗാനം" -> "song"
            "movie", "film", "cinema", "സിനിമ", "ഫിലിം" -> "movie"
            "place", "city", "town", "സ്ഥലം", "നാട്" -> "place"
            "sport", "game", "സ്പോർട്", "സ്പോർട്സ്", "കളി" -> "sport"
            "number", "num", "നമ്പർ" -> "number"
            "animal", "മൃഗം" -> "animal"
            "flower", "പൂവ്" -> "flower"
            "book", "പുസ്തകം" -> "book"
            "country", "രാജ്യം" -> "country"
            "drink", "beverage", "പാനീയം" -> "drink"
            "team", "ടീം" -> "team"
            "actor", "നടൻ" -> "actor"
            "actress", "നടി" -> "actress"
            "singer", "ഗായകൻ" -> "singer"
            "subject", "വിഷയം" -> "subject"
            "car", "bike", "vehicle", "കാർ", "ബൈക്ക്" -> t
            "favorite", "fav" -> "favourite"
            else -> t.replace(Regex("[^\\p{L}\\p{M}\\p{N}]+"), "_")
                .trim('_')
                .ifEmpty { "fact" }
        }
    }

    fun slugifyKey(rawKey: String): String {
        val cleaned = Normalizer.normalize(rawKey, Normalizer.Form.NFC)
            .replace(Regex("[\\u200c\\u200d]"), "")
            .lowercase(Locale.ROOT)
            .replace(Regex("[^\\p{L}\\p{M}\\p{N}\\s_-]+"), " ")
            .trim()
        val parts = cleaned.split(Regex("[\\s_-]+"))
            .filter { it.isNotEmpty() }
            .map { normalizeKeyToken(it) }
            .filter { it !in setOf("my", "ente", "the", "a", "an", "is", "are", "aanu") }
        return parts.joinToString("_").ifEmpty { "fact_${System.currentTimeMillis()}" }
    }

    private fun tokenizeForMatch(text: String): Set<String> {
        val normalized = Normalizer.normalize(text, Normalizer.Form.NFC)
            .replace(Regex("[\\u200c\\u200d]"), "")
            .lowercase(Locale.ROOT)
            .replace("color", "colour")
            .replace("favorite", "favourite")
            .replace("നിറം", "colour")
            .replace("കളർ", "colour")
            .replace("ഫേവറിറ്റ്", "favourite")
            .replace("ഇഷ്ടപ്പെട്ട", "favourite")
            .replace("പേര്", "name")
            .replace("peru", "name")
            .replace("ബർത്ത്ഡേ", "birthday")
            .replace("ജന്മദിനം", "birthday")
            .replace("janmadinam", "birthday")
            .replace("അമ്മയുടെ", "mother")
            .replace("അമ്മ", "mother")
            .replace("ammayude", "mother")
            .replace("amma", "mother")
            .replace("അച്ഛന്റെ", "father")
            .replace("അച്ഛൻ", "father")
            .replace("achante", "father")
            .replace("achan", "father")
        val stop = setOf(
            "the", "a", "an", "is", "are", "was", "my", "ente", "of", "about", "that", "this",
            "athu", "ithu", "aanu", "ennu", "oru", "for", "me", "to", "in", "on", "please"
        )
        return Regex("[\\p{L}\\p{M}\\p{N}]+")
            .findAll(normalized)
            .map { normalizeKeyToken(it.value) }
            .filter { it.isNotEmpty() && it !in stop }
            .toSet()
    }

    fun saveStructured(
        context: Context,
        key: String,
        label: String,
        value: String,
        raw: String = "$label: $value",
        source: String = "explicit"
    ): SaveResult {
        val cleanVal = value.trim().replace(Regex("[\\s,.!?;:।]+$"), "").trim()
        val cleanLabel = label.trim().ifEmpty { key.replace('_', ' ') }
        val cleanKey = slugifyKey(key)
        val cleanRaw = raw.trim().ifEmpty { "$cleanLabel: $cleanVal" }
        if (cleanVal.isEmpty()) {
            return SaveResult(saved = false, count = count(context))
        }
        if (isSecret(cleanRaw) || isSecret(cleanVal) || isSecret(cleanLabel)) {
            val n = count(context)
            val log = "memory:save_blocked reason=secret count=$n"
            ReminderDebugLog.append(context, log)
            Log.w(TAG, log)
            return SaveResult(saved = false, blockedSecret = true, count = n, log = log)
        }
        synchronized(lock) {
            val map = readMapLocked(context)
            val entry = FactEntry(
                key = cleanKey,
                label = cleanLabel,
                value = cleanVal,
                raw = cleanRaw,
                updatedAt = System.currentTimeMillis()
            )
            map[cleanKey] = entry
            writeMapLocked(context, map)
            val n = map.size
            val log = "memory:save count=$n source=$source key=$cleanKey"
            ReminderDebugLog.append(context, log)
            Log.i(TAG, "$log label=\"$cleanLabel\" value=\"$cleanVal\"")
            return SaveResult(saved = true, entry = entry, count = n, log = log)
        }
    }

    fun listFacts(context: Context): List<FactEntry> {
        synchronized(lock) {
            return readMapLocked(context).values.sortedBy { it.updatedAt }
        }
    }

    fun count(context: Context): Int {
        synchronized(lock) {
            return readMapLocked(context).size
        }
    }

    fun deleteFact(context: Context, query: String): DeleteResult {
        val cleanQuery = query.trim().replace(Regex("[\\s,.!?;:।]+$"), "").trim()
        synchronized(lock) {
            val map = readMapLocked(context)
            if (map.isEmpty()) {
                val log = "memory:delete count=0 matched=0"
                ReminderDebugLog.append(context, log)
                Log.i(TAG, log)
                return DeleteResult(deleted = false, count = 0, log = log)
            }
            if (cleanQuery.isEmpty() || cleanQuery.equals("athu", ignoreCase = true) || cleanQuery == "അത്") {
                val last = map.values.maxByOrNull { it.updatedAt }
                if (last != null) {
                    map.remove(last.key)
                    writeMapLocked(context, map)
                    val n = map.size
                    val log = "memory:delete count=$n removed=${last.key}"
                    ReminderDebugLog.append(context, log)
                    Log.i(TAG, log)
                    return DeleteResult(deleted = true, removedEntries = listOf(last), count = n, log = log)
                }
            }

            val querySlug = slugifyKey(cleanQuery)
            val queryLower = cleanQuery.lowercase(Locale.ROOT)
                .replace("color", "colour")
                .replace("favorite", "favourite")
            val queryTokens = tokenizeForMatch(cleanQuery)

            // 1. Exact canonical key match.
            val exact = map[querySlug]
            if (exact != null) {
                map.remove(exact.key)
                writeMapLocked(context, map)
                val n = map.size
                val log = "memory:delete count=$n removed=${exact.key}"
                ReminderDebugLog.append(context, log)
                Log.i(TAG, log)
                return DeleteResult(deleted = true, removedEntries = listOf(exact), count = n, log = log)
            }

            // 2. Exact label or raw or value match (normalized).
            val exactTextHits = map.values.filter { entry ->
                val lbl = entry.label.lowercase(Locale.ROOT).replace("color", "colour").replace("favorite", "favourite")
                val raw = entry.raw.lowercase(Locale.ROOT).replace("color", "colour").replace("favorite", "favourite")
                val valL = entry.value.lowercase(Locale.ROOT)
                lbl == queryLower || raw == queryLower || valL == queryLower ||
                    entry.key == querySlug ||
                    (queryLower.length >= 3 && (lbl.contains(queryLower) || raw.contains(queryLower)))
            }
            if (exactTextHits.size == 1) {
                val hit = exactTextHits.first()
                map.remove(hit.key)
                writeMapLocked(context, map)
                val n = map.size
                val log = "memory:delete count=$n removed=${hit.key}"
                ReminderDebugLog.append(context, log)
                Log.i(TAG, log)
                return DeleteResult(deleted = true, removedEntries = listOf(hit), count = n, log = log)
            }

            // 3. Token overlap match (all query tokens appear in key+label+value+raw).
            val tokenHits = if (queryTokens.isNotEmpty()) {
                map.values.filter { entry ->
                    val entryTokens = tokenizeForMatch("${entry.key.replace('_', ' ')} ${entry.label} ${entry.value} ${entry.raw}")
                    queryTokens.all { it in entryTokens }
                }
            } else emptyList()

            val hits = when {
                tokenHits.isNotEmpty() -> tokenHits
                exactTextHits.isNotEmpty() -> exactTextHits
                else -> emptyList()
            }

            if (hits.isEmpty()) {
                val n = map.size
                val log = "memory:delete count=$n matched=0 query=\"$cleanQuery\""
                ReminderDebugLog.append(context, log)
                Log.i(TAG, log)
                return DeleteResult(deleted = false, count = n, log = log)
            }
            if (hits.size > 1) {
                val n = map.size
                val log = "memory:delete count=$n matched=${hits.size} ambiguous=true"
                ReminderDebugLog.append(context, log)
                Log.i(TAG, log)
                return DeleteResult(deleted = false, removedEntries = hits, ambiguous = true, count = n, log = log)
            }
            val hit = hits.first()
            map.remove(hit.key)
            writeMapLocked(context, map)
            val n = map.size
            val log = "memory:delete count=$n removed=${hit.key}"
            ReminderDebugLog.append(context, log)
            Log.i(TAG, log)
            return DeleteResult(deleted = true, removedEntries = listOf(hit), count = n, log = log)
        }
    }

    fun deleteAll(context: Context): Int {
        synchronized(lock) {
            val prev = readMapLocked(context).size
            writeMapLocked(context, LinkedHashMap())
            val log = "memory:delete count=0 removed=all prev=$prev"
            ReminderDebugLog.append(context, log)
            Log.i(TAG, log)
            return prev
        }
    }

    /** Formats persistent long-term memory facts for injection into the LLM system prompt every turn. */
    fun formatForSystemPrompt(context: Context): String {
        val items = listFacts(context)
        if (items.isEmpty()) {
            return "Long-term user memory is currently empty. If the user asks about personal facts that are not in this conversation (such as their name, favourite colour, birthday, or family members' names), say you do not know and do not guess."
        }
        val lines = items.joinToString("; ") { "${it.label}: ${it.value}" }
        return "Long-term user memory (saved across chats and app restarts; use these facts to answer questions about the user. If a personal fact is NOT listed here, say you do not know and do not guess): $lines."
    }

    fun itemsJson(context: Context): JSONArray {
        val arr = JSONArray()
        for (entry in listFacts(context)) {
            arr.put(
                JSONObject().apply {
                    put("key", entry.key)
                    put("label", entry.label)
                    put("value", entry.value)
                    put("raw", entry.raw)
                    put("updatedAt", entry.updatedAt)
                }
            )
        }
        return arr
    }
}
