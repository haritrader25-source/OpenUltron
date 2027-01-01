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
    private const val DEDUP_WINDOW_MS = 10_000L
    private const val DAY_START_HOUR = 4 // Night-shift boundary: 04:00 AM local time
    private val lock = Any()

    // Permanent default unit prices (NEVER auto-updated by explicit rate overrides like "15 nte chaya").
    private val DEFAULT_UNIT_PRICES: Map<String, Double> = mapOf(
        "chaya" to 12.0,
        "cigarette" to 13.0,
    )

    fun defaultUnitPrice(canonical: String): Double? =
        DEFAULT_UNIT_PRICES[canonical.trim().lowercase(Locale.ROOT)]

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

    data class UpdateAmountResult(
        val item: ExpenseItem,
        val oldAmount: Double,
    )

    private data class CanonicalSpec(
        val canonical: String,
        val category: String,
        val uncountableDefault: Boolean,
        val pattern: Regex,
    )

    // Order matters: more specific items checked before generic "food".
    private val CANONICAL_ITEMS: List<CanonicalSpec> = listOf(
        CanonicalSpec(
            "cigarette",
            "smoke",
            false,
            Regex("\\b(?:cigarettes?|cigar(?:ette)?s?|cigs?|smoke[sd]?)\\b|സിഗരറ്റ\\S*|സിഗ്രറ്റ\\S*|സിഗറേറ്റ്\\S*|സിഗററ്റ\\S*", RegexOption.IGNORE_CASE),
        ),
        CanonicalSpec(
            "petrol",
            "fuel",
            true,
            Regex("\\b(?:petrol\\w*|diesel\\w*|fuel|ev\\s*charg\\w*)\\b|പെട്രോൾ\\S*|പെട്രോളി\\S*|പെട്രോള\\S*|ഡീസൽ\\S*|ഇന്ധന\\S*", RegexOption.IGNORE_CASE),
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
            Regex("\\b(?:coffee|kaapi\\w*|kappi\\w*)\\b|കാപ്പി\\S*|കോഫി\\S*", RegexOption.IGNORE_CASE),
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
            Regex("\\b(?:food|lunch|dinner|breakfast|meals?|oonu|bhakshanam\\w*|biriyani|biryani|parotta|porotta|dosa|shawarma|hotel|snack\\w*)\\b|ഭക്ഷണ\\S*|ഊണ്\\S*|ഊണിന\\S*|ഉച്ചഭക്ഷണ\\S*|അത്താഴ\\S*|ബിരിയാണി\\S*|പൊറോട്ട\\S*|ദോശ\\S*|ഷവർമ\\S*", RegexOption.IGNORE_CASE),
        ),
    )

    private val CATEGORY_RULES: List<Pair<String, Regex>> = listOf(
        "fuel" to Regex("\\b(?:petrol\\w*|diesel\\w*|fuel|gas|ev\\s*charg\\w*)\\b|പെട്രോൾ|പെട്രോളി|പെട്രോള|ഡീസൽ|ഇന്ധനം", RegexOption.IGNORE_CASE),
        "smoke" to Regex("\\b(?:cigarette\\w*|cig\\w*|smoke\\w*|beedi)\\b|സിഗരറ്റ്|സിഗ്രറ്റ്|സിഗറേറ്റ്|ബീഡി", RegexOption.IGNORE_CASE),
        "food" to Regex("\\b(?:chaya|chaayayum|chai|chay|tea|coffee|kaapi|kappi|food|lunch|dinner|breakfast|biriyani|biryani|hotel|restaurant|snack\\w*|parotta|porotta|dosa|meals|oonu|bhakshanam|shawarma|juice|water|biscuit|samosa)\\b|ചായ|കാപ്പി|ഭക്ഷണം|ഊണ്|ബിരിയാണി|ഹോട്ടൽ|ദോശ|പൊറോട്ട|ചിക്കൻ|ജ്യൂസ്|വെള്ളം|ബിസ്ക്കറ്റ്", RegexOption.IGNORE_CASE),
        "travel" to Regex("\\b(?:auto|bus|uber|ola|rapido|train|metro|taxi|cab|ticket|toll|parking|flight|travel|yathra|ksrtc)\\b|ഓട്ടോ|ബസ്|ട്രെയിൻ|മെട്രോ|ടാക്സി|ടിക്കറ്റ്|ടോൾ|യാത്ര", RegexOption.IGNORE_CASE),
        "bills" to Regex("\\b(?:bill|bills|recharge|rent|vaadaka|vadaka|current|electricity|kseb|wifi|broadband|internet|water\\s*bill|gas\\s*bill|emi|subscription)\\b|ബിൽ|റീചാർജ്|വാടക|കറന്റ്|വൈദ്യുതി|ഇന്റർനെറ്റ്", RegexOption.IGNORE_CASE),
        "shopping" to Regex("\\b(?:shop\\w*|buy|bought|medicine|medical|marunnu|tablet|pharmacy|grocery|groceries|vegetables|pachakari|meat|chicken|fish|meen|milk|paal|amazon|flipkart|dress|shirt|shoe)\\b|മരുന്ന്|പച്ചക്കറി|മീൻ|പാൽ|സാധനം|കട", RegexOption.IGNORE_CASE),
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
        "\\b(?:ee\\s+maasam|e\\s+maasam|this\\s+month|monthly|month\\s+expense\\w*|expense\\s*(?:summary|report)?|total\\s*(?:expense|spent|chilavu))\\b|" +
            "(?:ഈ\\s*മാസം|ആകെ\\s*ചിലവ്).*(?:എത്ര|ലിസ്റ്റ്|സമ്മറി|കണക്ക്|ആയി)",
        RegexOption.IGNORE_CASE
    )
    private val TODAY_QUERY_RE = Regex(
        "\\b(?:innathe|innu|today'?s?)\\s*(?:total\\s*)?(?:chilav\\w*|chelav\\w*|expense\\w*|total|spent)|(?:total\\s*)?(?:chilav\\w*|chelav\\w*|expense\\w*)\\s*(?:ethra|total|today|innu)|^\\s*(?:total(?:\\s+expense)?\\s*(?:ethra|how\\s+much)?|innathe\\s+total)\\s*\\??\\s*$|ഇന്നത്തെ\\s*(?:ആകെ\\s*)?(?:ചിലവ്|ചെലവ്|എക്സ്പെൻസ്|ടോട്ടൽ|ആകെ)|^\\s*(?:ആകെ|ടോട്ടൽ)\\s*(?:എത്ര|ചിലവ്|ചെലവ്)?\\s*\\??\\s*$",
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
        "\\b(?:valich\\w*|kudich\\w*|kazhich\\w*|adich\\w*|vaang\\w*|vang\\w*|eduth\\w*|poyi|poi|chilav\\w*|chelav\\w*|koduthu|spent|spend|paid|pay|bought|buy|had|drank|smoked|ate|filled|expense|add\\s+expense|cost|roopa\\w*|roopaykku|rupa|rupees?|rs\\.?|inr|aayi|ayi)\\b|" +
            "വലിച്ച\\S*|കുടിച്ച\\S*|കഴിച്ച\\S*|അടിച്ച\\S*|വാങ്ങ\\S*|എടുത്ത\\S*|പോയി|ചിലവ\\S*|ചെലവ\\S*|കൊടുത്ത\\S*|രൂപ\\S*|ആയി",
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
    private val LITRE_RE = Regex(
        "(\\d{1,3}(?:\\.\\d{1,2})?|ഒരു|ഒന്ന്|രണ്ട്|രണ്ടു|മൂന്ന്|മൂന്നു|നാല്|നാലു|അഞ്ച്|അഞ്ചു|one|two|three|four|five|oru|randu|moonnu|naalu|anju)\\s*(?:litres?|liters?|ltrs?|ltr|l\\b|ലിറ്റർ|ലിറ്ററ)",
        RegexOption.IGNORE_CASE
    )
    private val CORRECTION_EXPENSE_RE = Regex(
        "^(?:athu|ath|it|that|last(?:\\s+expense|\\s+entry)?|അത്|അതു|ലാസ്റ്റ്)?\\s*(\\d+(?:\\.\\d{1,2})?)?\\s*(?:alla+|not|അല്ല)\\s+(\\d+(?:\\.\\d{1,2})?)\\s*(?:roopa\\w*|rupa|rupees?|rs\\.?|inr|രൂപ)?\\s*(?:aanu|aane|aayirunnu|ആണ്|ആയിരുന്നു|ആയി)?\\s*$",
        RegexOption.IGNORE_CASE
    )
    private val CHANGE_LAST_EXPENSE_RE = Regex(
        "^(?:change|update|make)\\s+(?:last|it|that)(?:\\s+expense)?\\s+(?:to\\s+)?(\\d+(?:\\.\\d{1,2})?)\\s*(?:roopa\\w*|rupees?|rs\\.?|inr)?\\s*$",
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
        "(?:₹|rs\\.?|inr)\\s*(\\d{1,7}(?:\\.\\d{1,2})?)|(\\d{1,7}(?:\\.\\d{1,2})?)\\s*(?:roopaykku|roopa\\w*|rupa|rupees?|rs\\.?|inr|/-|₹|രൂപയ്ക്ക്|രൂപയ്ക്കു|രൂപക്ക്|രൂപ|നു|ന്|nu\\b|nnu\\b)",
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
                DateRange(y, y, "ഇന്നലെ", "Yesterday")
            }
            WEEK_QUERY_RE.containsMatchIn(text) || WEEK_QUERY_RE.containsMatchIn(matchText) -> {
                DateRange(weekStartStr(), todayStr(), "ഈ ആഴ്ച", "This week")
            }
            MONTHLY_QUERY_RE.containsMatchIn(text) || Regex("\\b(?:ee\\s+maasam|this\\s+month|monthly)\\b|ഈ\\s*മാസം", RegexOption.IGNORE_CASE).containsMatchIn(text) -> {
                DateRange(monthStartStr(), todayStr(), "ഈ മാസം", "This month")
            }
            else -> {
                val t = todayStr()
                DateRange(t, t, "ഇന്ന്", "Today")
            }
        }
    }

    fun canonicalizeItem(raw: String): Triple<String, String, Boolean> {
        val n = normalize(raw)
        for (spec in CANONICAL_ITEMS) {
            if (spec.pattern.containsMatchIn(n)) {
                return Triple(spec.canonical, spec.category, spec.uncountableDefault)
            }
        }
        val clean = n.lowercase(Locale.ROOT)
            .replace(Regex("[^\\p{L}\\p{M}\\p{N}\\s]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .ifEmpty { "other" }
        return Triple(clean, detectCategory(clean), false)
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

    fun add(context: Context, amount: Double, category: String, note: String, date: String = todayStr()): ExpenseItem {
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
    ): ExpenseItem {
        synchronized(lock) {
            val items = readAllRaw(context)
            val expDate = date.ifBlank { expenseDateForTs(ts) }
            val canon = itemCanonical.trim().lowercase(Locale.ROOT).ifEmpty { "other" }
            val cat = category.trim().lowercase(Locale.ROOT).ifEmpty { detectCategory(canon) }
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
            )
            items.add(item)
            writeAllRaw(context, items)
            markExpenseAction(context)
            val log = "expense:saved id=${item.id} item=${item.itemCanonical} qty=${item.qty ?: "null"} unit=${item.unit} amount=${formatAmount(item.amount)} cat=${item.category} date=${item.date}"
            Log.i(TAG, log)
            LocalActivityLog.append(context, "expense_add", log)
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

    fun update(context: Context, id: String, amount: Double, category: String, note: String, date: String): Boolean {
        synchronized(lock) {
            val items = readAllRaw(context)
            val idx = items.indexOfFirst { it.id == id }
            if (idx < 0) return false
            val old = items[idx]
            val (canon, inferredCat, _) = canonicalizeItem(note.ifBlank { old.itemCanonical })
            items[idx] = old.copy(
                amount = if (amount >= 0) Math.round(amount * 100.0) / 100.0 else old.amount,
                category = category.trim().lowercase(Locale.ROOT).ifEmpty { inferredCat.ifEmpty { old.category } },
                note = note.trim().take(120).ifEmpty { old.note },
                date = date.trim().ifEmpty { old.date },
                itemCanonical = if (note.isNotBlank()) canon else old.itemCanonical,
                itemOriginal = if (note.isNotBlank()) note.trim().take(120) else old.itemOriginal,
            )
            writeAllRaw(context, items)
            markExpenseAction(context)
            Log.i(TAG, "expense:updated id=$id amount=${formatAmount(items[idx].amount)}")
            LocalActivityLog.append(context, "expense_edit", "id=$id amount=${formatAmount(items[idx].amount)} cat=${items[idx].category}")
            return true
        }
    }

    fun updateLastAmount(context: Context, newAmount: Double, expectedOldAmount: Double? = null): UpdateAmountResult? {
        synchronized(lock) {
            val items = readAllRaw(context).sortedByDescending { it.ts }.toMutableList()
            if (items.isEmpty()) return null
            val targetIdx = if (expectedOldAmount != null) {
                items.indexOfFirst { Math.abs(it.amount - expectedOldAmount) < 0.01 }.takeIf { it >= 0 } ?: 0
            } else 0
            val old = items[targetIdx]
            val updated = old.copy(amount = Math.round(newAmount.coerceAtLeast(0.0) * 100.0) / 100.0)
            items[targetIdx] = updated
            writeAllRaw(context, items)
            markExpenseAction(context)
            val log = "expense:corrected id=${updated.id} item=${updated.itemCanonical} old=${formatAmount(old.amount)} new=${formatAmount(updated.amount)}"
            Log.i(TAG, log)
            LocalActivityLog.append(context, "expense_correct", log)
            return UpdateAmountResult(updated, old.amount)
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

    fun verifyExists(context: Context, id: String): Boolean =
        synchronized(lock) { readAllRaw(context).any { it.id == id } }

    fun lastUnitPriceForItem(context: Context, canonical: String): Double {
        defaultUnitPrice(canonical)?.let { return it }
        synchronized(lock) {
            val last = readAllRaw(context)
                .filter { it.itemCanonical.equals(canonical, ignoreCase = true) && it.amount > 0.0 }
                .maxByOrNull { it.ts } ?: return 0.0
            val q = (last.qty ?: 1.0).takeIf { it > 0.0 } ?: 1.0
            return Math.round((last.amount / q) * 100.0) / 100.0
        }
    }

    fun totalForDate(context: Context, dateStr: String = todayStr()): Double =
        synchronized(lock) { readAllRaw(context).filter { it.date == dateStr }.sumOf { it.amount } }

    fun itemsForDate(context: Context, dateStr: String = todayStr()): List<ExpenseItem> =
        synchronized(lock) { readAllRaw(context).filter { it.date == dateStr }.sortedBy { it.ts } }

    fun itemsInRange(context: Context, range: DateRange): List<ExpenseItem> =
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
                val o = JSONObject()
                    .put("id", it.id)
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

    // ------------------------------------------------------------ query detectors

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

    /** Detects item-specific queries like "Innu ethra cigarette valichu?", "Innu petrol ethra?", "Innale ethra cigarette?", "Ee aazhcha chaya ethra?". */
    fun parseItemQuery(text: String, matchText: String = text): ItemQuery? {
        if (BLOCK_NON_EXPENSE_RE.containsMatchIn(text) || isProfitQuery(text, matchText)) return null
        val n = normalize(text)
        if (!QUESTION_CUE_RE.containsMatchIn(n) && !QUESTION_CUE_RE.containsMatchIn(matchText)) return null
        // Check known canonical items first.
        for (spec in CANONICAL_ITEMS) {
            if (spec.pattern.containsMatchIn(n)) {
                return ItemQuery(spec.canonical, parseDateRange(n, matchText))
            }
        }
        return null
    }

    data class RepeatItemRequest(val canonical: String, val original: String, val qty: Double)

    /** Detects "Oru chaya koodi" / "ഒരു ചായ കൂടി" / "2 cigarette koodi". */
    fun parseRepeatItem(raw: String): RepeatItemRequest? {
        val text = normalize(raw)
        if (text.isEmpty() || BLOCK_NON_EXPENSE_RE.containsMatchIn(text) || QUESTION_CUE_RE.containsMatchIn(text)) return null
        if (!REPEAT_ITEM_RE.containsMatchIn(text)) return null
        val withNums = replaceWordNumbers(text)
        // Must have a known canonical item or a short noun phrase.
        val spec = CANONICAL_ITEMS.firstOrNull { it.pattern.containsMatchIn(text) } ?: return null
        val qtyMatch = ANY_NUMBER_RE.find(withNums)
        val qty = qtyMatch?.groupValues?.get(1)?.toDoubleOrNull()?.takeIf { it > 0.0 && it <= 50.0 } ?: 1.0
        return RepeatItemRequest(spec.canonical, spec.canonical, qty)
    }

    data class AmountCorrection(val expectedOld: Double?, val newAmount: Double)

    /** Detects "Athu 13 alla 15 aanu" / "അത് 13 അല്ല 15 ആണ്" / "change last to 15". */
    fun parseAmountCorrection(context: Context, raw: String): AmountCorrection? {
        val text = replaceWordNumbers(normalize(raw))
        // Never steal reminder clock corrections like "9 മണിക്ക് അല്ല നയൻ ഫിഫ്റ്റിക്ക്" or "9:50".
        if (text.contains(":") || Regex("മണി|രാത്രി|രാവിലെ|വൈക|ഉച്ച|am\\b|pm\\b|night|morning", RegexOption.IGNORE_CASE).containsMatchIn(text)) {
            return null
        }
        CHANGE_LAST_EXPENSE_RE.matchEntire(text)?.let { m ->
            val newAmt = m.groupValues[1].toDoubleOrNull() ?: return@let
            if (newAmt >= 0.0 && newAmt <= 500_000.0) return AmountCorrection(null, newAmt)
        }
        CORRECTION_EXPENSE_RE.matchEntire(text)?.let { m ->
            val oldAmt = m.groupValues[1].toDoubleOrNull()
            val newAmt = m.groupValues[2].toDoubleOrNull() ?: return@let
            val hasExpenseCue = Regex("roopa|rupee|rs|inr|രൂപ|aanu|aane|ആണ്|athu|അത്", RegexOption.IGNORE_CASE).containsMatchIn(text)
            if (hasExpenseCue || wasRecentExpenseAction(context)) {
                if (newAmt >= 0.0 && newAmt <= 500_000.0) return AmountCorrection(oldAmt, newAmt)
            }
        }
        return null
    }

    // ------------------------------------------------------------ spoken replies

    private fun breakdownString(items: List<ExpenseItem>): String {
        val grouped = linkedMapOf<String, Double>()
        for (it in items) {
            grouped[it.itemCanonical] = (grouped[it.itemCanonical] ?: 0.0) + it.amount
        }
        return grouped.entries
            .sortedByDescending { it.value }
            .joinToString(", ") { "${it.key} ${formatAmount(it.value)}" }
    }

    fun spokenSaveSummary(context: Context, saved: List<ExpenseItem>, useMl: Boolean): String {
        val todayTotal = formatAmount(totalForDate(context))
        if (saved.size == 1 && saved[0].itemCanonical == "petrol") {
            val p = saved[0]
            val amt = formatAmount(p.amount)
            val litrePart = if (p.unit == "litre" && p.qty != null && p.qty > 0.0) " (${formatQty(p.qty)} litre)" else ""
            return if (useMl) "പെട്രോൾ $amt രൂപ$litrePart സേവ് ചെയ്തു. ഇന്നത്തെ ആകെ ചിലവ് $todayTotal രൂപ."
            else "Petrol $amt$litrePart save cheythu. Innathe total expense $todayTotal roopa."
        }
        if (saved.size == 1) {
            val it = saved[0]
            val amt = formatAmount(it.amount)
            val q = it.qty ?: 1.0
            if (q >= 2.0 && it.amount > 0.0) {
                val qtyStr = formatQty(q)
                val unitRate = it.amount / q
                val isExactUnit = Math.abs(unitRate - Math.round(unitRate)) < 0.01
                val ratePart = if (isExactUnit) {
                    val rStr = formatAmount(Math.round(unitRate).toDouble())
                    if (useMl) " ($rStr വെച്ച്)" else " ($rStr vechu)"
                } else ""
                return if (useMl) "സേവ് ചെയ്തു: ${it.itemCanonical} $qtyStr എണ്ണം, $amt രൂപ$ratePart. ഇന്നത്തെ ആകെ $todayTotal രൂപ."
                else "Save cheythu: ${it.itemCanonical} $qtyStr ennam, $amt roopa$ratePart. Innathe total $todayTotal roopa."
            }
            return if (useMl) "സേവ് ചെയ്തു: ${it.itemCanonical} $amt രൂപ. ഇന്നത്തെ ആകെ $todayTotal രൂപ."
            else "Save cheythu: ${it.itemCanonical} $amt roopa. Innathe total $todayTotal roopa."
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
        else "Save cheythu: $listStr. Innathe total $todayTotal roopa."
    }

    fun spokenItemQuery(context: Context, q: ItemQuery, useMl: Boolean): String {
        val matched = itemsInRange(context, q.range)
            .filter { it.itemCanonical.equals(q.canonical, ignoreCase = true) }
        val rangeLbl = if (useMl) q.range.labelMl else q.range.labelEn
        if (matched.isEmpty()) {
            return if (useMl) "$rangeLbl ${q.canonical} ഒന്നും സേവ് ചെയ്തിട്ടില്ല (0 രൂപ)."
            else "$rangeLbl ${q.canonical} onnum save cheythittilla (0 roopa)."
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
        return if (useMl) "$rangeLbl $qtyStr ${q.canonical}, $totalAmt രൂപ."
        else "$rangeLbl $qtyStr ${q.canonical}, $totalAmt roopa."
    }

    fun spokenTotalBreakdown(context: Context, range: DateRange, useMl: Boolean): String {
        val items = itemsInRange(context, range)
        val rangeLbl = if (useMl) range.labelMl else range.labelEn
        if (items.isEmpty()) {
            return if (useMl) "$rangeLbl ചിലവുകൾ ഒന്നും സേവ് ചെയ്തിട്ടില്ല (0 രൂപ)."
            else "$rangeLbl expenses onnum save cheythittilla (0 roopa)."
        }
        val total = formatAmount(items.sumOf { it.amount })
        val bd = breakdownString(items)
        return if (useMl) "$rangeLbl ആകെ $total രൂപ. $bd."
        else "$rangeLbl total $total roopa. $bd."
    }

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
        val spec = CANONICAL_ITEMS.firstOrNull { it.pattern.containsMatchIn(text) && !it.uncountableDefault } ?: return null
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
            itemOriginal = raw.take(60),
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
            "(രൂപയ്ക്ക്|രൂപയ്ക്കു|രൂപ|ആയി|roopaykku|roopa|rupa|rs\\.?|inr|aayi|ayi)\\s+(?=(?:ഒരു|ഒന്ന്|രണ്ട്|രണ്ടു|മൂന്ന്|നാല്|അഞ്ച്|\\d+\\s+|oru\\s+|randu\\s+|ചായ|സിഗരറ്റ്|സിഗ്രറ്റ്|പെട്രോൾ|കാപ്പി|ഭക്ഷണം|chaya|chaaya|chai|tea|cigarette|petrol|coffee|food|recharge))",
            RegexOption.IGNORE_CASE
        )
        val out = mutableListOf<String>()
        for (part in initial) {
            val marked = boundaryRe.replace(part) { "${it.groupValues[1]}\u0000" }
            out.addAll(marked.split('\u0000').map { it.trim() }.filter { it.isNotEmpty() })
        }
        return out
    }

    private fun parseClause(clauseRaw: String): ParsedExpense? {
        val raw = normalize(clauseRaw)
        if (raw.isEmpty() || BLOCK_NON_EXPENSE_RE.containsMatchIn(raw)) return null
        if (raw.endsWith("?") || QUESTION_CUE_RE.containsMatchIn(raw)) return null
        if (isProfitQuery(raw) || isDeleteLastQuery(raw) || isTodayListQuery(raw)) return null

        val preNorm = normalizeRateWords(normalizeQuantityWords(raw))
        val withNums = replaceWordNumbers(preNorm)
        val matchedSpec = CANONICAL_ITEMS.firstOrNull { it.pattern.containsMatchIn(raw) }
        val hasSpendVerb = CONSUME_OR_SPEND_VERB_RE.containsMatchIn(raw)
        val defaultRate = matchedSpec?.let { defaultUnitPrice(it.canonical) }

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

        // 1. Extract explicit QUANTITY markers ("2 എണ്ണം", "2 ennam", fused "രണ്ടെണ്ണം" -> "2 എണ്ണം").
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

        // 3. Extract explicit rate override ("15 nte chaya", "പതിനഞ്ചിന്റെ ചായ", "special chaya").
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
        val numBeforeItem = firstNumPos != null && itemPos != null && firstNumPos < itemPos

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
            // Case B: Explicit rate override ("15 nte chaya", "Randu 15 nte chaya", "special chaya").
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
            // Case D: Explicit quantity ONLY ("ചായ രണ്ടെണ്ണം", "Chaaya randennam", "2 chaya ennam") -> unitPrice * qty!
            explicitQty != null && matchedSpec != null -> {
                qty = explicitQty!!
                val unit = defaultRate ?: 0.0
                unitPriceUsed = if (unit > 0.0) unit else null
                amount = unit * qty
            }
            // Case E: 2+ bare numbers ("2 chaya 24" -> qty=2, amount=24 total).
            remainingNums.size >= 2 && matchedSpec != null -> {
                qty = remainingNums[0].takeIf { it in 1.0..50.0 } ?: 1.0
                amount = remainingNums.last()
                if (qty >= 2.0) unitPriceUsed = amount / qty
            }
            // Case F: 1 bare number with NO currency ("രണ്ട് ചായ", "മൂന്ന് സിഗരറ്റ്", "ചായ 2", "chaya 15").
            remainingNums.size == 1 && matchedSpec != null -> {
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
            // Case G: Neither qty nor amount ("chaya kudichu", "cigarette valichu", "oru chaya") -> qty=1, permanent default price (NEVER 0!).
            remainingNums.isEmpty() && matchedSpec != null && (hasSpendVerb || defaultRate != null) -> {
                qty = explicitQty ?: 1.0
                val unit = defaultRate ?: 0.0
                unitPriceUsed = if (unit > 0.0) unit else null
                amount = unit * qty
            }
            // Case H: Unknown new item with explicit amount already handled in Case C; bare unknown -> skip.
            else -> return null
        }

        if (amount < 0.0 || amount > 500_000.0) return null
        if (explicitAmount == null && rateOverride == null && explicitQty == null && !hasSpendVerb && matchedSpec == null) return null

        val (canonical, category, uncountable) = if (matchedSpec != null) {
            Triple(matchedSpec.canonical, matchedSpec.category, matchedSpec.uncountableDefault)
        } else {
            var cleaned = work
                .replace(Regex("\\b(?:njan|oru|spent|paid|add|expense|buy|bought|valich\\w*|kudich\\w*|kazhich\\w*|adich\\w*|vaang\\w*|vang\\w*|eduth\\w*|poyi|poi|chilav\\w*|chelav\\w*|koduthu|roopa\\w*|roopaykku|rupa|rupees?|rs\\.?|inr|aayi|ayi|on|for|innu|the|a|an|my|vechu|each|nte)\\b", RegexOption.IGNORE_CASE), " ")
                .replace(Regex("ഞാൻ|ഒരു|വലിച്ച\\S*|കുടിച്ച\\S*|കഴിച്ച\\S*|അടിച്ച\\S*|വാങ്ങ\\S*|എടുത്ത\\S*|പോയി|ചിലവ\\S*|ചെലവ\\S*|കൊടുത്ത\\S*|രൂപ\\S*|ആയി|ഇന്ന്|വെച്ച്|വെച്ചു"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
            if (cleaned.length < 2) return null
            canonicalizeItem(cleaned)
        }

        val finalQty = if (uncountable) null else qty
        return ParsedExpense(
            amount = Math.round(amount * 100.0) / 100.0,
            category = category,
            note = canonical,
            itemCanonical = canonical,
            itemOriginal = raw.take(60),
            qty = finalQty,
            unit = "",
            unitPriceUsed = unitPriceUsed,
        )
    }

    /** Multi-item parser: handles mixed-price sentences, fused qty words, rate overrides, defaults, and multi-item saves. */
    fun parseExpenses(raw: String): List<ParsedExpense> {
        val text = normalize(raw)
        if (text.isEmpty() || text.length > 260) return emptyList()
        if (BLOCK_NON_EXPENSE_RE.containsMatchIn(text)) return emptyList()
        if (isProfitQuery(text) || isMonthlyQuery(text) || isTodayQuery(text) || isWeekQuery(text) || isTodayListQuery(text) || isDeleteLastQuery(text)) return emptyList()
        if (parseItemQuery(text) != null || parseRepeatItem(text) != null) return emptyList()
        if (text.endsWith("?")) return emptyList()

        // Mixed-price single item (e.g. "Randu chaya, onnu 12 onnu 15") must be parsed BEFORE comma splitting.
        parseMixedPriceSentence(text)?.let { return listOf(it) }

        return splitExpenseClauses(text).mapNotNull { parseClause(it) }
    }

    /** Back-compat single-expense parser. */
    fun parseExpense(raw: String): ParsedExpense? = parseExpenses(raw).firstOrNull()
}
