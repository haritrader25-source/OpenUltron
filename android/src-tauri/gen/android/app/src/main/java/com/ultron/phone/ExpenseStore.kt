package com.ultron.phone

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * Persistent local Expense Tracker backed by SharedPreferences("ultron_expenses")
 * (included in Export/Import and daily/pre-update auto-backups).
 *
 * Supports deterministic Malayalam / Manglish / English parsing:
 * - "Petrolinu 300 poyi" -> ₹300, fuel
 * - "Chaya 20" -> ₹20, food
 * - "Ee maasam ethra chilavaayi" -> monthly total + category summary
 */
object ExpenseStore {
    private const val TAG = "ExpenseStore"
    const val PREFS_NAME = "ultron_expenses"
    private const val KEY_ITEMS = "items"
    private val lock = Any()

    data class ExpenseItem(
        val id: String,
        val amount: Double,
        val category: String,
        val date: String, // YYYY-MM-DD
        val note: String,
        val ts: Long,
    )

    private val CATEGORY_RULES: List<Pair<String, Regex>> = listOf(
        "fuel" to Regex("\\b(?:petrol\\w*|diesel\\w*|fuel|gas|ev\\s*charg\\w*)\\b|പെട്രോൾ|പെട്രോളി|ഡീസൽ|ഇന്ധനം", RegexOption.IGNORE_CASE),
        "food" to Regex("\\b(?:chaya|tea|coffee|kaapi|kappi|food|lunch|dinner|breakfast|biriyani|biryani|hotel|restaurant|snack\\w*|parotta|porotta|dosa|meals|oonu|shawarma|juice|water\\s*bottle)\\b|ചായ|കാപ്പി|ഭക്ഷണം|ഊണ്|ബിരിയാണി|ഹോട്ടൽ|ദോശ|പൊറോട്ട", RegexOption.IGNORE_CASE),
        "travel" to Regex("\\b(?:auto|bus|uber|ola|rapido|train|metro|taxi|cab|ticket|toll|parking|flight|travel|yathra|ksrtc)\\b|ഓട്ടോ|ബസ്|ട്രെയിൻ|മെട്രോ|ടാക്സി|ടിക്കറ്റ്|ടോൾ|യാത്ര", RegexOption.IGNORE_CASE),
        "bills" to Regex("\\b(?:bill|bills|recharge|rent|vaadaka|vadaka|current|electricity|kseb|wifi|broadband|internet|water\\s*bill|gas\\s*bill|emi|subscription)\\b|ബിൽ|റീചാർജ്|വാടക|കറന്റ്|വൈദ്യുതി|ഇന്റർനെറ്റ്", RegexOption.IGNORE_CASE),
        "shopping" to Regex("\\b(?:shop\\w*|buy|bought|medicine|medical|tablet|pharmacy|grocery|groceries|vegetables|pachakari|meat|chicken|fish|meen|milk|paal|amazon|flipkart|dress|shirt|shoe)\\b|മരുന്ന്|പച്ചക്കറി|മീൻ|പാൽ|ചിക്കൻ|സാധനം|കട", RegexOption.IGNORE_CASE),
    )

    private val MONTHLY_QUERY_RE = Regex(
        "\\b(?:ee\\s+maasam|e\\s+maasam|this\\s+month|monthly|month\\s+expense\\w*|expense\\s*(?:list|summary|total|report)?|total\\s*(?:expense|spent|chilavu)?|ethra\\s*(?:chilav\\w*|poyi|spent))\\b|" +
            "(?:ഈ\\s*മാസം|ആകെ\\s*ചിലവ്|ചിലവ്|ചെലവ്).*(?:എത്ര|ലിസ്റ്റ്|സമ്മറി|കണക്ക്|ആയി)",
        RegexOption.IGNORE_CASE
    )
    private val SPEND_VERB_RE = Regex(
        "\\b(?:poyi|poi|chilav\\w*|chelav\\w*|koduthu|spent|spend|paid|pay|expense|add\\s+expense|cost|rupees?|rs\\.?|inr)\\b|" +
            "പോയി|ചിലവ|ചെലവ|കൊടുത്തു|രൂപ|ചെലവ്|ചിലവ്",
        RegexOption.IGNORE_CASE
    )
    private val BLOCK_NON_EXPENSE_RE = Regex(
        "\\b(?:time|samayam|mani|manikku|alarm|reminder|ormippik\\w*|minute\\w*|minit\\w*|hour\\w*|second\\w*|call|phone|battery|percent|%|trailer|teaser|youtube|spotify|news|weather|briefing|good\\s+morning|degree)\\b|" +
            "സമയം|മണി|അലാം|റിമൈൻഡ|ഓർമ്മിപ്പ|മിനിറ്റ്|ബാറ്ററി|ട്രെയിലർ|യൂട്യൂബ്",
        RegexOption.IGNORE_CASE
    )

    private val AMOUNT_RE = Regex("(?:₹|rs\\.?|inr)?\\s*(\\d{1,7}(?:\\.\\d{1,2})?)\\s*(?:rupees?|rs\\.?|inr|/-|₹|രൂപ)?", RegexOption.IGNORE_CASE)

    fun todayStr(): String = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
    fun currentMonthStr(): String = SimpleDateFormat("yyyy-MM", Locale.US).format(Date())

    fun detectCategory(text: String): String {
        for ((cat, re) in CATEGORY_RULES) {
            if (re.containsMatchIn(text)) return cat
        }
        return "other"
    }

    private fun readAllRaw(context: Context): MutableList<ExpenseItem> {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_ITEMS, "[]") ?: "[]"
        val arr = try { JSONArray(raw) } catch (_: Exception) { JSONArray() }
        val out = mutableListOf<ExpenseItem>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id", "").ifEmpty { UUID.randomUUID().toString().take(8) }
            val amt = o.optDouble("amount", 0.0)
            if (amt <= 0.0) continue
            out.add(
                ExpenseItem(
                    id = id,
                    amount = amt,
                    category = o.optString("category", "other").ifEmpty { "other" },
                    date = o.optString("date", todayStr()).ifEmpty { todayStr() },
                    note = o.optString("note", "").trim(),
                    ts = o.optLong("ts", System.currentTimeMillis()),
                )
            )
        }
        return out
    }

    private fun writeAllRaw(context: Context, items: List<ExpenseItem>) {
        val arr = JSONArray()
        for (it in items.sortedByDescending { it.ts }) {
            arr.put(
                JSONObject()
                    .put("id", it.id)
                    .put("amount", it.amount)
                    .put("category", it.category)
                    .put("date", it.date)
                    .put("note", it.note)
                    .put("ts", it.ts)
            )
        }
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_ITEMS, arr.toString())
            .commit()
    }

    fun add(context: Context, amount: Double, category: String, note: String, date: String = todayStr()): ExpenseItem {
        synchronized(lock) {
            val items = readAllRaw(context)
            val cat = category.trim().lowercase(Locale.ROOT).ifEmpty { detectCategory(note) }
            val item = ExpenseItem(
                id = UUID.randomUUID().toString().take(8),
                amount = Math.round(amount * 100.0) / 100.0,
                category = cat,
                date = date.ifBlank { todayStr() },
                note = note.trim().take(120),
                ts = System.currentTimeMillis(),
            )
            items.add(item)
            writeAllRaw(context, items)
            val log = "expense:saved amount=${formatAmount(item.amount)} cat=${item.category} date=${item.date} note=\"${item.note}\""
            Log.i(TAG, log)
            LocalActivityLog.append(context, "expense_add", log)
            return item
        }
    }

    fun update(context: Context, id: String, amount: Double, category: String, note: String, date: String): Boolean {
        synchronized(lock) {
            val items = readAllRaw(context)
            val idx = items.indexOfFirst { it.id == id }
            if (idx < 0) return false
            val old = items[idx]
            items[idx] = old.copy(
                amount = if (amount > 0) Math.round(amount * 100.0) / 100.0 else old.amount,
                category = category.trim().lowercase(Locale.ROOT).ifEmpty { old.category },
                note = note.trim().take(120),
                date = date.trim().ifEmpty { old.date },
            )
            writeAllRaw(context, items)
            Log.i(TAG, "expense:updated id=$id")
            LocalActivityLog.append(context, "expense_edit", "id=$id amount=${formatAmount(items[idx].amount)} cat=${items[idx].category}")
            return true
        }
    }

    fun delete(context: Context, id: String): Boolean {
        synchronized(lock) {
            val items = readAllRaw(context)
            val kept = items.filterNot { it.id == id }
            if (kept.size == items.size) return false
            writeAllRaw(context, kept)
            Log.i(TAG, "expense:deleted id=$id")
            LocalActivityLog.append(context, "expense_delete", "id=$id")
            return true
        }
    }

    fun totalForDate(context: Context, dateStr: String = todayStr()): Double {
        synchronized(lock) {
            return readAllRaw(context).filter { it.date == dateStr }.sumOf { it.amount }
        }
    }

    fun monthlySummaryJson(context: Context, monthPrefix: String = currentMonthStr()): JSONObject {
        synchronized(lock) {
            val all = readAllRaw(context)
            val filtered = all.filter { it.date.startsWith(monthPrefix) }
            val total = filtered.sumOf { it.amount }
            val byCat = linkedMapOf<String, Double>()
            val byDay = linkedMapOf<String, Double>()
            for (it in filtered) {
                byCat[it.category] = (byCat[it.category] ?: 0.0) + it.amount
                byDay[it.date] = (byDay[it.date] ?: 0.0) + it.amount
            }
            val catsArr = JSONArray()
            byCat.entries.sortedByDescending { it.value }.forEach { (k, v) ->
                catsArr.put(JSONObject().put("category", k).put("total", Math.round(v * 100.0) / 100.0))
            }
            val dailyArr = JSONArray()
            byDay.entries.sortedByDescending { it.key }.forEach { (d, v) ->
                dailyArr.put(JSONObject().put("date", d).put("total", Math.round(v * 100.0) / 100.0))
            }
            val itemsArr = JSONArray()
            for (it in filtered.sortedByDescending { it.ts }) {
                itemsArr.put(
                    JSONObject()
                        .put("id", it.id)
                        .put("amount", it.amount)
                        .put("category", it.category)
                        .put("date", it.date)
                        .put("note", it.note)
                        .put("ts", it.ts)
                )
            }
            val todayTotal = Math.round(all.filter { it.date == todayStr() }.sumOf { it.amount } * 100.0) / 100.0
            return JSONObject()
                .put("month", monthPrefix)
                .put("total", Math.round(total * 100.0) / 100.0)
                .put("todayTotal", todayTotal)
                .put("count", filtered.size)
                .put("categories", catsArr)
                .put("dailyTotals", dailyArr)
                .put("items", itemsArr)
        }
    }

    fun formatAmount(amount: Double): String {
        return if (amount == amount.toLong().toDouble()) {
            amount.toLong().toString()
        } else {
            String.format(Locale.US, "%.2f", amount)
        }
    }

    fun isMonthlyQuery(text: String): Boolean {
        if (MONTHLY_QUERY_RE.containsMatchIn(text)) return true
        val lower = text.lowercase(Locale.ROOT)
        return (lower.contains("chilav") || lower.contains("chelav") || lower.contains("expense") || text.contains("ചിലവ്") || text.contains("ചെലവ്")) &&
            (lower.contains("ethra") || lower.contains("total") || lower.contains("summary") || lower.contains("list") || lower.contains("maasam") || lower.contains("month") || text.contains("എത്ര") || text.contains("മാസം"))
    }

    private fun categoryMl(cat: String): String = when (cat.lowercase(Locale.ROOT)) {
        "fuel" -> "പെട്രോൾ/ഇന്ധനം"
        "food" -> "ഭക്ഷണം/ചായ"
        "travel" -> "യാത്ര"
        "bills" -> "ബില്ലുകൾ"
        "shopping" -> "ഷോപ്പിംഗ്"
        else -> "മറ്റുള്ളവ"
    }

    fun spokenMonthlySummary(context: Context, useMl: Boolean, monthPrefix: String = currentMonthStr()): String {
        val sum = monthlySummaryJson(context, monthPrefix)
        val total = sum.optDouble("total", 0.0)
        val todayTotal = sum.optDouble("todayTotal", 0.0)
        val count = sum.optInt("count", 0)
        val todayStr = formatAmount(todayTotal)
        if (count == 0 || total <= 0.0) {
            return if (useMl) {
                "ഇന്ന് $todayStr രൂപയും ഈ മാസം ഇതുവരെ 0 രൂപയുമാണ് ചിലവ്. എക്സ്പെൻസുകൾ ചേർത്തിട്ടില്ല."
            } else {
                "Today's expense is ₹$todayStr. No expenses recorded for this month yet."
            }
        }
        val cats = sum.optJSONArray("categories") ?: JSONArray()
        val parts = mutableListOf<String>()
        for (i in 0 until cats.length()) {
            val c = cats.optJSONObject(i) ?: continue
            val name = if (useMl) categoryMl(c.optString("category")) else c.optString("category")
            parts.add("$name ₹${formatAmount(c.optDouble("total", 0.0))}")
        }
        val totalStr = formatAmount(total)
        val catStr = parts.joinToString(", ")
        return if (useMl) {
            "ഇന്നത്തെ ചിലവ് $todayStr രൂപ. ഈ മാസം ആകെ $totalStr രൂപ ചിലവായി, ആകെ $count എൻട്രി. വിഭാഗങ്ങൾ: $catStr."
        } else {
            "Today's expense is ₹$todayStr. This month's total is ₹$totalStr across $count entries: $catStr."
        }
    }

    data class ParsedExpense(val amount: Double, val category: String, val note: String)

    /**
     * Parses short spoken expenses like:
     * - "Petrolinu 300 poyi"
     * - "Chaya 20"
     * - "Food 250 chilavaayi"
     * - "spent 500 on groceries"
     */
    fun parseExpense(raw: String): ParsedExpense? {
        val text = raw.trim()
        if (text.isEmpty() || text.length > 90) return null
        if (BLOCK_NON_EXPENSE_RE.containsMatchIn(text)) return null
        if (isMonthlyQuery(text)) return null
        if (text.endsWith("?")) return null

        val wordCount = text.split(Regex("\\s+")).size
        val match = AMOUNT_RE.find(text) ?: return null
        val amount = match.groupValues[1].toDoubleOrNull() ?: return null
        if (amount <= 0.0 || amount > 500_000.0) return null

        val hasSpendCue = SPEND_VERB_RE.containsMatchIn(text)
        val category = detectCategory(text)
        val hasKnownCategory = category != "other"

        // Accept if explicit spend verb OR short "<category-item> <amount>" like "Chaya 20" / "Petrol 300".
        if (!hasSpendCue && !(hasKnownCategory && wordCount <= 4)) return null

        val cleanedNote = text
            .replace(Regex("^(?:spent|paid|add\\s+expense|expense)\\s+", RegexOption.IGNORE_CASE), "")
            .replace(Regex("\\b(?:poyi|poi|chilav\\w*|chelav\\w*|koduthu|spent|paid|rupees?|rs\\.?|inr|on|for)\\b", RegexOption.IGNORE_CASE), " ")
            .replace(Regex("പോയി|ചിലവ\\S*|ചെലവ\\S*|കൊടുത്തു|രൂപ"), " ")
            .replace(match.value, " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .ifEmpty { category }

        return ParsedExpense(amount = amount, category = category, note = cleanedNote)
    }
}
