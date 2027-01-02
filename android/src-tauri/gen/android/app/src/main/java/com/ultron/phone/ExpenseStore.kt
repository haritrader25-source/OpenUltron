package com.ultron.phone

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.text.Normalizer
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * Persistent local Voice Expense Tracker backed by a single SharedPreferences table ("ultron_expenses")
 * (included in Export/Import and daily/pre-update auto-backups; completely separate from earnings).
 *
 * Schema per entry:
 *   id, item_canonical, item_original, qty (nullable for petrol w/o litres), unit, amount,
 *   timestamp (also "ts"), expense_date (also "date"), category, note
 *
 * Day boundary: expense day starts at 4:00 AM local time (1:00 AM belongs to previous day).
 */
object ExpenseStore {
    private const val TAG = "ExpenseStore"
    const val PREFS_NAME = "ultron_expenses"
    private const val KEY_ITEMS = "items"
    private const val KEY_LAST_UTTERANCE = "last_utterance_raw"
    private const val KEY_LAST_UTTERANCE_TS = "last_utterance_ts"
    private const val KEY_LAST_ACTION_TS = "last_expense_action_ts"
    private const val KEY_PENDING_CONFIRM = "pending_high_qty_confirm"
    private const val KEY_ITEM_RATES = "item_rates_json"
    private const val KEY_ACCOUNT_BALANCE = "account_balance_value"
    private const val KEY_ACCOUNT_BALANCE_TS = "account_balance_ts"
    private const val KEY_ACCOUNT_BALANCE_HISTORY = "account_balance_history"
    private const val MAX_BALANCE_HISTORY = 200
    private const val PENDING_CONFIRM_TTL_MS = 5 * 60_000L
    private const val DEDUP_WINDOW_MS = 10_000L
    private const val DAY_START_HOUR = 4 // Night-shift boundary: 04:00 AM local time
    const val MAX_COUNTABLE_QTY = 20.0
    const val MAX_STRICT_QTY = 10.0 // cigarette / chaya sanity guard
    private val lock = Any()

    data class ItemRate(
        val key: String,
        val name: String,
        val rate: Double,
    )

    // Built-in default unit prices (used until user customizes Item rates in Settings).
    private val DEFAULT_UNIT_PRICES: Map<String, Double> = mapOf(
        "chaya" to 12.0,
        "cigarette" to 13.0,
        "cold boost" to 50.0,
    )

    private val DEFAULT_ITEM_RATES: List<ItemRate> = listOf(
        ItemRate("chaya", "Chaya", 12.0),
        ItemRate("cigarette", "Cigarette", 13.0),
        ItemRate("cold boost", "Cold Boost", 50.0),
    )

    fun defaultUnitPrice(canonical: String): Double? =
        DEFAULT_UNIT_PRICES[canonical.trim().lowercase(Locale.ROOT)]

    fun getItemRates(context: Context): List<ItemRate> {
        synchronized(lock) {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            if (!prefs.contains(KEY_ITEM_RATES)) return DEFAULT_ITEM_RATES
            val raw = prefs.getString(KEY_ITEM_RATES, "") ?: ""
            if (raw.isBlank()) return DEFAULT_ITEM_RATES
            val arr = try { JSONArray(raw) } catch (_: Exception) { return DEFAULT_ITEM_RATES }
            val out = mutableListOf<ItemRate>()
            val seen = mutableSetOf<String>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val name = o.optString("name", "").trim()
                val rawKey = o.optString("key", name).trim().lowercase(Locale.ROOT)
                val key = findCanonicalSpec(rawKey)?.canonical ?: rawKey
                val rate = o.optDouble("rate", -1.0)
                if (key.isEmpty() || name.isEmpty() || !rate.isFinite() || rate < 0.0) continue
                if (seen.add(key)) {
                    out.add(ItemRate(key, name, Math.round(rate * 100.0) / 100.0))
                }
            }
            return out
        }
    }

    fun getItemRatesJson(context: Context): JSONArray {
        val arr = JSONArray()
        for (r in getItemRates(context)) {
            arr.put(
                JSONObject()
                    .put("key", r.key)
                    .put("name", r.name)
                    .put("rate", r.rate)
            )
        }
        return arr
    }

    fun setItemRatesFromJson(context: Context, ratesJson: String): JSONArray {
        synchronized(lock) {
            val arr = try { JSONArray(ratesJson) } catch (_: Exception) { JSONArray() }
            val clean = mutableListOf<ItemRate>()
            val seen = mutableSetOf<String>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val name = o.optString("name", "").trim().take(40)
                val rawKey = o.optString("key", name).trim().lowercase(Locale.ROOT)
                val key = findCanonicalSpec(rawKey)?.canonical ?: cleanItemName(name).lowercase(Locale.ROOT).ifEmpty { rawKey }
                val rate = o.optDouble("rate", -1.0)
                if (key.isEmpty() || name.isEmpty() || !rate.isFinite() || rate < 0.0 || rate > 500_000.0) continue
                val rounded = Math.round(rate * 100.0) / 100.0
                if (seen.add(key)) {
                    clean.add(ItemRate(key, name, rounded))
                } else {
                    val idx = clean.indexOfFirst { it.key == key }
                    if (idx >= 0) clean[idx] = ItemRate(key, name, rounded)
                }
            }
            val outArr = JSONArray()
            for (r in clean) {
                outArr.put(JSONObject().put("key", r.key).put("name", r.name).put("rate", r.rate))
            }
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_ITEM_RATES, outArr.toString())
                .commit()
            Log.i(TAG, "expense:item_rates_saved count=${clean.size}")
            return outArr
        }
    }

    fun unitPriceForItem(context: Context?, canonical: String): Double? {
        val key = canonical.trim().lowercase(Locale.ROOT)
        if (key.isEmpty()) return null
        if (context == null) return defaultUnitPrice(key)
        return getItemRates(context).firstOrNull { it.key == key }?.rate
    }

    private fun findCustomRateMatch(context: Context?, raw: String): ItemRate? {
        if (context == null) return null
        val lower = raw.lowercase(Locale.ROOT)
        return getItemRates(context)
            .sortedByDescending { it.key.length }
            .firstOrNull { r ->
                val pat = Regex.escape(r.key)
                val namePat = Regex.escape(r.name.lowercase(Locale.ROOT))
                Regex("(?:^|\\s|[^\\p{L}\\p{N}])(?:$pat|$namePat)(?:$|\\s|[^\\p{L}\\p{N}])", RegexOption.IGNORE_CASE)
                    .containsMatchIn(lower)
            }
    }

    const val TYPE_EXPENSE = "expense"
    const val TYPE_INCOME = "income"

    data class ExpenseItem(
        val id: String,
        val amount: Double,
        val category: String,
        val date: String, // expense_date YYYY-MM-DD (4 AM shifted)
        val note: String,
        val ts: Long,
        val itemCanonical: String = "",
        val itemOriginal: String = "",
        val qty: Double? = 1.0,
        val unit: String = "",
        val type: String = TYPE_EXPENSE,
    )

    data class ParsedExpense(
        val amount: Double,
        val category: String,
        val note: String,
        val itemCanonical: String = note.lowercase(Locale.ROOT),
        val itemOriginal: String = note,
        val qty: Double? = 1.0,
        val unit: String = "",
        val unitPriceUsed: Double? = null,
    )

    data class DateRange(
        val startDate: String,
        val endDate: String,
        val labelMl: String,
        val labelEn: String,
    )

    data class SaveBatchResult(
        val saved: List<ExpenseItem>,
        val deduplicated: Boolean,
    )

    data class EditAmountResult(
        val item: ExpenseItem?,
        val oldAmount: Double = 0.0,
        val newAmount: Double = 0.0,
        val oldQty: Double? = null,
        val newQty: Double? = null,
        val alreadySame: Boolean = false,
        val targetMissing: Boolean = false,
    )

    data class DeleteItemResult(
        val canonical: String,
        val deletedCount: Int,
        val range: DateRange,
    )

    data class RenameResult(
        val item: ExpenseItem?,
        val oldName: String = "",
        val newName: String = "",
    )

    data class SetTotalResult(
        val item: ExpenseItem,
        val replacedCount: Int,
        val oldTotal: Double,
    )

    data class PendingHighQtyConfirm(
        val rawUtterance: String,
        val items: List<ParsedExpense>,
        val flagged: ParsedExpense,
        val ts: Long,
    )

    private data class CanonicalSpec(
        val canonical: String,
        val category: String,
        val uncountableDefault: Boolean,
        val pattern: Regex,
    )

    // Order matters: more specific items checked before generic "food".
    // User dish names (biriyani, cold boost, parotta, dosa, shawarma) stay as item_canonical with category="food".
    private val CANONICAL_ITEMS: List<CanonicalSpec> = listOf(
        CanonicalSpec(
            "cigarette",
            "smoke",
            false,
            Regex("\\b(?:cigg?er[ae]t+e?s?|cigg?ar[ae]t+e?s?|cigrett?e?s?|cig[ae]r(?:et+e)?s?|sig[ae]r[ae]t+e?s?|cigs?|smoke[sd]?)\\b|സിഗരറ്റ\\S*|സിഗ്രറ്റ\\S*|സിഗറേറ്റ്\\S*|സിഗരറ്റ\\S*", RegexOption.IGNORE_CASE),
        ),
        CanonicalSpec(
            "petrol",
            "fuel",
            true,
            Regex("\\b(?:petrol\\w*|petr[ae]l|diesel\\w*|fuel|ev\\s*charg\\w*)\\b|പെട്രോൾ\\S*|പെട്രോളി\\S*|പെട്രോള\\S*|ഡീസൽ\\S*|ഇന്ധന\\S*", RegexOption.IGNORE_CASE),
        ),
        CanonicalSpec(
            "cold boost",
            "food",
            false,
            Regex("\\b(?:cold\\s*boos(?:t|ts)?|coldboost|col\\s*boos(?:t|ts)?)\\b|കോൾഡ്\\s*ബൂസ്\\S*", RegexOption.IGNORE_CASE),
        ),
        CanonicalSpec(
            "chaya",
            "food",
            false,
            Regex("\\b(?:cha+ya\\w*|chai\\w*|chay\\w*|tea)\\b|ചായ\\S*|ചായേം", RegexOption.IGNORE_CASE),
        ),
        CanonicalSpec(
            "kaapi",
            "food",
            false,
            Regex("\\b(?:coffee|coffe|kaapi\\w*|kappi\\w*)\\b|കാപ്പി\\S*|കോഫി\\S*", RegexOption.IGNORE_CASE),
        ),
        CanonicalSpec(
            "biriyani",
            "food",
            false,
            Regex("\\b(?:biriyani|biryani|briyani|biriyan|biriani)\\b|ബിരിയാണി\\S*", RegexOption.IGNORE_CASE),
        ),
        CanonicalSpec(
            "parotta",
            "food",
            false,
            Regex("\\b(?:parotta|porotta|paratha|parota)\\b|പൊറോട്ട\\S*", RegexOption.IGNORE_CASE),
        ),
        CanonicalSpec(
            "dosa",
            "food",
            false,
            Regex("\\b(?:dosa|masala\\s*dosa)\\b|ദോശ\\S*", RegexOption.IGNORE_CASE),
        ),
        CanonicalSpec(
            "shawarma",
            "food",
            false,
            Regex("\\b(?:shawarma|shavarma)\\b|ഷവർമ\\S*", RegexOption.IGNORE_CASE),
        ),
        CanonicalSpec(
            "meals",
            "food",
            false,
            Regex("\\b(?:meals?|oonu)\\b|ഊണ്\\S*|ഊണിന\\S*", RegexOption.IGNORE_CASE),
        ),
        CanonicalSpec(
            "recharge",
            "bills",
            false,
            Regex("\\b(?:recharge\\w*|top\\s*up)\\b|റീചാർജ\\S*|റീച്ചാർജ\\S*", RegexOption.IGNORE_CASE),
        ),
        CanonicalSpec(
            "auto",
            "travel",
            false,
            Regex("\\b(?:auto|rickshaw)\\b|ഓട്ടോ\\S*", RegexOption.IGNORE_CASE),
        ),
        CanonicalSpec(
            "bus",
            "travel",
            false,
            Regex("\\b(?:bus|ksrtc)\\b|ബസ്\\S*|ബസ്സ\\S*", RegexOption.IGNORE_CASE),
        ),
        CanonicalSpec(
            "water",
            "food",
            false,
            Regex("\\b(?:water(?:\\s*bottle)?|vellam)\\b|വെള്ളം\\S*", RegexOption.IGNORE_CASE),
        ),
        CanonicalSpec(
            "medicine",
            "shopping",
            false,
            Regex("\\b(?:medicine|medical|tablet\\w*|marunnu)\\b|മരുന്ന\\S*", RegexOption.IGNORE_CASE),
        ),
        CanonicalSpec(
            "food",
            "food",
            false,
            Regex("\\b(?:food|lunch|dinner|breakfast|bhakshanam\\w*|hotel|snack\\w*)\\b|ഭക്ഷണ\\S*|ഉച്ചഭക്ഷണ\\S*|അത്താഴ\\S*", RegexOption.IGNORE_CASE),
        ),
    )

    private val CATEGORY_RULES: List<Pair<String, Regex>> = listOf(
        "fuel" to Regex("\\b(?:petrol\\w*|diesel\\w*|fuel|gas|ev\\s*charg\\w*)\\b|പെട്രോൾ|പെട്രോളി|പെട്രോള|ഡീസൽ|ഇന്ധനം", RegexOption.IGNORE_CASE),
        "smoke" to Regex("\\b(?:cigarette\\w*|cig\\w*|smoke\\w*|beedi)\\b|സിഗരറ്റ്|സിഗ്രറ്റ്|സിഗറേറ്റ്|ബീഡി", RegexOption.IGNORE_CASE),
        "food" to Regex("\\b(?:cold\\s*boos\\w*|coldboost|chaya|chaayayum|chai|chay|tea|coffee|kaapi|kappi|food|lunch|dinner|breakfast|biriyani|biryani|briyani|hotel|restaurant|snack\\w*|parotta|porotta|dosa|meals|oonu|bhakshanam|shawarma|juice|water|biscuit|samosa)\\b|കോൾഡ്\\s*ബൂസ്|ചായ|കാപ്പി|ഭക്ഷണം|ഊണ്|ബിരിയാണി|ഹോട്ടൽ|ദോശ|പൊറോട്ട|ചിക്കൻ|ജ്യൂസ്|വെള്ളം|ബിസ്ക്കറ്റ്", RegexOption.IGNORE_CASE),
        "travel" to Regex("\\b(?:auto|bus|uber|ola|rapido|train|metro|taxi|cab|ticket|toll|parking|flight|travel|yathra|ksrtc)\\b|ഓട്ടോ|ബസ്|ട്രെയിൻ|മെട്രോ|ടാക്സി|ടിക്കറ്റ്|ടോൾ|യാത്ര", RegexOption.IGNORE_CASE),
        "bills" to Regex("\\b(?:bill|bills|recharge|rent|vaadaka|vadaka|current|electricity|kseb|wifi|broadband|internet|water\\s*bill|gas\\s*bill|emi|subscription)\\b|ബിൽ|റീചാർജ്|വാടക|കറന്റ്|വൈദ്യുതി|ഇന്റർനെറ്റ്", RegexOption.IGNORE_CASE),
        "shopping" to Regex("\\b(?:shop\\w*|buy|bought|medicine|medical|marunnu|tablet|pharmacy|grocery|groceries|vegetables|pachakari|meat|chicken|fish|meen|milk|paal|amazon|flipkart|dress|shirt|shoe)\\b|മരുന്ന്|പച്ചക്കറി|മീൻ|പാൽ|സാധനം|കട", RegexOption.IGNORE_CASE),
    )

    // Rule 1: Any utterance with these correction/edit words MUST NEVER create a new expense entry.
    private val CORRECTION_WORDS_RE = Regex(
        "\\b(?:alla+|athalla|edit|maattu|maatu|sheriyaakku|sheriyakku|ullu|mathram|athaanu|athanu)\\b|" +
            "അല്ല|അതല്ല|എഡിറ്റ്|മാറ്റ്|മാറ്റൂ|ശരിയാക്ക്|ശരിയാക്കൂ|ഉള്ളൂ|ഉള്ളു|മാത്രം|അതാണ്",
        RegexOption.IGNORE_CASE
    )
    private val SET_TOTAL_CUE_RE = Regex(
        "\\b(?:ullu|mathram)\\b|ഉള്ളൂ|ഉള്ളു|മാത്രം",
        RegexOption.IGNORE_CASE
    )
    private val RENAME_CUE_RE = Regex(
        "\\b(?:ennanu|ennan|rename|peru)\\b|എന്നാണ്|എന്നാണു|പേര്\\s*മാറ്റ",
        RegexOption.IGNORE_CASE
    )
    private val DELETE_VERB_RE = Regex(
        "\\b(?:delete|remove|cancel|ozhivakk\\w*|kalay\\w*|undo)\\b|ഡിലീറ്റ്|കളയൂ|കളയുക|കള|ഒഴിവാക്ക\\S*|ക്യാൻസൽ",
        RegexOption.IGNORE_CASE
    )
    private val EDIT_VERB_RE = Regex(
        "\\b(?:alla+|athalla|edit|maattu|maatu|sheriyaakku|sheriyakku|change|update|make)\\b|അല്ല|അതല്ല|എഡിറ്റ്|മാറ്റ്|മാറ്റൂ|ശരിയാക്ക്|ശരിയാക്കൂ",
        RegexOption.IGNORE_CASE
    )

    private val PROFIT_QUERY_RE = Regex(
        "\\b(?:profit|laabham|labham|net\\s+earn\\w*)\\b|ലാഭം|പ്രോഫിറ്റ്",
        RegexOption.IGNORE_CASE
    )
    private val EXCLUDE_PETROL_RE = Regex(
        "\\b(?:petrol\\s+illathe|without\\s+petrol|exclude\\s+petrol|excl\\.?\\s+petrol|petrol\\s+ozhivakki)\\b|പെട്രോൾ\\s*(?:ഇല്ലാതെ|ഒഴിവാക്കി)",
        RegexOption.IGNORE_CASE
    )
    private val MONTHLY_QUERY_RE = Regex(
        "\\b(?:ee\\s+maasam|e\\s+maasam|this\\s+month|monthly|month\\s+expense\\w*|expense\\s*(?:summary|report))\\b|" +
            "(?:ഈ\\s*മാസം).*(?:എത്ര|ലിസ്റ്റ്|സമ്മറി|കണക്ക്|ആയി|ചിലവ|ചെലവ)",
        RegexOption.IGNORE_CASE
    )
    private val TODAY_QUERY_RE = Regex(
        "\\b(?:innathe|innu|today'?s?)\\s*(?:total\\s*)?(?:chilav\\w*|chelav\\w*|expense\\w*|total|spent)|(?:total\\s*)?(?:chilav\\w*|chelav\\w*|expense\\w*)\\s*(?:ethra|total|today|innu)|^\\s*(?:total(?:\\s+expenses?)?(?:\\s*(?:ethra|how\\s+much))?|expense\\s+total|innathe\\s+total)\\s*\\??\\s*$|ഇന്നത്തെ\\s*(?:ആകെ\\s*)?(?:ചിലവ്|ചെലവ്|എക്സ്പെൻസ്|ടോട്ടൽ|ആകെ)|^\\s*(?:ആകെ|ടോട്ടൽ)\\s*(?:എത്ര|ചിലവ്|ചെലവ്)?\\s*\\??\\s*$",
        RegexOption.IGNORE_CASE
    )
    private val WEEK_QUERY_RE = Regex(
        "\\b(?:ee\\s+aazhch\\w*|e\\s+aazhch\\w*|ee\\s+week|this\\s+week|weekly)\\b|ഈ\\s*ആഴ്ച",
        RegexOption.IGNORE_CASE
    )
    private val YESTERDAY_RE = Regex(
        "\\b(?:innale|yesterday)\\b|ഇന്നലെ",
        RegexOption.IGNORE_CASE
    )
    private val TODAY_LIST_RE = Regex(
        "\\b(?:innathe|today'?s?)\\s*(?:list|expense\\s*list|chilav\\w*\\s*list|entries|items)\\b|ഇന്നത്തെ\\s*(?:ലിസ്റ്റ്|ചിലവ|ചെലവ)",
        RegexOption.IGNORE_CASE
    )
    private val DELETE_LAST_RE = Regex(
        "\\b(?:last|latest|previous|recent|avasana\\w*)\\s*(?:save\\s*cheyth\\w*|chilav\\w*|chelav\\w*|expense\\w*|entry|item)?\\s*(?:delete|remove|cancel|ozhivakk\\w*|kalay\\w*|maattu|undo)\\b|" +
            "(?:അവസാന\\S*|ലാസ്റ്റ്)\\s*(?:സേവ്\\s*ചെയ്ത\\S*|ചിലവ്|ചെലവ്|എൻട്രി)?\\s*(?:ഡിലീറ്റ്|കളയൂ|കളയുക|കള|ഒഴിവാക്ക\\S*|മാറ്റൂ|ക്യാൻസൽ)",
        RegexOption.IGNORE_CASE
    )
    private val REPEAT_ITEM_RE = Regex(
        "\\b(?:koodi|koode|koodiyum|more|another|again)\\b|കൂടി|കൂടെ",
        RegexOption.IGNORE_CASE
    )
    private val CONSUME_OR_SPEND_VERB_RE = Regex(
        "\\b(?:valich\\w*|kudich\\w*|kazhich\\w*|adich\\w*|vaang\\w*|vang\\w*|eduth\\w*|poyi|poi|chilav\\w*|chelav\\w*|koduthu|spent|spend|paid|pay|bought|buy|had|drank|smoked|ate|filled|expense|add|cherkku|cherkk\\w*|save|cost|roopa\\w*|roopaykku|rupa|rupees?|rs\\.?|inr|aayi|ayi)\\b|" +
            "വലിച്ച\\S*|കുടിച്ച\\S*|കഴിച്ച\\S*|അടിച്ച\\S*|വാങ്ങ\\S*|എടുത്ത\\S*|പോയി|ചിലവ\\S*|ചെലവ\\S*|കൊടുത്ത\\S*|ചേർക്ക\\S*|ചേർ\\S*|ആഡ്|സേവ്|രൂപ\\S*|ആയി",
        RegexOption.IGNORE_CASE
    )
    private val QUERY_DATE_PREFIX_RE = Regex(
        "\\b(?:innathe|innu|today'?s?|innale|yesterday|ee\\s+aazhch\\w*|ee\\s+week|ee\\s+maasam|this\\s+month)\\b|" +
            "ഇന്നത്തെ|ഇന്ന്|ഇന്നലെ|ഈ\\s*ആഴ്ച|ഈ\\s*മാസം",
        RegexOption.IGNORE_CASE
    )
    private val QTY_WORD_CUE_RE = Regex(
        "\\b(?:oru|onnu|randu|rand|moonnu|moonu|naalu|anju|aaru|ezhu|ettu|onpathu|ompathu|pathu|one|two|three|four|five|six|seven|eight|nine|ten|orennam|orenam|randennam|randenam|moonennam|moonnenam|naalennam|anjennam|ennam|enam|pcs?|pieces?|nos?)\\b|" +
            "ഒരു|ഒന്ന്|ഒന്നു|രണ്ട്|രണ്ടു|മൂന്ന്|മൂന്നു|നാല്|നാലു|അഞ്ച്|അഞ്ചു|ഒരെണ്ണം|രണ്ടെണ്ണം|മൂന്നെണ്ണം|നാലെണ്ണം|അഞ്ചെണ്ണം|ആറെണ്ണം|ഏഴെണ്ണം|എട്ടെണ്ണം|ഒമ്പതെണ്ണം|ഒൻപതെണ്ണം|പത്തെണ്ണം|എണ്ണം",
        RegexOption.IGNORE_CASE
    )
    private val QUESTION_CUE_RE = Regex(
        "\\?|\\b(?:ethra|ethraya|ethrayayi|how\\s+much|how\\s+many|count|total|summary|report)\\b|എത്ര|ആകെ|കണക്ക്",
        RegexOption.IGNORE_CASE
    )
    private val BLOCK_NON_EXPENSE_RE = Regex(
        "\\b(?:time|samayam|mani|manikku|alarm|reminder|ormippik\\w*|ormmippik\\w*|timer|minute\\w*|minit\\w*|hour\\w*|second\\w*|call|phone|battery|percent|%|trailer|teaser|youtube|spotify|news|weather|briefing|good\\s+morning|degree)\\b|" +
            "സമയം|മണി|അലാം|അലാറം|റിമൈൻഡ|ഓർമ്മിപ്പ|ഓർമിപ്പ|ടൈമർ|മിനിറ്റ്|ബാറ്ററി|ട്രെയിലർ|യൂട്യൂബ്",
        RegexOption.IGNORE_CASE
    )
    private val TIME_CLOCK_GUARD_RE = Regex(
        ":|മണി|രാത്രി|രാവിലെ|വൈക|ഉച്ച|\\bam\\b|\\bpm\\b|\\bnight\\b|\\bmorning\\b|\\bmani\\b|\\brathri\\b|\\bravile\\b|\\bvaik\\w*|നാളെ|\\bnaale\\b|ഫിഫ്റ്റി|തേർട്ടി|ഫോർട്ടി|ട്വന്റി|fifty|thirty|forty|twenty",
        RegexOption.IGNORE_CASE
    )
    private val LITRE_RE = Regex(
        "(\\d{1,3}(?:\\.\\d{1,2})?|ഒരു|ഒന്ന്|രണ്ട്|രണ്ടു|മൂന്ന്|മൂന്നു|നാല്|നാലു|അഞ്ച്|അഞ്ചു|one|two|three|four|five|oru|randu|moonnu|naalu|anju)\\s*(?:litres?|liters?|ltrs?|ltr|l\\b|ലിറ്റർ|ലിറ്ററ)",
        RegexOption.IGNORE_CASE
    )
    private val CHANGE_LAST_EXPENSE_RE = Regex(
        "^(?:change|update|make)\\s+(?:last|it|that)(?:\\s+expense)?\\s+(?:to\\s+)?(\\d+(?:\\.\\d{1,2})?)\\s*(?:roopa\\w*|rupees?|rs\\.?|inr|രൂപ\\S*)?\\s*$",
        RegexOption.IGNORE_CASE
    )
    private val FILLER_CLEAN_EN_RE = Regex(
        "\\b(?:ullu|athaanu|athanu|aanu|aane|aan|ennanu|ennan|ennu|oru|ennam|enam|roopayanu|roopayaan|roopaykku|roopa\\w*|rupa|rupees?|rs\\.?|inr|edit|delete|remove|cancel|cheyyu|cheyyanam|cheyy|chey|ellam|ella|alla+|athalla|mathram|maattu|maatu|sheriyaakku|sheriyakku|kudichu|valichu|kazhichu|adichu|poyi|poi|aayi|ayi|njan|innu|innathe|today|peru|per|name|rename|is|only|all|spent|paid|buy|bought|add|expense|vechu|each|nte|inte|on|for|the|a|an|my|it|that|athu|ithu)\\b",
        RegexOption.IGNORE_CASE
    )
    private val FILLER_CLEAN_ML_RE = Regex(
        "ഉള്ളൂ|ഉള്ളു|അതാണ്|ആണ്|എന്നാണ്|എന്നാണു|എന്ന്|ഒരു|എണ്ണം|രൂപയാണ്|രൂപയ്ക്ക്|രൂപയ്ക്കു|രൂപക്ക്|രൂപ|എഡിറ്റ്|ഡിലീറ്റ്|ക്യാൻസൽ|ഒഴിവാക്ക\\S*|കളയൂ|കളയുക|ചെയ്യൂ|ചെയ്യണം|ചെയ്യ്|ചെയ്|എല്ലാം|അല്ല|അതല്ല|മാത്രം|മാറ്റൂ|മാറ്റ്|ശരിയാക്കൂ|ശരിയാക്ക്|കുടിച്ച\\S*|വലിച്ച\\S*|കഴിച്ച\\S*|അടിച്ച\\S*|വാങ്ങ\\S*|എടുത്ത\\S*|പോയി|ചിലവ\\S*|ചെലവ\\S*|കൊടുത്ത\\S*|ആയി|ഞാൻ|ഇന്ന്|ഇന്നത്തെ|വെച്ച്|വെച്ചു|പേര്"
    )
    private val CONFIRM_YES_RE = Regex(
        "^\\s*(?:yes|yeah|yep|ok|okay|sure|confirm|athe|sheri|seri|cheyyu|cheyy|chey|aa|aah|save\\s+cheyyu|അതെ|ശരി|ആ|ഓക്കേ|ചെയ്യൂ|ചെയ്യ്|സേവ്\\s*ചെയ്യൂ)\\s*[.!?]*\\s*$",
        RegexOption.IGNORE_CASE
    )
    private val CONFIRM_NO_RE = Regex(
        "^\\s*(?:no|nope|cancel|stop|venda|vendaa|alla|വേണ്ട|അല്ല|ക്യാൻസൽ|വേണ്ടാ)\\s*[.!?]*\\s*$",
        RegexOption.IGNORE_CASE
    )

    private val WORD_NUMBER_MAP: List<Pair<String, Int>> = listOf(
        // Hundreds / compounds (longest first!)
        "ഇരുനൂറ്റമ്പത്" to 250, "ഇരുന്നൂറ്റമ്പത്" to 250, "ഇരുനൂറ്റിപത്ത്" to 210, "ഇരുന്നൂറ്റിപത്ത്" to 210,
        "നൂറ്റമ്പത്" to 150, "നൂറ്റിഇരുപത്" to 120, "നൂറ്റിപ്പത്ത്" to 110, "നൂറ്റിപത്ത്" to 110,
        "ഇരുനൂറിന്" to 200, "ഇരുന്നൂറിന്" to 200, "ഇരുനൂറു" to 200, "ഇരുനൂറ്" to 200, "ഇരുന്നൂറു" to 200, "ഇരുന്നൂറ്" to 200,
        "മുന്നൂറിന്" to 300, "മുന്നൂറ്" to 300, "നാനൂറിന്" to 400, "നാനൂറ്" to 400, "അഞ്ഞൂറിന്" to 500, "അഞ്ഞൂറ്" to 500,
        "നൂറിന്" to 100, "നൂറു" to 100, "നൂറ്" to 100, "ആയിരത്തിന്" to 1000, "ആയിരം" to 1000,
        // Tens + ones
        "അമ്പത്തിയഞ്ച്" to 55, "അൻപത്തിയഞ്ച്" to 55, "നാൽപ്പത്തിയഞ്ച്" to 45, "നാല്പത്തഞ്ച്" to 45,
        "മുപ്പത്തൊമ്പത്" to 39, "മുപ്പത്തിയൊമ്പത്" to 39, "മുപ്പത്തിയാറ്" to 36, "മുപ്പത്തിയഞ്ച്" to 35,
        "ഇരുപത്തിയഞ്ച്" to 25, "ഇരുപത്തഞ്ച്" to 25, "ഇരുപത്തിനാല്" to 24, "ഇരുപത്തിനാലു" to 24,
        // Tens
        "തൊണ്ണൂറിന്" to 90, "തൊണ്ണൂറ്" to 90, "എൺപതിന്" to 80, "എൺപത്" to 80, "എഴുപതിന്" to 70, "എഴുപത്" to 70,
        "അറുപതിന്" to 60, "അറുപത്" to 60, "അമ്പതിന്" to 50, "അൻപതിന്" to 50, "അമ്പത്" to 50, "അൻപത്" to 50,
        "നാൽപ്പതിന്" to 40, "നാല്പതിന്" to 40, "നാൽപ്പത്" to 40, "നാല്പത്" to 40,
        "മുപ്പതിന്" to 30, "മുപ്പത്" to 30, "ഇരുപതിന്" to 20, "ഇരുപത്" to 20,
        // Teens
        "പത്തൊൻപത്" to 19, "പത്തൊമ്പത്" to 19, "പതിനെട്ട്" to 18, "പതിനേഴ്" to 17, "പതിനാറ്" to 16,
        "പതിനഞ്ചിന്" to 15, "പതിനഞ്ച്" to 15, "പതിനഞ്ചു" to 15, "പതിനാല്" to 14, "പതിനാലു" to 14,
        "പതിമൂന്നിന്" to 13, "പതിമൂന്ന്" to 13, "പതിമൂന്നു" to 13,
        "പന്ത്രണ്ടിന്" to 12, "പന്ത്രണ്ട്" to 12, "പന്ത്രണ്ടു" to 12,
        "പതിനൊന്നിന്" to 11, "പതിനൊന്ന്" to 11, "പതിനൊന്നു" to 11,
        // Units
        "പത്തിന്" to 10, "പത്ത്" to 10, "പത്തു" to 10,
        "ഒൻപത്" to 9, "ഒമ്പത്" to 9, "എട്ട്" to 8, "എട്ടു" to 8, "ഏഴ്" to 7, "ഏഴു" to 7,
        "ആറ്" to 6, "ആറു" to 6, "അഞ്ച്" to 5, "അഞ്ചു" to 5, "നാല്" to 4, "നാലു" to 4,
        "മൂന്ന്" to 3, "മൂന്നു" to 3, "രണ്ട്" to 2, "രണ്ടു" to 2, "ഒന്ന്" to 1, "ഒന്നു" to 1, "ഒരു" to 1,
        // Manglish / English word amounts & quantities
        "two hundred" to 200, "hundred" to 100, "five hundred" to 500, "irunnooru" to 200, "irunooru" to 200, "nooru" to 100,
        "fifty" to 50, "ampathu" to 50, "anpathu" to 50, "forty" to 40, "thirty" to 30, "muppathu" to 30,
        "twenty" to 20, "irupathu" to 20, "fifteen" to 15, "pathinanj" to 15, "fourteen" to 14,
        "thirteen" to 13, "pathimoonnu" to 13, "twelve" to 12, "panthrandu" to 12, "eleven" to 11,
        "ten" to 10, "pathu" to 10, "nine" to 9, "eight" to 8, "seven" to 7, "six" to 6,
        "five" to 5, "anju" to 5, "four" to 4, "naalu" to 4, "three" to 3, "moonnu" to 3, "moonu" to 3,
        "two" to 2, "randu" to 2, "rand" to 2, "one" to 1, "oru" to 1, "onnu" to 1,
    )

    private val WORD_NUM_RE = Regex(
        "(?<![\\p{L}\\p{M}])(" + WORD_NUMBER_MAP.joinToString("|") { Regex.escape(it.first) } + ")(?![\\p{L}\\p{M}])",
        RegexOption.IGNORE_CASE
    )
    private val WORD_NUM_LOOKUP = WORD_NUMBER_MAP.associate { it.first.lowercase(Locale.ROOT) to it.second }

    private val AMOUNT_WITH_CURRENCY_RE = Regex(
        "(?:₹|rs\\.?|inr)\\s*(\\d{1,7}(?:\\.\\d{1,2})?)|(\\d{1,7}(?:\\.\\d{1,2})?)\\s*(?:roopaykku|roopa\\w*|rupa|rupees?|rs\\.?|inr|/-|₹|രൂപയാണ്|രൂപയാ|രൂപയായിരുന്നു|രൂപയ്ക്ക്|രൂപയ്ക്കു|രൂപക്ക്|രൂപ|നു|ന്|nu\\b|nnu\\b)",
        RegexOption.IGNORE_CASE
    )
    private val ANY_NUMBER_RE = Regex("(?<!\\d)(\\d{1,7}(?:\\.\\d{1,2})?)(?!\\d)")

    // ------------------------------------------------------------ normalization & dates (4 AM boundary)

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

    private fun replaceWordNumbers(text: String): String {
        return WORD_NUM_RE.replace(text) { m ->
            val v = WORD_NUM_LOOKUP[m.groupValues[1].lowercase(Locale.ROOT)]
            v?.toString() ?: m.value
        }
    }

    /** Strips filler, counts, currency, and action verbs so only the clean item name remains. */
    fun cleanItemName(raw: String): String {
        val norm = normalize(raw)
        val noNums = norm
            .replace(AMOUNT_WITH_CURRENCY_RE, " ")
            .replace(Regex("\\d+(?:\\.\\d+)?"), " ")
        return noNums
            .replace(FILLER_CLEAN_ML_RE, " ")
            .replace(FILLER_CLEAN_EN_RE, " ")
            .replace(Regex("[^\\p{L}\\p{M}\\p{N}\\s]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    /** Returns the expense day string (YYYY-MM-DD) for a timestamp using the 4:00 AM shift boundary. */
    fun expenseDateForTs(ts: Long = System.currentTimeMillis()): String {
        val cal = Calendar.getInstance()
        cal.timeInMillis = ts
        cal.add(Calendar.HOUR_OF_DAY, -DAY_START_HOUR)
        return SimpleDateFormat("yyyy-MM-dd", Locale.US).format(cal.time)
    }

    fun todayStr(): String = expenseDateForTs(System.currentTimeMillis())

    fun yesterdayStr(): String {
        val cal = Calendar.getInstance()
        cal.add(Calendar.HOUR_OF_DAY, -DAY_START_HOUR)
        cal.add(Calendar.DAY_OF_YEAR, -1)
        return SimpleDateFormat("yyyy-MM-dd", Locale.US).format(cal.time)
    }

    fun currentMonthStr(): String = todayStr().take(7)

    fun weekStartStr(): String {
        val cal = Calendar.getInstance()
        cal.add(Calendar.HOUR_OF_DAY, -DAY_START_HOUR)
        val dow = cal.get(Calendar.DAY_OF_WEEK)
        val diff = if (dow == Calendar.SUNDAY) 6 else (dow - Calendar.MONDAY)
        cal.add(Calendar.DAY_OF_YEAR, -diff)
        return SimpleDateFormat("yyyy-MM-dd", Locale.US).format(cal.time)
    }

    fun monthStartStr(): String = "${currentMonthStr()}-01"

    fun parseDateRange(text: String, matchText: String = text): DateRange {
        return when {
            YESTERDAY_RE.containsMatchIn(text) || YESTERDAY_RE.containsMatchIn(matchText) -> {
                val y = yesterdayStr()
                DateRange(y, y, "ഇന്നലെ", "Innale")
            }
            WEEK_QUERY_RE.containsMatchIn(text) || WEEK_QUERY_RE.containsMatchIn(matchText) -> {
                DateRange(weekStartStr(), todayStr(), "ഈ ആഴ്ച", "Ee aazhcha")
            }
            MONTHLY_QUERY_RE.containsMatchIn(text) || Regex("\\b(?:ee\\s+maasam|this\\s+month|monthly)\\b|ഈ\\s*മാസം", RegexOption.IGNORE_CASE).containsMatchIn(text) -> {
                DateRange(monthStartStr(), todayStr(), "ഈ മാസം", "Ee maasam")
            }
            else -> {
                val t = todayStr()
                DateRange(t, t, "ഇന്ന്", "Innu")
            }
        }
    }

    private val FUZZY_LATIN_TARGETS: List<Pair<String, String>> = listOf(
        "cigarette" to "cigarette",
        "cigerette" to "cigarette",
        "ciggerate" to "cigarette",
        "cigrette" to "cigarette",
        "cold boost" to "cold boost",
        "biriyani" to "biriyani",
        "parotta" to "parotta",
        "shawarma" to "shawarma",
        "petrol" to "petrol",
        "recharge" to "recharge",
        "medicine" to "medicine",
        "chaya" to "chaya",
    )

    private fun levenshtein(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        val prev = IntArray(b.length + 1) { it }
        val curr = IntArray(b.length + 1)
        for (i in 1..a.length) {
            curr[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                curr[j] = minOf(curr[j - 1] + 1, prev[j] + 1, prev[j - 1] + cost)
            }
            System.arraycopy(curr, 0, prev, 0, b.length + 1)
        }
        return prev[b.length]
    }

    /** Exact regex canonical match first, then Levenshtein fuzzy match for STT typos (e.g. "cigerette", "ciggerate", "cigrette"). */
    private fun findCanonicalSpec(text: String): CanonicalSpec? {
        val n = normalize(text)
        CANONICAL_ITEMS.firstOrNull { it.pattern.containsMatchIn(n) }?.let { return it }
        val tokens = n.lowercase(Locale.ROOT)
            .split(Regex("[^a-z]+"))
            .filter { it.length >= 4 }
        // Check 2-word phrase for "cold boost" variants first.
        for (i in 0 until tokens.size - 1) {
            val pair = "${tokens[i]} ${tokens[i + 1]}"
            if (levenshtein(pair, "cold boost") <= 2) {
                return CANONICAL_ITEMS.firstOrNull { it.canonical == "cold boost" }
            }
        }
        for (tok in tokens) {
            for ((target, canon) in FUZZY_LATIN_TARGETS) {
                if (target.contains(' ')) continue
                val maxDist = if (target.length >= 7) 2 else 1
                if (tok.length >= 5 && levenshtein(tok, target) <= maxDist) {
                    return CANONICAL_ITEMS.firstOrNull { it.canonical == canon }
                }
            }
        }
        return null
    }

    fun canonicalizeItem(raw: String): Triple<String, String, Boolean> {
        val n = normalize(raw)
        findCanonicalSpec(n)?.let { return Triple(it.canonical, it.category, it.uncountableDefault) }
        val cleaned = cleanItemName(n).lowercase(Locale.ROOT).ifEmpty {
            n.lowercase(Locale.ROOT)
                .replace(Regex("[^\\p{L}\\p{M}\\p{N}\\s]+"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
                .ifEmpty { "other" }
        }
        return Triple(cleaned, detectCategory(cleaned), false)
    }

    fun detectCategory(text: String): String {
        for ((cat, re) in CATEGORY_RULES) {
            if (re.containsMatchIn(text)) return cat
        }
        return "other"
    }

    private fun displayItem(canonical: String, useMl: Boolean): String = canonical

    private fun formatQty(qty: Double): String =
        if (qty == qty.toLong().toDouble()) qty.toLong().toString()
        else String.format(Locale.US, "%.2f", qty).trimEnd('0').trimEnd('.')

    fun formatAmount(amount: Double): String {
        return if (amount == amount.toLong().toDouble()) {
            amount.toLong().toString()
        } else {
            String.format(Locale.US, "%.2f", amount)
        }
    }

    // ------------------------------------------------------------ persistence

    private fun readAllRaw(context: Context): MutableList<ExpenseItem> {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_ITEMS, "[]") ?: "[]"
        val arr = try { JSONArray(raw) } catch (_: Exception) { JSONArray() }
        val out = mutableListOf<ExpenseItem>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id", "").ifEmpty { UUID.randomUUID().toString().take(8) }
            val amt = o.optDouble("amount", 0.0).coerceAtLeast(0.0)
            val ts = o.optLong("timestamp", o.optLong("ts", System.currentTimeMillis()))
            val expDate = o.optString("expense_date", o.optString("date", expenseDateForTs(ts)))
                .ifEmpty { expenseDateForTs(ts) }
            val note = o.optString("note", "").trim()
            val storedCanon = o.optString("item_canonical", "").trim()
            val (canon, inferredCat, uncountable) = if (storedCanon.isNotEmpty()) {
                Triple(storedCanon, o.optString("category", "other").ifEmpty { "other" }, storedCanon == "petrol")
            } else {
                canonicalizeItem(note.ifEmpty { o.optString("category", "other") })
            }
            val orig = o.optString("item_original", note).ifEmpty { canon }
            val qtyVal: Double? = when {
                o.has("qty") && o.isNull("qty") -> null
                o.has("qty") -> o.optDouble("qty", 1.0)
                uncountable -> null
                else -> 1.0
            }
            val unit = o.optString("unit", "")
            val entryType = o.optString("type", TYPE_EXPENSE).trim().lowercase(Locale.ROOT)
                .let { if (it == TYPE_INCOME) TYPE_INCOME else TYPE_EXPENSE }
            out.add(
                ExpenseItem(
                    id = id,
                    amount = amt,
                    category = o.optString("category", inferredCat).ifEmpty { inferredCat },
                    date = expDate,
                    note = note.ifEmpty { canon },
                    ts = ts,
                    itemCanonical = canon,
                    itemOriginal = orig,
                    qty = qtyVal,
                    unit = unit,
                    type = entryType,
                )
            )
        }
        return out
    }

    private fun writeAllRaw(context: Context, items: List<ExpenseItem>) {
        val arr = JSONArray()
        for (it in items.sortedByDescending { it.ts }) {
            val o = JSONObject()
                .put("id", it.id)
                .put("type", if (it.type == TYPE_INCOME) TYPE_INCOME else TYPE_EXPENSE)
                .put("item_canonical", it.itemCanonical.ifEmpty { it.note })
                .put("item_original", it.itemOriginal.ifEmpty { it.note })
                .put("unit", it.unit)
                .put("amount", it.amount)
                .put("category", it.category)
                .put("date", it.date)
                .put("expense_date", it.date)
                .put("note", it.note)
                .put("ts", it.ts)
                .put("timestamp", it.ts)
            if (it.qty == null) o.put("qty", JSONObject.NULL) else o.put("qty", it.qty)
            arr.put(o)
        }
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_ITEMS, arr.toString())
            .commit()
    }

    private fun markExpenseAction(context: Context) {
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_LAST_ACTION_TS, System.currentTimeMillis())
            .commit()
    }

    fun wasRecentExpenseAction(context: Context, windowMs: Long = 120_000L): Boolean {
        val ts = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getLong(KEY_LAST_ACTION_TS, 0L)
        return ts > 0L && (System.currentTimeMillis() - ts) <= windowMs
    }

    fun add(
        context: Context,
        amount: Double,
        category: String,
        note: String,
        date: String = todayStr(),
        type: String = TYPE_EXPENSE,
    ): ExpenseItem {
        val normType = if (type.trim().equals(TYPE_INCOME, ignoreCase = true)) TYPE_INCOME else TYPE_EXPENSE
        if (normType == TYPE_INCOME) {
            return addIncome(context, amount, note.trim().ifEmpty { "Varumaanam" }, note.trim(), date)
        }
        val (canon, inferredCat, uncountable) = canonicalizeItem(note.ifBlank { category })
        val cat = category.trim().lowercase(Locale.ROOT).ifEmpty { inferredCat }
        val qtyVal = if (uncountable) null else 1.0
        return addDetailed(
            context = context,
            itemCanonical = canon,
            itemOriginal = note.trim().ifEmpty { canon },
            qty = qtyVal,
            unit = "",
            amount = amount,
            category = cat,
            note = note.trim().ifEmpty { canon },
            date = date,
            type = TYPE_EXPENSE,
        )
    }

    fun addIncome(
        context: Context,
        amount: Double,
        sourceLabel: String,
        note: String = sourceLabel,
        date: String = todayStr(),
        ts: Long = System.currentTimeMillis(),
    ): ExpenseItem {
        val cleanSource = sourceLabel.trim().take(40).ifEmpty { "Varumaanam" }
        return addDetailed(
            context = context,
            itemCanonical = cleanSource.lowercase(Locale.ROOT),
            itemOriginal = cleanSource,
            qty = null,
            unit = "",
            amount = amount,
            category = TYPE_INCOME,
            note = note.trim().take(120).ifEmpty { cleanSource },
            date = date,
            ts = ts,
            type = TYPE_INCOME,
        )
    }

    fun addDetailed(
        context: Context,
        itemCanonical: String,
        itemOriginal: String,
        qty: Double?,
        unit: String,
        amount: Double,
        category: String,
        note: String,
        date: String = todayStr(),
        ts: Long = System.currentTimeMillis(),
        type: String = TYPE_EXPENSE,
    ): ExpenseItem {
        synchronized(lock) {
            val items = readAllRaw(context)
            val normType = if (type == TYPE_INCOME) TYPE_INCOME else TYPE_EXPENSE
            val expDate = date.ifBlank { expenseDateForTs(ts) }
            val canon = itemCanonical.trim().lowercase(Locale.ROOT).ifEmpty { if (normType == TYPE_INCOME) "varumaanam" else "other" }
            val cat = if (normType == TYPE_INCOME) TYPE_INCOME else category.trim().lowercase(Locale.ROOT).ifEmpty { detectCategory(canon) }
            val roundedAmt = Math.round(amount.coerceAtLeast(0.0) * 100.0) / 100.0
            val item = ExpenseItem(
                id = UUID.randomUUID().toString().take(8),
                amount = roundedAmt,
                category = cat,
                date = expDate,
                note = note.trim().take(120).ifEmpty { canon },
                ts = ts,
                itemCanonical = canon,
                itemOriginal = itemOriginal.trim().take(120).ifEmpty { canon },
                qty = qty,
                unit = unit.trim().lowercase(Locale.ROOT),
                type = normType,
            )
            items.add(item)
            writeAllRaw(context, items)
            if (normType == TYPE_EXPENSE) markExpenseAction(context)
            val log = if (normType == TYPE_INCOME) {
                "income:saved id=${item.id} source=${item.itemOriginal} amount=${formatAmount(item.amount)} date=${item.date}"
            } else {
                "expense:saved id=${item.id} item=${item.itemCanonical} qty=${item.qty ?: "null"} unit=${item.unit} amount=${formatAmount(item.amount)} cat=${item.category} date=${item.date}"
            }
            Log.i(TAG, log)
            LocalActivityLog.append(context, if (normType == TYPE_INCOME) "income_add" else "expense_add", log)
            return item
        }
    }

    /** Saves a batch of parsed expenses from one sentence, skipping exact duplicates within 10 seconds. */
    fun saveBatchWithDedup(context: Context, rawUtterance: String, parsed: List<ParsedExpense>, ts: Long = System.currentTimeMillis()): SaveBatchResult {
        synchronized(lock) {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val normUtt = normalize(rawUtterance).lowercase(Locale.ROOT)
            val lastUtt = prefs.getString(KEY_LAST_UTTERANCE, "").orEmpty()
            val lastTs = prefs.getLong(KEY_LAST_UTTERANCE_TS, 0L)
            if (normUtt.isNotEmpty() && normUtt == lastUtt && (ts - lastTs) in 0L..DEDUP_WINDOW_MS) {
                Log.i(TAG, "expense:dedup_skip utt=\"$normUtt\" dt=${ts - lastTs}ms")
                return SaveBatchResult(emptyList(), deduplicated = true)
            }
            val expDate = expenseDateForTs(ts)
            val saved = parsed.mapIndexed { idx, p ->
                addDetailed(
                    context = context,
                    itemCanonical = p.itemCanonical,
                    itemOriginal = p.itemOriginal,
                    qty = p.qty,
                    unit = p.unit,
                    amount = p.amount,
                    category = p.category,
                    note = p.note,
                    date = expDate,
                    ts = ts + idx, // preserve deterministic ordering
                )
            }
            prefs.edit()
                .putString(KEY_LAST_UTTERANCE, normUtt)
                .putLong(KEY_LAST_UTTERANCE_TS, ts)
                .commit()
            return SaveBatchResult(saved, deduplicated = false)
        }
    }

    fun update(
        context: Context,
        id: String,
        amount: Double,
        category: String,
        note: String,
        date: String,
        qty: Double? = null,
        ts: Long? = null,
        type: String? = null,
    ): Boolean {
        synchronized(lock) {
            val items = readAllRaw(context)
            val idx = items.indexOfFirst { it.id == id }
            if (idx < 0) return false
            val old = items[idx]
            val finalType = when {
                type.isNullOrBlank() -> old.type
                type.trim().equals(TYPE_INCOME, ignoreCase = true) -> TYPE_INCOME
                else -> TYPE_EXPENSE
            }
            if (finalType == TYPE_INCOME) {
                val srcLabel = note.trim().take(120).ifEmpty { old.itemOriginal.ifEmpty { "Varumaanam" } }
                items[idx] = old.copy(
                    type = TYPE_INCOME,
                    amount = if (amount >= 0) Math.round(amount * 100.0) / 100.0 else old.amount,
                    category = TYPE_INCOME,
                    note = srcLabel,
                    date = date.trim().ifEmpty { old.date },
                    itemCanonical = srcLabel.lowercase(Locale.ROOT),
                    itemOriginal = srcLabel,
                    qty = null,
                    ts = if (ts != null && ts > 0L) ts else old.ts,
                )
            } else {
                val (canon, inferredCat, _) = canonicalizeItem(note.ifBlank { old.itemCanonical })
                items[idx] = old.copy(
                    type = TYPE_EXPENSE,
                    amount = if (amount >= 0) Math.round(amount * 100.0) / 100.0 else old.amount,
                    category = category.trim().lowercase(Locale.ROOT).ifEmpty { inferredCat.ifEmpty { old.category } },
                    note = note.trim().take(120).ifEmpty { old.note },
                    date = date.trim().ifEmpty { old.date },
                    itemCanonical = if (note.isNotBlank()) canon else old.itemCanonical,
                    itemOriginal = if (note.isNotBlank()) note.trim().take(120) else old.itemOriginal,
                    qty = if (qty != null && qty >= 0.0) qty else old.qty,
                    ts = if (ts != null && ts > 0L) ts else old.ts,
                )
            }
            writeAllRaw(context, items)
            if (finalType == TYPE_EXPENSE) markExpenseAction(context)
            Log.i(TAG, "${finalType}:updated id=$id amount=${formatAmount(items[idx].amount)} qty=${items[idx].qty ?: "null"}")
            LocalActivityLog.append(context, if (finalType == TYPE_INCOME) "income_edit" else "expense_edit", "id=$id amount=${formatAmount(items[idx].amount)} cat=${items[idx].category}")
            return true
        }
    }

    /**
     * Startup migration (idempotent): normalizes stored spelling variants in the expense DB
     * so breakdown always groups by canonical name:
     *   ciggerate/cigerette/cigrette/... -> Cigarette
     *   chaaya/chaya/chai/tea -> Chaya
     *   cold boos/cold boost/coldboost -> Cold Boost
     */
    fun migrateItemVariants(context: Context): Int {
        synchronized(lock) {
            val items = readAllRaw(context)
            if (items.isEmpty()) return 0
            val canonicalTitles = mapOf(
                "cigarette" to ("Cigarette" to "smoke"),
                "chaya" to ("Chaya" to "food"),
                "cold boost" to ("Cold Boost" to "food"),
            )
            var changed = 0
            val migrated = items.map { it ->
                if (it.type == TYPE_INCOME) return@map it
                val probe = "${it.itemCanonical} ${it.itemOriginal} ${it.note}".trim()
                val spec = findCanonicalSpec(probe)
                val target = spec?.canonical?.let { c -> canonicalTitles[c]?.let { Triple(c, it.first, it.second) } }
                if (target != null) {
                    val (canon, title, cat) = target
                    if (it.itemCanonical != canon || it.itemOriginal != title || it.note != canon || it.category != cat) {
                        changed += 1
                        it.copy(
                            itemCanonical = canon,
                            itemOriginal = title,
                            note = canon,
                            category = cat,
                        )
                    } else it
                } else it
            }
            if (changed > 0) {
                writeAllRaw(context, migrated)
                Log.i(TAG, "expense:migrated_variants count=$changed")
                LocalActivityLog.append(context, "expense_migrate", "migrated=$changed")
            }
            return changed
        }
    }

    fun applyAmountCorrection(
        context: Context,
        newAmount: Double,
        expectedOldAmount: Double? = null,
        targetCanonical: String? = null,
        newQty: Double? = null,
    ): EditAmountResult {
        synchronized(lock) {
            val all = readAllRaw(context).sortedByDescending { it.ts }.toMutableList()
            if (all.isEmpty()) return EditAmountResult(null, targetMissing = true)
            val today = todayStr()
            val targetIdx = if (!targetCanonical.isNullOrBlank()) {
                // Rule 3: Named item = edit THAT item's last expense entry ONLY. Never touch a different item or income.
                all.indexOfFirst { it.type != TYPE_INCOME && it.date == today && it.itemCanonical.equals(targetCanonical, ignoreCase = true) }
                    .takeIf { it >= 0 }
                    ?: all.indexOfFirst { it.type != TYPE_INCOME && it.itemCanonical.equals(targetCanonical, ignoreCase = true) }
            } else {
                // When no item is named, edit target is ALWAYS the last SAVED expense entry.
                all.indexOfFirst { it.type != TYPE_INCOME }
            }
            if (targetIdx < 0) return EditAmountResult(null, targetMissing = true)
            val old = all[targetIdx]
            val roundedNewAmt = Math.round(newAmount.coerceAtLeast(0.0) * 100.0) / 100.0
            val finalNewQty = newQty ?: old.qty
            val sameAmt = Math.abs(old.amount - roundedNewAmt) < 0.01
            val sameQty = (old.qty == null && finalNewQty == null) ||
                (old.qty != null && finalNewQty != null && Math.abs(old.qty - finalNewQty) < 0.01)
            if (sameAmt && sameQty) {
                val log = "expense:correct_already_same id=${old.id} item=${old.itemCanonical} qty=${old.qty ?: "null"} amount=${formatAmount(old.amount)}"
                Log.i(TAG, log)
                ReminderDebugLog.append(context, log)
                return EditAmountResult(
                    item = old,
                    oldAmount = old.amount,
                    newAmount = roundedNewAmt,
                    oldQty = old.qty,
                    newQty = finalNewQty,
                    alreadySame = true,
                )
            }
            val updated = old.copy(amount = roundedNewAmt, qty = finalNewQty)
            all[targetIdx] = updated
            writeAllRaw(context, all)
            markExpenseAction(context)
            val log = "expense:corrected id=${updated.id} item=${updated.itemCanonical} oldQty=${old.qty ?: "null"} newQty=${updated.qty ?: "null"} oldAmt=${formatAmount(old.amount)} newAmt=${formatAmount(updated.amount)}"
            Log.i(TAG, log)
            LocalActivityLog.append(context, "expense_correct", log)
            ReminderDebugLog.append(context, log)
            return EditAmountResult(
                item = updated,
                oldAmount = old.amount,
                newAmount = updated.amount,
                oldQty = old.qty,
                newQty = updated.qty,
                alreadySame = false,
            )
        }
    }

    /** Replaces ALL entries for an item on a date (default today) with ONE entry (Rule 1 SET_TOTAL). */
    fun replaceItemEntriesForDate(
        context: Context,
        canonical: String,
        original: String,
        qty: Double?,
        amount: Double,
        category: String,
        dateStr: String = todayStr(),
    ): SetTotalResult {
        synchronized(lock) {
            val all = readAllRaw(context)
            val matching = all.filter { it.date == dateStr && it.itemCanonical.equals(canonical, ignoreCase = true) }
            val oldTotal = matching.sumOf { it.amount }
            val kept = all.filterNot { it.date == dateStr && it.itemCanonical.equals(canonical, ignoreCase = true) }.toMutableList()
            val roundedAmt = Math.round(amount.coerceAtLeast(0.0) * 100.0) / 100.0
            val ts = System.currentTimeMillis()
            val cleanOrig = cleanItemName(original).ifEmpty { canonical }
            val replacement = ExpenseItem(
                id = UUID.randomUUID().toString().take(8),
                amount = roundedAmt,
                category = category.trim().lowercase(Locale.ROOT).ifEmpty { detectCategory(canonical) },
                date = dateStr,
                note = canonical,
                ts = ts,
                itemCanonical = canonical,
                itemOriginal = cleanOrig,
                qty = qty,
                unit = "",
            )
            kept.add(replacement)
            writeAllRaw(context, kept)
            markExpenseAction(context)
            val log = "expense:set_total item=$canonical replaced=${matching.size} oldTotal=${formatAmount(oldTotal)} newQty=${qty ?: "null"} newAmount=${formatAmount(roundedAmt)} date=$dateStr id=${replacement.id}"
            Log.i(TAG, log)
            LocalActivityLog.append(context, "expense_set_total", log)
            ReminderDebugLog.append(context, log)
            return SetTotalResult(replacement, matching.size, oldTotal)
        }
    }

    /** Renames ONLY the last saved entry's item name; keeps amount and qty untouched (Rule 2 RENAME). */
    fun renameLastEntry(context: Context, newNameRaw: String): RenameResult {
        synchronized(lock) {
            val all = readAllRaw(context).sortedByDescending { it.ts }.toMutableList()
            if (all.isEmpty()) return RenameResult(null)
            val old = all[0]
            val cleanedNew = cleanItemName(newNameRaw).ifEmpty { return RenameResult(null) }
            val (canon, cat, _) = canonicalizeItem(cleanedNew)
            val updated = old.copy(
                itemCanonical = canon,
                itemOriginal = cleanedNew,
                note = canon,
                category = cat,
            )
            all[0] = updated
            writeAllRaw(context, all)
            markExpenseAction(context)
            val log = "expense:renamed id=${updated.id} old=${old.itemCanonical} new=$canon orig=\"$cleanedNew\" amount=${formatAmount(updated.amount)}"
            Log.i(TAG, log)
            LocalActivityLog.append(context, "expense_rename", log)
            ReminderDebugLog.append(context, log)
            return RenameResult(updated, old.itemCanonical, canon)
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

    /** Deletes ALL expense entries matching an item canonical name in a date range (Rule 4 DB DELETE). */
    fun deleteItemInRange(context: Context, canonical: String, range: DateRange): DeleteItemResult {
        synchronized(lock) {
            val all = readAllRaw(context)
            val toDelete = all.filter {
                it.type != TYPE_INCOME &&
                    it.date >= range.startDate && it.date <= range.endDate &&
                    it.itemCanonical.equals(canonical, ignoreCase = true)
            }
            val kept = all.filterNot {
                it.type != TYPE_INCOME &&
                    it.date >= range.startDate && it.date <= range.endDate &&
                    it.itemCanonical.equals(canonical, ignoreCase = true)
            }
            if (toDelete.isNotEmpty()) {
                writeAllRaw(context, kept)
                markExpenseAction(context)
            }
            val log = "expense:deleted_item item=$canonical count=${toDelete.size} range=${range.startDate}..${range.endDate}"
            Log.i(TAG, log)
            LocalActivityLog.append(context, "expense_delete_item", log)
            ReminderDebugLog.append(context, log)
            return DeleteItemResult(canonical, toDelete.size, range)
        }
    }

    fun deleteLast(context: Context): ExpenseItem? {
        synchronized(lock) {
            val items = readAllRaw(context).sortedByDescending { it.ts }
            if (items.isEmpty()) return null
            val target = items.first()
            val kept = items.drop(1)
            writeAllRaw(context, kept)
            val log = "expense:deleted_last id=${target.id} item=${target.itemCanonical} amount=${formatAmount(target.amount)} date=${target.date}"
            Log.i(TAG, log)
            LocalActivityLog.append(context, "expense_delete_last", log)
            ReminderDebugLog.append(context, log)
            return target
        }
    }

    /**
     * Removes the most recent financial entry TODAY (income OR expense, whichever has latest ts).
     * Never touches account balance set/add history or debts.
     */
    fun undoLastFinancialToday(context: Context): ExpenseItem? {
        synchronized(lock) {
            val today = todayStr()
            val items = readAllRaw(context).sortedByDescending { it.ts }
            val targetIdx = items.indexOfFirst { it.date == today }
            if (targetIdx < 0) return null
            val target = items[targetIdx]
            val kept = items.toMutableList().apply { removeAt(targetIdx) }
            writeAllRaw(context, kept)
            val log = "undo:removed id=${target.id} type=${target.type} item=${target.itemOriginal} amount=${formatAmount(target.amount)} date=${target.date}"
            Log.i(TAG, log)
            LocalActivityLog.append(context, "money_undo", log)
            ReminderDebugLog.append(context, log)
            return target
        }
    }

    private val UNDO_ENTRY_RE = Regex(
        "^\\s*(?:undo(?:\\s+(?:last|that|it|entry|expense|income|cheyy\\w*))?|revert(?:\\s+(?:last|that|entry))?|athu\\s+(?:delete|remove|cancel|kalay\\w*|maatt\\w*|maat\\w*)(?:\\s+cheyy\\w*)?|ithu\\s+(?:delete|remove|cancel|kalay\\w*|maatt\\w*|maat\\w*)(?:\\s+cheyy\\w*)?|last\\s+entry\\s+(?:maatt\\w*|maat\\w*|delete|remove|kalay\\w*|undo)(?:\\s+cheyy\\w*)?|thetti\\s*poyi\\s+(?:maatt\\w*|maat\\w*|delete|kalay\\w*)(?:\\s+cheyy\\w*)?|തെറ്റിപ്പോയി\\s*(?:മാറ്റൂ|മാറ്റ്|ഡിലീറ്റ്|കളയൂ)(?:\\s*ചെയ്യൂ)?|അത്\\s*(?:ഡിലീറ്റ്|കളയൂ|കളയുക|മാറ്റൂ|മാറ്റ്)(?:\\s*ചെയ്യൂ|\\s*ചെയ്യ്|\\s*ചെയ്)?|ഇത്\\s*(?:ഡിലീറ്റ്|കളയൂ|മാറ്റൂ|മാറ്റ്)(?:\\s*ചെയ്യൂ|\\s*ചെയ്യ്)?|അവസാന\\s*എൻട്രി\\s*(?:മാറ്റൂ|മാറ്റ്|ഡിലീറ്റ്|കളയൂ)|ലാസ്റ്റ്\\s*എൻട്രി\\s*(?:മാറ്റൂ|മാറ്റ്|ഡിലീറ്റ്|കളയൂ)|അൺഡു)\\s*[.!?]*\\s*$",
        RegexOption.IGNORE_CASE
    )

    fun isUndoQuery(raw: String, matchText: String = raw): Boolean {
        val n = normalize(raw)
        if (n.isEmpty()) return false
        // Guard against Malayalam question particle "undo?" ("ഉണ്ടോ?") in e.g. "balance undo?", "kadam undo?", "chaya undo?".
        if (n.endsWith("?") && Regex("\\b(?:balance|account|kadam|chaya|reminder|alarm|timer|battery|charge)\\b", RegexOption.IGNORE_CASE).containsMatchIn(n)) {
            return false
        }
        return UNDO_ENTRY_RE.matches(n) || UNDO_ENTRY_RE.matches(normalize(matchText))
    }

    fun spokenUndoResult(context: Context, removed: ExpenseItem?, useMl: Boolean): String {
        if (removed == null) {
            return if (useMl) "മാറ്റാൻ ഒന്നുമില്ല." else "Maattan onnumilla."
        }
        val amtStr = formatAmount(removed.amount)
        val baakkiStr = formatAmount(balanceForDate(context))
        val rawName = removed.itemOriginal.ifBlank { removed.itemCanonical.ifBlank { removed.note } }.trim()
        val label = if (rawName.all { it.code < 128 }) {
            rawName.replaceFirstChar { it.uppercaseChar() }
        } else {
            rawName
        }
        return if (removed.type == TYPE_INCOME) {
            if (useMl) "മാറ്റി: വരുമാനം $label $amtStr രൂപ. ബാക്കി ഇപ്പോൾ $baakkiStr."
            else "Maatti: Varumaanam $label $amtStr roopa. Baakki ippo $baakkiStr."
        } else {
            if (useMl) "മാറ്റി: ചിലവ് $label $amtStr രൂപ. ബാക്കി ഇപ്പോൾ $baakkiStr."
            else "Maatti: Chilavu $label $amtStr roopa. Baakki ippo $baakkiStr."
        }
    }

    fun verifyExists(context: Context, id: String): Boolean =
        synchronized(lock) { readAllRaw(context).any { it.id == id } }

    fun hasAnyExpenseToday(context: Context): Boolean =
        synchronized(lock) { readAllRaw(context).any { it.type != TYPE_INCOME && it.date == todayStr() } }

    // ------------------------------------------------------------ sanity guard & pending confirm (Rule 7)

    fun findSanityGuardViolation(parsed: List<ParsedExpense>): ParsedExpense? =
        parsed.firstOrNull { p ->
            val q = p.qty ?: return@firstOrNull false
            q > MAX_COUNTABLE_QTY && (p.category == "food" || p.category == "smoke" || p.itemCanonical in setOf("chaya", "cigarette", "food", "biriyani", "cold boost"))
        }

    fun savePendingConfirm(context: Context, rawUtterance: String, items: List<ParsedExpense>, flagged: ParsedExpense) {
        val arr = JSONArray()
        for (p in items) {
            val o = JSONObject()
                .put("amount", p.amount)
                .put("category", p.category)
                .put("note", p.note)
                .put("itemCanonical", p.itemCanonical)
                .put("itemOriginal", p.itemOriginal)
                .put("unit", p.unit)
            if (p.qty == null) o.put("qty", JSONObject.NULL) else o.put("qty", p.qty)
            arr.put(o)
        }
        val fo = JSONObject()
            .put("amount", flagged.amount)
            .put("category", flagged.category)
            .put("note", flagged.note)
            .put("itemCanonical", flagged.itemCanonical)
            .put("itemOriginal", flagged.itemOriginal)
            .put("unit", flagged.unit)
        if (flagged.qty == null) fo.put("qty", JSONObject.NULL) else fo.put("qty", flagged.qty)
        val root = JSONObject()
            .put("raw", rawUtterance)
            .put("ts", System.currentTimeMillis())
            .put("items", arr)
            .put("flagged", fo)
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_PENDING_CONFIRM, root.toString())
            .commit()
    }

    fun getPendingConfirm(context: Context): PendingHighQtyConfirm? {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_PENDING_CONFIRM, null) ?: return null
        return try {
            val root = JSONObject(raw)
            val ts = root.optLong("ts", 0L)
            if (System.currentTimeMillis() - ts > PENDING_CONFIRM_TTL_MS) {
                clearPendingConfirm(context)
                return null
            }
            fun parseObj(o: JSONObject): ParsedExpense {
                val q: Double? = if (o.has("qty") && o.isNull("qty")) null else o.optDouble("qty", 1.0)
                return ParsedExpense(
                    amount = o.optDouble("amount", 0.0),
                    category = o.optString("category", "other"),
                    note = o.optString("note", "other"),
                    itemCanonical = o.optString("itemCanonical", "other"),
                    itemOriginal = o.optString("itemOriginal", "other"),
                    qty = q,
                    unit = o.optString("unit", ""),
                )
            }
            val arr = root.optJSONArray("items") ?: JSONArray()
            val list = (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.let(::parseObj) }
            val flagged = root.optJSONObject("flagged")?.let(::parseObj) ?: return null
            PendingHighQtyConfirm(root.optString("raw", ""), list, flagged, ts)
        } catch (_: Exception) {
            clearPendingConfirm(context)
            null
        }
    }

    fun clearPendingConfirm(context: Context) {
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_PENDING_CONFIRM)
            .commit()
    }

    fun isConfirmYes(text: String): Boolean = CONFIRM_YES_RE.matches(normalize(text))
    fun isConfirmNo(text: String): Boolean = CONFIRM_NO_RE.matches(normalize(text))

    fun lastUnitPriceForItem(context: Context, canonical: String): Double {
        unitPriceForItem(context, canonical)?.let { return it }
        synchronized(lock) {
            val last = readAllRaw(context)
                .filter { it.type != TYPE_INCOME && it.itemCanonical.equals(canonical, ignoreCase = true) && it.amount > 0.0 }
                .maxByOrNull { it.ts } ?: return 0.0
            val q = (last.qty ?: 1.0).takeIf { it > 0.0 } ?: 1.0
            return Math.round((last.amount / q) * 100.0) / 100.0
        }
    }

    /** Expense-only total for a date (income rows excluded). */
    fun totalForDate(context: Context, dateStr: String = todayStr()): Double =
        synchronized(lock) { readAllRaw(context).filter { it.type != TYPE_INCOME && it.date == dateStr }.sumOf { it.amount } }

    /** Income-only total for a date. */
    fun incomeForDate(context: Context, dateStr: String = todayStr()): Double =
        synchronized(lock) { readAllRaw(context).filter { it.type == TYPE_INCOME && it.date == dateStr }.sumOf { it.amount } }

    /** Net balance (income - expense) for a date. */
    fun balanceForDate(context: Context, dateStr: String = todayStr()): Double =
        Math.round((incomeForDate(context, dateStr) - totalForDate(context, dateStr)) * 100.0) / 100.0

    /** Expense-only entries for a date. */
    fun itemsForDate(context: Context, dateStr: String = todayStr()): List<ExpenseItem> =
        synchronized(lock) { readAllRaw(context).filter { it.type != TYPE_INCOME && it.date == dateStr }.sortedBy { it.ts } }

    /** Expense-only entries in a date range. */
    fun itemsInRange(context: Context, range: DateRange): List<ExpenseItem> =
        synchronized(lock) {
            readAllRaw(context)
                .filter { it.type != TYPE_INCOME && it.date >= range.startDate && it.date <= range.endDate }
                .sortedBy { it.ts }
        }

    /** Income-only entries in a date range. */
    fun incomeItemsInRange(context: Context, range: DateRange): List<ExpenseItem> =
        synchronized(lock) {
            readAllRaw(context)
                .filter { it.type == TYPE_INCOME && it.date >= range.startDate && it.date <= range.endDate }
                .sortedBy { it.ts }
        }

    fun incomeForRange(context: Context, range: DateRange): Double =
        incomeItemsInRange(context, range).sumOf { it.amount }

    fun allItemsInRange(context: Context, range: DateRange): List<ExpenseItem> =
        synchronized(lock) {
            readAllRaw(context)
                .filter { it.date >= range.startDate && it.date <= range.endDate }
                .sortedBy { it.ts }
        }

    fun weekItems(context: Context): List<ExpenseItem> =
        itemsInRange(context, DateRange(weekStartStr(), todayStr(), "ഈ ആഴ്ച", "This week"))

    fun monthlySummaryJson(context: Context, monthPrefix: String = currentMonthStr()): JSONObject {
        synchronized(lock) {
            val all = readAllRaw(context)
            val filteredAll = all.filter { it.date.startsWith(monthPrefix) }
            val filteredExp = filteredAll.filter { it.type != TYPE_INCOME }
            val filteredInc = filteredAll.filter { it.type == TYPE_INCOME }
            val total = filteredExp.sumOf { it.amount }
            val incomeTotal = filteredInc.sumOf { it.amount }
            val byCat = linkedMapOf<String, Double>()
            val byDay = linkedMapOf<String, Double>()
            val byDayInc = linkedMapOf<String, Double>()
            for (it in filteredExp) {
                byCat[it.category] = (byCat[it.category] ?: 0.0) + it.amount
                byDay[it.date] = (byDay[it.date] ?: 0.0) + it.amount
            }
            for (it in filteredInc) {
                byDayInc[it.date] = (byDayInc[it.date] ?: 0.0) + it.amount
            }
            val catsArr = JSONArray()
            byCat.entries.sortedByDescending { it.value }.forEach { (k, v) ->
                catsArr.put(JSONObject().put("category", k).put("total", Math.round(v * 100.0) / 100.0))
            }
            val dailyArr = JSONArray()
            byDay.entries.sortedByDescending { it.key }.forEach { (d, v) ->
                dailyArr.put(JSONObject().put("date", d).put("total", Math.round(v * 100.0) / 100.0))
            }
            val dailyIncArr = JSONArray()
            byDayInc.entries.sortedByDescending { it.key }.forEach { (d, v) ->
                dailyIncArr.put(JSONObject().put("date", d).put("total", Math.round(v * 100.0) / 100.0))
            }
            val itemsArr = JSONArray()
            for (it in filteredAll.sortedByDescending { it.ts }) {
                val o = JSONObject()
                    .put("id", it.id)
                    .put("type", if (it.type == TYPE_INCOME) TYPE_INCOME else TYPE_EXPENSE)
                    .put("item_canonical", it.itemCanonical)
                    .put("item_original", it.itemOriginal)
                    .put("unit", it.unit)
                    .put("amount", it.amount)
                    .put("category", it.category)
                    .put("date", it.date)
                    .put("expense_date", it.date)
                    .put("note", it.note)
                    .put("ts", it.ts)
                    .put("timestamp", it.ts)
                if (it.qty == null) o.put("qty", JSONObject.NULL) else o.put("qty", it.qty)
                itemsArr.put(o)
            }
            val today = todayStr()
            val todayTotal = Math.round(all.filter { it.type != TYPE_INCOME && it.date == today }.sumOf { it.amount } * 100.0) / 100.0
            val todayIncome = Math.round(all.filter { it.type == TYPE_INCOME && it.date == today }.sumOf { it.amount } * 100.0) / 100.0
            val roundedExp = Math.round(total * 100.0) / 100.0
            val roundedInc = Math.round(incomeTotal * 100.0) / 100.0
            return JSONObject()
                .put("month", monthPrefix)
                .put("total", roundedExp)
                .put("incomeTotal", roundedInc)
                .put("balance", Math.round((roundedInc - roundedExp) * 100.0) / 100.0)
                .put("todayTotal", todayTotal)
                .put("todayIncome", todayIncome)
                .put("todayBalance", Math.round((todayIncome - todayTotal) * 100.0) / 100.0)
                .put("count", filteredExp.size)
                .put("incomeCount", filteredInc.size)
                .put("categories", catsArr)
                .put("dailyTotals", dailyArr)
                .put("dailyIncomeTotals", dailyIncArr)
                .put("items", itemsArr)
        }
    }

    // ------------------------------------------------------------ query & intent detectors

    fun hasCorrectionWord(raw: String): Boolean =
        CORRECTION_WORDS_RE.containsMatchIn(normalize(raw))

    fun isProfitQuery(text: String, matchText: String = text): Boolean =
        PROFIT_QUERY_RE.containsMatchIn(text) || PROFIT_QUERY_RE.containsMatchIn(matchText)

    fun isDeleteLastQuery(text: String, matchText: String = text): Boolean {
        if (DELETE_LAST_RE.containsMatchIn(text) || DELETE_LAST_RE.containsMatchIn(matchText)) return true
        val l = matchText.lowercase(Locale.ROOT)
        val hasLast = l.contains("last") || l.contains("avasana") || text.contains("അവസാന") || text.contains("ലാസ്റ്റ്")
        val hasDel = l.contains("delete") || l.contains("remove") || l.contains("cancel") || l.contains("ozhivakk") || l.contains("kalay") || text.contains("ഡിലീറ്റ്") || text.contains("കളയ")
        val hasExp = l.contains("chilav") || l.contains("chelav") || l.contains("expense") || l.contains("save") || text.contains("ചിലവ്") || text.contains("ചെലവ്") || text.contains("സേവ്")
        return hasLast && hasDel && hasExp
    }

    data class DeleteItemRequest(val canonical: String, val range: DateRange)

    /** Detects "Cigarette ellam delete cheyy", "Cold Boos delete cheyy", "biriyani delete". */
    fun parseDeleteItem(context: Context, raw: String, matchText: String = raw): DeleteItemRequest? {
        val text = normalize(raw)
        if (text.isEmpty() || BLOCK_NON_EXPENSE_RE.containsMatchIn(text)) return null
        if (!DELETE_VERB_RE.containsMatchIn(text) && !DELETE_VERB_RE.containsMatchIn(matchText)) return null
        if (isUndoQuery(text, matchText)) return null
        if (isDeleteLastQuery(text, matchText)) return null
        if (Regex("\\b(?:reminders?|alarms?|timers?|memory|memories|chat)\\b|റിമൈൻഡ|അലാം|അലാറം|ടൈമർ|ഓർമ്മ", RegexOption.IGNORE_CASE).containsMatchIn(matchText)) return null
        val range = parseDateRange(text, matchText)
        findCanonicalSpec(text)?.let { return DeleteItemRequest(it.canonical, range) }
        val cleaned = cleanItemName(text).lowercase(Locale.ROOT)
        if (cleaned.length >= 2) {
            val matchDb = synchronized(lock) {
                readAllRaw(context).firstOrNull {
                    it.itemCanonical.equals(cleaned, ignoreCase = true) ||
                        it.itemOriginal.equals(cleaned, ignoreCase = true)
                }?.itemCanonical
            }
            if (matchDb != null) return DeleteItemRequest(matchDb, range)
            return DeleteItemRequest(cleaned, range)
        }
        return null
    }

    fun isTodayListQuery(text: String, matchText: String = text): Boolean {
        if (Regex("\\b(?:reminders?|alarms?)\\b|റിമൈൻഡ|അലാം|അലാറം", RegexOption.IGNORE_CASE).containsMatchIn(matchText)) return false
        if (TODAY_LIST_RE.containsMatchIn(text) || TODAY_LIST_RE.containsMatchIn(matchText)) return true
        val l = matchText.lowercase(Locale.ROOT)
        return (l.contains("innathe") || l.contains("today") || text.contains("ഇന്നത്തെ")) &&
            (l.contains("list") || text.contains("ലിസ്റ്റ്"))
    }

    fun isWeekQuery(text: String, matchText: String = text): Boolean {
        if (parseItemQuery(text, matchText) != null) return false
        if (WEEK_QUERY_RE.containsMatchIn(text) || WEEK_QUERY_RE.containsMatchIn(matchText)) {
            val l = matchText.lowercase(Locale.ROOT)
            return l.contains("chilav") || l.contains("chelav") || l.contains("expense") || l.contains("ethra") || l.contains("total") ||
                text.contains("ചിലവ") || text.contains("ചെലവ") || text.contains("എത്ര")
        }
        return false
    }

    fun isTodayQuery(text: String, matchText: String = text): Boolean {
        if (isProfitQuery(text, matchText)) return false
        if (parseItemQuery(text, matchText) != null) return false
        if (Regex("\\b(?:maasam|month|aazhch|week|innale|yesterday)\\b|മാസം|ആഴ്ച|ഇന്നലെ", RegexOption.IGNORE_CASE).containsMatchIn(matchText)) return false
        if (TODAY_QUERY_RE.containsMatchIn(text) || TODAY_QUERY_RE.containsMatchIn(matchText)) return true
        val l = matchText.lowercase(Locale.ROOT)
        return (l.contains("innathe") || l.contains("innu") || l.contains("today") || text.contains("ഇന്നത്തെ") || text.contains("ഇന്ന്")) &&
            (l.contains("chilav") || l.contains("chelav") || l.contains("expense") || l.contains("total") || text.contains("ചിലവ") || text.contains("ചെലവ") || text.contains("ആകെ")) &&
            (l.contains("ethra") || l.contains("total") || l.contains("aayi") || text.contains("എത്ര") || text.contains("ആകെ"))
    }

    fun isMonthlyQuery(text: String): Boolean {
        if (isProfitQuery(text) || isWeekQuery(text) || isTodayQuery(text) || isTodayListQuery(text) || isDeleteLastQuery(text)) return false
        if (parseItemQuery(text) != null) return false
        if (MONTHLY_QUERY_RE.containsMatchIn(text)) return true
        val lower = text.lowercase(Locale.ROOT)
        return (lower.contains("chilav") || lower.contains("chelav") || lower.contains("expense") || text.contains("ചിലവ്") || text.contains("ചെലവ്")) &&
            (lower.contains("ethra") || lower.contains("total") || lower.contains("summary") || lower.contains("maasam") || lower.contains("month") || text.contains("എത്ര") || text.contains("മാസം"))
    }

    data class ItemQuery(val canonical: String, val range: DateRange)

    /**
     * Detects item-specific queries (BUG 1):
     *   - Explicit question cue: "Ethra cigarette", "Chaya ethra", "Innu petrol ethra?"
     *   - Date prefix + item with NO verb/qty/amount: "Innathe chaya", "Innu cigarette" -> QUERY_ITEM, NEVER save!
     */
    fun parseItemQuery(text: String, matchText: String = text, context: Context? = null): ItemQuery? {
        if (BLOCK_NON_EXPENSE_RE.containsMatchIn(text) || isProfitQuery(text, matchText)) return null
        val n = normalize(text)
        val hasQuestionCue = QUESTION_CUE_RE.containsMatchIn(n) || QUESTION_CUE_RE.containsMatchIn(matchText)
        val hasDatePrefix = QUERY_DATE_PREFIX_RE.containsMatchIn(n) || QUERY_DATE_PREFIX_RE.containsMatchIn(matchText)
        val hasSaveSignal = CONSUME_OR_SPEND_VERB_RE.containsMatchIn(n) ||
            QTY_WORD_CUE_RE.containsMatchIn(n) ||
            AMOUNT_WITH_CURRENCY_RE.containsMatchIn(n) ||
            ANY_NUMBER_RE.containsMatchIn(n) ||
            CORRECTION_WORDS_RE.containsMatchIn(n) ||
            DELETE_VERB_RE.containsMatchIn(n)
        if (!hasQuestionCue && !(hasDatePrefix && !hasSaveSignal)) return null
        findCanonicalSpec(n)?.let { return ItemQuery(it.canonical, parseDateRange(n, matchText)) }
        // Fallback: check existing DB item names so custom items (e.g. "samosa") also return DB truth.
        if (context != null) {
            val lower = n.lowercase(Locale.ROOT)
            val matchedDb = synchronized(lock) {
                readAllRaw(context).map { it.itemCanonical }.distinct()
                    .firstOrNull { it.length >= 2 && lower.contains(it.lowercase(Locale.ROOT)) }
            }
            if (matchedDb != null) return ItemQuery(matchedDb, parseDateRange(n, matchText))
        }
        return null
    }

    data class RepeatItemRequest(val canonical: String, val original: String, val qty: Double)

    /** Detects "Oru chaya koodi" / "ഒരു ചായ കൂടി" / "2 cigarette koodi". */
    fun parseRepeatItem(raw: String): RepeatItemRequest? {
        val text = normalize(raw)
        if (text.isEmpty() || BLOCK_NON_EXPENSE_RE.containsMatchIn(text) || QUESTION_CUE_RE.containsMatchIn(text)) return null
        if (CORRECTION_WORDS_RE.containsMatchIn(text) || DELETE_VERB_RE.containsMatchIn(text)) return null
        if (!REPEAT_ITEM_RE.containsMatchIn(text)) return null
        val withNums = replaceWordNumbers(text)
        val spec = findCanonicalSpec(text) ?: return null
        val qtyMatch = ANY_NUMBER_RE.find(withNums)
        val qty = qtyMatch?.groupValues?.get(1)?.toDoubleOrNull()?.takeIf { it > 0.0 && it <= 50.0 } ?: 1.0
        return RepeatItemRequest(spec.canonical, spec.canonical, qty)
    }

    /** Detects "Cold boost ennanu" / "പേര് cold boost എന്നാണ്" (rename last saved entry item name ONLY; amount unchanged). */
    fun parseRenameLast(context: Context, raw: String): String? {
        val text = normalize(raw)
        if (text.isEmpty() || BLOCK_NON_EXPENSE_RE.containsMatchIn(text)) return null
        if (TIME_CLOCK_GUARD_RE.containsMatchIn(text)) return null
        if (!RENAME_CUE_RE.containsMatchIn(text)) return null
        if (ANY_NUMBER_RE.containsMatchIn(text) || AMOUNT_WITH_CURRENCY_RE.containsMatchIn(text)) return null
        if (EDIT_VERB_RE.containsMatchIn(text) || DELETE_VERB_RE.containsMatchIn(text) || SET_TOTAL_CUE_RE.containsMatchIn(text)) return null
        if (!hasAnyExpenseToday(context) && !wasRecentExpenseAction(context)) return null
        val cleaned = cleanItemName(text)
        if (cleaned.length < 2) return null
        return cleaned
    }

    data class SetItemTotalRequest(
        val canonical: String,
        val original: String,
        val category: String,
        val qty: Double?,
        val amount: Double,
    )

    /** Detects "Cigarette 2 ennam ullu athaanu 26 roopa" -> REPLACE today's entries for that item with qty=2, amount=26. */
    fun parseSetItemTotal(context: Context, raw: String): SetItemTotalRequest? {
        val text = normalize(raw)
        if (text.isEmpty() || BLOCK_NON_EXPENSE_RE.containsMatchIn(text) || TIME_CLOCK_GUARD_RE.containsMatchIn(text)) return null
        if (!SET_TOTAL_CUE_RE.containsMatchIn(text)) return null
        if (DELETE_VERB_RE.containsMatchIn(text)) return null
        val preNorm = normalizeRateWords(normalizeQuantityWords(text))
        val withNums = replaceWordNumbers(preNorm)
        val matchedSpec = findCanonicalSpec(text)
        val canonical: String
        val category: String
        val uncountable: Boolean
        if (matchedSpec != null) {
            canonical = matchedSpec.canonical
            category = matchedSpec.category
            uncountable = matchedSpec.uncountableDefault
        } else {
            val cleaned = cleanItemName(text).lowercase(Locale.ROOT)
            if (cleaned.length < 2) return null
            val t = canonicalizeItem(cleaned)
            canonical = t.first; category = t.second; uncountable = t.third
        }
        var work = withNums
        var explicitQty: Double? = null
        QTY_ENNAM_RE.find(work)?.let { m ->
            val q = m.groupValues[1].toDoubleOrNull()
            if (q != null && q in 0.5..100.0) explicitQty = q
            work = work.replace(m.value, " ")
        }
        val amtMatch = AMOUNT_WITH_CURRENCY_RE.find(work)
        val explicitAmt = amtMatch?.let { m -> m.groupValues[1].ifEmpty { m.groupValues[2] }.toDoubleOrNull() }
        if (amtMatch != null) work = work.replace(amtMatch.value, " ")
        val rem = ANY_NUMBER_RE.findAll(work).mapNotNull { it.groupValues[1].toDoubleOrNull() }.toList()

        val defaultRate = unitPriceForItem(context, canonical)
        val qty: Double?
        val amount: Double
        when {
            uncountable -> {
                qty = null
                amount = explicitAmt ?: rem.lastOrNull() ?: return null
            }
            explicitQty != null && explicitAmt != null -> {
                qty = explicitQty
                amount = explicitAmt
            }
            explicitAmt != null -> {
                qty = rem.firstOrNull { it in 1.0..50.0 } ?: 1.0
                amount = explicitAmt
            }
            explicitQty != null -> {
                qty = explicitQty
                val unit = rem.singleOrNull()?.takeIf { it > 0.0 } ?: defaultRate ?: lastUnitPriceForItem(context, canonical)
                amount = unit * explicitQty!!
            }
            rem.size >= 2 -> {
                qty = rem[0].takeIf { it in 1.0..50.0 } ?: 1.0
                amount = rem.last()
            }
            rem.size == 1 && defaultRate != null && rem[0] in 1.0..20.0 -> {
                qty = rem[0]
                amount = defaultRate * rem[0]
            }
            else -> return null
        }
        if (amount < 0.0 || amount > 500_000.0) return null
        val cleanOrig = cleanItemName(text).ifEmpty { canonical }
        return SetItemTotalRequest(canonical, cleanOrig, category, qty, Math.round(amount * 100.0) / 100.0)
    }

    data class AmountCorrection(
        val expectedOld: Double?,
        val newAmount: Double,
        val targetCanonical: String? = null,
        val newQty: Double? = null,
    )

    /**
     * Detects correction/edit intents BEFORE save & LLM (BUG 3):
     *   - "50 alla 13" -> edit last saved entry to 13 (if already 13, reports already 13!)
     *   - "13 cigarette alla, 13 roopayude 2 cigarette aanu" -> target=cigarette ONLY, qty=2, amount=26!
     *   - "Cigarette alla, 2 cigarette aanu" -> target=cigarette ONLY, qty=2, amount=26 (2*13)!
     *   - "26 cigarette alla 26 roopayanu" -> target=cigarette ONLY, qty stays, amount=26!
     *   - "cold boost 50 alla 40" -> target=cold boost ONLY, amount=40!
     */
    fun parseAmountCorrection(context: Context, raw: String): AmountCorrection? {
        val rawNorm = normalize(raw)
        if (rawNorm.isEmpty() || BLOCK_NON_EXPENSE_RE.containsMatchIn(rawNorm)) return null
        if (TIME_CLOCK_GUARD_RE.containsMatchIn(rawNorm)) return null
        if (DELETE_VERB_RE.containsMatchIn(rawNorm)) return null
        if (SET_TOTAL_CUE_RE.containsMatchIn(rawNorm)) return null

        val text = replaceWordNumbers(normalizeRateWords(normalizeQuantityWords(rawNorm)))

        // Detect optional named item target (using fuzzy canonical matching!).
        val namedSpec = findCanonicalSpec(rawNorm)
        val targetCanonical = namedSpec?.canonical
        val defaultRate = targetCanonical?.let { unitPriceForItem(context, it) }

        // 1. "change/update/make last to 15"
        CHANGE_LAST_EXPENSE_RE.matchEntire(text)?.let { m ->
            val newAmt = m.groupValues[1].toDoubleOrNull() ?: return@let
            if (newAmt in 0.0..500_000.0) return AmountCorrection(null, newAmt, targetCanonical)
        }

        // 2. Must contain an explicit edit/correction word (alla, athalla, edit, maattu, sheriyaakku).
        if (!EDIT_VERB_RE.containsMatchIn(text)) return null

        // Split on "alla / athalla / അല്ല / അതല്ല" so left = old hint, right = NEW qty/rate/amount.
        val allaParts = text.split(Regex("\\b(?:athalla|alla+|not)\\b|അതല്ല|അല്ല", RegexOption.IGNORE_CASE), limit = 2)
        if (allaParts.size == 2) {
            val left = allaParts[0]
            val right = allaParts[1].trim()
            val oldAmt = ANY_NUMBER_RE.find(left)?.groupValues?.get(1)?.toDoubleOrNull()

            var rw = right
            var rQty: Double? = null
            QTY_ENNAM_RE.find(rw)?.let { m ->
                val q = m.groupValues[1].toDoubleOrNull()
                if (q != null && q in 0.5..100.0) rQty = q
                rw = rw.replace(m.value, " ")
            }
            var rRate: Double? = null
            PER_PIECE_RATE_RE.find(rw)?.let { m ->
                val r = m.groupValues[1].toDoubleOrNull()
                if (r != null && r in 1.0..50_000.0) rRate = r
                rw = rw.replace(m.value, " ")
            }
            RATE_NTE_RE.find(rw)?.let { m ->
                val r = m.groupValues[1].toDoubleOrNull()
                if (r != null && r in 1.0..50_000.0) rRate = r
                rw = rw.replace(m.value, " ")
            }
            val rAmtMatch = AMOUNT_WITH_CURRENCY_RE.find(rw)
            val rExplicitAmt = rAmtMatch?.let { it.groupValues[1].ifEmpty { it.groupValues[2] }.toDoubleOrNull() }
            if (rAmtMatch != null) rw = rw.replace(rAmtMatch.value, " ")
            val rRem = ANY_NUMBER_RE.findAll(rw).mapNotNull { it.groupValues[1].toDoubleOrNull() }.toList()
            val rightHasItem = findCanonicalSpec(right) != null

            val hasExpenseCue = targetCanonical != null ||
                AMOUNT_WITH_CURRENCY_RE.containsMatchIn(text) ||
                rRate != null ||
                Regex("roopa|rupee|rs|inr|രൂപ|aanu|aane|ആണ്|athu|അത്", RegexOption.IGNORE_CASE).containsMatchIn(text)
            if (!hasExpenseCue && !wasRecentExpenseAction(context) && !hasAnyExpenseToday(context)) return null

            return when {
                // "13 roopayude 2 cigarette aanu" -> qty=2, amount=26
                rRate != null -> {
                    val q = rQty ?: rRem.firstOrNull { it in 1.0..50.0 } ?: 1.0
                    AmountCorrection(oldAmt, Math.round(q * rRate!! * 100.0) / 100.0, targetCanonical, newQty = q)
                }
                // "2 cigarette 26 roopa" -> qty=2, amount=26
                rExplicitAmt != null && (rQty != null || rRem.isNotEmpty()) -> {
                    val q = rQty ?: rRem.firstOrNull { it in 1.0..50.0 } ?: 1.0
                    AmountCorrection(oldAmt, rExplicitAmt, targetCanonical, newQty = q)
                }
                // "26 roopayanu" -> keep old qty, amount=26
                rExplicitAmt != null -> {
                    AmountCorrection(oldAmt, rExplicitAmt, targetCanonical, newQty = null)
                }
                // "2 ennam" / "2 cigarette aanu" -> qty=2, amount = qty * defaultRate
                (rQty != null || (rightHasItem && rRem.size == 1 && defaultRate != null && rRem[0] in 1.0..20.0)) -> {
                    val q = rQty ?: rRem[0]
                    val unit = rRem.singleOrNull()?.takeIf { rQty != null && it > 0.0 } ?: defaultRate ?: lastUnitPriceForItem(context, targetCanonical ?: "")
                    AmountCorrection(oldAmt, Math.round(q * unit * 100.0) / 100.0, targetCanonical, newQty = q)
                }
                // "50 alla 13" -> keep old qty, amount=13
                rRem.isNotEmpty() -> {
                    val newAmt = rRem.last()
                    if (newAmt in 0.0..500_000.0) AmountCorrection(oldAmt, newAmt, targetCanonical, newQty = null) else null
                }
                else -> null
            }
        }

        // 3. "edit 15", "cigarette edit 26", "maattu 20 roopa", "sheriyaakku 15"
        val amtMatch = AMOUNT_WITH_CURRENCY_RE.find(text)
        val newAmt = (amtMatch?.let { it.groupValues[1].ifEmpty { it.groupValues[2] }.toDoubleOrNull() })
            ?: ANY_NUMBER_RE.find(text)?.groupValues?.get(1)?.toDoubleOrNull()
        if (newAmt != null && newAmt in 0.0..500_000.0) {
            if (targetCanonical != null || amtMatch != null || wasRecentExpenseAction(context)) {
                return AmountCorrection(null, newAmt, targetCanonical)
            }
        }
        return null
    }

    // ------------------------------------------------------------ spoken replies (fresh DB truth ONLY)

    private fun breakdownString(items: List<ExpenseItem>): String {
        val grouped = linkedMapOf<String, Double>()
        for (it in items) {
            grouped[it.itemCanonical] = (grouped[it.itemCanonical] ?: 0.0) + it.amount
        }
        return grouped.entries
            .sortedByDescending { it.value }
            .joinToString(", ") { "${it.key} ${formatAmount(it.value)}" }
    }

    /** BUG 2 exact fixed template: "Save cheythu: cigarette 1 ennam, 13 roopa. Innathe aake X roopa." */
    fun spokenSaveSummary(context: Context, saved: List<ExpenseItem>, useMl: Boolean): String {
        val todayTotal = formatAmount(totalForDate(context))
        if (saved.size == 1 && saved[0].itemCanonical == "petrol") {
            val p = saved[0]
            val amt = formatAmount(p.amount)
            val litrePart = if (p.unit == "litre" && p.qty != null && p.qty > 0.0) " (${formatQty(p.qty)} litre)" else ""
            return if (useMl) "സേവ് ചെയ്തു: പെട്രോൾ $amt രൂപ$litrePart. ഇന്നത്തെ ആകെ $todayTotal രൂപ."
            else "Save cheythu: petrol $amt roopa$litrePart. Innathe aake $todayTotal roopa."
        }
        if (saved.size == 1) {
            val it = saved[0]
            val amt = formatAmount(it.amount)
            val q = it.qty ?: 1.0
            val qtyStr = formatQty(q)
            val ratePart = if (q >= 2.0 && it.amount > 0.0) {
                val unitRate = it.amount / q
                val isExactUnit = Math.abs(unitRate - Math.round(unitRate)) < 0.01
                if (isExactUnit) {
                    val rStr = formatAmount(Math.round(unitRate).toDouble())
                    if (useMl) " ($rStr വെച്ച്)" else " ($rStr vechu)"
                } else ""
            } else ""
            return if (useMl) "സേവ് ചെയ്തു: ${it.itemCanonical} $qtyStr എണ്ണം, $amt രൂപ$ratePart. ഇന്നത്തെ ആകെ $todayTotal രൂപ."
            else "Save cheythu: ${it.itemCanonical} $qtyStr ennam, $amt roopa$ratePart. Innathe aake $todayTotal roopa."
        }
        val listStr = saved.joinToString(", ") { it ->
            val amt = formatAmount(it.amount)
            val q = it.qty
            when {
                it.itemCanonical == "petrol" && it.unit == "litre" && q != null -> "petrol ${formatQty(q)}L $amt"
                it.itemCanonical == "petrol" -> "petrol $amt"
                q != null && q >= 2.0 -> if (useMl) "${it.itemCanonical} ${formatQty(q)} എണ്ണം $amt" else "${it.itemCanonical} ${formatQty(q)} ennam $amt"
                it.amount <= 0.0 && q != null -> "${it.itemCanonical} ${formatQty(q)}"
                else -> "${it.itemCanonical} $amt"
            }
        }
        return if (useMl) "സേവ് ചെയ്തു: $listStr. ഇന്നത്തെ ആകെ $todayTotal രൂപ."
        else "Save cheythu: $listStr. Innathe aake $todayTotal roopa."
    }

    /** Rule 6: Item query answer format ALWAYS from fresh DB: "Innu cigarette 2 ennam, 26 roopa." / "Innu cigarette illa." */
    fun spokenItemQuery(context: Context, q: ItemQuery, useMl: Boolean): String {
        val matched = itemsInRange(context, q.range)
            .filter { it.itemCanonical.equals(q.canonical, ignoreCase = true) }
        val rangeLbl = if (useMl) q.range.labelMl else q.range.labelEn
        if (matched.isEmpty()) {
            return if (useMl) "$rangeLbl ${q.canonical} ഇല്ല."
            else "$rangeLbl ${q.canonical} illa."
        }
        val totalAmt = formatAmount(matched.sumOf { it.amount })
        if (q.canonical == "petrol") {
            val totalLitre = matched.filter { it.unit == "litre" && it.qty != null }.sumOf { it.qty ?: 0.0 }
            val litrePart = if (totalLitre > 0.0) " (${formatQty(totalLitre)} ${if (useMl) "ലിറ്റർ" else "litre"})" else ""
            // NEVER say "1 petrol".
            return if (useMl) "$rangeLbl പെട്രോൾ $totalAmt രൂപ$litrePart അടിച്ചു."
            else "$rangeLbl petrol $totalAmt roopa$litrePart adichu."
        }
        val totalQty = matched.sumOf { it.qty ?: 1.0 }
        val qtyStr = formatQty(totalQty)
        return if (useMl) "$rangeLbl ${q.canonical} $qtyStr എണ്ണം, $totalAmt രൂപ."
        else "$rangeLbl ${q.canonical} $qtyStr ennam, $totalAmt roopa."
    }

    /** Total reply clearly states entry count AND grouped items without mixing month total. */
    fun spokenTotalBreakdown(context: Context, range: DateRange, useMl: Boolean): String {
        val items = itemsInRange(context, range)
        val rangeLbl = if (useMl) range.labelMl else range.labelEn
        if (items.isEmpty()) {
            return if (useMl) "$rangeLbl ചിലവുകൾ ഒന്നുമില്ല (0 രൂപ)."
            else "$rangeLbl expense onnum illa (0 roopa)."
        }
        val total = formatAmount(items.sumOf { it.amount })
        val count = items.size
        val bd = breakdownString(items)
        return if (useMl) "$rangeLbl ആകെ $total രൂപ ($count എൻട്രി): $bd."
        else "$rangeLbl aake $total roopa ($count entry): $bd."
    }

    /** Clears ALL entries in the expense DB (also clears pending confirm and dedup state). */
    fun clearAll(context: Context): Int {
        synchronized(lock) {
            val prevCount = readAllRaw(context).size
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_ITEMS, "[]")
                .remove(KEY_LAST_UTTERANCE)
                .remove(KEY_LAST_UTTERANCE_TS)
                .remove(KEY_PENDING_CONFIRM)
                .remove(KEY_LAST_ACTION_TS)
                .commit()
            val log = "expense:clear_all deleted=$prevCount"
            Log.i(TAG, log)
            LocalActivityLog.append(context, "expense_clear_all", log)
            ReminderDebugLog.append(context, log)
            return prevCount
        }
    }

    /** Clears entries for a single date (e.g. today). */
    fun clearDate(context: Context, dateStr: String = todayStr()): Int {
        synchronized(lock) {
            val all = readAllRaw(context)
            val kept = all.filterNot { it.date == dateStr }
            val deleted = all.size - kept.size
            if (deleted > 0) writeAllRaw(context, kept)
            clearPendingConfirm(context)
            val log = "expense:clear_date date=$dateStr deleted=$deleted"
            Log.i(TAG, log)
            LocalActivityLog.append(context, "expense_clear_date", log)
            ReminderDebugLog.append(context, log)
            return deleted
        }
    }

    private val CLEAR_ALL_DB_RE = Regex(
        "^\\s*(?:clear\\s+(?:expense\\s+)?db|clear\\s+all\\s+expenses?|delete\\s+all\\s+expenses?|wipe\\s+(?:expense\\s+)?db|reset\\s+(?:expense\\s+)?db|(?:expense\\s+)?db\\s+clear\\s*(?:cheyy\\w*)?|ellam\\s+(?:delete|clear|kalay\\w*)\\s*(?:cheyy\\w*)?|expense\\s+ellam\\s+(?:delete|clear)\\s*(?:cheyy\\w*)?|chilav\\w*\\s+ellam\\s+(?:delete|clear|kalay\\w*)\\s*(?:cheyy\\w*)?|ചിലവ്\\s*എല്ലാം\\s*(?:ഡിലീറ്റ്|ക്ലിയർ|കളയൂ)|ഡാറ്റാബേസ്\\s*ക്ലിയർ\\s*(?:ചെയ്യൂ|ചെയ്യ്|ചെയ്)?)\\s*[.!?]*\\s*$",
        RegexOption.IGNORE_CASE
    )
    private val CLEAR_TODAY_RE = Regex(
        "^\\s*(?:clear\\s+today'?s?\\s+expenses?|innathe\\s+(?:expense\\s+|chilav\\w*\\s+)?ellam\\s+(?:delete|clear|kalay\\w*)\\s*(?:cheyy\\w*)?|ഇന്നത്തെ\\s*(?:ചിലവ്\\s*)?എല്ലാം\\s*(?:ഡിലീറ്റ്|ക്ലിയർ|കളയൂ))\\s*[.!?]*\\s*$",
        RegexOption.IGNORE_CASE
    )

    fun isClearAllQuery(text: String, matchText: String = text): Boolean =
        CLEAR_ALL_DB_RE.matches(normalize(text)) || CLEAR_ALL_DB_RE.matches(normalize(matchText))

    fun isClearTodayQuery(text: String, matchText: String = text): Boolean =
        CLEAR_TODAY_RE.matches(normalize(text)) || CLEAR_TODAY_RE.matches(normalize(matchText))

    fun spokenProfit(context: Context, excludePetrol: Boolean, useMl: Boolean): String {
        val range = DateRange(todayStr(), todayStr(), "ഇന്ന്", "Today")
        val allToday = itemsInRange(context, range)
        val filtered = if (excludePetrol) allToday.filterNot { it.itemCanonical == "petrol" } else allToday
        val expTotal = filtered.sumOf { it.amount }
        val cfg = DailyBriefing.getConfigJson(context)
        val earnings = cfg.optInt("earningsTarget", 0).toDouble()
        val profit = earnings - expTotal
        val earnStr = formatAmount(earnings)
        val expStr = formatAmount(expTotal)
        val profitStr = formatAmount(profit)
        val bd = breakdownString(filtered)
        val bdPart = if (bd.isNotEmpty()) " ($bd)" else ""
        val exclLabelMl = if (excludePetrol) " (പെട്രോൾ ഒഴികെ)" else ""
        val exclLabelEn = if (excludePetrol) " (without petrol)" else ""
        return if (useMl) "വരുമാന ടാർഗെറ്റ് $earnStr, ചിലവ്$exclLabelMl $expStr$bdPart. ലാഭം $profitStr രൂപ."
        else "Earnings target $earnStr, expense$exclLabelEn $expStr$bdPart. Profit $profitStr roopa."
    }

    fun isExcludePetrolProfit(text: String, matchText: String = text): Boolean =
        EXCLUDE_PETROL_RE.containsMatchIn(text) || EXCLUDE_PETROL_RE.containsMatchIn(matchText)

    fun spokenTodaySummary(context: Context, useMl: Boolean): String =
        spokenTotalBreakdown(context, DateRange(todayStr(), todayStr(), "ഇന്ന്", "Today"), useMl)

    fun spokenWeekSummary(context: Context, useMl: Boolean): String =
        spokenTotalBreakdown(context, DateRange(weekStartStr(), todayStr(), "ഈ ആഴ്ച", "This week"), useMl)

    fun spokenTodayList(context: Context, useMl: Boolean): String {
        val items = itemsForDate(context)
        if (items.isEmpty()) {
            return if (useMl) "ഇന്ന് ചിലവുകൾ ഒന്നും ചേർത്തിട്ടില്ല." else "No expenses recorded today."
        }
        val total = formatAmount(items.sumOf { it.amount })
        val listStr = items.joinToString(", ") {
            val amt = formatAmount(it.amount)
            val q = it.qty
            when {
                it.itemCanonical == "petrol" && it.unit == "litre" && q != null -> "petrol ${formatQty(q)}L $amt"
                it.itemCanonical == "petrol" -> "petrol $amt"
                q != null && q >= 2.0 -> if (useMl) "${it.itemCanonical} ${formatQty(q)} എണ്ണം $amt രൂപ" else "${it.itemCanonical} ${formatQty(q)} ennam $amt ₹"
                else -> "${it.itemCanonical} $amt ${if (useMl) "രൂപ" else "₹"}"
            }
        }
        return if (useMl) "ഇന്നത്തെ ചിലവുകൾ: $listStr. ആകെ $total രൂപ."
        else "Today's expenses: $listStr. Total ₹$total."
    }

    fun spokenMonthlySummary(context: Context, useMl: Boolean, monthPrefix: String = currentMonthStr()): String {
        val sum = monthlySummaryJson(context, monthPrefix)
        val total = sum.optDouble("total", 0.0)
        val todayTotal = sum.optDouble("todayTotal", 0.0)
        val count = sum.optInt("count", 0)
        val todayStr = formatAmount(todayTotal)
        if (count == 0 || total <= 0.0) {
            return if (useMl) "ഇന്ന് $todayStr രൂപയും ഈ മാസം ഇതുവരെ 0 രൂപയുമാണ് ചിലവ്."
            else "Today's expense is ₹$todayStr. No expenses recorded for this month yet."
        }
        val monthItems = itemsInRange(context, DateRange("$monthPrefix-01", "$monthPrefix-31", "ഈ മാസം", "This month"))
        val bd = breakdownString(monthItems)
        val totalStr = formatAmount(total)
        return if (useMl) "ഇന്നത്തെ ചിലവ് $todayStr രൂപ. ഈ മാസം ആകെ $totalStr രൂപ ($count എൻട്രി): $bd."
        else "Today's expense is ₹$todayStr. This month's total is ₹$totalStr across $count entries: $bd."
    }

    // ------------------------------------------------------------ quantity / rate normalizers

    private val FUSED_QTY_MAP: List<Pair<String, String>> = listOf(
        "ഒരെണ്ണം" to "1 എണ്ണം", "ഒരെണ്ണെ" to "1 എണ്ണം", "ഒരുണ്ണം" to "1 എണ്ണം",
        "രണ്ടെണ്ണം" to "2 എണ്ണം", "രണ്ടെണ്ണെ" to "2 എണ്ണം", "രണ്ട്ണ്ണം" to "2 എണ്ണം",
        "മൂന്നെണ്ണം" to "3 എണ്ണം", "മൂന്നെണ്ണെ" to "3 എണ്ണം", "മുന്നെണ്ണം" to "3 എണ്ണം",
        "നാലെണ്ണം" to "4 എണ്ണം", "നാലെണ്ണെ" to "4 എണ്ണം",
        "അഞ്ചെണ്ണം" to "5 എണ്ണം", "അഞ്ചെണ്ണെ" to "5 എണ്ണം",
        "ആറെണ്ണം" to "6 എണ്ണം", "ഏഴെണ്ണം" to "7 എണ്ണം", "എട്ടെണ്ണം" to "8 എണ്ണം",
        "ഒമ്പതെണ്ണം" to "9 എണ്ണം", "ഒൻപതെണ്ണം" to "9 എണ്ണം", "പത്തെണ്ണം" to "10 എണ്ണം",
        "orennam" to "1 ennam", "orenam" to "1 ennam", "oruenam" to "1 ennam",
        "randennam" to "2 ennam", "randenam" to "2 ennam",
        "moonennam" to "3 ennam", "moonnenam" to "3 ennam", "moonnam" to "3 ennam",
        "naalennam" to "4 ennam", "nalennam" to "4 ennam",
        "anjennam" to "5 ennam", "aarennam" to "6 ennam", "ezhennam" to "7 ennam",
        "ettennam" to "8 ennam", "onpathennam" to "9 ennam", "ombathennam" to "9 ennam",
        "pathennam" to "10 ennam",
    )

    private val RATE_GENITIVE_MAP: List<Pair<String, String>> = listOf(
        "ഇരുപതിന്റെ" to "20 nte", "ഇരുപത്തിന്റെ" to "20 nte",
        "പതിനെട്ടിന്റെ" to "18 nte", "പതിനാറിന്റെ" to "16 nte",
        "പതിനഞ്ചിന്റെ" to "15 nte", "പതിനാലിന്റെ" to "14 nte",
        "പതിമൂന്നിന്റെ" to "13 nte", "പന്ത്രണ്ടിന്റെ" to "12 nte",
        "പത്തിന്റെ" to "10 nte", "അഞ്ചിന്റെ" to "5 nte",
        "പതിനഞ്ചുരൂപയുടെ" to "15 nte", "പന്ത്രണ്ടുരൂപയുടെ" to "12 nte",
    )

    private val QTY_ENNAM_RE = Regex(
        "(?<!\\d)(\\d{1,3}(?:\\.\\d{1,2})?)\\s*(?:ennam|enam|എണ്ണം|എണ്ണെ|nos?|pcs?|pieces?)(?![\\p{L}\\p{M}])",
        RegexOption.IGNORE_CASE
    )
    private val RATE_NTE_RE = Regex(
        "(?<!\\d)(\\d{1,4}(?:\\.\\d{1,2})?)\\s*(?:nte|inte|ന്റെ|ിന്റെ|രൂപയുടെ|roopayude)(?![\\p{L}\\p{M}])",
        RegexOption.IGNORE_CASE
    )
    private val PER_PIECE_RATE_RE = Regex(
        "(?<!\\d)(\\d{1,4}(?:\\.\\d{1,2})?)\\s*(?:roopa\\w*|rupa|rupees?|rs\\.?|inr|രൂപ\\S*)?\\s*(?:vechu|vech|veetham|each|per\\s+piece|വെച്ച്|വെച്ചു|വീതം)",
        RegexOption.IGNORE_CASE
    )
    private val SPECIAL_CHAYA_RE = Regex(
        "\\bspecial\\s+(?:cha+ya|chai|tea)\\b|സ്പെഷ്യൽ\\s*ചായ",
        RegexOption.IGNORE_CASE
    )

    private fun normalizeQuantityWords(text: String): String {
        var out = text
        for ((src, dst) in FUSED_QTY_MAP) {
            out = out.replace(src, dst, ignoreCase = true)
        }
        return out
    }

    private fun normalizeRateWords(text: String): String {
        var out = text
        for ((src, dst) in RATE_GENITIVE_MAP) {
            out = out.replace(src, dst, ignoreCase = true)
        }
        return out
    }

    /** Handles mixed-price single-item sentences like "Randu chaya, onnu 12 onnu 15" -> qty=2, amount=27. */
    private fun parseMixedPriceSentence(raw: String): ParsedExpense? {
        val text = normalizeQuantityWords(normalize(raw))
        val withNums = replaceWordNumbers(text)
        val spec = findCanonicalSpec(text)?.takeIf { !it.uncountableDefault } ?: return null
        val onnuPriceRe = Regex("(?:^|[\\s,])(?:1|onnu|ഒന്ന്)\\s+(\\d{1,4}(?:\\.\\d{1,2})?)(?:\\s*(?:roopa\\w*|രൂപ\\S*|nte|ന്റെ))?(?=\\s|$|,)", RegexOption.IGNORE_CASE)
        val pairs = onnuPriceRe.findAll(withNums).mapNotNull { it.groupValues[1].toDoubleOrNull() }.toList()
        if (pairs.size < 2) return null
        val totalAmt = pairs.sum()
        val qty = pairs.size.toDouble()
        return ParsedExpense(
            amount = Math.round(totalAmt * 100.0) / 100.0,
            category = spec.category,
            note = spec.canonical,
            itemCanonical = spec.canonical,
            itemOriginal = cleanItemName(raw).ifEmpty { spec.canonical }.take(60),
            qty = qty,
            unit = "",
            unitPriceUsed = null,
        )
    }

    // ------------------------------------------------------------ multi-item parser

    private fun splitExpenseClauses(raw: String): List<String> {
        val text = normalize(raw)
        val initial = text.split(Regex("[,;\\n]+|\\s+(?:and|pinne|പിന്നെ)\\s+"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        // Handle run-on STT sentences without comma where a second item appears after an amount/currency/verb:
        // e.g. "ഞാൻ ഒരു സിഗരറ്റ് വലിച്ചു 13 രൂപ ആയി ചായയും കുടിച്ചു 12 രൂപ"
        // Use capture + delimiter (no variable-width lookbehind, which fails on Android ICU/Python regex).
        val boundaryRe = Regex(
            "(രൂപയ്ക്ക്|രൂപയ്ക്കു|രൂപ|ആയി|roopaykku|roopa|rupa|rs\\.?|inr|aayi|ayi)\\s+(?=(?:ഒരു|ഒന്ന്|രണ്ട്|രണ്ടു|മൂന്ന്|നാല്|അഞ്ച്|\\d+\\s+|oru\\s+|randu\\s+|ചായ|സിഗരറ്റ്|സിഗ്രറ്റ്|പെട്രോൾ|കാപ്പി|ഭക്ഷണം|chaya|chaaya|chai|tea|cigg?er[ae]t\\w*|cigarette|petrol|coffee|food|recharge))",
            RegexOption.IGNORE_CASE
        )
        val out = mutableListOf<String>()
        for (part in initial) {
            val marked = boundaryRe.replace(part) { "${it.groupValues[1]}\u0000" }
            out.addAll(marked.split('\u0000').map { it.trim() }.filter { it.isNotEmpty() })
        }
        return out
    }

    private fun parseClause(clauseRaw: String, context: Context? = null): ParsedExpense? {
        val raw = normalize(clauseRaw)
        if (raw.isEmpty() || BLOCK_NON_EXPENSE_RE.containsMatchIn(raw)) return null
        if (raw.endsWith("?") || QUESTION_CUE_RE.containsMatchIn(raw)) return null
        if (isProfitQuery(raw) || isDeleteLastQuery(raw) || isTodayListQuery(raw)) return null

        val preNorm = normalizeRateWords(normalizeQuantityWords(raw))
        val withNums = replaceWordNumbers(preNorm)
        val matchedSpec = findCanonicalSpec(raw)
        val customMatch = if (matchedSpec == null) findCustomRateMatch(context, raw) else null
        val hasSpendVerb = CONSUME_OR_SPEND_VERB_RE.containsMatchIn(raw)
        val hasQtyWord = QTY_WORD_CUE_RE.containsMatchIn(raw)
        val defaultRate = matchedSpec?.let { unitPriceForItem(context, it.canonical) } ?: customMatch?.rate

        // Petrol special handling: "Petrol 2 litre adichu 210 roopa" OR "Petrol 200 nu adichu" (qty=null).
        if (matchedSpec?.canonical == "petrol") {
            var qty: Double? = null
            var unit = ""
            var work = withNums
            val litreMatch = LITRE_RE.find(withNums)
            if (litreMatch != null) {
                val lv = litreMatch.groupValues[1].toDoubleOrNull()
                if (lv != null && lv > 0.0) {
                    qty = lv
                    unit = "litre"
                }
                work = work.replace(litreMatch.value, " ")
            }
            val amtCurr = AMOUNT_WITH_CURRENCY_RE.find(work)
            val amtVal = (amtCurr?.groupValues?.get(1)?.ifEmpty { amtCurr.groupValues[2] }?.toDoubleOrNull())
                ?: ANY_NUMBER_RE.find(work)?.groupValues?.get(1)?.toDoubleOrNull()
            if (amtVal == null && qty == null) {
                return if (hasSpendVerb) ParsedExpense(0.0, "fuel", "petrol", "petrol", "petrol", qty = null, unit = "") else null
            }
            val finalAmt = (amtVal ?: 0.0).coerceIn(0.0, 500_000.0)
            val note = if (unit == "litre" && qty != null) "petrol ${formatQty(qty)} litre" else "petrol"
            return ParsedExpense(finalAmt, "fuel", note, "petrol", "petrol", qty = qty, unit = unit)
        }

        // 1. Extract explicit QUANTITY markers ("2 എണ്ണം", "2 ennam", fused "രണ്ടെണ്ണം" / "randennam" -> "2 ennam").
        //    NEVER treat a QTY_ENNAM_RE match as an amount!
        var work = withNums
        var explicitQty: Double? = null
        QTY_ENNAM_RE.find(work)?.let { m ->
            val q = m.groupValues[1].toDoubleOrNull()
            if (q != null && q in 0.5..100.0) explicitQty = q
            work = work.replace(m.value, " ")
        }

        // 2. Extract explicit per-piece rate ("12 രൂപ വെച്ച്" / "12 vechu").
        var perPieceRate: Double? = null
        PER_PIECE_RATE_RE.find(work)?.let { m ->
            val r = m.groupValues[1].toDoubleOrNull()
            if (r != null && r > 0.0 && r <= 50_000.0) perPieceRate = r
            work = work.replace(m.value, " ")
        }

        // 3. Extract explicit rate override ("15 nte chaya", "13 roopayude 2 cigarette", "പതിനഞ്ചിന്റെ ചായ", "special chaya").
        var nteRate: Double? = null
        RATE_NTE_RE.find(work)?.let { m ->
            val r = m.groupValues[1].toDoubleOrNull()
            if (r != null && r > 0.0 && r <= 50_000.0) nteRate = r
            work = work.replace(m.value, " ")
        }
        val specialChayaRate = if (matchedSpec?.canonical == "chaya" && SPECIAL_CHAYA_RE.containsMatchIn(raw)) 15.0 else null
        val rateOverride: Double? = perPieceRate ?: nteRate ?: specialChayaRate

        // 4. Extract explicit total amount ("12 രൂപ", "15 roopa", "24 rs").
        val amtCurrMatch = AMOUNT_WITH_CURRENCY_RE.find(work)
        val explicitAmount: Double? = amtCurrMatch?.let { m ->
            m.groupValues[1].ifEmpty { m.groupValues[2] }.toDoubleOrNull()
        }
        if (amtCurrMatch != null) work = work.replace(amtCurrMatch.value, " ")

        val remainingNums = ANY_NUMBER_RE.findAll(work).mapNotNull { it.groupValues[1].toDoubleOrNull() }.toList()
        val firstNumPos = ANY_NUMBER_RE.find(work)?.range?.first
        val itemPos = matchedSpec?.pattern?.find(work)?.range?.first
            ?: customMatch?.let { work.indexOf(it.key, ignoreCase = true).takeIf { i -> i >= 0 } ?: work.indexOf(it.name, ignoreCase = true).takeIf { i -> i >= 0 } }
        val numBeforeItem = firstNumPos != null && itemPos != null && firstNumPos < itemPos
        val hasKnownItem = matchedSpec != null || customMatch != null

        val qty: Double
        val amount: Double
        var unitPriceUsed: Double? = null

        when {
            // Case A: Explicit per-piece rate ("2 chaya 12 roopa vechu" -> 2 * 12 = 24).
            perPieceRate != null -> {
                qty = explicitQty ?: remainingNums.firstOrNull { it in 1.0..100.0 } ?: 1.0
                unitPriceUsed = perPieceRate
                amount = qty * perPieceRate!!
            }
            // Case B: Explicit rate override ("15 nte chaya", "13 roopayude 2 cigarette", "Randu 15 nte chaya", "special chaya").
            rateOverride != null && explicitAmount == null -> {
                qty = explicitQty ?: remainingNums.firstOrNull { it in 1.0..100.0 } ?: 1.0
                unitPriceUsed = rateOverride
                amount = qty * rateOverride
            }
            // Case C: Explicit total amount ("രണ്ട് ചായ 24 രൂപ" -> qty=2, amount=24; "chaya 15 roopa" -> qty=1, amount=15).
            explicitAmount != null -> {
                qty = explicitQty ?: remainingNums.firstOrNull { it in 1.0..50.0 } ?: 1.0
                amount = explicitAmount
                if (qty >= 2.0) unitPriceUsed = amount / qty
            }
            // Case D: Explicit quantity marker ("ചായ രണ്ടെണ്ണം", "Add cigarette 13 randennam" -> NUMBER is unit price, qty-word is qty!).
            explicitQty != null && hasKnownItem -> {
                qty = explicitQty!!
                val unit = remainingNums.singleOrNull()?.takeIf { it > 0.0 } ?: defaultRate ?: 0.0
                unitPriceUsed = if (unit > 0.0) unit else null
                amount = unit * qty
            }
            // Case E: 2+ bare numbers ("2 chaya 24" -> qty=2, amount=24 total).
            remainingNums.size >= 2 && hasKnownItem -> {
                qty = remainingNums[0].takeIf { it in 1.0..50.0 } ?: 1.0
                amount = remainingNums.last()
                if (qty >= 2.0) unitPriceUsed = amount / qty
            }
            // Case F: 1 bare number with NO currency ("രണ്ട് ചായ", "മൂന്ന് സിഗരറ്റ്", "ചായ 2", "chaya 15").
            remainingNums.size == 1 && hasKnownItem -> {
                val n = remainingNums[0]
                val isSmallInt = n in 1.0..9.0 && n == n.toLong().toDouble()
                val wordCount = withNums.split(Regex("\\s+")).size
                if (defaultRate != null && (numBeforeItem || isSmallInt)) {
                    // Treat as QUANTITY, never amount! ("രണ്ട് ചായ" -> qty=2, 24 roopa; "മൂന്ന് സിഗരറ്റ്" -> qty=3, 39 roopa).
                    qty = n
                    unitPriceUsed = defaultRate
                    amount = defaultRate * qty
                } else if (defaultRate == null && numBeforeItem && isSmallInt && hasSpendVerb) {
                    qty = n
                    amount = 0.0
                } else if (hasSpendVerb || wordCount <= 4) {
                    qty = 1.0
                    amount = n
                } else {
                    return null
                }
            }
            // Case G (BUG 1 fix): Neither qty nor amount -> SAVE ONLY if explicit verb ("chaya kudichu") OR qty word ("oru chaya", "oru cigerette").
            // NEVER save bare "Innathe chaya" / "chaya" without verb/qty/amount!
            remainingNums.isEmpty() && hasKnownItem && (hasSpendVerb || hasQtyWord) -> {
                qty = explicitQty ?: 1.0
                val unit = defaultRate ?: 0.0
                unitPriceUsed = if (unit > 0.0) unit else null
                amount = unit * qty
            }
            // Case H: Unknown new item with explicit amount already handled in Case C; bare unknown -> skip.
            else -> return null
        }

        if (amount < 0.0 || amount > 500_000.0) return null
        if (explicitAmount == null && rateOverride == null && explicitQty == null && !hasSpendVerb && !hasQtyWord && !hasKnownItem) return null

        val (canonical, category, uncountable) = when {
            matchedSpec != null -> Triple(matchedSpec.canonical, matchedSpec.category, matchedSpec.uncountableDefault)
            customMatch != null -> canonicalizeItem(customMatch.key)
            else -> {
                val cleaned = cleanItemName(work)
                if (cleaned.length < 2) return null
                canonicalizeItem(cleaned)
            }
        }

        // Rule 2: Never store full sentence as item name; clean fillers from itemOriginal too.
        val cleanOrig = when {
            matchedSpec != null -> cleanItemName(raw).ifEmpty { canonical }.take(60)
            customMatch != null -> customMatch.name.take(60)
            else -> cleanItemName(work).ifEmpty { canonical }.take(60)
        }

        val finalQty = if (uncountable) null else qty
        return ParsedExpense(
            amount = Math.round(amount * 100.0) / 100.0,
            category = category,
            note = canonical,
            itemCanonical = canonical,
            itemOriginal = cleanOrig,
            qty = finalQty,
            unit = "",
            unitPriceUsed = unitPriceUsed,
        )
    }

    /** Multi-item parser: handles mixed-price sentences, fused qty words, rate overrides, defaults, and multi-item saves. */
    fun parseExpenses(raw: String, context: Context? = null): List<ParsedExpense> {
        val text = normalize(raw)
        if (text.isEmpty() || text.length > 260) return emptyList()
        if (BLOCK_NON_EXPENSE_RE.containsMatchIn(text)) return emptyList()
        // Rule 1: Correction/edit/delete/rename/clear words MUST NEVER create a new expense entry.
        if (CORRECTION_WORDS_RE.containsMatchIn(text)) return emptyList()
        if (DELETE_VERB_RE.containsMatchIn(text)) return emptyList()
        if (RENAME_CUE_RE.containsMatchIn(text)) return emptyList()
        if (isClearAllQuery(text) || isClearTodayQuery(text)) return emptyList()
        if (isProfitQuery(text) || isMonthlyQuery(text) || isTodayQuery(text) || isWeekQuery(text) || isTodayListQuery(text) || isDeleteLastQuery(text)) return emptyList()
        if (parseItemQuery(text) != null || parseRepeatItem(text) != null) return emptyList()
        if (text.endsWith("?")) return emptyList()

        // Mixed-price single item (e.g. "Randu chaya, onnu 12 onnu 15") must be parsed BEFORE comma splitting.
        parseMixedPriceSentence(text)?.let { return listOf(it) }

        return splitExpenseClauses(text).mapNotNull { parseClause(it, context) }
    }

    /** Back-compat single-expense parser. */
    fun parseExpense(raw: String, context: Context? = null): ParsedExpense? = parseExpenses(raw, context).firstOrNull()

    // ------------------------------------------------------------ income (varumaanam) parser & queries

    data class ParsedIncome(
        val amount: Double,
        val sourceLabel: String,
        val note: String,
    )

    private val INCOME_CUE_RE = Regex(
        "\\b(?:kitti\\w*|kitty\\w*|kittii\\w*|labhich\\w*|labich\\w*|kittiyathu|vannu|received|earned|earn|income|varumaanam|varumanam|varumaana\\w*|salary|shambalam|tip|tips|collection|collect\\w*|payout|bonus)\\b|" +
            "കിട്ടി|കിട്ടിയ|ലഭിച്ചു|വന്നു|വരുമാനം|ശമ്പളം|സാലറി|ടിപ്പ്|കളക്ഷൻ|വരവ്",
        RegexOption.IGNORE_CASE
    )
    private val EXPENSE_SPEND_CUE_RE = Regex(
        "\\b(?:koduth\\w*|kodutth\\w*|chilava+yi|chelava+yi|chilavu|chelavu|chelav|poyi|adachu|kudichu|valichu|kazhichu|medichu|vaangi|vangi|spent|spend|paid|pay|expense|bill)\\b|" +
            "കൊടുത്തു|കൊടുത്ത|ചിലവായി|ചിലവ്|ചെലവ്|പോയി|അടച്ചു|കുടിച്ചു|വലിച്ചു|കഴിച്ചു|വാങ്ങി|മേടിച്ചു",
        RegexOption.IGNORE_CASE
    )
    private val INCOME_QUERY_CUE_RE = Regex(
        "\\b(?:ethra\\s+(?:kitti\\w*|kitty\\w*|labhich\\w*)|(?:kitti\\w*|kitty\\w*|kittiyathu)\\s+ethra|ethra\\s+varumaanam|varumaanam\\s+ethra|ethra\\s+varumanam|income\\s+(?:ethra|total|summary)?|how\\s+much\\s+(?:did\\s+i\\s+)?earn\\w*|total\\s+income|(?:innu|inn|inna|innathe)\\s+(?:varumaanam|varumanam|income|earning\\w*)|today\\s*(?:'s)?\\s*income)\\b|" +
            "എത്ര\\s*(?:കിട്ടി|ലഭിച്ചു)|കിട്ടിയത്\\s*എത്ര|വരുമാനം\\s*എത്ര|ഇന്നത്തെ\\s*വരുമാനം",
        RegexOption.IGNORE_CASE
    )
    private val INCOME_WEEK_CUE_RE = Regex(
        "\\b(?:ee\\s*aazhcha|aazhcha|this\\s*week|weekly|week)\\b|ഈ\\s*ആഴ്ച|ആഴ്ച",
        RegexOption.IGNORE_CASE
    )
    private val BALANCE_QUERY_RE = Regex(
        "\\b(?:baakki\\s+ethra|baki\\s+ethra|bakki\\s+ethra|ethra\\s+baakki|ethra\\s+baki|ethra\\s+bakki|(?:innu|inn|inna|innathe)\\s+baakki|net\\s+ethra|kayyil\\s+ethra|baakki)\\b|" +
            "ബാക്കി\\s*എത്ര|എത്ര\\s*ബാക്കി|ഇന്നത്തെ\\s*ബാക്കി|ബാക്കി",
        RegexOption.IGNORE_CASE
    )
    private val NON_MONEY_TIME_RE = Regex(
        "\\b(?:timer|alarm|remind\\w*|ormmippik\\w*|ormippik\\w*|mani\\w*|minute\\w*|min\\b|sec\\w*|hour\\w*|am|pm|o'?clock|naale|call|vilik\\w*|vilich\\w*)\\b|\\d{1,2}:\\d{2}|" +
            "ടൈമർ|അലാറം|ഓർമ്മിപ്പ|മണി|മിനിറ്റ്|സെക്കൻഡ്|നാളെ|വിളിക്ക",
        RegexOption.IGNORE_CASE
    )
    private val AMBIGUOUS_AMOUNT_RE = Regex(
        "^(?:innu|inn|inna|innathe|today|ippo|ippol|ഇന്ന്|ഇന്നത്തെ)?\\s*(?:rs\\.?|₹|inr)?\\s*(\\d{1,6}(?:\\.\\d{1,2})?)\\s*(?:roopa\\w*|ropa\\w*|rupee\\w*|rs\\.?|inr|₹|രൂപ\\S*)?$",
        RegexOption.IGNORE_CASE
    )

    /** Normalizes Manglish/English money text: lowercase, trim punctuation, map spelling variants. */
    private fun normalizeMoneyText(raw: String): String {
        var s = normalize(raw).lowercase(Locale.ROOT)
        // Strip punctuation except decimal dots inside digits and ₹ (ignored later).
        s = s.replace('₹', ' ')
            .replace(Regex("(?<!\\d)\\.|\\.(?!\\d)"), " ")
            .replace(Regex("[,!?;:\"'()\\[\\]{}_/\\\\\\-]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        // Canonicalize spelling variants on word boundaries
        s = s.replace(Regex("\\b(?:inn|inna|innathe)\\b"), "innu")
            .replace(Regex("\\b(?:kitty|kittii|kittiyathu|kittiyath|kittiy|labhichu|labich)\\b"), "kitti")
            .replace(Regex("\\b(?:koduth|kodutthu|koduthu)\\b"), "koduthu")
            .replace(Regex("\\b(?:chilavayi|chilavaayi|chelavayi|chelavaayi)\\b"), "chilavaayi")
            .replace(Regex("\\b(?:roopa\\w*|ropa\\w*|rupa|rupees?|rs|inr)\\b"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        return s
    }

    private fun detectIncomeSource(raw: String): String {
        val l = raw.lowercase(Locale.ROOT)
        return when {
            Regex("\\b(?:salary|shambalam|paycheck)\\b|സാലറി|ശമ്പളം", RegexOption.IGNORE_CASE).containsMatchIn(l) -> "Salary"
            Regex("\\b(?:tips?)\\b|ടിപ്പ്", RegexOption.IGNORE_CASE).containsMatchIn(l) -> "Tip"
            Regex("\\b(?:order\\w*|delivery|ride\\w*|trip\\w*)\\b|ഓർഡർ|ഡെലിവറി", RegexOption.IGNORE_CASE).containsMatchIn(l) -> "Order"
            Regex("\\b(?:collection\\w*|collect\\w*)\\b|കളക്ഷൻ", RegexOption.IGNORE_CASE).containsMatchIn(l) -> "Collection"
            else -> "Varumaanam"
        }
    }

    /** Detects income phrases: "inn 150 kitty", "innu 800 kitti", "150 kitti", "kitti 150", "innu 150 roopa kitti", "tip 50 kitty", "salary 15000 vannu", "varumaanam 800", "innathe collection 1200". */
    fun parseIncome(raw: String, matchText: String = raw): ParsedIncome? {
        val text = normalizeMoneyText(raw)
        val mText = normalizeMoneyText(matchText)
        if (text.isEmpty() || text.length > 180) return null
        if (BLOCK_NON_EXPENSE_RE.containsMatchIn(text)) return null
        if (raw.trim().endsWith("?") || QUESTION_CUE_RE.containsMatchIn(text) || QUESTION_CUE_RE.containsMatchIn(mText)) return null
        if (isIncomeTodayQuery(raw, matchText) || isIncomeWeekQuery(raw, matchText) || isBalanceQuery(raw, matchText)) return null
        if (DELETE_VERB_RE.containsMatchIn(text) || CORRECTION_WORDS_RE.containsMatchIn(text)) return null
        // Do NOT confuse expense verbs ("800 koduthu", "inn 150 koduth", "800 chilavaayi", "800 poyi").
        if (EXPENSE_SPEND_CUE_RE.containsMatchIn(text) || EXPENSE_SPEND_CUE_RE.containsMatchIn(mText)) return null
        if (!INCOME_CUE_RE.containsMatchIn(text) && !INCOME_CUE_RE.containsMatchIn(mText)) return null
        if (NON_MONEY_TIME_RE.containsMatchIn(text)) return null

        val withNums = replaceWordNumbers(normalizeQuantityWords(text))
        val amtCurr = AMOUNT_WITH_CURRENCY_RE.find(withNums)
        val amt = amtCurr?.let { it.groupValues[1].ifEmpty { it.groupValues[2] }.toDoubleOrNull() }
            ?: ANY_NUMBER_RE.find(withNums)?.groupValues?.get(1)?.toDoubleOrNull()
            ?: return null
        if (!amt.isFinite() || amt <= 0.0 || amt > 10_000_000.0) return null
        val source = detectIncomeSource("$raw $matchText")
        return ParsedIncome(
            amount = Math.round(amt * 100.0) / 100.0,
            sourceLabel = source,
            note = source,
        )
    }

    /** Detects expense-only verb phrases without a known item (e.g. "150 koduthu", "inn 150 koduth", "200 chilavaayi"). */
    fun parseBareExpense(raw: String, matchText: String = raw): ParsedExpense? {
        val text = normalizeMoneyText(raw)
        val mText = normalizeMoneyText(matchText)
        if (text.isEmpty() || text.length > 140) return null
        if (BLOCK_NON_EXPENSE_RE.containsMatchIn(text)) return null
        if (raw.trim().endsWith("?") || QUESTION_CUE_RE.containsMatchIn(text)) return null
        if (DELETE_VERB_RE.containsMatchIn(text) || CORRECTION_WORDS_RE.containsMatchIn(text)) return null
        if (!EXPENSE_SPEND_CUE_RE.containsMatchIn(text) && !EXPENSE_SPEND_CUE_RE.containsMatchIn(mText)) return null
        if (INCOME_CUE_RE.containsMatchIn(text) || INCOME_CUE_RE.containsMatchIn(mText)) return null
        if (NON_MONEY_TIME_RE.containsMatchIn(text)) return null
        val withNums = replaceWordNumbers(text)
        val amtCurr = AMOUNT_WITH_CURRENCY_RE.find(withNums)
        val amt = amtCurr?.let { it.groupValues[1].ifEmpty { it.groupValues[2] }.toDoubleOrNull() }
            ?: ANY_NUMBER_RE.find(withNums)?.groupValues?.get(1)?.toDoubleOrNull()
            ?: return null
        if (!amt.isFinite() || amt <= 0.0 || amt > 500_000.0) return null
        val orig = cleanItemName(raw).ifEmpty { "Expense" }.take(60)
        val canon = orig.lowercase(Locale.ROOT)
        return ParsedExpense(
            amount = Math.round(amt * 100.0) / 100.0,
            category = detectCategory(orig),
            note = orig,
            itemCanonical = canon,
            itemOriginal = orig,
            qty = 1.0,
            unit = "",
        )
    }

    /** Detects ambiguous bare amount with NO income/expense verb or item (e.g. "800", "500 roopa", "inn 800"). */
    fun isAmbiguousAmount(raw: String, matchText: String = raw): Boolean {
        val text = normalizeMoneyText(raw)
        if (text.isEmpty() || text.length > 40) return false
        if (NON_MONEY_TIME_RE.containsMatchIn(text) || NON_MONEY_TIME_RE.containsMatchIn(matchText)) return false
        if (INCOME_CUE_RE.containsMatchIn(text) || EXPENSE_SPEND_CUE_RE.containsMatchIn(text)) return false
        if (findCanonicalSpec(text) != null) return false
        val m = AMBIGUOUS_AMOUNT_RE.matchEntire(text) ?: return false
        val num = m.groupValues[1].toDoubleOrNull() ?: return false
        return num > 0.0
    }

    fun isIncomeWeekQuery(text: String, matchText: String = text): Boolean {
        val t = normalizeMoneyText(text)
        val m = normalizeMoneyText(matchText)
        val hasWeek = INCOME_WEEK_CUE_RE.containsMatchIn(t) || INCOME_WEEK_CUE_RE.containsMatchIn(m)
        val hasInc = INCOME_QUERY_CUE_RE.containsMatchIn(t) || INCOME_QUERY_CUE_RE.containsMatchIn(m) ||
            Regex("\\b(?:kitti\\w*|kitty\\w*|labhich\\w*|varumaanam|varumanam|income|earning\\w*)\\b|കിട്ടി|ലഭിച്ചു|വരുമാനം", RegexOption.IGNORE_CASE).containsMatchIn(t)
        return hasWeek && hasInc
    }

    fun isIncomeTodayQuery(text: String, matchText: String = text): Boolean {
        if (isIncomeWeekQuery(text, matchText)) return false
        val t = normalizeMoneyText(text)
        val m = normalizeMoneyText(matchText)
        return INCOME_QUERY_CUE_RE.containsMatchIn(t) || INCOME_QUERY_CUE_RE.containsMatchIn(m)
    }

    fun isBalanceQuery(text: String, matchText: String = text): Boolean {
        val t = normalizeMoneyText(text)
        val m = normalizeMoneyText(matchText)
        if (ACCOUNT_BAL_CONTEXT_RE.containsMatchIn("${rawSafe(text)} ${rawSafe(matchText)}") || ACCOUNT_BAL_CONTEXT_RE.containsMatchIn("$t $m")) return false
        if (NON_MONEY_TIME_RE.containsMatchIn(t) || NON_MONEY_TIME_RE.containsMatchIn(m)) return false
        if (Regex("\\b(?:timer|reminder|alarm)\\b|ടൈമർ|റിമൈൻഡർ|അലാറം", RegexOption.IGNORE_CASE).containsMatchIn("$t $m")) return false
        return BALANCE_QUERY_RE.containsMatchIn(t) || BALANCE_QUERY_RE.containsMatchIn(m)
    }

    private fun rawSafe(s: String): String = s.lowercase(Locale.ROOT)

    fun spokenIncomeSaved(context: Context, saved: ExpenseItem, useMl: Boolean): String {
        val inc = formatAmount(incomeForDate(context))
        val exp = formatAmount(totalForDate(context))
        val bal = formatAmount(balanceForDate(context))
        val amt = formatAmount(saved.amount)
        val src = saved.itemOriginal.ifEmpty { "Varumaanam" }
        return if (useMl) {
            "സേവ് ചെയ്തു: $src +$amt. ഇന്ന് ആകെ കിട്ടിയത് $inc, ചിലവ് $exp, ബാക്കി $bal."
        } else {
            "Save cheythu: $src +$amt. Innu aake kittiyathu $inc, chilavu $exp, baakki $bal."
        }
    }

    fun spokenIncomeToday(context: Context, useMl: Boolean): String {
        val incVal = incomeForDate(context)
        val inc = formatAmount(incVal)
        val exp = formatAmount(totalForDate(context))
        val bal = formatAmount(balanceForDate(context))
        if (incVal <= 0.0) {
            return if (useMl) "ഇന്ന് വരുമാനം ഒന്നും സേവ് ചെയ്തിട്ടില്ല (0 രൂപ). ചിലവ് $exp, ബാക്കി $bal."
            else "Innu varumaanam onnum save cheythittilla (0 roopa). Chilavu $exp, baakki $bal."
        }
        return if (useMl) "ഇന്ന് ആകെ കിട്ടിയത് $inc രൂപ. ചിലവ് $exp, ബാക്കി $bal."
        else "Innu aake kittiyathu $inc roopa. Chilavu $exp, baakki $bal."
    }

    fun spokenIncomeWeek(context: Context, useMl: Boolean): String {
        val range = DateRange(weekStartStr(), todayStr(), "ഈ ആഴ്ച", "This week")
        val incVal = incomeForRange(context, range)
        val expVal = itemsInRange(context, range).sumOf { it.amount }
        val balVal = Math.round((incVal - expVal) * 100.0) / 100.0
        val inc = formatAmount(incVal)
        val exp = formatAmount(expVal)
        val bal = formatAmount(balVal)
        return if (useMl) "ഈ ആഴ്ച ആകെ കിട്ടിയത് $inc രൂപ, ചിലവ് $exp, ബാക്കി $bal."
        else "Ee aazhcha kittiyathu $inc roopa, chilavu $exp, baakki $bal."
    }

    fun spokenBalanceToday(context: Context, useMl: Boolean): String {
        val inc = formatAmount(incomeForDate(context))
        val exp = formatAmount(totalForDate(context))
        val bal = formatAmount(balanceForDate(context))
        return if (useMl) "ഇന്ന് കിട്ടിയത് $inc, ചിലവ് $exp, ബാക്കി $bal രൂപ."
        else "Innu kittiyathu $inc, chilavu $exp, baakki $bal roopa."
    }

    // ------------------------------------------------------------ account balance tracking (SET / ADD / QUERY)

    private val ACCOUNT_BAL_CONTEXT_RE = Regex(
        "\\b(?:account\\w*|acc|balance\\w*|balans\\w*|bal\\b)\\b|" +
            "അക്കൗണ്ട\\S*|ബാലൻസ\\S*|ബാലൻസ്",
        RegexOption.IGNORE_CASE
    )
    private val ACCOUNT_BAL_ADD_CUE_RE = Regex(
        "\\b(?:add\\w*|koott\\w*|koot\\w*|idu|ituka|iduka|plus|deposit\\w*|credit\\w*)\\b|" +
            "കൂട്ട്|കൂട്ടൂ|കൂട്ടുക|കൂട്ടണം|ആഡ്|ഇട്|ഇടൂ|ഇടുക|ചേർക്ക്|ചേർക്കൂ|പ്ലസ്|നിക്ഷേപ",
        RegexOption.IGNORE_CASE
    )
    private val ACCOUNT_BAL_QUERY_CUE_RE = Regex(
        "\\?|\\b(?:ethra|ethraya|how\\s+much|und|undu|undo|check|parayu|show|kaani\\w*)\\b|" +
            "എത്ര|ഉണ്ട്|ഉണ്ടോ|പറയൂ|നോക്ക",
        RegexOption.IGNORE_CASE
    )

    sealed class AccountBalanceIntent {
        data class Set(val amount: Double) : AccountBalanceIntent()
        data class Add(val amount: Double) : AccountBalanceIntent()
        object Query : AccountBalanceIntent()
    }

    data class AccountBalanceState(
        val hasBalance: Boolean,
        val balance: Double,
        val ts: Long,
        val history: JSONArray,
    )

    data class AccountBalanceUpdateResult(
        val wasFirstTime: Boolean,
        val prevBalance: Double,
        val newBalance: Double,
        val amount: Double,
        val ts: Long,
        val type: String,
    )

    fun parseAccountBalanceIntent(raw: String, matchText: String = raw): AccountBalanceIntent? {
        val norm = normalizeMoneyText(raw)
        val normMatch = normalizeMoneyText(matchText)
        val combinedRaw = "${raw.trim().lowercase(Locale.ROOT)} ${matchText.trim().lowercase(Locale.ROOT)}"
        if (!ACCOUNT_BAL_CONTEXT_RE.containsMatchIn(combinedRaw) && !ACCOUNT_BAL_CONTEXT_RE.containsMatchIn("$norm $normMatch")) {
            return null
        }
        // Reject unrelated words like reminder/timer/alarm/battery.
        if (NON_MONEY_TIME_RE.containsMatchIn(norm)) return null
        // Never hijack "baakki ethra" if user didn't mention account/balance (already checked above),
        // and reject "account balance" queries with "ethra" / "?" as QUERY even if a stray word appears.
        val hasNumber = Regex("\\d+(?:\\.\\d{1,2})?").find(norm)
        val numVal = hasNumber?.value?.toDoubleOrNull()
        val isQuery = raw.trim().endsWith("?") ||
            ACCOUNT_BAL_QUERY_CUE_RE.containsMatchIn(combinedRaw) ||
            ACCOUNT_BAL_QUERY_CUE_RE.containsMatchIn("$norm $normMatch")

        if (isQuery && numVal == null) {
            return AccountBalanceIntent.Query
        }

        val isAdd = ACCOUNT_BAL_ADD_CUE_RE.containsMatchIn(combinedRaw) ||
            ACCOUNT_BAL_ADD_CUE_RE.containsMatchIn("$norm $normMatch")

        if (numVal != null && numVal.isFinite() && numVal >= 0.0 && numVal <= 100_000_000.0) {
            val rounded = Math.round(numVal * 100.0) / 100.0
            if (isAdd && rounded > 0.0) return AccountBalanceIntent.Add(rounded)
            return AccountBalanceIntent.Set(rounded)
        }

        // Context mentioned with no number -> treat as Query ("balance", "account balance").
        return AccountBalanceIntent.Query
    }

    fun getAccountBalanceState(context: Context): AccountBalanceState {
        synchronized(lock) {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val has = prefs.contains(KEY_ACCOUNT_BALANCE)
            val bal = if (has) (prefs.getString(KEY_ACCOUNT_BALANCE, "0")?.toDoubleOrNull() ?: 0.0) else 0.0
            val ts = if (has) prefs.getLong(KEY_ACCOUNT_BALANCE_TS, 0L) else 0L
            val hist = try {
                JSONArray(prefs.getString(KEY_ACCOUNT_BALANCE_HISTORY, "[]") ?: "[]")
            } catch (_: Exception) {
                JSONArray()
            }
            return AccountBalanceState(has, bal, ts, hist)
        }
    }

    fun getAccountBalanceJson(context: Context): JSONObject {
        val st = getAccountBalanceState(context)
        return JSONObject()
            .put("hasBalance", st.hasBalance)
            .put("balance", Math.round(st.balance * 100.0) / 100.0)
            .put("ts", st.ts)
            .put("history", st.history)
    }

    fun setAccountBalance(context: Context, amount: Double, rawNote: String = ""): AccountBalanceUpdateResult {
        synchronized(lock) {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val hadBefore = prefs.contains(KEY_ACCOUNT_BALANCE)
            val prev = if (hadBefore) (prefs.getString(KEY_ACCOUNT_BALANCE, "0")?.toDoubleOrNull() ?: 0.0) else 0.0
            val clean = Math.round(amount.coerceAtLeast(0.0) * 100.0) / 100.0
            val now = System.currentTimeMillis()
            val hist = try {
                JSONArray(prefs.getString(KEY_ACCOUNT_BALANCE_HISTORY, "[]") ?: "[]")
            } catch (_: Exception) {
                JSONArray()
            }
            val entry = JSONObject()
                .put("type", "set")
                .put("amount", clean)
                .put("prev_balance", Math.round(prev * 100.0) / 100.0)
                .put("new_balance", clean)
                .put("ts", now)
                .put("raw", rawNote.take(100))
            val trimmed = trimBalanceHistory(hist, entry)
            prefs.edit()
                .putString(KEY_ACCOUNT_BALANCE, formatAmount(clean))
                .putLong(KEY_ACCOUNT_BALANCE_TS, now)
                .putString(KEY_ACCOUNT_BALANCE_HISTORY, trimmed.toString())
                .commit()
            val log = "account_balance:set prev=${formatAmount(prev)} new=${formatAmount(clean)}"
            Log.i(TAG, log)
            LocalActivityLog.append(context, "account_balance_set", log)
            ReminderDebugLog.append(context, log)
            return AccountBalanceUpdateResult(!hadBefore, prev, clean, clean, now, "set")
        }
    }

    fun addAccountBalance(context: Context, amount: Double, rawNote: String = ""): AccountBalanceUpdateResult {
        synchronized(lock) {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val hadBefore = prefs.contains(KEY_ACCOUNT_BALANCE)
            val prev = if (hadBefore) (prefs.getString(KEY_ACCOUNT_BALANCE, "0")?.toDoubleOrNull() ?: 0.0) else 0.0
            val addAmt = Math.round(amount.coerceAtLeast(0.0) * 100.0) / 100.0
            val next = if (hadBefore) Math.round((prev + addAmt) * 100.0) / 100.0 else addAmt
            val now = System.currentTimeMillis()
            val hist = try {
                JSONArray(prefs.getString(KEY_ACCOUNT_BALANCE_HISTORY, "[]") ?: "[]")
            } catch (_: Exception) {
                JSONArray()
            }
            val entry = JSONObject()
                .put("type", "add")
                .put("amount", addAmt)
                .put("prev_balance", Math.round(prev * 100.0) / 100.0)
                .put("new_balance", next)
                .put("ts", now)
                .put("raw", rawNote.take(100))
            val trimmed = trimBalanceHistory(hist, entry)
            prefs.edit()
                .putString(KEY_ACCOUNT_BALANCE, formatAmount(next))
                .putLong(KEY_ACCOUNT_BALANCE_TS, now)
                .putString(KEY_ACCOUNT_BALANCE_HISTORY, trimmed.toString())
                .commit()
            val log = "account_balance:add first=${!hadBefore} prev=${formatAmount(prev)} add=${formatAmount(addAmt)} new=${formatAmount(next)}"
            Log.i(TAG, log)
            LocalActivityLog.append(context, "account_balance_add", log)
            ReminderDebugLog.append(context, log)
            return AccountBalanceUpdateResult(!hadBefore, prev, next, addAmt, now, "add")
        }
    }

    private fun trimBalanceHistory(existing: JSONArray, newest: JSONObject): JSONArray {
        val out = JSONArray()
        out.put(newest)
        val cap = (MAX_BALANCE_HISTORY - 1).coerceAtLeast(0)
        val count = minOf(existing.length(), cap)
        for (i in 0 until count) {
            out.put(existing.get(i))
        }
        return out
    }

    private fun fmtBalanceClock(ts: Long): String {
        if (ts <= 0L) return ""
        return SimpleDateFormat("h:mm a", Locale.US).format(Date(ts))
    }

    fun spokenAccountBalanceSet(res: AccountBalanceUpdateResult, useMl: Boolean): String {
        val amt = formatAmount(res.newBalance)
        return if (useMl) "നോട്ട് ചെയ്തു. അക്കൗണ്ട് ബാലൻസ്: $amt രൂപ."
        else "Note cheythu. Account balance: $amt roopa."
    }

    fun spokenAccountBalanceAdd(res: AccountBalanceUpdateResult, useMl: Boolean): String {
        val prev = formatAmount(res.prevBalance)
        val add = formatAmount(res.amount)
        val next = formatAmount(res.newBalance)
        return if (res.wasFirstTime) {
            if (useMl) "ആദ്യമായി നോട്ട് ചെയ്തു. അക്കൗണ്ട് ബാലൻസ് ഇപ്പോൾ $next രൂപ."
            else "Aadhyam aayi note cheythu. Account balance ippo $next roopa."
        } else {
            if (useMl) "കൂട്ടിച്ചു: $prev + $add = $next. അക്കൗണ്ട് ബാലൻസ് ഇപ്പോൾ $next രൂപ."
            else "Koottichu: $prev + $add = $next. Account balance ippo $next roopa."
        }
    }

    fun spokenAccountBalanceQuery(context: Context, useMl: Boolean): String {
        val st = getAccountBalanceState(context)
        if (!st.hasBalance) {
            return if (useMl) "ബാലൻസ് നോട്ട് ചെയ്തിട്ടില്ല. എത്രയാണെന്ന് പറയൂ."
            else "Balance note cheythittilla. Ethra aanennu parayu."
        }
        val amt = formatAmount(st.balance)
        val time = fmtBalanceClock(st.ts)
        return if (useMl) "അക്കൗണ്ട് ബാലൻസ്: $amt രൂപ (നോട്ട് ചെയ്തത് $time)."
        else "Account balance: $amt roopa (note cheythathu $time)."
    }
}
