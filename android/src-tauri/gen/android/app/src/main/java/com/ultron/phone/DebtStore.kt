package com.ultron.phone

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.text.Normalizer
import java.util.Locale
import java.util.UUID

/**
 * Persistent local Kadam (debt) tracker backed by its own SharedPreferences table ("ultron_debts").
 * Included in AppBackup export/import & auto-backups. Strictly separate from expenses, income, and account balance.
 *
 * Schema per debt row:
 *   id, person, direction ("kodukkanund" | "tharanund"), amount, remaining, note, created_at, settled_at
 */
object DebtStore {
    private const val TAG = "DebtStore"
    const val PREFS_NAME = "ultron_debts"
    private const val KEY_DEBTS = "debts"
    private const val KEY_PENDING_KADAM = "pending_kadam"
    private const val PENDING_TTL_MS = 5 * 60_000L

    const val DIR_KODUKKANUND = "kodukkanund" // I owe them
    const val DIR_THARANUND = "tharanund"     // They owe me

    private val lock = Any()

    data class DebtItem(
        val id: String,
        val person: String,
        val direction: String,
        val amount: Double,
        val remaining: Double,
        val note: String,
        val createdAt: Long,
        val settledAt: Long? = null,
    ) {
        val isSettled: Boolean get() = settledAt != null || remaining <= 0.001
    }

    data class PendingKadam(
        val person: String,
        val amount: Double,
        val note: String,
        val ts: Long,
    )

    sealed class KadamIntent {
        data class Add(val person: String, val amount: Double, val direction: String, val note: String) : KadamIntent()
        data class AskDirection(val person: String, val amount: Double, val note: String) : KadamIntent()
        data class ResolvePendingDirection(val direction: String) : KadamIntent()
        data class CancelPending(val dummy: Boolean = true) : KadamIntent()
        data class SettleAll(val person: String, val amount: Double? = null) : KadamIntent()
        data class PartialPayment(val person: String, val amount: Double, val direction: String) : KadamIntent()
        data class QueryPerson(val person: String) : KadamIntent()
        object QueryAll : KadamIntent()
    }

    data class PaymentResult(
        val person: String,
        val direction: String,
        val paidAmount: Double,
        val remainingTotal: Double,
        val settledAll: Boolean,
        val matchedCount: Int,
    )

    data class SettleResult(
        val person: String,
        val settledCount: Int,
        val settledAmount: Double,
    )

    // ------------------------------------------------------------ regexes

    private val KADAM_WORD_RE = Regex(
        "\\b(?:kadam|kadham|debts?|loan|udhar|കടം)\\b|കടം|കടത്തി",
        RegexOption.IGNORE_CASE
    )
    private val KODUKKANUND_RE = Regex(
        "\\b(?:kodukkanund\\w*|kodukkanull\\w*|kodukkan|kodukanund\\w*|kodukan|kodukkaanund\\w*|i\\s+owe|owe\\s+him|owe\\s+her|owe\\s+them|payable)\\b|" +
            "കൊടുക്കാനുണ്ട്|കൊടുക്കാനുള്ള\\S*|കൊടുക്കാൻ\\s*ഉണ്ട്|കൊടുക്കാൻ",
        RegexOption.IGNORE_CASE
    )
    private val THARANUND_RE = Regex(
        "\\b(?:tharanund\\w*|tharanull\\w*|tharan|tharaanund\\w*|tharaan|kittanund\\w*|kittanull\\w*|kittaanund\\w*|owes\\s+me|receivable)\\b|" +
            "തരാനുണ്ട്|തരാനുള്ള\\S*|തരാൻ\\s*ഉണ്ട്|തരാൻ|കിട്ടാനുണ്ട്|കിട്ടാനുള്ള\\S*|കിട്ടാൻ\\s*ഉണ്ട്",
        RegexOption.IGNORE_CASE
    )
    private val SETTLE_CUE_RE = Regex(
        "\\b(?:theernn?u|theerth\\w*|theernn\\w*|settled|settle|paid\\s+off|clear(?:ed)?|closed|full\\s+paid)\\b|" +
            "തീർന്നു|തീർത്തു|തീർന്ന|സെറ്റിൽ|ക്ലിയർ|അടച്ചുതീർ",
        RegexOption.IGNORE_CASE
    )
    private val THANNU_VERB_RE = Regex(
        "\\b(?:thannu|thanu|thirich\\w*\\s*thannu|thirichu\\s*thannu|returned|paid\\s+me)\\b|" +
            "തന്നു|തിരിച്ചു\\s*തന്നു|തിരിച്ച\\s*തന്നു",
        RegexOption.IGNORE_CASE
    )
    private val KODUTHU_VERB_RE = Regex(
        "\\b(?:koduth\\w*|kodutth\\w*|thirich\\w*\\s*koduthu|thirichu\\s*koduthu)\\b|" +
            "കൊടുത്തു|കൊടുത്ത|തിരിച്ചു\\s*കൊടുത്തു",
        RegexOption.IGNORE_CASE
    )
    private val QUERY_CUE_RE = Regex(
        "\\?|\\b(?:ethra|ethraya|how\\s+much|list|show|parayu|para|check|undo|undu|und|summary|total)\\b|" +
            "എത്ര|ലിസ്റ്റ്|കാണിക്കൂ|പറയൂ|ഉണ്ടോ|ഉണ്ട്|ആകെ",
        RegexOption.IGNORE_CASE
    )
    private val CANCEL_RE = Regex(
        "^\\s*(?:cancel|no|nope|venda|vendaa|വേണ്ട|വേണ്ടാ|ക്യാൻസൽ)\\s*[.!?]*\\s*$",
        RegexOption.IGNORE_CASE
    )
    private val NON_KADAM_GUARD_RE = Regex(
        "\\b(?:reminder\\w*|alarm\\w*|timer\\w*|battery|percent|trailer|youtube|spotify|news|weather|briefing|account\\s+balance|balance\\s+note)\\b|" +
            "റിമൈൻഡ|അലാം|അലാറം|ടൈമർ|ബാറ്ററി|അക്കൗണ്ട്\\s*ബാലൻസ്",
        RegexOption.IGNORE_CASE
    )
    private val AMOUNT_RE = Regex("(?<!\\d)(\\d{1,7}(?:\\.\\d{1,2})?)(?!\\d)")

    private val FILLER_TOKENS_EN = setOf(
        "kadam", "kadham", "debt", "debts", "loan", "udhar",
        "kodukkanund", "kodukkanundu", "kodukkanullathu", "kodukkan", "kodukanund", "kodukan", "kodukkaanund", "kodukkaan",
        "tharanund", "tharanundu", "tharanullathu", "tharan", "tharaanund", "tharaan",
        "kittanund", "kittanundu", "kittanullathu", "kittan", "kittaanund",
        "enikku", "enikk", "eniku", "ente", "njan", "my", "me", "i", "owe", "owes", "to", "from", "for",
        "roopa", "roopaykku", "roopayaayi", "ropa", "rupa", "rupee", "rupees", "rs", "inr",
        "theernnu", "theernu", "theerthu", "settle", "settled", "clear", "cleared", "cheyyu", "chey", "cheythu", "cheyyanam", "all", "ellam", "full",
        "thannu", "thanu", "koduthu", "kodutthu", "koduth", "thirichu", "thirich",
        "ethra", "ethraya", "list", "show", "parayu", "para", "check", "undo", "undu", "und", "summary", "total", "how", "much",
        "ippo", "ippol", "innu", "inn", "innathe", "today", "aanu", "aane", "aayi", "note", "add", "save", "please", "pls",
        "baakki", "bakki", "baki", "nu", "inu", "inte", "nte", "il", "ninnu", "oru", "one",
    )

    private val FILLER_TOKENS_ML = setOf(
        "കടം", "കടത്തിന്", "കടത്തി", "കൊടുക്കാനുണ്ട്", "കൊടുക്കാനുള്ളത്", "കൊടുക്കാനുള്ള", "കൊടുക്കാൻ",
        "തരാനുണ്ട്", "തരാനുള്ളത്", "തരാനുള്ള", "തരാൻ", "കിട്ടാനുണ്ട്", "കിട്ടാനുള്ളത്", "കിട്ടാൻ",
        "എനിക്ക്", "എനിക്കു", "എന്റെ", "എൻ്റെ", "ഞാൻ", "രൂപ", "രൂപയ്ക്ക്", "രൂപയ്ക്കു", "രൂപക്ക്", "രൂപയായി",
        "തീർന്നു", "തീർത്തു", "തീർന്ന", "സെറ്റിൽ", "ക്ലിയർ", "ചെയ്യൂ", "ചെയ്യ്", "ചെയ്", "ചെയ്തു", "എല്ലാം",
        "തന്നു", "കൊടുത്തു", "കൊടുത്ത", "തിരിച്ചു", "തിരിച്ച",
        "എത്ര", "ലിസ്റ്റ്", "കാണിക്കൂ", "പറയൂ", "ഉണ്ടോ", "ഉണ്ട്", "ആകെ",
        "ഇപ്പോൾ", "ഇപ്പോ", "ഇന്ന്", "ഇന്നത്തെ", "ആണ്", "ആയി", "നോട്ട്", "ആഡ്", "സേവ്", "ബാക്കി", "നിന്ന്", "ഒരു",
    )

    // ------------------------------------------------------------ normalization

    private fun normalize(raw: String): String =
        Normalizer.normalize(raw, Normalizer.Form.NFC)
            .replace("\u0d28\u0d4d\u200d", "\u0d7b")
            .replace("\u0d30\u0d4d\u200d", "\u0d7c")
            .replace("\u0d23\u0d4d\u200d", "\u0d7a")
            .replace("\u0d32\u0d4d\u200d", "\u0d7d")
            .replace("\u0d33\u0d4d\u200d", "\u0d7e")
            .replace(Regex("[\\u200c\\u200d]"), "")
            .replace(Regex("\\s+"), " ")
            .trim()

    /**
     * Strips Malayalam/Manglish dative & genitive suffixes from a person name token.
     * Examples: "Rahul-inu" -> "Rahul", "Rahul-inte" -> "Rahul", "Rahulinu" -> "Rahul",
     *           "രാഹുലിന്" -> "രാഹുൽ", "രാഹുലിന്റെ" -> "രാഹുൽ", "അരുണിന്" -> "അരുൺ".
     */
    fun cleanPersonToken(rawToken: String): String {
        var tok = normalize(rawToken)
            .trim(',', '.', '!', '?', ';', ':', '"', '\'', '(', ')', '[', ']', '-', '–', '—')
        if (tok.isEmpty()) return ""

        // Hyphenated Latin/Manglish suffixes: "Rahul-inu", "Rahul-inte", "Manu-nu", "Arun-il"
        val hyphenParts = tok.split(Regex("[-‐‑‒–—]"))
        if (hyphenParts.size >= 2) {
            val tail = hyphenParts.last().lowercase(Locale.ROOT)
            if (tail in setOf("inu", "nu", "nnu", "inte", "nte", "il", "od", "odu", "ku", "kku", "ന്", "നു", "ന്റെ", "ൻ്റെ", "ിൽ")) {
                tok = hyphenParts.dropLast(1).joinToString(" ").trim()
            }
        }

        // Unhyphenated Latin suffixes (only if stem stays >= 3 chars so short names like "Anu"/"Manu" stay intact).
        val lower = tok.lowercase(Locale.ROOT)
        for (suf in listOf("inte", "inu", "nte", "nnu")) {
            if (lower.endsWith(suf) && tok.length - suf.length >= 3) {
                tok = tok.dropLast(suf.length)
                break
            }
        }

        // Malayalam genitive/dative suffixes.
        val mlChilluRules = listOf(
            "ലിന്റെ" to "ൽ", "ലിന്" to "ൽ", "ലിനു" to "ൽ",
            "ണിന്റെ" to "ൺ", "ണിന്" to "ൺ", "ണിനു" to "ൺ",
            "നിന്റെ" to "ൻ", "നിന്" to "ൻ", "നിനു" to "ൻ",
            "റിന്റെ" to "ർ", "റിന്" to "ർ", "റിനു" to "ർ",
            "ളിന്റെ" to "ൾ", "ളിന്" to "ൾ", "ളിനു" to "ൾ",
        )
        var matchedMl = false
        for ((suf, rep) in mlChilluRules) {
            if (tok.endsWith(suf) && tok.length > suf.length) {
                tok = tok.dropLast(suf.length) + rep
                matchedMl = true
                break
            }
        }
        if (!matchedMl) {
            for (suf in listOf("ിന്റെ", "ിൻ്റെ", "ന്റെ", "ൻ്റെ", "ിന്", "ിനു", "ന്", "നു", "യുടെ", "യ്ക്ക്", "ക്ക്")) {
                if (tok.endsWith(suf) && tok.length > suf.length + 1) {
                    tok = tok.dropLast(suf.length)
                    break
                }
            }
        }

        tok = tok.trim()
        if (tok.isEmpty()) return ""
        // Capitalize pure-ASCII Latin names nicely ("rahul" -> "Rahul").
        return if (tok.all { it.code < 128 }) {
            tok.split(Regex("\\s+")).joinToString(" ") { w ->
                if (w.isEmpty()) w else w.replaceFirstChar { it.uppercaseChar() }
            }
        } else {
            tok
        }
    }

    fun personKey(person: String): String =
        cleanPersonToken(person)
            .lowercase(Locale.ROOT)
            .replace(Regex("[^\\p{L}\\p{M}\\p{N}]+"), "")

    fun formatAmount(amount: Double): String = ExpenseStore.formatAmount(amount)

    /** Extracts a clean person name from a Kadam phrase by stripping numbers, currency, verbs, and filler. */
    private fun extractPerson(raw: String): String {
        val norm = normalize(raw)
            .replace('₹', ' ')
            .replace(Regex("\\d+(?:\\.\\d{1,2})?"), " ")
            .replace(Regex("[,!?;:\"'()\\[\\]{}_/\\\\]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (norm.isEmpty()) return ""
        val parts = norm.split(" ")
        val kept = mutableListOf<String>()
        for (p in parts) {
            val cleaned = cleanPersonToken(p)
            val low = cleaned.lowercase(Locale.ROOT)
            val rawLow = p.lowercase(Locale.ROOT).trim(',', '.', '!', '?', '-')
            if (cleaned.isEmpty()) continue
            if (low in FILLER_TOKENS_EN || rawLow in FILLER_TOKENS_EN) continue
            if (cleaned in FILLER_TOKENS_ML || p in FILLER_TOKENS_ML) continue
            // Reject stray single-char tokens.
            if (cleaned.length < 2) continue
            // Reject generic expense words accidentally left over.
            if (low in setOf("petrol", "chaya", "tea", "cigarette", "food", "biriyani", "auto", "bus", "recharge", "tip", "salary", "order", "collection", "balance", "account")) continue
            kept.add(cleaned)
        }
        return kept.take(3).joinToString(" ").trim()
    }

    private fun extractAmount(raw: String): Double? {
        val norm = normalize(raw).replace('₹', ' ')
        val m = AMOUNT_RE.find(norm) ?: return null
        val v = m.groupValues[1].toDoubleOrNull() ?: return null
        if (!v.isFinite() || v <= 0.0 || v > 100_000_000.0) return null
        return Math.round(v * 100.0) / 100.0
    }

    // ------------------------------------------------------------ persistence

    private fun readAllRaw(context: Context): MutableList<DebtItem> {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_DEBTS, "[]") ?: "[]"
        val arr = try { JSONArray(raw) } catch (_: Exception) { JSONArray() }
        val out = mutableListOf<DebtItem>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id", "").ifEmpty { UUID.randomUUID().toString().take(8) }
            val person = o.optString("person", "").trim()
            if (person.isEmpty()) continue
            val dir = if (o.optString("direction", DIR_KODUKKANUND).equals(DIR_THARANUND, ignoreCase = true)) {
                DIR_THARANUND
            } else {
                DIR_KODUKKANUND
            }
            val amount = o.optDouble("amount", 0.0).coerceAtLeast(0.0)
            val remaining = o.optDouble("remaining", amount).coerceAtLeast(0.0)
            val note = o.optString("note", "")
            val createdAt = o.optLong("created_at", System.currentTimeMillis())
            val settledAt: Long? = if (o.has("settled_at") && !o.isNull("settled_at")) {
                o.optLong("settled_at", 0L).takeIf { it > 0L }
            } else null
            out.add(DebtItem(id, person, dir, amount, remaining, note, createdAt, settledAt))
        }
        return out
    }

    private fun writeAllRaw(context: Context, items: List<DebtItem>) {
        val arr = JSONArray()
        for (d in items.sortedWith(compareBy<DebtItem> { it.isSettled }.thenByDescending { it.createdAt })) {
            val o = JSONObject()
                .put("id", d.id)
                .put("person", d.person)
                .put("direction", d.direction)
                .put("amount", d.amount)
                .put("remaining", d.remaining)
                .put("note", d.note)
                .put("created_at", d.createdAt)
            if (d.settledAt == null) o.put("settled_at", JSONObject.NULL) else o.put("settled_at", d.settledAt)
            arr.put(o)
        }
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_DEBTS, arr.toString())
            .commit()
    }

    fun savePending(context: Context, person: String, amount: Double, note: String) {
        val obj = JSONObject()
            .put("person", person)
            .put("amount", amount)
            .put("note", note)
            .put("ts", System.currentTimeMillis())
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_PENDING_KADAM, obj.toString())
            .commit()
    }

    fun getPending(context: Context): PendingKadam? {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_PENDING_KADAM, null) ?: return null
        return try {
            val o = JSONObject(raw)
            val ts = o.optLong("ts", 0L)
            if (System.currentTimeMillis() - ts > PENDING_TTL_MS) {
                clearPending(context)
                return null
            }
            val person = o.optString("person", "").trim()
            val amount = o.optDouble("amount", 0.0)
            if (person.isEmpty() || amount <= 0.0) {
                clearPending(context)
                return null
            }
            PendingKadam(person, amount, o.optString("note", ""), ts)
        } catch (_: Exception) {
            clearPending(context)
            null
        }
    }

    fun clearPending(context: Context) {
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_PENDING_KADAM)
            .commit()
    }

    fun listAll(context: Context): List<DebtItem> = synchronized(lock) { readAllRaw(context) }

    fun hasOpenDebtForPerson(context: Context, person: String, direction: String? = null): Boolean {
        val key = personKey(person)
        if (key.isEmpty()) return false
        return synchronized(lock) {
            readAllRaw(context).any {
                !it.isSettled &&
                    personKey(it.person) == key &&
                    (direction == null || it.direction == direction)
            }
        }
    }

    fun add(
        context: Context,
        person: String,
        direction: String,
        amount: Double,
        note: String = "",
    ): DebtItem {
        synchronized(lock) {
            val items = readAllRaw(context)
            val cleanPerson = cleanPersonToken(person).ifEmpty { person.trim() }
            val dir = if (direction == DIR_THARANUND) DIR_THARANUND else DIR_KODUKKANUND
            val cleanAmt = Math.round(amount.coerceAtLeast(0.0) * 100.0) / 100.0
            val item = DebtItem(
                id = UUID.randomUUID().toString().take(8),
                person = cleanPerson,
                direction = dir,
                amount = cleanAmt,
                remaining = cleanAmt,
                note = note.trim().take(120),
                createdAt = System.currentTimeMillis(),
                settledAt = null,
            )
            items.add(item)
            writeAllRaw(context, items)
            val log = "kadam:add id=${item.id} person=${item.person} dir=${item.direction} amount=${formatAmount(item.amount)}"
            Log.i(TAG, log)
            LocalActivityLog.append(context, "kadam_add", log)
            ReminderDebugLog.append(context, log)
            return item
        }
    }

    fun update(
        context: Context,
        id: String,
        person: String? = null,
        direction: String? = null,
        amount: Double? = null,
        remaining: Double? = null,
        note: String? = null,
        settled: Boolean? = null,
    ): Boolean {
        synchronized(lock) {
            val items = readAllRaw(context)
            val idx = items.indexOfFirst { it.id == id }
            if (idx < 0) return false
            val old = items[idx]
            val nextPerson = person?.let { cleanPersonToken(it) }?.takeIf { it.isNotEmpty() } ?: old.person
            val nextDir = when (direction?.trim()?.lowercase(Locale.ROOT)) {
                DIR_THARANUND -> DIR_THARANUND
                DIR_KODUKKANUND -> DIR_KODUKKANUND
                else -> old.direction
            }
            val nextAmt = if (amount != null && amount.isFinite() && amount > 0.0) Math.round(amount * 100.0) / 100.0 else old.amount
            var nextRem = if (remaining != null && remaining.isFinite() && remaining >= 0.0) Math.round(remaining * 100.0) / 100.0 else old.remaining
            val nextNote = note?.trim()?.take(120) ?: old.note
            val now = System.currentTimeMillis()
            val nextSettledAt: Long? = when {
                settled == true -> { nextRem = 0.0; old.settledAt ?: now }
                settled == false -> { if (nextRem <= 0.0) nextRem = nextAmt; null }
                nextRem <= 0.001 -> { nextRem = 0.0; old.settledAt ?: now }
                else -> null
            }
            items[idx] = old.copy(
                person = nextPerson,
                direction = nextDir,
                amount = nextAmt,
                remaining = nextRem,
                note = nextNote,
                settledAt = nextSettledAt,
            )
            writeAllRaw(context, items)
            Log.i(TAG, "kadam:update id=$id person=$nextPerson rem=${formatAmount(nextRem)} settled=${nextSettledAt != null}")
            LocalActivityLog.append(context, "kadam_update", "id=$id person=$nextPerson rem=${formatAmount(nextRem)}")
            return true
        }
    }

    fun delete(context: Context, id: String): Boolean {
        synchronized(lock) {
            val items = readAllRaw(context)
            val kept = items.filterNot { it.id == id }
            if (kept.size == items.size) return false
            writeAllRaw(context, kept)
            Log.i(TAG, "kadam:delete id=$id")
            LocalActivityLog.append(context, "kadam_delete", "id=$id")
            return true
        }
    }

    fun settleById(context: Context, id: String): Boolean =
        update(context, id = id, remaining = 0.0, settled = true)

    fun settlePerson(context: Context, person: String): SettleResult {
        val key = personKey(person)
        synchronized(lock) {
            val items = readAllRaw(context)
            val now = System.currentTimeMillis()
            var count = 0
            var total = 0.0
            var displayName = cleanPersonToken(person).ifEmpty { person.trim() }
            for (i in items.indices) {
                val d = items[i]
                if (!d.isSettled && personKey(d.person) == key) {
                    displayName = d.person
                    total += d.remaining
                    count += 1
                    items[i] = d.copy(remaining = 0.0, settledAt = now)
                }
            }
            if (count > 0) writeAllRaw(context, items)
            val log = "kadam:settle_all person=$displayName count=$count settledAmt=${formatAmount(total)}"
            Log.i(TAG, log)
            LocalActivityLog.append(context, "kadam_settle", log)
            ReminderDebugLog.append(context, log)
            return SettleResult(displayName, count, Math.round(total * 100.0) / 100.0)
        }
    }

    fun applyPayment(context: Context, person: String, amount: Double, direction: String): PaymentResult {
        val key = personKey(person)
        synchronized(lock) {
            val items = readAllRaw(context)
            val now = System.currentTimeMillis()
            val matchingIndices = items.indices
                .filter { !items[it].isSettled && personKey(items[it].person) == key && items[it].direction == direction }
                .sortedBy { items[it].createdAt }
            if (matchingIndices.isEmpty()) {
                return PaymentResult(person, direction, 0.0, 0.0, settledAll = false, matchedCount = 0)
            }
            var toApply = Math.round(amount.coerceAtLeast(0.0) * 100.0) / 100.0
            var actuallyApplied = 0.0
            val displayName = items[matchingIndices.first()].person
            for (idx in matchingIndices) {
                if (toApply <= 0.001) break
                val d = items[idx]
                val deduct = minOf(d.remaining, toApply)
                val nextRem = Math.round((d.remaining - deduct).coerceAtLeast(0.0) * 100.0) / 100.0
                val settledAt = if (nextRem <= 0.001) now else null
                items[idx] = d.copy(remaining = if (settledAt != null) 0.0 else nextRem, settledAt = settledAt)
                toApply = Math.round((toApply - deduct).coerceAtLeast(0.0) * 100.0) / 100.0
                actuallyApplied += deduct
            }
            writeAllRaw(context, items)
            val remTotal = Math.round(
                items.filter { !it.isSettled && personKey(it.person) == key && it.direction == direction }
                    .sumOf { it.remaining } * 100.0
            ) / 100.0
            val settledAll = remTotal <= 0.001
            val log = "kadam:payment person=$displayName dir=$direction paid=${formatAmount(actuallyApplied)} rem=${formatAmount(remTotal)} settledAll=$settledAll"
            Log.i(TAG, log)
            LocalActivityLog.append(context, "kadam_payment", log)
            ReminderDebugLog.append(context, log)
            return PaymentResult(displayName, direction, Math.round(actuallyApplied * 100.0) / 100.0, remTotal, settledAll, matchingIndices.size)
        }
    }

    fun summaryJson(context: Context): JSONObject {
        synchronized(lock) {
            val all = readAllRaw(context)
            val active = all.filter { !it.isSettled }
            val totalKodukkanund = Math.round(active.filter { it.direction == DIR_KODUKKANUND }.sumOf { it.remaining } * 100.0) / 100.0
            val totalTharanund = Math.round(active.filter { it.direction == DIR_THARANUND }.sumOf { it.remaining } * 100.0) / 100.0
            val net = Math.round((totalTharanund - totalKodukkanund) * 100.0) / 100.0
            val arr = JSONArray()
            for (d in all.sortedWith(compareBy<DebtItem> { it.isSettled }.thenByDescending { it.createdAt })) {
                val o = JSONObject()
                    .put("id", d.id)
                    .put("person", d.person)
                    .put("direction", d.direction)
                    .put("amount", d.amount)
                    .put("remaining", d.remaining)
                    .put("note", d.note)
                    .put("created_at", d.createdAt)
                    .put("settled", d.isSettled)
                if (d.settledAt == null) o.put("settled_at", JSONObject.NULL) else o.put("settled_at", d.settledAt)
                arr.put(o)
            }
            return JSONObject()
                .put("debts", arr)
                .put("totalKodukkanund", totalKodukkanund)
                .put("totalTharanund", totalTharanund)
                .put("net", net)
                .put("activeCount", active.size)
                .put("settledCount", all.size - active.size)
        }
    }

    // ------------------------------------------------------------ parser

    fun parseIntent(context: Context, raw: String, matchText: String = raw): KadamIntent? {
        val text = normalize(raw)
        if (text.isEmpty() || text.length > 200) return null
        if (NON_KADAM_GUARD_RE.containsMatchIn(text)) return null

        // 0. Check pending direction answer for ambiguous "kadam 200 Rahul"
        val pending = getPending(context)
        if (pending != null) {
            if (CANCEL_RE.matches(text)) return KadamIntent.CancelPending()
            val hasKod = KODUKKANUND_RE.containsMatchIn(text) || KODUKKANUND_RE.containsMatchIn(matchText)
            val hasTha = THARANUND_RE.containsMatchIn(text) || THARANUND_RE.containsMatchIn(matchText)
            if (hasKod && !hasTha && text.split(Regex("\\s+")).size <= 3) {
                return KadamIntent.ResolvePendingDirection(DIR_KODUKKANUND)
            }
            if (hasTha && !hasKod && text.split(Regex("\\s+")).size <= 3) {
                return KadamIntent.ResolvePendingDirection(DIR_THARANUND)
            }
        }

        val hasKadam = KADAM_WORD_RE.containsMatchIn(text) || KADAM_WORD_RE.containsMatchIn(matchText)
        val hasKodukkan = KODUKKANUND_RE.containsMatchIn(text) || KODUKKANUND_RE.containsMatchIn(matchText)
        val hasTharan = THARANUND_RE.containsMatchIn(text) || THARANUND_RE.containsMatchIn(matchText)
        val hasSettle = SETTLE_CUE_RE.containsMatchIn(text) || SETTLE_CUE_RE.containsMatchIn(matchText)
        val hasThannu = THANNU_VERB_RE.containsMatchIn(text) || THANNU_VERB_RE.containsMatchIn(matchText)
        val hasKoduthu = KODUTHU_VERB_RE.containsMatchIn(text) || KODUTHU_VERB_RE.containsMatchIn(matchText)
        val hasQuery = text.endsWith("?") || QUERY_CUE_RE.containsMatchIn(text) || QUERY_CUE_RE.containsMatchIn(matchText)
        val amount = extractAmount(text)
        val person = extractPerson(text)

        // 1. SETTLE ("Rahul-inu 200 koduthu, kadam theernnu", "Rahul-inte kadam theernnu")
        if (hasSettle && (hasKadam || (person.isNotEmpty() && hasOpenDebtForPerson(context, person)))) {
            if (person.isNotEmpty()) {
                return KadamIntent.SettleAll(person, amount)
            }
        }

        // 2. PARTIAL / PAYMENT RECEIVED ("Arun 100 thannu", "Rahul 100 thannu")
        //    Triggers only when an open tharanund debt exists for that person!
        if (hasThannu && amount != null && person.isNotEmpty() && !hasKodukkan && !hasTharan) {
            if (hasOpenDebtForPerson(context, person, DIR_THARANUND)) {
                return KadamIntent.PartialPayment(person, amount, DIR_THARANUND)
            }
        }

        // 3. PARTIAL / PAYMENT GIVEN ("Rahul-inu 100 koduthu" without "kadam theernnu")
        //    Triggers only when an open kodukkanund debt exists for that person (so "800 koduthu" stays an expense!).
        if (hasKoduthu && amount != null && person.isNotEmpty() && !hasSettle && !hasKodukkan && !hasTharan) {
            if (hasOpenDebtForPerson(context, person, DIR_KODUKKANUND)) {
                return KadamIntent.PartialPayment(person, amount, DIR_KODUKKANUND)
            }
        }

        // 4. QUERY ("kadam ethra", "Rahul-inte kadam ethra", "Arun ethra tharanund", "Rahul-inu ethra kodukkanund")
        if (hasQuery && amount == null && (hasKadam || hasKodukkan || hasTharan)) {
            return if (person.isNotEmpty()) KadamIntent.QueryPerson(person) else KadamIntent.QueryAll
        }
        // Bare "kadam" or "debts"
        if (hasKadam && amount == null && !hasSettle && !hasKodukkan && !hasTharan && person.isEmpty()) {
            return KadamIntent.QueryAll
        }

        // 5. ADD with explicit direction ("Rahul-inu 200 kodukkanund", "Arun enikku 500 tharanund")
        if (amount != null && (hasKodukkan || hasTharan) && person.isNotEmpty()) {
            val dir = if (hasTharan && !hasKodukkan) DIR_THARANUND else DIR_KODUKKANUND
            return KadamIntent.Add(person, amount, dir, "")
        }

        // 6. ADD ambiguous ("kadam 200 Rahul" -> ask "Kodukkanundo tharanundo?")
        if (hasKadam && amount != null && person.isNotEmpty() && !hasKodukkan && !hasTharan && !hasSettle && !hasThannu && !hasKoduthu) {
            return KadamIntent.AskDirection(person, amount, "")
        }

        return null
    }

    // ------------------------------------------------------------ spoken replies

    fun spokenAdded(item: DebtItem, useMl: Boolean): String {
        val amt = formatAmount(item.amount)
        return if (item.direction == DIR_KODUKKANUND) {
            if (useMl) "നോട്ട് ചെയ്തു: ${item.person}-ന് $amt രൂപ കൊടുക്കാനുണ്ട്."
            else "Note cheythu: ${item.person}-inu $amt kodukkanund."
        } else {
            if (useMl) "നോട്ട് ചെയ്തു: ${item.person} എനിക്ക് $amt രൂപ തരാനുണ്ട്."
            else "Note cheythu: ${item.person} enikku $amt tharanund."
        }
    }

    fun spokenAskDirection(useMl: Boolean): String =
        if (useMl) "കൊടുക്കാനുണ്ടോ തരാനുണ്ടോ?" else "Kodukkanundo tharanundo?"

    fun spokenSettled(res: SettleResult, useMl: Boolean): String {
        if (res.settledCount == 0) {
            return if (useMl) "${res.person}-ന്റെ കടം ഒന്നുമില്ല." else "${res.person}-inte kadam onnumilla."
        }
        val amt = formatAmount(res.settledAmount)
        return if (useMl) "${res.person}-ന്റെ കടം തീർന്നു ($amt രൂപ settled)."
        else "${res.person}-inte kadam theernnu ($amt settled)."
    }

    fun spokenPayment(res: PaymentResult, useMl: Boolean): String {
        if (res.matchedCount == 0) {
            return if (useMl) "${res.person}-ന്റെ കടം ഒന്നുമില്ല." else "${res.person}-inte kadam onnumilla."
        }
        if (res.settledAll) {
            return if (useMl) "${res.person}-ന്റെ കടം തീർന്നു (settled)."
            else "${res.person}-inte kadam theernnu (settled)."
        }
        val rem = formatAmount(res.remainingTotal)
        return if (res.direction == DIR_THARANUND) {
            if (useMl) "${res.person} തരാനുള്ളത് ഇപ്പോൾ $rem ബാക്കി."
            else "${res.person} tharanullathu ippo $rem baakki."
        } else {
            if (useMl) "${res.person}-ന് കൊടുക്കാനുള്ളത് ഇപ്പോൾ $rem ബാക്കി."
            else "${res.person}-inu kodukkanullathu ippo $rem baakki."
        }
    }

    fun spokenQueryAll(context: Context, useMl: Boolean): String {
        val active = listAll(context).filter { !it.isSettled }
        if (active.isEmpty()) {
            return if (useMl) "കടം ഒന്നുമില്ല." else "Kadam onnumilla."
        }
        val kodMap = linkedMapOf<String, Double>()
        val thaMap = linkedMapOf<String, Double>()
        for (d in active) {
            val map = if (d.direction == DIR_KODUKKANUND) kodMap else thaMap
            map[d.person] = (map[d.person] ?: 0.0) + d.remaining
        }
        val totalKod = kodMap.values.sum()
        val totalTha = thaMap.values.sum()
        val net = Math.round((totalTha - totalKod) * 100.0) / 100.0

        val parts = mutableListOf<String>()
        if (kodMap.isNotEmpty()) {
            val s = kodMap.entries.joinToString(", ") { "${it.key} ${formatAmount(it.value)}" }
            parts.add(if (useMl) "കൊടുക്കാനുള്ളത്: $s." else "Kodukkanullathu: $s.")
        }
        if (thaMap.isNotEmpty()) {
            val s = thaMap.entries.joinToString(", ") { "${it.key} ${formatAmount(it.value)}" }
            parts.add(if (useMl) "തരാനുള്ളത്: $s." else "Tharanullathu: $s.")
        }
        val netStr = when {
            net > 0.001 -> if (useMl) "Net: +${formatAmount(net)} തരാനുണ്ട്." else "Net: +${formatAmount(net)} tharanund."
            net < -0.001 -> if (useMl) "Net: -${formatAmount(-net)} കൊടുക്കാനുണ്ട്." else "Net: -${formatAmount(-net)} kodukkanund."
            else -> "Net: 0."
        }
        parts.add(netStr)
        return parts.joinToString(" ")
    }

    fun spokenQueryPerson(context: Context, person: String, useMl: Boolean): String {
        val key = personKey(person)
        val active = listAll(context).filter { !it.isSettled && personKey(it.person) == key }
        val disp = active.firstOrNull()?.person ?: cleanPersonToken(person).ifEmpty { person }
        if (active.isEmpty()) {
            return if (useMl) "$disp-ന്റെ കടം ഒന്നുമില്ല." else "$disp-inte kadam onnumilla."
        }
        val kod = active.filter { it.direction == DIR_KODUKKANUND }.sumOf { it.remaining }
        val tha = active.filter { it.direction == DIR_THARANUND }.sumOf { it.remaining }
        val parts = mutableListOf<String>()
        if (kod > 0.001) {
            parts.add(if (useMl) "$disp-ന് കൊടുക്കാനുള്ളത്: ${formatAmount(kod)}." else "$disp-inu kodukkanullathu: ${formatAmount(kod)}.")
        }
        if (tha > 0.001) {
            parts.add(if (useMl) "$disp തരാനുള്ളത്: ${formatAmount(tha)}." else "$disp tharanullathu: ${formatAmount(tha)}.")
        }
        return parts.joinToString(" ")
    }
}
