package com.ultron.phone

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.BatteryManager
import android.os.Build
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.text.Normalizer
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * Single shared deterministic offline command router used by BOTH:
 * - Foreground app (via VoicePlugin.routeLocal)
 * - Background / screen-off service (via WakeWordService.answerHeadlessly)
 *
 * Handles time, date/day, battery, and voice-first exact reminders with NO LLM,
 * NO network, and NO Activity launch required.
 */
object LocalCommandRouter {
    private const val TAG = "LocalCommandRouter"
    private const val PREFS_REMINDERS = "ultron_reminders"
    private const val KEY_ITEMS = "items"

    private val MALAYALAM_SCRIPT = Regex("[\\u0D00-\\u0D7F]")
    private val MANGLISH_HINT = Regex(
        "\\b(ethra|ethraya|ethrayayi|samayam|mani|manikku|aayi|ayi|ippo|ippol|divasam|theeyathi|thiyathi|innu|innathe|naale|ormippikku|ormipikku|ormippikane|ormipikkamo|ormikk|urangikko|orangikko|kazhinju|kazhinj|kazinj|kazhikkan|kudikkan|edukkan|cheyyan|parayu|para|undo|und|aano|aanu|ennu|cheyyu|njan|entha|enthu|engane|illa|undu|venam|ravile|uchakku|vaikunneram|rathri)\\b",
        RegexOption.IGNORE_CASE
    )

    // Broad reminder intent/verb detector including common Malayalam/Manglish STT mishears.
    private const val REMINDER_VERB_PATTERN =
        "(?:ormippik\\w*|ormipik\\w*|ormikk\\w*|ormeppik\\w*|ormappik\\w*|ormpikk\\w*|ormupikk\\w*|ormakk\\w*|ormippa\\w*|ormichu|ormiche|urangikk\\w*|orangikk\\w*|urampikk\\w*|remind(?:er|s|ed|ing)?|reminder\\s*vekk\\w*|reminder\\s*id\\w*|ഓർമ്മിപ്പ\\S*|ഓർമിപ്പ\\S*|ഓർമ്മിക്ക\\S*|ഓർമിക്ക\\S*|ഉറങ്ങിക്ക\\S*|റിമൈൻഡ\\S*)"
    private val REMINDER_VERB_RE = Regex(REMINDER_VERB_PATTERN, RegexOption.IGNORE_CASE)
    private val REMINDER_INTENT_RE = Regex(
        "(?:\\b(?:ormippik\\w*|ormipik\\w*|ormikk\\w*|ormeppik\\w*|ormappik\\w*|ormpikk\\w*|ormupikk\\w*|ormakk\\w*|ormippa\\w*|ormichu|ormiche|urangikk\\w*|orangikk\\w*|urampikk\\w*|remind(?:er)?|set\\s+(?:a\\s+)?reminder)\\b|ഓർമ്മിപ്പ|ഓർമിപ്പ|ഓർമ്മിക്ക|ഓർമിക്ക|ഉറങ്ങിക്ക|റിമൈൻഡ)",
        RegexOption.IGNORE_CASE
    )

    private val MALAYALAM_DAYS = mapOf(
        Calendar.SUNDAY to "ഞായറാഴ്ച",
        Calendar.MONDAY to "തിങ്കളാഴ്ച",
        Calendar.TUESDAY to "ചൊവ്വാഴ്ച",
        Calendar.WEDNESDAY to "ബുധനാഴ്ച",
        Calendar.THURSDAY to "വ്യാഴാഴ്ച",
        Calendar.FRIDAY to "വെള്ളിയാഴ്ച",
        Calendar.SATURDAY to "ശനിയാഴ്ച",
    )

    private val MALAYALAM_MONTHS = listOf(
        "ജനുവരി", "ഫെബ്രുവരി", "മാർച്ച്", "ഏപ്രിൽ", "മേയ്", "ജൂൺ",
        "ജൂലൈ", "ഓഗസ്റ്റ്", "സെപ്റ്റംബർ", "ഒക്ടോബർ", "നവംബർ", "ഡിസംബർ"
    )

    private val NUMBER_WORDS = mapOf(
        "a" to 1, "an" to 1, "one" to 1, "two" to 2, "three" to 3, "four" to 4, "five" to 5,
        "six" to 6, "seven" to 7, "eight" to 8, "nine" to 9, "ten" to 10, "eleven" to 11, "twelve" to 12,
        "fifteen" to 15, "twenty" to 20, "thirty" to 30, "forty" to 40, "fortyfive" to 45,
        "oru" to 1, "onna" to 1, "onnu" to 1, "randu" to 2, "rand" to 2, "moonnu" to 3, "moonu" to 3,
        "naalu" to 4, "naal" to 4, "anju" to 5, "anj" to 5, "aaru" to 6, "aar" to 6,
        "ezhu" to 7, "ezh" to 7, "ettu" to 8, "ett" to 8, "onpathu" to 9, "ombathu" to 9,
        "pathu" to 10, "pathinonnu" to 11, "panthrandu" to 12, "pantrandu" to 12,
        "ഒരു" to 1, "ഒന്ന്" to 1, "രണ്ട്" to 2, "രണ്ടു" to 2, "മൂന്ന്" to 3, "മൂന്നു" to 3,
        "നാല്" to 4, "നാലു" to 4, "അഞ്ച്" to 5, "അഞ്ചു" to 5, "ആറ്" to 6, "ആറു" to 6,
        "ഏഴ്" to 7, "ഏഴു" to 7, "എട്ട്" to 8, "എട്ടു" to 8, "ഒൻപത്" to 9, "ഒമ്പത്" to 9,
        "പത്ത്" to 10, "പതിനൊന്ന്" to 11, "പന്ത്രണ്ട്" to 12,
    )

    private val NUM_TOKEN = (
        listOf("\\d{1,3}") + NUMBER_WORDS.keys.sortedByDescending { it.length }.map { Regex.escape(it) }
    ).joinToString("|")

    data class RouteResult(
        val intent: String, // tool_time | tool_date | tool_battery | tool_reminder
        val reply: String,
        val log: String,
    )

    data class ParsedReminder(
        val triggerAtMs: Long,
        val task: String,
        val speechText: String,
        val confirmReply: String,
        val isRelative: Boolean,
    )

    private fun normalize(raw: String): String {
        return Normalizer.normalize(raw, Normalizer.Form.NFC)
            .replace("\u0d23\u0d4d\u200d", "\u0d7a")
            .replace("\u0d32\u0d4d\u200d", "\u0d7d")
            .replace("\u0d33\u0d4d\u200d", "\u0d7e")
            .replace(Regex("[\\u200c\\u200d]"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun stripWakeFiller(text: String): String {
        return text
            .replace(Regex("^(?:(?:hey|ok|okay)\\s+)?(?:ultron|friday|vision|jarvis|അൾട്രോൺ|അൾട്രോ|ആൾട്രോൺ|ആൾട്രോ)[\\s,.!?-]*", RegexOption.IGNORE_CASE), "")
            .replace(Regex("[\\s,.!?;:…—–।-]+$"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun malayalamToManglishForMatch(text: String): String {
        val replacements = listOf(
            "റിമൈൻഡറുകളെല്ലാം" to "ella reminder",
            "റിമൈൻഡറുകളും" to "reminder",
            "റിമൈൻഡറുകൾ" to "reminder",
            "റിമൈന്ററുകൾ" to "reminder",
            "റിമൈൻഡറും" to "reminder",
            "റിമൈൻഡർ" to "reminder",
            "റിമൈന്റർ" to "reminder",
            "മറന്നുകളയുക" to "marannu kalayu",
            "മറന്നുകളയൂ" to "marannu kalayu",
            "മറന്നുകള" to "marannu kalayu",
            "മറന്നു കളയുക" to "marannu kalayu",
            "മറന്നു കളയൂ" to "marannu kalayu",
            "മറന്നു കള" to "marannu kalayu",
            "മറന്നു" to "marannu",
            "ഓർമ്മിച്ചുവെച്ചിട്ടുണ്ട്" to "ormichu vechittundu",
            "ഓർമിച്ചുവെച്ചിട്ടുണ്ട്" to "ormichu vechittundu",
            "ഓർമ്മിച്ചു വെച്ചിട്ടുണ്ട്" to "ormichu vechittundu",
            "ഓർമിച്ചു വെച്ചിട്ടുണ്ട്" to "ormichu vechittundu",
            "ഓർമ്മിച്ചു വെച്ചവ" to "ormichu vechava",
            "ഓർമിച്ചു വെച്ചവ" to "ormichu vechava",
            "ഓർമ്മിച്ചു വയ്ക്കൂ" to "ormichu vekku",
            "ഓർമ്മിച്ചു വെക്കൂ" to "ormichu vekku",
            "ഓർമ്മിച്ചു വെക്ക്" to "ormichu vekku",
            "ഓർമ്മിച്ചുവെക്കൂ" to "ormichu vekku",
            "ഓർമ്മിച്ചുവെക്ക്" to "ormichu vekku",
            "ഓർമിച്ചു വെക്കൂ" to "ormichu vekku",
            "ഓർമിച്ചു വെക്ക്" to "ormichu vekku",
            "ഓർമ്മിച്ചു" to "ormichu",
            "ഓർമിച്ചു" to "ormichu",
            "വെച്ചിട്ടുണ്ട്" to "vechittundu",
            "വെച്ചിട്ടുള്ളത്" to "vechittundu",
            "വെച്ചിരിക്കുന്നത്" to "vechittundu",
            "വെച്ചവ" to "vechava",
            "വയ്ക്കൂ" to "vekku",
            "വയ്ക്കു" to "vekku",
            "വെയ്ക്കൂ" to "vekku",
            "വെയ്ക്ക്" to "vekku",
            "വെക്കൂ" to "vekku",
            "വെക്ക്" to "vekku",
            "ഓർക്കുക" to "orkkuka",
            "ഓർക്കൂ" to "orkkuka",
            "ഓർക്കു" to "orkkuka",
            "ഓർത്തിരിക്കൂ" to "orkkuka",
            "മെമ്മറി" to "memory",
            "ബാക്കിയുണ്ടോ" to "bakki und",
            "ബാക്കിയുണ്ട്" to "bakki und",
            "ബാക്കിയുള്ളത്" to "bakki",
            "ബാക്കിയുള്ള" to "bakki",
            "ബാക്കി" to "bakki",
            "എന്തൊക്കെയാണ്" to "enthokke",
            "എന്തൊക്കെയുണ്ട്" to "enthokke und",
            "എന്തൊക്കെ" to "enthokke",
            "ഏതൊക്കെയാണ്" to "ethokke",
            "ഏതൊക്കെ" to "ethokke",
            "എന്തെല്ലാം" to "enthokke",
            "ഏതെല്ലാം" to "ethokke",
            "ഉണ്ടോ" to "und",
            "ഉണ്ട്" to "und",
            "ഉള്ളത്" to "und",
            "ഉള്ള" to "und",
            "ഇനിയുള്ള" to "ini",
            "ഇനി" to "ini",
            "എൻ്റെ" to "ente",
            "എന്റെ" to "ente",
            "ഇപ്പോൾ" to "ippo",
            "ഇപ്പോ" to "ippo",
            "ഇപ്പൊ" to "ippo",
            "ഇത്" to "ithu",
            "അത്" to "athu",
            "ലിസ്റ്റ്" to "list",
            "ക്യാൻസൽ" to "cancel",
            "കാൻസൽ" to "cancel",
            "റദ്ദാക്കൂ" to "cancel",
            "റദ്ദാക്കുക" to "cancel",
            "കളയൂ" to "cancel",
            "നിർത്തൂ" to "nirthu",
            "നിർത്തുക" to "nirthu",
            "നിർത്തു" to "nirthu",
            "വേണ്ടാ" to "venda",
            "വേണ്ട" to "venda",
            "എല്ലാവരും" to "ella",
            "എല്ലാം" to "ella",
            "എല്ലാ" to "ella",
            "അവസാനത്തെ" to "last",
            "അവസാന" to "last",
            "ലാസ്റ്റ്" to "last",
            "ചെയ്യൂ" to "cheyyu",
            "ചെയ്യുക" to "cheyyu",
            "ചെയ്യണേ" to "cheyyu",
            "ചെയ്യ്" to "cheyyu",
            "പറയൂ" to "parayu",
            "പറയാമോ" to "parayu",
            "കാണിക്കൂ" to "show",
            "ഓർമ്മിപ്പിക്കാൻ" to "ormippikkaan",
            "ഓർമിപ്പിക്കാൻ" to "ormippikkaan",
            "ഓർമ്മിപ്പിക്കൂ" to "ormippikku",
            "ഓർമ്മിപ്പിക്കുക" to "ormippikku",
            "ഓർമ്മിപ്പിക്കണേ" to "ormippikku",
            "ഓർമിപ്പിക്കൂ" to "ormippikku",
            "ഓർമിപ്പിക്കണേ" to "ormippikku",
            "ഓർമ്മിക്കൂ" to "ormippikku",
            "ഓർമിക്കൂ" to "ormippikku",
            "ഓർമ്മിപ്പ" to "ormippik",
            "ഓർമിപ്പ" to "ormippik",
            "ഉറങ്ങിക്ക" to "urangikk",
        )
        var out = text.lowercase(Locale.ROOT)
        for ((src, dst) in replacements) {
            out = out.replace(src, " $dst ")
        }
        return out.replace(Regex("\\s+"), " ").trim()
    }

    private val HAS_CREATE_VERB_RE = Regex(
        "\\b(?:ormippik\\w*|ormipik\\w*|ormippikkaan|ormikk\\w*|ormeppik\\w*|ormappik\\w*|ormpikk\\w*|ormupikk\\w*|ormakk\\w*|ormippa\\w*|urangikk\\w*|orangikk\\w*|urampikk\\w*)\\b",
        RegexOption.IGNORE_CASE
    )
    private val HAS_TIME_EXPR_RE = Regex(
        "\\b\\d{1,2}[:.]\\d{2}\\b|\\b\\d+\\s*(?:seconds?|secs?|sec|minutes?|mins?|min|hours?|hrs?|hr|mani|manikku|manikk|nu|nnu|am|pm)\\b|മണി|മിനി|മണിക്കൂർ|സെക്കൻഡ്",
        RegexOption.IGNORE_CASE
    )

    private fun isMalayalamPreferred(raw: String): Boolean =
        MALAYALAM_SCRIPT.containsMatchIn(raw) || MANGLISH_HINT.containsMatchIn(raw)

    /**
     * Routes a spoken/typed command deterministically before any LLM call.
     * Order: MEMORY DELETE -> MEMORY LIST -> MEMORY EXPLICIT SAVE ->
     *        REMINDER CANCEL -> REMINDER LIST -> REMINDER CREATE ->
     *        TIME / DATE / BATTERY -> MEMORY AUTO-SAVE.
     * @param source `"service"` when called from WakeWordService, `"foreground"` when called from VoicePlugin.
     * @param prevUserText Optional previous user utterance for bare "ithu orkkuka".
     */
    fun route(context: Context, rawText: String, source: String, prevUserText: String? = null): RouteResult? {
        val cleaned = stripWakeFiller(normalize(rawText))
        if (cleaned.isEmpty()) return null
        val lower = cleaned.lowercase(Locale.ROOT)
        val matchText = malayalamToManglishForMatch(cleaned)
        val useMl = isMalayalamPreferred(cleaned)

        // 0. DAILY BRIEFING ("good morning", "suprabhatham", "daily briefing").
        if (DailyBriefing.isBriefingCommand(cleaned)) {
            val log = "route:tool_briefing source=$source"
            Log.i(TAG, log)
            return RouteResult("tool_briefing", "", log)
        }

        // 0a. MEMORY DELETE ("athu marannu kalayu: <fact>", "forget <fact>").
        val memDel = parseMemoryDelete(cleaned, matchText)
        if (memDel != null) {
            return handleMemoryDelete(context, memDel.query, memDel.deleteAll, useMl, source)
        }

        // 0b. MEMORY LIST ("enthellam ormichu vechittundu").
        if (isMemoryListQuery(matchText, cleaned)) {
            return handleMemoryList(context, useMl, source)
        }

        // 0c. MEMORY EXPLICIT SAVE ("ormichu vekku: <fact>", "ithu orkkuka", "remember: <fact>").
        // Checked BEFORE REMINDER_INTENT_RE because "ormichu" would otherwise trigger reminder clarify.
        val memSave = parseExplicitMemorySave(cleaned, matchText, prevUserText)
        if (memSave != null) {
            return handleMemorySave(context, memSave, useMl, source, saveSource = "explicit")
        }

        // 0d. EXPENSE MONTHLY SUMMARY ("Ee maasam ethra chilavaayi", "this month expenses").
        if (ExpenseStore.isMonthlyQuery(cleaned)) {
            val reply = ExpenseStore.spokenMonthlySummary(context, useMl)
            val log = "route:tool_expense_summary source=$source"
            Log.i(TAG, log)
            LocalActivityLog.append(context, "expense_query", log)
            return RouteResult("tool_expense_summary", reply, log)
        }

        // 0e. EXPENSE SAVE ("Petrolinu 300 poyi", "Chaya 20").
        val parsedExpense = ExpenseStore.parseExpense(cleaned)
        if (parsedExpense != null) {
            val saved = ExpenseStore.add(context, parsedExpense.amount, parsedExpense.category, parsedExpense.note)
            val amtStr = ExpenseStore.formatAmount(saved.amount)
            val reply = if (useMl) {
                "സേവ് ചെയ്തു: ${saved.note} ₹$amtStr (${saved.category})."
            } else {
                "Saved expense: ${saved.note} ₹$amtStr (${saved.category})."
            }
            val log = "expense:saved amount=$amtStr cat=${saved.category} date=${saved.date} note=\"${saved.note}\""
            return RouteResult("tool_expense_add", reply, log)
        }

        // 1. CANCEL FIRST (deterministic: reminder + cancel/nirthu/venda, before list and create).
        val cancelMatch = parseCancelReminder(cleaned, matchText)
        if (cancelMatch != null) {
            return cancelReminder(context, cancelMatch.query, cancelMatch.cancelAll, useMl, source)
        }

        // 2. LIST SECOND (reminder + enthokke/bakki/und/list/ini, NO ormippikku, NO time).
        if (isReminderListQuery(matchText, cleaned)) {
            return listReminders(context, useMl, source)
        }

        // 3. CREATE THIRD (only when create verb + time are present).
        val reminder = parseReminder(cleaned, System.currentTimeMillis())
        if (reminder != null) {
            val triggerClock = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(reminder.triggerAtMs))
            ReminderDebugLog.append(context, "reminder:parsed time=$triggerClock task=${reminder.task}")
            val id = scheduleExactReminder(context, reminder)
            if (id == null) {
                val log = "reminder:scheduled triggerAt=$triggerClock exact=false reason=permission_denied"
                Log.w(TAG, "route:tool_reminder_permission source=$source ($log)")
                return RouteResult(
                    "tool_reminder_permission",
                    if (useMl) "അലാം ആൻഡ് റിമൈൻഡർ അനുമതി ഓഫാണ്. ദയവായി അത് അനുവദിക്കുക." else "Exact alarm permission is off. Please allow Alarms and reminders for Ultron, then try again.",
                    log
                )
            }
            val log = "reminder:scheduled triggerAt=$triggerClock exact=true id=$id"
            Log.i(TAG, "route:tool_reminder source=$source $log task=\"${reminder.task}\"")
            return RouteResult("tool_reminder", reminder.confirmReply, log)
        }
        if (REMINDER_INTENT_RE.containsMatchIn(cleaned)) {
            val log = "reminder:parse_failed raw=\"$cleaned\""
            ReminderDebugLog.append(context, log)
            Log.w(TAG, "route:tool_reminder_clarify source=$source $log")
            val ask = if (useMl) {
                "ഏത് സമയത്താണ് ഓർമ്മിപ്പിക്കേണ്ടതെന്ന് മനസ്സിലായില്ല. ഉദാഹരണത്തിന്, 2 മിനിറ്റ് കഴിഞ്ഞ് ചായ കുടിക്കാൻ ഓർമ്മിപ്പിക്കൂ എന്ന് പറയൂ."
            } else {
                "I didn't catch the reminder time. Try saying, remind me in 2 minutes to drink tea, or remind me at 5:30 PM."
            }
            return RouteResult("tool_reminder_clarify", ask, log)
        }

        // 4. Time tool.
        if (isTimeQuery(lower, cleaned)) {
            val reply = formatCurrentTime(System.currentTimeMillis(), useMl)
            val log = "route:tool_time source=$source"
            Log.i(TAG, "$log reply=\"$reply\"")
            return RouteResult("tool_time", reply, log)
        }

        // 5. Date / day tool.
        if (isDateQuery(lower, cleaned)) {
            val tomorrow = lower.contains("tomorrow") || lower.contains("naale") || cleaned.contains("നാളെ")
            val reply = formatDate(System.currentTimeMillis(), useMl, tomorrow)
            val log = "route:tool_date source=$source"
            Log.i(TAG, "$log reply=\"$reply\"")
            return RouteResult("tool_date", reply, log)
        }

        // 6. Battery tool.
        if (isBatteryQuery(lower, cleaned)) {
            val reply = formatBattery(context, useMl)
            val log = "route:tool_battery source=$source"
            Log.i(TAG, "$log reply=\"$reply\"")
            return RouteResult("tool_battery", reply, log)
        }

        // 7. MEMORY AUTO-SAVE for clear personal facts (never questions, never commands/secrets).
        val autoFact = parseAutoMemoryFact(cleaned)
        if (autoFact != null) {
            return handleMemorySave(context, autoFact, useMl, source, saveSource = "auto")
        }

        return null
    }

    private fun isTimeQuery(lower: String, raw: String): Boolean {
        if (Regex("^(?:(?:what(?:'s| is) (?:the )?(?:current )?time(?: now| right now| please| in india)?)|(?:tell me (?:the )?time(?: now| please)?)|(?:current time)|(?:time(?: now| please)?)|(?:what time is it(?: now| right now)?)|(?:(?:ippo|ippol)\\s+)?(?:time|samayam|mani)\\s*(?:ethra(?:\\s*aayi|\\s*ayi|yayi)?|entha(?:\\s*aayi)?)(?:\\s*(?:parayu|para|pls|please))?|(?:ethra\\s+mani(?:\\s*aayi|\\s*ayi)?)(?:\\s*(?:parayu|para))?)$", RegexOption.IGNORE_CASE).matches(lower)) {
            return true
        }
        if (Regex("^(?:ഇപ്പോൾ\\s+|ഇപ്പോ\\s+)?(?:സമയം|ടൈം)\\s*(?:എത്ര|എത്രയായി|എത്ര\\s*ആയി|എന്താ)(?:\\s*(?:ആയി|ആണ്|പറയൂ|പറയാമോ|പറ))*$|^എത്ര\\s*മണി\\s*(?:ആയി|ആയത്)?(?:\\s*(?:പറയൂ|പറയാമോ))?$").matches(raw)) {
            return true
        }
        return false
    }

    private fun isDateQuery(lower: String, raw: String): Boolean {
        if (Regex("^(?:(?:what(?:'s| is) (?:the |today'?s |tomorrow'?s )?date(?: today| tomorrow)?)|(?:today'?s date)|(?:tomorrow'?s date)|(?:what day(?: is it| is today| is tomorrow)?)|(?:which day(?: is it| is today| is tomorrow)?)|(?:date(?: today| now| please)?)|(?:(?:innu|innathe|naale)\\s+(?:(?:entha|enthu|ethu|aethu|ethra)\\s+)?(?:date|theeyathi|thiyathi|day|divasam)(?:\\s+(?:ethra|entha|enthu|aanu|aano|aayi|parayu|para))*)|(?:(?:date|theeyathi|thiyathi|divasam)\\s+(?:ethra|entha)(?:\\s*(?:aayi|aanu|parayu|para))?))$", RegexOption.IGNORE_CASE).matches(lower)) {
            return true
        }
        if (Regex("^(?:(?:ഇന്ന്|ഇന്നത്തെ|നാളെ|നാളത്തെ)\\s+(?:(?:ഏത്|എന്ത്|എന്താ|എത്ര)\\s+)?(?:തീയതി|ദിവസം|ദിവസമാണ്|ഡേ|ആഴ്ച)(?:\\s*(?:എന്താണ്|എന്താ|എത്ര|എത്രയാണ്|ഏതാണ്|ഏത്|ആണ്|പറയൂ|പറയാമോ))*|തീയതി\\s*(?:എത്ര|എത്രയാണ്))$").matches(raw)) {
            return true
        }
        return false
    }

    private fun isBatteryQuery(lower: String, raw: String): Boolean {
        if (Regex("^(?:(?:what(?:'s| is) (?:my |the )?battery(?: level| status| percentage)?)|(?:how much battery(?: do i have| is left| left)?)|(?:(?:my )?battery(?: level| status| percentage| percent)?)|(?:is (?:my |the )?(?:phone |battery )?charging)|(?:(?:battery|charge|charging)\\s+(?:ethra(?:\\s*(?:und|undu|aayi|percentage))?|percentage|level|status|undo|undu|aano)(?:\\s*(?:parayu|para))?)|(?:charge\\s*(?:undo|ethra(?:\\s*und|\\s*undu)?)))$", RegexOption.IGNORE_CASE).matches(lower)) {
            return true
        }
        if (Regex("^(?:ബാറ്ററി|ചാർജ്|ചാർജ്ജ്)(?:\\s*(?:എത്ര|എത്രയാണ്|എത്രയുണ്ട്|ശതമാനം|ഉണ്ടോ|ആണോ|നില|സ്റ്റാറ്റസ്|പറയൂ|പറയാമോ))*$").matches(raw)) {
            return true
        }
        return false
    }

    private fun formatCurrentTime(nowMs: Long, useMl: Boolean): String {
        val cal = Calendar.getInstance().apply { timeInMillis = nowMs }
        val h24 = cal.get(Calendar.HOUR_OF_DAY)
        val m = cal.get(Calendar.MINUTE)
        val h12 = if (h24 % 12 == 0) 12 else h24 % 12
        val minPad = "%02d".format(m)
        if (!useMl) {
            val ampm = if (h24 < 12) "AM" else "PM"
            return "It's $h12:$minPad $ampm."
        }
        val period = when (h24) {
            in 4..11 -> "രാവിലെ"
            in 12..15 -> "ഉച്ചയ്ക്ക്"
            in 16..18 -> "വൈകുന്നേരം"
            else -> "രാത്രി"
        }
        return if (m == 0) {
            "ഇപ്പോൾ സമയം $period $h12 മണി ആണ്."
        } else {
            "ഇപ്പോൾ സമയം $period $h12:$minPad ആണ്."
        }
    }

    private fun formatDate(nowMs: Long, useMl: Boolean, tomorrow: Boolean): String {
        val cal = Calendar.getInstance().apply {
            timeInMillis = nowMs
            if (tomorrow) add(Calendar.DAY_OF_YEAR, 1)
        }
        if (!useMl) {
            val fmt = SimpleDateFormat("EEEE, MMMM d, yyyy", Locale.US)
            val label = if (tomorrow) "Tomorrow" else "Today"
            return "$label is ${fmt.format(Date(cal.timeInMillis))}."
        }
        val dayName = MALAYALAM_DAYS[cal.get(Calendar.DAY_OF_WEEK)] ?: ""
        val monthName = MALAYALAM_MONTHS.getOrElse(cal.get(Calendar.MONTH)) { "" }
        val dayNum = cal.get(Calendar.DAY_OF_MONTH)
        val year = cal.get(Calendar.YEAR)
        val label = if (tomorrow) "നാളെ" else "ഇന്ന്"
        return "$label $dayName, $year $monthName $dayNum ആണ്."
    }

    private fun formatBattery(context: Context, useMl: Boolean): String {
        val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        var pct = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        var charging = bm?.isCharging ?: false
        if (pct !in 0..100) {
            // Fallback to sticky ACTION_BATTERY_CHANGED intent when property is unavailable.
            val intent = context.registerReceiver(null, android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            if (intent != null) {
                val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
                if (level >= 0 && scale > 0) pct = (level * 100) / scale
                val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
                charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
            }
        }
        if (pct !in 0..100) {
            return if (useMl) "ബാറ്ററി നില ഇപ്പോൾ വായിക്കാൻ കഴിഞ്ഞില്ല." else "I couldn't read the battery level right now."
        }
        return if (useMl) {
            if (charging) "ബാറ്ററി ഇപ്പോൾ $pct ശതമാനം ആണ്, ചാർജ് ചെയ്യുന്നുണ്ട്."
            else "ബാറ്ററി ഇപ്പോൾ $pct ശതമാനം ആണ്."
        } else {
            "Your battery is at $pct percent${if (charging) ", and charging" else ""}."
        }
    }

    private fun parseNumber(token: String): Int? {
        val clean = token.trim().lowercase(Locale.ROOT)
        clean.toIntOrNull()?.let { return it }
        return NUMBER_WORDS[clean]
    }

    private fun detectDayPeriod(text: String): String? {
        val lower = text.lowercase(Locale.ROOT)
        return when {
            Regex("\\b(ravile|morning|am|a\\.m\\.)\\b|രാവിലെ").containsMatchIn(lower) -> "am"
            Regex("\\b(uchakku|afternoon|noon|vaikunneram|evening|pm|p\\.m\\.)\\b|ഉച്ചയ്ക്ക്|വൈകുന്നേരം").containsMatchIn(lower) -> "pm"
            Regex("\\b(rathri|night)\\b|രാത്രി").containsMatchIn(lower) -> "night"
            else -> null
        }
    }

    private fun computeClockTrigger(hourInput: Int, minute: Int, periodHint: String?, tomorrow: Boolean, nowMs: Long): Pair<Long, Calendar>? {
        if (minute !in 0..59 || hourInput !in 0..23) return null
        val now = Calendar.getInstance().apply { timeInMillis = nowMs }
        var hour24 = hourInput
        val hasExplicitAmPm = periodHint != null
        when (periodHint) {
            "am" -> {
                if (hourInput in 1..12) hour24 = if (hourInput == 12) 0 else hourInput
            }
            "pm" -> {
                if (hourInput in 1..12) hour24 = if (hourInput == 12) 12 else hourInput + 12
            }
            "night" -> {
                if (hourInput in 1..12) {
                    hour24 = when {
                        hourInput == 12 -> 0
                        hourInput in 7..11 -> hourInput + 12
                        else -> hourInput // rathri 1..6 = late night AM
                    }
                }
            }
        }
        val at = Calendar.getInstance().apply {
            timeInMillis = nowMs
            if (tomorrow) add(Calendar.DAY_OF_YEAR, 1)
            set(Calendar.HOUR_OF_DAY, hour24)
            set(Calendar.MINUTE, minute)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        // For ambiguous 1..12 clock times (e.g. "1 manikku"), pick the next upcoming slot.
        val ambiguous12h = !hasExplicitAmPm && hourInput in 1..12 && !tomorrow
        while (at.timeInMillis <= now.timeInMillis + 1_000L) {
            at.add(Calendar.HOUR_OF_DAY, if (ambiguous12h) 12 else 24)
        }
        return at.timeInMillis to at
    }

    private fun cleanTask(task: String): String {
        return task
            .replace(Regex("^(?:to|about|that|for)\\s+", RegexOption.IGNORE_CASE), "")
            .replace(Regex("\\s*$REMINDER_VERB_PATTERN\\s*$", RegexOption.IGNORE_CASE), "")
            .replace(Regex("\\s*(?:please|plz|pls)\\s*$", RegexOption.IGNORE_CASE), "")
            .replace(Regex("^[\\s,.!?;:…—–।-]+|[\\s,.!?;:…—–।-]+$"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun formatConfirmClock(ms: Long): String {
        val cal = Calendar.getInstance().apply { timeInMillis = ms }
        val h24 = cal.get(Calendar.HOUR_OF_DAY)
        val m = cal.get(Calendar.MINUTE)
        val h12 = if (h24 % 12 == 0) 12 else h24 % 12
        return "$h12:${"%02d".format(m)} ${if (h24 < 12) "AM" else "PM"}"
    }

    private fun buildClockReminder(
        raw: String,
        hourRaw: Int,
        minute: Int,
        taskRaw: String,
        periodHint: String?,
        tomorrow: Boolean,
        nowMs: Long,
        style: String, // "ml" | "manglish" | "en"
    ): ParsedReminder? {
        val task = cleanTask(taskRaw).ifBlank { if (style == "en") "check your reminder" else "ഓർമ്മിപ്പിക്കൽ" }
        val (triggerAtMs, cal) = computeClockTrigger(hourRaw, minute, periodHint, tomorrow, nowMs) ?: return null
        val h24 = cal.get(Calendar.HOUR_OF_DAY)
        val h12 = if (h24 % 12 == 0) 12 else h24 % 12
        val minPad = "%02d".format(minute)
        val displayClock = if (minute == 0) "$h12" else "$h12:$minPad"
        val confirmClock = "$h12:$minPad ${if (h24 < 12) "AM" else "PM"}"
        return when (style) {
            "ml" -> ParsedReminder(
                triggerAtMs = triggerAtMs,
                task = task,
                speechText = "$displayClock മണി ആയി, $task സമയം ആയി.",
                confirmReply = "ശരി, $confirmClock-ന് $task ഞാൻ ഓർമ്മിപ്പിക്കാം.",
                isRelative = false,
            )
            "manglish" -> ParsedReminder(
                triggerAtMs = triggerAtMs,
                task = task,
                // Malayalam script wrapper keeps Google ml-IN TTS reliably active while preserving natural task wording.
                speechText = "$displayClock മണി ആയി, $task സമയം ആയി.",
                confirmReply = "ശരി, $confirmClock-ന് $task ഞാൻ ഓർമ്മിപ്പിക്കാം.",
                isRelative = false,
            )
            else -> ParsedReminder(
                triggerAtMs = triggerAtMs,
                task = task,
                speechText = "It's $confirmClock, time to $task.",
                confirmReply = "Got it, I'll remind you at $confirmClock to $task.",
                isRelative = false,
            )
        }
    }

    private fun buildRelativeReminder(
        seconds: Long,
        taskRaw: String,
        nowMs: Long,
        style: String, // "ml" | "manglish" | "en"
    ): ParsedReminder? {
        if (seconds < 1L || seconds > 7L * 24L * 3600L) return null
        val task = cleanTask(taskRaw).ifBlank { if (style == "en") "check your reminder" else "ഓർമ്മിപ്പിക്കൽ" }
        val triggerAtMs = nowMs + seconds * 1_000L
        val exactClock = formatConfirmClock(triggerAtMs)
        val spanText = when {
            seconds % 3600L == 0L -> {
                val h = seconds / 3600L
                if (style == "en") "$h ${if (h == 1L) "hour" else "hours"}" else "$h മണിക്കൂർ"
            }
            seconds % 60L == 0L -> {
                val m = seconds / 60L
                if (style == "en") "$m ${if (m == 1L) "minute" else "minutes"}" else "$m മിനിറ്റ്"
            }
            else -> if (style == "en") "$seconds seconds" else "$seconds സെക്കൻഡ്"
        }
        return when (style) {
            "ml", "manglish" -> ParsedReminder(
                triggerAtMs = triggerAtMs,
                task = task,
                speechText = "സമയം ആയി, $task സമയം ആയി.",
                confirmReply = "ശരി, $spanText കഴിഞ്ഞ് $exactClock-ന് $task ഞാൻ ഓർമ്മിപ്പിക്കാം.",
                isRelative = true,
            )
            else -> ParsedReminder(
                triggerAtMs = triggerAtMs,
                task = task,
                speechText = "Time to $task.",
                confirmReply = "Got it, I'll remind you at $exactClock to $task.",
                isRelative = true,
            )
        }
    }

    /**
     * Parses Malayalam, Manglish, and English voice reminder commands into an exact trigger time + natural TTS text.
     */
    fun parseReminder(rawText: String, nowMs: Long = System.currentTimeMillis()): ParsedReminder? {
        val normalized = stripWakeFiller(normalize(rawText))
        if (normalized.isEmpty()) return null
        // Allow reminder verb at start too (e.g. "ormippikku 2 minute kazhinj chaya kudikkan").
        val cleaned = normalized
            .replace(Regex("^$REMINDER_VERB_PATTERN[\\s,.!?-]+", RegexOption.IGNORE_CASE), "")
            .trim()
        val hasMlScript = MALAYALAM_SCRIPT.containsMatchIn(normalized)
        val style = if (hasMlScript) "ml" else if (MANGLISH_HINT.containsMatchIn(normalized)) "manglish" else "en"
        val tomorrow = Regex("\\b(tomorrow|naale)\\b|നാളെ", RegexOption.IGNORE_CASE).containsMatchIn(normalized)
        val period = detectDayPeriod(normalized)
        val hasRemindWord = REMINDER_VERB_RE.containsMatchIn(normalized)

        // A. Manglish / Malayalam relative: "2 minute kazhinj chaya kudikkan ormippikku" / "2 മിനിറ്റിനുള്ളിൽ ..."
        val mlRelRe = Regex(
            "^(?:നാളെ\\s+|naale\\s+)?($NUM_TOKEN)\\s*(seconds?|secs?|sec|minutes?|mins?|min|hours?|hrs?|hr|സെക്കൻഡ്|സെക്കന്റ്|സെക്കൻഡിൽ|മിനിറ്റ്|മിനിട്ട്|മിനിറ്റിൽ|മിനിറ്റിനുള്ളിൽ|മിനിറ്റിനു|മണിക്കൂർ|മണിക്കൂറിൽ|മണിക്കൂറിനുള്ളിൽ)(?:\\s*(?:കഴിഞ്ഞ്|കഴിഞ്ഞു|കഴിഞ്ഞാൽ|kazhinju|kazhinj|kazinj|kazhinjal|aakumbol|akumbol|ulllil|ullil|after|il))?(?:\\s+(.*))?$",
            RegexOption.IGNORE_CASE
        )
        mlRelRe.find(cleaned)?.let { m ->
            val hasRelConnector = Regex("കഴിഞ്ഞ്|കഴിഞ്ഞു|കഴിഞ്ഞാൽ|kazhinj|kazinj|ullil|നുള്ളിൽ|മിനിറ്റിൽ|മണിക്കൂറിൽ|സെക്കൻഡിൽ|after", RegexOption.IGNORE_CASE).containsMatchIn(cleaned)
            if (hasRemindWord && hasRelConnector) {
                val n = parseNumber(m.groupValues[1]) ?: return@let
                val unit = m.groupValues[2].lowercase(Locale.ROOT)
                val mult = when {
                    unit.startsWith("h") || unit.contains("മണിക്കൂർ") -> 3600L
                    unit.startsWith("m") || unit.contains("മിനി") -> 60L
                    else -> 1L
                }
                buildRelativeReminder(n * mult, m.groupValues[3], nowMs, style)?.let { return it }
            }
        }

        // B. Manglish / Malayalam clock time:
        //    - "1 manikku food kazhikkan ormippikku"
        //    - "12.30 nu chaya kudikkan ormippikku"
        //    - "12:30-ന് ഫുഡ് കഴിക്കാൻ ഓർമ്മിപ്പിക്കൂ"
        //    - "7 nu call cheyyan urangikko"
        val mlClockRe = Regex(
            "^(?:(?:നാളെ|naale|രാവിലെ|ravile|ഉച്ചയ്ക്ക്|uchakku|വൈകുന്നേരം|vaikunneram|രാത്രി|rathri)\\s+)*($NUM_TOKEN)(?:[:. ](\\d{2}))?\\s*(ara|അര)?\\s*(a\\.?m\\.?|p\\.?m\\.?|am|pm)?\\s*(?:[-–]\\s*)?(?:manikku|manikk|mani\\s+aakumbol|mani\\s+akumbol|mani|nu|nnu|മണിക്ക്|മണിക്കു|മണി\\s+ആകുമ്പോൾ|മണി\\s+ആകുമ്പോ|മണി|ന്|നു)(?:\\s+(.*))?$",
            RegexOption.IGNORE_CASE
        )
        mlClockRe.find(cleaned)?.let { m ->
            if (hasRemindWord) {
                val hour = parseNumber(m.groupValues[1]) ?: return@let
                val min = when {
                    m.groupValues[2].isNotEmpty() -> m.groupValues[2].toIntOrNull() ?: return@let
                    m.groupValues[3].isNotEmpty() -> 30
                    else -> 0
                }
                val p = when {
                    m.groupValues[4].lowercase(Locale.ROOT).startsWith("a") -> "am"
                    m.groupValues[4].lowercase(Locale.ROOT).startsWith("p") -> "pm"
                    else -> period
                }
                buildClockReminder(cleaned, hour, min, m.groupValues[5], p, tomorrow, nowMs, style)?.let { return it }
            }
        }

        // C. English relative: "remind me in 2 minutes to eat food" / "set reminder for 2 minutes"
        val enRelFirst = Regex(
            "^(?:remind me|set(?: a)? reminder)(?:\\s+(?:in|after|for))\\s+($NUM_TOKEN)\\s*-?\\s*(seconds?|secs?|sec|minutes?|mins?|min|hours?|hrs?|hr)(?:\\s+(?:to|about|that)\\s+(.+))?$",
            RegexOption.IGNORE_CASE
        )
        enRelFirst.find(normalized)?.let { m ->
            val n = parseNumber(m.groupValues[1]) ?: return@let
            val unit = m.groupValues[2].lowercase(Locale.ROOT)
            val mult = if (unit.startsWith("h")) 3600L else if (unit.startsWith("m")) 60L else 1L
            val task = m.groupValues[3].ifBlank { "check your reminder" }
            buildRelativeReminder(n * mult, task, nowMs, "en")?.let { return it }
        }

        // D. English relative reversed: "remind me to eat food in 2 minutes"
        val enRelLast = Regex(
            "^(?:remind me|set(?: a)? reminder)\\s+(?:to|about|that)\\s+(.+?)\\s+(?:in|after)\\s+($NUM_TOKEN)\\s*-?\\s*(seconds?|secs?|sec|minutes?|mins?|min|hours?|hrs?|hr)$",
            RegexOption.IGNORE_CASE
        )
        enRelLast.find(normalized)?.let { m ->
            val n = parseNumber(m.groupValues[2]) ?: return@let
            val unit = m.groupValues[3].lowercase(Locale.ROOT)
            val mult = if (unit.startsWith("h")) 3600L else if (unit.startsWith("m")) 60L else 1L
            buildRelativeReminder(n * mult, m.groupValues[1], nowMs, "en")?.let { return it }
        }

        // E. English clock time: "remind me (tomorrow) at 1:30 pm to eat food" (also supports 1.30)
        val enClockFirst = Regex(
            "^(?:remind me|set(?: a)? reminder)(?:\\s+tomorrow)?\\s+(?:at|for)\\s+(\\d{1,2})(?:[:. ](\\d{2}))?\\s*(a\\.?m\\.?|p\\.m\\.?|am|pm)?(?:\\s+tomorrow)?(?:\\s+(?:to|about|that)\\s+(.+))?$",
            RegexOption.IGNORE_CASE
        )
        enClockFirst.find(normalized)?.let { m ->
            val hour = m.groupValues[1].toIntOrNull() ?: return@let
            val min = if (m.groupValues[2].isNotEmpty()) m.groupValues[2].toIntOrNull() ?: return@let else 0
            val p = when {
                m.groupValues[3].lowercase(Locale.ROOT).startsWith("a") -> "am"
                m.groupValues[3].lowercase(Locale.ROOT).startsWith("p") -> "pm"
                else -> period
            }
            val task = m.groupValues[4].ifBlank { "check your reminder" }
            buildClockReminder(normalized, hour, min, task, p, tomorrow, nowMs, "en")?.let { return it }
        }

        // F. English clock time reversed: "remind me to eat food (tomorrow) at 1:30 pm"
        val enClockLast = Regex(
            "^(?:remind me|set(?: a)? reminder)\\s+(?:to|about|that)\\s+(.+?)(?:\\s+tomorrow)?\\s+at\\s+(\\d{1,2})(?:[:. ](\\d{2}))?\\s*(a\\.?m\\.?|p\\.m\\.?|am|pm)?(?:\\s+tomorrow)?$",
            RegexOption.IGNORE_CASE
        )
        enClockLast.find(normalized)?.let { m ->
            val hour = m.groupValues[2].toIntOrNull() ?: return@let
            val min = if (m.groupValues[3].isNotEmpty()) m.groupValues[3].toIntOrNull() ?: return@let else 0
            val p = when {
                m.groupValues[4].lowercase(Locale.ROOT).startsWith("a") -> "am"
                m.groupValues[4].lowercase(Locale.ROOT).startsWith("p") -> "pm"
                else -> period
            }
            buildClockReminder(normalized, hour, min, m.groupValues[1], p, tomorrow, nowMs, "en")?.let { return it }
        }

        return null
    }

    private data class CancelMatch(val query: String, val cancelAll: Boolean)

    private fun isReminderListQuery(matchText: String, raw: String): Boolean {
        if (!Regex("\\breminders?\\b", RegexOption.IGNORE_CASE).containsMatchIn(matchText)) return false
        if (HAS_CREATE_VERB_RE.containsMatchIn(matchText)) return false
        if (HAS_TIME_EXPR_RE.containsMatchIn(matchText) || HAS_TIME_EXPR_RE.containsMatchIn(raw)) return false
        // Standalone "reminder" / "reminders" or any list/pending indicator word.
        if (Regex("^reminders?$", RegexOption.IGNORE_CASE).matches(matchText)) return true
        return Regex("\\b(?:enthokke|ethokke|entokke|bakki\\w*|und\\w*|list|ini|show|pending|active|what|which|ethra|ippo)\\b", RegexOption.IGNORE_CASE)
            .containsMatchIn(matchText)
    }

    private fun parseCancelReminder(raw: String, matchText: String): CancelMatch? {
        val hasRem = Regex("\\breminders?\\b", RegexOption.IGNORE_CASE).containsMatchIn(matchText)
        val hasCancelWord = Regex("\\b(?:cancel|delete|remove|clear|stop|nirthu|nirth|venda|vendaa)\\b", RegexOption.IGNORE_CASE).containsMatchIn(matchText)
        if (!hasRem || !hasCancelWord) return null

        val cancelAll = Regex("\\b(?:all|every|ella)\\b", RegexOption.IGNORE_CASE).containsMatchIn(matchText)
        if (cancelAll) return CancelMatch(query = "", cancelAll = true)

        val fillerWords = setOf(
            "reminder", "reminders", "cancel", "delete", "remove", "clear", "stop",
            "nirthu", "nirth", "venda", "vendaa", "cheyyu", "cheyy", "chey", "please", "plz", "pls",
            "last", "latest", "recent", "the", "my", "ente", "oru", "for", "about", "to", "a", "an",
            "ippo", "ippol", "ini", "um", "aano", "aanu", "parayu"
        )
        val taskTokens = matchText
            .split(Regex("[\\s,.!?;:…—–।-]+"))
            .map { it.trim() }
            .filter { it.isNotEmpty() && it.lowercase(Locale.ROOT) !in fillerWords }
        val query = taskTokens.joinToString(" ").trim()
        return CancelMatch(query = query, cancelAll = false)
    }

    private fun readPendingReminders(context: Context): MutableList<JSONObject> {
        val now = System.currentTimeMillis()
        val prefs = context.getSharedPreferences(PREFS_REMINDERS, Context.MODE_PRIVATE)
        val arr = try {
            JSONArray(prefs.getString(KEY_ITEMS, "[]") ?: "[]")
        } catch (_: Exception) {
            JSONArray()
        }
        val active = mutableListOf<JSONObject>()
        var changed = false
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val at = obj.optLong("at", 0L)
            if (at > now - 30_000L) {
                active.add(obj)
            } else {
                changed = true
            }
        }
        if (changed) writeReminders(context, active)
        return active
    }

    private fun writeReminders(context: Context, list: List<JSONObject>) {
        val arr = JSONArray()
        list.forEach { arr.put(it) }
        context.getSharedPreferences(PREFS_REMINDERS, Context.MODE_PRIVATE)
            .edit().putString(KEY_ITEMS, arr.toString()).commit()
    }

    private fun listReminders(context: Context, useMl: Boolean, source: String): RouteResult {
        val pending = readPendingReminders(context).sortedBy { it.optLong("at", 0L) }
        val log = "reminder:list count=${pending.size}"
        ReminderDebugLog.append(context, log)
        Log.i(TAG, "route:tool_reminder_list source=$source $log")
        if (pending.isEmpty()) {
            val reply = if (useMl) "ഇപ്പോൾ റിമൈൻഡറുകൾ ഒന്നുമില്ല." else "You have no pending reminders."
            return RouteResult("tool_reminder_list", reply, log)
        }
        val parts = pending.map { obj ->
            val time = formatConfirmClock(obj.optLong("at", 0L))
            val task = obj.optString("task", "reminder")
            if (useMl) "$time-ന് $task" else "$time, $task"
        }
        val reply = if (useMl) {
            if (pending.size == 1) "നിങ്ങൾക്ക് 1 റിമൈൻഡർ ഉണ്ട്: ${parts[0]}."
            else "നിങ്ങൾക്ക് ${pending.size} റിമൈൻഡറുകൾ ഉണ്ട്: ${parts.joinToString(", ")}."
        } else {
            if (pending.size == 1) "You have 1 reminder: ${parts[0]}."
            else "You have ${pending.size} reminders: ${parts.joinToString("; ")}."
        }
        return RouteResult("tool_reminder_list", reply, log)
    }

    private fun cancelReminder(context: Context, query: String, cancelAll: Boolean, useMl: Boolean, source: String): RouteResult {
        val pending = readPendingReminders(context)
        if (pending.isEmpty()) {
            val log = "reminder:cancelled count=0 reason=none_pending"
            ReminderDebugLog.append(context, log)
            val reply = if (useMl) "ക്യാൻസൽ ചെയ്യാൻ റിമൈൻഡറുകൾ ഒന്നുമില്ല." else "There are no pending reminders to cancel."
            return RouteResult("tool_reminder_cancel", reply, log)
        }
        if (cancelAll) {
            for (obj in pending) cancelAlarmIntent(context, obj.optInt("id", -1))
            val count = pending.size
            writeReminders(context, emptyList())
            val log = "reminder:cancelled all=true count=$count"
            ReminderDebugLog.append(context, log)
            Log.i(TAG, "route:tool_reminder_cancel source=$source $log")
            val reply = if (useMl) "എല്ലാ $count റിമൈൻഡറുകളും ക്യാൻസൽ ചെയ്തു." else "Cancelled all $count reminders."
            return RouteResult("tool_reminder_cancel", reply, log)
        }
        val target = if (query.isBlank()) {
            pending.last()
        } else {
            val q = query.lowercase(Locale.ROOT).trim()
            val qWords = q.split(Regex("\\s+")).filter { it.length >= 2 }
            pending.asReversed().firstOrNull { obj ->
                val task = obj.optString("task", "").lowercase(Locale.ROOT)
                task.contains(q) || qWords.any { w -> task.contains(w) }
            }
        }
        if (target == null) {
            val log = "reminder:cancelled count=0 query=\"$query\""
            ReminderDebugLog.append(context, log)
            val reply = if (useMl) "$query എന്ന് ഒരു റിമൈൻഡർ കണ്ടെത്തിയില്ല." else "I couldn't find a reminder matching $query."
            return RouteResult("tool_reminder_cancel", reply, log)
        }
        val targetId = target.optInt("id", -1)
        val targetTask = target.optString("task", "reminder")
        val targetTime = formatConfirmClock(target.optLong("at", 0L))
        cancelAlarmIntent(context, targetId)
        val remaining = pending.filter { it.optInt("id", -1) != targetId }
        writeReminders(context, remaining)
        val log = "reminder:cancelled id=$targetId task=$targetTask"
        ReminderDebugLog.append(context, log)
        Log.i(TAG, "route:tool_reminder_cancel source=$source $log")
        val reply = if (useMl) {
            "$targetTime-നുള്ള $targetTask റിമൈൻഡർ ക്യാൻസൽ ചെയ്തു."
        } else {
            "Cancelled your $targetTime reminder for $targetTask."
        }
        return RouteResult("tool_reminder_cancel", reply, log)
    }

    private fun cancelAlarmIntent(context: Context, id: Int) {
        if (id <= 0) return
        try {
            val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val intent = Intent(context, ReminderAlarmReceiver::class.java).apply {
                action = ReminderAlarmReceiver.ACTION_TRIGGER
            }
            val piFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val pi = PendingIntent.getBroadcast(context, id, intent, piFlags)
            alarmManager.cancel(pi)
            pi.cancel()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to cancel alarm id=$id", e)
        }
    }

    private fun nextReminderId(context: Context): Int {
        val prefs = context.getSharedPreferences(PREFS_REMINDERS, Context.MODE_PRIVATE)
        val next = (prefs.getInt("next_id", 1000) + 1).coerceAtLeast(1001)
        prefs.edit().putInt("next_id", next).commit()
        return next
    }

    private fun scheduleAlarmForEntry(context: Context, id: Int, triggerAtMs: Long, task: String, speechText: String): Boolean {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        if (!ReminderDebugLog.canScheduleExactAlarms(context)) return false
        val intent = Intent(context, ReminderAlarmReceiver::class.java).apply {
            action = ReminderAlarmReceiver.ACTION_TRIGGER
            putExtra(ReminderAlarmReceiver.EXTRA_ID, id)
            putExtra(ReminderAlarmReceiver.EXTRA_TASK, task)
            putExtra(ReminderAlarmReceiver.EXTRA_SPEECH, speechText)
        }
        val piFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val pendingIntent = PendingIntent.getBroadcast(context, id, intent, piFlags)
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pendingIntent)
            } else {
                alarmManager.setExact(AlarmManager.RTC_WAKEUP, triggerAtMs, pendingIntent)
            }
            true
        } catch (se: SecurityException) {
            Log.e(TAG, "Exact alarm SecurityException for id=$id", se)
            false
        }
    }

    /** Called by BootReceiver after reboot/update to re-arm all upcoming persisted reminders. */
    fun rescheduleAllPending(context: Context) {
        val now = System.currentTimeMillis()
        val pending = readPendingReminders(context).filter { it.optLong("at", 0L) > now + 1_000L }
        writeReminders(context, pending)
        var rescheduled = 0
        for (obj in pending) {
            val id = obj.optInt("id", -1)
            val at = obj.optLong("at", 0L)
            val task = obj.optString("task", "reminder")
            val speech = obj.optString("speech", "Time to $task.")
            if (id > 0 && scheduleAlarmForEntry(context, id, at, task, speech)) {
                rescheduled += 1
            }
        }
        ReminderDebugLog.append(context, "reminder:rescheduled count=$rescheduled total=${pending.size}")
    }

    /** Returns a concise one-line summary of reminders scheduled for today (used by DailyBriefing). */
    fun todayRemindersSummary(context: Context): String {
        val now = System.currentTimeMillis()
        val dayFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val today = dayFmt.format(Date(now))
        val timeFmt = SimpleDateFormat("h:mm a", Locale.US)
        val todays = readPendingReminders(context)
            .filter {
                val at = it.optLong("at", 0L)
                at > now && dayFmt.format(Date(at)) == today
            }
            .sortedBy { it.optLong("at", 0L) }
        if (todays.isEmpty()) return "No reminders scheduled for today."
        val items = todays.take(5).joinToString(", ") {
            "${it.optString("task", "reminder")} at ${timeFmt.format(Date(it.optLong("at", 0L)))}"
        }
        return "Today's reminders (${todays.size}): $items."
    }

    /**
     * Schedules an exact voice-first reminder via AlarmManager (no ringtone).
     * Returns null (and logs reminder:scheduled exact=false) when exact alarm permission is denied
     * — never silently falls back to an inexact alarm that Doze can defer.
     */
    fun scheduleExactReminder(context: Context, reminder: ParsedReminder): Int? {
        val triggerClock = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(reminder.triggerAtMs))
        if (!ReminderDebugLog.canScheduleExactAlarms(context)) {
            ReminderDebugLog.append(context, "reminder:scheduled triggerAt=$triggerClock exact=false reason=canScheduleExactAlarms_false")
            return null
        }
        val id = nextReminderId(context)
        val ok = scheduleAlarmForEntry(context, id, reminder.triggerAtMs, reminder.task, reminder.speechText)
        if (!ok) {
            ReminderDebugLog.append(context, "reminder:scheduled triggerAt=$triggerClock exact=false reason=security_exception")
            return null
        }
        saveReminder(context, id, reminder)
        ReminderDebugLog.append(context, "reminder:scheduled triggerAt=$triggerClock exact=true id=$id")
        return id
    }

    private fun saveReminder(context: Context, id: Int, reminder: ParsedReminder) {
        try {
            val prefs = context.getSharedPreferences(PREFS_REMINDERS, Context.MODE_PRIVATE)
            val arr = JSONArray(prefs.getString(KEY_ITEMS, "[]") ?: "[]")
            arr.put(JSONObject().apply {
                put("id", id)
                put("at", reminder.triggerAtMs)
                put("task", reminder.task)
                put("speech", reminder.speechText)
            })
            prefs.edit().putString(KEY_ITEMS, arr.toString()).commit()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to persist reminder id=$id", e)
        }
    }

    fun removeReminder(context: Context, id: Int) {
        try {
            val prefs = context.getSharedPreferences(PREFS_REMINDERS, Context.MODE_PRIVATE)
            val arr = JSONArray(prefs.getString(KEY_ITEMS, "[]") ?: "[]")
            val kept = JSONArray()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                if (obj.optInt("id", -1) != id) kept.put(obj)
            }
            prefs.edit().putString(KEY_ITEMS, kept.toString()).commit()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to remove reminder id=$id", e)
        }
    }

    // ------------------------------------------------------------ long-term memory

    private data class MemorySaveDraft(
        val key: String,
        val label: String,
        val value: String,
        val raw: String,
        val emptyTarget: Boolean = false,
    )

    private data class MemoryDeleteMatch(
        val query: String,
        val deleteAll: Boolean,
    )

    private val MEMORY_QUESTION_RE = Regex(
        "\\?|\\b(?:entha+|entha+nu|enthu|ethu|etha+|etha+nu|eppo+|eppozha+|eppozha+nu|eppol|aano+|undo|evide\\w*|aaru|aara+nu|engane\\w*|ethra\\w*|what|who|when|where|which|how|why|do\\s+you|did\\s+i|can\\s+you|is\\s+my|are\\s+my|tell\\s+me|say\\s+my|parayu|para)\\b|എന്താ|എന്ത്|എന്താണ്|ഏത്|ഏതാ|ഏതാണ്|എപ്പോൾ|എപ്പോഴാണ്|എവിടെ|ആര്|ആരാണ്|ആണോ|ഉണ്ടോ|പറയൂ",
        RegexOption.IGNORE_CASE
    )

    private val MEMORY_COMMAND_NOISE_RE = Regex(
        "\\b(?:ormippik\\w*|ormipik\\w*|remind(?:er)?|cancel|nirthu|venda|marannu|kalayu|alarm|timer|list)\\b|ഓർമ്മിപ്പ|ഓർമിപ്പ|റിമൈൻഡ|ക്യാൻസൽ|നിർത്ത",
        RegexOption.IGNORE_CASE
    )

    private val ATTR_LABEL_MAP = mapOf(
        "color" to "colour",
        "colour" to "colour",
        "colors" to "colour",
        "colours" to "colour",
        "നിറം" to "colour",
        "കളർ" to "colour",
        "കളര്" to "colour",
        "ഭക്ഷണം" to "food",
        "ഫുഡ്" to "food",
        "പാട്ട്" to "song",
        "ഗാനം" to "song",
        "സിനിമ" to "movie",
        "ഫിലിം" to "movie",
        "സ്ഥലം" to "place",
        "നാട്" to "place",
        "സ്പോർട്" to "sport",
        "സ്പോർട്സ്" to "sport",
        "കളി" to "sport",
        "നമ്പർ" to "number",
        "മൃഗം" to "animal",
        "പൂവ്" to "flower",
        "പുസ്തകം" to "book",
        "രാജ്യം" to "country",
        "പാനീയം" to "drink",
        "ടീം" to "team",
        "നടൻ" to "actor",
        "നടി" to "actress",
        "ഗായകൻ" to "singer",
        "വിഷയം" to "subject",
        "കാർ" to "car",
        "ബൈക്ക്" to "bike",
    )

    private val FILLER_VALUES = setOf(
        "aanu", "aane", "ann", "aano", "aan", "is", "was", "are", "it", "this", "that",
        "athu", "ithu", "what", "entha", "illa", "undu", "undo", "yes", "no", "ആണ്", "ആണോ"
    )

    private fun stripTrailingCopula(raw: String): String {
        return raw.trim()
            .replace(Regex("[\\s,.!?;:।]+$"), "")
            .replace(Regex("\\s+(?:aanu|aane|aan|ann|ennu|ennanu|aayirikkum|ആണ്|ആണേ|എന്ന്|ആകുന്നു)$", RegexOption.IGNORE_CASE), "")
            .replace(Regex("[\\s,.!?;:।]+$"), "")
            .trim()
    }

    private fun isMemoryListQuery(matchText: String, raw: String): Boolean {
        if (matchText.contains("reminder") || matchText.contains("ormippik")) return false
        if (Regex("\\b(?:ormichu\\s*vekku|vekku|save|marannu|kalayu)\\b", RegexOption.IGNORE_CASE).containsMatchIn(matchText)) {
            return false
        }
        val hasListWord = Regex("\\b(?:enthellam|enthokke|ethokke|list|show|parayu|ellam|ella|what)\\b", RegexOption.IGNORE_CASE).containsMatchIn(matchText)
        val hasMemWord = Regex("\\b(?:ormichu|ormich|vechittundu|vechittund|vechava|orkkunna|memory|memories|remember)\\b", RegexOption.IGNORE_CASE).containsMatchIn(matchText)
        if (hasListWord && hasMemWord) return true
        if (Regex("^(?:what (?:do|did) you (?:remember|know)(?: about me)?|memory list|list memories|show memories|ormichu vechittund(?:u)?|ormichu vechava|enthellam ormichu)$", RegexOption.IGNORE_CASE).matches(matchText)) {
            return true
        }
        return Regex("^(?:എന്തെല്ലാം|എന്തൊക്കെ|ഏതൊക്കെ)\\s*(?:ഓർമ്മിച്ചു|ഓർമിച്ചു|വെച്ചിട്ടുണ്ട്|ഓർക്കുന്നു)").containsMatchIn(raw)
    }

    private fun parseMemoryDelete(cleaned: String, matchText: String): MemoryDeleteMatch? {
        if (matchText.contains("reminder") && !matchText.contains("marannu")) return null
        // Skip chat-clear phrases handled by NEW_CHAT in UltronPage.
        if (Regex("\\b(?:conversation|chat)\\b", RegexOption.IGNORE_CASE).containsMatchIn(cleaned)) return null
        if (Regex("^(?:forget\\s+it|marakkuka|marannu\\s+poyi)$", RegexOption.IGNORE_CASE).matches(matchText)) return null

        // Delete all memories explicitly.
        if (Regex("^(?:delete\\s+all\\s+(?:my\\s+)?memor(?:y|ies)|ella\\s+memor(?:y|ies)\\s+kalayu|ellam\\s+marannu\\s+kalayu|ella\\s+ormayum\\s+kalayu)$", RegexOption.IGNORE_CASE).matches(matchText)) {
            return MemoryDeleteMatch(query = "", deleteAll = true)
        }

        // Direct Malayalam/Manglish prefix: "athu marannu kalayu: <fact>" / "marannu kalayu <fact>".
        val prefixPatterns = listOf(
            Regex("^(?:(?:athu|അത്)\\s+)?(?:marannu\\s*kalay\\w*|മറന്നു\\s*കള\\S*)\\s*[:\\-–]?\\s*(.+)$", RegexOption.IGNORE_CASE),
            Regex("^(?:delete|remove|clear)\\s+(?:memory|fact)\\s*[:\\-–]?\\s*(.+)$", RegexOption.IGNORE_CASE),
            Regex("^forget\\s+(?:that|about|my\\s+saved|what\\s+i\\s+said\\s+about)?\\s*[:\\-–]?\\s*(.{2,120})$", RegexOption.IGNORE_CASE),
        )
        for (re in prefixPatterns) {
            val m = re.matchEntire(cleaned) ?: continue
            val q = m.groupValues[1].trim()
            if (q.equals("everything", ignoreCase = true) || q.equals("all", ignoreCase = true) || q.equals("all of it", ignoreCase = true)) {
                return null
            }
            if (q.equals("it", ignoreCase = true) || q.equals("this", ignoreCase = true) || q.equals("that", ignoreCase = true)) {
                if (re === prefixPatterns.last()) return null
                return MemoryDeleteMatch(query = "", deleteAll = false)
            }
            return MemoryDeleteMatch(query = q, deleteAll = false)
        }

        // Suffix pattern: "<fact> marannu kalayu" / "<fact> അത് മറന്നു കളയൂ".
        val suffixMatch = Regex("^(.{2,120}?)\\s+(?:(?:athu|അത്)\\s+)?(?:marannu\\s*kalay\\w*|മറന്നു\\s*കള\\S*)$", RegexOption.IGNORE_CASE).matchEntire(cleaned)
        if (suffixMatch != null) {
            val q = suffixMatch.groupValues[1].trim()
            if (q.isNotEmpty() && !q.equals("ellam", ignoreCase = true) && q != "എല്ലാം") {
                return MemoryDeleteMatch(query = q, deleteAll = false)
            }
        }

        // Bare "athu marannu kalayu" / "അത് മറന്നു കളയൂ" -> delete most recently saved fact.
        if (Regex("^(?:(?:athu|അത്)\\s+)?(?:marannu\\s*kalay\\w*|മറന്നു\\s*കള\\S*)$", RegexOption.IGNORE_CASE).matches(cleaned)) {
            return MemoryDeleteMatch(query = "", deleteAll = false)
        }

        return null
    }

    private fun parseExplicitMemorySave(cleaned: String, matchText: String, prevUserText: String?): MemorySaveDraft? {
        if (matchText.contains("reminder") || matchText.contains("ormippik")) return null
        if (isMemoryListQuery(matchText, cleaned)) return null

        val prefixPatterns = listOf(
            Regex("^(?:(?:ithu|ഇത്)\\s+)?(?:ormichu\\s*vekk\\w*|ormichuvekk\\w*|ഓർമ്മിച്ചു\\s*വ(?:യ്ക്കൂ|യ്ക്കു|െക്കൂ|െക്ക്|െയ്ക്കൂ|െയ്ക്ക്)|ഓർമിച്ചു\\s*വ(?:യ്ക്കൂ|യ്ക്കു|െക്കൂ|െക്ക്))\\s*[:\\-–]?\\s*(.+)$", RegexOption.IGNORE_CASE),
            Regex("^(?:ithu|ഇത്)\\s+(?:orkkuka|orkku|ഓർക്കുക|ഓർക്കൂ|ഓർക്കു|ഓർത്തിരിക്കൂ)\\s*[:\\-–]?\\s*(.+)$", RegexOption.IGNORE_CASE),
            Regex("^(?:save\\s+(?:fact|memory)|remember\\s*(?:that|this)?\\s*[:\\-–]|remember\\s*[:\\-–])\\s*(.+)$", RegexOption.IGNORE_CASE),
            Regex("^remember\\s+that\\s+(.{3,200})$", RegexOption.IGNORE_CASE),
        )
        for (re in prefixPatterns) {
            val m = re.matchEntire(cleaned) ?: continue
            val fact = m.groupValues[1].trim()
            if (fact.length >= 2 && !Regex("^(?:me|when|how|what|who|where|it|this|that)$", RegexOption.IGNORE_CASE).matches(fact)) {
                return draftFromRawFact(fact)
            }
        }

        // Suffix pattern: "<fact> ormichu vekku" / "<fact> ithu orkkuka" / "<fact> ഇത് ഓർക്കുക".
        val suffixPatterns = listOf(
            Regex("^(.{3,200}?)\\s+(?:(?:ithu|ഇത്)\\s+)?(?:ormichu\\s*vekk\\w*|ormichuvekk\\w*|ഓർമ്മിച്ചു\\s*വ(?:യ്ക്കൂ|യ്ക്കു|െക്കൂ|െക്ക്|െയ്ക്കൂ|െയ്ക്ക്)|ഓർമിച്ചു\\s*വ(?:യ്ക്കൂ|യ്ക്കു|െക്കൂ|െക്ക്))$", RegexOption.IGNORE_CASE),
            Regex("^(.{3,200}?)\\s+(?:(?:ithu|ഇത്)\\s+)?(?:orkkuka|ഓർക്കുക|ഓർത്തിരിക്കൂ)$", RegexOption.IGNORE_CASE),
        )
        for (re in suffixPatterns) {
            val m = re.matchEntire(cleaned) ?: continue
            val fact = m.groupValues[1].trim()
            if (fact.length >= 3) {
                return draftFromRawFact(fact)
            }
        }

        // Bare "ithu orkkuka" / "ormichu vekku" -> save the previous user utterance if valid.
        val isBareSave = Regex("^(?:(?:ithu|ഇത്)\\s+)?(?:orkkuka|orkku|ormichu\\s*vekk\\w*|ഓർക്കുക|ഓർക്കൂ|ഓർത്തിരിക്കൂ|ഓർമ്മിച്ചു\\s*വ(?:യ്ക്കൂ|യ്ക്കു|െക്കൂ|െക്ക്|െയ്ക്കൂ|െയ്ക്ക്)|ഓർമിച്ചു\\s*വ(?:യ്ക്കൂ|യ്ക്കു|െക്കൂ|െക്ക്))$", RegexOption.IGNORE_CASE).matches(cleaned)
        if (isBareSave) {
            val prev = prevUserText?.let { stripWakeFiller(normalize(it)) }?.trim().orEmpty()
            if (prev.length >= 3 && !MEMORY_QUESTION_RE.containsMatchIn(prev) && !MEMORY_COMMAND_NOISE_RE.containsMatchIn(prev)) {
                return draftFromRawFact(prev)
            }
            return MemorySaveDraft(key = "", label = "", value = "", raw = "", emptyTarget = true)
        }

        // "save <personal fact>" (only when it clearly parses as a structured personal fact).
        val savePrefix = Regex("^save\\s*[:\\-–]?\\s+(.{3,160})$", RegexOption.IGNORE_CASE).matchEntire(cleaned)
        if (savePrefix != null) {
            val body = savePrefix.groupValues[1].trim()
            val structured = extractStructuredFact(body)
            if (structured != null) return structured
        }

        return null
    }

    private fun draftFromRawFact(rawFact: String): MemorySaveDraft {
        val clean = stripTrailingCopula(rawFact)
        extractStructuredFact(clean)?.let { return it }

        // "key: value" or "key = value" explicit pair.
        val kv = Regex("^([\\p{L}\\p{M}\\p{N}\\s']{2,40}?)\\s*[:=]\\s*(.{1,160})$").matchEntire(clean)
        if (kv != null) {
            val k = kv.groupValues[1].trim()
            val v = stripTrailingCopula(kv.groupValues[2])
            if (v.isNotEmpty() && v.lowercase(Locale.ROOT) !in FILLER_VALUES) {
                return MemorySaveDraft(
                    key = LongTermMemory.slugifyKey(k),
                    label = k.lowercase(Locale.ROOT).replace("color", "colour").replace("favorite", "favourite"),
                    value = v,
                    raw = "$k: $v"
                )
            }
        }

        // Fallback freeform fact stored under a deterministic slug key.
        val shortWords = clean.split(Regex("\\s+")).take(4).joinToString("_")
        val key = "fact_${LongTermMemory.slugifyKey(shortWords)}"
        val label = clean.split(Regex("\\s+")).take(4).joinToString(" ").ifEmpty { "fact" }
        return MemorySaveDraft(key = key, label = label, value = clean, raw = clean)
    }

    /**
     * Auto-save detector for clear personal facts ("ente peru", "favourite", "birthday", "amma peru", etc.).
     * Strictly ignores questions and command/noise utterances.
     */
    private fun parseAutoMemoryFact(cleaned: String): MemorySaveDraft? {
        if (cleaned.length < 4 || cleaned.length > 180) return null
        if (MEMORY_QUESTION_RE.containsMatchIn(cleaned)) return null
        if (MEMORY_COMMAND_NOISE_RE.containsMatchIn(cleaned)) return null
        if (cleaned.contains("ormichu", ignoreCase = true)) return null
        return extractStructuredFact(cleaned)
    }

    private fun extractStructuredFact(text: String): MemorySaveDraft? {
        val clean = stripTrailingCopula(text)
        if (clean.length < 4 || MEMORY_QUESTION_RE.containsMatchIn(clean)) return null

        fun validVal(v: String): String? {
            val stripped = stripTrailingCopula(v)
            if (stripped.isEmpty() || stripped.length > 100) return null
            if (stripped.lowercase(Locale.ROOT) in FILLER_VALUES) return null
            if (MEMORY_QUESTION_RE.containsMatchIn(stripped)) return null
            if (stripped.split(Regex("\\s+")).size > 10) return null
            return stripped
        }

        // 1. Favourite <attr> <value> (English / Manglish / Malayalam).
        val favPatterns = listOf(
            Regex("^(?:(?:ente|my)\\s+)?(?:favourite|favorite|fav)\\s+([\\p{L}\\p{M}]+)\\s+(?:is\\s+|[:=]\\s*)?(.+)$", RegexOption.IGNORE_CASE),
            Regex("^(?:എ[ന്റൻ്റെ]+\\s+)?(?:ഫേവറിറ്റ്|ഇഷ്ടപ്പെട്ട|ഇഷ്ടമുള്ള)\\s+([\\p{L}\\p{M}]+)\\s+(?:[:=]\\s*)?(.+)$"),
        )
        for (re in favPatterns) {
            val m = re.matchEntire(clean) ?: continue
            val rawAttr = m.groupValues[1].trim().lowercase(Locale.ROOT)
            val attr = ATTR_LABEL_MAP[rawAttr] ?: rawAttr
            if (attr in setOf("is", "was", "one", "thing", "entha", "ethu")) continue
            val value = validVal(m.groupValues[2]) ?: continue
            return MemorySaveDraft(
                key = "favourite_$attr",
                label = "favourite $attr",
                value = value,
                raw = "favourite $attr: $value"
            )
        }

        // 2. Family names (mother, father, sister, brother, spouse).
        val familySpecs = listOf(
            Triple("mother_name", "mother's name", Regex("^(?:(?:ente|my|എ[ന്റൻ്റെ]+)\\s+)?(?:amma(?:yude)?|mother'?s|mom'?s|അമ്മ(?:യുടെ)?)\\s+(?:peru|name|പേര്)(?:\\s+is|\\s*[:=])?\\s+(.+)$", RegexOption.IGNORE_CASE)),
            Triple("father_name", "father's name", Regex("^(?:(?:ente|my|എ[ന്റൻ്റെ]+)\\s+)?(?:achan(?:te)?|father'?s|dad'?s|അച്ഛ(?:ന്റെ|ൻ))\\s+(?:peru|name|പേര്)(?:\\s+is|\\s*[:=])?\\s+(.+)$", RegexOption.IGNORE_CASE)),
            Triple("sister_name", "sister's name", Regex("^(?:(?:ente|my|എ[ന്റൻ്റെ]+)\\s+)?(?:chechi(?:yude)?|sister'?s|ചേച്ചി(?:യുടെ)?)\\s+(?:peru|name|പേര്)(?:\\s+is|\\s*[:=])?\\s+(.+)$", RegexOption.IGNORE_CASE)),
            Triple("brother_name", "brother's name", Regex("^(?:(?:ente|my|എ[ന്റൻ്റെ]+)\\s+)?(?:che(?:t|tt)an(?:te)?|brother'?s|ചേട്ട(?:ന്റെ|ൻ))\\s+(?:peru|name|പേര്)(?:\\s+is|\\s*[:=])?\\s+(.+)$", RegexOption.IGNORE_CASE)),
            Triple("spouse_name", "spouse's name", Regex("^(?:(?:ente|my|എ[ന്റൻ്റെ]+)\\s+)?(?:wife'?s|husband'?s|bharya(?:yude)?|bharthav(?:inte)?)\\s+(?:peru|name|പേര്)(?:\\s+is|\\s*[:=])?\\s+(.+)$", RegexOption.IGNORE_CASE)),
        )
        for ((key, label, re) in familySpecs) {
            val m = re.matchEntire(clean) ?: continue
            val value = validVal(m.groupValues[1]) ?: continue
            return MemorySaveDraft(key = key, label = label, value = value, raw = "$label: $value")
        }

        // 3. User's own name: "ente peru <name>", "my name is <name>", "എന്റെ പേര് <name>".
        val nameMatch = Regex("^(?:(?:ente|my|എ[ന്റൻ്റെ]+)\\s+)(?:peru|name|പേര്)(?:\\s+is|\\s*[:=])?\\s+(.+)$", RegexOption.IGNORE_CASE).matchEntire(clean)
        if (nameMatch != null) {
            val value = validVal(nameMatch.groupValues[1])
            if (value != null) {
                return MemorySaveDraft(key = "name", label = "name", value = value, raw = "name: $value")
            }
        }

        // 4. Birthday / janmadinam.
        val bdayMatch = Regex("^(?:(?:ente|my|എ[ന്റൻ്റെ]+)\\s+)?(?:birthday|bday|dob|date\\s+of\\s+birth|janmadinam|ബർത്ത്ഡേ|ജന്മദിനം)(?:\\s+is|\\s*[:=])?\\s+(.+)$", RegexOption.IGNORE_CASE).matchEntire(clean)
        if (bdayMatch != null) {
            val value = validVal(bdayMatch.groupValues[1])
            if (value != null) {
                return MemorySaveDraft(key = "birthday", label = "birthday", value = value, raw = "birthday: $value")
            }
        }

        // 5. Age.
        val agePatterns = listOf(
            Regex("^(?:(?:ente|my|എ[ന്റൻ്റെ]+)\\s+)?(?:age|വയസ്സ്|പ്രായം)(?:\\s+is|\\s*[:=])?\\s+(\\d{1,3}(?:\\s*(?:years?|yrs?|vayass\\w*|വയസ്സ്))?)$", RegexOption.IGNORE_CASE),
            Regex("^(?:enikku|എനിക്ക്)\\s+(\\d{1,3})\\s*(?:vayass\\w*|വയസ്സ്)$", RegexOption.IGNORE_CASE),
            Regex("^i\\s+am\\s+(\\d{1,3})\\s*(?:years?\\s*old|yrs?\\s*old)$", RegexOption.IGNORE_CASE),
        )
        for (re in agePatterns) {
            val m = re.matchEntire(clean) ?: continue
            val value = validVal(m.groupValues[1]) ?: continue
            return MemorySaveDraft(key = "age", label = "age", value = value, raw = "age: $value")
        }

        // 6. Place / hometown / job.
        val placePatterns = listOf(
            Regex("^(?:(?:ente|my|എ[ന്റൻ്റെ]+)\\s+)(?:veedu|naadu|hometown|city|വീട്|നാട്)(?:\\s+is|\\s*[:=])?\\s+(.+)$", RegexOption.IGNORE_CASE),
            Regex("^i\\s+(?:live\\s+in|am\\s+from)\\s+(.+)$", RegexOption.IGNORE_CASE),
        )
        for (re in placePatterns) {
            val m = re.matchEntire(clean) ?: continue
            val value = validVal(m.groupValues[1]) ?: continue
            return MemorySaveDraft(key = "place", label = "place", value = value, raw = "place: $value")
        }

        val jobPatterns = listOf(
            Regex("^(?:(?:ente|my|എ[ന്റൻ്റെ]+)\\s+)(?:joli|job|profession|ജോലി)(?:\\s+is|\\s*[:=])?\\s+(.+)$", RegexOption.IGNORE_CASE),
            Regex("^i\\s+work\\s+as\\s+(?:an?\\s+)?(.+)$", RegexOption.IGNORE_CASE),
        )
        for (re in jobPatterns) {
            val m = re.matchEntire(clean) ?: continue
            val value = validVal(m.groupValues[1]) ?: continue
            return MemorySaveDraft(key = "job", label = "job", value = value, raw = "job: $value")
        }

        return null
    }

    private fun handleMemorySave(
        context: Context,
        draft: MemorySaveDraft,
        useMl: Boolean,
        source: String,
        saveSource: String,
    ): RouteResult {
        if (draft.emptyTarget) {
            val n = LongTermMemory.count(context)
            val log = "memory:save skipped=empty_target count=$n"
            Log.i(TAG, "route:tool_memory_save source=$source $log")
            val ask = if (useMl) {
                "എന്താണ് ഓർമ്മിച്ചു വെക്കേണ്ടത് എന്ന് പറയൂ. ഉദാഹരണത്തിന്, ഓർമ്മിച്ചു വെക്കൂ: എന്റെ ഫേവറിറ്റ് കളർ കറുപ്പ്."
            } else {
                "Tell me what to remember. For example, ormichu vekku: favourite colour karuppu."
            }
            return RouteResult("tool_memory_save", ask, log)
        }
        val res = LongTermMemory.saveStructured(
            context = context,
            key = draft.key,
            label = draft.label,
            value = draft.value,
            raw = draft.raw,
            source = saveSource
        )
        if (res.blockedSecret) {
            val msg = if (useMl) {
                "പാസ്‌വേഡ്, പിൻ, കാർഡ് നമ്പർ പോലുള്ള രഹസ്യ വിവരങ്ങൾ ഞാൻ ഓർമ്മിച്ചു വെക്കില്ല."
            } else {
                "I don't save passwords, PINs, OTPs, or card numbers."
            }
            return RouteResult("tool_memory_save", msg, res.log)
        }
        val entry = res.entry
        val reply = if (entry != null) {
            if (useMl) {
                "ഓർമ്മിച്ചു വെച്ചു. ${entry.label}: ${entry.value}."
            } else {
                "Ormichu vechu. ${entry.label}: ${entry.value}."
            }
        } else {
            if (useMl) "ഓർമ്മിച്ചു വെക്കാൻ കഴിഞ്ഞില്ല." else "Couldn't save that fact."
        }
        return RouteResult("tool_memory_save", reply, res.log)
    }

    private fun handleMemoryList(context: Context, useMl: Boolean, source: String): RouteResult {
        val items = LongTermMemory.listFacts(context)
        val log = "memory:list count=${items.size}"
        ReminderDebugLog.append(context, log)
        Log.i(TAG, "route:tool_memory_list source=$source $log")
        val reply = if (items.isEmpty()) {
            if (useMl) {
                "ഞാൻ ഇതുവരെ ഒന്നും ഓർമ്മിച്ചു വെച്ചിട്ടില്ല."
            } else {
                "I don't have any saved facts yet."
            }
        } else {
            val joined = items.joinToString("; ") { "${it.label}: ${it.value}" }
            if (useMl) {
                "ഞാൻ ഓർമ്മിച്ചു വെച്ചിട്ടുള്ളത്: $joined."
            } else {
                "Saved facts: $joined."
            }
        }
        return RouteResult("tool_memory_list", reply, log)
    }

    private fun handleMemoryDelete(
        context: Context,
        query: String,
        deleteAll: Boolean,
        useMl: Boolean,
        source: String,
    ): RouteResult {
        if (deleteAll) {
            val prev = LongTermMemory.deleteAll(context)
            val log = "memory:delete count=0 removed=all prev=$prev"
            Log.i(TAG, "route:tool_memory_delete source=$source $log")
            val reply = if (useMl) {
                "ഓർമ്മിച്ചു വെച്ചിരുന്ന എല്ലാം മറന്നു കളഞ്ഞു."
            } else {
                "Forgot all saved facts."
            }
            return RouteResult("tool_memory_delete", reply, log)
        }
        val res = LongTermMemory.deleteFact(context, query)
        Log.i(TAG, "route:tool_memory_delete source=$source ${res.log}")
        val reply = when {
            res.deleted -> {
                val item = res.removedEntries.first()
                if (useMl) {
                    "മറന്നു കളഞ്ഞു: ${item.label}: ${item.value}."
                } else {
                    "Marannu kalanyu: ${item.label}: ${item.value}."
                }
            }
            res.ambiguous -> {
                val options = res.removedEntries.joinToString(", ") { "${it.label}: ${it.value}" }
                if (useMl) {
                    "ഒന്നിലധികം കാര്യങ്ങൾ ചേരുന്നുണ്ട്: $options. ഏതാണ് കളയേണ്ടത്?"
                } else {
                    "Multiple saved facts match: $options. Which one should I delete?"
                }
            }
            else -> {
                if (useMl) {
                    "അങ്ങനെ ഒരു കാര്യം എന്റെ ഓർമ്മയിൽ ഇല്ല."
                } else {
                    "I didn't find that fact in memory."
                }
            }
        }
        return RouteResult("tool_memory_delete", reply, res.log)
    }
}
